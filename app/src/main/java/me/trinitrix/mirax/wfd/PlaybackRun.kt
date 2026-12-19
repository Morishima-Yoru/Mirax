package me.trinitrix.mirax.wfd

import android.util.Log
import java.io.Closeable
import java.io.OutputStream
import java.net.SocketTimeoutException
import java.nio.charset.StandardCharsets
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import me.trinitrix.mirax.session.SessionAction
import me.trinitrix.mirax.session.VideoMode
import me.trinitrix.mirax.wfd.rtsp.MpegTsDepacketizer
import me.trinitrix.mirax.wfd.rtsp.NegotiationTrace
import me.trinitrix.mirax.wfd.rtsp.RtspEffect
import me.trinitrix.mirax.wfd.rtsp.RtspEndReason
import me.trinitrix.mirax.wfd.rtsp.RtspFailure
import me.trinitrix.mirax.wfd.rtsp.RtspMessageBuffer
import me.trinitrix.mirax.wfd.rtsp.RtspOutcome
import me.trinitrix.mirax.wfd.rtsp.RtspSinkSession
import me.trinitrix.mirax.wfd.rtsp.RtspUibcState
import me.trinitrix.mirax.wfd.rtsp.WfdCapabilityTable
import me.trinitrix.mirax.wfd.rtsp.WfdRtpReader
import me.trinitrix.mirax.wfd.rtsp.terminalFailureToForward

/**
 * Writes one source exchange in wire order. A failed write or flush must not publish an offer.
 *
 * @param message Complete inbound control message.
 * @param output Current connection's control stream.
 * @param trace Optional observation for this socket's complete exchanges.
 * @param stillOwned Whether this connection still owns the write path.
 * @param noteReply Existing diagnostics for each attempted reply.
 * @return The applied outcome, or null when ownership or a write failed.
 */
internal inline fun RtspSinkSession.replyAndFlush(
    message: String,
    output: OutputStream,
    trace: NegotiationTrace?,
    stillOwned: () -> Boolean = { true },
    crossinline noteReply: (String) -> Unit,
): RtspOutcome? {
    try {
        trace?.beginExchange(message)
        val outcome = handle(message)
        for (reply in outcome.replies) {
            if (!stillOwned()) {
                trace?.discard()
                return null
            }
            noteReply(reply)
            output.write(reply.toByteArray(StandardCharsets.US_ASCII))
        }
        output.flush()
        if (!stillOwned()) {
            trace?.discard()
            return null
        }
        trace?.record(message, outcome.replies, outcome.acceptedMode)
        for (effect in outcome.effects) {
            when (effect) {
                is RtspEffect.PlaybackStarted -> trace?.observeState("PLAYING")
                is RtspEffect.SessionEnded -> trace?.observeState(
                    if (effect.reason == RtspEndReason.TEARDOWN) "TEARDOWN" else "ERROR",
                )
                else -> Unit
            }
        }
        return outcome
    } catch (failure: Throwable) {
        // A SET may already have been acknowledged before a follow-up SETUP fails.
        trace?.discard()
        throw failure
    }
}

/**
 * One PLAY runtime: the RTSP pump, admitted media route, decoder/audio/UIBC
 * attachment, power policy and teardown order for a single connected socket.
 *
 * Created by [SinkConnectionController] once a dial succeeds; the controller
 * shell keeps group patrol, offer freezing and session-history routing.
 */
internal class PlaybackRun(
    private val runToken: SinkRunToken,
    private val socket: PlaybackSocket,
    private val offerProvider: () -> PlaybackOffer?,
    private val adapters: PlaybackAdapters,
    private val host: PlaybackHost,
    private val groupWatch: PlaybackGroupWatch,
    private val signals: PlaybackSignals,
) {
    /** The original pump may close only its own socket after local retirement. */
    private data class LocalEnd(val sequence: Long, val deadlineMs: Long)

    /** Published together so the pump cannot pair this PLAY with a replacement's feedback. */
    private class MediaRoute(val rtp: PlaybackUdpSocket, val rtcp: PlaybackRtcp?)

    /** Only the socket reader mutates the session or writes to its stream. */
    private class PlayState(
        val session: RtspSinkSession,
        val output: OutputStream,
        val runToken: SinkRunToken,
        val socket: PlaybackSocket,
    ) {
        val requestedIdr = AtomicLong()
        var flushedIdr = 0L
        var uibcEnableSent = false
        var lowRoleSent = false
        @Volatile var media: MediaRoute? = null
        @Volatile var selectedMode: VideoMode? = null
        @Volatile var latencyRole: PlaybackLatencyRole = PlaybackLatencyRole.NORMAL
        @Volatile var uibc: RtspUibcState = RtspUibcState.NONE
        @Volatile var audioMuted: Boolean = false
        @Volatile var playing: Boolean = false
        @Volatile var reachedPlay: Boolean = false
        @Volatile var ended: RtspEndReason? = null
        @Volatile var endFailure: RtspFailure? = null
        val lastTouchIdleIdrMs = AtomicInteger(0)
        val lastUibcActivityMs = AtomicInteger(0)
        @Volatile var end: LocalEnd? = null
        @Volatile var power: PlaybackPower? = null
    }

    private val stateRef = AtomicReference<PlayState?>(null)
    private val powerGate = Any()

    /** Interactive UIBC catch-up and decoder nudges address only the installed PLAY state. */
    fun requestIdrForTouch(): Boolean {
        val state = stateRef.get() ?: return false
        val media = state.media ?: return false
        if (!ownsMedia(state, media)) return false
        val now = host.nowMs()
        val nowInt = now.toInt()
        val previousActivity = state.lastUibcActivityMs.getAndSet(nowInt)
        val inputGapMs = if (previousActivity == 0) {
            TOUCH_IDLE_IDR_INPUT_GAP_MS
        } else {
            (nowInt - previousActivity).toLong()
        }
        if (inputGapMs < TOUCH_IDLE_IDR_INPUT_GAP_MS) return false
        val previousIdr = state.lastTouchIdleIdrMs.get()
        if (nowInt - previousIdr < TOUCH_IDLE_IDR_MIN_INTERVAL_MS) return false
        if (!state.lastTouchIdleIdrMs.compareAndSet(previousIdr, nowInt)) return false
        adapters.telemetry.recordIdrReason("touch_idle")
        Log.i(TAG, "idr_request reason=touch_idle")
        state.requestedIdr.incrementAndGet()
        return true
    }

    /** @return True when the decoder requested an IDR through the installed state. */
    fun onDecoderNeedKeyframe(): Boolean {
        val state = stateRef.get() ?: return false
        state.requestedIdr.incrementAndGet()
        return true
    }

    /** Runs the blocking RTSP exchange for this runtime's socket. */
    fun execute(): PlaybackResult {
        if (!registerClient()) {
            closeQuietly(socket)
            return PlaybackResult(false, null, null)
        }
        val offer = offerProvider() ?: run {
            host.clearActiveRun(this)
            closeQuietly(socket)
            return PlaybackResult(false, null, null)
        }
        val capabilities = WfdCapabilityTable(
            offer.modes, offer.preferred, offer.broadcastName, offer.touchEnabled, offer.maxVideoBitrateBps,
        )
        if (offer.touchEnabled) {
            note(
                "interactive offer microsoft_max_bitrate=${capabilities.advertisedMaxBitrateBps} " +
                    "preferred=${offer.preferred?.format() ?: "none"} modes=${offer.modes.size}",
            )
        }
        val session = RtspSinkSession(capabilities, telemetry = adapters.telemetry)
        val trace = host.openTrace(runToken.sequence)
        val buffer = RtspMessageBuffer()
        val chunk = ByteArray(8192)
        val connectedAt = host.nowMs()
        var sawData = false
        var poked = false
        var uibcAdmitted = false
        val uibcHost = socket.remoteAddress?.hostAddress
        var pump: PlayState? = null
        fun groupChanged(): Boolean {
            val relation = groupWatch.poll(host.nowMs()) ?: return false
            return when (relation) {
                SinkGroupRelation.DOWN -> {
                    trace?.observeState("GROUP_DOWN")
                    signals.onGroupDown()
                    true
                }
                SinkGroupRelation.SUPERSEDED -> {
                    trace?.observeState("SUPERSEDED")
                    signals.onSuperseded()
                    true
                }
                SinkGroupRelation.SAME, SinkGroupRelation.UNKNOWN -> false
            }
        }
        try {
            socket.tcpNoDelay = true
            socket.soTimeoutMs = READ_TIMEOUT_MS
            val input = socket.input
            val output = socket.output
            val currentState = PlayState(session, output, runToken, socket)
            pump = currentState
            host.postMain {
                if (ownsClient(currentState)) stateRef.set(currentState)
            }
            fun reconcileUibc() {
                if (!ownsClient(currentState)) return
                val current = currentState.uibc
                val port = current.port
                if (port <= 0) {
                    if (uibcAdmitted) {
                        adapters.uibc.withdrawEndpoint()
                        adapters.uibc.onStatus = null
                        uibcAdmitted = false
                        note("UIBC endpoint withdrawn")
                    }
                    return
                }
                val hostAddress = uibcHost ?: return
                val authorized = adapters.preferences.showPicture()
                if (!uibcAdmitted && !authorized) return
                if (!uibcAdmitted) {
                    note(
                        "UIBC endpoint port=$port hidType=${current.hidType} " +
                            "desktop=${current.desktopHidTypes}",
                    )
                    adapters.uibc.onStatus = { line -> note(line) }
                }
                val endpoint = UibcTouchChannel.Endpoint(
                    host = hostAddress,
                    port = port,
                    hidType = current.hidType,
                    desktopHidTypes = current.desktopHidTypes,
                    physicalSize = offer.displaySize,
                )
                if (!adapters.uibc.admitEndpoint(endpoint, current.enabled, authorized, offer.displaySize)) {
                    return
                }
                uibcAdmitted = true
                currentState.selectedMode?.let { adapters.uibc.setPictureSize(it.width, it.height) }
            }
            loop@ while (ownsClient(currentState)) {
                if (groupChanged()) break@loop
                val n = try {
                    input.read(chunk)
                } catch (_: SocketTimeoutException) {
                    0
                }
                if (!ownsClient(currentState)) break@loop
                if (n == 0) {
                    if (!sawData && !poked && host.nowMs() - connectedAt >= POKE_AFTER_MS) {
                        poked = true
                        writeRequest(currentState, session.requestOptionsPoke(), "OPTIONS")
                    }
                    if (!uibcAdmitted) reconcileUibc()
                    if (!serviceControl(currentState, offer.touchEnabled, trace)) break@loop
                    continue@loop
                }
                if (n < 0) trace?.observeState("EOF")
                if (n < 0) {
                    note("RTSP closed by source")
                    break
                }
                sawData = true
                if (!buffer.append(chunk, n)) {
                    noteWarn("RTSP control message exceeded buffer bound")
                    break@loop
                }
                while (true) {
                    if (!ownsClient(currentState) || groupChanged()) break@loop
                    val message = buffer.next()
                    if (message == null) {
                        if (buffer.failed) {
                            noteWarn("RTSP control message framing rejected")
                            break@loop
                        }
                        break
                    }
                    noteExchange(incoming = true, message = message, preferred = offer.preferred)
                    val outcome = session.replyAndFlush(
                        message,
                        output,
                        trace,
                        { ownsClient(currentState) },
                    ) { reply ->
                        noteExchange(incoming = false, message = reply, preferred = offer.preferred)
                    }
                    if (outcome == null) break@loop
                    applyChangeEffects(currentState, outcome.effects)
                    reconcileUibc()
                    if (!applyPlaybackEffects(currentState, outcome.effects, trace)) break@loop
                }
                // A partial frame and a busy peer must not starve the same control slot.
                if (!serviceControl(currentState, offer.touchEnabled, trace)) break@loop
            }
        } catch (err: Exception) {
            trace?.observeState(if (socket.isClosed) "LOCAL_CLOSE" else "EXCEPTION")
            if (host.ownsRun(runToken)) {
                noteWarn("RTSP session ended", err)
            }
        } finally {
            trace?.observeState(if (socket.isClosed) "LOCAL_CLOSE" else "WORKER_EXIT")
            if (pump?.reachedPlay == true) pump?.let(::sendLocalEnd)
            host.postMain {
                if (host.clearActiveRun(this)) resetPlayback()
            }
            closeQuietly(socket)
            trace?.finish()
        }
        val reachedPlay = pump?.reachedPlay == true
        return PlaybackResult(
            reachedPlay,
            pump?.selectedMode,
            offer.touchEnabled,
            terminalFailureToForward(pump?.endFailure, reachedPlay),
        )
    }

    /**
     * Revokes normal writes from the main thread. A blocked writer must not
     * wait for a read timeout; graceful retirement ends after the local window.
     */
    fun disconnect(graceful: Boolean) {
        val state = stateRef.get()
        if (graceful && state != null && ownsClient(state)) {
            state.end = LocalEnd(host.stopSequence(), host.nowMs() + LOCAL_CLOSE_MS)
            if (!host.postDelayed(LOCAL_CLOSE_MS) { closeQuietly(socket) }) closeQuietly(socket)
        } else {
            closeQuietly(socket)
        }
        host.clearActiveRun(this)
    }

    /** Tears down this run's admitted runtime on main; safe to repeat. */
    fun resetRuntime() = resetPlayback()

    /** A replacement run already owns the active slot; close this socket and clear its media. */
    private fun replacedByNewClient() {
        closeQuietly(socket)
        resetPlayback()
    }

    private fun registerClient(): Boolean {
        val requestLock = Any()
        var cancelled = false
        var accepted = false
        val registered = CountDownLatch(1)
        val posted = host.postMain {
            try {
                var previous: PlaybackRun? = null
                synchronized(requestLock) {
                    if (!cancelled && host.ownsRun(runToken)) {
                        when (val claim = host.claimActiveRun(this)) {
                            is PlaybackClaim.Accepted -> {
                                previous = claim.previous
                                accepted = true
                            }
                            PlaybackClaim.Rejected -> Unit
                        }
                    }
                }
                val oldRun = previous
                if (oldRun != null && oldRun !== this) {
                    oldRun.replacedByNewClient()
                }
            } finally {
                registered.countDown()
            }
        }
        val completed = posted && registered.await(MAIN_CALLBACK_WAIT_MS, TimeUnit.MILLISECONDS)
        return synchronized(requestLock) {
            if (!completed || !accepted || !host.ownsRun(runToken)) {
                cancelled = true
                host.clearActiveRun(this)
                false
            } else {
                true
            }
        }
    }

    private fun ownsClient(state: PlayState): Boolean =
        state.end == null && host.isActiveRun(this) && !socket.isClosed &&
            host.ownsRun(state.runToken) && host.isCurrentOwner(state.runToken.observation)

    /** Reject callbacks and pump intents from a retired client or RTP binding. */
    private fun ownsMedia(state: PlayState, media: MediaRoute): Boolean =
        stateRef.get() === state && state.media === media && !media.rtp.isClosed && ownsClient(state)

    /** Runs only on the original RTSP pump; a busy request leaves its intent pending. */
    private fun serviceControl(state: PlayState, touchEnabled: Boolean, trace: NegotiationTrace?): Boolean {
        val session = state.session
        if (!ownsClient(state)) return false
        val tick = session.tick()
        for (message in tick.replies) {
            if (!writeRequest(state, message, "deferred ${message.substringBefore(' ')}")) return false
        }
        applyChangeEffects(state, tick.effects)
        if (!applyPlaybackEffects(state, tick.effects, trace)) return false
        if (!drainCommandEffects(state, trace)) return false
        if (!state.playing) return true
        val media = state.media ?: return false
        if (!ownsMedia(state, media)) return false
        if (state.power?.mustEnd == true) {
            note("PLAY thermal critical; ending")
            return false
        }
        val requested = state.requestedIdr.get()
        if (requested != state.flushedIdr) {
            val attempt = synchronized(adapters.decoder.monitor) {
                adapters.decoder.pendingRecoveryRequest().takeIf { ownsMedia(state, media) }
            }
            if (writeRequest(state, session.requestIdr(), "IDR refresh")) {
                state.flushedIdr = requested
                synchronized(adapters.decoder.monitor) {
                    if (ownsMedia(state, media)) adapters.decoder.markIdrRequested(attempt)
                }
            }
            if (!drainCommandEffects(state, trace)) return false
        }
        if (!state.uibcEnableSent) {
            state.uibcEnableSent = writeRequest(state, session.requestUibcEnable(), "M15 UIBC enable")
            if (!drainCommandEffects(state, trace)) return false
        }
        if (touchEnabled && state.uibc.enabled && state.uibc.port > 0 &&
            !state.lowRoleSent && state.latencyRole == PlaybackLatencyRole.HIGH
        ) {
            state.lowRoleSent = writeRequest(state, session.requestLatencyMode("low"), "receiver role low")
            if (!drainCommandEffects(state, trace)) return false
        }
        val rtcp = media.rtcp
        val feedback = rtcp?.latestFeedback()
        if (rtcp != null && feedback != null) {
            // A cap decrease no longer requests an IDR; IDRs stay on loss/recovery/touch paths.
            session.offerFeedback(feedback, host.nowNanos()) { message ->
                ownsMedia(state, media) && rtcp.latestFeedback() === feedback &&
                    writeRequest(state, message, "runtime bitrate cap")
            }
            if (!drainCommandEffects(state, trace)) return false
        }
        return state.ended == null
    }

    private fun drainCommandEffects(state: PlayState, trace: NegotiationTrace?): Boolean {
        val queued = state.session.takeQueuedEffects()
        if (queued.isEmpty()) return true
        applyChangeEffects(state, queued)
        return applyPlaybackEffects(state, queued, trace) && state.ended == null
    }

    /** Applies applied-state effects in order before UIBC reconciliation and playback transitions. */
    private fun applyChangeEffects(state: PlayState, effects: List<RtspEffect>) {
        for (effect in effects) {
            when (effect) {
                is RtspEffect.ModeSelected -> {
                    state.selectedMode = effect.mode
                    note("source selected ${effect.mode.width}x${effect.mode.height}@${effect.mode.refreshHz}")
                    postRunEffect(state) {
                        host.dispatchRunAction(runToken, SessionAction.SourceSelectedMode(effect.mode))
                    }
                }
                is RtspEffect.AudioMuteChanged -> {
                    state.audioMuted = effect.muted
                    note("source audio muted=${effect.muted}")
                    adapters.audio.setMuted(effect.muted)
                }
                is RtspEffect.LatencyRoleChanged -> {
                    state.latencyRole = effect.role
                    note("receiver latency role ${effect.role.wireValue}")
                    postRunEffect(state) {
                        synchronized(adapters.decoder.monitor) {
                            state.media?.let { adapters.decoder.updateLatencyRole(effect.role) }
                        }
                    }
                }
                is RtspEffect.UibcChanged -> {
                    state.uibc = effect.endpoint
                }
                else -> Unit
            }
        }
    }

    /** Applies PLAY admission/pause/end effects after replies flushed and UIBC reconciled. */
    private fun applyPlaybackEffects(
        state: PlayState,
        effects: List<RtspEffect>,
        trace: NegotiationTrace?,
    ): Boolean {
        for (effect in effects) {
            when (effect) {
                is RtspEffect.PlaybackStarted -> {
                    if (state.reachedPlay) {
                        state.playing = true
                        continue
                    }
                    state.latencyRole = effect.latencyRole
                    val mode = effect.mode
                    if (mode == null || !admitPlayback(
                            state,
                            mode,
                            effect.localRtpPort,
                            effect.localRtcpPort,
                            effect.sourceRtcpPort,
                            trace,
                        )
                    ) {
                        noteWarn("PLAY rejected locally: missing mode or media route")
                        return false
                    }
                    state.playing = true
                    state.reachedPlay = true
                    note("playback started")
                    startPlaybackPower(state)
                }
                RtspEffect.PlaybackPaused -> {
                    state.playing = false
                }
                is RtspEffect.SessionEnded -> {
                    state.ended = effect.reason
                    state.endFailure = effect.failure
                    state.playing = false
                    val label = if (effect.reason == RtspEndReason.ERROR) "ERROR" else "TEARDOWN"
                    trace?.observeState(label)
                    note("RTSP session $label")
                    return false
                }
                else -> Unit
            }
        }
        return true
    }

    /** @return True only after the current socket accepted the whole request. */
    private fun writeRequest(state: PlayState, message: String, label: String): Boolean {
        if (message.isEmpty() || !ownsClient(state)) return false
        state.output.write(message.toByteArray(StandardCharsets.US_ASCII))
        state.output.flush()
        note("RTSP >> $label")
        return true
    }

    /** The retiring pump gets one best-effort TEARDOWN, never a reply wait. */
    private fun sendLocalEnd(state: PlayState) {
        val end = state.end ?: return
        if (socket.isClosed || host.stopSequence() != end.sequence ||
            host.nowMs() >= end.deadlineMs ||
            host.anotherRunActive(this) ||
            state.runToken.observation?.let(host::isCurrentOwner) != true
        ) return
        val message = state.session.requestLocalTeardown()
        if (message.isEmpty()) return
        try {
            state.output.write(message.toByteArray(StandardCharsets.US_ASCII))
            state.output.flush()
        } catch (err: Exception) {
            Log.w(TAG, "Best-effort local TEARDOWN failed", err)
        }
    }

    private fun startRtcp(localPort: Int, remotePort: Int): PlaybackRtcp? {
        if (remotePort <= 0) {
            note("RTCP not negotiated (no server_port pair)")
            return null
        }
        val rtcp = adapters.network.openRtcp(localPort, remotePort)
        if (rtcp == null) {
            noteWarn("RTCP unavailable on $localPort; continuing without feedback")
            return null
        }
        note("RTCP RR → source :$remotePort (local $localPort)")
        return rtcp
    }

    /** Bind on the pump, then let main claim the route before reporting a successful PLAY. */
    private fun admitPlayback(
        state: PlayState,
        mode: VideoMode,
        rtpPort: Int,
        rtcpPort: Int,
        sourceRtcpPort: Int,
        trace: NegotiationTrace?,
    ): Boolean {
        val token = state.runToken
        val request = SinkOfferRequest<Boolean>()
        val ready = CountDownLatch(1)
        var admitted = false
        var socket: PlaybackUdpSocket? = null
        try {
            val opened = adapters.network.openRtp(rtpPort)
            if (opened == null) {
                noteWarn("RTP P2P bind failed on $rtpPort")
                return false
            }
            socket = opened
            note("RTP listening on $rtpPort receiveBuffer=${opened.receiveBufferSize}")
            if (!host.postMain {
                try {
                    if (!request.start() || !ownsClient(state) || stateRef.get() !== state ||
                        !request.beginCommit()
                    ) return@postMain
                    val started = host.admitPlay(token) {
                        val rtcp = startRtcp(rtcpPort, sourceRtcpPort)
                        if (!ownsClient(state) || stateRef.get() !== state || opened.isClosed || state.media != null) {
                            rtcp?.close()
                            return@admitPlay false
                        }
                        val media = MediaRoute(opened, rtcp)
                        state.media = media
                        adapters.telemetry.reset()
                        adapters.decoder.setTimestampedVsyncEnabled(adapters.preferences.timestampedVsyncEnabled())
                        adapters.decoder.setFormat(
                            mode.width,
                            mode.height,
                            mode.refreshHz,
                            state.latencyRole,
                            resolveRuntimeMode = { width, height ->
                                state.session.runtimeSelectedModeFor(width, height)
                            },
                            allowedModeUpdate = decoderModeUpdate(state) {
                                ownsClient(state) && ownsMedia(state, media)
                            },
                        )
                        if (!ownsMedia(state, media)) return@admitPlay false
                        startRtpReader(media, mode, state, trace)
                        startHardwareCursor()
                        ownsMedia(state, media)
                    }
                    request.complete(started)
                } catch (err: Exception) {
                    noteWarn("Media admission failed", err)
                } finally {
                    request.fail()
                    ready.countDown()
                }
            }) return false
            val result = awaitSinkOffer(
                request, MAIN_CALLBACK_WAIT_MS, GROUP_POLL_MS,
                waitMs = { ready.await(it, TimeUnit.MILLISECONDS) },
                isCurrent = { ownsClient(state) },
                onPendingPoll = {},
            )
            admitted = result is SinkOfferDecision.Completed && result.offer
            return admitted
        } catch (err: Exception) {
            noteWarn("RTP startup failed on $rtpPort", err)
            return false
        } finally {
            if (!admitted) {
                request.cancel()
                closeQuietly(socket)
            }
        }
    }

    /** Adapter for decoder-bound modes: apply the accepted mode through the same effect path. */
    private fun decoderModeUpdate(state: PlayState, owns: () -> Boolean): (VideoMode) -> Boolean = { candidate ->
        if (!owns()) {
            false
        } else {
            val decision = state.session.acceptsAvcPictureMode(candidate)
            if (decision.accepted) {
                decision.effect?.let { effect -> applyChangeEffects(state, listOf(effect)) }
            }
            decision.accepted
        }
    }

    /** The bound socket and reader share one PLAY. Only the receive thread advances its deadlines. */
    @Suppress("ForbiddenMethodCall")
    private fun startRtpReader(media: MediaRoute, mode: VideoMode, state: PlayState, trace: NegotiationTrace?) {
        val socket = media.rtp
        val rtcp = media.rtcp
        fun ownsMedia(): Boolean = ownsMedia(state, media)
        val presentationClock = PresentationClock()
        synchronized(adapters.decoder.monitor) { adapters.decoder.setPresentationClock(presentationClock) }
        val audioSource = state.socket.remoteAddress?.hostAddress ?: "source"
        var audioSessionId: Long? = null
        fun startAudio() {
            synchronized(adapters.audio.monitor) {
                if (ownsMedia()) {
                    adapters.audio.start(trace?.pcmObserver { ownsMedia() })
                    audioSessionId = adapters.audio.sessionId()
                    adapters.audio.setMuted(state.audioMuted)
                }
            }
        }
        startAudio()
        val traceDemux = trace?.let { MpegTsDepacketizer(it.avcObserver { ownsMedia() }) }
        var lastRtpElapsed = 0L
        var lastRtpGapLogMs = 0L
        var auSinceGap = 0
        var videoEvictions = 0L
        var audioEvictions = 0L
        val reader = WfdRtpReader(
            videoRefreshHz = mode.refreshHz,
            activeVideoRefreshHz = { adapters.decoder.inputFps },
            latestFeedback = { rtcp?.latestFeedback() },
            telemetry = adapters.telemetry,
            onArrival = { data, length, from, arrivalNanos ->
                if (ownsMedia()) {
                    rtcp?.onRtp(data, length, from, arrivalNanos)
                    val now = arrivalNanos / 1_000_000L
                    val gap = now - lastRtpElapsed
                    if (lastRtpElapsed == 0L) {
                        note("first RTP packet from $from")
                    } else if (PlaybackContinuityPolicy.shouldLogRtpGap(gap, now - lastRtpGapLogMs)) {
                        lastRtpGapLogMs = now
                        val detail = "RTP gap_ms=$gap au_since=$auSinceGap from=$from"
                        postRunEffect(state) { if (ownsMedia()) Log.w(TAG, detail) }
                        auSinceGap = 0
                    }
                    lastRtpElapsed = now
                }
            },
            onVideo = { sample ->
                synchronized(adapters.decoder.monitor) {
                    if (ownsMedia()) {
                        auSinceGap++
                        adapters.decoder.submitAccessUnit(sample.bytes, sample.pts90kHz)
                    }
                }
            },
            onAudio = { sample ->
                synchronized(adapters.audio.monitor) {
                    if (ownsMedia()) {
                        audioSessionId?.let {
                            adapters.audio.submit(sample, it, audioSource, presentationClock)
                        }
                    }
                }
            },
            onEvent = { event ->
                val action = PlaybackContinuityPolicy.actionFor(event)
                if (action.videoEviction) videoEvictions++
                if (action.audioEviction) audioEvictions++
                if (action.sourceChange) {
                    synchronized(adapters.decoder.monitor) {
                        if (ownsMedia()) {
                            adapters.decoder.reset()
                            adapters.decoder.setFormat(
                                mode.width,
                                mode.height,
                                mode.refreshHz,
                                state.latencyRole,
                                resolveRuntimeMode = { width, height ->
                                    state.session.runtimeSelectedModeFor(width, height)
                                },
                                allowedModeUpdate = decoderModeUpdate(state) { ownsMedia() },
                            )
                        }
                    }
                    if (ownsMedia()) startAudio()
                } else if (action.videoRecovery) {
                    synchronized(adapters.decoder.monitor) {
                        if (ownsMedia()) adapters.decoder.onVideoDiscontinuity()
                    }
                }
            },
        )
        Thread({
            val buffer = socket.allocateBuffer(64 * 1024)
            var timeoutMs = 0
            try {
                while (ownsMedia()) {
                    val deadline = reader.nextDeadlineNanos()
                    val remaining = if (deadline == null) 0L else deadline - host.nowNanos()
                    if (deadline != null && remaining <= 0) {
                        reader.onIdle(host.nowNanos())
                        continue
                    }
                    // A zero socket timeout means no pending work, not an immediate wake.
                    val waitMs = ((remaining + 999_999L) / 1_000_000L).toInt()
                    if (waitMs != timeoutMs) {
                        socket.soTimeoutMs = waitMs
                        timeoutMs = waitMs
                    }
                    val beforeReceive = trace?.streamEpoch ?: 0
                    val received = try {
                        socket.receive(buffer)
                    } catch (_: SocketTimeoutException) {
                        if (ownsMedia()) reader.onIdle(host.nowNanos())
                        continue
                    }
                    val arrivalNanos = host.nowNanos()
                    if (!ownsMedia()) break
                    val from = received.address ?: continue
                    if (trace != null && traceDemux != null) {
                        val epoch = trace.packetEpoch(beforeReceive, state.socket.remoteAddress, received.packet)
                        traceDemux.pushRtp(buffer.bytes, received.length, epoch)
                    }
                    reader.receive(buffer.bytes, received.length, from, arrivalNanos)
                }
            } catch (err: Exception) {
                if (ownsMedia()) {
                    noteWarn("RTP reader failed", err)
                    closeQuietly(state.socket)
                }
            } finally {
                if (videoEvictions != 0L || audioEvictions != 0L) {
                    Log.w(TAG, "Playout evictions video=$videoEvictions audio=$audioEvictions")
                }
            }
        }, "mirax-rtp").also {
            it.isDaemon = true
            it.start()
        }
    }

    private fun startPlaybackPower(state: PlayState) {
        val power = adapters.powerFactory.create()
        synchronized(powerGate) {
            if (!ownsClient(state)) return
            state.power?.close()
            state.power = power
        }
        power.start()
    }

    private fun stopPlaybackPower(state: PlayState?) {
        synchronized(powerGate) {
            state?.power?.close()
            state?.power = null
        }
    }

    private fun resetPlayback() {
        val retired = stateRef.getAndSet(null)
        stopPlaybackPower(retired)
        val media = retired?.media
        retired?.media = null
        closeQuietly(media?.rtp)
        media?.rtcp?.close()
        adapters.uibc.close()
        adapters.uibc.onStatus = null
        adapters.cursor.close()
        adapters.audio.stop()
        adapters.decoder.reset()
        adapters.decoder.setPresentationClock(null)
    }

    private fun startHardwareCursor() {
        if (!WfdCapabilityTable.ADVERTISE_HARDWARE_CURSOR) {
            note("hardware cursor off (local echo)")
            return
        }
        adapters.cursor.onStatus = { line -> note(line) }
        adapters.cursor.open()
        note("hardware cursor advertised on ${MicrosoftCursorChannel.UDP_PORT}")
    }

    private fun postRunEffect(state: PlayState, effect: () -> Unit) {
        host.postMain {
            if (stateRef.get() === state && ownsClient(state)) effect()
        }
    }

    private fun note(line: String) = host.note(runToken, line)

    private fun noteWarn(line: String, err: Exception? = null) = host.warn(runToken, line, err)

    private fun noteExchange(incoming: Boolean, message: String, preferred: VideoMode?) {
        val start = message.lineSequence().firstOrNull().orEmpty().trim()
        val method = start.substringBefore(' ')
        when {
            incoming && method == "OPTIONS" -> note("M1 OPTIONS from source")
            !incoming && method == "OPTIONS" -> note("M2 OPTIONS to source")
            incoming && method == "GET_PARAMETER" -> {
                val asked = message.lineSequence()
                    .map { it.trim() }
                    .filter { it.startsWith("wfd_") || it.startsWith("microsoft_") }
                    .take(8)
                    .joinToString(" ")
                note("M3 GET_PARAMETER $asked".trim())
            }
            !incoming && start.startsWith("RTSP/1.0") && message.contains("wfd_video_formats") -> {
                val label = preferred?.let { "${it.width}x${it.height}@${it.refreshHz}" } ?: "none"
                note("M3 reply preferred $label")
            }
            !incoming && message.contains("microsoft_max_bitrate") -> {
                val match = MICROSOFT_MAX_BITRATE_LINE.find(message)
                if (match != null) {
                    note("M3 advertise microsoft_max_bitrate=${match.groupValues[1]}")
                }
            }
            incoming && method == "SET_PARAMETER" -> note("M4 SET_PARAMETER")
        }
        val arrow = if (incoming) "RTSP << " else "RTSP >> "
        note(arrow + oneLine(message))
    }

    private fun closeQuietly(closeable: Closeable?) {
        try {
            closeable?.close()
        } catch (_: Exception) {
        }
    }

    private fun oneLine(message: String): String {
        val flat = message.trimEnd().replace("\r\n", " | ")
        return if (flat.length > LOG_LIMIT) flat.substring(0, LOG_LIMIT) + "…" else flat
    }

    private companion object {
        const val TAG = "MiraxSink"
        const val GROUP_POLL_MS = 500L
        const val PAIRING_WAIT_MS = 20_000L
        const val MAIN_CALLBACK_WAIT_MS = 2_000L
        // Short so RTSP keepalives / IDR flushes are not stuck behind a full second.
        const val READ_TIMEOUT_MS = 50
        const val POKE_AFTER_MS = 2_000L
        /**
         * Gap since the previous UIBC input before a touch may request one IDR.
         * Idle-only: mid-gesture IDR was ~500ms Windows RTT and caused cursor drift
         * while UIBC reports piled up behind each keyframe.
         */
        const val TOUCH_IDLE_IDR_INPUT_GAP_MS = 1_500L
        /** Idle-resume IDR rate limit. */
        const val TOUCH_IDLE_IDR_MIN_INTERVAL_MS = 4_000
        const val LOG_LIMIT = 700
        const val LOCAL_CLOSE_MS = 250L
        val MICROSOFT_MAX_BITRATE_LINE = Regex("microsoft_max_bitrate:\\s*(\\d+)", RegexOption.IGNORE_CASE)
    }
}
