package me.trinitrix.mirax.wfd

import android.content.Context
import android.content.Intent
import android.media.AudioManager
import android.net.wifi.WifiManager
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import me.trinitrix.mirax.MainActivity
import me.trinitrix.mirax.PictureActivity
import me.trinitrix.mirax.SessionHost
import me.trinitrix.mirax.wm.WmSize
import me.trinitrix.mirax.session.ConnectionRunFact
import me.trinitrix.mirax.session.SessionAction
import me.trinitrix.mirax.session.PreferredModeCorrection
import me.trinitrix.mirax.session.StandardVideoModes
import me.trinitrix.mirax.session.VideoMode
import me.trinitrix.mirax.session.WfdAdvertiseCommand
import me.trinitrix.mirax.wfd.rtsp.MpegTsDepacketizer
import me.trinitrix.mirax.wfd.rtsp.RtcpChannel
import me.trinitrix.mirax.wfd.rtsp.RtspMessageBuffer
import me.trinitrix.mirax.wfd.rtsp.RtspSinkSession
import me.trinitrix.mirax.wfd.rtsp.WfdCapabilityTable
import me.trinitrix.mirax.wfd.rtsp.WfdVideoFormatCodec
import me.trinitrix.mirax.wfd.trace.TraceBridge
import me.trinitrix.mirax.wfd.trace.TraceControl
import me.trinitrix.mirax.wfd.trace.TracePesHealth
import java.io.Closeable
import java.io.OutputStream
import java.net.DatagramPacket
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.nio.charset.StandardCharsets
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.withLock

/**
 * Reads numeric identity only from a valid RTP/MP2T header.
 *
 * @param bytes Datagram storage.
 * @param length Valid datagram prefix.
 * @param onValid Receives sequence and timestamp exactly once iff valid.
 * @return True when the header is valid, false for malformed/non-MP2T RTP.
 */
internal inline fun parseTraceRtpHeader(bytes: ByteArray, length: Int, onValid: (sequence: Int, timestamp: Long) -> Unit): Boolean {
    if (length < 12 || length > bytes.size || (bytes[0].toInt() and 0xC0) != 0x80 ||
        (bytes[1].toInt() and 0x7F) != 33
    ) {
        return false
    }
    var offset = 12 + (bytes[0].toInt() and 0x0F) * 4
    if (offset > length) {
        return false
    }
    if ((bytes[0].toInt() and 0x10) != 0) {
        if (offset + 4 > length) {
            return false
        }
        val words = ((bytes[offset + 2].toInt() and 0xFF) shl 8) or
            (bytes[offset + 3].toInt() and 0xFF)
        offset += 4 + words * 4
    }
    val padding = if ((bytes[0].toInt() and 0x20) != 0) {
        bytes[length - 1].toInt() and 0xFF
    } else {
        0
    }
    if (offset > length - padding ||
        (bytes[0].toInt() and 0x20) != 0 && padding == 0
    ) {
        return false
    }
    val sequence = ((bytes[2].toInt() and 0xFF) shl 8) or (bytes[3].toInt() and 0xFF)
    val timestamp = ((bytes[4].toLong() and 0xFFL) shl 24) or
        ((bytes[5].toLong() and 0xFFL) shl 16) or
        ((bytes[6].toLong() and 0xFFL) shl 8) or
        (bytes[7].toLong() and 0xFFL)
    onValid(sequence, timestamp)
    return true
}

/**
 * Maps demux PES anomaly signals to advisory health flags.
 *
 * Health never discards bytes; the caller still submits the sample.
 *
 * @param continuityAnomalies Continuity gap/duplicate count inside the PES.
 * @param boundaryGap True when a continuity gap preceded this PES.
 * @param transportError True when any fragment had the transport error bit.
 * @param truncated True when a declared PES length was cut short.
 * @return Bitmask of [TracePesHealth] flags, 0 when healthy.
 */
internal fun pesHealthFlagsForSample(
    continuityAnomalies: Int,
    boundaryGap: Boolean,
    transportError: Boolean,
    truncated: Boolean,
): Int {
    var flags = 0
    if (continuityAnomalies > 0) {
        flags = flags or TracePesHealth.CONTINUITY_ANOMALY
    }
    if (boundaryGap) {
        flags = flags or TracePesHealth.BOUNDARY_GAP
    }
    if (transportError) {
        flags = flags or TracePesHealth.TRANSPORT_ERROR
    }
    if (truncated) {
        flags = flags or TracePesHealth.TRUNCATED
    }
    return flags
}

/** Hands the actual demux payload and provenance to the existing audio owner. */
internal fun submitAudioSample(
    player: LpcmAudioPlayer,
    sample: MpegTsDepacketizer.AudioSample,
    sessionId: Long? = null,
    source: String? = null,
) {
    player.submit(sample.bytes, sample.sourcePts90k, sessionId, source)
}

/** Counts receiver events for one PLAY connection, independent of tracing. */
internal class PlaybackCounters {
    val rtpGaps = AtomicLong()
    val burstSuppressed = AtomicLong()
    val inputStarved = AtomicLong()
    @Volatile var audioSessionId: Long? = null
}

/** One overlay sample; an unobserved native underrun count is null. */
internal data class PlaybackDebugStats(
    val rtpGaps: Long,
    val burstSuppressed: Long,
    val inputStarved: Long,
    val underrunCount: Int?,
)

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
    // Short so RTSP keepalives / IDR flushes are not stuck behind a full second.
    private const val READ_TIMEOUT_MS = 50
    private const val POKE_AFTER_MS = 2_000L
    /**
     * PLY-015 budget: complete inbound messages handled before one control tick.
     *
     * Basis is the existing pump cadence ([READ_TIMEOUT_MS] = 50 ms idle read
     * boundary) and the existing exchange deadline (`RtspSinkSession`
     * TRANSACTION_TIMEOUT_MS = 5 s), not a measured device latency. Eight
     * messages is the bounded inner work per tick; buffered messages stay
     * queued, unwritten and in wire order.
     */
    private const val CONTROL_TICK_MESSAGE_BATCH = 8
    /**
     * PLY-015 budget: minimum spacing between owner polls in the shared tick.
     *
     * Equal to the existing [READ_TIMEOUT_MS] timeout cadence, so the fairness
     * fix cannot raise poll frequency above what the timeout path already did.
     */
    private const val OWNER_POLL_MIN_INTERVAL_MS = 50L
    /**
     * Interactive sessions need enough microsoft_max_bitrate that Windows keeps
     * encoding during motion. A user floor of 1 Mbps made the source go sparse
     * (few frames/sec) even when UIBC was active; 8 Mbps still measured ~2 Mbps
     * on device, so the interactive floor/cap sit higher.
     */
    private const val INTERACTIVE_BITRATE_FLOOR_BPS = 12_000_000L
    private const val INTERACTIVE_BITRATE_CAP_BPS = StandardVideoModes.BITRATE_CAP_BPS
    /**
     * Gap since the previous UIBC input before a touch may request one IDR.
     * Idle-only: mid-gesture IDR was ~500ms Windows RTT and caused cursor drift
     * while UIBC reports piled up behind each keyframe.
     */
    private const val TOUCH_IDLE_IDR_INPUT_GAP_MS = 1_500L
    /** Idle-resume IDR rate limit. */
    private const val TOUCH_IDLE_IDR_MIN_INTERVAL_MS = 4_000
    private const val LOG_LIMIT = 700
    /** Bounded local TEARDOWN budget; pump path only, no main-thread wait. */
    internal const val LOCAL_TEARDOWN_TIMEOUT_MS = 400L
    /** Minimum gap between IDR busy notes; latch retry keeps flag. */
    private const val IDR_BUSY_NOTE_MIN_INTERVAL_MS = 1_000L
    private const val RTP_GAP_MS = 80L

    val decoder: H264SurfaceDecoder = H264SurfaceDecoder()

    private val defaultPlaybackMode = VideoMode(1920, 1080, 60)
    private val mainHandler = Handler(Looper.getMainLooper())
    private val running = AtomicBoolean(false)
    private val generation = AtomicInteger(0)
    private val transportGate = java.util.concurrent.locks.ReentrantLock()
    private val powerCleanup = CoroutineScope(Dispatchers.IO)
    private var activePlaybackPower: PlaybackPower? = null // Guarded by transportGate.
    @Volatile private var activePlaybackCounters: PlaybackCounters? = null
    private var rtpOwnerGeneration: Int? = null
    private val rtpSubmissions = ArrayDeque<() -> Unit>()
    private var submittingRtp = false
    private val nextTraceSessionId = AtomicLong(0L)
    private val lastCommand = AtomicReference<Pair<WfdAdvertiseCommand, VideoMode?>?>(null)
    private val activeClient = AtomicReference<Socket?>(null)
    private var picturePrewarm: PicturePrewarm? = null // Guarded by transportGate.
    private val endedByUser = AtomicBoolean(false)
    private val lastTouchEnabled = AtomicBoolean(true)
    private val connectionRunOpen = AtomicBoolean(false)
    private val idrNeeded = AtomicBoolean(false)
    private val lastTouchIdleIdrMs = AtomicInteger(0)
    private val lastUibcActivityMs = AtomicInteger(0)
    private val rtspIdrLock = Any()
    @Volatile
    private var lastIdrBusyNoteMs: Long = -1_000L
    private val playSession = AtomicReference<RtspSinkSession?>(null)
    private val playOutput = AtomicReference<OutputStream?>(null)
    /** Last microsoft latency mode reported by the source (log / diagnostics). */
    @Volatile
    private var lastLatencyModeSeen: String = ""
    @Volatile
    internal var rtpSocket: P2pDatagrams? = null
        private set
    internal var rtpSocketFactory: () -> P2pDatagrams = { NativeP2pDatagrams() }
    internal var rtpAudioStart: () -> Unit = { audioPlayer.start() }
    internal var rtpAudioStop: () -> Unit = { audioPlayer.stop() }
    internal var rtpReaderRunner: (Runnable) -> Unit = { task ->
        Thread(task, "mirax-rtp").apply { isDaemon = true }.start()
    }
    internal var bindRtspSocket: (Socket) -> P2pBindingResult = { P2pNetworkBinder.bind(appContext, it) }
    internal var bindingReporter: (String) -> Unit = { note(it) }
    /** JVM seams: replace the main-thread queue and its connection event consumer. */
    internal var postConnectionEvent: (Runnable) -> Unit = { if (appContext != null) mainHandler.post(it) }
    internal var deliverConnectionEvent: (SessionAction) -> Unit = { action ->
        appContext?.let { ctx ->
            val snapshot = SessionHost.dispatchConnectionEvent(ctx, action)
            if (action == SessionAction.ConnectionEnded && !snapshot.showPicture) {
                PictureActivity.current()?.finishPlayback()
            }
        }
    }
    /** JVM seams: prewarm dispatch and window launch only; production posts on the main handler. */
    internal var postPicturePrewarm: (Runnable) -> Unit = { mainHandler.post(it) }
    internal var launchPicturePrewarm: (String, () -> Boolean) -> Unit = { id, claim ->
        MainActivity.launchPicturePrewarm(id, claim)
    }
    /** PLY-015 pump seams: production values unchanged; tests drive owner and clocks. */
    internal var ownerGroupState: () -> String? = { WfdOwnerBridge.groupState() }
    internal var rtspSessionClockMs: () -> Long = System::currentTimeMillis
    internal var pumpElapsedMs: () -> Long = { SystemClock.elapsedRealtime() }
    private val audioPlayer = LpcmAudioPlayer(onFailure = { failure ->
        noteWarn("Audio session=${failure.sessionId} owner=${failure.ownerSessionId} ${failure.reason}: ${failure.detail}", failure.cause)
    })
    internal val rtcpChannel = RtcpChannel()
    private var appContext: Context? = null
    /** JVM seam: resolves AudioManager without touching platform services in unit tests. */
    internal var resolveAudioManager: (Context?) -> AudioManager? = { context ->
        try {
            context?.getSystemService(AudioManager::class.java)
        } catch (_: Exception) {
            null
        }
    }

    /** Actual start/stop transport prefix; callers supply only the existing input cleanup operations. */
    internal interface TransportLifetime {
        val currentGeneration: Int
        /** Starts the next real worker generation without launching native group discovery. */
        fun beginGeneration(): Int
        /** Runs the same invalidation/retirement prefix used by public sync and restart. */
        fun cancel(retireInputChannels: () -> Unit)
    }

    internal val transportLifetime: TransportLifetime = object : TransportLifetime {
        override val currentGeneration: Int get() = generation.get()

        override fun beginGeneration(): Int = transportGate.withLock {
            val gen = generation.incrementAndGet()
            running.set(true)
            gen
        }

        override fun cancel(retireInputChannels: () -> Unit) {
            val (retired, power) = transportGate.withLock {
                generation.incrementAndGet()
                running.set(false)
                val client = activeClient.getAndSet(null)
                val rtp = detachRtpLocked()
                val rtcp = rtcpChannel.detachForCancel()
                val owner = activePlaybackPower
                activePlaybackPower = null
                Triple(client, rtp, rtcp) to owner
            }
            power?.let { owner -> powerCleanup.launch { owner.close() } }
            try {
                retirePicturePrewarm()
                closeQuietly(retired.first)
                try {
                    retireInputChannels()
                } finally {
                    closeQuietly(retired.second)
                    drainRtpSubmissions()
                }
            } finally {
                closeQuietly(retired.third)
            }
        }
    }

    init {
        decoder.onNeedKeyframe = { idrNeeded.set(true) }
        decoder.onStatus = { line -> note(line) }
    }

    /**
     * Interactive UIBC catch-up: after a real input idle gap request a single
     * IDR so the first touch after pause is not waiting on a frozen desktop
     * encode.
     *
     * Continuous motion must NOT request IDR — Windows IDR RTT (~500ms) plus a
     * backed-up UIBC write queue is what felt like lag then cursor drift.
     *
     * Latency: M3 answers `low` and we may send one post-PLAY SET_PARAMETER
     * when the source still announces `high`. Repeated mid-scroll nudges used
     * to stall encode; keep that path single-shot per session.
     */
    fun requestIdrForTouch() {
        val now = SystemClock.elapsedRealtime()
        val nowInt = now.toInt()
        val previousActivity = lastUibcActivityMs.getAndSet(nowInt)
        val inputGapMs = if (previousActivity == 0) {
            TOUCH_IDLE_IDR_INPUT_GAP_MS
        } else {
            (nowInt - previousActivity).toLong()
        }

        if (inputGapMs < TOUCH_IDLE_IDR_INPUT_GAP_MS) {
            return
        }
        val previousIdr = lastTouchIdleIdrMs.get()
        if (nowInt - previousIdr < TOUCH_IDLE_IDR_MIN_INTERVAL_MS) {
            return
        }
        if (!lastTouchIdleIdrMs.compareAndSet(previousIdr, nowInt)) {
            return
        }
        idrNeeded.set(true)
        flushIdrNow()
    }

    /**
     * Sync the receive path to the session advertise command.
     *
     * Args:
     *     context: Application context for launching the picture activity.
     *     command: Non-null while broadcast is on and an owner exists.
     *     preferredMode: Explicit preference from the same snapshot as the command.
     */
    fun sync(context: Context, command: WfdAdvertiseCommand?, preferredMode: VideoMode?) {
        appContext = context.applicationContext
        UibcTouchChannel.context = appContext
        publishAudioManager(appContext)
        if (command == null) {
            if (lastCommand.getAndSet(null) != null || running.get()) {
                stop("advertise off")
            }
            return
        }
        val previous = lastCommand.get()?.first
        if (previous != null && previous.hasSameAdvertisement(command) && running.get()) {
            lastCommand.set(command to preferredMode)
            return
        }
        lastCommand.set(command to preferredMode)
        start(command)
    }

    /** Owner changes alone keep the same worker advertisement. */
    private fun WfdAdvertiseCommand.hasSameAdvertisement(other: WfdAdvertiseCommand): Boolean =
        broadcastName == other.broadcastName && modes == other.modes

    /** Publishes AudioManager for audio focus; null-safe, keeps unit tests hermetic. */
    internal fun publishAudioManager(context: Context?) {
        try {
            resolveAudioManager(context)?.let { SystemAudioFocusOwner.audioManager = it }
        } catch (_: Exception) {
        }
    }

    /** Test hook: clears the published manager without touching platform services. */
    internal fun resetAudioManagerForTest() {
        SystemAudioFocusOwner.audioManager = null
    }

    /**
     * End this connection while broadcast stays on: close RTSP and drop the
     * P2P group. The sink does not redial until the owner reports a new group.
     *
     * No main-thread IO wait: when the pump owns the RTSP path it sends the
     * best-effort TEARDOWN inside controlTick; here just flag and return.
     */
    fun dropActiveConnection() {
        endedByUser.set(true)
        if (playSession.get() != null) {
            return
        }
        activeClient.get()?.let { retireRtsp(it) }
        WfdOwnerBridge.endSession()
    }

    private fun start(command: WfdAdvertiseCommand) {
        stop("restart")
        val gen = transportLifetime.beginGeneration()
        Thread({ watchGroup(command, gen) }, "mirax-sink").also {
            it.isDaemon = true
            it.start()
        }
    }

    private fun alive(gen: Int): Boolean = running.get() && transportLifetime.currentGeneration == gen

    /** Owns both platform resources for one admitted PLAY socket. */
    private class PlaybackPower(private val socket: Socket, private val generation: Int) : Closeable {
        private var closed = false
        private var wifiLock: WifiManager.WifiLock? = null
        private var removeThermalListener: (() -> Unit)? = null
        private var lastAction = PlaybackThermalAction.NONE
        @Volatile var mustEnd = false
            private set

        /** @param context Application context; called off the main thread. */
        @Synchronized fun start(context: Context) {
            if (closed || !transportGate.withLock { isCurrentLocked() }) return
            try {
                val manager = context.getSystemService(PowerManager::class.java)
                if (manager == null) {
                    Log.w(TAG, "PLAY thermal service unavailable")
                } else {
                    val listener = PowerManager.OnThermalStatusChangedListener { status ->
                        onThermalStatus(context, status)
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
                    Log.i(TAG, "PLAY Wi-Fi low-latency lock acquired; P2P effect unknown")
                }
            } catch (err: RuntimeException) {
                Log.w(TAG, "PLAY Wi-Fi low-latency lock acquisition failed", err)
            }
        }

        private fun isCurrentLocked(): Boolean = activePlaybackPower === this && ownsRtspLocked(socket, generation)

        /** Checks ownership at delivery time, on the main executor. */
        private fun onThermalStatus(context: Context, status: Int) {
            val action = PlaybackThermalAction.forStatus(status)
            val notify = transportGate.withLock {
                if (!isCurrentLocked() || endedByUser.get() || mustEnd) return
                val changed = lastAction != action
                lastAction = action
                if (action == PlaybackThermalAction.END) mustEnd = true
                changed && action != PlaybackThermalAction.NONE
            }
            if (notify) {
                Log.w(TAG, "PLAY thermal status=$status action=$action")
                PictureActivity.notifyPlaybackThermal(context, critical = action == PlaybackThermalAction.END)
            }
        }

        /** Both normal exit and cancel close only this owner, off the main thread. */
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

    private fun watchGroup(command: WfdAdvertiseCommand, gen: Int) {
        postAction(SessionAction.BecameDiscoverable)
        var groupUp = false
        var sessionRan = false
        while (alive(gen)) {
            when (val state = P2pGroupState.parse(WfdOwnerBridge.groupState())) {
                is P2pGroupState.Up, P2pGroupState.Pending -> {
                    if (!groupUp) {
                        groupUp = true
                        sessionRan = false
                        endedByUser.set(false)
                        Log.i(TAG, "P2P group up")
                        postAction(SessionAction.PrePlayProgress)
                    }
                    if (state is P2pGroupState.Up && !sessionRan && !endedByUser.get()) {
                        val pairing = awaitPairingCompletion(gen, state)
                        if (pairing == PairingResult.Abort) {
                            finishConnectionRun(succeeded = false, selected = null)
                            continue
                        }
                        beginConnectionRun(state.sourceAddress)
                        note(
                            if (state.phoneIsOwner) {
                                "P2P group up (phone is GO); dialing Windows RTSP"
                            } else {
                                "P2P group up (phone is client); dialing source"
                            },
                        )
                        // Windows listens on 7236 whether or not it is GO.
                        val dialed = dial(state.sourceAddress, gen)
                        if (dialed != null) {
                            val (socket, attempt) = dialed
                            sessionRan = true
                            val advertisementSnapshot = lastCommand.get()
                            val prewarm = if (attempt == 1 && pairing == PairingResult.Paired && handoffRtsp(socket, gen)) {
                                // Single optional window from the already observed pairing read; never blocks dial.
                                PicturePrewarmPermit(socket, gen, UUID.randomUUID().toString())
                            } else {
                                null
                            }
                            val outcome = serve(socket, command, gen, advertisementSnapshot, prewarm)
                            if (outcome.reachedPlay) {
                                note(when {
                                    outcome.endedForThermal -> "connection ended: critical thermal status"
                                    endedByUser.get() -> "connection ended by user"
                                    else -> "connection closed by source"
                                })
                            }
                            finishConnectionRun(outcome.reachedPlay, outcome.selected)
                            if (alive(gen)) {
                                WfdOwnerBridge.endSession()
                                postAction(
                                    if (outcome.reachedPlay) SessionAction.ConnectionEnded
                                    else SessionAction.PrePlayGroupDropped,
                                )
                                closePicture()
                            }
                        } else {
                            finishConnectionRun(succeeded = false, selected = null)
                        }
                    }
                }
                P2pGroupState.Down -> {
                    if (groupUp) {
                        groupUp = false
                        Log.i(TAG, "P2P group down")
                        if (!sessionRan && alive(gen)) {
                            postAction(SessionAction.PrePlayGroupDropped)
                        }
                    }
                    endedByUser.set(false)
                }
            }
            SystemClock.sleep(GROUP_POLL_MS)
        }
    }

    /** Owner pairing read; PAIRED may come from saved persistent groups, not per-peer authentication. */
    internal enum class PairingResult { Paired, Cold, Abort }

    /** Positive report only; every other value continues cold as originally, unknown included. */
    internal fun pairingResult(pairingState: String): PairingResult =
        if (pairingState == "PAIRED") PairingResult.Paired else PairingResult.Cold

    private fun awaitPairingCompletion(gen: Int, originalGroup: P2pGroupState.Up): PairingResult {
        val initialState = WfdOwnerBridge.pairingState()
        if (initialState != "PAIRING") return pairingResult(initialState)
        val deadline = SystemClock.elapsedRealtime() + PAIRING_WAIT_MS
        var sameGroup = true
        Log.i(TAG, "Waiting for WPS pairing before RTSP dial")
        while (alive(gen) && SystemClock.elapsedRealtime() < deadline) {
            val observed = P2pGroupState.parse(WfdOwnerBridge.groupState())
            if (observed !is P2pGroupState.Up) return PairingResult.Abort
            if (observed != originalGroup) sameGroup = false
            when (WfdOwnerBridge.pairingState()) {
                "PAIRED" -> {
                    Log.i(TAG, "WPS pairing ready; starting RTSP dial")
                    return if (sameGroup) PairingResult.Paired else PairingResult.Cold
                }
                "UNPAIRED" -> {
                    Log.w(TAG, "WPS pairing did not complete; skipping RTSP dial")
                    return PairingResult.Abort
                }
            }
            SystemClock.sleep(GROUP_POLL_MS)
        }
        Log.w(TAG, "Timed out waiting for WPS pairing; skipping RTSP dial")
        return PairingResult.Abort
    }

    /** @return Whether the admitted endpoint still belongs to this generation at serve handoff. */
    internal fun handoffRtsp(socket: Socket, gen: Int): Boolean = transportGate.withLock {
        ownsRtspLocked(socket, gen)
    }

    private fun ownsRtspLocked(socket: Socket, gen: Int): Boolean =
        alive(gen) && activeClient.get() === socket

    /** Prevent retirement between checking RTSP ownership and updating the shared UIBC channel. */
    private inline fun updateUibcIfOwned(socket: Socket, gen: Int, update: () -> Unit) {
        transportGate.withLock {
            if (!ownsRtspLocked(socket, gen)) return
            update()
        }
    }

    internal fun retireRtsp(socket: Socket) {
        val retired = transportGate.withLock {
            if (activeClient.compareAndSet(socket, null)) {
                rtcpChannel.invalidateUnpublishedStart()
                socket
            } else {
                null
            }
        }
        closeQuietly(retired)
        retirePrewarmForSocket(socket)
    }

    /** Runs one real pre-session TCP attempt; the existing loop retains its deadlines/retry policy. */
    internal fun dialAttempt(host: String, gen: Int, attempt: Int, socket: Socket): Socket? {
        var admitted = false
        try {
            val binding = bindRtspSocket(socket)
            val stale = generation.get() != gen
            bindingReporter("${if (stale) "old-history " else ""}binding RTSP pre-session generation=$gen attempt=$attempt: ${binding.diagnostic()}")
            if (!alive(gen)) {
                closeQuietly(socket)
                return null
            }
            binding.requireUsable()
            admitted = transportGate.withLock {
                if (!alive(gen) || activeClient.get() != null) false else {
                    activeClient.set(socket)
                    true
                }
            }
            if (!admitted) {
                closeQuietly(socket)
                return null
            }
            socket.connect(InetSocketAddress(host, PrimarySinkBeacon.RTSP_CONTROL_PORT), DIAL_TIMEOUT_MS)
            if (!handoffRtsp(socket, gen)) {
                retireRtsp(socket)
                return null
            }
            note("RTSP connected to $host:${PrimarySinkBeacon.RTSP_CONTROL_PORT} (attempt $attempt)")
            return if (handoffRtsp(socket, gen)) socket else null
        } catch (err: Exception) {
            if (admitted) retireRtsp(socket) else closeQuietly(socket)
            throw err
        }
    }

    private fun dial(host: String, gen: Int): Pair<Socket, Int>? {
        val deadline = SystemClock.elapsedRealtime() + DIAL_WINDOW_MS
        var attempt = 0
        while (alive(gen) && SystemClock.elapsedRealtime() < deadline) {
            attempt++
            val socket = Socket()
            try {
                if (dialAttempt(host, gen, attempt, socket) == null) {
                    if (!alive(gen)) {
                        return null
                    }
                    if (P2pGroupState.parse(WfdOwnerBridge.groupState()) !is P2pGroupState.Up) {
                        noteWarn("P2P group ended before the interface became ready")
                        return null
                    }
                    if (attempt == 1 || attempt % 10 == 0) {
                        note("Waiting for P2P interface before RTSP dial (attempt $attempt)")
                    }
                    SystemClock.sleep(GROUP_POLL_MS)
                    continue
                }
                return socket to attempt
            } catch (err: Exception) {
                if (attempt == 1 || attempt % 5 == 0) {
                    noteWarn("RTSP dial $host attempt $attempt failed: ${err.message}")
                }
            }
            if (P2pGroupState.parse(WfdOwnerBridge.groupState()) !is P2pGroupState.Up) {
                return null
            }
            SystemClock.sleep(GROUP_POLL_MS)
        }
        if (alive(gen)) {
            noteWarn("RTSP dial window expired before connection")
        }
        return null
    }

    /**
     * Run one RTSP session on [socket].
     *
     * @param advertisementSnapshot Command and preference captured together by the worker.
     * @return Whether this attempt reached PLAY and its last selected mode, if any.
     */
    internal fun serve(
        socket: Socket,
        command: WfdAdvertiseCommand,
        gen: Int,
        advertisementSnapshot: Pair<WfdAdvertiseCommand, VideoMode?>?,
        prewarm: PicturePrewarmPermit? = null,
    ): ServeOutcome {
        if (!handoffRtsp(socket, gen)) {
            retireRtsp(socket)
            return ServeOutcome(false, null)
        }
        if (prewarm != null && prewarm.socket === socket && prewarm.generation == gen && handoffRtsp(socket, gen)) {
            requestPicturePrewarm(socket, gen, prewarm.id)
        }
        val traceSessionId = nextTraceSessionId.incrementAndGet()
        val traceGeneration = try {
            appContext?.filesDir?.let {
                TraceControl.consumeNextSession(it, traceSessionId)
            } ?: -1L
        } catch (err: Exception) {
            Log.w(TAG, "Trace opt-in unavailable", err)
            -1L
        }
        var reachedPlay = false
        var lastSelected: VideoMode? = null
        var lastLatencyMode = ""
        var lastAudioMuted = false
        val fallbackPreferred = advertisementSnapshot?.takeIf { it.first.hasSameAdvertisement(command) }?.second
        val offer = connectionOffer(command, fallbackPreferred)
        // Respect user-selected resolutions and refresh rates without injecting unrequested @30 modes.
        val advertiseModes = offer.modes
        val advertisePreferred = offer.preferred
        val advertiseBitrate = if (offer.touchEnabled) {
            maxOf(offer.maxVideoBitrateBps, INTERACTIVE_BITRATE_FLOOR_BPS)
                .coerceAtMost(INTERACTIVE_BITRATE_CAP_BPS)
        } else {
            offer.maxVideoBitrateBps
        }
        if (offer.touchEnabled) {
            note(
                "interactive offer bitrate=${advertiseBitrate / 1_000}kbps " +
                    "microsoft_max_bitrate=$advertiseBitrate " +
                    "preferred=${advertisePreferred?.format() ?: "none"} modes=${advertiseModes.size}",
            )
        }
        val capabilities = WfdCapabilityTable(
            advertiseModes,
            advertisePreferred,
            offer.broadcastName,
            offer.touchEnabled,
            advertiseBitrate,
            offer.displaySize,
        )
        val session = RtspSinkSession(capabilities, clockMs = rtspSessionClockMs)
        val demux = MpegTsDepacketizer()
        val buffer = RtspMessageBuffer()
        val chunk = ByteArray(8192)
        val connectedAt = pumpElapsedMs()
        var sawData = false
        var poked = false
        var uibcEnableSent = false
        // PLY-015: bounded tick state. Control work is serviced at most once per
        // message batch or read-timeout event, owner polling at most once per
        // OWNER_POLL_MIN_INTERVAL_MS.
        var lastOwnerPollMs = pumpElapsedMs()
        var pumpOutput: OutputStream? = null
        var uibcHandle: Closeable? = null
        var openedUibcPort = -1
        var cursorHandle: Closeable? = null
        var playbackPower: PlaybackPower? = null
        var rtcpEpoch: Long? = null
        try {
            socket.tcpNoDelay = true
            socket.soTimeout = READ_TIMEOUT_MS
            val input = socket.getInputStream()
            val output = socket.getOutputStream()
            val admitted = transportGate.withLock {
                if (!ownsRtspLocked(socket, gen)) {
                    false
                } else {
                    idrNeeded.set(false)
                    lastLatencyModeSeen = ""
                    playSession.set(session)
                    playOutput.set(output)
                    pumpOutput = output
                    true
                }
            }
            if (!admitted) {
                return ServeOutcome(false, null)
            }
            val uibcHost = (socket.remoteSocketAddress as? InetSocketAddress)?.address?.hostAddress
            /**
             * PLY-015 common tick for every pump path (inbound data batch and
             * read timeout). Expired/matching exchange and payable control go
             * first so a slow owner can never delay them; the owner poll follows
             * and is throttled to the existing timeout cadence.
             *
             * @return false when the loop must stop (exchange expiry/ERROR or
             *   the P2P group is gone for this attempt).
             */
            fun controlTick(): Boolean {
                if (endedByUser.get() || playbackPower?.mustEnd == true) {
                    if (reachedPlay && session.state == "PLAYING") {
                        val teardown = session.requestLocalTeardown()
                        if (teardown.isNotEmpty()) {
                            try {
                                output.write(teardown.toByteArray(StandardCharsets.US_ASCII))
                                output.flush()
                                note("RTSP >> TEARDOWN local end")
                            } catch (err: Exception) {
                                noteWarn("local TEARDOWN send failed", err)
                            }
                        } else {
                            note("local TEARDOWN skipped, wire busy")
                        }
                    } else {
                        note("local TEARDOWN skipped, not playing")
                    }
                    return false
                }
                if (session.state == "ERROR" || session.checkExchangeTimeout()) {
                    note("RTSP session ERROR")
                    return false
                }
                writeIdrIfNeeded(session, output)
                if (!uibcEnableSent) {
                    val m15 = session.requestUibcEnable()
                    if (m15.isNotEmpty()) {
                        try {
                            output.write(m15.toByteArray(StandardCharsets.US_ASCII))
                            output.flush()
                            uibcEnableSent = true
                            note("RTSP >> M15 wfd_uibc_setting: enable")
                        } catch (err: Exception) {
                            noteWarn("M15 UIBC enable failed", err)
                        }
                    }
                }
                val now = pumpElapsedMs()
                if (now - lastOwnerPollMs >= OWNER_POLL_MIN_INTERVAL_MS) {
                    lastOwnerPollMs = now
                    val ownerReadGeneration = WfdOwnerBridge.groupReadGeneration()
                    val ownerState = ownerGroupState()
                    if (!handoffRtsp(socket, gen)) {
                        return false
                    }
                    if (WfdOwnerBridge.groupReadGeneration() != ownerReadGeneration) {
                        return true
                    }
                    if (P2pGroupState.parse(ownerState) !is P2pGroupState.Up) {
                        note("P2P group gone during RTSP")
                        return false
                    }
                }
                return true
            }
            loop@ while (alive(gen) && !socket.isClosed) {
                val n = try {
                    input.read(chunk)
                } catch (_: SocketTimeoutException) {
                    if (!sawData && !poked && SystemClock.elapsedRealtime() - connectedAt >= POKE_AFTER_MS) {
                        poked = true
                        output.write(OPTIONS_POKE.toByteArray(StandardCharsets.US_ASCII))
                        output.flush()
                        note("RTSP poke OPTIONS")
                    }
                    if (!controlTick()) {
                        break@loop
                    }
                    continue@loop
                }
                if (n < 0) {
                    note("RTSP closed by source")
                    break
                }
                sawData = true
                buffer.append(chunk, n)
                // PLY-015: at most CONTROL_TICK_MESSAGE_BATCH complete messages per
                // tick; buffered messages stay queued in order for the next batch.
                var ticked = 0
                while (true) {
                    val message = buffer.next() ?: break
                    noteExchange(incoming = true, message, offer.preferred)
                    val replies = session.handle(message)
                    val uibcPort = session.uibcPort
                    if (uibcHandle != null && (openedUibcPort != uibcPort || !session.uibcEnabled)) {
                        updateUibcIfOwned(socket, gen) {
                            if (openedUibcPort != uibcPort) {
                                // Retire the old endpoint before geometry or HID can enqueue writes.
                                uibcHandle?.close()
                                uibcHandle = null
                                openedUibcPort = -1
                            } else {
                                UibcTouchChannel.setEnabled(false)
                            }
                        }
                    }
                    for (reply in replies) {
                        noteExchange(incoming = false, reply, offer.preferred)
                        output.write(reply.toByteArray(StandardCharsets.US_ASCII))
                    }
                    output.flush()
                    val selected = session.selectedMode
                    if (selected != null && selected != lastSelected) {
                        lastSelected = selected
                        val mismatch = if (offer.preferred != null && (selected.width != offer.preferred.width || selected.height != offer.preferred.height || selected.refreshHz != offer.preferred.refreshHz)) {
                            " (mismatch: preferred ${offer.preferred.width}x${offer.preferred.height}@${offer.preferred.refreshHz})"
                        } else {
                            ""
                        }
                        note("source selected ${selected.width}x${selected.height}@${selected.refreshHz}$mismatch")
                        postAction(SessionAction.SourceSelectedMode(selected)) { handoffRtsp(socket, gen) }
                        if (uibcHandle != null && openedUibcPort == uibcPort) {
                            updateUibcIfOwned(socket, gen) { UibcTouchChannel.setPictureSize(selected.width, selected.height) }
                        }
                    }
                    val latencyMode = session.latencyMode
                    if (latencyMode.isNotEmpty() && latencyMode != lastLatencyMode) {
                        lastLatencyMode = latencyMode
                        lastLatencyModeSeen = latencyMode
                        note("source latency mode $latencyMode")
                    }
                    val audioMuted = session.audioMuted
                    if (audioMuted != lastAudioMuted) {
                        lastAudioMuted = audioMuted
                        audioPlayer.setMuted(audioMuted)
                        note("source audio muted=$audioMuted")
                    }
                    Log.d("MiraxUibc", "UIBC decision: openedPort=$openedUibcPort uibcPort=$uibcPort uibcEnabled=${session.uibcEnabled} touchEnabled=${offer.touchEnabled}")
                    if (uibcHost != null && uibcPort > 0 && offer.touchEnabled) {
                        updateUibcIfOwned(socket, gen) {
                            if (uibcHandle == null) {
                                note("UIBC port $uibcPort type ${session.uibcHidType} desktop=${session.uibcDesktopHidTypes}")
                                UibcTouchChannel.onStatus = { line -> note(line) }
                                uibcHandle = UibcTouchChannel.open(
                                    uibcHost, uibcPort, session.uibcHidType,
                                    enabled = session.uibcEnabled,
                                    desktopHidTypes = session.uibcDesktopHidTypes,
                                    physicalSize = offer.displaySize,
                                )
                                openedUibcPort = uibcPort
                                (selected ?: defaultPlaybackMode.takeIf { reachedPlay })?.let {
                                    UibcTouchChannel.setPictureSize(it.width, it.height)
                                }
                            } else if (openedUibcPort == uibcPort) {
                                UibcTouchChannel.setHidDevices(session.uibcHidType, session.uibcDesktopHidTypes)
                                if (session.uibcEnabled) UibcTouchChannel.setEnabled(true)
                            }
                        }
                    }
                    if (session.state == "PLAYING" && !reachedPlay) {
                        val mode = selected ?: defaultPlaybackMode
                        if (session.selectedMode == null) {
                            note("source selected mode absent, using default 1920x1080@60 for decoder format")
                            if (uibcHandle != null) {
                                updateUibcIfOwned(socket, gen) { UibcTouchChannel.setPictureSize(mode.width, mode.height) }
                            }
                        }
                        val counters = PlaybackCounters()
                        val formatOwned = synchronized(decoder) {
                            if (!handoffRtsp(socket, gen)) false else {
                                decoder.setFormat(mode.width, mode.height, mode.refreshHz, counters)
                                true
                            }
                        }
                        if (!formatOwned) break@loop
                        rtcpEpoch = startRtcp(socket, gen, session, traceSessionId)
                        if (startRtp(session.rtpPort(), demux, gen, traceSessionId, traceGeneration, counters)) {
                            val power = transportGate.withLock {
                                if (!ownsRtspLocked(socket, gen)) null else {
                                    PlaybackPower(socket, gen).also { activePlaybackPower = it }
                                }
                            } ?: break@loop
                            playbackPower = power
                            appContext?.let(power::start)
                            reachedPlay = true
                            if (prewarm != null) markPicturePrewarmPlaying(prewarm.id)
                            note("playback started")
                            cursorHandle = startHardwareCursor()
                            postAction(SessionAction.EnteredPlay)
                        }
                    }
                    // Latency role switching disabled: interactive M3 advertises
                    // microsoft_latency_management_capability: none.
                    if (session.state == "TEARDOWN" || session.state == "ERROR") {
                        note("RTSP session ${session.state}")
                        break@loop
                    }
                    ticked++
                    if (ticked >= CONTROL_TICK_MESSAGE_BATCH) {
                        ticked = 0
                        if (!controlTick()) {
                            break@loop
                        }
                    }
                }
                if (!controlTick()) {
                    break@loop
                }
            }
        } catch (err: Exception) {
            if (alive(gen)) {
                noteWarn("RTSP session ended", err)
            }
        } finally {
            playbackPower?.let { power ->
                transportGate.withLock {
                    if (activePlaybackPower === power) activePlaybackPower = null
                }
                power.close()
            }
            val currentOwner = transportGate.withLock {
                val published = pumpOutput
                if (published != null && playSession.get() === session && playOutput.get() === published) {
                    playSession.compareAndSet(session, null)
                    playOutput.compareAndSet(published, null)
                    alive(gen)
                } else {
                    false
                }
            }
            if (currentOwner) {
                uibcHandle?.close()
                cursorHandle?.close()
            }
            stopRtp(gen)
            if (currentOwner) {
                val ownedRtcpEpoch = rtcpEpoch
                if (ownedRtcpEpoch != null) {
                    stopRtcp(ownedRtcpEpoch)
                }
                // Check ownership under the same monitor that protects decoder state.
                synchronized(decoder) {
                    if (alive(gen)) {
                        decoder.reset()
                    }
                }
            }
            TraceBridge.endSession(traceSessionId, traceGeneration)
            retireRtsp(socket)
        }
        return ServeOutcome(reachedPlay, lastSelected, endedForThermal = playbackPower?.mustEnd == true)
    }

    private fun flushIdrNow() {
        val pair = transportGate.withLock { playSession.get() to playOutput.get() }
        val session = pair.first ?: return
        val output = pair.second ?: return
        writeIdrIfNeeded(session, output)
    }

    private fun writeIdrIfNeeded(session: RtspSinkSession, output: OutputStream) {
        synchronized(rtspIdrLock) {
            if (!idrNeeded.get()) {
                return
            }
            val request = session.requestIdr()
            if (request.isEmpty()) {
                val now = pumpElapsedMs()
                if (now - lastIdrBusyNoteMs >= IDR_BUSY_NOTE_MIN_INTERVAL_MS) {
                    lastIdrBusyNoteMs = now
                    note("IDR waiting, wire busy")
                }
                return
            }
            try {
                output.write(request.toByteArray(StandardCharsets.US_ASCII))
                output.flush()
                idrNeeded.set(false)
                decoder.markIdrRequested()
                note("RTSP >> IDR refresh")
            } catch (err: Exception) {
                noteWarn("IDR refresh failed", err)
            }
        }
    }

    private fun startRtcp(socket: Socket, gen: Int, session: RtspSinkSession, traceSessionId: Long): Long? {
        val status: (String) -> Unit = { line -> note("session=$traceSessionId generation=$gen $line") }
        var admittedIdle = false
        var detachedIdle: me.trinitrix.mirax.wfd.rtsp.RtcpChannel.Datagrams? = null
        val reservation = transportGate.withLock {
            if (!ownsRtspLocked(socket, gen)) {
                null
            } else if (session.rtcpServerPort <= 0) {
                admittedIdle = true
                detachedIdle = rtcpChannel.detachForCancel()
                null
            } else {
                rtcpChannel.reserveStart(session.rtcpPort(), session.rtcpServerPort, status)
            }
        }
        detachedIdle?.let { closeQuietly(it) }
        if (admittedIdle) {
            note("RTCP not negotiated (no server_port pair)")
            return null
        }
        val reserved = reservation ?: return null
        val remoteRtcp = session.rtcpServerPort
        val token = rtcpChannel.startReserved(reserved, appContext)
        if (token != null && handoffRtsp(socket, gen)) {
            note("RTCP RR → source :$remoteRtcp (local ${session.rtcpPort()})")
        }
        return token
    }

    private fun stopRtcp(expectedEpoch: Long) {
        rtcpChannel.stop(expectedEpoch)
    }

    internal fun startRtp(
        port: Int,
        demux: MpegTsDepacketizer,
        gen: Int,
        traceSessionId: Long,
        traceGeneration: Long,
        counters: PlaybackCounters = PlaybackCounters(),
    ): Boolean {
        stopRtp(gen)
        demux.setAudioDropListener { reason, total ->
            noteWarn("Audio drop $reason total=$total session=$traceSessionId generation=$gen")
        }
        var pending: P2pDatagrams? = null
        var owned: P2pDatagrams? = null
        try {
            val socket = rtpSocketFactory()
            pending = socket
            owned = socket
            socket.reuseAddress = true
            // Win11 bursts ~1s of AUs; undersized rcvbuf → drops → RTCP
            // loss → ABR stuck near 2–3 Mbps (Fold/Samsung does not show this).
            val requestedRcvbuf = 4 * 1024 * 1024
            socket.receiveBufferSize = requestedRcvbuf
            val actualRcvbuf = try {
                socket.receiveBufferSize
            } catch (_: Exception) {
                -1
            }
            if (actualRcvbuf >= 0 && actualRcvbuf <= requestedRcvbuf) {
                note("RTP rcvbuf requested=$requestedRcvbuf actual=$actualRcvbuf")
            } else if (actualRcvbuf >= 0) {
                noteWarn("RTP rcvbuf readback $actualRcvbuf exceeds requested $requestedRcvbuf")
            } else {
                noteWarn("RTP rcvbuf readback unavailable")
            }
            socket.bind(InetSocketAddress(port))
            val binding = socket.bindNetwork(appContext)
            val stale = generation.get() != gen
            bindingReporter("${if (stale) "old-history " else ""}binding RTP session=$traceSessionId generation=$gen: ${binding.diagnostic()}")
            if (!alive(gen)) {
                closeQuietly(pending)
                return false
            }
            binding.requireUsable()
            val reader = Runnable {
                var audioSessionId = if (ownsRtp(socket, gen)) {
                    audioPlayer.snapshot()?.sessionId?.takeIf { ownsRtp(socket, gen) }
                } else null
                counters.audioSessionId = audioSessionId
                var audioResyncNulls = 0L
                var audioResyncMismatches = 0L
                var lastAudioDiagnosticElapsed: Long? = null
                var lastAudioSourceHost: String? = null
                var lastAudioSourcePort = -1
                var lastAudioSourceLabel: String? = null
                val buf = ByteArray(64 * 1024)
                val packet = DatagramPacket(buf, buf.size)
                var packets = 0L
                var lastRtpElapsed = 0L
                var lastRtpGapLogMs = 0L
                var auSinceGap = 0
                var pesSequence = 0L
                while (alive(gen) && !socket.isClosed) {
                    try {
                        packet.length = buf.size
                        socket.receive(packet)
                        if (!alive(gen) || rtpSocket !== socket) break
                        val rtcpArrivalNanos = rtcpChannel.arrivalTimeNanos()
                        val arrivalNanoTime = if (traceGeneration >= 0L && TraceBridge.isEnabled()) {
                            val capturedAt = System.nanoTime()
                            parseTraceRtpHeader(packet.data, packet.length) { sequence, timestamp ->
                                TraceBridge.onPacketReceived(
                                    traceSessionId,
                                    traceGeneration,
                                    capturedAt,
                                    sequence,
                                    timestamp,
                                    packet.length,
                                )
                            }
                            capturedAt
                        } else {
                            null
                        }
                        val now = pumpElapsedMs()
                        if (++packets == 1L) {
                            note("first RTP packet from ${packet.address}")
                        } else {
                            val gap = now - lastRtpElapsed
                            if (gap >= RTP_GAP_MS) {
                                counters.rtpGaps.incrementAndGet()
                                val up = SystemClock.uptimeMillis()
                                if (up - lastRtpGapLogMs >= 200L) {
                                    lastRtpGapLogMs = up
                                    Log.w(
                                        TAG,
                                        "RTP gap_ms=$gap au_since=${auSinceGap} from=${packet.address}",
                                    )
                                    auSinceGap = 0
                                }
                            }
                        }
                        lastRtpElapsed = now
                        rtcpChannel.onRtp(packet.data, packet.length, packet.address, rtcpArrivalNanos)
                        demux.pushRtp(packet.data, packet.length, arrivalNanoTime)
                        while (true) {
                            val sample = demux.pollSample() ?: break
                            auSinceGap++
                            val ordinal = pesSequence++
                            if (traceGeneration >= 0L && TraceBridge.isEnabled()) {
                                val assembledAt = System.nanoTime()
                                TraceBridge.onPesAssembled(
                                    traceSessionId,
                                    traceGeneration,
                                    assembledAt,
                                    ordinal,
                                    sample.sourcePts90k,
                                    sample.rtpFirstSeq,
                                    sample.rtpLastSeq,
                                    pesHealthFlagsForSample(
                                        sample.continuityAnomalies,
                                        sample.boundaryGap,
                                        sample.transportError,
                                        sample.truncated,
                                    ),
                                )
                            }
                            decoder.submitAccessUnit(sample.bytes, traceSessionId, traceGeneration, ordinal, sample.sourcePts90k, counters)
                        }
                        while (true) {
                            val sample = demux.pollAudioSample() ?: break
                            var token = audioSessionId
                            if (token == null || audioPlayer.snapshot()?.sessionId.let { it != null && it != token }) {
                                val fresh = if (ownsRtp(socket, gen)) {
                                    audioPlayer.snapshot()?.sessionId?.takeIf { ownsRtp(socket, gen) }
                                } else null
                                if (token == null) audioResyncNulls++ else audioResyncMismatches++
                                if (fresh != null && fresh != token) {
                                    noteWarn("Audio session resync $token->$fresh nulls=$audioResyncNulls mismatches=$audioResyncMismatches")
                                }
                                audioSessionId = fresh
                                counters.audioSessionId = fresh
                                token = fresh
                            }
                            if (token != null && ownsRtp(socket, gen)) {
                                val host = packet.address.hostAddress
                                val port = packet.port
                                val label = lastAudioSourceLabel
                                val audioSource = if (label != null && host == lastAudioSourceHost && port == lastAudioSourcePort) {
                                    label
                                } else {
                                    "RTP=$host:$port/connection=$traceSessionId/generation=$gen".also {
                                        lastAudioSourceHost = host
                                        lastAudioSourcePort = port
                                        lastAudioSourceLabel = it
                                    }
                                }
                                submitAudioSample(audioPlayer, sample, token, audioSource)
                            }
                        }
                        val lastAudio = lastAudioDiagnosticElapsed
                        if (lastAudio == null || now - lastAudio >= 10_000L) {
                            lastAudioDiagnosticElapsed = now
                            val audio = audioPlayer.snapshot()
                            if (audio != null && audio.sessionId == audioSessionId && ownsRtp(socket, gen)) {
                                note("Audio diagnostic connection=$traceSessionId generation=$gen $audio")
                            }
                        }
                    } catch (err: Exception) {
                        if (socket.isClosed) {
                            break
                        }
                        noteWarn("RTP receive failed", err)
                    }
                }
            }
            val admitted = transportGate.withLock {
                if (!alive(gen)) false else {
                    rtpSocket = socket
                    rtpOwnerGeneration = gen
                    activePlaybackCounters = counters
                    pending = null
                    enqueueRtpStartLocked(socket, gen, port, reader)
                    true
                }
            }
            if (!admitted) {
                closeQuietly(pending)
                return false
            }
            drainRtpSubmissions()
            return ownsRtp(socket, gen)
        } catch (err: Exception) {
            noteWarn("RTP bind failed on $port", err)
            closeQuietly(pending)
            owned?.let { stopRtp(gen, it) }
            return false
        }
    }

    /** Retires only the matching generation/identity; all native cleanup remains outside the gate. */
    internal fun stopRtp(gen: Int? = null, expectedSocket: P2pDatagrams? = null) {
        val retired = transportGate.withLock {
            if (gen != null && rtpOwnerGeneration != gen) return
            if (expectedSocket != null && rtpSocket !== expectedSocket) return
            detachRtpLocked()
        }
        closeQuietly(retired)
        drainRtpSubmissions()
    }

    /** Claims the existing slot once; caller holds transportGate. */
    private fun detachRtpLocked(): P2pDatagrams? {
        val retired = rtpSocket ?: return null
        rtpSocket = null
        rtpOwnerGeneration = null
        activePlaybackCounters = null
        rtpSubmissions.addLast(rtpAudioStop)
        return retired
    }

    /** @return Current PLAY counters and the matching cached AudioTrack observation, without I/O. */
    internal fun playbackDebugStats(): PlaybackDebugStats? {
        val counters = activePlaybackCounters ?: return null
        val audio = counters.audioSessionId?.let { id -> audioPlayer.snapshot()?.takeIf { it.sessionId == id } }
        val snapshot = PlaybackDebugStats(
            counters.rtpGaps.get(), counters.burstSuppressed.get(), counters.inputStarved.get(), audio?.clock?.underrunCount,
        )
        return snapshot.takeIf { activePlaybackCounters === counters }
    }

    /** @return Whether this endpoint still owns the actual generation and receiver slot. */
    private fun ownsRtp(socket: P2pDatagrams, gen: Int): Boolean = transportGate.withLock {
        alive(gen) && rtpSocket === socket && rtpOwnerGeneration == gen
    }

    /** Orders nonblocking submissions with retirement; caller holds transportGate, not native I/O. */
    private fun enqueueRtpStartLocked(socket: P2pDatagrams, gen: Int, port: Int, reader: Runnable) {
        val startAudio = rtpAudioStart
        val launchReader = rtpReaderRunner
        rtpSubmissions.addLast {
            try {
                if (ownsRtp(socket, gen)) {
                    startAudio()
                    if (ownsRtp(socket, gen)) {
                        note("RTP listening on $port")
                        if (ownsRtp(socket, gen)) launchReader(reader)
                    }
                }
            } catch (err: Exception) {
                try {
                    noteWarn("RTP bind failed on $port", err)
                } finally {
                    stopRtp(gen, socket)
                }
            }
        }
    }

    /** Inline serialization only: no worker/wait or lock across native submissions and callbacks. */
    private fun drainRtpSubmissions() {
        val drain = transportGate.withLock {
            if (submittingRtp) false else { submittingRtp = true; true }
        }
        if (!drain) return
        try {
            while (true) {
                val submission = transportGate.withLock {
                    if (rtpSubmissions.isEmpty()) {
                        submittingRtp = false
                        return
                    }
                    rtpSubmissions.removeFirst()
                }
                try {
                    submission()
                } catch (err: Exception) {
                    Log.w(TAG, "RTP nonblocking submission failed", err)
                }
            }
        } catch (err: Throwable) {
            transportGate.withLock { submittingRtp = false }
            throw err
        }
    }

    private fun startHardwareCursor(): Closeable? {
        if (!WfdCapabilityTable.ADVERTISE_HARDWARE_CURSOR) {
            note("hardware cursor off (local echo)")
            return null
        }
        val handle = MicrosoftCursorChannel.open(appContext) { line -> note(line) }
        note("hardware cursor advertised on ${MicrosoftCursorChannel.UDP_PORT}")
        return handle
    }

    private fun stopHardwareCursor() {
        MicrosoftCursorChannel.close()
        MicrosoftCursorChannel.onStatus = null
    }

    private fun stop(reason: String) {
        Log.i(TAG, "stop ($reason)")
        transportLifetime.cancel {
            UibcTouchChannel.close()
            stopHardwareCursor()
        }
        decoder.reset()
        closePicture()
    }

    /** Identifies the admitted socket, generation and optional prewarm window for one serve attempt. */
    internal data class PicturePrewarmPermit(val socket: Socket, val generation: Int, val id: String)

    private fun openPicture() {
        val ctx = appContext ?: return
        mainHandler.post {
            ctx.startActivity(
                Intent(ctx, PictureActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP),
            )
        }
    }

    private fun closePicture() {
        mainHandler.post {
            PictureActivity.finishIfShowing()
        }
    }

    /** Marks an already bound prewarm window; normal PLAY launch never depends on it. */
    internal fun markPicturePrewarmPlaying(id: String) {
        transportGate.withLock {
            picturePrewarm?.takeIf { it.id == id && ownsRtspLocked(it.socket, it.generation) }?.let {
                it.playing = true
                it.leaving = false
            }
        }
    }

    /** Marks an already requested prewarm window as finished before PLAY; returns without closing PLAY. */
    internal fun markPicturePrewarmLeaving(id: String): Boolean = transportGate.withLock {
        val prewarm = picturePrewarm?.takeIf { it.id == id } ?: return false
        if (!ownsRtspLocked(prewarm.socket, prewarm.generation) || !prewarm.claimed || prewarm.playing) return false
        prewarm.leaving = true
        true
    }

    /** One optional window per request at serve admission; cleanup needs only its id. */
    private class PicturePrewarm(val socket: Socket, val generation: Int, val id: String) {
        var launched = false
        var claimed = false
        var playing = false
        var leaving = false
        var close: Runnable? = null
    }

    private fun requestPicturePrewarm(socket: Socket, gen: Int, id: String) {
        val prewarm = transportGate.withLock {
            if (!ownsRtspLocked(socket, gen) || picturePrewarm != null) return
            PicturePrewarm(socket, gen, id).also { picturePrewarm = it }
        }
        postPicturePrewarm(Runnable {
            if (!transportGate.withLock { claimPicturePrewarmLaunchLocked(prewarm) }) return@Runnable
            try {
                launchPicturePrewarm(prewarm.id) {
                    transportGate.withLock { ownsPrewarmLocked(prewarm) && !prewarm.claimed }
                }
            } catch (err: RuntimeException) {
                Log.w(TAG, "Picture prewarm launch failed; continuing without it", err)
                transportGate.withLock {
                    if (picturePrewarm === prewarm) picturePrewarm = null
                }
            }
        })
    }

    private fun claimPicturePrewarmLaunchLocked(prewarm: PicturePrewarm): Boolean {
        if (!ownsPrewarmLocked(prewarm) || prewarm.launched || prewarm.claimed || prewarm.playing) return false
        prewarm.launched = true
        return true
    }

    private fun ownsPrewarmLocked(prewarm: PicturePrewarm): Boolean =
        picturePrewarm === prewarm && ownsRtspLocked(prewarm.socket, prewarm.generation)

    /** Claims the submitted intent once and records the exact window to close on retirement. */
    internal fun bindPicturePrewarm(id: String, closeWindow: Runnable): Boolean = transportGate.withLock {
        val prewarm = picturePrewarm?.takeIf { it.id == id } ?: return false
        if (prewarm.claimed || !ownsRtspLocked(prewarm.socket, prewarm.generation)) return false
        prewarm.claimed = true
        prewarm.close = closeWindow
        true
    }

    /** @return Whether this window still belongs to the current socket and attempt. */
    internal fun isPicturePrewarmLive(id: String): Boolean = transportGate.withLock {
        picturePrewarm?.takeIf { it.id == id }?.let {
            it.claimed && ownsRtspLocked(it.socket, it.generation)
        } == true
    }

    /** Closes the matching window unless PLAY is already streaming on it. */
    internal fun closePicturePrewarm(id: String, beforePlayOnly: Boolean = false): Boolean {
        val closeWindow = transportGate.withLock {
            val prewarm = picturePrewarm?.takeIf { it.id == id }
                ?: return false
            if (!ownsRtspLocked(prewarm.socket, prewarm.generation) || !prewarm.claimed) return false
            if (beforePlayOnly && prewarm.playing) return false
            prewarm.close
        }
        closeWindow?.run() ?: return false
        return true
    }

    /** Gives up only the matching window when its own surface or host releases it. */
    internal fun releasePicturePrewarm(id: String) {
        transportGate.withLock {
            val prewarm = picturePrewarm?.takeIf { it.id == id } ?: return
            prewarm.close = null
            if (!prewarm.claimed || !ownsRtspLocked(prewarm.socket, prewarm.generation)) picturePrewarm = null
        }
    }

    /** Retires the optional window even when the matching close callback has not run yet. */
    private fun retirePicturePrewarmLocked(socket: Socket? = null): Runnable? {
        val prewarm = picturePrewarm ?: return null
        if (socket != null && prewarm.socket !== socket) return null
        picturePrewarm = null
        return prewarm.close
    }

    private fun retirePicturePrewarm() {
        transportGate.withLock { retirePicturePrewarmLocked() }?.let(postPicturePrewarm)
    }

    private fun retirePrewarmForSocket(socket: Socket) {
        transportGate.withLock { retirePicturePrewarmLocked(socket) }?.let(postPicturePrewarm)
    }

    /** @param canDeliver Rechecks ownership on the main thread immediately before dispatch. */
    private fun postAction(action: SessionAction, canDeliver: () -> Boolean = { true }) {
        postConnectionEvent {
            if (canDeliver()) deliverConnectionEvent(action)
        }
    }

    /** Outcome of one admitted RTSP attempt; [selected] belongs this attempt only. */
    internal data class ServeOutcome(
        val reachedPlay: Boolean,
        val selected: VideoMode?,
        val endedForThermal: Boolean = false,
    )


    private data class ConnectionOffer(
        val modes: Set<VideoMode>,
        val preferred: VideoMode?,
        val broadcastName: String,
        val touchEnabled: Boolean,
        val maxVideoBitrateBps: Long,
        val displaySize: WfdDisplaySize = WfdDisplaySize.UNKNOWN,
    )

    /**
     * Read wm size and freeze the M3 offer on the main thread before RTSP.
     * Falls back to the captured command and its advertised preference if the session does not answer.
     */
    private fun connectionOffer(
        fallback: WfdAdvertiseCommand,
        fallbackPreferred: VideoMode?,
    ): ConnectionOffer {
        val reading = WfdOwnerBridge.wmSize(null)?.let { WmSize.parse(it) }
        val latch = CountDownLatch(1)
        val box = AtomicReference<ConnectionOffer>()
        val ctx = appContext
        mainHandler.post {
            try {
                if (ctx != null) {
                    val snap = SessionHost.freezeConnectionOffer(ctx, reading)
                    val modes = snap.connectionOfferModes ?: fallback.modes
                    lastTouchEnabled.set(snap.touchEnabled)
                    box.set(
                        ConnectionOffer(
                            modes = modes,
                            preferred = snap.connectionPreferredMode,
                            broadcastName = snap.effectiveBroadcastName.ifEmpty { fallback.broadcastName },
                            touchEnabled = snap.touchEnabled,
                            maxVideoBitrateBps = snap.maxVideoBitrateBps,
                            displaySize = SessionHost.pictureDisplaySize(ctx, snap.miraxDisplayId),
                        ),
                    )
                }
            } finally {
                latch.countDown()
            }
        }
        if (!latch.await(2, TimeUnit.SECONDS) || box.get() == null) {
            Log.w(TAG, "connection offer fallback diverged from frozen session set")
            val preferred = fallbackPreferred?.takeIf { it in fallback.modes }
                ?: fallback.modes.firstOrNull { !WfdVideoFormatCodec.isStandardMode(it) }
            return ConnectionOffer(
                modes = fallback.modes,
                preferred = preferred,
                broadcastName = fallback.broadcastName,
                touchEnabled = true,
                maxVideoBitrateBps = StandardVideoModes.BITRATE_CAP_BPS,
            )
        }
        return box.get()
    }

    private fun beginConnectionRun(host: String) {
        postAction(SessionAction.BeginConnectionRun(host))
    }

    private fun finishConnectionRun(succeeded: Boolean, selected: VideoMode?) {
        val touch = lastTouchEnabled.get()
        postAction(
            SessionAction.FinishConnectionRun(
                succeeded = succeeded,
                metadata = listOf(
                    ConnectionRunFact("selected mode", selected?.format() ?: "none"),
                    ConnectionRunFact("touch", if (touch) "touch" else "display only"),
                ),
            ),
        )
    }

    private fun note(line: String) {
        Log.i(TAG, line)
        postAction(SessionAction.AppendConnectionLog("I/MiraxSink: $line"))
    }

    private fun noteWarn(line: String, err: Exception? = null) {
        if (err != null) {
            Log.w(TAG, line, err)
        } else {
            Log.w(TAG, line)
        }
        val detail = err?.message?.let { "$line: $it" } ?: line
        postAction(SessionAction.AppendConnectionLog("W/MiraxSink: $detail"))
    }

    private fun noteExchange(
        incoming: Boolean,
        message: String,
        preferred: VideoMode?,
    ) {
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

    private const val OPTIONS_POKE = "OPTIONS * RTSP/1.0\r\nCSeq: 1\r\nRequire: org.wfa.wfd1.0\r\n\r\n"

    private val MICROSOFT_MAX_BITRATE_LINE =
        Regex("microsoft_max_bitrate:\\s*(\\d+)", RegexOption.IGNORE_CASE)
}
