package me.trinitrix.mirax.wfd.rtsp

import android.util.Log
import me.trinitrix.mirax.session.H264Level51
import me.trinitrix.mirax.session.VideoMode
import me.trinitrix.mirax.wfd.UibcPackets
import java.nio.charset.StandardCharsets
import java.util.Locale

/**
 * Wi-Fi Display RTSP sink session from M1 through PLAY.
 *
 * Host-testable protocol state machine. Does not touch frozen/tile/handle UI.
 * Parses the source UIBC port when touch was offered. Does not open the socket.
 */
class RtspSinkSession(
    private val capabilities: WfdCapabilityTable,
    private val rtpPort: Int = WfdVideoFormatCodec.RTP_PORT,
    private val clockMs: () -> Long = System::currentTimeMillis,
) {
    private var localCseq: Int = 1
    private var outstandingCseq: Int = -1
    private var outstandingMethod: String = ""
    private var outstandingAtMs: Long = -1L
    private var outstandingKind: String = ""
    /** One deferred source trigger; bounded single slot, cleared on commit or expiry. */
    private var deferredTrigger: String? = null
    /**
     * Reentrant monitor around every read/write of the single outgoing
     * transaction slot. RTSP replies arrive on the session loop while IDR
     * refreshes are requested from another thread; without this, both can
     * observe a free slot and overwrite each other's exchange.
     */
    private val transactionLock = Any()
    private var presentationUrl: String = ""
    private var sessionId: String = ""
    var state: String = "INIT"
        private set
    var selectedMode: VideoMode? = null
        private set
    var formatChosen: Boolean = false
        private set
    /** TCP port the source asked this sink to dial for UIBC, or -1. */
    var uibcPort: Int = -1
        private set
    private var uibcSettingEnabled = false
    private var sourceUibcSettingReceived = false
    private var uibcEndpointGeneration = 0L
    private var requestedUibcEnableGeneration = -1L

    /** Whether UIBC is enabled on a negotiated endpoint. */
    val uibcEnabled: Boolean
        get() = uibcPort > 0 && uibcSettingEnabled

    /** One negotiated digitizer layout, or null for no digitizer. */
    var uibcHidType: Int? = null
        private set

    /** Keyboard and mouse types explicitly selected over USB by the source. */
    var uibcDesktopHidTypes: Set<Int> = emptySet()
        private set

    /**
     * Latest microsoft_latency_management_capability value from the source
     * (`low` / `normal` / `high`), or empty before the first SET_PARAMETER.
     */
    var latencyMode: String = ""
        private set

    /**
     * Latest microsoft_audio_mute state from the source, or false before first SET_PARAMETER.
     * True means muted; capability advertisement alone ("supported"/"none") stays false.
     */
    var audioMuted: Boolean = false
        private set

    /**
     * Source RTCP UDP port from SETUP Transport `server_port=rtp-rtcp`, or -1
     * when RTCP was not negotiated.
     */
    var rtcpServerPort: Int = -1
        private set

    private var customSelected: Boolean = false
    private var activeRtpPort: Int = rtpPort

    fun rtpPort(): Int = activeRtpPort

    fun rtcpPort(): Int = activeRtpPort + 1

    fun presentationUrl(): String = presentationUrl

    fun sessionId(): String = sessionId

    /** Messages to write, in order, after receiving one complete RTSP message. */
fun handle(message: String?): List<String> {
        synchronized(transactionLock) {
        val out = ArrayList<String>()
        if (message == null) {
            return out
        }
        val normalized = message.replace("\r\n", "\n")
        val split = normalized.indexOf("\n\n")
        val head = if (split >= 0) normalized.substring(0, split) else normalized
        val body = if (split >= 0) normalized.substring(split + 2) else ""
        val lines = head.split("\n")
        if (lines.isEmpty() || lines[0].isEmpty()) {
            return out
        }
        val start = lines[0].trim()
        val cseq = headerInt(lines, "CSeq")
        if (start.startsWith("RTSP/1.0")) {
            handleResponse(start, lines, out)
            return out
        }
        val sp1 = start.indexOf(' ')
        val sp2 = if (sp1 < 0) -1 else start.indexOf(' ', sp1 + 1)
        if (sp1 < 0 || sp2 < 0) {
            return out
        }
        val method = start.substring(0, sp1)
        when (method) {
            "OPTIONS" -> {
                out.add(
                    response(
                        cseq,
                        "Public: org.wfa.wfd1.0, SETUP, TEARDOWN, PLAY, PAUSE, GET_PARAMETER, SET_PARAMETER\r\n",
                        "",
                    ),
                )
                if (state == "INIT" && outstandingCseq < 0) {
                    out.add(request("OPTIONS", "*", "Require: org.wfa.wfd1.0\r\n", ""))
                    state = "WAIT_M2"
                }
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
                        if (state != "PLAYING" && formatChosen) {
                            state = "CONFIGURED"
                        }
                    }
                    hasOutstandingTransaction() -> deferTrigger(trigger)
                    else -> dispatchTrigger(trigger, out)
                }
            }
            "TEARDOWN" -> {
                abandonDeferredTrigger("incoming TEARDOWN")
                out.add(response(cseq, "", ""))
                state = "TEARDOWN"
            }
            else -> out.add(response(cseq, "", ""))
        }
        return out
        }
    }

    fun requestIdr(): String {
        synchronized(transactionLock) {
        if (state != "PLAYING" || hasOutstandingTransaction()) {
            return ""
        }
        return idrRequest()
        }
    }

    /**
     * Build one local TEARDOWN request while PLAYING and the wire is free.
     *
     * Best-effort user disconnect; caller writes without waiting for a reply.
     *
     * @return TEARDOWN wire bytes, or empty when not PLAYING or wire busy.
     */
    fun requestLocalTeardown(): String {
        synchronized(transactionLock) {
        if (state != "PLAYING" || hasOutstandingTransaction()) {
            return ""
        }
        return teardownRequest()
        }
    }

    /** WFD v2.1 section 6.5: exchange expiry terminates the session. */
    fun checkExchangeTimeout(): Boolean {
        synchronized(transactionLock) {
        if (outstandingCseq < 0) {
            return false
        }
        if (outstandingAtMs < 0 || clockMs() - outstandingAtMs < TRANSACTION_TIMEOUT_MS) {
            return false
        }
        outstandingCseq = -1
        outstandingMethod = ""
        outstandingKind = ""
        outstandingAtMs = -1L
        abandonDeferredTrigger("exchange timeout")
        state = "ERROR"
        Log.w(TAG, "RTSP exchange timeout")
        return true
        }
    }

    /**
     * Ask the source to switch microsoft latency role (`low` / `normal` / `high`).
     *
     * Windows normally pushes this sink-ward; sending it sink-ward after PLAY is a
     * best-effort nudge toward interactive encode when UIBC is active.
     */
    fun requestLatencyMode(mode: String): String {
        synchronized(transactionLock) {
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
    }

    /**
     * Send the M15 request (WFD §6.4.15) telling the source UIBC is enabled.
     *
     * Windows only sends this itself when the user toggles the Win+K checkbox
     * mid-session; when it is already checked at cast time neither side sends
     * it, and the source never activates HIDC processing. The sink sends it
     * once PLAY is active and the source has advertised its UIBC port but no
     * explicit input setting. A TCP connection is not an M15 precondition.
     */
    fun requestUibcEnable(): String {
        synchronized(transactionLock) {
            if (state != "PLAYING" || hasOutstandingTransaction() || uibcPort <= 0 ||
                sourceUibcSettingReceived || uibcEnabled
            ) return ""
            val url = presentationUrl.ifEmpty { "rtsp://localhost/wfd1.0" }
            Log.i(TAG, "requesting sink M15 enable port=$uibcPort")
            requestedUibcEnableGeneration = uibcEndpointGeneration
            return request(
                "SET_PARAMETER",
                url,
                "Content-Type: text/parameters\r\n",
                "wfd_uibc_setting: enable\r\n",
                kind = "uibc-enable",
            )
        }
    }

    private fun handleResponse(start: String, lines: List<String>, out: MutableList<String>) {
        val code = statusCode(start)
        val cseq = headerInt(lines, "CSeq")
        if (cseq != outstandingCseq) {
            return
        }
        if (clockMs() - outstandingAtMs >= TRANSACTION_TIMEOUT_MS) {
            // WFD 6.5: late matching response — abort exchange, treat as timeout.
            outstandingCseq = -1
            outstandingMethod = ""
            outstandingKind = ""
            outstandingAtMs = -1L
            abandonDeferredTrigger("late matching response")
            state = "ERROR"
            Log.w(TAG, "RTSP late response timeout")
            return
        }
        outstandingCseq = -1
        val method = outstandingMethod
        val kind = outstandingKind
        outstandingMethod = ""
        outstandingKind = ""
        outstandingAtMs = -1L
        if (code < 200 || code >= 300) {
            // A rejected sink M15 enable must not kill PLAY; the source simply
            // declined UIBC and the session keeps streaming without touch.
            if (kind == "uibc-enable") {
                Log.i(TAG, "sink M15 enable rejected code=$code")
                replayDeferredTrigger(out)
                return
            }
            abandonDeferredTrigger("rejected reply code=$code")
            state = "ERROR"
            return
        }
        if (kind == "uibc-enable" && requestedUibcEnableGeneration == uibcEndpointGeneration &&
            !sourceUibcSettingReceived && uibcPort > 0
        ) {
            uibcSettingEnabled = true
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

        replayDeferredTrigger(out)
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
                    if (mode != null && admitSelectedMode(mode)) {
                        customSelected = true
                    }
                }
                "microsoft_video_formats" -> {
                    val mode = WfdVideoFormatCodec.fromMicrosoftBitmapValue(value)
                    if (mode != null && admitSelectedMode(mode)) {
                        customSelected = true
                    }
                }
                "wfd_video_formats", "wfd2_video_formats", "wfdx_video_formats" -> {
                    if (!customSelected) {
                        val mode = WfdVideoFormatCodec.fromBitmapValue(value)
                        if (mode != null) {
                            admitSelectedMode(mode)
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
                    if (value == "enable" || value == "disable") {
                        sourceUibcSettingReceived = true
                        uibcSettingEnabled = value == "enable" && capabilities.interactiveHints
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
                "microsoft_audio_mute" -> {
                    val normalized = value.lowercase(Locale.US)
                    audioMuted = normalized == "mute" || normalized == "muted" ||
                        normalized == "on" || normalized == "true" || normalized == "1"
                }
                "microsoft_format_change_capability",
                -> {
                    // Accepted; does not change picture size.
                }
            }
        }
        return trigger
    }

    /**
     * Admit one source-selected mode inside the advertised set and decoder limits.
     *
     * The reply stays 200 OK; only selection is gated, so PLAY can still proceed on the old mode.
     *
     * @return true only when [mode] was admitted as the new selection
     */
    private fun admitSelectedMode(mode: VideoMode): Boolean {
        if (mode !in capabilities.modes) {
            Log.w(TAG, "source selected ${mode.width}x${mode.height}@${mode.refreshHz} not in advertised set, ignoring")
            return false
        }
        if (!H264Level51.fits(mode)) {
            Log.w(TAG, "source selected ${mode.width}x${mode.height}@${mode.refreshHz} exceeds Level 5.1, ignoring")
            return false
        }
        selectedMode = mode
        formatChosen = true
        return true
    }

    /** Select only the USB HIDC types that both ends offered. */
    private fun applyUibc(value: String) {
        if (!capabilities.interactiveHints) return
        val normalized = value.lowercase(Locale.US)
        val fields = normalized.split(';').mapNotNull { field ->
            val (name, fieldValue) = field.split('=', limit = 2).takeIf { it.size == 2 } ?: return@mapNotNull null
            name.trim() to fieldValue.trim()
        }.toMap()
        if (normalized == "none" || fields["port"] == "none" ||
            fields["input_category_list"] == "none" || fields["hidc_cap_list"] == "none"
        ) {
            uibcPort = -1
            uibcHidType = null
            uibcDesktopHidTypes = emptySet()
            uibcSettingEnabled = false
            // Revoke M15 authorization without freeing the RTSP transaction slot.
            uibcEndpointGeneration++
            Log.i(TAG, "uibc capability withdrawn")
            return
        }
        val port = fields["port"]?.toIntOrNull()?.takeIf { it in 1..65535 } ?: return
        val hidc = fields["input_category_list"]?.split(',')?.any { it.trim() == "hidc" } != false
        val list = fields["hidc_cap_list"]
        val usbDevices = if (hidc) list.orEmpty().split(',').mapNotNull { device ->
            val tokens = device.split('/', limit = 2)
            tokens.first().trim().takeIf { tokens.getOrNull(1)?.trim() == "usb" }
        } else emptyList()

        uibcHidType = when {
            // Keep the verified type-2 layout when the source offers both touch types.
            "singletouch" in usbDevices -> UibcPackets.HID_SINGLE_TOUCH
            "multitouch" in usbDevices || (hidc && list == null) -> UibcPackets.HID_MULTI_TOUCH
            else -> null
        }
        uibcDesktopHidTypes = buildSet {
            if ("keyboard" in usbDevices) add(UibcPackets.HID_KEYBOARD)
            if ("mouse" in usbDevices) add(UibcPackets.HID_MOUSE)
        }
        uibcPort = if (uibcHidType != null || uibcDesktopHidTypes.isNotEmpty()) port else -1
        Log.i(TAG, "uibc capability port=$uibcPort hidType=$uibcHidType desktop=$uibcDesktopHidTypes enabled=$uibcEnabled")
    }

    /**
     * True while a sink-initiated RTSP request still owns the control slot.
     *
     * An expired exchange must not free the slot for another request.
     */
    private fun hasOutstandingTransaction(): Boolean {
        return checkExchangeTimeout() || outstandingCseq >= 0
    }


    /**
     * Emit one admitted source trigger.
     *
     * PAUSE is intentionally uncommitted here: its state advances only when
     * the matching 2xx reply arrives, so a rejected PAUSE cannot strand the
     * session in a state the source never confirmed.
     */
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

    /**
     * Hold one source trigger while a sink request owns the wire.
     *
     * Capacity is exactly one slot: the first trigger is kept and any further
     * trigger is refused and logged rather than queued, so the deferral can never
     * grow. The owning exchange keeps its original deadline; deferring never
     * extends it.
     */
    private fun deferTrigger(trigger: String) {
        if (deferredTrigger != null) {
            Log.w(TAG, "RTSP trigger refused, deferral slot busy: $trigger")
            return
        }
        deferredTrigger = trigger
        Log.i(TAG, "RTSP trigger deferred behind current exchange: $trigger")
    }

    /** End a deferred trigger with one explicit reason; never silently dropped. */
    private fun abandonDeferredTrigger(reason: String) {
        val abandoned = deferredTrigger ?: return
        deferredTrigger = null
        Log.w(TAG, "RTSP deferred trigger terminated ($reason): $abandoned")
    }

    /**
     * Replay the one deferred trigger once the wire is free.
     *
     * Used by both the success path and the M15-rejection path so a
     * refused UIBC enable can never leave the slot occupied forever.
     */
    private fun replayDeferredTrigger(out: MutableList<String>) {
        if (outstandingCseq >= 0) return
        val deferred = deferredTrigger ?: return
        deferredTrigger = null
        dispatchTrigger(deferred, out)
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
        /** Source triggers that require the single outgoing transaction slot. */
        private val OUTGOING_TRIGGERS = setOf("SETUP", "PLAY", "PAUSE", "TEARDOWN")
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


