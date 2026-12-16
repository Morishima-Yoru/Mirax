package me.trinitrix.mirax.wfd



import android.media.MediaCodec
import android.os.SystemClock
import android.util.Log
import android.view.Surface
import java.util.ArrayDeque
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock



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
) {
    constructor() : this(AndroidAvcCodecFactory)

    private class PendingPicture(val picture: AvcParameters.Picture, var retriedConfig: Boolean = false)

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
    }

    private data class OutputSlot(val index: Int, val ptsUs: Long, val picture: Boolean)
    private data class Rendered(val lease: Long, val surface: AvcSurface, val atMs: Long)
    private data class ReleasedPicture(val ptsUs: Long, val atMs: Long, val rendered: Boolean)
    private data class OutputBatch(val surface: AvcSurface, val pictures: List<ReleasedPicture>, val ready: Int)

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
    @Volatile private var videoW = 0
    @Volatile private var videoH = 0
    @Volatile private var videoFps = 60
    @Volatile private var latencyRole = PlaybackLatencyRole.NORMAL
    @Volatile private var awaitingKeyframe = true
    @Volatile private var frames = 0L
    private var submitted: Long = 0
    private var lastKeyframeRequestMs: Long = 0
    private var lastStatsMs: Long = 0
    private var lastTouchLagLogMs: Long = 0
    private var lastSubmitLagLogMs: Long = 0
    private var lastPresentGapLogMs: Long = 0
    private val submitTimesMs = LinkedHashMap<Long, Long>()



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
                framesDropped = 0,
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
                    requestKeyframeSoon()
                }
                return
            }
            this.surface = next
            if (next == previous && codec != null) {
                drainPending()
                return
            }
            val active = codec
            if (active != null) {
                // Fence the parked pass before waiting to change the native surface.
                active.outputSurface = null
                val swapped = active.outputLock.withLock {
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
                    lastFrameElapsedRealtimeMs = 0L
                    Log.i(TAG, "output surface replaced")
                    return
                }
                stopCodec()
            }
            if (videoW > 0) {
                awaitingKeyframe = true
                requestKeyframeSoon()
            }
            drainPending()
        }
    }



    fun setFormat(width: Int, height: Int, fps: Int) = setFormat(width, height, fps, role = null)

    internal fun setFormat(width: Int, height: Int, fps: Int, role: PlaybackLatencyRole?) {
        synchronized(this) {
            if (role != null) updateLatencyRole(role)
            val changed = videoW != 0 && (width != videoW || height != videoH)
            videoW = width
            videoH = height
            videoFps = if (fps > 0) fps else 60
            onFormat?.invoke(videoW, videoH, videoFps)
            if (changed) {
                stopCodec()
                awaitingKeyframe = true
                requestKeyframeSoon()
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

    /** Notify the decoder of confirmed discontinuity in the current source's video. */
    internal fun onVideoDiscontinuity() {
        synchronized(this) {
            if (videoW > 0) beginVideoRecovery("confirmed video discontinuity")
        }
    }

    private fun beginVideoRecovery(reason: String) {
        pending.clear()
        awaitingKeyframe = true
        codec?.let { it.firstRenderablePtsUs = it.lastPicturePtsUs + 1 }
        lastIdrRequestElapsedMs = 0L
        Log.w(TAG, "$reason; wait for IDR")
        if (videoW > 0) {
            recovery = Recovery()
            // A confirmed loss must reach the pump even during the ordinary nudge cooldown.
            lastKeyframeRequestMs = uptimeMillis()
            onNeedKeyframe?.invoke()
        }
    }

    fun submitAccessUnit(au: ByteArray) {
        synchronized(this) {
            val picture = parameters.inspect(au)
            if (picture == null || (awaitingKeyframe && !picture.idr && pending.none { it.picture.idr })) {
                if (awaitingKeyframe) requestKeyframeSoon()
                return
            }
            if (pending.size >= latencyRole.avcPendingLimit) {
                beginVideoRecovery("hard backlog")
                if (!picture.idr) return
            }
            pending.addLast(PendingPicture(picture))
            drainPending()
            maybeLogStats("submit")
        }
    }



    fun reset() {
        synchronized(this) {
            pending.clear()
            parameters.clear()
            recovery = null
            renderedCallbacks = 0
            ordinaryRecoveryCompleted = false
            releasedRenders.clear()
            lastIdrRequestElapsedMs = 0L
            stopCodec()
            videoW = 0
            videoH = 0
            latencyRole = PlaybackLatencyRole.NORMAL
            awaitingKeyframe = true
            frames = 0
            submitted = 0
            submitTimesMs.clear()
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
            when (queue(active, picture.bytes, flags)) {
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
            requestKeyframeSoon()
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
        val pending = recovery
        // Late arrivals before the successful M13 flush clear the attempt without credit.
        if (pending == null || !pending.flushed || pending.acceptedPicturePtsUs > 0) recovery = null
        pending?.acceptedPicturePtsUs = ptsUs
        val idrAt = lastIdrRequestElapsedMs
        lastIdrRequestElapsedMs = 0L
        if (idrAt > 0L) {
            Log.i(TAG, "keyframe queued $size idr_to_keyframe_ms=${elapsedRealtime() - idrAt}")
        } else {
            Log.i(TAG, "keyframe queued $size")
        }
    }



    private fun ensureCodec() {
        val output = surface
        if (codec != null || output?.isValid != true || videoW <= 0 || videoH <= 0) return
        var created = try {
            createCodec()
        } catch (err: Exception) {
            Log.e(TAG, "AVC decoder creation failed", err)
            return
        }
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
        try {
            active.native.setFrameRenderedListener { ptsUs -> onFrameRendered(active, ptsUs) }
        } catch (err: Exception) {
            Log.w(TAG, "failed to register render callback", err)
        }
        codec = active
        frames = 0
        submitted = 0
        try {
            startDrainThread(active)
        } catch (err: Exception) {
            Log.e(TAG, "failed to start decoder output worker", err)
            stopCodec()
            return
        }
        Log.i(
            TAG,
            "decoder started $selectedName ${videoW}x${videoH}@$videoFps " +
                "lowLatency=${H264LowLatencyConfigurePolicy.lowLatencyLabel(phase)} priority=realtime",
        )
    }

    private fun createCodec(): AvcCodec {
        try {
            for (candidate in codecs.candidates()) {
                if (!candidate.isHardwareAccelerated) continue
                try {
                    if (candidate.supports(videoW, videoH, videoFps)) {
                        return codecs.createByName(candidate.name)
                    }
                } catch (err: Exception) {
                    Log.w(TAG, "AVC candidate unavailable: ${candidate.name}", err)
                }
            }
        } catch (err: Exception) {
            Log.w(TAG, "AVC decoder discovery failed", err)
        }
        Log.i(TAG, "no verified hardware decoder created; using MIME fallback")
        return codecs.createByMime()
    }



    private fun queue(active: CodecLease, au: ByteArray, flags: Int): QueueResult {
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
            codec.queueInputBuffer(index, au.size, ptsUs, flags)
            rateWindowBytes += au.size.toLong()
            if (!isConfig) {
                submitted++
                submitTimesMs[ptsUs] = queuedAt
                if (submitTimesMs.size > MAX_SUBMIT_TIMES) {
                    submitTimesMs.remove(submitTimesMs.keys.first())
                }
            }
            return QueueResult.ACCEPTED
        } catch (err: Exception) {
            Log.e(TAG, "queue failed", err)
            return QueueResult.FAILED
        }
    }



    /** Called with only this lease's output lock held. Never publish decoder state here. */
    private fun drainOutputLocked(active: CodecLease): OutputBatch? {
        if (active.retiring || active.outputFailed) return null
        val target = active.outputSurface ?: return null
        val info = active.outputInfo
        var slots: ArrayList<OutputSlot>? = null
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
            val ready = slots ?: ArrayList<OutputSlot>(4).also { slots = it }
            ready.add(slot)
        }
        val ready = slots ?: return null
        val pictures = ArrayList<ReleasedPicture>(ready.size)
        fun release(slot: OutputSlot, render: Boolean) {
            try {
                active.native.releaseOutputBuffer(slot.index, render)
            } catch (err: Exception) {
                Log.e(TAG, "release output failed: index=${slot.index}", err)
                active.outputFailed = true
                return
            }
            if (slot.picture) pictures.add(ReleasedPicture(slot.ptsUs, elapsedRealtime(), render))
        }
        val newest = ready.lastOrNull { it.picture && it.ptsUs >= active.firstRenderablePtsUs }
        for (slot in ready) {
            if (slot !== newest) release(slot, false)
        }
        if (newest != null) {
            val show = !active.outputFailed && !active.retiring && active.outputSurface === target &&
                newest.ptsUs >= active.firstRenderablePtsUs && target.isValid
            release(newest, show)
        }
        return OutputBatch(target, pictures, ready.size)
    }

    private fun onFrameRendered(source: CodecLease, ptsUs: Long) {
        val record = synchronized(this) {
            val current = codec?.takeIf { it === source } ?: return
            releasedRenders.remove(ptsUs)?.takeIf { it.lease == current.generation && it.surface === current.outputSurface }
        } ?: return
        lastFrameElapsedRealtimeMs = record.atMs
        synchronized(this) {
            if (codec !== source) return
            renderedCallbacks++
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

    private fun publishOutput(batch: OutputBatch, currentSurface: AvcSurface?) {
        for (picture in batch.pictures) {
            frames++
            if (batch.surface !== currentSurface) {
                submitTimesMs.remove(picture.ptsUs)
                continue
            }
            if (picture.rendered) {
                val lease = codec?.generation ?: 0L
                releasedRenders[picture.ptsUs] = Rendered(lease, batch.surface, picture.atMs)
                if (releasedRenders.size > MAX_SUBMIT_TIMES) releasedRenders.remove(releasedRenders.keys.first())
                val previous = lastFrameElapsedRealtimeMs
                val gap = if (previous > 0L) picture.atMs - previous else 0L
                rateWindowFrames++
                if (gap >= PRESENT_HITCH_MS) {
                    val now = uptimeMillis()
                    if (now - lastPresentGapLogMs >= 200L) {
                        lastPresentGapLogMs = now
                        Log.w(
                            TAG,
                            "present hitch gap_ms=$gap ready=${batch.ready} " +
                                "pending=${pending.size} in=$submitted out=$frames",
                        )
                    }
                }
                maybeLogTouchToFrameLag()
            }
            maybeLogSubmitToFrameLag(picture)
        }
    }

    private fun maybeLogSubmitToFrameLag(picture: ReleasedPicture) {
        val submittedAt = submitTimesMs.remove(picture.ptsUs) ?: return
        val lagMs = (picture.atMs - submittedAt).coerceAtLeast(0L)
        lastSubmitToFrameMs = lagMs
        val now = uptimeMillis()
        if (now - lastSubmitLagLogMs < SUBMIT_LAG_LOG_INTERVAL_MS) {
            return
        }
        lastSubmitLagLogMs = now
        Log.i(TAG, "submit_to_frame_ms=$lagMs")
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
        Log.i(TAG, "touch_to_frame_ms=$lagMs")
    }



    private fun startDrainThread(active: CodecLease) {
        val worker = Thread(drain@{
            while (true) {
                val batch = active.outputLock.withLock { drainOutputLocked(active) }
                // The only nested lock order is decoder monitor -> lease output lock.
                synchronized(this) {
                    if (codec !== active) return@drain
                    if (active.retiring) {
                        stopCodec()
                        drainPending()
                        return@drain
                    }
                    if (active.outputFailed) {
                        stopCodec()
                        pending.clear()
                        awaitingKeyframe = true
                        requestKeyframeSoon()
                        return@drain
                    }
                    if (batch != null) publishOutput(batch, active.outputSurface)
                    // Input starvation can resolve even when no new RTP or output arrives.
                    drainPending()
                    if (codec !== active) return@drain
                    maybeNudgeStalledPipeline()
                    maybeLogStats("drain")
                }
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
        Log.i(
            TAG,
            "[DEBUG-a4f2] stats where=$where out=$frames in=$submitted pending=${pending.size} " +
                "awaitIdr=$awaitingKeyframe fps=$currentFps bitrate_kbps=$currentBitrateKbps " +
                "submit_to_frame_ms=$lastSubmitToFrameMs " +
                "size=${videoW}x${videoH}@${inputFps}",
        )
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
        val lastFrame = lastFrameElapsedRealtimeMs
        if (lastFrame <= 0L) {
            return
        }
        val idleMs = elapsedRealtime() - lastFrame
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
            requestKeyframeSoon(force = true)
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
        requestKeyframeSoon()
    }



    /** Ask the source for an IDR, rate-limited so encode spikes stay rare. */
    private fun requestKeyframeSoon(force: Boolean = false) {
        if (videoW <= 0) {
            return
        }
        val now = uptimeMillis()
        val minIntervalMs = if (force) 500L else KEYFRAME_REQUEST_MIN_MS
        if (now - lastKeyframeRequestMs < minIntervalMs) {
            return
        }
        lastKeyframeRequestMs = now
        onNeedKeyframe?.invoke()
    }



    private fun stopCodec() {
        val active = codec ?: return
        active.retiring = true
        active.outputLock.withLock { closeCodecLocked(active) }
    }

    /** Caller holds the decoder monitor and the current lease's output lock. */
    private fun closeCodecLocked(active: CodecLease) {
        codec = null
        configured = null
        submitTimesMs.clear()
        releasedRenders.clear()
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
        private const val OUTPUT_HARD_STALL_MS = 3_000L
        /** In-flight AUs that count as a codec wedge (not sparse-park). */
        private const val OUTPUT_WEDGE_IN_FLIGHT = 6
        private const val MAX_OUTPUT_EVENTS = 16
        private const val CODEC_PTS_STEP_US = 1_000L
        private const val MAX_SUBMIT_TIMES = 120
        private const val STATS_INTERVAL_MS = 1_000L
        private const val TOUCH_LAG_LOG_INTERVAL_MS = 500L
        private const val SUBMIT_LAG_LOG_INTERVAL_MS = 500L
        /** Overlay rate smoothing; higher = snappier, lower = calmer. */
        private const val RATE_EMA_ALPHA = 0.2f
        /** Hold last non-zero overlay rate across brief gaps (not multi-second stalls). */
        private const val RATE_HOLD_MS = 1500L
    }
}

