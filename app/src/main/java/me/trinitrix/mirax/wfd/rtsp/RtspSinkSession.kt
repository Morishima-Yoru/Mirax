package me.trinitrix.mirax.wfd.rtsp

import android.os.SystemClock
import android.util.Log
import me.trinitrix.mirax.session.VideoMode
import me.trinitrix.mirax.wfd.PlaybackLatencyRole
import me.trinitrix.mirax.wfd.PlaybackTelemetry
import me.trinitrix.mirax.wfd.UibcPackets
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
internal class RtspSinkSession(
    private val capabilities: WfdCapabilityTable,
    private val rtpPort: Int = WfdVideoFormatCodec.RTP_PORT,
    private val clockMs: () -> Long = SystemClock::elapsedRealtime,
    private val telemetry: PlaybackTelemetry? = null,
) {
    private var localCseq: Int = 1
    private var outstandingCseq: Int = -1
    private var outstandingMethod: String = ""
    private var outstandingAtMs: Long = -1L
    private var outstandingKind: String = ""
    private var deferredTrigger: String? = null
    private var presentationUrl: String = ""
    private var sessionId: String = ""
    private var playAccepted = false
    private var keepAliveTimeoutMs = DEFAULT_KEEPALIVE_TIMEOUT_MS
    private var lastKeepAliveAtMs: Long = -1L
    private var sourceQueriedBitrate = false
    private var bitrateDisabled = false
    private var requestedBitrateBps = capabilities.advertisedMaxBitrateBps
    private var lastBitrateFeedback: RtcpReporter.Feedback? = null
    private var lastBitrateFlushMs: Long? = null
    private var cleanBitrateIntervals = 0
    /** Latest M4 video selection received during PLAY, consumed by the AVC bound-mode handoff. */
    @Volatile
    private var runtimeSelectedMode: VideoMode? = null

    /** Immutable terminal failure evidence once the session reaches `ERROR`, else null. */
    private var terminalFailure: RtspFailure? = null
    private var state: String = "INIT"
    private var selectedMode: VideoMode? = null
    private var formatChosen: Boolean = false
    /** TCP port the source asked this sink to dial for UIBC, or -1. */
    private var uibcPort: Int = -1

    /** Latest source microsoft_audio_mute state; true silences audio, capability tokens stay false. */
    private var audioMuted: Boolean = false
    private var uibcSettingEnabled = false
    private var sourceUibcSettingReceived = false
    private var uibcEndpointGeneration = 0L
    private var requestedUibcEnableGeneration = -1L

    /** HIDC type the source selected: 2 single touch, 3 multi touch. */
    private var uibcHidType: Int? = null

    /** USB keyboard/mouse types explicitly selected by the source. */
    private var uibcDesktopHidTypes: Set<Int> = emptySet()

    /** Applied receiver role, Normal until a selection or a confirmed proposal. */
    private var latencyRole: PlaybackLatencyRole = PlaybackLatencyRole.NORMAL
    private var pendingLatencyRole: PlaybackLatencyRole? = null

    /** Source RTCP UDP port from SETUP Transport `server_port=rtp-rtcp`, or -1. */
    private var rtcpServerPort: Int = -1

    private var activeRtpPort: Int = rtpPort
    private val queuedEffects = ArrayList<RtspEffect>()

    /** Read-only protocol view for diagnostics and protocol tests; never used by the pump. */
    internal val snapshot: RtspSessionSnapshot
        get() = RtspSessionSnapshot(
            state = state,
            selectedMode = selectedMode,
            formatChosen = formatChosen,
            latencyMode = latencyRole.wireValue,
            uibcPort = uibcPort,
            uibcHidType = uibcHidType,
            uibcDesktopHidTypes = uibcDesktopHidTypes,
            uibcEnabled = uibcSettingEnabled,
            rtcpServerPort = rtcpServerPort,
            audioMuted = audioMuted,
            terminalFailure = terminalFailure,
        )

    private data class SessionView(
        val state: String,
        val selectedMode: VideoMode?,
        val audioMuted: Boolean,
        val latencyRole: PlaybackLatencyRole,
        val uibc: RtspUibcState,
        val terminalFailure: RtspFailure?,
    )

    private fun view() = SessionView(
        state = state,
        selectedMode = selectedMode,
        audioMuted = audioMuted,
        latencyRole = latencyRole,
        uibc = RtspUibcState(uibcPort, uibcHidType, uibcDesktopHidTypes, uibcSettingEnabled),
        terminalFailure = terminalFailure,
    )

    private fun effectsSince(before: SessionView): List<RtspEffect> = buildList {
        if (before.audioMuted != audioMuted) add(RtspEffect.AudioMuteChanged(audioMuted))
        val mode = selectedMode
        if (mode != null && before.selectedMode != mode) add(RtspEffect.ModeSelected(mode))
        if (before.latencyRole != latencyRole) add(RtspEffect.LatencyRoleChanged(latencyRole))
        val uibc = RtspUibcState(uibcPort, uibcHidType, uibcDesktopHidTypes, uibcSettingEnabled)
        if (before.uibc != uibc) add(RtspEffect.UibcChanged(uibc))
        val becamePlaying = before.state != "PLAYING" && state == "PLAYING" && playAccepted
        if (becamePlaying) {
            add(
                RtspEffect.PlaybackStarted(
                    mode = selectedMode,
                    localRtpPort = activeRtpPort,
                    localRtcpPort = activeRtpPort + 1,
                    sourceRtcpPort = rtcpServerPort,
                    latencyRole = latencyRole,
                ),
            )
        }
        if (before.state == "PLAYING" && state == "PAUSED") add(RtspEffect.PlaybackPaused)
        if (before.state != "ERROR" && before.state != "TEARDOWN" &&
            (state == "ERROR" || state == "TEARDOWN")
        ) {
            add(
                RtspEffect.SessionEnded(
                    reason = if (state == "TEARDOWN") RtspEndReason.TEARDOWN else RtspEndReason.ERROR,
                    failure = if (state == "ERROR") terminalFailure else null,
                ),
            )
        }
    }

    private fun queueTerminalEffects(before: SessionView) {
        if (before.state == "ERROR" || before.state == "TEARDOWN") return
        effectsSince(before).filterTo(queuedEffects) {
            it is RtspEffect.SessionEnded && it.reason == RtspEndReason.ERROR
        }
    }

    private inline fun <T> recordingTransition(block: () -> T): T {
        val before = view()
        val result = block()
        queueTerminalEffects(before)
        return result
    }

    private fun outcome(before: SessionView, replies: List<String>, acceptedMode: VideoMode? = null): RtspOutcome {
        val effects = ArrayList<RtspEffect>(queuedEffects.size + 1)
        effects.addAll(queuedEffects)
        queuedEffects.clear()
        effects.addAll(effectsSince(before))
        return RtspOutcome(replies, effects, acceptedMode)
    }

    /**
     * Drains terminal effects queued by a command that expired the exchange
     * deadline after the last exchange outcome.
     */
    internal fun takeQueuedEffects(): List<RtspEffect> =
        if (queuedEffects.isEmpty()) emptyList() else queuedEffects.toList().also { queuedEffects.clear() }

    /**
     * Messages to write, in order, and ordered effects after receiving one
     * complete RTSP message.
     */
    fun handle(message: String?): RtspOutcome {
        val before = view()
        val out = ArrayList<String>()
        val accepted = if (message == null || state == "ERROR" || (state == "TEARDOWN" && outstandingCseq < 0)) {
            null
        } else {
            process(message, out)
        }
        return outcome(before, out, accepted)
    }

    private fun process(message: String, out: MutableList<String>): VideoMode? {
        var selectedByMessage: VideoMode? = null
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
            if (cseq < 0) {
                out.add(response(0, "", "", "400 Bad Request", includeCSeq = false))
                return null
            }
            out.add(response(cseq, "", ""))
            clearOutstandingTransaction()
            cancelDeferredTrigger("source TEARDOWN")
            state = "TEARDOWN"
            return null
        }
        if (checkExchangeTimeout()) return null
        if (start.startsWith("RTSP/1.0")) {
            handleResponse(start, cseq, lines, out)
            if (state != "ERROR") releaseDeferredTrigger(out)
            return null
        }
        if (method.isEmpty() || state == "TEARDOWN") return null
        if (cseq < 0) {
            out.add(response(0, "", "", "400 Bad Request", includeCSeq = false))
            return null
        }
        when (method) {
            "OPTIONS" -> {
                releaseDeferredTrigger(out)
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
                releaseDeferredTrigger(out)
                if (state == "PLAYING" && playAccepted) {
                    lastKeepAliveAtMs = clockMs()
                }
                out.add(response(cseq, "Content-Type: text/parameters\r\n", getParameterBody(body)))
                if (state == "INIT" || state == "WAIT_M2") {
                    state = "CAPABILITIES"
                }
            }
            "SET_PARAMETER" -> when (val applied = applyParameters(body)) {
                is AppliedParameters.Invalid ->
                    out.add(response(cseq, "", "", "451 Parameter Not Understood"))
                is AppliedParameters.Valid -> {
                    val trigger = applied.trigger
                    selectedByMessage = applied.acceptedMode
                    releaseDeferredTrigger(out)
                    out.add(response(cseq, "", ""))
                    when {
                        trigger !in OUTGOING_TRIGGERS -> {
                            if (!playAccepted && formatChosen) state = "CONFIGURED"
                        }
                        outstandingCseq < 0 -> dispatchTrigger(trigger, out)
                        deferredTrigger == null -> deferredTrigger = trigger
                        else -> Log.w(TAG, "RTSP trigger dropped, deferral slot busy: $trigger")
                    }
                }
            }
            else -> out.add(response(cseq, "", "", "501 Not Implemented"))
        }
        return selectedByMessage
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
    fun requestLocalTeardown(): String = recordingTransition {
        if (state != "PLAYING" || sessionId.isEmpty() || hasOutstandingTransaction()) {
            ""
        } else {
            val teardown = teardownRequest()
            clearOutstandingTransaction()
            state = "TEARDOWN"
            teardown
        }
    }

    fun requestIdr(): String = recordingTransition {
        if (state != "PLAYING" || hasOutstandingTransaction()) {
            ""
        } else {
            idrRequest()
        }
    }

    /** @return Reply and effects for servicing the RTSP deadline or a deferred trigger. */
    internal fun tick(): RtspOutcome {
        val before = view()
        val out = ArrayList<String>()
        if (!checkExchangeTimeout() && deferredTrigger != null && outstandingCseq < 0) {
            releaseDeferredTrigger(out)
        }
        return outcome(before, out)
    }

    /**
     * Regular exchanges expire as specified by WFD v2.1 section 6.5, and an
     * active PLAY without a source M16 GET_PARAMETER expires at the negotiated
     * keep-alive timeout (60 s default per section 6.5.1). A bitrate timeout
     * only disables bitrate control; [handle] or [tick] releases any deferred trigger.
     *
     * @return True only if expiry terminated the session.
     */
    internal fun checkExchangeTimeout(): Boolean {
        if (outstandingCseq >= 0) {
            val bitrate = outstandingKind == BITRATE_REQUEST
            val timeoutMs = if (bitrate) BITRATE_TIMEOUT_MS else TRANSACTION_TIMEOUT_MS
            if (outstandingAtMs >= 0 && clockMs() - outstandingAtMs >= timeoutMs) {
                val timedOutMethod = outstandingMethod
                val timedOutCseq = outstandingCseq
                val timedOutAtMs = outstandingAtMs
                clearOutstandingTransaction()
                if (bitrate) {
                    disableBitrate("response timeout")
                } else {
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
            }
        }
        return checkKeepAliveTimeout()
    }

    private fun checkKeepAliveTimeout(): Boolean {
        if (!playAccepted || state != "PLAYING" || lastKeepAliveAtMs < 0L) return false
        if (clockMs() - lastKeepAliveAtMs < keepAliveTimeoutMs) return false
        cancelDeferredTrigger("keepalive timeout")
        state = "ERROR"
        Log.w(TAG, "RTSP keepalive timeout")
        return true
    }

    /**
     * Offers one successfully sent receiver report to the live RTSP pump.
     *
     * @param report Committed RR feedback for the current RTCP route.
     * @param nowNanos Current time on the same monotonic clock as the RR snapshot.
     * @param send Writes and flushes on the owning pump; true only on successful flush.
     * @return True when the flushed decrease was triggered by poor packet loss.
     */
    internal fun offerFeedback(report: RtcpReporter.Feedback, nowNanos: Long, send: (String) -> Boolean): Boolean {
        val before = view()
        val result = offerFeedbackInternal(report, nowNanos, send)
        queueTerminalEffects(before)
        return result
    }

    private fun offerFeedbackInternal(
        report: RtcpReporter.Feedback,
        nowNanos: Long,
        send: (String) -> Boolean,
    ): Boolean {
        if (!canOfferBitrate() || nowNanos - report.snapshotTimeNanos !in 0L..MAX_FEEDBACK_AGE_NANOS) return false
        val previous = lastBitrateFeedback
        if (previous != null && (report.sourceEpoch < previous.sourceEpoch ||
                report.reportOrdinal <= previous.reportOrdinal || report.snapshotTimeNanos < previous.snapshotTimeNanos)
        ) return false
        lastBitrateFeedback = report
        if (previous == null || previous.sourceEpoch != report.sourceEpoch ||
            report.reportOrdinal - previous.reportOrdinal != 1L || !report.hasCompleteInterval
        ) cleanBitrateIntervals = 0
        if (!report.hasCompleteInterval) return false

        // Jitter alone is handled by playout depth; only real packet loss lowers the cap.
        val poorLoss = report.fractionLost >= POOR_LOSS
        val clean = report.fractionLost <= CLEAN_LOSS && report.jitter90kHz <= CLEAN_JITTER_TICKS
        cleanBitrateIntervals = if (clean) minOf(cleanBitrateIntervals + 1, CLEAN_INTERVALS_TO_INCREASE) else 0
        val ceiling = capabilities.advertisedMaxBitrateBps
        val reason: String
        val target = when {
            poorLoss -> {
                reason = "poor_loss"
                maxOf(requestedBitrateBps - BITRATE_DECREASE_BPS, minOf(capabilities.adaptiveBitrateFloorBps, ceiling))
            }
            cleanBitrateIntervals == CLEAN_INTERVALS_TO_INCREASE -> {
                reason = "clean_recovery"
                requestedBitrateBps + minOf(BITRATE_INCREASE_BPS, ceiling - requestedBitrateBps)
            }
            else -> return false
        }
        if (target == requestedBitrateBps ||
            lastBitrateFlushMs?.let { clockMs() - it < BITRATE_COOLDOWN_MS } == true ||
            hasOutstandingTransaction() || !canOfferBitrate()
        ) return false
        val message = request(
            "SET_PARAMETER",
            presentationUrl.ifEmpty { "rtsp://localhost/wfd1.0/streamid=0" },
            "Content-Type: text/parameters\r\n",
            "$MAX_BITRATE_PARAMETER: $target\r\n",
            kind = BITRATE_REQUEST,
        )
        var flushed = false
        try {
            flushed = send(message)
        } finally {
            if (!flushed) clearOutstandingTransaction()
        }
        if (!flushed) return false
        outstandingAtMs = clockMs()
        lastBitrateFlushMs = outstandingAtMs
        requestedBitrateBps = target
        cleanBitrateIntervals = 0
        telemetry?.recordBitrateCap(target, reason)
        Log.i(
            TAG,
            "bitrate_cap target_bps=$target reason=$reason " +
                "fraction_lost=${report.fractionLost} jitter_ticks=${report.jitter90kHz}",
        )
        return poorLoss
    }

    private fun canOfferBitrate(): Boolean =
        state == "PLAYING" && sourceQueriedBitrate && rtcpServerPort > 0 && sessionId.isNotEmpty() && !bitrateDisabled

    private fun disableBitrate(reason: String) {
        bitrateDisabled = true
        Log.w(TAG, "Runtime bitrate disabled: $reason")
    }

    /**
     * Propose a receiver latency role without changing it before confirmation.
     *
     * @param mode Requested wire token: low, normal or high.
     * @return SET_PARAMETER or empty unless the role is valid and PLAY has a free slot.
     */
    fun requestLatencyMode(mode: String): String = recordingTransition {
        if (state != "PLAYING" || hasOutstandingTransaction()) {
            ""
        } else {
            val role = PlaybackLatencyRole.fromWire(mode)
            if (role == null) {
                ""
            } else {
                pendingLatencyRole = role
                val url = presentationUrl.ifEmpty { "rtsp://localhost/wfd1.0" }
                request(
                    "SET_PARAMETER",
                    url,
                    "Content-Type: text/parameters\r\n",
                    "microsoft_latency_management_capability: ${role.wireValue}\r\n",
                    kind = LATENCY_ROLE_REQUEST,
                )
            }
        }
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
    fun requestUibcEnable(): String = recordingTransition {
        if (state != "PLAYING" || hasOutstandingTransaction() || uibcPort <= 0 ||
            sourceUibcSettingReceived || uibcSettingEnabled
        ) {
            ""
        } else {
            val url = presentationUrl.ifEmpty { "rtsp://localhost/wfd1.0" }
            Log.i(TAG, "requesting sink M15 enable port=$uibcPort")
            requestedUibcEnableGeneration = uibcEndpointGeneration
            request(
                "SET_PARAMETER",
                url,
                "Content-Type: text/parameters\r\n",
                "wfd_uibc_setting: enable\r\n",
                kind = "uibc-enable",
            )
        }
    }

    private fun handleResponse(start: String, cseq: Int, lines: List<String>, out: MutableList<String>) {
        if (cseq != outstandingCseq) return
        if (outstandingCseq < 0) {
            // The target treats a missing CSeq with no pending exchange as an error without evidence.
            cancelDeferredTrigger("unexpected response")
            state = "ERROR"
            return
        }
        val kind = outstandingKind
        val optionalProposal = kind == LATENCY_ROLE_REQUEST || kind == BITRATE_REQUEST
        val code = if (optionalProposal) {
            strictStatusCode(start)?.takeIf { it in 200..599 } ?: return
        } else {
            statusCode(start)
        }
        val method = outstandingMethod
        val pendingAtMs = outstandingAtMs
        val proposedRole = pendingLatencyRole
        clearOutstandingTransaction()
        if (code !in 200..299 || (method == "PAUSE" && strictStatusCode(start) == null)) {
            if (kind == "uibc-enable" || optionalProposal) {
                if (kind == BITRATE_REQUEST) {
                    disableBitrate("rejected code=$code")
                } else {
                    Log.i(TAG, "Optional RTSP $kind rejected code=$code")
                }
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
        if (kind == "uibc-enable" && requestedUibcEnableGeneration == uibcEndpointGeneration &&
            !sourceUibcSettingReceived && uibcPort > 0
        ) {
            uibcSettingEnabled = true
            Log.i(TAG, "sink M15 enable accepted port=$uibcPort")
        }
        if (state == "PLAYING" && proposedRole != null) latencyRole = proposedRole
        when (method) {
            "OPTIONS" -> state = "READY"
            "SETUP" -> {
                val sessionHeader = headerValue(lines, "Session")
                sessionId = headerToken(lines, "Session")
                if (sessionId.isEmpty()) {
                    Log.w(TAG, "SETUP response missing Session; aborting before PLAY")
                    cancelDeferredTrigger("SETUP missing Session")
                    state = "ERROR"
                    return
                }
                keepAliveTimeoutMs = parseSessionTimeoutMs(sessionHeader)
                rtcpServerPort = parseServerRtcpPort(headerValue(lines, "Transport"))
                state = "READY_TO_PLAY"
                out.add(playRequest())
            }
            "PLAY" -> {
                playAccepted = true
                state = "PLAYING"
                lastKeepAliveAtMs = clockMs()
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
                out.add(request("PAUSE", url, "", ""))
            }
        }
    }

    private fun releaseDeferredTrigger(out: MutableList<String>) {
        if (outstandingCseq >= 0 || state == "TEARDOWN" || state == "ERROR") return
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
        return request("PLAY", url, "", "")
    }

    private fun teardownRequest(): String {
        val url = presentationUrl.ifEmpty { "rtsp://localhost/wfd1.0/streamid=0" }
        return request("TEARDOWN", url, "", "")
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
                MAX_BITRATE_PARAMETER -> {
                    askedMaxBitrate = true
                    if (!playAccepted && outstandingMethod != "PLAY") sourceQueriedBitrate = true
                }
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
        // The interactive M3 offer includes both fields even without an explicit query.
        if (capabilities.interactiveHints) {
            if (!askedMaxBitrate) {
                appendParam(
                    sb,
                    MAX_BITRATE_PARAMETER,
                    capabilities.valueFor(MAX_BITRATE_PARAMETER),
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

    private sealed class AppliedParameters {
        data class Valid(val trigger: String, val acceptedMode: VideoMode?) : AppliedParameters()
        object Invalid : AppliedParameters()
    }

    private fun applyParameters(body: String): AppliedParameters {
        val parsed = body.split("\n").mapNotNull { raw ->
            val line = raw.trim()
            if (line.isEmpty()) return@mapNotNull null
            val colon = line.indexOf(':')
            val name = if (colon < 0) line else line.substring(0, colon).trim()
            val value = if (colon < 0) "" else line.substring(colon + 1).trim()
            name to value
        }
        val videoFields = parsed
            .filter { it.first in WfdVideoFormatCodec.videoSelectionFields }
            .map { it.first to it.second }
        val selectedVideo = if (videoFields.isNotEmpty()) {
            capabilities.selectVideoMode(videoFields)
        } else {
            null
        }
        if (videoFields.isNotEmpty() && selectedVideo == null) {
            Log.w(TAG, "Rejecting invalid, conflicting or unoffered M4 video selection")
            return AppliedParameters.Invalid
        }
        val rawTrigger = parsed.lastOrNull { it.first == "wfd_trigger_method" }?.second
        val trigger = rawTrigger?.trim()?.uppercase(Locale.US).orEmpty()
        if (trigger.isNotEmpty() && trigger !in OUTGOING_TRIGGERS) {
            Log.w(TAG, "Rejecting unknown wfd_trigger_method: $rawTrigger")
            return AppliedParameters.Invalid
        }
        for ((name, value) in parsed) {
            when (name) {
                "wfd_presentation_URL" -> {
                    val tokens = value.split(Regex("\\s+"))
                    if (tokens.isNotEmpty() && tokens[0].startsWith("rtsp://")) {
                        presentationUrl = tokens[0]
                    }
                }
                "wfd_uibc_setting" -> {
                    if (value == "enable" || value == "disable") {
                        sourceUibcSettingReceived = true
                        uibcSettingEnabled = value == "enable"
                    }
                    Log.i(TAG, "uibc setting=$value enabled=$uibcSettingEnabled port=$uibcPort")
                }
                "wfd_client_rtp_ports" -> {
                    val port = firstPort(value)
                    if (port > 0) {
                        activeRtpPort = port
                    }
                }
                "wfd_uibc_capability" -> applyUibc(value)
                "microsoft_latency_management_capability" -> {
                    val role = PlaybackLatencyRole.fromWire(value)
                    if (role != null) {
                        latencyRole = role
                        pendingLatencyRole = null
                    }
                }
                "microsoft_audio_mute" -> {
                    val normalized = value.lowercase(Locale.US)
                    audioMuted = normalized == "mute" || normalized == "muted" ||
                        normalized == "on" || normalized == "true" || normalized == "1"
                }
                "microsoft_format_change_capability" -> {
                    // Accepted; does not change picture size.
                }
            }
        }
        var acceptedMode: VideoMode? = null
        if (selectedVideo != null) {
            if (!playAccepted) {
                selectedMode = selectedVideo
                formatChosen = true
                acceptedMode = selectedVideo
            } else {
                runtimeSelectedMode = selectedVideo
            }
        }
        return AppliedParameters.Valid(trigger, acceptedMode)
    }

    /**
     * Resolves a mid-PLAY SPS geometry change without VUI timing against the latest
     * M4 selection. Windows sources omit VUI timing, so the bound picture cannot
     * verify Hz from SPS alone.
     *
     * @param width SPS visible width
     * @param height SPS visible height
     * @return the selected mode when its geometry matches, otherwise null
     */
    fun runtimeSelectedModeFor(width: Int, height: Int): VideoMode? =
        runtimeSelectedMode?.takeIf { it.width == width && it.height == height }

    /**
     * @return whether a picture-bound runtime mode may replace the active PLAY mode
     */
    fun acceptsAvcPictureMode(mode: VideoMode): RtspModeDecision {
        if (state != "PLAYING" || !playAccepted || mode.refreshHz !in 1..60 ||
            !me.trinitrix.mirax.session.H264Level51.fits(mode) || !capabilities.admitsFrozenMode(mode)
        ) return RtspModeDecision(false)
        val changed = selectedMode != mode
        selectedMode = mode
        formatChosen = true
        if (runtimeSelectedMode == mode) runtimeSelectedMode = null
        return RtspModeDecision(true, if (changed) RtspEffect.ModeSelected(mode) else null)
    }

    /** Select only the USB HIDC types that both ends offered. */
    private fun applyUibc(value: String) {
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

        val hidType = when {
            // Keep the verified type-2 layout when the source offers both touch types.
            "singletouch" in usbDevices -> UibcPackets.HID_SINGLE_TOUCH
            "multitouch" in usbDevices || (hidc && list == null) -> UibcPackets.HID_MULTI_TOUCH
            else -> null
        }
        val desktop = buildSet {
            if ("keyboard" in usbDevices) add(UibcPackets.HID_KEYBOARD)
            if ("mouse" in usbDevices) add(UibcPackets.HID_MOUSE)
        }
        val nextPort = if (hidType != null || desktop.isNotEmpty()) port else -1
        if (nextPort != uibcPort || hidType != uibcHidType || desktop != uibcDesktopHidTypes) {
            uibcEndpointGeneration++
        }
        uibcPort = nextPort
        uibcHidType = hidType
        uibcDesktopHidTypes = desktop
        Log.i(TAG, "uibc capability port=$uibcPort hidType=$uibcHidType desktop=$desktop enabled=$uibcSettingEnabled")
    }

    /**
     * True while another RTSP exchange owns or is next to use the control slot.
     */
    private fun hasOutstandingTransaction(): Boolean =
        checkExchangeTimeout() || outstandingCseq >= 0 || deferredTrigger != null

    private fun clearOutstandingTransaction() {
        outstandingCseq = -1
        outstandingMethod = ""
        outstandingKind = ""
        outstandingAtMs = -1L
        pendingLatencyRole = null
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
        if (sessionId.isNotEmpty()) {
            sb.append("Session: ").append(sessionId).append("\r\n")
        }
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

    private fun response(
        cseq: Int,
        extraHeaders: String,
        body: String,
        status: String = "200 OK",
        includeCSeq: Boolean = true,
    ): String {
        val sb = StringBuilder()
        sb.append("RTSP/1.0 ").append(status).append("\r\n")
        if (includeCSeq) {
            sb.append("CSeq: ").append(cseq).append("\r\n")
        }
        if (sessionId.isNotEmpty()) {
            sb.append("Session: ").append(sessionId).append("\r\n")
        }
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

    companion object {
        private const val DEFAULT_KEEPALIVE_TIMEOUT_MS = 60_000L
        private const val TRANSACTION_TIMEOUT_MS = 5_000L
        private const val LATENCY_ROLE_REQUEST = "latency-role"
        private const val BITRATE_REQUEST = "runtime-bitrate"
        private const val BITRATE_TIMEOUT_MS = 500L
        private const val MAX_BITRATE_PARAMETER = "microsoft_max_bitrate"
        private const val BITRATE_COOLDOWN_MS = 2_000L
        private const val MAX_FEEDBACK_AGE_NANOS = 1_000_000_000L
        private const val POOR_LOSS = 13
        private const val CLEAN_LOSS = 2
        private const val CLEAN_JITTER_TICKS = 720u
        private const val CLEAN_INTERVALS_TO_INCREASE = 6
        private const val BITRATE_DECREASE_BPS = 4_000_000L
        private const val BITRATE_INCREASE_BPS = 1_000_000L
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
         * Parses `timeout=<seconds>` from a Session header value, else WFD's 60 s default.
         *
         * @param sessionHeader Raw `Session` header value, without the header name.
         * @return Keep-alive timeout in milliseconds.
         */
        internal fun parseSessionTimeoutMs(sessionHeader: String): Long {
            val match = Regex("(?:^|;)\\s*timeout=(\\d+)\\s*(?=;|$)", RegexOption.IGNORE_CASE)
                .find(sessionHeader) ?: return DEFAULT_KEEPALIVE_TIMEOUT_MS
            val seconds = match.groupValues[1].toLongOrNull() ?: return DEFAULT_KEEPALIVE_TIMEOUT_MS
            if (seconds !in 1L..86_400L) return DEFAULT_KEEPALIVE_TIMEOUT_MS
            return seconds * 1_000L
        }

        /** @return The RTCP port from a valid Transport `server_port=rtp-rtcp` pair, or -1. */
        fun parseServerRtcpPort(transport: String): Int {
            val match = Regex(
                "(?:^|;)\\s*server_port=([0-9]+)-([0-9]+)\\s*(?=;|$)",
                RegexOption.IGNORE_CASE,
            ).find(transport) ?: return -1
            val rtp = match.groupValues[1].toIntOrNull()?.takeIf { it in 1..65535 } ?: return -1
            return match.groupValues[2].toIntOrNull()?.takeIf { it in 1..65535 && it != rtp } ?: -1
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


