package me.trinitrix.mirax.wfd.rtsp

import android.os.SystemClock
import android.util.Log
import me.trinitrix.mirax.session.VideoMode
import java.nio.charset.StandardCharsets
import java.util.Locale

/**
 * Read-only terminal failure evidence for one sink RTSP exchange.
 *
 * Recorded only when an existing exchange drives the session to `ERROR`.
 * Timeouts capture the pending sink method and CSeq; definitive rejections
 * capture the same plus the source status code. Malformed, provisional,
 * mismatched, cancelled, EOF/group-loss, source TEARDOWN, and 2xx outcomes
 * leave this as null. Callers must ignore this once playback has started.
 */
sealed interface RtspFailure {
    /** Sink request method that owned the exchange, or empty when unknown. */
    val method: String
    /** CSeq of the sink request that owned the exchange. */
    val cseq: Int

    /**
     * Pending sink request expired before a usable response arrived.
     *
     * Covers both [RtspSinkSession.checkExchangeTimeout] and a matching
     * response arriving after the deadline.
     *
     * @param method Sink method that timed out.
     * @param cseq CSeq of the timed-out request.
     */
    data class Timeout(
        override val method: String,
        override val cseq: Int,
    ) : RtspFailure

    /**
     * Source definitively rejected a known sink request.
     *
     * Only a strict definitive status line qualifies: the version token is
     * exactly `RTSP/1.0` and the code token is exactly three ASCII digits in
     * 300..599. Anything else keeps the existing state behavior but records
     * nothing. The special `uibc-enable` kind never qualifies.
     *
     * @param method Rejected sink method.
     * @param cseq CSeq of the rejected request.
     * @param statusCode Definitive RTSP status code from the source.
     */
    data class Rejected(
        override val method: String,
        override val cseq: Int,
        val statusCode: Int,
    ) : RtspFailure
}

/**
 * Wi-Fi Display RTSP sink session from M1 through PLAY.
 *
 * Host-testable protocol state machine. Does not touch frozen/tile/handle UI.
 * Parses the source UIBC port when touch was offered. Does not open the socket.
 * The RTSP owner serializes calls and writes the returned messages in order.
 *
 * @param clockMs Monotonic elapsed time in milliseconds.
 */
class RtspSinkSession(
    private val capabilities: WfdCapabilityTable,
    private val rtpPort: Int = WfdVideoFormatCodec.RTP_PORT,
    private val clockMs: () -> Long = SystemClock::elapsedRealtime,
) {
    private var localCseq: Int = 1
    private var outstandingCseq: Int = -1
    private var outstandingMethod: String = ""
    private var outstandingAtMs: Long = -1L
    private var outstandingKind: String = ""
    private var deferredTrigger: String? = null
    private var presentationUrl: String = ""
    private var sessionId: String = ""
    /**
     * Immutable terminal failure evidence once the session reaches `ERROR`.
     *
     * Stays null for non-terminal states and for ERROR paths without a
     * genuine exchange cause (no pending request, mismatched CSeq, malformed
     * or non-strict status line, provisional, cancelled, EOF/group-loss,
     * source TEARDOWN, accepted 2xx, and the special `uibc-enable`
     * rejection). Callers must ignore this after playback has started.
     */
    var terminalFailure: RtspFailure? = null
        private set
    var state: String = "INIT"
        private set
    var selectedMode: VideoMode? = null
        private set
    var formatChosen: Boolean = false
        private set
    /** TCP port the source asked this sink to dial for UIBC, or -1. */
var uibcPort: Int = -1
        private set
    var uibcEnabled: Boolean = false
        private set

    /**
     * HIDC type the source selected: 2 single touch, 3 multi touch.
     * Meaningful only when [uibcPort] is positive.
     */
    var uibcHidType: Int = 3
        private set

    /**
     * Latest microsoft_latency_management_capability value from the source
     * (`low` / `normal` / `high`), or empty before the first SET_PARAMETER.
     */
    var latencyMode: String = ""
        private set

    /**
     * Source RTCP UDP port from SETUP Transport `server_port=rtp-rtcp`, or -1
     * when RTCP was not negotiated.
     */
    var rtcpServerPort: Int = -1
        private set

    private var activeRtpPort: Int = rtpPort

    fun rtpPort(): Int = activeRtpPort

    fun rtcpPort(): Int = activeRtpPort + 1

    fun presentationUrl(): String = presentationUrl

    fun sessionId(): String = sessionId

    /** Messages to write, in order, after receiving one complete RTSP message. */
    fun handle(message: String?): List<String> {
        val out = ArrayList<String>()
        if (message == null || state == "ERROR" || (state == "TEARDOWN" && outstandingCseq < 0)) {
            return out
        }
        val normalized = message.replace("\r\n", "\n")
        val split = normalized.indexOf("\n\n")
        val head = if (split >= 0) normalized.substring(0, split) else normalized
        val body = if (split >= 0) normalized.substring(split + 2) else ""
        val lines = head.split("\n")
        val start = lines.first().trim()
        val cseq = headerInt(lines, "CSeq")
        val sp1 = start.indexOf(' ')
        val sp2 = if (sp1 < 0) -1 else start.indexOf(' ', sp1 + 1)
        val method = if (sp2 < 0) "" else start.substring(0, sp1)
        if (method == "TEARDOWN") {
            out.add(response(cseq, "", ""))
            clearOutstandingTransaction()
            cancelDeferredTrigger("source TEARDOWN")
            state = "TEARDOWN"
            return out
        }
        if (checkExchangeTimeout()) return out
        if (start.startsWith("RTSP/1.0")) {
            handleResponse(start, cseq, lines, out)
            return out
        }
        if (method.isEmpty() || state == "TEARDOWN") return out
        when (method) {
            "OPTIONS" -> {
                out.add(
                    response(
                        cseq,
                        "Public: org.wfa.wfd1.0, SETUP, TEARDOWN, PLAY, PAUSE, GET_PARAMETER, SET_PARAMETER\r\n",
                        "",
                    ),
                )
                val options = requestOptionsPoke()
                if (options.isNotEmpty()) out.add(options)
            }
            "GET_PARAMETER" -> {
                out.add(response(cseq, "Content-Type: text/parameters\r\n", getParameterBody(body)))
                if (state == "INIT" || state == "WAIT_M2") {
                    state = "CAPABILITIES"
                }
            }
            "SET_PARAMETER" -> {
                val trigger = applyParameters(body)
                out.add(response(cseq, "", ""))
                when {
                    trigger !in OUTGOING_TRIGGERS -> {
                        if (state != "PLAYING" && formatChosen) state = "CONFIGURED"
                    }
                    outstandingCseq < 0 -> dispatchTrigger(trigger, out)
                    deferredTrigger == null -> deferredTrigger = trigger
                    else -> Log.w(TAG, "RTSP trigger dropped, deferral slot busy: $trigger")
                }
            }
            else -> out.add(response(cseq, "", ""))
        }
        return out
    }

    /**
     * Start the OPTIONS exchange when the source is silent or has sent its first OPTIONS.
     *
     * @return OPTIONS message, or empty unless the session is initial and the slot is free.
     */
    fun requestOptionsPoke(): String {
        if (state != "INIT" || outstandingCseq >= 0) return ""
        state = "WAIT_M2"
        return request("OPTIONS", "*", "Require: org.wfa.wfd1.0\r\n", "")
    }

    /**
     * End an idle PLAY session locally; the owner writes once and closes without waiting.
     *
     * @return TEARDOWN message, or empty when not PLAYING, missing a Session, or busy.
     */
    fun requestLocalTeardown(): String {
        if (state != "PLAYING" || sessionId.isEmpty() || hasOutstandingTransaction()) return ""
        val teardown = teardownRequest()
        clearOutstandingTransaction()
        state = "TEARDOWN"
        return teardown
    }

    fun requestIdr(): String {
        if (state != "PLAYING" || hasOutstandingTransaction()) {
            return ""
        }
        return idrRequest()
    }

    /**
     * WFD v2.1 section 6.5: exchange expiry terminates the session.
     * Call on idle or partial reads; [handle] checks complete messages.
     *
     * @return True if this call expired the pending exchange.
     */
    fun checkExchangeTimeout(): Boolean {
        if (outstandingCseq < 0) {
            return false
        }
        if (outstandingAtMs < 0 || clockMs() - outstandingAtMs < TRANSACTION_TIMEOUT_MS) {
            return false
        }
        val timedOutMethod = outstandingMethod
        val timedOutCseq = outstandingCseq
        val timedOutAtMs = outstandingAtMs
        clearOutstandingTransaction()
        // Evidence only for a genuine pending exchange; state handling is unchanged.
        if (terminalFailure == null && state != "ERROR" &&
            hasGenuinePending(timedOutCseq, timedOutMethod, timedOutAtMs)
        ) {
            terminalFailure = RtspFailure.Timeout(timedOutMethod, timedOutCseq)
        }
        cancelDeferredTrigger("exchange timeout")
        state = "ERROR"
        Log.w(TAG, "RTSP exchange timeout")
        return true
    }

    /**
     * Ask the source to switch microsoft latency role (`low` / `normal` / `high`).
     *
     * Windows normally pushes this sink-ward; sending it sink-ward after PLAY is a
     * best-effort nudge toward interactive encode when UIBC is active.
     */
    fun requestLatencyMode(mode: String): String {
        if (state != "PLAYING" || hasOutstandingTransaction()) {
            return ""
        }
        val normalized = mode.trim().lowercase(Locale.US)
        if (normalized !in setOf("low", "normal", "high")) {
            return ""
        }
        val url = presentationUrl.ifEmpty { "rtsp://localhost/wfd1.0" }
        return request(
            "SET_PARAMETER",
            url,
            "Content-Type: text/parameters\r\n",
            "microsoft_latency_management_capability: $normalized\r\n",
        )
    }

    /**
     * Send the M15 request (WFD §6.4.15) telling the source UIBC is enabled.
     *
     * Windows only sends this itself when the user toggles the Win+K checkbox
     * mid-session; when it is already checked at cast time neither side sends
     * it, and the source never activates HIDC processing. The sink sends it
     * once PLAY is active and the source has advertised its UIBC port. The
     * channel dials asynchronously; a TCP connection is not an M15 precondition.
     */
    fun requestUibcEnable(): String {
        if (state != "PLAYING" || hasOutstandingTransaction() || uibcPort <= 0 || uibcEnabled) {
            return ""
        }
        val url = presentationUrl.ifEmpty { "rtsp://localhost/wfd1.0" }
        Log.i(TAG, "requesting sink M15 enable port=$uibcPort")
        return request(
            "SET_PARAMETER",
            url,
            "Content-Type: text/parameters\r\n",
            "wfd_uibc_setting: enable\r\n",
            kind = "uibc-enable",
        )
    }

    private fun handleResponse(start: String, cseq: Int, lines: List<String>, out: MutableList<String>) {
        if (cseq != outstandingCseq) return
        if (outstandingCseq < 0) {
            // The target treats a missing CSeq with no pending exchange as an error without evidence.
            state = "ERROR"
            return
        }
        val code = statusCode(start)
        val method = outstandingMethod
        val kind = outstandingKind
        val pendingAtMs = outstandingAtMs
        clearOutstandingTransaction()
        if (code !in 200..299 || (method == "PAUSE" && strictStatusCode(start) == null)) {
            // A rejected sink M15 enable must not kill PLAY; the source simply
            // declined UIBC and the session keeps streaming without touch.
            if (kind == "uibc-enable") {
                Log.i(TAG, "sink M15 enable rejected code=$code")
                releaseDeferredTrigger(out)
                return
            }
            // Evidence only for a genuine pending exchange with a strict
            // definitive status line; state handling is unchanged.
            val definitiveCode = strictStatusCode(start)?.takeIf { it in 300..599 }
            if (definitiveCode != null && terminalFailure == null && state != "ERROR" &&
                hasGenuinePending(cseq, method, pendingAtMs)
            ) {
                terminalFailure = RtspFailure.Rejected(method, cseq, definitiveCode)
            }
            cancelDeferredTrigger("rejected reply code=$code")
            state = "ERROR"
            return
        }
        if (kind == "uibc-enable") {
            uibcEnabled = true
            Log.i(TAG, "sink M15 enable accepted port=$uibcPort")
        }
        when (method) {
            "OPTIONS" -> state = "READY"
            "SETUP" -> {
                sessionId = headerToken(lines, "Session")
                rtcpServerPort = parseServerRtcpPort(headerValue(lines, "Transport"))
                state = "READY_TO_PLAY"
                out.add(playRequest())
            }
            "PLAY" -> {
                state = "PLAYING"
                out.add(idrRequest())
            }
            "TEARDOWN" -> state = "TEARDOWN"
            "PAUSE" -> state = "PAUSED"
        }
        releaseDeferredTrigger(out)
    }

    private fun dispatchTrigger(trigger: String, out: MutableList<String>) {
        when (trigger) {
            "SETUP" -> {
                val url = presentationUrl.ifEmpty { "rtsp://localhost/wfd1.0/streamid=0" }
                val transport = "Transport: RTP/AVP/UDP;unicast;client_port=" +
                    "$activeRtpPort-${activeRtpPort + 1}\r\n"
                out.add(request("SETUP", url, transport, ""))
                state = "SETUP"
            }
            "PLAY" -> out.add(playRequest())
            "TEARDOWN" -> {
                out.add(teardownRequest())
                state = "TEARDOWN"
            }
            "PAUSE" -> {
                val url = presentationUrl.ifEmpty { "rtsp://localhost/wfd1.0/streamid=0" }
                val extra = if (sessionId.isEmpty()) "" else "Session: $sessionId\r\n"
                out.add(request("PAUSE", url, extra, ""))
            }
        }
    }

    private fun releaseDeferredTrigger(out: MutableList<String>) {
        if (outstandingCseq >= 0 || state == "TEARDOWN") return
        val trigger = deferredTrigger ?: return
        deferredTrigger = null
        dispatchTrigger(trigger, out)
    }

    private fun cancelDeferredTrigger(reason: String) {
        val trigger = deferredTrigger ?: return
        deferredTrigger = null
        Log.w(TAG, "RTSP deferred trigger cancelled ($reason): $trigger")
    }

    private fun playRequest(): String {
        val url = presentationUrl.ifEmpty { "rtsp://localhost/wfd1.0/streamid=0" }
        val extra = if (sessionId.isEmpty()) "" else "Session: $sessionId\r\n"
        return request("PLAY", url, extra, "")
    }

    private fun teardownRequest(): String {
        val url = presentationUrl.ifEmpty { "rtsp://localhost/wfd1.0/streamid=0" }
        val extra = if (sessionId.isEmpty()) "" else "Session: $sessionId\r\n"
        return request("TEARDOWN", url, extra, "")
    }

    private fun idrRequest(): String {
        val url = presentationUrl.ifEmpty { "rtsp://localhost/wfd1.0" }
        return request("SET_PARAMETER", url, "Content-Type: text/parameters\r\n", "wfd_idr_request\r\n")
    }

    private fun getParameterBody(body: String): String {
        val lines = body.split("\n")
        val sb = StringBuilder()
        var askedVideo = false
        var askedCustom = false
        var askedWfdx = false
        var askedWfd2 = false
        var askedMaxBitrate = false
        var askedLatency = false
        for (line in lines) {
            val name = parameterName(line)
            if (name.isEmpty()) {
                continue
            }
            when (name) {
                "wfd_video_formats" -> askedVideo = true
                "wfdx_video_formats" -> askedWfdx = true
                "wfd2_video_formats" -> askedWfd2 = true
                "microsoft_custom_video_formats" -> askedCustom = true
                "microsoft_max_bitrate" -> askedMaxBitrate = true
                "microsoft_latency_management_capability" -> askedLatency = true
            }
            appendParam(sb, name, capabilities.valueFor(name))
        }
        if (askedVideo && !askedWfdx && !askedWfd2) {
            appendParam(sb, "wfdx_video_formats", capabilities.valueFor("wfdx_video_formats"))
        }
        if ((askedVideo || askedWfdx) && !askedCustom) {
            appendParam(
                sb,
                "microsoft_custom_video_formats",
                capabilities.valueFor("microsoft_custom_video_formats"),
            )
        }
        // Interactive sinks: force bitrate floor + low-latency preference into M3
        // even when Windows omitted those keys (common on Win11 Miracast).
        if (capabilities.interactiveHints) {
            if (!askedMaxBitrate) {
                appendParam(
                    sb,
                    "microsoft_max_bitrate",
                    capabilities.valueFor("microsoft_max_bitrate"),
                )
            }
            if (!askedLatency) {
                appendParam(
                    sb,
                    "microsoft_latency_management_capability",
                    capabilities.valueFor("microsoft_latency_management_capability"),
                )
            }
        }
        return sb.toString()
    }

    private fun applyParameters(body: String): String {
        var trigger = ""
        var customSelected = false
        var microsoftSelected = false
        for (raw in body.split("\n")) {
            val line = raw.trim()
            if (line.isEmpty()) {
                continue
            }
            val colon = line.indexOf(':')
            val name = if (colon < 0) line else line.substring(0, colon).trim()
            val value = if (colon < 0) "" else line.substring(colon + 1).trim()
            when (name) {
                "microsoft_custom_video_formats" -> {
                    val mode = WfdVideoFormatCodec.parseCustomResolution(value)
                    if (mode != null) {
                        selectedMode = mode
                        formatChosen = true
                        customSelected = true
                    }
                }
                "microsoft_video_formats" -> {
                    val mode = capabilities.microsoftModeFor(value)
                    if (mode == null) {
                        Log.w(TAG, "Ignoring invalid or unoffered microsoft_video_formats: $value")
                    } else if (!customSelected) {
                        selectedMode = mode
                        formatChosen = true
                        microsoftSelected = true
                        Log.i(TAG, "microsoft_video_formats selected ${mode.format()}")
                    }
                }
                "wfd_video_formats", "wfd2_video_formats", "wfdx_video_formats" -> {
                    if (!customSelected && !microsoftSelected) {
                        val mode = WfdVideoFormatCodec.fromBitmapValue(value)
                        if (mode != null) {
                            selectedMode = mode
                            formatChosen = true
                        }
                    }
                }
                "wfd_presentation_URL" -> {
                    val tokens = value.split(Regex("\\s+"))
                    if (tokens.isNotEmpty() && tokens[0].startsWith("rtsp://")) {
                        presentationUrl = tokens[0]
                    }
                }
                "wfd_uibc_setting" -> {
                    when (value) {
                        "enable" -> uibcEnabled = true
                        "disable" -> uibcEnabled = false
                    }
                    Log.i(TAG, "uibc setting=$value enabled=$uibcEnabled port=$uibcPort")
                }
                "wfd_client_rtp_ports" -> {
                    val port = firstPort(value)
                    if (port > 0) {
                        activeRtpPort = port
                    }
                }
                "wfd_trigger_method" -> trigger = value.trim().uppercase(Locale.US)
                "wfd_uibc_capability" -> applyUibc(value)
                "microsoft_latency_management_capability" -> {
                    latencyMode = value.lowercase(Locale.US).ifEmpty { "supported" }
                }
                "microsoft_audio_mute",
                "microsoft_format_change_capability",
                -> {
                    // Accepted; does not change picture size.
                }
            }
        }
        return trigger
    }

    private fun applyUibc(value: String) {
        val port = portField(value)
        if (port <= 0) {
            return
        }
        uibcPort = port
        uibcHidType = when {
            // shortcut: prefer single touch until simultaneous Windows pointers are verified; upgrade at the multi-touch checkpoint.
            value.contains("SingleTouch", ignoreCase = true) -> 2
            value.contains("MultiTouch", ignoreCase = true) -> 3
            else -> 3
        }
        Log.i(TAG, "uibc capability port=$uibcPort hidType=$uibcHidType enabled=$uibcEnabled")
    }

    /**
     * True while a sink-initiated RTSP request still owns the control slot.
     *
     * An expired exchange must not free the slot for another request.
     */
    private fun hasOutstandingTransaction(): Boolean {
        return checkExchangeTimeout() || outstandingCseq >= 0
    }

    private fun clearOutstandingTransaction() {
        outstandingCseq = -1
        outstandingMethod = ""
        outstandingKind = ""
        outstandingAtMs = -1L
    }

    /**
     * True only for a genuine pending sink exchange.
     *
     * Guards evidence recording so an unknown or already-cleared slot can
     * never be reported as a failure. State handling is unchanged.
     *
     * @param pendingCseq Pending sink request CSeq.
     * @param pendingMethod Pending sink request method.
     * @param pendingAtMs Time the pending request was sent.
     * @return True when all three identify a live exchange.
     */
    private fun hasGenuinePending(pendingCseq: Int, pendingMethod: String, pendingAtMs: Long): Boolean {
        return pendingCseq >= 0 && pendingMethod.isNotEmpty() && pendingAtMs >= 0L
    }

    private fun portField(value: String): Int {
        val match = Regex("port=(\\d+)").find(value) ?: return -1
        val port = match.groupValues[1].toIntOrNull() ?: return -1
        return if (port in 1..65535) port else -1
    }

    private fun request(
        method: String,
        url: String,
        extraHeaders: String,
        body: String,
        kind: String = "",
    ): String {
        val cseq = localCseq++
        outstandingCseq = cseq
        outstandingMethod = method
        outstandingKind = kind
        outstandingAtMs = clockMs()
        val sb = StringBuilder()
        sb.append(method).append(' ').append(url).append(" RTSP/1.0\r\n")
        sb.append("CSeq: ").append(cseq).append("\r\n")
        sb.append(extraHeaders)
        if (body.isNotEmpty()) {
            sb.append("Content-Length: ")
                .append(body.toByteArray(StandardCharsets.US_ASCII).size)
                .append("\r\n")
        }
        sb.append("\r\n")
        sb.append(body)
        return sb.toString()
    }

    companion object {
        private const val TRANSACTION_TIMEOUT_MS = 5_000L
        private val OUTGOING_TRIGGERS = setOf("SETUP", "PLAY", "TEARDOWN", "PAUSE")
        private const val TAG = "MiraxUibc"
        private fun appendParam(sb: StringBuilder, name: String, value: String) {
            sb.append(name).append(": ").append(value).append("\r\n")
        }

        private fun firstPort(value: String): Int {
            for (part in value.split(Regex("\\s+"))) {
                var p = part
                val semi = p.indexOf(';')
                if (semi >= 0) {
                    p = p.substring(semi + 1)
                }
                if (p.matches(Regex("\\d+"))) {
                    return try {
                        val port = p.toInt()
                        if (port in 1..65535) port else -1
                    } catch (_: NumberFormatException) {
                        -1
                    }
                }
            }
            return -1
        }

        private fun response(cseq: Int, extraHeaders: String, body: String): String {
            val sb = StringBuilder()
            sb.append("RTSP/1.0 200 OK\r\n")
            sb.append("CSeq: ").append(cseq).append("\r\n")
            sb.append(extraHeaders)
            if (body.isNotEmpty()) {
                if (!extraHeaders.contains("Content-Type:")) {
                    sb.append("Content-Type: text/parameters\r\n")
                }
                sb.append("Content-Length: ")
                    .append(body.toByteArray(StandardCharsets.US_ASCII).size)
                    .append("\r\n")
            }
            sb.append("\r\n")
            sb.append(body)
            return sb.toString()
        }

        private fun statusCode(start: String): Int {
            val parts = start.split(Regex("\\s+"))
            if (parts.size < 2) {
                return 0
            }
            return try {
                parts[1].toInt()
            } catch (_: NumberFormatException) {
                0
            }
        }

        /**
         * Strict status code for terminal evidence and PAUSE confirmation.
         *
         * @param start Response status line.
         * @return Three-ASCII-digit code for exactly `RTSP/1.0`, or null.
         */
        private fun strictStatusCode(start: String): Int? {
            val parts = start.split(Regex("\\s+"))
            if (parts.size < 2 || parts[0] != "RTSP/1.0") {
                return null
            }
            val token = parts[1]
            if (token.length != 3 || !token.all { it in '0'..'9' }) {
                return null
            }
            return token.toIntOrNull()
        }

        private fun headerInt(lines: List<String>, name: String): Int {
            val value = headerToken(lines, name)
            if (value.isEmpty()) {
                return -1
            }
            return try {
                value.toInt()
            } catch (_: NumberFormatException) {
                -1
            }
        }

        private fun headerToken(lines: List<String>, name: String): String {
            var value = headerValue(lines, name)
            val semi = value.indexOf(';')
            if (semi >= 0) {
                value = value.substring(0, semi).trim()
            }
            return value
        }

        private fun headerValue(lines: List<String>, name: String): String {
            val prefix = name.lowercase(Locale.US)
            for (i in 1 until lines.size) {
                val colon = lines[i].indexOf(':')
                if (colon < 0) {
                    continue
                }
                val key = lines[i].substring(0, colon).trim().lowercase(Locale.US)
                if (key != prefix) {
                    continue
                }
                return lines[i].substring(colon + 1).trim()
            }
            return ""
        }

        /**
         * Parse `server_port=rtp-rtcp` (or a lone rtp port) from a Transport header.
         */
        fun parseServerRtcpPort(transport: String): Int {
            val match = Regex(
                "server_port=(\\d+)(?:-(\\d+))?",
                RegexOption.IGNORE_CASE,
            ).find(transport) ?: return -1
            val rtcp = match.groupValues[2].ifEmpty { return -1 }
            return rtcp.toIntOrNull()?.takeIf { it in 1..65535 } ?: -1
        }

        private fun parameterName(line: String): String {
            val trimmed = line.trim()
            if (trimmed.isEmpty()) {
                return ""
            }
            val colon = trimmed.indexOf(':')
            return if (colon >= 0) trimmed.substring(0, colon).trim() else trimmed
        }
    }
}


