package me.trinitrix.mirax.wfd

import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import me.trinitrix.mirax.SessionHost
import me.trinitrix.mirax.session.SessionAction
import me.trinitrix.mirax.session.SinkAttemptSource
import me.trinitrix.mirax.session.VideoMode
import me.trinitrix.mirax.session.WfdAdvertiseCommand
import me.trinitrix.mirax.ui.projection.PictureActivity
import me.trinitrix.mirax.wfd.rtsp.NegotiationTrace
import me.trinitrix.mirax.wfd.rtsp.openNegotiationTrace

/**
 * App-process Miracast receive shell: group patrol, offer freeze, dial and
 * session-history routing around a per-PLAY [PlaybackRun] deep module.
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
    private val activeRun = AtomicReference<PlaybackRun?>(null)
    private val endedByUser = SinkUserEnd()
    private val automaticEnd = SinkAutomaticEnd()
    private val sourceBinding = AtomicReference<SinkSourceBinding?>(null)
    private val provenDownBinding = AtomicReference<SinkSourceBinding?>(null)
    private val registeredBinding = AtomicReference<SinkSourceBinding?>(null)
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
        decoder.onNeedKeyframe = { activeRun.get()?.onDecoderNeedKeyframe() }
        UibcTouchChannel.onTouchSent = { atMs -> decoder.lastTouchElapsedRealtimeMs = atMs }
    }

    /** Interactive UIBC idle catch-up; forwards to the installed PLAY runtime. */
    fun requestIdrForTouch() {
        activeRun.get()?.requestIdrForTouch()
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
        val run = activeRun.get()
        retireClient("user disconnect", graceful = true)
        automaticEnd.clear()
        val observed = sourceBinding.getAndSet(null)
        val registered = registeredBinding.getAndSet(null)
        val observation = selectSinkEndObservation(eventArbiter.source, registered, observed)
        endedByUser.begin(observation, WfdOwnerBridge::submitEndSession)
        eventArbiter.retireSource()
        resetPlayback(run)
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
                        sinkNote(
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
                        sinkNote(runToken, "Waiting for P2P interface before RTSP dial (attempt $attempt)")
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
                sinkNote(
                    runToken,
                    "RTSP connected to $host:${PrimarySinkBeacon.RTSP_CONTROL_PORT} (attempt $attempt)",
                )
                return SinkDialResult.Connected(socket)
            } catch (err: Exception) {
                if (!connectStarted) window.otherFailure()
                closeQuietly(socket)
                if (attempt == 1 || attempt % 5 == 0) {
                    sinkWarn(runToken, "RTSP dial $host attempt $attempt failed: ${err.message}")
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
        if (expired && alive(gen)) sinkWarn(runToken, "RTSP dial window expired before connection")
        return window.finish(expired, isCurrentRun(runToken), relation == SinkGroupRelation.SAME)
    }

    /** Runs one connected PLAY through its deep module and returns the run-local result. */
    private fun serve(
        socket: Socket,
        command: WfdAdvertiseCommand,
        gen: Int,
        runToken: SinkRunToken,
        onGroupDown: () -> Unit,
        onSuperseded: () -> Unit,
    ): PlaybackResult {
        val liveWatch = SinkLiveGroupReader.watch(GROUP_POLL_MS)
        val observation = runToken.observation
        val groupWatch = object : PlaybackGroupWatch {
            override fun poll(nowMs: Long): SinkGroupRelation? {
                val sample = liveWatch.poll(nowMs) ?: return null
                return observation?.let { current ->
                    observeBoundGroup(runToken.source, current) { sample.snapshot }
                } ?: SinkGroupRelation.UNKNOWN
            }
        }
        val run = PlaybackRun(
            runToken = runToken,
            socket = AndroidPlaybackSocket(socket),
            offerProvider = {
                connectionOffer(command, runToken, onGroupDown, onSuperseded)
            },
            adapters = playbackAdapters(),
            host = playbackHost,
            groupWatch = groupWatch,
            signals = PlaybackSignals(onGroupDown, onSuperseded),
        )
        return run.execute()
    }

    private fun playbackAdapters(): PlaybackAdapters = PlaybackAdapters(
        telemetry = telemetry,
        decoder = AndroidPlaybackDecoder(decoder),
        audio = AndroidPlaybackAudio(audioPlayer),
        uibc = AndroidPlaybackUibc,
        cursor = AndroidPlaybackCursor(appContext),
        network = AndroidPlaybackNetwork(appContext),
        preferences = AndroidPlaybackPreferences,
        powerFactory = AndroidPlaybackPower.Factory(appContext),
    )

    private val playbackHost = object : PlaybackHost {
        override fun ownsRun(token: SinkRunToken): Boolean =
            isCurrentRun(token) && eventArbiter.run == token

        override fun isCurrentOwner(observation: OwnerGroupSnapshot?): Boolean =
            observation != null && WfdOwnerBridge.isCurrentGroupOwner(observation)

        override fun nowMs(): Long = SystemClock.elapsedRealtime()
        override fun nowNanos(): Long = SystemClock.elapsedRealtimeNanos()
        override fun stopSequence(): Long = stopSequence.get()

        override fun postMain(block: () -> Unit): Boolean = mainHandler.post { block() }

        override fun postDelayed(delayMs: Long, block: () -> Unit): Boolean =
            mainHandler.postDelayed({ block() }, delayMs)

        override fun claimActiveRun(run: PlaybackRun): PlaybackClaim =
            PlaybackClaim.Accepted(activeRun.getAndSet(run))

        override fun isActiveRun(run: PlaybackRun): Boolean = activeRun.get() === run
        override fun clearActiveRun(run: PlaybackRun): Boolean = activeRun.compareAndSet(run, null)

        override fun anotherRunActive(run: PlaybackRun): Boolean =
            activeRun.get()?.let { it !== run } == true

        override fun admitPlay(token: SinkRunToken, bindMedia: () -> Boolean): Boolean =
            eventArbiter.admitPlay(token, bindMedia)

        override fun dispatchRunAction(token: SinkRunToken, action: SessionAction): Boolean =
            eventArbiter.action(token, action)

        override fun openTrace(sequence: Long): NegotiationTrace? =
            openNegotiationTrace(appContext, sequence)

        override fun note(token: SinkRunToken, line: String) = sinkNote(token, line)

        override fun warn(token: SinkRunToken, line: String, error: Exception?) =
            sinkWarn(token, line, error)
    }

    /** Revoke normal writes on main. A blocked writer must not depend on a read timeout. */
    private fun retireClient(reason: String, graceful: Boolean) {
        eventArbiter.run?.let { eventArbiter.log(it, "I/MiraxSink: disconnect: $reason") }
        val run = activeRun.get() ?: return
        run.disconnect(graceful)
    }

    private fun resetPlayback(run: PlaybackRun?) {
        if (run != null) {
            run.resetRuntime()
            return
        }
        UibcTouchChannel.close()
        UibcTouchChannel.onStatus = null
        MicrosoftCursorChannel.close()
        MicrosoftCursorChannel.onStatus = null
        audioPlayer.stop()
        decoder.reset()
        decoder.setPresentationClock(null)
    }

    private fun stop(reason: String): Int {
        Log.i(TAG, "stop ($reason)")
        stopSequence.incrementAndGet()
        val run = activeRun.get()
        retireClient(reason, graceful = reason == "advertise off")
        automaticEnd.clear()
        val stoppedGeneration = generation.incrementAndGet()
        running.set(false)
        sourceBinding.set(null)
        registeredBinding.set(null)
        eventArbiter.stop()
        resetPlayback(run)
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

    private fun postGroupDrop(source: SinkAttemptSource, runToken: SinkRunToken?, played: Boolean) {
        mainHandler.post {
            if (alive(source.generation) && !endedByUser.get() && eventArbiter.isSource(source)) {
                eventArbiter.drop(source, runToken, played)
            }
        }
    }

    /** Reads wm size and freezes the current run's M3 offer before RTSP. */
    private fun connectionOffer(
        fallback: WfdAdvertiseCommand,
        runToken: SinkRunToken,
        onGroupDown: () -> Unit,
        onSuperseded: () -> Unit,
    ): PlaybackOffer? {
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
            sinkWarn(runToken, "Offer WM read timed out or was superseded")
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
        val request = SinkOfferRequest<PlaybackOffer>()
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
                    val frozen = snap.connectionOffer ?: run {
                        sinkWarn(runToken, "Offer freeze produced no frozen AVC offer")
                        return@post
                    }
                    if (!request.isActive() || !isCurrentRun(runToken) ||
                        !eventArbiter.offerFrozen(runToken, snap.touchEnabled)
                    ) return@post
                    request.complete(
                        PlaybackOffer(
                            frozen = frozen,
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
                sinkWarn(runToken, "Offer freeze failed or was cancelled before commit")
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

    private fun sinkNote(runToken: SinkRunToken, line: String) {
        mainHandler.post {
            if (isCurrentRun(runToken) && eventArbiter.log(runToken, "I/MiraxSink: $line")) {
                Log.i(TAG, line)
                if (isCurrentRun(runToken)) SessionHost.refreshSinkDiagnostics()
            }
        }
    }

    private fun sinkWarn(runToken: SinkRunToken, line: String, err: Exception? = null) {
        val detail = err?.message?.let { "$line: $it" } ?: line
        mainHandler.post {
            if (isCurrentRun(runToken) && eventArbiter.log(runToken, "W/MiraxSink: $detail")) {
                if (err != null) Log.w(TAG, line, err) else Log.w(TAG, line)
                if (isCurrentRun(runToken)) SessionHost.refreshSinkDiagnostics()
            }
        }
    }

    private fun closeQuietly(closeable: AutoCloseable?) {
        try {
            closeable?.close()
        } catch (_: Exception) {
        }
    }

    private data class PendingSourceRegistration(
        val source: SinkAttemptSource,
        val expected: Pair<SinkAttemptSource?, SinkRunToken?>,
        val stopSequence: Long,
        val request: SinkSourceRegistration,
        val callback: Runnable,
        val deadline: Long,
        var timeoutReported: Boolean = false,
    )
}
