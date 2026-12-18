package me.trinitrix.mirax.wfd

import android.content.Context
import android.content.Intent
import android.net.wifi.WifiManager
import android.os.Handler
import android.os.PowerManager
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import me.trinitrix.mirax.ui.projection.PictureActivity
import me.trinitrix.mirax.MiraxApp
import me.trinitrix.mirax.SessionHost
import me.trinitrix.mirax.session.FrozenAvcOffer
import me.trinitrix.mirax.session.SessionAction
import me.trinitrix.mirax.session.VideoMode
import me.trinitrix.mirax.session.WfdAdvertiseCommand
import me.trinitrix.mirax.wfd.rtsp.MpegTsDepacketizer
import me.trinitrix.mirax.wfd.rtsp.NegotiationTrace
import me.trinitrix.mirax.wfd.rtsp.RtcpChannel
import me.trinitrix.mirax.wfd.rtsp.RtspMessageBuffer
import me.trinitrix.mirax.wfd.rtsp.RtspFailure
import me.trinitrix.mirax.wfd.rtsp.RtspSinkSession
import me.trinitrix.mirax.wfd.rtsp.openNegotiationTrace
import me.trinitrix.mirax.wfd.rtsp.terminalFailureToForward
import me.trinitrix.mirax.wfd.rtsp.WfdCapabilityTable
import me.trinitrix.mirax.wfd.rtsp.WfdRtpReader
import java.io.Closeable
import java.io.OutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.nio.charset.StandardCharsets
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import me.trinitrix.mirax.session.SinkAttemptSource

/** Thermal policy for PLAY; no action changes the negotiated mode. */
internal enum class PlaybackThermalAction {
    NONE, WARN, END;

    companion object {
        /** @return The action for the current Android thermal [status]. */
        fun forStatus(status: Int): PlaybackThermalAction = when {
            status >= PowerManager.THERMAL_STATUS_CRITICAL -> END
            status >= PowerManager.THERMAL_STATUS_SEVERE -> WARN
            else -> NONE
        }
    }
}

/**
 * Writes one source exchange in wire order. A failed write or flush must not publish an offer.
 *
 * @param message Complete inbound control message.
 * @param output Current connection's control stream.
 * @param trace Optional observation for this socket's complete exchanges.
 * @param stillOwned Whether this connection still owns the write path.
 * @param noteReply Existing diagnostics for each attempted reply.
 * @return True when every reply was written and flushed while ownership held.
 */
internal inline fun RtspSinkSession.replyAndFlush(
    message: String,
    output: OutputStream,
    trace: NegotiationTrace?,
    stillOwned: () -> Boolean = { true },
    crossinline noteReply: (String) -> Unit,
): Boolean {
    try {
        trace?.beginExchange(message)
        val replies = handle(message)
        for (reply in replies) {
            if (!stillOwned()) {
                trace?.discard()
                return false
            }
            noteReply(reply)
            output.write(reply.toByteArray(StandardCharsets.US_ASCII))
        }
        output.flush()
        if (!stillOwned()) {
            trace?.discard()
            return false
        }
        trace?.record(message, replies, messageSelection)
        trace?.observeState(state)
        return true
    } catch (failure: Throwable) {
        // A SET may already have been acknowledged before a follow-up SETUP fails.
        trace?.discard()
        throw failure
    }
}

/**
 * App-process Miracast receive path.
 *
 * Windows Miracast sources listen on RTSP 7236; the sink always dials that
 * peer after the P2P group is up (GO role only assigns IPs). The app never
 * calls `setWfdInfo`; the privileged owner only beacons and reports the
 * group. Views do not interpret RTSP — events go through [SessionHost] into
 * [me.trinitrix.mirax.session.MiraxSession].
 */
object SinkConnectionController {
    private const val TAG = "MiraxSink"
    private const val GROUP_POLL_MS = 500L
    private const val DIAL_TIMEOUT_MS = 3_000
    private const val DIAL_WINDOW_MS = 20_000L
    private const val PAIRING_WAIT_MS = 20_000L
    private const val MAIN_CALLBACK_WAIT_MS = 2_000L
    // Short so RTSP keepalives / IDR flushes are not stuck behind a full second.
    private const val READ_TIMEOUT_MS = 50
    private const val POKE_AFTER_MS = 2_000L
    /**
     * Gap since the previous UIBC input before a touch may request one IDR.
     * Idle-only: mid-gesture IDR was ~500ms Windows RTT and caused cursor drift
     * while UIBC reports piled up behind each keyframe.
     */
    private const val TOUCH_IDLE_IDR_INPUT_GAP_MS = 1_500L
    /** Idle-resume IDR rate limit. */
    private const val TOUCH_IDLE_IDR_MIN_INTERVAL_MS = 4_000
    private const val LOG_LIMIT = 700

    private val telemetry = PlaybackTelemetry()
    val decoder: H264SurfaceDecoder = H264SurfaceDecoder(
        AndroidAvcCodecFactory,
        vsyncPoster = ImmediateVsyncPoster,
        deadlineSource = ChoreographerDeadlineClock(),
        telemetry = telemetry,
    )

    private val mainHandler = Handler(Looper.getMainLooper())
    private val running = AtomicBoolean(false)
    private val generation = AtomicInteger(0)
    private val groupSequence = AtomicLong(0L)
    private val runSequence = AtomicLong(0L)
    private val stopSequence = AtomicLong(0L)
    private val lastCommand = AtomicReference<WfdAdvertiseCommand?>(null)
    private val activeClient = AtomicReference<Socket?>(null)
    private val endedByUser = SinkUserEnd()
    private val automaticEnd = SinkAutomaticEnd()
    private val playbackPowerGate = Any()
    private var activePlaybackPower: PlaybackPower? = null
    private val sourceBinding = AtomicReference<SinkSourceBinding?>(null)
    private val provenDownBinding = AtomicReference<SinkSourceBinding?>(null)
    private val registeredBinding = AtomicReference<SinkSourceBinding?>(null)
    private const val LOCAL_CLOSE_MS = 250L

    /** The original pump may close only its own socket after local retirement. */
    private data class LocalEnd(val sequence: Long, val deadlineMs: Long)

    /** Published together so the pump cannot pair this PLAY with a replacement's feedback. */
    private class MediaRoute(val rtp: DatagramSocket, val rtcp: RtcpChannel?)

    /** Only the socket reader mutates the session or writes to its stream. */
    private class PlayState(
        val session: RtspSinkSession,
        val output: OutputStream,
        val runToken: SinkRunToken,
        val socket: Socket,
    ) {
        val requestedIdr = AtomicLong()
        var flushedIdr = 0L
        var uibcEnableSent = false
        var lowRoleSent = false
        @Volatile var media: MediaRoute? = null
        val lastTouchIdleIdrMs = AtomicInteger(0)
        val lastUibcActivityMs = AtomicInteger(0)
        @Volatile var end: LocalEnd? = null
        @Volatile var power: PlaybackPower? = null
    }

    /** Owns the low-latency Wi-Fi lock and thermal listener for one admitted PLAY socket. */
    private class PlaybackPower(private val socket: Socket, private val runToken: SinkRunToken) : Closeable {
        private var closed = false
        private var wifiLock: WifiManager.WifiLock? = null
        private var removeThermalListener: (() -> Unit)? = null
        private var lastAction = PlaybackThermalAction.NONE
        @Volatile var mustEnd = false
            private set

        @Synchronized fun start(context: Context) {
            if (closed || !isCurrentLocked()) return
            try {
                val manager = context.getSystemService(PowerManager::class.java)
                if (manager == null) {
                    Log.w(TAG, "PLAY thermal service unavailable")
                } else {
                    val listener = PowerManager.OnThermalStatusChangedListener { status ->
                        onThermalStatus(status)
                    }
                    removeThermalListener = { manager.removeThermalStatusListener(listener) }
                    manager.addThermalStatusListener(context.mainExecutor, listener)
                }
            } catch (err: RuntimeException) {
                Log.w(TAG, "PLAY thermal listener registration failed", err)
            }
            try {
                val manager = context.getSystemService(WifiManager::class.java)
                if (manager == null) {
                    Log.w(TAG, "PLAY Wi-Fi service unavailable")
                } else {
                    val lock = manager.createWifiLock(WifiManager.WIFI_MODE_FULL_LOW_LATENCY, "Mirax:PLAY")
                    wifiLock = lock
                    lock.setReferenceCounted(false)
                    lock.acquire()
                    Log.i(TAG, "PLAY Wi-Fi low-latency lock acquired")
                }
            } catch (err: RuntimeException) {
                Log.w(TAG, "PLAY Wi-Fi low-latency lock acquisition failed", err)
            }
        }

        private fun isCurrentLocked(): Boolean =
            synchronized(playbackPowerGate) {
                activePlaybackPower === this && activeClient.get() === socket &&
                    !socket.isClosed && isCurrentRun(runToken)
            }

        private fun onThermalStatus(status: Int) {
            val action = PlaybackThermalAction.forStatus(status)
            val notify = synchronized(playbackPowerGate) {
                if (!isCurrentLocked() || mustEnd) return
                val changed = lastAction != action
                lastAction = action
                if (action == PlaybackThermalAction.END) mustEnd = true
                changed && action != PlaybackThermalAction.NONE
            }
            if (notify) Log.w(TAG, "PLAY thermal status=$status action=$action")
        }

        @Synchronized override fun close() {
            if (closed) return
            closed = true
            try {
                removeThermalListener?.invoke()
            } catch (err: RuntimeException) {
                Log.w(TAG, "PLAY thermal listener removal failed", err)
            } finally {
                removeThermalListener = null
                try {
                    wifiLock?.takeIf { it.isHeld }?.release()
                } catch (err: RuntimeException) {
                    Log.w(TAG, "PLAY Wi-Fi lock release failed", err)
                } finally {
                    wifiLock = null
                }
            }
        }
    }

    private fun startPlaybackPower(state: PlayState) {
        val power = PlaybackPower(state.socket, state.runToken)
        synchronized(playbackPowerGate) {
            if (!ownsClient(state)) return
            activePlaybackPower?.close()
            activePlaybackPower = power
            state.power = power
        }
        appContext?.let { power.start(it.applicationContext) }
    }

    private fun stopPlaybackPower(state: PlayState?) {
        synchronized(playbackPowerGate) {
            state?.power?.close()
            state?.power = null
            activePlaybackPower?.close()
            activePlaybackPower = null
        }
    }

    private val playState = AtomicReference<PlayState?>(null)
    private data class PendingSourceRegistration(
        val source: SinkAttemptSource,
        val expected: Pair<SinkAttemptSource?, SinkRunToken?>,
        val stopSequence: Long,
        val request: SinkSourceRegistration,
        val callback: Runnable,
        val deadline: Long,
        var timeoutReported: Boolean = false,
    )
    private val audioPlayer = LpcmAudioPlayer()
    private var appContext: Context? = null
    private val eventArbiter = SinkEventArbiter(
        onAction = { action ->
            if (action is SessionAction.AppendConnectionLog || action is SessionAction.FinishConnectionRun) {
                SessionHost.onSinkHistoryEvent(action)
            } else {
                SessionHost.dispatchConnectionEvent(checkNotNull(appContext), action)
            }
        },
        onAttempt = SessionHost::onSinkAttemptStarted,
        onDrop = SessionHost::onSinkGroupDropped,
        onTerminal = SessionHost::onRtspTerminal,
        onDialTimeout = SessionHost::onTcpEstablishmentTimeout,
    )

    init {
        decoder.onNeedKeyframe = { playState.get()?.requestedIdr?.incrementAndGet() }
        UibcTouchChannel.onTouchSent = { atMs -> decoder.lastTouchElapsedRealtimeMs = atMs }
    }

    /**
     * Interactive UIBC catch-up: after a real input idle gap request a single
     * IDR so the first touch after pause is not waiting on a frozen desktop
     * encode.
     *
     * Continuous motion must NOT request IDR — Windows IDR RTT (~500ms) plus a
     * backed-up UIBC write queue is what felt like lag then cursor drift.
     */
    fun requestIdrForTouch() {
        val state = playState.get() ?: return
        val media = state.media ?: return
        if (!ownsMedia(state, media)) return
        val now = SystemClock.elapsedRealtime()
        val nowInt = now.toInt()
        val previousActivity = state.lastUibcActivityMs.getAndSet(nowInt)
        val inputGapMs = if (previousActivity == 0) {
            TOUCH_IDLE_IDR_INPUT_GAP_MS
        } else {
            (nowInt - previousActivity).toLong()
        }

        if (inputGapMs < TOUCH_IDLE_IDR_INPUT_GAP_MS) {
            return
        }
        val previousIdr = state.lastTouchIdleIdrMs.get()
        if (nowInt - previousIdr < TOUCH_IDLE_IDR_MIN_INTERVAL_MS) {
            return
        }
        if (!state.lastTouchIdleIdrMs.compareAndSet(previousIdr, nowInt)) {
            return
        }
        telemetry.recordIdrReason("touch_idle")
        Log.i(TAG, "idr_request reason=touch_idle")
        state.requestedIdr.incrementAndGet()
    }

    /** @return The experimental timestamped-vsync setting for the next PLAY. */
    private fun timestampedVsyncPreference(): Boolean = try {
        MiraxApp.instance.session.snapshot().timestampedVsyncEnabled
    } catch (err: Exception) {
        Log.w(TAG, "timestamped vsync preference unavailable", err)
        false
    }

    /**
     * Sync the receive path to the session advertise command.
     *
     * Args:
     *     context: Application context for launching the picture activity.
     *     command: Non-null while broadcast is on and an owner exists.
     */
    fun sync(context: Context, command: WfdAdvertiseCommand?) {
        check(Looper.getMainLooper()?.isCurrentThread == true)
        appContext = context.applicationContext
        UibcTouchChannel.context = appContext
        if (command == null) {
            if (lastCommand.getAndSet(null) != null || running.get()) {
                stop("advertise off")
            }
            return
        }
        val previous = lastCommand.get()
        if (previous == command && running.get()) {
            lastCommand.set(command)
            return
        }
        lastCommand.set(command)
        start(command)
    }

    /**
     * End this connection while broadcast stays on: close RTSP and drop the
     * P2P group. The sink does not redial until the owner reports a new group.
     */
    fun dropActiveConnection() {
        check(Looper.getMainLooper()?.isCurrentThread == true)
        stopSequence.incrementAndGet()
        retireClient("user disconnect", graceful = true)
        automaticEnd.clear()
        val observed = sourceBinding.getAndSet(null)
        val registered = registeredBinding.getAndSet(null)
        val observation = selectSinkEndObservation(eventArbiter.source, registered, observed)
        endedByUser.begin(observation, WfdOwnerBridge::submitEndSession)
        eventArbiter.retireSource()
        resetPlayback()
        SessionHost.onSinkStopped()
    }

    private fun start(command: WfdAdvertiseCommand) {
        val stoppedGeneration = stop("restart")
        if (generation.get() != stoppedGeneration || running.get() || lastCommand.get() != command) return
        val gen = generation.incrementAndGet()
        eventArbiter.start(gen)
        running.set(true)
        Thread({ watchGroup(command, gen) }, "mirax-sink").also {
            it.isDaemon = true
            it.start()
        }
    }

    private fun alive(gen: Int): Boolean = running.get() && generation.get() == gen

    /** Captures registered and observed identities for asynchronous provisioning. */
    internal fun provisioningFence(): SinkProvisioningFence {
        val binding = sourceBinding.get()
        return SinkProvisioningFence(generation.get(), eventArbiter.source, binding?.source, binding?.observation)
    }

    private fun watchGroup(command: WfdAdvertiseCommand, gen: Int) {
        postGenerationAction(gen, SessionAction.BecameDiscoverable)
        var groupUp = false
        var groupSource: SinkAttemptSource? = null
        var groupObservation: OwnerGroupSnapshot? = null
        var groupRun: SinkRunToken? = null
        var pendingSource: PendingSourceRegistration? = null
        var pairingBlocked = false
        var sessionRan = false
        var groupPlayed = false

        fun retireObservedGroup(source: SinkAttemptSource, runToken: SinkRunToken?, played: Boolean) {
            if (groupSource != source) return
            groupUp = false
            groupSource = null
            groupObservation = null
            groupRun = null
            pairingBlocked = false
            sessionRan = false
            groupPlayed = false
            postGroupDrop(source, runToken, played)
        }

        fun supersedeObservedGroup() {
            pendingSource?.let {
                it.request.supersede()
                mainHandler.removeCallbacks(it.callback)
            }
            pendingSource = null
            val oldSource = groupSource
            val binding = sourceBinding.get()
            if (binding?.source == oldSource) sourceBinding.compareAndSet(binding, null)
            if (oldSource != null) {
                mainHandler.post {
                    if (alive(oldSource.generation) && eventArbiter.isSource(oldSource) &&
                        sourceBinding.get()?.source != oldSource
                    ) eventArbiter.retireSource()
                }
            }
            groupUp = false
            groupSource = null
            groupObservation = null
            groupRun = null
            pairingBlocked = false
            sessionRan = false
            groupPlayed = false
        }

        fun submitRegistration(
            binding: SinkSourceBinding,
            expected: Pair<SinkAttemptSource?, SinkRunToken?>,
            observedStop: Long,
        ): PendingSourceRegistration {
            val registration = SinkSourceRegistration()
            val callback = Runnable {
                eventArbiter.registerSource(
                    binding.source, expected.first, expected.second, registration,
                    appContext != null && alive(gen) && stopSequence.get() == observedStop &&
                        sourceBinding.get() == binding && !endedByUser.get(),
                )
                if (registration.result() == true && eventArbiter.isSource(binding.source)) {
                    registeredBinding.set(binding)
                }
            }
            val pending = PendingSourceRegistration(
                binding.source, expected, observedStop, registration, callback,
                SystemClock.elapsedRealtime() + MAIN_CALLBACK_WAIT_MS,
            )
            if (!mainHandler.post(callback)) {
                registration.complete(false)
                Log.w(TAG, "Source registration could not be posted")
            }
            return pending
        }

        while (alive(gen)) {
            val observedStop = stopSequence.get()
            val observed = WfdOwnerBridge.groupSnapshotV2()
            if (!alive(gen)) break
            if (stopSequence.get() != observedStop) continue
            if (observed == null) {
                SystemClock.sleep(GROUP_POLL_MS)
                continue
            }
            if (!WfdOwnerBridge.isCurrentGroupOwner(observed)) continue
            val userEndResolved = endedByUser.observe(
                observed,
                submit = { snapshot ->
                    if (alive(gen) && stopSequence.get() == observedStop) {
                        WfdOwnerBridge.submitEndSession(snapshot)
                    } else {
                        OwnerEndSubmission.STALE
                    }
                },
                scheduleRetry = ::scheduleEndRetry,
            )
            automaticEnd.observe(
                observed, ::isCurrentAutomaticEnd, WfdOwnerBridge::submitEndSession, ::scheduleEndRetry,
            )
            val previous = groupObservation
            if (previous != null && compareSinkGroup(previous, observed) == SinkGroupRelation.SUPERSEDED) {
                supersedeObservedGroup()
            }
            val state = observed.state
            if (userEndResolved && state != P2pGroupState.Down) {
                mainHandler.post {
                    if (alive(gen) && stopSequence.get() == observedStop) endedByUser.clear()
                }
            }
            when (state) {
                is P2pGroupState.Up, P2pGroupState.Pending -> {
                    if (endedByUser.get()) {
                        SystemClock.sleep(GROUP_POLL_MS)
                        continue
                    }
                    if (!groupUp) {
                        groupUp = true
                        pairingBlocked = false
                        sessionRan = false
                        groupPlayed = false
                        groupRun = null
                        val seq = groupSequence.incrementAndGet()
                        val source = SinkAttemptSource(gen, seq)
                        val binding = SinkSourceBinding(source, observed)
                        val previousBinding = sourceBinding.get()
                        if (previousBinding != null && previousBinding.source.generation != gen) {
                            if (!alive(previousBinding.source.generation)) sourceBinding.compareAndSet(previousBinding, null)
                            groupUp = false
                            continue
                        }
                        if (!alive(gen) || !sourceBinding.compareAndSet(previousBinding, binding)) {
                            groupUp = false
                            continue
                        }
                        if (!alive(gen) || stopSequence.get() != observedStop || endedByUser.get()) {
                            sourceBinding.compareAndSet(binding, null)
                            groupUp = false
                            continue
                        }
                        val expected = eventArbiter.source to eventArbiter.current
                        groupSource = source
                        groupObservation = observed
                        pendingSource = submitRegistration(binding, expected, observedStop)
                    }
                    val pending = pendingSource
                    if (pending != null) {
                        var accepted = pending.request.result()
                        if (accepted == null && !pending.timeoutReported &&
                            SystemClock.elapsedRealtime() >= pending.deadline
                        ) {
                            pending.timeoutReported = true
                            if (pending.request.cancelBeforeCommit()) {
                                mainHandler.removeCallbacks(pending.callback)
                                pending.request.complete(false)
                            }
                            if (alive(gen) && stopSequence.get() == pending.stopSequence) {
                                Log.w(TAG, "Source registration timed out (gen=$gen seq=${pending.source.groupSequence})")
                            }
                            accepted = pending.request.result()
                        }
                        if (accepted == null) {
                            SystemClock.sleep(GROUP_POLL_MS)
                            continue
                        }
                        pendingSource = null
                        val source = pending.source
                        if (!accepted || !isCurrentSource(source)) {
                            val observedSource = eventArbiter.source
                            val observedRun = eventArbiter.current
                            val binding = sourceBinding.get()
                            if (!accepted && binding != null && binding.source == source && alive(gen) &&
                                stopSequence.get() == pending.stopSequence && !endedByUser.get() &&
                                observedSource != source &&
                                (observedSource == null ||
                                    (observedSource == pending.expected.first && observedRun == pending.expected.second))
                            ) {
                                pendingSource = submitRegistration(binding, observedSource to observedRun, observedStop)
                                SystemClock.sleep(GROUP_POLL_MS)
                            } else {
                                sessionRan = true
                            }
                            continue
                        }
                        postSourceLog(source, "P2P group up (gen=$gen seq=${source.groupSequence})")
                    }
                    if (state is P2pGroupState.Up && !sessionRan && !pairingBlocked && !endedByUser.get()) {
                        val source = groupSource
                        if (source == null) {
                            mainHandler.post {
                                if (alive(gen)) Log.e(TAG, "Missing sink attempt source for P2P group")
                            }
                            return
                        }
                        val observation = groupObservation ?: continue
                        var observedDown = false
                        var superseded = false
                        if (!awaitPairingCompletion(source, observation, { observedDown = true }, { superseded = true })) {
                            when {
                                observedDown -> retireObservedGroup(source, groupRun, played = false)
                                superseded -> supersedeObservedGroup()
                                else -> pairingBlocked = true
                            }
                            continue
                        }
                        if (!isCurrentSource(source)) continue
                        when (observeBoundGroup(source, observation)) {
                            SinkGroupRelation.DOWN -> {
                                retireObservedGroup(source, groupRun, played = false)
                                continue
                            }
                            SinkGroupRelation.SUPERSEDED -> {
                                supersedeObservedGroup()
                                continue
                            }
                            SinkGroupRelation.UNKNOWN -> continue
                            SinkGroupRelation.SAME -> Unit
                        }
                        val confirmed = observation.state as? P2pGroupState.Up ?: continue
                        val runToken = SinkRunToken(source, runSequence.incrementAndGet(), observation)
                        groupRun = runToken
                        beginConnectionRun(runToken, confirmed)
                        note(
                            runToken,
                            if (confirmed.phoneIsOwner) {
                                "P2P group up (phone is GO); dialing Windows RTSP"
                            } else {
                                "P2P group up (phone is client); dialing source"
                            },
                        )
                        // Windows listens on 7236 whether or not it is GO.
                        val dialResult = dial(
                            confirmed.sourceAddress, gen, runToken,
                            { observedDown = true }, { superseded = true },
                        )
                        when (dialResult) {
                            is SinkDialResult.Connected -> {
                                sessionRan = true
                                val result = serve(
                                    dialResult.socket, command, gen, runToken,
                                    { observedDown = true }, { superseded = true },
                                )
                                groupPlayed = result.reachedPlay
                                val finalRelation = if (observedDown) {
                                    SinkGroupRelation.DOWN
                                } else if (superseded) {
                                    SinkGroupRelation.SUPERSEDED
                                } else {
                                    awaitSinkGroupRelation(
                                        isCurrent = { isCurrentRun(runToken) },
                                        observe = { observeBoundGroup(source, observation) },
                                        wait = { SystemClock.sleep(GROUP_POLL_MS) },
                                    )
                                }
                                val confirmedSame = finalRelation == SinkGroupRelation.SAME
                                observedDown = finalRelation == SinkGroupRelation.DOWN
                                superseded = finalRelation == SinkGroupRelation.SUPERSEDED
                                postSinkTerminal(
                                    token = runToken,
                                    relation = finalRelation,
                                    failure = result.terminalFailure,
                                    reachedPlay = result.reachedPlay,
                                    originatingStopSequence = observedStop,
                                    enqueue = { callback -> mainHandler.post(callback) },
                                    fence = {
                                        SinkTerminalFence(
                                            activeGeneration = if (running.get()) generation.get() else null,
                                            stopSequence = stopSequence.get(),
                                            latestGroupSequence = groupSequence.get(),
                                            observedBinding = sourceBinding.get(),
                                            currentRun = eventArbiter.current,
                                            userEnded = endedByUser.get(),
                                            originalOwnerCurrent = WfdOwnerBridge.isCurrentGroupOwner(observation),
                                            provenDownBinding = provenDownBinding.get(),
                                        )
                                    },
                                    deliver = { token, failure -> eventArbiter.terminal(token, failure) },
                                )
                                finishConnectionRun(runToken, result.reachedPlay, result.selected, result.touchEnabled)
                                when {
                                    observedDown -> retireObservedGroup(source, runToken, result.reachedPlay)
                                    superseded -> supersedeObservedGroup()
                                    confirmedSame -> postEndSession(runToken, result.reachedPlay)
                                    else -> Unit
                                }
                            }
                            is SinkDialResult.NoConnection -> {
                                if (dialResult.timeout != null) {
                                    mainHandler.post {
                                        if (isCurrentRun(runToken)) eventArbiter.dialFinished(runToken, dialResult)
                                    }
                                }
                                finishConnectionRun(runToken, succeeded = false, selected = null, touchEnabled = null)
                                when {
                                    observedDown -> retireObservedGroup(source, runToken, played = false)
                                    superseded -> supersedeObservedGroup()
                                    else -> Unit
                                }
                            }
                        }
                    }
                }
                P2pGroupState.Down -> {
                    pendingSource?.let {
                        it.request.abandon()
                        mainHandler.removeCallbacks(it.callback)
                    }
                    pendingSource = null
                    if (groupUp) {
                        groupUp = false
                        val source = groupSource
                        val runToken = groupRun ?: eventArbiter.current?.takeIf { it.source == source }
                        val binding = sourceBinding.get()
                        if (binding != null && binding.source == source) {
                            val relation = when {
                                binding.observation.ownerRevision == null -> SinkGroupRelation.UNKNOWN
                                !WfdOwnerBridge.isCurrentGroupOwner(binding.observation) -> SinkGroupRelation.SUPERSEDED
                                else -> compareSinkGroup(binding.observation, observed)
                            }
                            clearSinkSourceBinding(binding, relation, sourceBinding, provenDownBinding)
                        }
                        groupSource = null
                        groupObservation = null
                        groupRun = null
                        if (source != null && alive(gen)) {
                            postGroupDrop(source, runToken, played = groupPlayed)
                        }
                    }
                    if (userEndResolved) {
                        mainHandler.post {
                            if (alive(gen) && stopSequence.get() == observedStop) endedByUser.clear()
                        }
                    }
                }
            }
            SystemClock.sleep(GROUP_POLL_MS)
        }
        pendingSource?.let {
            it.request.abandon()
            mainHandler.removeCallbacks(it.callback)
        }
    }

    private fun observeBoundGroup(
        source: SinkAttemptSource,
        observation: OwnerGroupSnapshot,
        snapshot: () -> OwnerGroupSnapshot? = WfdOwnerBridge::groupSnapshotV2,
    ): SinkGroupRelation {
        val binding = sourceBinding.get() ?: return SinkGroupRelation.SUPERSEDED
        if (binding.source != source || binding.observation != observation) return SinkGroupRelation.SUPERSEDED
        val observed = snapshot()
        val relation = when {
            observation.ownerRevision == null -> SinkGroupRelation.UNKNOWN
            !WfdOwnerBridge.isCurrentGroupOwner(observation) -> SinkGroupRelation.SUPERSEDED
            else -> compareSinkGroup(observation, observed)
        }
        if (sourceBinding.get() != binding) return SinkGroupRelation.SUPERSEDED
        if (relation == SinkGroupRelation.DOWN || relation == SinkGroupRelation.SUPERSEDED) {
            clearSinkSourceBinding(binding, relation, sourceBinding, provenDownBinding)
        }
        return relation
    }

    private fun awaitPairingCompletion(
        source: SinkAttemptSource,
        observation: OwnerGroupSnapshot,
        onGroupDown: () -> Unit,
        onSuperseded: () -> Unit,
    ): Boolean {
        val initialState = WfdOwnerBridge.pairingState()
        if (!isCurrentSource(source)) return false
        if (initialState != "PAIRING") return true
        val deadline = SystemClock.elapsedRealtime() + PAIRING_WAIT_MS
        postSourceLog(source, "Waiting for WPS pairing before RTSP dial")
        while (isCurrentSource(source) && SystemClock.elapsedRealtime() < deadline) {
            when (observeBoundGroup(source, observation)) {
                SinkGroupRelation.DOWN -> {
                    onGroupDown()
                    return false
                }
                SinkGroupRelation.SUPERSEDED -> {
                    onSuperseded()
                    return false
                }
                SinkGroupRelation.UNKNOWN -> {
                    SystemClock.sleep(GROUP_POLL_MS)
                    continue
                }
                SinkGroupRelation.SAME -> Unit
            }
            if (!isCurrentSource(source)) return false
            val pairingState = WfdOwnerBridge.pairingState()
            if (!isCurrentSource(source)) return false
            when (pairingState) {
                "PAIRED" -> {
                    postSourceLog(source, "WPS pairing ready; starting RTSP dial")
                    return true
                }
                "UNPAIRED" -> {
                    postSourceLog(source, "WPS pairing did not complete; skipping RTSP dial", warning = true)
                    return false
                }
            }
            SystemClock.sleep(GROUP_POLL_MS)
        }
        postSourceLog(source, "Timed out waiting for WPS pairing; skipping RTSP dial", warning = true)
        return false
    }

    private fun dial(
        host: String,
        gen: Int,
        runToken: SinkRunToken,
        onGroupDown: () -> Unit,
        onSuperseded: () -> Unit,
    ): SinkDialResult {
        val observation = runToken.observation ?: return SinkDialResult.NoConnection()
        val deadline = SystemClock.elapsedRealtime() + DIAL_WINDOW_MS
        val window = SinkDialWindow()
        var attempt = 0
        fun observe(): SinkGroupRelation {
            val relation = observeBoundGroup(runToken.source, observation)
            when (relation) {
                SinkGroupRelation.DOWN -> onGroupDown()
                SinkGroupRelation.SUPERSEDED -> onSuperseded()
                else -> Unit
            }
            return relation
        }
        while (alive(gen) && isCurrentSource(runToken.source) && SystemClock.elapsedRealtime() < deadline) {
            attempt++
            val socket = Socket()
            var connectStarted = false
            try {
                if (!P2pNetworkBinder.bind(appContext, socket)) {
                    window.otherFailure()
                    closeQuietly(socket)
                    if (!alive(gen)) return SinkDialResult.NoConnection()
                    val relation = observe()
                    if (relation == SinkGroupRelation.DOWN || relation == SinkGroupRelation.SUPERSEDED) {
                        return SinkDialResult.NoConnection()
                    }
                    if (attempt == 1 || attempt % 10 == 0) {
                        note(runToken, "Waiting for P2P interface before RTSP dial (attempt $attempt)")
                    }
                    SystemClock.sleep(GROUP_POLL_MS)
                    continue
                }
                val address = InetSocketAddress(host, PrimarySinkBeacon.RTSP_CONTROL_PORT)
                connectStarted = true
                try {
                    socket.connect(address, DIAL_TIMEOUT_MS)
                } catch (err: Exception) {
                    window.connectFailed(err)
                    throw err
                }
                if (!alive(gen) || !isCurrentSource(runToken.source)) {
                    closeQuietly(socket)
                    return SinkDialResult.NoConnection()
                }
                val relation = observe()
                if (relation == SinkGroupRelation.DOWN || relation == SinkGroupRelation.SUPERSEDED) {
                    closeQuietly(socket)
                    return SinkDialResult.NoConnection()
                }
                note(runToken, "RTSP connected to $host:${PrimarySinkBeacon.RTSP_CONTROL_PORT} (attempt $attempt)")
                return SinkDialResult.Connected(socket)
            } catch (err: Exception) {
                if (!connectStarted) window.otherFailure()
                closeQuietly(socket)
                if (attempt == 1 || attempt % 5 == 0) {
                    noteWarn(runToken, "RTSP dial $host attempt $attempt failed: ${err.message}")
                }
            }
            val relation = observe()
            if (relation == SinkGroupRelation.DOWN || relation == SinkGroupRelation.SUPERSEDED) {
                return SinkDialResult.NoConnection()
            }
            SystemClock.sleep(GROUP_POLL_MS)
        }
        val expired = SystemClock.elapsedRealtime() >= deadline
        val relation = if (expired && isCurrentSource(runToken.source)) observe() else SinkGroupRelation.UNKNOWN
        if (expired && alive(gen)) noteWarn(runToken, "RTSP dial window expired before connection")
        return window.finish(expired, isCurrentRun(runToken), relation == SinkGroupRelation.SAME)
    }

    private data class ServeResult(
        val reachedPlay: Boolean,
        val selected: VideoMode?,
        val touchEnabled: Boolean?,
        val terminalFailure: RtspFailure? = null,
    )

    private fun registerClient(runToken: SinkRunToken, socket: Socket): Boolean {
        val requestLock = Any()
        var cancelled = false
        var accepted = false
        val registered = CountDownLatch(1)
        val posted = mainHandler.post {
            try {
                var previous: Socket? = null
                synchronized(requestLock) {
                    if (!cancelled && isCurrentRun(runToken) && eventArbiter.run == runToken) {
                        previous = activeClient.getAndSet(socket)
                        accepted = true
                    }
                }
                val oldClient = previous
                if (oldClient != null && oldClient !== socket) {
                    closeQuietly(oldClient)
                    resetPlayback()
                }
            } finally {
                registered.countDown()
            }
        }
        val completed = posted && registered.await(MAIN_CALLBACK_WAIT_MS, TimeUnit.MILLISECONDS)
        return synchronized(requestLock) {
            if (!completed || !accepted || !isCurrentRun(runToken)) {
                cancelled = true
                activeClient.compareAndSet(socket, null)
                false
            } else {
                true
            }
        }
    }

    /** Runs one RTSP session and returns its run-local result. */
    private fun serve(
        socket: Socket,
        command: WfdAdvertiseCommand,
        gen: Int,
        runToken: SinkRunToken,
        onGroupDown: () -> Unit,
        onSuperseded: () -> Unit,
    ): ServeResult {
        if (!registerClient(runToken, socket)) {
            closeQuietly(socket)
            return ServeResult(false, null, null)
        }
        var reachedPlay = false
        var lastSelected: VideoMode? = null
        var lastLatencyRole = PlaybackLatencyRole.NORMAL
        val offer = connectionOffer(command, runToken, onGroupDown, onSuperseded) ?: run {
            activeClient.compareAndSet(socket, null)
            closeQuietly(socket)
            return ServeResult(false, null, null)
        }
        val capabilities = WfdCapabilityTable(
            offer.modes, offer.preferred, offer.broadcastName, offer.touchEnabled, offer.maxVideoBitrateBps,
        )
        if (offer.touchEnabled) {
            note(
                runToken,
                "interactive offer microsoft_max_bitrate=${capabilities.advertisedMaxBitrateBps} " +
                    "preferred=${offer.preferred?.format() ?: "none"} modes=${offer.modes.size}",
            )
        }
        val session = RtspSinkSession(capabilities, telemetry = telemetry)
        var lastAudioMuted = session.audioMuted
        val trace = openNegotiationTrace(appContext, runToken.sequence)
        val buffer = RtspMessageBuffer()
        val chunk = ByteArray(8192)
        val connectedAt = SystemClock.elapsedRealtime()
        var sawData = false
        var poked = false
        var uibcAdmitted = false
        val uibcHost = (socket.remoteSocketAddress as? InetSocketAddress)?.address?.hostAddress
        var pump: PlayState? = null
        val groupWatch = SinkLiveGroupReader.watch(GROUP_POLL_MS)
        fun groupChanged(): Boolean {
            val sample = groupWatch.poll(SystemClock.elapsedRealtime()) ?: return false
            val relation = runToken.observation?.let { observation ->
                observeBoundGroup(runToken.source, observation) { sample.snapshot }
            } ?: SinkGroupRelation.UNKNOWN
            return when (relation) {
                SinkGroupRelation.DOWN -> {
                    trace?.observeState("GROUP_DOWN")
                    onGroupDown()
                    true
                }
                SinkGroupRelation.SUPERSEDED -> {
                    trace?.observeState("SUPERSEDED")
                    onSuperseded()
                    true
                }
                SinkGroupRelation.SAME, SinkGroupRelation.UNKNOWN -> false
            }
        }
        try {
            socket.tcpNoDelay = true
            socket.soTimeout = READ_TIMEOUT_MS
            val input = socket.getInputStream()
            val output = socket.getOutputStream()
            val currentState = PlayState(session, output, runToken, socket)
            pump = currentState
            mainHandler.post {
                if (ownsClient(currentState)) playState.set(currentState)
            }
            fun reconcileUibc() {
                if (!ownsClient(currentState)) return
                val port = session.uibcPort
                if (port <= 0) {
                    if (uibcAdmitted) {
                        UibcTouchChannel.withdrawEndpoint()
                        UibcTouchChannel.onStatus = null
                        uibcAdmitted = false
                        note(runToken, "UIBC endpoint withdrawn")
                    }
                    return
                }
                val host = uibcHost ?: return
                val snapshot = MiraxApp.instance.session.snapshot()
                // Touch and panel stay live gates in the input router; the visible picture authorizes the endpoint.
                val authorized = snapshot.showPicture
                if (!uibcAdmitted && !authorized) return
                if (!uibcAdmitted) {
                    note(
                        runToken,
                        "UIBC endpoint port=$port hidType=${session.uibcHidType} " +
                            "desktop=${session.uibcDesktopHidTypes}",
                    )
                    UibcTouchChannel.onStatus = { line -> note(runToken, line) }
                }
                val endpoint = UibcTouchChannel.Endpoint(
                    host = host,
                    port = port,
                    hidType = session.uibcHidType,
                    desktopHidTypes = session.uibcDesktopHidTypes,
                    physicalSize = offer.displaySize,
                )
                if (!UibcTouchChannel.admitEndpoint(endpoint, session.uibcEnabled, authorized, offer.displaySize)) {
                    return
                }
                uibcAdmitted = true
                session.selectedMode?.let { UibcTouchChannel.setPictureSize(it.width, it.height) }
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
                    if (!sawData && !poked && SystemClock.elapsedRealtime() - connectedAt >= POKE_AFTER_MS) {
                        poked = true
                        writeRequest(currentState, session.requestOptionsPoke(), "OPTIONS")
                    }
                    if (!uibcAdmitted) reconcileUibc()
                    if (!serviceControl(currentState, offer.touchEnabled, trace)) break@loop
                    continue@loop
                }
                if (n < 0) trace?.observeState("EOF")
                if (n < 0) {
                    note(runToken, "RTSP closed by source")
                    break
                }
                sawData = true
                if (!buffer.append(chunk, n)) {
                    noteWarn(runToken, "RTSP control message exceeded buffer bound")
                    break@loop
                }
                while (true) {
                    if (!ownsClient(currentState) || groupChanged()) break@loop
                    val message = buffer.next()
                    if (message == null) {
                        if (buffer.failed) {
                            noteWarn(runToken, "RTSP control message framing rejected")
                            break@loop
                        }
                        break
                    }
                    noteExchange(runToken, incoming = true, message, offer.preferred)
                    val flushed = session.replyAndFlush(
                        message,
                        output,
                        trace,
                        { ownsClient(currentState) },
                    ) { reply ->
                        noteExchange(runToken, incoming = false, reply, offer.preferred)
                    }
                    if (!flushed) break@loop
                    if (session.audioMuted != lastAudioMuted) {
                        lastAudioMuted = session.audioMuted
                        note(runToken, "source audio muted=${session.audioMuted}")
                        audioPlayer.setMuted(session.audioMuted)
                    }
                    val selected = session.selectedMode
                    if (selected != null && selected != lastSelected) {
                        lastSelected = selected
                        note(runToken, "source selected ${selected.width}x${selected.height}@${selected.refreshHz}")
                        postRunEffect(currentState) {
                            eventArbiter.action(runToken, SessionAction.SourceSelectedMode(selected))
                        }
                    }
                    val role = session.latencyRole
                    if (role != lastLatencyRole) {
                        lastLatencyRole = role
                        note(runToken, "receiver latency role ${role.wireValue}")
                        postRunEffect(currentState) {
                            synchronized(decoder) {
                                currentState.media?.let { decoder.updateLatencyRole(role) }
                            }
                        }
                    }
                    reconcileUibc()
                    if (session.state == "PLAYING" && !reachedPlay) {
                        if (selected == null || !admitPlayback(currentState, selected, trace)) {
                            noteWarn(runToken, "PLAY rejected locally: missing mode or media route")
                            break@loop
                        }
                        reachedPlay = true
                        note(runToken, "playback started")
                        startPlaybackPower(currentState)
                    }
                    if (session.state == "TEARDOWN" || session.state == "ERROR") {
                        note(runToken, "RTSP session ${session.state}")
                        break@loop
                    }
                }
                // A partial frame and a busy peer must not starve the same control slot.
                if (!serviceControl(currentState, offer.touchEnabled, trace)) break@loop
            }
        } catch (err: Exception) {
            trace?.observeState(if (socket.isClosed) "LOCAL_CLOSE" else "EXCEPTION")
            if (alive(gen)) {
                noteWarn(runToken, "RTSP session ended", err)
            }
        } finally {
            trace?.observeState(if (socket.isClosed) "LOCAL_CLOSE" else "WORKER_EXIT")
            if (reachedPlay) pump?.let(::sendLocalEnd)
            mainHandler.post {
                if (activeClient.compareAndSet(socket, null)) resetPlayback()
            }
            closeQuietly(socket)
            trace?.finish()
        }
        return ServeResult(reachedPlay, lastSelected, offer.touchEnabled, terminalFailureToForward(session, reachedPlay))
    }

    /** A finished token can still deliver terminal evidence, but cannot write or operate media. */
    private fun ownsClient(state: PlayState): Boolean =
        state.end == null && activeClient.get() === state.socket && !state.socket.isClosed &&
            eventArbiter.run == state.runToken && isCurrentRun(state.runToken) &&
            state.runToken.observation?.let(WfdOwnerBridge::isCurrentGroupOwner) == true

    /** Reject callbacks and pump intents from a retired client or RTP binding. */
    private fun ownsMedia(state: PlayState, media: MediaRoute): Boolean =
        playState.get() === state && state.media === media && !media.rtp.isClosed && ownsClient(state)

    /** Runs only on the original RTSP pump; a busy request leaves its intent pending. */
    private fun serviceControl(state: PlayState, touchEnabled: Boolean, trace: NegotiationTrace?): Boolean {
        val session = state.session
        if (!ownsClient(state)) return false
        for (message in session.tick()) {
            if (!writeRequest(state, message, "deferred ${message.substringBefore(' ')}")) return false
        }
        if (session.state == "ERROR" || session.state == "TEARDOWN") {
            if (session.state == "ERROR") trace?.observeState("ERROR")
            return false
        }
        if (session.state != "PLAYING") return true
        val media = state.media ?: return false
        if (!ownsMedia(state, media)) return false
        if (state.power?.mustEnd == true) {
            note(state.runToken, "PLAY thermal critical; ending")
            return false
        }
        val requested = state.requestedIdr.get()
        if (requested != state.flushedIdr) {
            val attempt = synchronized(decoder) {
                decoder.pendingRecoveryRequest().takeIf { ownsMedia(state, media) }
            }
            if (writeRequest(state, session.requestIdr(), "IDR refresh")) {
                state.flushedIdr = requested
                synchronized(decoder) {
                    if (ownsMedia(state, media)) decoder.markIdrRequested(attempt)
                }
            }
        }
        if (!state.uibcEnableSent) {
            state.uibcEnableSent = writeRequest(state, session.requestUibcEnable(), "M15 UIBC enable")
        }
        if (touchEnabled && session.uibcEnabled && session.uibcPort > 0 &&
            !state.lowRoleSent && session.latencyRole == PlaybackLatencyRole.HIGH
        ) {
            state.lowRoleSent = writeRequest(state, session.requestLatencyMode("low"), "receiver role low")
        }
        val reporter = media.rtcp?.stats
        val feedback = reporter?.latestFeedback
        if (reporter != null && feedback != null) {
            // A cap decrease no longer requests an IDR; IDRs stay on loss/recovery/touch paths.
            session.offerFeedback(feedback, SystemClock.elapsedRealtimeNanos()) { message ->
                ownsMedia(state, media) && reporter.latestFeedback === feedback &&
                    writeRequest(state, message, "runtime bitrate cap")
            }
        }
        return session.state != "ERROR"
    }

    /** @return True only after the current socket accepted the whole request. */
    private fun writeRequest(state: PlayState, message: String, label: String): Boolean {
        if (message.isEmpty() || !ownsClient(state)) return false
        state.output.write(message.toByteArray(StandardCharsets.US_ASCII))
        state.output.flush()
        note(state.runToken, "RTSP >> $label")
        return true
    }

    /** Revoke normal writes on main. A blocked writer must not depend on a read timeout. */
    private fun retireClient(reason: String, graceful: Boolean) {
        eventArbiter.run?.let { eventArbiter.log(it, "I/MiraxSink: disconnect: $reason") }
        val socket = activeClient.get() ?: return
        val state = playState.get()
        if (graceful && state != null && state.socket === socket && ownsClient(state)) {
            state.end = LocalEnd(stopSequence.get(), SystemClock.elapsedRealtime() + LOCAL_CLOSE_MS)
            CoroutineScope(Dispatchers.IO).launch {
                delay(LOCAL_CLOSE_MS)
                closeQuietly(socket)
            }
        } else {
            closeQuietly(socket)
        }
        activeClient.compareAndSet(socket, null)
    }

    /** The retiring pump gets one best-effort TEARDOWN, never a reply wait. */
    private fun sendLocalEnd(state: PlayState) {
        val end = state.end ?: return
        if (state.socket.isClosed || stopSequence.get() != end.sequence ||
            SystemClock.elapsedRealtime() >= end.deadlineMs ||
            activeClient.get()?.let { it !== state.socket } == true ||
            state.runToken.observation?.let(WfdOwnerBridge::isCurrentGroupOwner) != true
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

    private fun startRtcp(localPort: Int, remotePort: Int, runToken: SinkRunToken): RtcpChannel? {
        if (remotePort <= 0) {
            note(runToken, "RTCP not negotiated (no server_port pair)")
            return null
        }
        val channel = RtcpChannel()
        if (!channel.start(localPort, remotePort, appContext)) {
            noteWarn(runToken, "RTCP unavailable on $localPort; continuing without feedback")
            return null
        }
        note(runToken, "RTCP RR → source :$remotePort (local $localPort)")
        return channel
    }

    /** Bind on the pump, then let main claim the route before reporting a successful PLAY. */
    private fun admitPlayback(state: PlayState, mode: VideoMode, trace: NegotiationTrace?): Boolean {
        val token = state.runToken
        val port = state.session.rtpPort()
        val socket = DatagramSocket(null)
        val request = SinkOfferRequest<Boolean>()
        val ready = CountDownLatch(1)
        var admitted = false
        try {
            socket.reuseAddress = true
            socket.receiveBufferSize = 4 * 1024 * 1024
            socket.bind(InetSocketAddress(P2pNetworkBinder.localP2pAddress(), port))
            if (!P2pNetworkBinder.bind(appContext, socket)) {
                noteWarn(token, "RTP P2P bind failed on $port")
                return false
            }
            note(token, "RTP listening on $port receiveBuffer=${socket.receiveBufferSize}")
            if (!mainHandler.post {
                try {
                    if (!request.start() || !ownsClient(state) || playState.get() !== state ||
                        !request.beginCommit()
                    ) return@post
                    val started = eventArbiter.admitPlay(token) {
                        val rtcp = startRtcp(state.session.rtcpPort(), state.session.rtcpServerPort, token)
                        if (!ownsClient(state) || playState.get() !== state || socket.isClosed || state.media != null) {
                            rtcp?.stop()
                            return@admitPlay false
                        }
                        val media = MediaRoute(socket, rtcp)
                        state.media = media
                        telemetry.reset()
                        decoder.setTimestampedVsyncEnabled(timestampedVsyncPreference())
                        decoder.setFormat(
                            mode.width,
                            mode.height,
                            mode.refreshHz,
                            state.session.latencyRole,
                            resolveRuntimeMode = { width, height ->
                                state.session.runtimeSelectedModeFor(width, height)
                            }
                        ) { candidate ->
                            ownsClient(state) && ownsMedia(state, media) &&
                                state.session.acceptsAvcPictureMode(candidate)
                        }
                        if (!ownsMedia(state, media)) return@admitPlay false
                        startRtpReader(media, mode, state, trace)
                        startHardwareCursor(token)
                        ownsMedia(state, media)
                    }
                    request.complete(started)
                } catch (err: Exception) {
                    noteWarn(token, "Media admission failed", err)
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
            noteWarn(token, "RTP startup failed on $port", err)
            return false
        } finally {
            if (!admitted) {
                request.cancel()
                closeQuietly(socket)
            }
        }
    }

    /** The bound socket and reader share one PLAY. Only the receive thread advances its deadlines. */
    private fun startRtpReader(media: MediaRoute, mode: VideoMode, state: PlayState, trace: NegotiationTrace?) {
        val runToken = state.runToken
        val socket = media.rtp
        val rtcp = media.rtcp
        fun ownsMedia(): Boolean = ownsMedia(state, media)
        val presentationClock = PresentationClock()
        synchronized(decoder) { decoder.setPresentationClock(presentationClock) }
        val audioSource = state.socket.inetAddress?.hostAddress ?: "source"
        var audioSessionId: Long? = null
        fun startAudio() {
            synchronized(audioPlayer) {
                if (ownsMedia()) {
                    audioPlayer.start(trace?.pcmObserver { ownsMedia() })
                    audioSessionId = audioPlayer.snapshot()?.sessionId
                    audioPlayer.setMuted(state.session.audioMuted)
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
            activeVideoRefreshHz = { decoder.inputFps },
            latestFeedback = { rtcp?.stats?.latestFeedback },
            telemetry = telemetry,
            onArrival = { data, length, from, arrivalNanos ->
                if (ownsMedia()) {
                    rtcp?.onRtp(data, length, from, arrivalNanos)
                    val now = arrivalNanos / 1_000_000L
                    val gap = now - lastRtpElapsed
                    if (lastRtpElapsed == 0L) {
                        note(runToken, "first RTP packet from $from")
                    } else if (gap >= 80L && now - lastRtpGapLogMs >= 200L) {
                        lastRtpGapLogMs = now
                        val detail = "RTP gap_ms=$gap au_since=$auSinceGap from=$from"
                        postRunEffect(state) { if (ownsMedia()) Log.w(TAG, detail) }
                        auSinceGap = 0
                    }
                    lastRtpElapsed = now
                }
            },
            onVideo = { sample ->
                synchronized(decoder) {
                    if (ownsMedia()) {
                        auSinceGap++
                        decoder.submitAccessUnit(sample.bytes, sample.pts90kHz)
                    }
                }
            },
            onAudio = { sample ->
                synchronized(audioPlayer) {
                    if (ownsMedia()) {
                        audioSessionId?.let {
                            submitAudioSample(audioPlayer, sample, it, audioSource, presentationClock)
                        }
                    }
                }
            },
            onEvent = { event ->
                if (event == WfdRtpReader.Event.VIDEO_EVICTED) videoEvictions++
                if (event == WfdRtpReader.Event.AUDIO_EVICTED) audioEvictions++
                if (event == WfdRtpReader.Event.SOURCE_CHANGED) {
                    // startAudio() cancels the old session, whose audioStopped() resets the clock once.
                    synchronized(decoder) {
                        if (ownsMedia()) {
                            decoder.reset()
                            decoder.setFormat(
                                mode.width,
                                mode.height,
                                mode.refreshHz,
                                state.session.latencyRole,
                                resolveRuntimeMode = { width, height ->
                                    state.session.runtimeSelectedModeFor(width, height)
                                }
                            ) { candidate ->
                                ownsMedia() && state.session.acceptsAvcPictureMode(candidate)
                            }
                        }
                    }
                    if (ownsMedia()) startAudio()
                } else if (event == WfdRtpReader.Event.RTP_GAP || event == WfdRtpReader.Event.VIDEO_DAMAGE ||
                    event == WfdRtpReader.Event.MEDIA_DAMAGE || event == WfdRtpReader.Event.VIDEO_EVICTED
                ) {
                    synchronized(decoder) {
                        if (ownsMedia()) decoder.onVideoDiscontinuity()
                    }
                }
            },
        )
        Thread({
            val buf = ByteArray(64 * 1024)
            val packet = DatagramPacket(buf, buf.size)
            var timeoutMs = 0
            try {
                while (ownsMedia()) {
                    val deadline = reader.nextDeadlineNanos()
                    val remaining = if (deadline == null) 0L else deadline - SystemClock.elapsedRealtimeNanos()
                    if (deadline != null && remaining <= 0) {
                        reader.onIdle(SystemClock.elapsedRealtimeNanos())
                        continue
                    }
                    // A zero socket timeout means no pending work, not an immediate wake.
                    val waitMs = ((remaining + 999_999L) / 1_000_000L).toInt()
                    if (waitMs != timeoutMs) {
                        socket.soTimeout = waitMs
                        timeoutMs = waitMs
                    }
                    packet.length = buf.size
                    val beforeReceive = trace?.streamEpoch ?: 0
                    try {
                        socket.receive(packet)
                    } catch (_: SocketTimeoutException) {
                        if (ownsMedia()) reader.onIdle(SystemClock.elapsedRealtimeNanos())
                        continue
                    }
                    val arrivalNanos = SystemClock.elapsedRealtimeNanos()
                    if (!ownsMedia()) break
                    if (trace != null && traceDemux != null) {
                        val epoch = trace.packetEpoch(beforeReceive, state.socket.inetAddress, packet)
                        traceDemux.pushRtp(buf, packet.length, epoch)
                    }
                    reader.receive(buf, packet.length, packet.address, arrivalNanos)
                }
            } catch (err: Exception) {
                if (ownsMedia()) {
                    noteWarn(runToken, "RTP reader failed", err)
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

    private fun startHardwareCursor(runToken: SinkRunToken) {
        if (!WfdCapabilityTable.ADVERTISE_HARDWARE_CURSOR) {
            note(runToken, "hardware cursor off (local echo)")
            return
        }
        MicrosoftCursorChannel.onStatus = { line -> note(runToken, line) }
        MicrosoftCursorChannel.open(appContext)
        note(runToken, "hardware cursor advertised on ${MicrosoftCursorChannel.UDP_PORT}")
    }

    private fun stopHardwareCursor() {
        MicrosoftCursorChannel.close()
        MicrosoftCursorChannel.onStatus = null
    }

    private fun resetPlayback() {
        val retired = playState.getAndSet(null)
        stopPlaybackPower(retired)
        val media = retired?.media
        retired?.media = null
        closeQuietly(media?.rtp)
        media?.rtcp?.stop()
        UibcTouchChannel.close()
        UibcTouchChannel.onStatus = null
        stopHardwareCursor()
        audioPlayer.stop()
        decoder.reset()
        decoder.setPresentationClock(null)
    }

    private fun stop(reason: String): Int {
        Log.i(TAG, "stop ($reason)")
        stopSequence.incrementAndGet()
        retireClient(reason, graceful = reason == "advertise off")
        automaticEnd.clear()
        val stoppedGeneration = generation.incrementAndGet()
        running.set(false)
        sourceBinding.set(null)
        registeredBinding.set(null)
        eventArbiter.stop()
        resetPlayback()
        SessionHost.onSinkStopped()
        if (generation.get() == stoppedGeneration && !running.get()) {
            PictureActivity.finishIfShowing()
        }
        return stoppedGeneration
    }

    private fun openPicture() {
        val ctx = appContext ?: return
        mainHandler.post {
            ctx.startActivity(
                Intent(ctx, PictureActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP),
            )
        }
    }

    private fun scheduleEndRetry(retry: () -> Unit): Boolean {
        val posted = mainHandler.postDelayed({ retry() }, GROUP_POLL_MS / 2)
        if (!posted) Log.w(TAG, "Guarded end retry could not be posted")
        return posted
    }

    private fun isCurrentAutomaticEnd(token: SinkRunToken, stoppedAt: Long): Boolean =
        stopSequence.get() == stoppedAt && isCurrentRun(token) &&
            token.observation?.let(WfdOwnerBridge::isCurrentGroupOwner) == true

    private fun postEndSession(runToken: SinkRunToken, played: Boolean) {
        val stoppedAt = stopSequence.get()
        mainHandler.post {
            dispatchSinkEnd(
                original = runToken.observation,
                isCurrent = { isCurrentAutomaticEnd(runToken, stoppedAt) },
                submit = {
                    automaticEnd.submit(runToken, stoppedAt, ::isCurrentAutomaticEnd, WfdOwnerBridge::submitEndSession)
                },
                finishLocalStream = {
                    PictureActivity.finishIfShowing()
                    if (played) eventArbiter.action(runToken, SessionAction.ConnectionEnded)
                },
            )
        }
    }

    private fun isCurrentSource(source: SinkAttemptSource): Boolean =
        alive(source.generation) && sourceBinding.get()?.source == source &&
            eventArbiter.isSource(source) && !endedByUser.get()

    private fun postGenerationAction(gen: Int, action: SessionAction) {
        val ctx = appContext ?: return
        mainHandler.post {
            if (alive(gen)) SessionHost.dispatchConnectionEvent(ctx, action)
        }
    }

    private fun postSourceLog(source: SinkAttemptSource, line: String, warning: Boolean = false) {
        mainHandler.post {
            if (isCurrentSource(source)) {
                if (warning) Log.w(TAG, line) else Log.i(TAG, line)
            }
        }
    }

    private fun isCurrentRun(runToken: SinkRunToken): Boolean =
        isCurrentSource(runToken.source) && eventArbiter.isRun(runToken)

    /** Recheck socket ownership at dispatch, including work queued before replacement. */
    private fun postRunEffect(state: PlayState, effect: () -> Unit) {
        mainHandler.post {
            if (playState.get() === state && ownsClient(state)) effect()
        }
    }

    private fun postGroupDrop(source: SinkAttemptSource, runToken: SinkRunToken?, played: Boolean) {
        mainHandler.post {
            if (alive(source.generation) && !endedByUser.get() && eventArbiter.isSource(source)) {
                eventArbiter.drop(source, runToken, played)
            }
        }
    }

    private data class ConnectionOffer(
        val modes: Set<VideoMode>,
        val preferred: VideoMode?,
        val broadcastName: String,
        val touchEnabled: Boolean,
        val maxVideoBitrateBps: Long,
        val displaySize: WfdDisplaySize,
    )

    /** Reads wm size and freezes the current run's M3 offer before RTSP. */
    private fun connectionOffer(
        fallback: WfdAdvertiseCommand,
        runToken: SinkRunToken,
        onGroupDown: () -> Unit,
        onSuperseded: () -> Unit,
    ): ConnectionOffer? {
        val initialDeadline = SystemClock.elapsedRealtime() + MAIN_CALLBACK_WAIT_MS
        val observation = runToken.observation ?: return null
        val observedRevision = observation.ownerRevision ?: return null
        val revision = WfdOwnerBridge.ownerRevision(observation.owner) ?: return null
        if (observedRevision != revision) {
            onSuperseded()
            return null
        }
        val scope = SinkWmReadScope(observation.owner, provisioningFence(), revision)
        fun currentWmScope(): Boolean = isCurrentSinkWmScope(
            scope, observation.owner, provisioningFence(), WfdOwnerBridge.ownerRevision(observation.owner),
        )
        val completedRead = SinkWmSizeReader.requestBeforeDeadline(
            scope, initialDeadline, SystemClock::elapsedRealtime,
        ) { isCurrentRun(runToken) && currentWmScope() } ?: return null
        val deadline = minOf(initialDeadline, completedRead.deadlineMs)
        if (!completedRead.await(deadline - SystemClock.elapsedRealtime()) ||
            SystemClock.elapsedRealtime() >= deadline || !isCurrentRun(runToken) || !currentWmScope()
        ) {
            noteWarn(runToken, "Offer WM read timed out or was superseded")
            return null
        }
        var relation: SinkGroupRelation
        do {
            relation = observeBoundGroup(runToken.source, observation) {
                SinkOfferGroupReader.snapshot(deadline - SystemClock.elapsedRealtime())
            }
            when (relation) {
                SinkGroupRelation.DOWN -> {
                    onGroupDown()
                    return null
                }
                SinkGroupRelation.SUPERSEDED -> {
                    onSuperseded()
                    return null
                }
                SinkGroupRelation.UNKNOWN -> {
                    val remaining = deadline - SystemClock.elapsedRealtime()
                    if (remaining <= 0 || !isCurrentRun(runToken)) return null
                    SystemClock.sleep(minOf(GROUP_POLL_MS, remaining))
                }
                SinkGroupRelation.SAME -> Unit
            }
        } while (relation == SinkGroupRelation.UNKNOWN)
        if (SystemClock.elapsedRealtime() >= deadline || !isCurrentRun(runToken)) return null
        val reading = completedRead.result()
        val latch = CountDownLatch(1)
        val request = SinkOfferRequest<ConnectionOffer>()
        val ctx = appContext
        if (!mainHandler.post {
            if (!request.start()) {
                latch.countDown()
                return@post
            }
            try {
                if (ctx != null && request.isActive() &&
                    isCurrentRun(runToken) && eventArbiter.run == runToken
                ) {
                    val snap = SessionHost.freezeConnectionOffer(
                        ctx,
                        reading,
                        canCommit = {
                            // Re-observe at claim time; worker-loop SAME can go stale before main commit.
                            beginSinkOfferCommit(
                                request,
                                observeBoundGroup(runToken.source, observation),
                                isCurrent = {
                                    SystemClock.elapsedRealtime() < deadline && isCurrentRun(runToken) &&
                                        currentWmScope() && eventArbiter.run == runToken
                                },
                                isOwnerCurrent = { WfdOwnerBridge.isCurrentGroupOwner(observation) },
                            )
                        },
                        isCurrent = {
                            isCurrentRun(runToken) && currentWmScope() && eventArbiter.run == runToken &&
                                WfdOwnerBridge.isCurrentGroupOwner(observation)
                        },
                    ) ?: return@post
                    val frozen = snap.connectionOfferModes as? FrozenAvcOffer ?: return@post
                    if (!request.isActive() || !isCurrentRun(runToken) ||
                        !eventArbiter.offerFrozen(runToken, snap.touchEnabled)
                    ) return@post
                    request.complete(
                        ConnectionOffer(
                            modes = frozen,
                            preferred = frozen.preferredMode,
                            broadcastName = snap.effectiveBroadcastName.ifEmpty { fallback.broadcastName },
                            touchEnabled = snap.touchEnabled,
                            maxVideoBitrateBps = snap.maxVideoBitrateBps,
                            displaySize = SessionHost.pictureDisplaySize(ctx, snap.miraxDisplayId),
                        ),
                    )
                    if (isCurrentRun(runToken)) SessionHost.refreshSinkDiagnostics()
                }
            } finally {
                request.fail()
                latch.countDown()
            }
        }) return null
        val decision = awaitSinkOffer(
            request = request,
            remainingMs = deadline - SystemClock.elapsedRealtime(),
            pollMs = GROUP_POLL_MS,
            waitMs = { waitMs -> latch.await(waitMs, TimeUnit.MILLISECONDS) },
            isCurrent = { isCurrentRun(runToken) },
            onPendingPoll = {
                val relation = observeBoundGroup(runToken.source, runToken.observation)
                when (relation) {
                    SinkGroupRelation.DOWN -> onGroupDown()
                    SinkGroupRelation.SUPERSEDED -> onSuperseded()
                    else -> Unit
                }
            },
        )
        return when (decision) {
            is SinkOfferDecision.Completed -> decision.offer
            else -> {
                noteWarn(runToken, "Offer freeze failed or was cancelled before commit")
                null
            }
        }
    }

    private fun beginConnectionRun(runToken: SinkRunToken, confirmed: P2pGroupState.Up) {
        mainHandler.post {
            if (isCurrentSource(runToken.source)) {
                eventArbiter.begin(runToken, confirmed.sourceAddress, confirmed.sourceDeviceName)
            }
        }
    }

    private fun finishConnectionRun(
        runToken: SinkRunToken,
        succeeded: Boolean,
        selected: VideoMode?,
        touchEnabled: Boolean?,
    ) {
        mainHandler.post { eventArbiter.finish(runToken, succeeded, selected, touchEnabled) }
    }

    private fun note(runToken: SinkRunToken, line: String) {
        mainHandler.post {
            if (isCurrentRun(runToken) && eventArbiter.log(runToken, "I/MiraxSink: $line")) {
                Log.i(TAG, line)
                if (isCurrentRun(runToken)) SessionHost.refreshSinkDiagnostics()
            }
        }
    }

    private fun noteWarn(runToken: SinkRunToken, line: String, err: Exception? = null) {
        val detail = err?.message?.let { "$line: $it" } ?: line
        mainHandler.post {
            if (isCurrentRun(runToken) && eventArbiter.log(runToken, "W/MiraxSink: $detail")) {
                if (err != null) Log.w(TAG, line, err) else Log.w(TAG, line)
                if (isCurrentRun(runToken)) SessionHost.refreshSinkDiagnostics()
            }
        }
    }

    private fun noteExchange(
        runToken: SinkRunToken,
        incoming: Boolean,
        message: String,
        preferred: VideoMode?,
    ) {
        val start = message.lineSequence().firstOrNull().orEmpty().trim()
        val method = start.substringBefore(' ')
        when {
            incoming && method == "OPTIONS" -> note(runToken, "M1 OPTIONS from source")
            !incoming && method == "OPTIONS" -> note(runToken, "M2 OPTIONS to source")
            incoming && method == "GET_PARAMETER" -> {
                val asked = message.lineSequence()
                    .map { it.trim() }
                    .filter { it.startsWith("wfd_") || it.startsWith("microsoft_") }
                    .take(8)
                    .joinToString(" ")
                note(runToken, "M3 GET_PARAMETER $asked".trim())
            }
            !incoming && start.startsWith("RTSP/1.0") && message.contains("wfd_video_formats") -> {
                val label = preferred?.let { "${it.width}x${it.height}@${it.refreshHz}" } ?: "none"
                note(runToken, "M3 reply preferred $label")
            }
            !incoming && message.contains("microsoft_max_bitrate") -> {
                val match = MICROSOFT_MAX_BITRATE_LINE.find(message)
                if (match != null) {
                    note(runToken, "M3 advertise microsoft_max_bitrate=${match.groupValues[1]}")
                }
            }
            incoming && method == "SET_PARAMETER" -> note(runToken, "M4 SET_PARAMETER")
        }
        val arrow = if (incoming) "RTSP << " else "RTSP >> "
        note(runToken, arrow + oneLine(message))
    }

    private fun closeQuietly(closeable: AutoCloseable?) {
        try {
            closeable?.close()
        } catch (_: Exception) {
        }
    }

    private fun oneLine(message: String): String {
        val flat = message.trimEnd().replace("\r\n", " | ")
        return if (flat.length > LOG_LIMIT) flat.substring(0, LOG_LIMIT) + "…" else flat
    }

    private val MICROSOFT_MAX_BITRATE_LINE =
        Regex("microsoft_max_bitrate:\\s*(\\d+)", RegexOption.IGNORE_CASE)
}
