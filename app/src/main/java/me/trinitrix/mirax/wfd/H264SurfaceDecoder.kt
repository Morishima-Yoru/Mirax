package me.trinitrix.mirax.wfd



import android.media.MediaCodec
import android.os.SystemClock
import android.util.Log
import android.view.Surface
import java.util.ArrayDeque
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import me.trinitrix.mirax.session.H264Level51
import me.trinitrix.mirax.session.VideoMode
import me.trinitrix.mirax.wfd.rtsp.SpsParser



/**
 * Decodes H.264 access units onto an attached [Surface].
 * Picture placement is owned by the picture activity via [me.trinitrix.mirax.session.PicturePlacement].
 *
 * Output is drained on a dedicated thread so sparse RTP (static desktop) cannot
 * leave decoded frames stuck undequeued for seconds.
 */
class H264SurfaceDecoder internal constructor(
    private val codecs: AvcCodecFactory,
    private val startOutput: (Thread) -> Unit = Thread::start,
    private val elapsedRealtime: () -> Long = SystemClock::elapsedRealtime,
    private val uptimeMillis: () -> Long = SystemClock::uptimeMillis,
    private val vsyncPoster: VsyncPoster = ImmediateVsyncPoster,
    private val deadlineSource: VsyncDeadlineSource? = null,
    private val nanoTime: () -> Long = System::nanoTime,
    internal val telemetry: PlaybackTelemetry = PlaybackTelemetry(),
    private val infoLogger: ((String) -> Unit)? = null,
) {
    // Choreographer-gated release added ~15 ms latency and ~40% dropped frames on real devices;
    // SurfaceFlinger already presents on vsync, so the default path releases decoded buffers immediately.
    constructor() : this(
        AndroidAvcCodecFactory,
        vsyncPoster = ImmediateVsyncPoster,
        deadlineSource = ChoreographerDeadlineClock(),
    )

    private class PendingPicture(
        val picture: AvcParameters.Picture,
        var retriedConfig: Boolean = false,
        val pts90k: Long? = null,
    )

    private enum class QueueResult { ACCEPTED, STARVED, FAILED }

    /** Opaque identity for a confirmed video loss, sampled before the M13 write. */
    internal class RecoveryRequest

    private class Recovery(
        val request: RecoveryRequest = RecoveryRequest(),
        var flushed: Boolean = false,
        var acceptedPicturePtsUs: Long = 0L,
    )

    private class CodecLease(val native: AvcCodec, surface: AvcSurface, val generation: Long) {
        val outputLock = ReentrantLock()
        val outputInfo = AvcOutputInfo()
        @Volatile var outputSurface: AvcSurface? = surface
        @Volatile var retiring = false
        @Volatile var outputFailed = false
        @Volatile var lastPicturePtsUs = 0L
        @Volatile var firstRenderablePtsUs = 1L
        @Volatile var lastOutputProgressMs = 0L
        @Volatile var surfaceEpoch = 0L
        /** Guarded by [outputLock]. */
        var pendingVsync: PendingVsync? = null
        /** Guarded by [outputLock]. */
        var ticketSeq: Long = 0L
        /** Guarded by [outputLock]; last timestamped deadline handed to the codec. */
        var lastScheduledDeadlineNanos: Long = 0L
    }

    private data class PendingVsync(
        val index: Int,
        val ptsUs: Long,
        val surface: AvcSurface,
        val ticket: Long,
    )

    private data class OutputSlot(val index: Int, val ptsUs: Long, val picture: Boolean)
    private data class Rendered(
        val lease: Long,
        val surface: AvcSurface?,
        val epoch: Long,
        val atMs: Long,
        val timestamped: Boolean = false,
    )
    private data class ReleasedPicture(
        val ptsUs: Long,
        val atMs: Long,
        val rendered: Boolean,
        val timestamped: Boolean = false,
    )
    private class StagedBatch(
        val surface: AvcSurface?,
        val released: List<ReleasedPicture>,
        val retainedPtsUs: Long?,
        val ready: Int,
        val armTicket: Long?,
        val releaseError: Boolean,
    )

    private val parameters = AvcParameters()
    private val pending = ArrayDeque<PendingPicture>()
    private var configured: AvcParameters.Binding? = null
    private var recovery: Recovery? = null
    private var renderedCallbacks = 0
    @Volatile private var ordinaryRecoveryCompleted = false
    private var codecGeneration = 0L
    private val releasedRenders = LinkedHashMap<Long, Rendered>()
    @Volatile private var codec: CodecLease? = null
    private var surface: AvcSurface? = null
    private var surfaceEpoch: Long = 0L
    private var allowedModeUpdate: ((VideoMode) -> Boolean)? = null
    private var resolveRuntimeMode: ((Int, Int) -> VideoMode?)? = null
    private var warnedUnverifiedGeometry: String? = null
    private var modeSwitchAwaitingIdr = false
    @Volatile private var videoW = 0
    @Volatile private var videoH = 0
    @Volatile private var videoFps = 60
    @Volatile private var latencyRole = PlaybackLatencyRole.NORMAL
    @Volatile private var awaitingKeyframe = true
    @Volatile private var frames = 0L
    private var submitted: Long = 0
    private var renderedFrames = 0L
    private var scheduledFrames = 0L
    private var droppedFrames = 0L
    private var pendingPeak = 0
    @Volatile private var timestampedVsyncEnabled = false
    private var lastKeyframeRequestMs: Long = 0
    private var lastStatsMs: Long = 0
    private var lastTouchLagLogMs: Long = 0
    private var lastSubmitLagLogMs: Long = 0
    private var lastPresentGapLogMs: Long = 0
    private val submitTimesMs = LinkedHashMap<Long, Long>()
    @Volatile private var presentationClock: PresentationClock? = null
    @Volatile private var playoutMarkers: VideoPlayoutMarkers? = null



    /**
     * ElapsedRealtime ms of the latest UIBC touch write. Decoder logs
     * touch-to-frame lag once after the next output release.
     */
    @Volatile
    var lastTouchElapsedRealtimeMs: Long = 0L



    /** ElapsedRealtime ms of the latest released output frame, or 0. */
    @Volatile
    var lastFrameElapsedRealtimeMs: Long = 0L
        private set



    /** ElapsedRealtime ms when the sink last sent wfd_idr_request, or 0. */
    @Volatile
    private var lastIdrRequestElapsedMs: Long = 0L



    // Public getters for debug overlay
    val decoderName: String get() = codec?.takeUnless { it.retiring || it.outputFailed }?.native?.name ?: "none"
    val inputWidth: Int get() = videoW
    val inputHeight: Int get() = videoH
    val inputFps: Int get() = videoFps
    val framesDecoded: Long get() = frames
    val pendingFrames: Int get() = synchronized(this) { pending.size }
    val isAwaitingKeyframe: Boolean get() = awaitingKeyframe



    @Volatile
    var onFormat: ((width: Int, height: Int, fps: Int) -> Unit)? = null



    /** Sample the unflushed attempt before sending M13. */
    internal fun pendingRecoveryRequest(): RecoveryRequest? = synchronized(this) {
        recovery?.takeUnless { it.flushed }?.request
    }

    /** Record only a successful M13 flush of the sampled attempt; null is an ordinary nudge. */
    internal fun markIdrRequested(request: RecoveryRequest?) {
        synchronized(this) {
            if (videoW <= 0) return
            if (request != null) {
                val pending = recovery ?: return
                if (pending.request !== request || pending.flushed) return
                pending.flushed = true
                releasedRenders.clear()
                playoutMarkers?.reset()
                lastIdrRequestElapsedMs = elapsedRealtime()
            } else if (recovery == null && lastIdrRequestElapsedMs == 0L) {
                lastIdrRequestElapsedMs = elapsedRealtime()
            }
        }
    }

    /** Untagged requests do not count toward confirmed recovery. */
    fun markIdrRequested() = markIdrRequested(null)



    /**
     * Fired when a new decoder cannot start until the source sends an IDR.
     * The callback must not re-enter this decoder.
     */
    @Volatile
    var onNeedKeyframe: (() -> Unit)? = null



    // Debug stats for overlay (rolling window + light EMA so IDR spikes /
    // sub-second gaps do not thrash the on-screen bitrate/FPS readouts).
    private var currentFps: Int = 0
    private var currentBitrateKbps: Long = 0
    private var smoothedFps: Float = 0f
    private var smoothedBitrateKbps: Float = 0f
    private var lastNonZeroRateElapsedMs: Long = 0
    @Volatile
    private var lastSubmitToFrameMs: Long = 0
    private var lastSubmitToFrameScheduled = false
    private var rateWindowBytes: Long = 0
    private var rateWindowFrames: Long = 0
    private var rateWindowStartMs: Long = 0

    data class DebugStats(
        val decoderName: String,
        val inputWidth: Int,
        val inputHeight: Int,
        val inputFps: Int,
        val outputWidth: Int,
        val outputHeight: Int,
        val framesDecoded: Long,
        val framesDropped: Long,
        val renderedCallbackFrames: Int,
        val ordinaryRecoveryCompleted: Boolean,
        val pendingFrames: Int,
        val awaitingKeyframe: Boolean,
        val currentBitrateKbps: Long,
        val currentFps: Int,
        /** Decoder queue latency: input submit → output release, ms. */
        val submitToFrameMs: Long,
    )

    fun getDebugStats(outputWidth: Int = 0, outputHeight: Int = 0): DebugStats {
        synchronized(this) {
            refreshRateWindowLocked()
            return DebugStats(
                decoderName = decoderName,
                inputWidth = inputWidth,
                inputHeight = inputHeight,
                inputFps = inputFps,
                outputWidth = outputWidth,
                outputHeight = outputHeight,
                framesDecoded = framesDecoded,
                framesDropped = droppedFrames,
                renderedCallbackFrames = renderedCallbacks,
                ordinaryRecoveryCompleted = ordinaryRecoveryCompleted,
                pendingFrames = pendingFrames,
                awaitingKeyframe = isAwaitingKeyframe,
                currentBitrateKbps = currentBitrateKbps,
                currentFps = currentFps,
                submitToFrameMs = lastSubmitToFrameMs,
            )
        }
    }

    fun updateDebugStats() {
        synchronized(this) {
            refreshRateWindowLocked()
        }
    }

    /** Caller must hold the decoder monitor. */
    private fun refreshRateWindowLocked() {
        val now = elapsedRealtime()
        if (rateWindowStartMs == 0L) {
            rateWindowStartMs = now
            return
        }
        val elapsed = now - rateWindowStartMs
        if (elapsed < 400L) {
            return
        }
        val bytes = rateWindowBytes
        val decoded = rateWindowFrames
        rateWindowBytes = 0
        rateWindowFrames = 0
        rateWindowStartMs = now
        val instantBitrate = (bytes * 8L) / elapsed
        val instantFps = ((decoded * 1000L) / elapsed).toInt()
        if (bytes > 0L || decoded > 0L) {
            lastNonZeroRateElapsedMs = now
            smoothedBitrateKbps = if (smoothedBitrateKbps <= 0f) {
                instantBitrate.toFloat()
            } else {
                smoothedBitrateKbps * (1f - RATE_EMA_ALPHA) + instantBitrate * RATE_EMA_ALPHA
            }
            smoothedFps = if (smoothedFps <= 0f) {
                instantFps.toFloat()
            } else {
                smoothedFps * (1f - RATE_EMA_ALPHA) + instantFps * RATE_EMA_ALPHA
            }
        } else if (now - lastNonZeroRateElapsedMs >= RATE_HOLD_MS) {
            // Real stall (feed scroll gaps from Windows were multi-second).
            smoothedBitrateKbps = 0f
            smoothedFps = 0f
        }
        currentBitrateKbps = smoothedBitrateKbps.toLong()
        currentFps = smoothedFps.toInt()
    }



    fun attachSurface(surface: Surface?) = replaceSurface(surface?.let(::AndroidAvcSurface))

    internal fun attachSurface(surface: AvcSurface) = replaceSurface(surface)

    private fun replaceSurface(surface: AvcSurface?) {
        synchronized(this) {
            val previous = this.surface
            val next = surface?.takeIf { it.isValid }
            if (next == null) {
                this.surface = null
                stopCodec()
                if (videoW > 0) {
                    awaitingKeyframe = true
                    requestKeyframeSoon(reason = "surface_lost")
                }
                return
            }
            if (next == previous && codec != null) {
                drainPending()
                return
            }
            this.surface = next
            val active = codec
            if (active != null) {
                // Fence the parked pass and any withheld output before changing the native surface.
                active.outputSurface = null
                val swapped = active.outputLock.withLock {
                    val discarded = discardPendingVsyncLocked(active, "surface replace")
                    discarded?.let { releaseAccountingLocked(active, it, previous) }
                    if (active.retiring || active.outputFailed) {
                        false
                    } else {
                        try {
                            active.native.setOutputSurface(next)
                            active.outputSurface = next
                            true
                        } catch (err: Exception) {
                            Log.e(TAG, "setOutputSurface failed", err)
                            false
                        }
                    }
                }
                if (swapped) {
                    active.surfaceEpoch = ++surfaceEpoch
                    lastFrameElapsedRealtimeMs = 0L
                    Log.i(TAG, "output surface replaced")
                    return
                }
                stopCodec()
            }
            surfaceEpoch++
            if (videoW > 0) {
                awaitingKeyframe = true
                // Loss and initial attach already have M12/await-keyframe paths; only a real surface replacement adds one here.
                if (previous != null && previous !== next) {
                    requestKeyframeSoon(reason = "surface_lost")
                }
            }
            drainPending()
        }
    }



    fun setFormat(width: Int, height: Int, fps: Int) = setFormat(width, height, fps, role = null)

    internal fun setFormat(
        width: Int,
        height: Int,
        fps: Int,
        role: PlaybackLatencyRole?,
        resolveRuntimeMode: ((Int, Int) -> VideoMode?)? = null,
        allowedModeUpdate: ((VideoMode) -> Boolean)? = null,
    ) {
        synchronized(this) {
            if (role != null) updateLatencyRole(role)
            this.resolveRuntimeMode = resolveRuntimeMode
            this.allowedModeUpdate = allowedModeUpdate
            modeSwitchAwaitingIdr = false
            warnedUnverifiedGeometry = null
            val changed = videoW != 0 && (width != videoW || height != videoH)
            videoW = width
            videoH = height
            videoFps = if (fps > 0) fps else 60
            onFormat?.invoke(videoW, videoH, videoFps)
            if (changed) {
                stopCodec()
                awaitingKeyframe = true
                requestKeyframeSoon(reason = "format_change")
            }
            drainPending()
        }
    }



    internal fun updateLatencyRole(role: PlaybackLatencyRole) {
        synchronized(this) {
            latencyRole = role
            if (pending.size > role.avcPendingLimit) beginVideoRecovery("hard backlog")
        }
    }

    /** Select immediate or timestamped release for subsequent output; off keeps immediate release. */
    internal fun setTimestampedVsyncEnabled(enabled: Boolean) {
        timestampedVsyncEnabled = enabled
    }

    /** @return Whether timestamped-vsync release is currently selected. */
    internal val isTimestampedVsyncEnabled: Boolean
        get() = timestampedVsyncEnabled

    /** Notify the decoder of confirmed discontinuity in the current source's video. */
    internal fun onVideoDiscontinuity() {
        synchronized(this) {
            if (videoW > 0) beginVideoRecovery("confirmed video discontinuity")
        }
    }

    /**
     * Applies a bound picture's SPS geometry/verified VUI Hz as a same-PLAY runtime mode.
     *
     * @return true when the triggering picture was consumed or dropped; false when unchanged
     *     or an approved transition IDR must continue into the codec.
     */
    private fun maybeTransitionBoundMode(picture: AvcParameters.Picture): Boolean {
        // Runtime switching requires the controller's frozen-offer validator.
        if (allowedModeUpdate == null) return false
        val info = picture.spsInfo ?: return false
        val width = info.width
        val height = info.height
        if (width <= 0 || height <= 0) return false
        val geometryChanged = width != videoW || height != videoH
        val timingPresent = info.vuiNumUnitsInTick > 0L
        val verifiedFps = SpsParser.verifiedVuiFrameRate(info)
        if (timingPresent && verifiedFps <= 0) {
            Log.w(TAG, "bound ${width}x${height} timing not verifiable; keeping current mode")
            return true
        }
        // Same size with genuinely absent timing preserves the unchanged mode.
        if (!geometryChanged && verifiedFps <= 0) return false
        val candidateFps = if (verifiedFps > 0) verifiedFps else videoFps
        if (!geometryChanged && candidateFps == videoFps) return false
        if (modeSwitchAwaitingIdr && (geometryChanged || candidateFps != videoFps)) {
            // After an approved change, only the adopted mode's clean IDR can open the gate.
            return true
        }
        if (geometryChanged && verifiedFps <= 0) {
            // Windows sources omit VUI timing; adopt only the geometry the source
            // just selected in M4 (or the negotiated Hz at cold startup).
            val selected = resolveRuntimeMode?.invoke(width, height)
            if (selected != null && selected.width == width && selected.height == height) {
                return transitionToBoundMode(width, height, selected.refreshHz, picture.idr)
            }
            if (frames == 0L && submitted == 0L) {
                return transitionToBoundMode(width, height, videoFps, picture.idr)
            }
            val geometry = "${width}x$height"
            if (warnedUnverifiedGeometry != geometry) {
                warnedUnverifiedGeometry = geometry
                Log.w(TAG, "bound $geometry has no verifiable timing; keeping current mode")
            }
            return true
        }
        return transitionToBoundMode(width, height, candidateFps, picture.idr)
    }

    private fun transitionToBoundMode(width: Int, height: Int, fps: Int, isIdr: Boolean): Boolean {
        val candidate = VideoMode(width, height, fps)
        if (fps !in 1..60 || !H264Level51.fits(candidate) || allowedModeUpdate?.invoke(candidate) != true) {
            Log.w(TAG, "bound ${width}x${height}@$fps rejected; keeping current mode")
            return true
        }
        pending.clear()
        stopCodec()
        warnedUnverifiedGeometry = null
        videoW = width
        videoH = height
        videoFps = fps
        onFormat?.invoke(videoW, videoH, videoFps)
        if (isIdr) {
            awaitingKeyframe = false
            modeSwitchAwaitingIdr = false
            Log.i(TAG, "bound mode ${width}x${height}@$fps adopted on IDR")
            return false
        }
        awaitingKeyframe = true
        modeSwitchAwaitingIdr = true
        requestKeyframeSoon(reason = "bound_mode")
        Log.i(TAG, "bound mode ${width}x${height}@$fps adopted; awaiting IDR")
        return true
    }

    private fun beginVideoRecovery(reason: String) {
        pending.clear()
        awaitingKeyframe = true
        codec?.let { it.firstRenderablePtsUs = it.lastPicturePtsUs + 1 }
        // Never wait on the output lock here: submit path must stay non-blocking while drain is parked.
        lastIdrRequestElapsedMs = 0L
        Log.w(TAG, "$reason; wait for IDR")
        if (videoW > 0) {
            recovery = Recovery()
            telemetry.recordIdrReason(reason)
            // A confirmed loss must reach the pump even during the ordinary nudge cooldown.
            lastKeyframeRequestMs = uptimeMillis()
            onNeedKeyframe?.invoke()
        }
    }

    /** Binds the shared PLAY clock whose video markers follow render callbacks. */
    internal fun setPresentationClock(clock: PresentationClock?) {
        synchronized(this) {
            playoutMarkers?.reset()
            presentationClock = clock
            playoutMarkers = clock?.let(::VideoPlayoutMarkers)
        }
    }

    fun submitAccessUnit(au: ByteArray, pts90k: Long? = null) {
        synchronized(this) {
            val picture = parameters.inspect(au)
            if (picture != null && maybeTransitionBoundMode(picture)) {
                maybeLogStats("submit")
                return
            }
            if (picture == null || (awaitingKeyframe && !picture.idr && pending.none { it.picture.idr })) {
                if (awaitingKeyframe) requestKeyframeSoon(reason = "await_keyframe")
                return
            }
            if (pending.size >= latencyRole.avcPendingLimit) {
                beginVideoRecovery("hard backlog")
                if (!picture.idr) return
            }
            pending.addLast(PendingPicture(picture, pts90k = pts90k))
            if (pending.size > pendingPeak) pendingPeak = pending.size
            drainPending()
            maybeLogStats("submit")
        }
    }



    fun reset() {
        synchronized(this) {
            pending.clear()
            parameters.clear()
            recovery = null
            playoutMarkers?.reset()
            renderedCallbacks = 0
            ordinaryRecoveryCompleted = false
            releasedRenders.clear()
            lastIdrRequestElapsedMs = 0L
            stopCodec()
            surfaceEpoch++
            allowedModeUpdate = null
            resolveRuntimeMode = null
            warnedUnverifiedGeometry = null
            modeSwitchAwaitingIdr = false
            videoW = 0
            videoH = 0
            latencyRole = PlaybackLatencyRole.NORMAL
            awaitingKeyframe = true
            frames = 0
            submitted = 0
            renderedFrames = 0L
            scheduledFrames = 0L
            droppedFrames = 0L
            pendingPeak = 0
            submitTimesMs.clear()
            lastFrameElapsedRealtimeMs = 0L
            lastSubmitToFrameMs = 0L
            lastSubmitToFrameScheduled = false
            lastTouchElapsedRealtimeMs = 0L
            lastKeyframeRequestMs = 0L
            lastStatsMs = 0L
            lastTouchLagLogMs = 0L
            lastSubmitLagLogMs = 0L
            lastPresentGapLogMs = 0L
            rateWindowStartMs = 0L
            rateWindowFrames = 0L
            rateWindowBytes = 0L
            lastNonZeroRateElapsedMs = 0L
            currentFps = 0
            currentBitrateKbps = 0L
            smoothedFps = 0f
            smoothedBitrateKbps = 0f
        }
    }



    private fun drainPending() {
        val surfaceReady = surface?.isValid == true
        if (videoW <= 0 || videoH <= 0) {
            return
        }
        if (codec == null && !surfaceReady) {
            return
        }
        ensureCodec()
        while (true) {
            val active = codec?.takeUnless { it.retiring || it.outputFailed } ?: return
            val next = pending.peekFirst() ?: break
            val picture = next.picture
            if (awaitingKeyframe && !picture.idr) {
                pending.removeFirst()
                continue
            }
            val binding = picture.binding
            if (!picture.hasInlineConfig && configured != binding) {
                when (queue(active, binding.sps + binding.pps, MediaCodec.BUFFER_FLAG_CODEC_CONFIG)) {
                    QueueResult.STARVED -> break
                    QueueResult.FAILED -> {
                        val retainIdr = picture.idr && !next.retriedConfig
                        next.retriedConfig = true
                        rebuildInput(active, retainIdr)
                        continue
                    }
                    QueueResult.ACCEPTED -> configured = binding
                }
            }
            val flags = if (picture.idr) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0
            when (queue(active, picture.bytes, flags, next.pts90k)) {
                QueueResult.STARVED -> break
                QueueResult.FAILED -> {
                    rebuildInput(active, retainIdr = false)
                    break
                }
                QueueResult.ACCEPTED -> {
                    pending.removeFirst()
                    configured = binding
                    if (picture.idr) acceptIdr(picture.bytes.size, active.lastPicturePtsUs)
                }
            }
        }
    }

    private fun rebuildInput(active: CodecLease, retainIdr: Boolean) {
        awaitingKeyframe = true
        if (!retainIdr) {
            pending.clear()
            requestKeyframeSoon(reason = "rebuild_input")
        }
        active.retiring = true
        // The output worker finishes retirement if native dequeue still owns this lease.
        if (active.outputLock.tryLock()) {
            try {
                closeCodecLocked(active)
            } finally {
                active.outputLock.unlock()
            }
            ensureCodec()
        }
    }

    private fun acceptIdr(size: Int, ptsUs: Long) {
        awaitingKeyframe = false
        modeSwitchAwaitingIdr = false
        val pending = recovery
        // Late arrivals before the successful M13 flush clear the attempt without credit.
        if (pending == null || !pending.flushed || pending.acceptedPicturePtsUs > 0) recovery = null
        pending?.acceptedPicturePtsUs = ptsUs
        val idrAt = lastIdrRequestElapsedMs
        lastIdrRequestElapsedMs = 0L
        if (idrAt > 0L) {
            val idrToKeyframeMs = elapsedRealtime() - idrAt
            telemetry.recordIdrToKeyframeMs(idrToKeyframeMs)
            logInfo("keyframe queued $size idr_to_keyframe_ms=$idrToKeyframeMs")
        } else {
            logInfo("keyframe queued $size")
        }
    }



    private fun ensureCodec() {
        val output = surface
        if (codec != null || output?.isValid != true || videoW <= 0 || videoH <= 0) return
        val selection = try {
            createCodec()
        } catch (err: Exception) {
            Log.e(TAG, "AVC decoder creation failed", err)
            return
        }
        var created = selection.codec
        val selectedName = created.name
        var phase = if (latencyRole.useLowLatencyCodecHints) {
            H264LowLatencyConfigurePolicy.initialPhase()
        } else {
            H264LowLatencyConfigurePolicy.Phase.WITHOUT_LOW_LATENCY
        }
        while (true) {
            try {
                created.configure(output, videoW, videoH, videoFps, phase)
                created.start()
                break
            } catch (err: Exception) {
                try {
                    created.release()
                } catch (releaseErr: Exception) {
                    Log.w(TAG, "failed to release decoder after configure failure", releaseErr)
                }
                val codecErr = err as? MediaCodec.CodecException
                val next = H264LowLatencyConfigurePolicy.nextPhaseAfterFailure(
                    phase = phase,
                    isCodecException = codecErr != null,
                    errorCode = codecErr?.errorCode,
                )
                if (next == null) {
                    Log.e(TAG, "decoder configure failed", err)
                    return
                }
                Log.w(TAG, H264LowLatencyConfigurePolicy.retryReason(phase), err)
                phase = next
                created = try {
                    codecs.createByName(selectedName)
                } catch (createErr: Exception) {
                    Log.e(TAG, "failed to recreate $selectedName for configure retry", createErr)
                    return
                }
            }
        }
        codecGeneration++
        val active = CodecLease(created, output, codecGeneration)
        active.surfaceEpoch = surfaceEpoch
        try {
            active.native.setFrameRenderedListener { ptsUs -> onFrameRendered(active, ptsUs) }
        } catch (err: Exception) {
            Log.w(TAG, "failed to register render callback", err)
        }
        codec = active
        frames = 0
        submitted = 0
        renderedFrames = 0L
        scheduledFrames = 0L
        droppedFrames = 0L
        pendingPeak = pending.size
        try {
            startDrainThread(active)
        } catch (err: Exception) {
            Log.e(TAG, "failed to start decoder output worker", err)
            stopCodec()
            return
        }
        logInfo(
            "decoder started $selectedName ${videoW}x${videoH}@$videoFps " +
                "lowLatency=${H264LowLatencyConfigurePolicy.lowLatencyLabel(phase)} priority=realtime " +
                "source=${selection.origin} low_latency_phase=${phase.name} " +
                "low_latency_keys=${H264LowLatencyConfigurePolicy.lowLatencyKeysLabel(phase)} " +
                "rejected=${selection.rejected}",
        )
    }

    private class CodecSelection(val codec: AvcCodec, val origin: String, val rejected: String)

    private fun createCodec(): CodecSelection {
        val rejected = ArrayList<String>()
        var hardwareCandidates = 0
        try {
            for (candidate in codecs.candidates()) {
                if (!candidate.isHardwareAccelerated) continue
                hardwareCandidates++
                try {
                    if (candidate.supports(videoW, videoH, videoFps)) {
                        return CodecSelection(
                            codecs.createByName(candidate.name),
                            "hardware",
                            rejectedSummary(rejected),
                        )
                    }
                    rejected.add("${candidate.name}:unsupported_size_rate")
                } catch (err: Exception) {
                    rejected.add("${candidate.name}:unavailable")
                    Log.w(TAG, "AVC candidate unavailable: ${candidate.name}", err)
                }
            }
        } catch (err: Exception) {
            Log.w(TAG, "AVC decoder discovery failed", err)
        }
        val summary = rejectedSummary(rejected)
        logInfo(
            "no verified hardware decoder created; using MIME fallback " +
                "hardware_candidates=$hardwareCandidates rejected=$summary",
        )
        return CodecSelection(codecs.createByMime(), "mime_fallback", summary)
    }

    private fun rejectedSummary(rejected: List<String>): String =
        if (rejected.isEmpty()) "none" else rejected.joinToString(",")



    private fun queue(active: CodecLease, au: ByteArray, flags: Int, sourcePts90k: Long? = null): QueueResult {
        val codec = active.native
        try {
            val index = codec.dequeueInputBuffer(0)
            if (index < 0) return QueueResult.STARVED
            val buffer = codec.getInputBuffer(index)
            if (buffer == null || au.size > buffer.capacity()) {
                Log.e(TAG, "decoder input too small: size=${au.size} capacity=${buffer?.capacity()} flags=$flags")
                return QueueResult.FAILED
            }
            buffer.clear()
            buffer.put(au)
            val isConfig = flags == MediaCodec.BUFFER_FLAG_CODEC_CONFIG
            // Publish codec-local picture identity before the native queue can produce output.
            val ptsUs = if (isConfig) 0L else (submitted + 1) * CODEC_PTS_STEP_US
            val queuedAt = if (isConfig) 0L else elapsedRealtime()
            if (!isConfig) active.lastPicturePtsUs = ptsUs
            val marker = if (isConfig) null else presentationClock?.submitVideo(sourcePts90k)
            codec.queueInputBuffer(index, au.size, ptsUs, flags)
            rateWindowBytes += au.size.toLong()
            if (!isConfig) {
                submitted++
                submitTimesMs[ptsUs] = queuedAt
                if (submitTimesMs.size > MAX_SUBMIT_TIMES) {
                    submitTimesMs.remove(submitTimesMs.keys.first())
                }
                playoutMarkers?.queued(ptsUs, marker)
            }
            return QueueResult.ACCEPTED
        } catch (err: Exception) {
            Log.e(TAG, "queue failed", err)
            return QueueResult.FAILED
        }
    }



    /** Called with only this lease's output lock held. Never publishes decoder state here. */
    private fun stageOutputLocked(active: CodecLease): StagedBatch? {
        if (active.retiring || active.outputFailed) return null
        val target = active.outputSurface ?: return null
        val info = active.outputInfo
        var ready: ArrayList<OutputSlot>? = null
        for (attempt in 0 until MAX_OUTPUT_EVENTS) {
            if (active.retiring || active.outputSurface !== target) break
            val index = try {
                active.native.dequeueOutputBuffer(info, if (attempt == 0) latencyRole.drainPollMs * 1_000 else 0)
            } catch (err: Exception) {
                Log.e(TAG, "dequeue output failed", err)
                active.outputFailed = true
                break
            }
            if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED || index == MediaCodec.INFO_OUTPUT_BUFFERS_CHANGED) {
                continue
            }
            if (index < 0) break
            val pts = info.presentationTimeUs
            val picture = info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0 &&
                pts in 1..active.lastPicturePtsUs && pts % CODEC_PTS_STEP_US == 0L
            val slot = OutputSlot(index, pts, picture)
            val list = ready ?: ArrayList<OutputSlot>(4).also { ready = it }
            list.add(slot)
        }
        val slots = ready ?: return null
        val released = ArrayList<ReleasedPicture>(slots.size)
        var releaseError = false
        fun releaseSlot(
            slot: OutputSlot,
            render: Boolean,
            picture: Boolean,
            timestampedDeadline: Long? = null,
        ): Boolean {
            try {
                if (timestampedDeadline != null) {
                    active.native.releaseOutputBufferAt(slot.index, timestampedDeadline)
                } else {
                    active.native.releaseOutputBuffer(slot.index, render)
                }
            } catch (err: Exception) {
                Log.e(TAG, "release output failed: index=${slot.index}", err)
                active.outputFailed = true
                releaseError = true
                return false
            }
            if (picture) {
                released.add(ReleasedPicture(slot.ptsUs, elapsedRealtime(), render, timestamped = timestampedDeadline != null))
            }
            return true
        }
        val newest = if (active.retiring || active.outputFailed) null else
            slots.lastOrNull { it.picture && it.ptsUs >= active.firstRenderablePtsUs }
        for (slot in slots) {
            if (slot !== newest) releaseSlot(slot, false, slot.picture)
        }
        var retainedPtsUs: Long? = null
        var armTicket: Long? = null
        if (newest != null) {
            val gated = vsyncPoster !== ImmediateVsyncPoster
            if (gated) {
                val previous = active.pendingVsync
                if (previous != null) {
                    active.pendingVsync = null
                    releaseSlot(OutputSlot(previous.index, previous.ptsUs, true), false, true)
                }
                if (releaseError || active.outputFailed) {
                    releaseSlot(newest, false, true)
                } else {
                    val ticket = previous?.ticket ?: ++active.ticketSeq
                    active.pendingVsync = PendingVsync(newest.index, newest.ptsUs, target, ticket)
                    retainedPtsUs = newest.ptsUs
                    if (previous == null) armTicket = ticket
                    if (!active.retiring && active.outputSurface === target && target.isValid) {
                        active.lastOutputProgressMs = elapsedRealtime()
                    }
                }
            } else if (releaseError || active.outputFailed) {
                releaseSlot(newest, false, true)
            } else {
                // Default immediate release: show the newest picture in this same pass.
                val deadline = if (timestampedVsyncEnabled) chooseTimestampedDeadline(active) else null
                val shown = if (deadline != null) {
                    active.lastScheduledDeadlineNanos = deadline
                    releaseSlot(newest, true, true, timestampedDeadline = deadline)
                } else {
                    releaseSlot(newest, true, true)
                }
                if (shown && !active.retiring && active.outputSurface === target && target.isValid) {
                    active.lastOutputProgressMs = elapsedRealtime()
                }
            }
        }
        if (releaseError) {
            val held = active.pendingVsync
            if (held != null) {
                active.pendingVsync = null
                releaseSlot(OutputSlot(held.index, held.ptsUs, true), false, true)
            }
            retainedPtsUs = null
            armTicket = null
        }
        return StagedBatch(target, released, retainedPtsUs, slots.size, armTicket, releaseError)
    }

    /**
     * Requests a strictly increasing future display deadline with enough lead.
     * Any unavailability falls back to immediate release for this picture.
     */
    private fun chooseTimestampedDeadline(active: CodecLease): Long? {
        val source = deadlineSource ?: return null
        val candidate = try {
            source.nextDeadlineNanos()
        } catch (err: Exception) {
            Log.w(TAG, "vsync deadline unavailable", err)
            return null
        } ?: return null
        if (candidate - nanoTime() < MIN_TIMESTAMPED_LEAD_NANOS) return null
        if (candidate <= active.lastScheduledDeadlineNanos) return null
        return candidate
    }

    private fun postVsync(active: CodecLease, ticket: Long) {
        vsyncPoster.postOnce(
            onFrame = { releaseVsyncFrame(active, ticket, atVsync = true) },
            onUnavailable = { releaseVsyncFrame(active, ticket, atVsync = false) },
        )
    }

    private fun releaseVsyncFrame(active: CodecLease, ticket: Long, atVsync: Boolean) {
        var ptsUs = 0L
        var showed = false
        var codecError = false
        var consumed = false
        var targetSurface: AvcSurface? = null
        active.outputLock.withLock {
            val retained = active.pendingVsync ?: return@withLock
            if (retained.ticket != ticket || active.retiring || active !== codec ||
                retained.surface !== active.outputSurface
            ) return@withLock
            consumed = true
            active.pendingVsync = null
            ptsUs = retained.ptsUs
            val surface = this.surface
            targetSurface = active.outputSurface
            val show = atVsync && !active.outputFailed && !active.retiring &&
                surface?.isValid == true && surface === retained.surface &&
                active.outputSurface === surface && retained.ptsUs >= active.firstRenderablePtsUs
            try {
                active.native.releaseOutputBuffer(retained.index, show)
                showed = show
            } catch (err: Exception) {
                Log.e(TAG, "vsync release failed", err)
                active.outputFailed = true
                codecError = true
            }
        }
        if (!consumed) return
        synchronized(this) {
            if (codec !== active) return
            if (codecError) {
                if (showed) releaseAccountingLocked(active, ReleasedPicture(ptsUs, elapsedRealtime(), true), targetSurface)
                stopCodec()
                awaitingKeyframe = true
                requestKeyframeSoon(reason = "vsync_release_error")
                return
            }
            val rendered = ReleasedPicture(ptsUs, elapsedRealtime(), showed)
            releaseAccountingLocked(active, rendered, targetSurface)
            if (pending.isNotEmpty()) drainPending()
            maybeNudgeStalledPipeline()
            maybeLogStats("vsync")
        }
    }

    private fun onFrameRendered(source: CodecLease, ptsUs: Long) {
        val arrivedNanos = presentationClock?.nowNanos() ?: 0L
        val record = synchronized(this) {
            val current = codec?.takeIf { it === source }
            if (current == null) null else releasedRenders.remove(ptsUs)?.takeIf {
                it.lease == current.generation && it.surface === current.outputSurface &&
                    it.epoch == current.surfaceEpoch
            }
        }
        // A stale lease callback can reuse ptsUs; never evict the active lease's marker.
        if (record == null) return
        if (!record.timestamped) {
            lastFrameElapsedRealtimeMs = record.atMs
        }
        playoutMarkers?.rendered(ptsUs, arrivedNanos)
        synchronized(this) {
            if (codec !== source) return
            renderedCallbacks++
            if (record.timestamped) {
                // Timestamped release only proves presentation when this callback arrives.
                val nowMs = elapsedRealtime()
                renderedFrames++
                val previous = lastFrameElapsedRealtimeMs
                val gap = if (previous > 0L) nowMs - previous else 0L
                lastFrameElapsedRealtimeMs = nowMs
                rateWindowFrames++
                if (gap >= PRESENT_HITCH_MS) logPresentHitchLocked(gap, ready = 1)
                maybeLogTouchToFrameLag()
            }
            val pending = recovery
            if (pending != null && pending.flushed &&
                pending.acceptedPicturePtsUs > 0 && ptsUs >= pending.acceptedPicturePtsUs
            ) {
                ordinaryRecoveryCompleted = true
                recovery = null
                Log.i(TAG, "ordinary recovery confirmed")
            }
        }
    }

    private fun publishOutput(batch: StagedBatch, currentSurface: AvcSurface?) {
        val active = codec
        for (picture in batch.released) {
            releaseAccountingLocked(active, picture, batch.surface, batch.ready, currentSurface)
        }
    }

    private fun releaseAccountingLocked(
        active: CodecLease?,
        picture: ReleasedPicture,
        releasedSurface: AvcSurface?,
        ready: Int = 1,
        currentSurface: AvcSurface? = surface,
    ) {
        frames++
        if (releasedSurface !== currentSurface) {
            droppedFrames++
            submitTimesMs.remove(picture.ptsUs)
            playoutMarkers?.released(picture.ptsUs, render = false)
            return
        }
        playoutMarkers?.released(picture.ptsUs, render = picture.rendered)
        if (!picture.rendered) {
            droppedFrames++
            maybeLogSubmitToFrameLag(picture)
            return
        }
        val lease = active?.generation ?: 0L
        releasedRenders[picture.ptsUs] = Rendered(
            lease, releasedSurface, active?.surfaceEpoch ?: 0L, picture.atMs, timestamped = picture.timestamped,
        )
        if (releasedRenders.size > MAX_SUBMIT_TIMES) releasedRenders.remove(releasedRenders.keys.first())
        if (picture.timestamped) {
            // Scheduled for a future vsync; presentation is counted only by onFrameRendered.
            scheduledFrames++
            maybeLogSubmitToFrameLag(picture)
            return
        }
        renderedFrames++
        val previous = lastFrameElapsedRealtimeMs
        val gap = if (previous > 0L) picture.atMs - previous else 0L
        rateWindowFrames++
        if (gap >= PRESENT_HITCH_MS) logPresentHitchLocked(gap, ready)
        maybeLogTouchToFrameLag()
        maybeLogSubmitToFrameLag(picture)
    }

    private fun logPresentHitchLocked(gap: Long, ready: Int) {
        val now = uptimeMillis()
        if (now - lastPresentGapLogMs < 200L) return
        lastPresentGapLogMs = now
        Log.w(
            TAG,
            "present hitch gap_ms=$gap ready=$ready " +
                "pending=${pending.size} in=$submitted out=$frames",
        )
    }

    private fun maybeLogSubmitToFrameLag(picture: ReleasedPicture) {
        val submittedAt = submitTimesMs.remove(picture.ptsUs) ?: return
        val lagMs = (picture.atMs - submittedAt).coerceAtLeast(0L)
        lastSubmitToFrameMs = lagMs
        lastSubmitToFrameScheduled = picture.timestamped
        val now = uptimeMillis()
        if (now - lastSubmitLagLogMs < SUBMIT_LAG_LOG_INTERVAL_MS) {
            return
        }
        lastSubmitLagLogMs = now
        logInfo("submit_to_frame_ms=$lagMs")
    }



    private fun maybeLogTouchToFrameLag() {
        val touchAt = lastTouchElapsedRealtimeMs
        if (touchAt <= 0L) {
            return
        }
        val lagMs = elapsedRealtime() - touchAt
        // Stale stamps from gaps between gestures (adb / finger lift) are not
        // interaction latency. Keep the stamp so a fresher touch can overwrite.
        if (lagMs < 0L || lagMs > 250L) {
            if (lagMs > 1_000L) {
                lastTouchElapsedRealtimeMs = 0L
            }
            return
        }
        val now = uptimeMillis()
        if (now - lastTouchLagLogMs < TOUCH_LAG_LOG_INTERVAL_MS) {
            return
        }
        lastTouchLagLogMs = now
        lastTouchElapsedRealtimeMs = 0L
        logInfo("touch_to_frame_ms=$lagMs")
    }



    private fun startDrainThread(active: CodecLease) {
        val worker = Thread(drain@{
            while (true) {
                val batch = active.outputLock.withLock { stageOutputLocked(active) }
                var armTicket: Long? = null
                var exit = false
                // The only nested lock order is decoder monitor -> lease output lock.
                synchronized(this) {
                    if (codec !== active) {
                        exit = true
                        return@synchronized
                    }
                    if (batch != null) publishOutput(batch, active.outputSurface)
                    if (active.retiring) {
                        stopCodec()
                        drainPending()
                        exit = true
                        return@synchronized
                    }
                    if (active.outputFailed) {
                        stopCodec()
                        pending.clear()
                        awaitingKeyframe = true
                        requestKeyframeSoon(reason = "output_failed")
                        exit = true
                        return@synchronized
                    }
                    armTicket = batch?.armTicket
                    // Input starvation can resolve even when no new RTP or output arrives.
                    drainPending()
                    if (codec !== active) {
                        exit = true
                        return@synchronized
                    }
                    maybeNudgeStalledPipeline()
                    maybeLogStats("drain")
                }
                if (exit) return@drain
                armTicket?.let { postVsync(active, it) }
            }
        }, "mirax-h264-out").apply { isDaemon = true }
        startOutput(worker)
    }



    private fun maybeLogStats(where: String) {
        val now = uptimeMillis()
        if (now - lastStatsMs < STATS_INTERVAL_MS) {
            return
        }
        lastStatsMs = now
        refreshRateWindowLocked()
        val shared = telemetry
        logInfo(
            "[DEBUG-a4f2] stats where=$where out=$frames in=$submitted pending=${pending.size} " +
                "awaitIdr=$awaitingKeyframe fps=$currentFps bitrate_kbps=$currentBitrateKbps " +
                "submit_to_frame_ms=$lastSubmitToFrameMs " +
                "size=${videoW}x${videoH}@${inputFps} " +
                "released=$frames rendered=$renderedFrames scheduled=$scheduledFrames dropped=$droppedFrames " +
                "pending_peak=$pendingPeak video_evictions=${shared.videoEvictions} " +
                "audio_evictions=${shared.audioEvictions} playout_depth_ms=${shared.playoutDepthMs} " +
                "pes_unbounded=${shared.unboundedVideoPes} pes_complete_ms=${shared.maxPesCompletionMs} " +
                "cap_target_bps=${shared.bitrateCapTargetBps} cap_reason=${shared.bitrateCapReason} " +
                "idr_reason=${shared.lastIdrReason} idr_to_keyframe_ms=${shared.idrToKeyframeMs} " +
                "timestamped_vsync=$timestampedVsyncEnabled " +
                "submit_to_frame_basis=${if (lastSubmitToFrameScheduled) "schedule" else "release"}",
        )
    }

    private fun logInfo(line: String) {
        val logger = infoLogger
        if (logger != null) logger(line) else Log.i(TAG, line)
    }



    /**
     * Soft stall nudge: if outputs freeze while RTP work is queued, ask for an
     * IDR without dropping the GOP.
     *
     * Sparse Miracast (static desktop) often idles >700ms with a few AUs still
     * parked in the codec (`inFlight`). That is not a wedge — treating it as a
     * stall flooded Windows with IDRs and felt like random hitches. Only nudge
     * when the pending RTP queue is growing, or in-flight is badly wedged for
     * a long idle.
     */
    private fun maybeNudgeStalledPipeline() {
        if (videoW <= 0 || awaitingKeyframe) {
            return
        }
        val lastProgress = maxOf(lastFrameElapsedRealtimeMs, codec?.lastOutputProgressMs ?: 0L)
        if (lastProgress <= 0L) {
            return
        }
        val idleMs = elapsedRealtime() - lastProgress
        if (idleMs < OUTPUT_SOFT_STALL_MS) {
            return
        }
        val inFlight = submitted - frames
        val rtpBackedUp = pending.isNotEmpty()
        val codecWedged = inFlight >= OUTPUT_WEDGE_IN_FLIGHT
        if (!rtpBackedUp && !codecWedged) {
            return
        }
        // Sparse quiet: a few parked outputs with an empty pending queue is OK.
        if (!rtpBackedUp && idleMs < OUTPUT_HARD_STALL_MS) {
            return
        }
        if (idleMs >= OUTPUT_HARD_STALL_MS && codecWedged) {
            // MTK can park several AUs forever; drop the wedged GOP and wait.
            val pendingBefore = pending.size
            pending.clear()
            submitTimesMs.clear()
            awaitingKeyframe = true
            Log.w(
                TAG,
                "hard stall ${idleMs}ms pending=$pendingBefore inFlight=$inFlight; wait for IDR",
            )
            requestKeyframeSoon(force = true, reason = "hard_stall")
            return
        }
        if (!rtpBackedUp) {
            return
        }
        Log.w(
            TAG,
            "soft stall ${idleMs}ms pending=${pending.size} inFlight=$inFlight " +
                "in=$submitted out=$frames",
        )
        requestKeyframeSoon(reason = "soft_stall")
    }



    /** Ask the source for an IDR, rate-limited so encode spikes stay rare. */
    private fun requestKeyframeSoon(force: Boolean = false, reason: String = "recovery") {
        if (videoW <= 0) {
            return
        }
        val now = uptimeMillis()
        val minIntervalMs = if (force) 500L else KEYFRAME_REQUEST_MIN_MS
        if (now - lastKeyframeRequestMs < minIntervalMs) {
            return
        }
        lastKeyframeRequestMs = now
        telemetry.recordIdrReason(reason)
        logInfo("idr_request reason=$reason")
        onNeedKeyframe?.invoke()
    }



    /** Caller holds the lease output lock; returns the dropped picture for accounting. */
    private fun discardPendingVsyncLocked(active: CodecLease, reason: String): ReleasedPicture? {
        val retained = active.pendingVsync ?: return null
        active.pendingVsync = null
        return try {
            active.native.releaseOutputBuffer(retained.index, false)
            ReleasedPicture(retained.ptsUs, elapsedRealtime(), false)
        } catch (err: Exception) {
            Log.w(TAG, "failed to discard held output ($reason)", err)
            ReleasedPicture(retained.ptsUs, elapsedRealtime(), false)
        }
    }

    private fun stopCodec() {
        val active = codec ?: return
        active.retiring = true
        val discarded = active.outputLock.withLock {
            val held = discardPendingVsyncLocked(active, "retire")
            closeCodecLocked(active)
            held
        }
        if (discarded != null) {
            frames++
            droppedFrames++
            submitTimesMs.remove(discarded.ptsUs)
            playoutMarkers?.released(discarded.ptsUs, render = false)
        }
    }

    /** Caller holds the decoder monitor and the current lease's output lock. */
    private fun closeCodecLocked(active: CodecLease) {
        codec = null
        configured = null
        submitTimesMs.clear()
        releasedRenders.clear()
        playoutMarkers?.reset()
        try {
            active.native.setFrameRenderedListener(null)
        } catch (err: Exception) {
            Log.w(TAG, "failed to unregister render callback", err)
        }
        lastFrameElapsedRealtimeMs = 0L
        lastSubmitToFrameMs = 0L
        try {
            active.native.stop()
        } catch (err: Exception) {
            Log.w(TAG, "decoder stop failed", err)
        }
        try {
            active.native.release()
        } catch (err: Exception) {
            Log.w(TAG, "decoder release failed", err)
        }
    }



    companion object {
        private const val TAG = "MiraxH264"
        /** Log when two presents are this far apart (source RTP idle signal). */
        private const val PRESENT_HITCH_MS = 80L



        /** Minimum gap between wfd_idr_request SET_PARAMETERs. */
        private const val KEYFRAME_REQUEST_MIN_MS = 4_000L
        /**
         * Soft IDR nudge when RTP is backed up and output has been idle this long.
         * Must stay above typical sparse-desktop frame gaps (~250–500ms).
         */
        private const val OUTPUT_SOFT_STALL_MS = 1_500L
        /** Drop wedged in-flight AUs and await IDR after this freeze. */
        private const val OUTPUT_HARD_STALL_MS = 1_500L
        /** In-flight AUs that count as a codec wedge (not sparse-park). */
        private const val OUTPUT_WEDGE_IN_FLIGHT = 6
        private const val MAX_OUTPUT_EVENTS = 16
        /** Minimum distance to a requested timestamped deadline; nearer vsyncs fall back to immediate. */
        private const val MIN_TIMESTAMPED_LEAD_NANOS = 1_000_000L
        private const val CODEC_PTS_STEP_US = 1_000L
        private const val MAX_SUBMIT_TIMES = 120
        private const val STATS_INTERVAL_MS = 1_000L
        private const val TOUCH_LAG_LOG_INTERVAL_MS = 200L
        private const val SUBMIT_LAG_LOG_INTERVAL_MS = 500L
        /** Overlay rate smoothing; higher = snappier, lower = calmer. */
        private const val RATE_EMA_ALPHA = 0.2f
        /** Hold last non-zero overlay rate across brief gaps (not multi-second stalls). */
        private const val RATE_HOLD_MS = 1500L
    }
}

