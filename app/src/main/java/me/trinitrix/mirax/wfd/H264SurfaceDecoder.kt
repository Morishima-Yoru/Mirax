package me.trinitrix.mirax.wfd



import android.media.MediaCodec
import android.media.MediaFormat
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.util.Log
import android.view.Surface
import java.nio.ByteBuffer
import java.util.ArrayDeque
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import me.trinitrix.mirax.session.H264Level51
import me.trinitrix.mirax.session.VideoMode
import me.trinitrix.mirax.wfd.rtsp.SpsParser
import me.trinitrix.mirax.wfd.trace.TraceBridge
import me.trinitrix.mirax.wfd.trace.TraceReason
import me.trinitrix.mirax.wfd.trace.TraceStage



/**
 * Decodes H.264 access units onto an attached [Surface].
 * Picture placement is owned by the picture activity via [me.trinitrix.mirax.session.PicturePlacement].
 *
 * Output is drained on a dedicated thread so sparse RTP (static desktop) cannot
 * leave decoded frames stuck undequeued for seconds.
 *
 * @param requestUptimeMillis Uptime clock for IDR request throttling.
 * @param createCodecInput Factory creating codec wrapper from component name or null for MIME fallback.
 * @param elapsedRealtimeMillis Clock for RTT elapsed time calculation.
 * @param candidateQuery Query providing OS-reported AVC decoder candidates for a given mode.
 */
class H264SurfaceDecoder internal constructor(
    private val requestUptimeMillis: () -> Long,
    private val createCodecInput: (name: String?) -> AvcCodecInput,
    private val elapsedRealtimeMillis: java.util.function.LongSupplier = java.util.function.LongSupplier { SystemClock.elapsedRealtime() },
    candidateQuery: (width: Int, height: Int, fps: Int) -> List<H264CodecSelector.Candidate> = H264CodecSelector::query,
) {
    constructor(requestUptimeMillis: () -> Long = SystemClock::uptimeMillis) : this(
        requestUptimeMillis = requestUptimeMillis,
        createCodecInput = { name -> AndroidAvcCodecInput.create(name) },
    )
    /**
     * Single pending item carrying bytes plus demux PES trace identity.
     *
     * One queue holds both so bytes and identity can never drift apart.
     *
     * @param bytes Raw H.264 access unit.
     * @param traceSessionId Demux session owning the sample, or -1L when unknown.
     * @param traceGeneration Session generation held by the controller.
     * @param pesSequence PES assembly ordinal, or -1L when unknown.
     * @param enqueuedNanos `System.nanoTime` at submit, for queue-age context.
     * @param sourcePts90k PES source PTS in 90 kHz ticks, null when unknown.
     */
    private data class PendingUnit(
        val bytes: ByteArray,
        val traceSessionId: Long,
        val traceGeneration: Long,
        val pesSequence: Long,
        val enqueuedNanos: Long,
        val activeConfig: AvcParameterStore.ActiveConfig? = null,
        /**
         * NAL facts read once at admission.
         *
         * Later stages (config inlining, keyframe flag, await-IDR) need the same
         * answers, so they read them here instead of rescanning the access unit.
         */
        val idrNal: Boolean = false,
        val spsOffset: Int = -1,
        val spsLength: Int = -1,
        val ppsOffset: Int = -1,
        val ppsLength: Int = -1,
        val sourcePts90k: Long? = null,
    )

    /**
     * Single dequeued output with copied BufferInfo fields.
     *
     * Codec BufferInfo is reused across dequeues, so flags/size/PTS are
     * copied at dequeue time. Output PTS is synthetic and may repeat;
     * it never auto-pairs to a PES sample.
     *
     * @param index Codec output index.
     * @param ptsUs Copied presentation timestamp in microseconds.
     * @param flags Copied BufferInfo flags.
     * @param size Copied BufferInfo size.
     * @param dequeuedNanos `System.nanoTime` at dequeue.
     */
    private data class DequeuedOutput(
        val index: Int,
        val ptsUs: Long,
        val flags: Int,
        val size: Int,
        val dequeuedNanos: Long,
    ) {
        val isCodecConfig: Boolean
            get() = (flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0
    }

    /**
     * Per-codec handle with strict lock hierarchy (`this` -> `outputLock`).
     *
     * Drain thread holds only `outputLock` during blocking dequeue/release,
     * never acquiring `this` while holding it. Stop path holds `this` then
     * `outputLock`, guaranteeing deadlock freedom.
     *
     * @param codec Active codec wrapper.
     * @param generation Codec generation at creation.
     */
    private class CodecHandle(
        val codec: AvcCodecInput,
        val generation: Long,
        val playbackCounters: PlaybackCounters?,
    ) {
        val outputLock = ReentrantLock()
        @Volatile
        var retired: Boolean = false
    }

    private val pending = ArrayDeque<PendingUnit>()
    private val parameterStore = AvcParameterStore()
    // The scan result is consumed before callbacks can reenter submitAccessUnit.
    private val nalBounds = IntArray(3)
    private val inFlightConfigs = ArrayDeque<AvcParameterStore.ActiveConfig>()
    private var playbackCounters: PlaybackCounters? = null
    // Drain thread only, under outputLock. Submit path uses scratch info.
    private val outputBufferInfo = MediaCodec.BufferInfo()
    private var idleOutputBatch: ArrayList<DequeuedOutput>? = null
    private var lastConfiguredGeneration: Long = TRACE_UNKNOWN
    private var lastConfiguredSpsVersion: Long = TRACE_UNKNOWN
    private var lastConfiguredPpsVersion: Long = TRACE_UNKNOWN
    @Volatile
    private var traceSessionId: Long = TRACE_UNKNOWN
    @Volatile
    private var traceGeneration: Long = TRACE_UNKNOWN
    private var codecGeneration: Long = 0L
    private var renderCodecGeneration: Long = TRACE_UNKNOWN
    private var renderSessionId: Long = TRACE_UNKNOWN
    private var renderSessionGeneration: Long = TRACE_UNKNOWN
    private var renderThread: HandlerThread? = null
    private var codec: AvcCodecInput? = null
    @Volatile
    private var surface: Surface? = null
    @Volatile
    private var surfaceValid: Boolean = false
    @Volatile
    private var activeHandle: CodecHandle? = null
    private var videoW: Int = 0
    private var videoH: Int = 0
    private var videoFps: Int = 60
    private var awaitingKeyframe: Boolean = true
    private var frames: Long = 0
    private var submitted: Long = 0
    private var lastKeyframeRequestMs: Long = 0
    private var lastStatsMs: Long = 0
    private var lastTouchLagLogMs: Long = 0
    private var lastSubmitLagLogMs: Long = 0
    private var lastPresentGapLogMs: Long = 0
    private var drainThread: Thread? = null
    private val submitTimesMs = LongArray(120)
    private var submitTimesHead: Int = 0
    private var submitTimesCount: Int = 0



    @Volatile
    private var drainAlive: Boolean = false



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
    val decoderName: String get() = codec?.name ?: "none"
    val inputWidth: Int get() = videoW
    val inputHeight: Int get() = videoH
    val inputFps: Int get() = videoFps
    val framesDecoded: Long get() = frames
    val pendingFrames: Int get() = pending.size
    val isAwaitingKeyframe: Boolean get() = awaitingKeyframe

    /** Retained parameter-store bytes; test-visible resource counter, read-only. */
    internal val parameterStoreBytes: Long get() = parameterStore.memoryBytes

    /** Full SPS syntax parses the store has performed; test-visible work counter. */
    internal val parameterStoreSpsParses: Int get() = parameterStore.spsParseCount

    /** Full PPS syntax parses the store has performed; test-visible work counter. */
    internal val parameterStorePpsParses: Int get() = parameterStore.ppsParseCount

    /** Retained parameter-store version count; test-visible resource counter. */
    internal val parameterStoreVersions: Int get() = parameterStore.versionCount



    @Volatile
    var onFormat: ((width: Int, height: Int, fps: Int) -> Unit)? = null

    /** Receives decoder selection and stream SPS diagnostics; must not re-enter this decoder. */
    @Volatile
    var onStatus: ((String) -> Unit)? = null

    private var lastSpsProfileIdc = -1
    private var lastSpsLevelIdc = -1
    private var lastSpsWidth = 0
    private var lastSpsHeight = 0

    /** One mode's AVC candidates; re-enumerated only after a mode or session change. */
    private val modeCandidates = H264CodecSelector.ModeCandidates(
        onQueried = { candidates -> noteCandidates(candidates) },
        query = candidateQuery,
    )



    /** Record that an RTSP IDR request was flushed toward the source. */
    fun markIdrRequested() {
        // Keep the earliest outstanding request so RTT is not reset by retries.
        if (lastIdrRequestElapsedMs == 0L) {
            lastIdrRequestElapsedMs = elapsedRealtimeMillis.asLong
        }
    }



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
    private var submitToFrameSequence: Long = 0L
    private var resetSubmitToFrameSequence: Long = 0L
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
        val pendingFrames: Int,
        val awaitingKeyframe: Boolean,
        val currentBitrateKbps: Long,
        val currentFps: Int,
        /** Decoder queue latency: input submit → output release, ms. */
        val submitToFrameMs: Long,
        /**
         * Identity of the sample backing [submitToFrameMs].
         *
         * 0 means no sample since the full session reset; a positive ID strictly
         * advances only when a real sample is computed.
         */
        val submitToFrameSampleId: Long,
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
                pendingFrames = pendingFrames,
                awaitingKeyframe = isAwaitingKeyframe,
                currentBitrateKbps = currentBitrateKbps,
                currentFps = currentFps,
                submitToFrameMs = lastSubmitToFrameMs,
                submitToFrameSampleId = if (submitToFrameSequence == resetSubmitToFrameSequence) {
                    0L
                } else {
                    submitToFrameSequence
                },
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
        val now = elapsedRealtimeMillis.asLong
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



    fun attachSurface(surface: Surface?) {
        synchronized(this) {
            val previous = this.surface
            val ready = surface != null && surface.isValid
            if (!ready) {
                this.surface = null
                surfaceValid = false
                stopCodec()
                if (videoW > 0) {
                    awaitingKeyframe = true
                    requestKeyframeSoon()
                }
                return
            }
            val next = surface
            this.surface = next
            surfaceValid = true
            if (next === previous && codec != null) {
                drainPending()
                return
            }
            traceMilestone(TraceStage.SURFACE_READY)
            if (codec != null) {
                try {
                    codec?.setOutputSurface(next)
                    awaitingKeyframe = false
                    Log.i(TAG, "output surface replaced")
                    return
                } catch (err: Exception) {
                    Log.e(TAG, "setOutputSurface failed", err)
                    stopCodec()
                }
            }
            if (videoW > 0) {
                awaitingKeyframe = true
                requestKeyframeSoon()
            }
            drainPending()
        }
    }



    fun setFormat(width: Int, height: Int, fps: Int) = setFormat(width, height, fps, null)

    /**
     * Binds decoder events to the owner that submits this connection's AUs.
     * @param width Negotiated visible width.
     * @param height Negotiated visible height.
     * @param fps Negotiated refresh rate.
     * @param owner PLAY counters, or null for standalone decoding.
     */
    internal fun setFormat(width: Int, height: Int, fps: Int, owner: PlaybackCounters?) {
        synchronized(this) {
            val ownerChanged = playbackCounters !== owner
            val changed = videoW != 0 && (ownerChanged || width != videoW || height != videoH || (fps > 0 && fps != videoFps))
            if (ownerChanged) clearPendingBacklogLocked()
            playbackCounters = owner
            videoW = width
            videoH = height
            videoFps = if (fps > 0) fps else 60
            onFormat?.invoke(videoW, videoH, videoFps)
            if (changed) {
                modeCandidates.invalidate()
                stopCodec()
                awaitingKeyframe = true
                requestKeyframeSoon()
            }
            drainPending()
        }
    }



    fun submitAccessUnit(au: ByteArray) {
        submitAccessUnit(au, TRACE_UNKNOWN, TRACE_UNKNOWN, TRACE_UNKNOWN)
    }

    /**
     * Queues one access unit with demux PES trace identity.
     *
     * Identity travels with bytes in one queue item and is never armed here;
     * unknown stays -1L. Dropping here emits an explicit reason and never
     * changes scheduling, PTS, or IDR policy.
     *
     * @param au Raw H.264 access unit.
     * @param traceSessionId Demux session owning the sample, or -1L.
     * @param traceGeneration Session generation held by the controller.
     * @param pesSequence PES assembly ordinal, or -1L.
     * @param sourcePts90k PES source PTS in 90 kHz ticks, null when unknown.
     */
    fun submitAccessUnit(au: ByteArray, traceSessionId: Long, traceGeneration: Long, pesSequence: Long, sourcePts90k: Long? = null) =
        submitAccessUnit(au, traceSessionId, traceGeneration, pesSequence, sourcePts90k, null)

    /** Same AU path with an optional PLAY [owner] fence before touching decoder state. */
    internal fun submitAccessUnit(
        au: ByteArray,
        traceSessionId: Long,
        traceGeneration: Long,
        pesSequence: Long,
        sourcePts90k: Long?,
        owner: PlaybackCounters?,
    ) {
        synchronized(this) {
            if (owner != null && owner !== playbackCounters) return
            val eventNanos = if (TraceBridge.isEnabled()) System.nanoTime() else 0L
            if (traceSessionId != TRACE_UNKNOWN && traceGeneration != TRACE_UNKNOWN) {
                this.traceSessionId = traceSessionId
                this.traceGeneration = traceGeneration
            }
            if (au.size > SpsParser.MAX_NAL_SIZE) {
                traceDrop(TraceStage.DECODER_QUEUED, TraceReason.CORRUPT_AU, traceSessionId, traceGeneration, pesSequence, eventNanos)
                return
            }
            val bounds = nalBounds
            var pos = 0
            var hasVcl = false
            var isIdr = false
            var spsOffset = -1
            var spsLength = -1
            var ppsOffset = -1
            var ppsLength = -1
            var configRejected = false
            var expectedPpsId = -1
            var vclCorrupt = false
            while (pos < au.size) {
                pos = SpsParser.findNextNal(au, pos, au.size - pos, bounds)
                if (pos < 0) break
                val nalType = bounds[2]
                if (nalType == 7) {
                    if (spsOffset < 0) {
                        spsOffset = bounds[0]
                        spsLength = bounds[1]
                    }
                    // The store already validated this SPS; reuse its metadata instead of
                    // parsing the same NAL a second time on the callback path.
                    val spsInfo = parameterStore.onSps(au, bounds[0], bounds[1])
                    if (spsInfo == null) {
                        configRejected = true
                        traceDrop(
                            TraceStage.DECODER_QUEUED,
                            TraceReason.INVALID_CONFIG,
                            traceSessionId,
                            traceGeneration,
                            pesSequence,
                            eventNanos,
                        )
                    } else {
                        noteSps(spsInfo)
                    }
                } else if (nalType == 8) {
                    if (ppsOffset < 0) {
                        ppsOffset = bounds[0]
                        ppsLength = bounds[1]
                    }
                    if (!parameterStore.onPps(au, bounds[0], bounds[1])) {
                        configRejected = true
                        traceDrop(
                            TraceStage.DECODER_QUEUED,
                            TraceReason.INVALID_CONFIG,
                            traceSessionId,
                            traceGeneration,
                            pesSequence,
                            eventNanos,
                        )
                    }
                } else if (nalType in 1..5) {
                    hasVcl = true
                    if (nalType == 5) isIdr = true
                    if (!vclCorrupt) {
                        val sliceHeader = SpsParser.parseSliceHeader(au, bounds[0], bounds[1])
                        if (sliceHeader == null) {
                            vclCorrupt = true
                        } else if (expectedPpsId < 0) {
                            expectedPpsId = sliceHeader.ppsId
                        } else if (sliceHeader.ppsId != expectedPpsId) {
                            vclCorrupt = true
                        }
                    }
                }
            }
            if (!hasVcl && au.size > 8) {
                // Standalone parameter sets: parsed and stored, do not enter picture queue.
                // A rejected set is reported once here; it never becomes a frame, never
                // advances PTS, and never triggers an IDR request on its own.
                if (configRejected) {
                    Log.w(TAG, "standalone parameter set rejected size=${au.size}")
                }
                return
            }

            var config: AvcParameterStore.ActiveConfig? = null
            if (hasVcl) {
                when (val resolved = parameterStore.bindValidatedPpsId(expectedPpsId, vclCorrupt)) {
                    is AvcParameterStore.ResolveResult.Pinned -> config = resolved.config
                    else -> if (au.size > 8) {
                        // A corrupt access unit is a bitstream fault; missing, tombstoned,
                        // or mismatched parameters are a configuration fault.
                        val corrupt = resolved is AvcParameterStore.ResolveResult.CorruptAu
                        if (!corrupt) requestKeyframeSoon()
                        traceDrop(
                            TraceStage.DECODER_QUEUED,
                            if (corrupt) TraceReason.CORRUPT_AU else TraceReason.INVALID_CONFIG,
                            traceSessionId,
                            traceGeneration,
                            pesSequence,
                            eventNanos,
                        )
                        return
                    }
                }
            }

            if (awaitingKeyframe && !isIdr) {
                // Need an IDR before any later P/B frame is decodable.
                config?.unpin(parameterStore)
                requestKeyframeSoon()
                maybeLogStats("await-idr")
                traceDrop(TraceStage.DECODER_QUEUED, TraceReason.AWAIT_IDR, traceSessionId, traceGeneration, pesSequence, eventNanos)
                return
            }
            if (isIdr) {
                // IDR is a clean catch-up point: drop backlog without a freeze-wait.
                traceClearLocked(TraceReason.IDR_BACKLOG_CLEARED, eventNanos)
                clearPendingBacklogLocked()
                awaitingKeyframe = false
                val idrAt = lastIdrRequestElapsedMs
                if (idrAt > 0L) {
                    val rtt = elapsedRealtimeMillis.asLong - idrAt
                    lastIdrRequestElapsedMs = 0L
                    Log.i(TAG, "keyframe queued ${au.size} idr_to_keyframe_ms=$rtt")
                } else {
                    Log.i(TAG, "keyframe queued ${au.size}")
                }
                val unit = PendingUnit(
                    au, traceSessionId, traceGeneration, pesSequence, eventNanos, config,
                    isIdr, spsOffset, spsLength, ppsOffset, ppsLength, sourcePts90k,
                )
                pending.addLast(unit)
                traceQueued(unit)
                drainPending()
                return
            }
            // Soft backlog: ask Windows for an IDR soon, but keep decoding.
            // Hard backlog: freeze for resync. Do NOT treat sparse Miracast
            // (static desktop often <5 fps) as an output stall - that path was
            // flooding wfd_idr_request every ~1s and inflating encode lag.
            if (pending.size >= HARD_PENDING_FRAMES) {
                config?.unpin(parameterStore)
                traceClearLocked(TraceReason.HARD_BACKLOG_CLEARED, eventNanos)
                clearPendingBacklogLocked()
                awaitingKeyframe = true
                Log.w(TAG, "hard backlog; wait for IDR")
                requestKeyframeSoon(force = true)
                traceDrop(TraceStage.DECODER_QUEUED, TraceReason.HARD_BACKLOG_CLEARED, traceSessionId, traceGeneration, pesSequence, eventNanos)
                drainPending()
                return
            }
            // Soft backlog alone must not request IDR: at 60 fps a brief spike
            // to SOFT_PENDING_FRAMES is normal and was flooding Windows every
            // KEYFRAME_REQUEST_MIN_MS. Soft-stall covers true output freezes.
            val unit = PendingUnit(
                au, traceSessionId, traceGeneration, pesSequence, eventNanos, config,
                isIdr, spsOffset, spsLength, ppsOffset, ppsLength, sourcePts90k,
            )
            pending.addLast(unit)
            traceQueued(unit)
            drainPending()
            maybeLogStats("submit")
        }
    }



    fun reset() {
        synchronized(this) {
            traceClearLocked(TraceReason.BACKLOG_CLEARED, System.nanoTime())
            clearPendingBacklogLocked()
            while (inFlightConfigs.isNotEmpty()) {
                inFlightConfigs.removeFirst().unpin(parameterStore)
            }
            parameterStore.clear()
            lastConfiguredGeneration = TRACE_UNKNOWN
            lastConfiguredSpsVersion = TRACE_UNKNOWN
            lastConfiguredPpsVersion = TRACE_UNKNOWN
            stopCodec()
            playbackCounters = null
            traceSessionId = TRACE_UNKNOWN
            traceGeneration = TRACE_UNKNOWN
            lastSpsProfileIdc = -1
            lastSpsLevelIdc = -1
            lastSpsWidth = 0
            lastSpsHeight = 0
            modeCandidates.invalidate()
            videoW = 0
            videoH = 0
            awaitingKeyframe = true
            frames = 0
            submitted = 0
            submitTimesHead = 0
            submitTimesCount = 0
            lastKeyframeRequestMs = 0L
            lastIdrRequestElapsedMs = 0L
            lastFrameElapsedRealtimeMs = 0L
            lastSubmitToFrameMs = 0L
            resetSubmitToFrameSequence = submitToFrameSequence
            lastTouchElapsedRealtimeMs = 0L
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

    private fun clearPendingBacklogLocked() {
        while (pending.isNotEmpty()) {
            val u = pending.removeFirst()
            u.activeConfig?.unpin(parameterStore)
        }
        submitTimesHead = 0
        submitTimesCount = 0
    }



    private fun drainPending() {
        if (videoW <= 0 || videoH <= 0) {
            return
        }
        if (codec == null && surface?.isValid != true) {
            return
        }
        ensureCodec()
        val active = codec ?: return
        ensureRenderListenerLocked(active)
        while (true) {
            if (codec !== active) {
                return
            }
            val unit = pending.firstOrNull() ?: break
            val config = unit.activeConfig
            if (config != null) {
                val needsConfig = lastConfiguredGeneration != codecGeneration ||
                    lastConfiguredSpsVersion != config.sps.versionId ||
                    lastConfiguredPpsVersion != config.pps.versionId
                if (needsConfig) {
                    if (!hasInlinedConfig(unit, config)) {
                        val csd = config.consolidatedCsd()
                        val ok = try {
                            val queued = active.queueInput(
                                bytes = csd,
                                ptsUs = 0L,
                                flags = MediaCodec.BUFFER_FLAG_CODEC_CONFIG,
                                traceSessionId = unit.traceSessionId,
                                traceGeneration = unit.traceGeneration,
                                pesSequence = TRACE_UNKNOWN,
                                codecGeneration = codecGeneration,
                            )
                            if (!queued) {
                                val capacity = active.lastInputCapacityBytes
                                if (capacity !in 1 until csd.size) {
                                    // Leave the pending unit in place when the ring may just be busy.
                                    break
                                }
                                Log.e(TAG, "input capacity $capacity < CSD ${csd.size}; rebuilding codec")
                            }
                            queued
                        } catch (err: Exception) {
                            Log.e(TAG, "CSD queue failed", err)
                            false
                        }
                        if (!ok) {
                            stopCodec()
                            awaitingKeyframe = true
                            requestKeyframeSoon()
                            return
                        }
                    }
                    lastConfiguredGeneration = codecGeneration
                    lastConfiguredSpsVersion = config.sps.versionId
                    lastConfiguredPpsVersion = config.pps.versionId
                }
            }
            pending.removeFirst()
            val bytes = unit.bytes
            if (awaitingKeyframe && !unit.idrNal && unit.spsLength < 0 && unit.ppsLength < 0) {
                unit.activeConfig?.unpin(parameterStore)
                traceDrop(
                    TraceStage.CODEC_INPUT,
                    TraceReason.AWAIT_IDR,
                    unit.traceSessionId,
                    unit.traceGeneration,
                    unit.pesSequence,
                    System.nanoTime(),
                )
                continue
            }
            if (unit.idrNal) {
                awaitingKeyframe = false
            }
            if (!queue(active, unit)) {
                val capacity = active.lastInputCapacityBytes
                if (capacity in 1 until bytes.size) {
                    // A ring this small never grows: retrying the same unit spins forever.
                    // Drop it visibly and rebuild the codec instead.
                    unit.activeConfig?.unpin(parameterStore)
                    traceDrop(
                        TraceStage.CODEC_INPUT,
                        TraceReason.CODEC_ERROR,
                        unit.traceSessionId,
                        unit.traceGeneration,
                        unit.pesSequence,
                        System.nanoTime(),
                    )
                    Log.e(TAG, "input capacity $capacity < sample ${bytes.size}; rebuilding codec")
                    stopCodec()
                    awaitingKeyframe = true
                    requestKeyframeSoon()
                    return
                }
                // Input full: put the AU back and stop; do not skip mid-GOP.
                pending.addFirst(unit)
                break
            }
            if (config != null) {
                inFlightConfigs.addLast(config)
                while (inFlightConfigs.size > 24) {
                    inFlightConfigs.removeFirst().unpin(parameterStore)
                }
            }
            if (codec !== active) {
                return
            }
            releaseOutput(active)
        }
        if (codec !== active) {
            return
        }
        releaseOutput(active)
    }

    /**
     * Whether this unit already carries the exact parameter sets it was bound to.
     *
     * Admission recorded where those NALs sit, so this comparison needs no rescan.
     */
    private fun hasInlinedConfig(unit: PendingUnit, config: AvcParameterStore.ActiveConfig): Boolean {
        val hasSps = unit.spsLength >= 0 && unit.spsLength == config.sps.rawNal.size &&
            rangeEquals(unit.bytes, unit.spsOffset, config.sps.rawNal)
        val hasPps = unit.ppsLength >= 0 && unit.ppsLength == config.pps.rawNal.size &&
            rangeEquals(unit.bytes, unit.ppsOffset, config.pps.rawNal)
        return hasSps && hasPps
    }

    private fun rangeEquals(data: ByteArray, offset: Int, target: ByteArray): Boolean {
        if (offset + target.size > data.size) return false
        for (i in target.indices) {
            if (data[offset + i] != target[i]) return false
        }
        return true
    }



    private fun ensureCodec() {
        val output = surface
        if (codec != null || output == null) {
            return
        }
        val candidates = modeCandidates.forMode(videoW, videoH, videoFps)
        val attempt = H264CodecSelector.firstCreated(
            order = H264CodecSelector.attemptOrder(candidates),
            create = { name -> createCodecInput(name) },
            onFail = { name, err ->
                Log.w(TAG, "decoder create failed name=${name ?: "mime-fallback"}", err)
            },
        )
        if (attempt == null) {
            // Not even the existing MIME fallback could be created.
            stopCodec()
            return
        }
        val (created, componentName) = attempt
        if (!startCreatedCodec(created, componentName, output, candidates)) {
            stopCodec()
        }
    }

    /**
     * Walks the low-latency ladder on one already-created codec.
     *
     * The ladder never switches component: a rejected phase retries the same
     * codec, and the codec is released before the next phase.
     *
     * @param created Codec to configure; released on failure.
     * @param componentName Component name requested, or null for the MIME fallback.
     * @param output Output surface.
     * @param candidates OS-reported facts for this mode, for diagnostics.
     * @return true when the codec started and is now [codec].
     */
    private fun startCreatedCodec(
        created: AvcCodecInput,
        componentName: String?,
        output: Surface,
        candidates: List<H264CodecSelector.Candidate>,
    ): Boolean {
        var phase = H264LowLatencyConfigurePolicy.initialPhase()
        var pending: AvcCodecInput? = created
        while (true) {
            try {
                val format = MediaFormat.createVideoFormat(
                    MediaFormat.MIMETYPE_VIDEO_AVC,
                    videoW,
                    videoH,
                ) ?: MediaFormat()
                // Cap near the MTK default; 6_000_000 is rejected and logged as unused.
                format.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 2_000_000)
                if (H264LowLatencyConfigurePolicy.usesAndroidLowLatency(phase)) {
                    format.setInteger(MediaFormat.KEY_LOW_LATENCY, 1)
                }
                if (H264LowLatencyConfigurePolicy.usesVendorLowLatency(phase)) {
                    format.setInteger(H264LowLatencyConfigurePolicy.VENDOR_LOW_LATENCY_KEY, 1)
                }
                // Realtime priority (Moonlight). OPERATING_RATE is unsupported on this MTK.
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                    format.setInteger(MediaFormat.KEY_PRIORITY, 0)
                }
                format.setInteger(MediaFormat.KEY_FRAME_RATE, videoFps)
                val active = pending
                    ?: createCodecForRetry(componentName)?.also { pending = it } ?: return false
                traceMilestone(TraceStage.CODEC_STARTING)
                active.configure(format, output)
                active.start()
                codec = active
                codecGeneration++
                val handle = CodecHandle(active, codecGeneration, playbackCounters)
                activeHandle = handle
                traceMilestone(TraceStage.CODEC_STARTED)
                frames = 0
                submitted = 0
                startDrainThread()
                Log.i(
                    TAG,
                    "decoder started ${active.name} ${videoW}x${videoH}@$videoFps " +
                        "lowLatency=${H264LowLatencyConfigurePolicy.lowLatencyLabel(phase)} " +
                        "priority=realtime",
                )
                noteSelection(active.name, componentName, candidates, phase)
                return true
            } catch (err: Exception) {
                try {
                    pending?.stop()
                } catch (stopErr: Exception) {
                    Log.w(TAG, "failed to stop decoder after configure failure", stopErr)
                }
                try {
                    pending?.release()
                } catch (releaseErr: Exception) {
                    Log.w(TAG, "failed to release decoder after configure failure", releaseErr)
                }
                pending = null
                val codecErr = err as? MediaCodec.CodecException
                val next = H264LowLatencyConfigurePolicy.nextPhaseAfterFailure(
                    phase = phase,
                    isCodecException = codecErr != null,
                    errorCode = codecErr?.errorCode,
                )
                val reason = H264LowLatencyConfigurePolicy.retryReason(phase)
                if (next != null && reason != null) {
                    Log.w(TAG, reason, err)
                    phase = next
                    continue
                }
                Log.e(TAG, "decoder configure failed name=${componentName ?: "mime-fallback"}", err)
                return false
            }
        }
    }

    /**
     * Re-creates the same component for the next ladder phase.
     *
     * @param componentName Component name, or null for the MIME fallback.
     * @return Re-created codec, or null when the platform now refuses it.
     */
    private fun createCodecForRetry(componentName: String?): AvcCodecInput? =
        try {
            createCodecInput(componentName)
        } catch (err: Exception) {
            Log.w(TAG, "decoder recreate failed name=${componentName ?: "mime-fallback"}", err)
            null
        }




    /**
     * Feeds one pending unit into the codec input.
     *
     * Input PTS stays synthetic (`frames * 1_000L`); it is recorded as-is and
     * never used to pair output to a PES sample.
     *
     * @param codec Active codec.
     * @param unit Pending unit carrying bytes plus trace identity.
     * @return false when the codec has no free input buffer; caller must keep [unit].
     */
    private fun queue(codec: AvcCodecInput, unit: PendingUnit): Boolean {
        val au = unit.bytes
        val queueDepth = pending.size
        val attemptCodecGeneration = codecGeneration
        try {
            val flags = if (unit.idrNal || unit.spsLength >= 0) {
                MediaCodec.BUFFER_FLAG_KEY_FRAME
            } else {
                0
            }
            // Tight PTS spacing (1 ms/frame). Wall-clock PTS and PTS=0 both
            // correlated with MTK WAIT-timeout stalls on this device.
            val ptsUs = submitted * 1_000L
            val ok = codec.queueInput(
                bytes = au,
                ptsUs = ptsUs,
                flags = flags,
                traceSessionId = unit.traceSessionId,
                traceGeneration = unit.traceGeneration,
                pesSequence = unit.pesSequence,
                codecGeneration = attemptCodecGeneration,
            )
            if (!ok) {
                playbackCounters?.inputStarved?.incrementAndGet()
                traceInput(unit, 0L, queueDepth, TraceReason.INPUT_STARVED, attemptCodecGeneration)
                return false
            }
            traceInput(unit, ptsUs, queueDepth, TraceReason.NONE, attemptCodecGeneration)
            submitted++
            rateWindowBytes += au.size.toLong()
            val submitAt = elapsedRealtimeMillis.asLong
            submitTimesMs[(submitTimesHead + submitTimesCount) % submitTimesMs.size] = submitAt
            if (submitTimesCount == submitTimesMs.size) {
                submitTimesHead = (submitTimesHead + 1) % submitTimesMs.size
            } else {
                submitTimesCount++
            }
            return true
        } catch (err: Exception) {
            Log.e(TAG, "queue failed", err)
            traceInput(unit, 0L, queueDepth, TraceReason.CODEC_ERROR, attemptCodecGeneration)
            stopCodec()
            awaitingKeyframe = true
            requestKeyframeSoon()
            return false
        }
    }



    /**
     * Records the OS facts of the codec actually created.
     *
     * Configure acceptance only means the low-latency keys were not rejected;
     * it never proves a vendor key took effect.
     *
     * @param actualName Name reported by the created codec.
     * @param requestedName Component we asked the platform for, or null for the MIME fallback.
     * @param candidates OS-reported AVC decoder facts for the negotiated mode.
     * @param phase Accepted low-latency configure phase.
     */
    private fun noteSelection(
        actualName: String,
        requestedName: String?,
        candidates: List<H264CodecSelector.Candidate>,
        phase: H264LowLatencyConfigurePolicy.Phase,
    ) {
        val actual = candidates.firstOrNull { it.name == actualName }
        val line = "decoder selected actual=$actualName " +
            "source=${if (requestedName != null) "capability" else "mime-fallback"} " +
            "hardware=${H264CodecSelector.label(actual?.hardware)} " +
            "mode=${videoW}x${videoH}@$videoFps supported=${H264CodecSelector.label(actual?.modeSupported)} " +
            "performancePoint=${H264CodecSelector.label(actual?.performancePointCovered)} " +
            "lowLatencyKeysAccepted=${H264LowLatencyConfigurePolicy.lowLatencyLabel(phase)} vendorEffect=unknown"
        Log.i(TAG, line)
        onStatus?.invoke(line)
    }


    /** Logs OS facts for every AVC candidate once per fresh mode query. */
    private fun noteCandidates(candidates: List<H264CodecSelector.Candidate>) {
        val detail = if (candidates.isEmpty()) "none" else H264CodecSelector.summarize(candidates)
        val line = "avc candidates mode=${videoW}x${videoH}@$videoFps $detail"
        Log.i(TAG, line)
        onStatus?.invoke(line)
    }

    /** Logs stream SPS profile/level when it changes; the store already parsed it. */
    private fun noteSps(sps: SpsParser.SpsInfo) {
        // Cache visible geometry for output format changes; profile/level gating below stays unchanged.
        if (sps.width > 0 && sps.height > 0) {
            lastSpsWidth = sps.width
            lastSpsHeight = sps.height
        }
        if (sps.profileIdc == lastSpsProfileIdc && sps.levelIdc == lastSpsLevelIdc) {
            return
        }
        lastSpsProfileIdc = sps.profileIdc
        lastSpsLevelIdc = sps.levelIdc
        val line = "stream sps profile_idc=${sps.profileIdc} level_idc=${sps.levelIdc}"
        Log.i(TAG, line)
        onStatus?.invoke(line)
    }

    /**
     * Apply a mid-stream codec size within one generation; caller holds the decoder monitor.
     *
     * Updates video state and publishes one onFormat; the caller retires the codec so the
     * next drain recreates it for the new size. Out-of-limit sizes are rejected without
     * touching video state, candidates, or callbacks.
     *
     * @param width visible width from the validated bitstream SPS, or 0 when unknown
     * @param height visible height from the validated bitstream SPS, or 0 when unknown
     * @return true only when a new size was accepted and published
     */
    private fun applyOutputSize(width: Int, height: Int): Boolean {
        if (videoW <= 0 || width <= 0 || height <= 0) {
            return false
        }
        if (width == videoW && height == videoH) {
            return false
        }
        if (H264Level51.fits(VideoMode(width, height, videoFps))) {
            videoW = width
            videoH = height
            onFormat?.invoke(videoW, videoH, videoFps)
            modeCandidates.invalidate()
            awaitingKeyframe = true
            return true
        }
        Log.w(TAG, "output size ${width}x${height} exceeds Level 5.1, ignoring")
        return false
    }


    private fun releaseOutput(codec: AvcCodecInput) {
        // Submit path: tryLock avoids blocking submit AND guarantees at most one
        // thread calls dequeueOutputBuffer/releaseOutputBuffer on MediaCodec.
        val handle = activeHandle ?: return
        if (handle.codec !== codec || handle.retired) {
            return
        }
        if (!handle.outputLock.tryLock()) {
            return
        }
        try {
            if (handle.retired || activeHandle !== handle) {
                return
            }
            drainLocked(codec, MediaCodec.BufferInfo(), handle.generation)
        } finally {
            handle.outputLock.unlock()
        }
    }

    /**
     * Non-blocking dequeue + release pass.
     *
     * Caller holds decoder monitor only; uses scratch info to avoid sharing
     * drain-only state. Never waits on outputLock so submit never blocks.
     *
     * @param codec Codec to drain.
     * @param info Scratch BufferInfo owned by this call.
     * @param generation Codec generation owning the outputs.
     */
    private fun drainLocked(codec: AvcCodecInput, info: MediaCodec.BufferInfo, generation: Long) {
        // Gather every ready output first. MTK often dumps a burst in one go;
        // rendering only the last of a large burst made visual FPS swing
        // (e.g. one present / many decoded) even while content kept changing.
        // Deferred until the first real output so idle passes need no list.
        var outputs: ArrayList<DequeuedOutput>? = null
        var checkedOut: ArrayList<DequeuedOutput>? = null
        try {
            while (true) {
                val index = try {
                    codec.dequeueOutputBuffer(info, 0)
                } catch (err: Exception) {
                    Log.e(TAG, "dequeue output failed", err)
                    traceDrop(
                        TraceStage.CODEC_OUTPUT,
                        TraceReason.CODEC_ERROR,
                        traceSessionId,
                        traceGeneration,
                        TRACE_UNKNOWN,
                        System.nanoTime(),
                    )
                    val gathered = outputs
                    if (gathered != null) {
                        releaseGathered(codec, gathered)
                    }
                    stopCodec()
                    awaitingKeyframe = true
                    requestKeyframeSoon()
                    return
                }
                if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    if (applyOutputSize(lastSpsWidth, lastSpsHeight)) {
                        val gathered = outputs
                        if (gathered != null) {
                            releaseGathered(codec, gathered)
                        }
                        stopCodec()
                        awaitingKeyframe = true
                        requestKeyframeSoon()
                        return
                    }
                    continue
                }
                if (index < 0) {
                    break
                }
                // Copy BufferInfo now: MediaCodec reuses it on the next dequeue.
                // Output PTS is synthetic and may repeat, so it never pairs to PES.
                val output = DequeuedOutput(
                    index = index,
                    ptsUs = info.presentationTimeUs,
                    flags = info.flags,
                    size = info.size,
                    dequeuedNanos = System.nanoTime(),
                )
                val batch = outputs ?: takeIdleOutputBatch().also { outputs = it }
                batch.add(output)
                traceOutput(output, generation)
            }
            val ready = outputs ?: return
            checkedOut = ready
            outputs = null
            releaseBatch(codec, ready, generation)
        } finally {
            val batch = checkedOut ?: outputs
            if (batch != null) {
                batch.clear()
                if (idleOutputBatch == null) {
                    idleOutputBatch = batch
                }
            }
        }
    }

    /** Caller holds the decoder monitor and owns [ready] until this returns. */
    private fun releaseBatch(codec: AvcCodecInput, ready: ArrayList<DequeuedOutput>, generation: Long = codecGeneration) {
        val canShow = surface?.isValid == true && surfaceValid
        // Always show the newest decoded frame — never queue decoded frames for
        // smoothness; that traded the 1s hitch for constant hundreds of ms lag.
        // A trailing CSD slot is not a frame: it never becomes the render pick.
        var renderIndex = ready.size - 1
        while (renderIndex >= 0 && ready[renderIndex].isCodecConfig) {
            renderIndex--
        }
        for (i in ready.indices) {
            val output = ready[i]
            val isConfig = output.isCodecConfig
            if (!isConfig) {
                inFlightConfigs.pollFirst()?.unpin(parameterStore)
            }
            val show = canShow && i == renderIndex
            try {
                codec.releaseOutputBuffer(output.index, show)
                val reason = when {
                    isConfig -> TraceReason.NONE
                    show -> TraceReason.NONE
                    !canShow -> TraceReason.SURFACE_INVALID
                    else -> TraceReason.BURST_SUPPRESSED
                }
                if (reason == TraceReason.BURST_SUPPRESSED) playbackCounters?.burstSuppressed?.incrementAndGet()
                traceRelease(output, show, reason, generation)
            } catch (err: Exception) {
                Log.e(TAG, "release output failed", err)
                traceDrop(
                    TraceStage.OUTPUT_RELEASED,
                    TraceReason.CODEC_ERROR,
                    traceSessionId,
                    traceGeneration,
                    TRACE_UNKNOWN,
                    System.nanoTime(),
                )
                for (j in (i + 1) until ready.size) {
                    try {
                        codec.releaseOutputBuffer(ready[j].index, false)
                        traceRelease(ready[j], false, TraceReason.CODEC_ERROR, generation)
                    } catch (releaseErr: Exception) {
                        Log.w(TAG, "failed to release pending output buffer", releaseErr)
                        traceDrop(
                            TraceStage.OUTPUT_RELEASED,
                            TraceReason.CODEC_ERROR,
                            traceSessionId,
                            traceGeneration,
                            TRACE_UNKNOWN,
                            System.nanoTime(),
                        )
                    }
                }
                stopCodec()
                awaitingKeyframe = true
                requestKeyframeSoon()
                return
            }
            if (isConfig) {
                continue
            }
            frames++
            if (show) {
                val nowElapsed = elapsedRealtimeMillis.asLong
                val gap = if (lastFrameElapsedRealtimeMs > 0L) {
                    nowElapsed - lastFrameElapsedRealtimeMs
                } else {
                    0L
                }
                rateWindowFrames++
                lastFrameElapsedRealtimeMs = nowElapsed
                if (gap >= PRESENT_HITCH_MS) {
                    val nowUp = SystemClock.uptimeMillis()
                    if (nowUp - lastPresentGapLogMs >= 200L) {
                        lastPresentGapLogMs = nowUp
                        Log.w(
                            TAG,
                            "present hitch gap_ms=$gap ready=${ready.size} " +
                                "pending=${pending.size} in=$submitted out=$frames",
                        )
                    }
                }
                maybeLogTouchToFrameLag()
            }
            maybeLogSubmitToFrameLag()
        }
    }

    /** Takes the idle batch once; caller holds the decoder monitor. */
    private fun takeIdleOutputBatch(): ArrayList<DequeuedOutput> =
        idleOutputBatch?.also { idleOutputBatch = null } ?: ArrayList(8)

    /** Release any already-dequeued outputs without rendering (error path). */
    private fun releaseGathered(codec: AvcCodecInput, outputs: List<DequeuedOutput>) {
        for (output in outputs) {
            if (!output.isCodecConfig) {
                inFlightConfigs.pollFirst()?.unpin(parameterStore)
            }
            try {
                codec.releaseOutputBuffer(output.index, false)
                traceRelease(output, false, TraceReason.CODEC_ERROR)
            } catch (err: Exception) {
                Log.w(TAG, "failed to release gathered output buffer", err)
                traceDrop(
                    TraceStage.OUTPUT_RELEASED,
                    TraceReason.CODEC_ERROR,
                    traceSessionId,
                    traceGeneration,
                    TRACE_UNKNOWN,
                    System.nanoTime(),
                )
            }
        }
    }



    private fun maybeLogSubmitToFrameLag() {
        if (submitTimesCount == 0) {
            return
        }
        val submittedAt = submitTimesMs[submitTimesHead]
        submitTimesHead = (submitTimesHead + 1) % submitTimesMs.size
        submitTimesCount--
        val lagMs = elapsedRealtimeMillis.asLong - submittedAt
        lastSubmitToFrameMs = lagMs
        submitToFrameSequence++
        val now = SystemClock.uptimeMillis()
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
        val lagMs = elapsedRealtimeMillis.asLong - touchAt
        // Stale stamps from gaps between gestures (adb / finger lift) are not
        // interaction latency. Keep the stamp so a fresher touch can overwrite.
        if (lagMs < 0L || lagMs > 250L) {
            if (lagMs > 1_000L) {
                lastTouchElapsedRealtimeMs = 0L
            }
            return
        }
        val now = SystemClock.uptimeMillis()
        if (now - lastTouchLagLogMs < TOUCH_LAG_LOG_INTERVAL_MS) {
            return
        }
        lastTouchLagLogMs = now
        lastTouchElapsedRealtimeMs = 0L
        Log.i(TAG, "touch_to_frame_ms=$lagMs")
    }



    /**
     * Wait before the next output-drain pass.
     *
     * Returns 0 when the pass produced output or moved parked AUs, so a busy stream
     * drains back-to-back instead of pausing a fixed 2 ms between batches. That gap
     * was pure added latency on every decoded frame. An idle pass still waits
     * [DRAIN_SLEEP_MS], so an empty decoder polls at the same rate as before and
     * does not spin on the decoder monitor.
     */
    internal fun drainSleepMs(progressed: Boolean): Long =
        if (progressed) 0L else DRAIN_SLEEP_MS

    /**
     * Drain result carried from unlocked Phase 1 to locked Phase 2.
     *
     * Phase 1 dequeues and releases under `outputLock` only; Phase 2 applies
     * accounting under the decoder monitor. No phase holds both locks.
     */
    private data class DrainPass(
        val releasedFrames: Int,
        val showedFrame: Boolean,
        val readyCount: Int,
        val formatChanged: Boolean,
        val codecError: Boolean,
        val waitElapsedNs: Long,
    )

    private fun startDrainThread() {
        if (drainAlive) {
            return
        }
        drainAlive = true
        drainThread = Thread({
            while (drainAlive) {
                // Phase 1: unlocked bounded-blocking dequeue + immediate release.
                val handle = activeHandle
                if (handle == null) {
                    try {
                        Thread.sleep(drainSleepMs(false))
                    } catch (_: InterruptedException) {
                        break
                    }
                    continue
                }
                val pass = drainHandlePass(handle)
                // Phase 2: locked accounting only after outputLock is released.
                var movedPending = false
                synchronized(this@H264SurfaceDecoder) {
                    if (activeHandle === handle && !handle.retired) {
                        movedPending = applyDrainPass(handle, pass)
                    }
                }
                val progressed = pass.releasedFrames > 0 || movedPending ||
                    pass.formatChanged || pass.codecError || pass.waitElapsedNs >= 1_000_000L
                if (!progressed) {
                    try {
                        Thread.sleep(drainSleepMs(false))
                    } catch (_: InterruptedException) {
                        break
                    }
                }
            }
        }, "mirax-h264-out").also {
            it.isDaemon = true
            it.start()
        }
    }

    /**
     * Phase 1: dequeue and release one batch without the decoder monitor.
     *
     * Holds only `handle.outputLock`. First dequeue blocks up to
     * [DEQUEUE_OUTPUT_TIMEOUT_US] so frames wake the drain immediately;
     * burst extras use non-blocking dequeues. Batch is released right here.
     *
     * @param handle Codec handle to drain.
     * @return Batch outcome for Phase 2 accounting.
     */
    private fun drainHandlePass(handle: CodecHandle): DrainPass {
        handle.outputLock.withLock {
            if (handle.retired || !drainAlive) {
                return DrainPass(0, false, 0, false, false, 0L)
            }
            val info = outputBufferInfo
            val batch = ArrayList<DequeuedOutput>(8)
            val waitStartNs = System.nanoTime()
            val first = try {
                handle.codec.dequeueOutputBuffer(info, DEQUEUE_OUTPUT_TIMEOUT_US)
            } catch (err: Exception) {
                Log.e(TAG, "dequeue output failed", err)
                traceDrop(
                    TraceStage.CODEC_OUTPUT,
                    TraceReason.CODEC_ERROR,
                    traceSessionId,
                    traceGeneration,
                    TRACE_UNKNOWN,
                    System.nanoTime(),
                )
                return DrainPass(0, false, 0, false, true, System.nanoTime() - waitStartNs)
            }
            val waitElapsedNs = System.nanoTime() - waitStartNs
            if (first == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                return DrainPass(0, false, 0, true, false, waitElapsedNs)
            }
            if (first == MediaCodec.INFO_TRY_AGAIN_LATER || first < 0) {
                return DrainPass(0, false, 0, false, false, waitElapsedNs)
            }
            batch.add(
                DequeuedOutput(
                    index = first,
                    ptsUs = info.presentationTimeUs,
                    flags = info.flags,
                    size = info.size,
                    dequeuedNanos = System.nanoTime(),
                ),
            )
            traceOutput(batch.last(), handle.generation)
            // Drain burst extras non-blocking.
            while (true) {
                val next = try {
                    handle.codec.dequeueOutputBuffer(info, 0L)
                } catch (err: Exception) {
                    Log.e(TAG, "dequeue output failed", err)
                    traceDrop(
                        TraceStage.CODEC_OUTPUT,
                        TraceReason.CODEC_ERROR,
                        traceSessionId,
                        traceGeneration,
                        TRACE_UNKNOWN,
                        System.nanoTime(),
                    )
                    releaseBatchUnlocked(handle, batch)
                    return DrainPass(
                        releasedFrames = batch.count { !it.isCodecConfig },
                        showedFrame = false,
                        readyCount = batch.size,
                        formatChanged = false,
                        codecError = true,
                        waitElapsedNs = waitElapsedNs,
                    )
                }
                if (next == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    releaseBatchUnlocked(handle, batch)
                    return DrainPass(
                        releasedFrames = batch.count { !it.isCodecConfig },
                        showedFrame = false,
                        readyCount = batch.size,
                        formatChanged = true,
                        codecError = false,
                        waitElapsedNs = waitElapsedNs,
                    )
                }
                if (next < 0) {
                    break
                }
                batch.add(
                    DequeuedOutput(
                        index = next,
                        ptsUs = info.presentationTimeUs,
                        flags = info.flags,
                        size = info.size,
                        dequeuedNanos = System.nanoTime(),
                    ),
                )
                traceOutput(batch.last(), handle.generation)
            }
            val outcome = releaseBatchUnlocked(handle, batch)
            return DrainPass(
                releasedFrames = batch.count { !it.isCodecConfig },
                showedFrame = outcome.first,
                readyCount = batch.size,
                formatChanged = false,
                codecError = outcome.second,
                waitElapsedNs = waitElapsedNs,
            )
        }
    }

    /**
     * Releases one batch under `outputLock` without the decoder monitor.
     *
     * Identical burst-suppression policy to [releaseBatch]: newest non-config
     * frame renders, the rest drop visibly.
     *
     * @param handle Codec handle owning [ready].
     * @param ready Dequeued outputs to release.
     * @return Pair of (showedFrame, codecError).
     */
    private fun releaseBatchUnlocked(handle: CodecHandle, ready: ArrayList<DequeuedOutput>): Pair<Boolean, Boolean> {
        val canShow = surfaceValid && surface?.isValid == true
        var renderIndex = ready.size - 1
        while (renderIndex >= 0 && ready[renderIndex].isCodecConfig) {
            renderIndex--
        }
        var showed = false
        for (i in ready.indices) {
            val output = ready[i]
            val isConfig = output.isCodecConfig
            val show = canShow && i == renderIndex
            try {
                handle.codec.releaseOutputBuffer(output.index, show)
                val reason = when {
                    isConfig -> TraceReason.NONE
                    show -> TraceReason.NONE
                    !canShow -> TraceReason.SURFACE_INVALID
                    else -> TraceReason.BURST_SUPPRESSED
                }
                if (reason == TraceReason.BURST_SUPPRESSED) handle.playbackCounters?.burstSuppressed?.incrementAndGet()
                traceRelease(output, show, reason, handle.generation)
            } catch (err: Exception) {
                Log.e(TAG, "release output failed", err)
                traceDrop(
                    TraceStage.OUTPUT_RELEASED,
                    TraceReason.CODEC_ERROR,
                    traceSessionId,
                    traceGeneration,
                    TRACE_UNKNOWN,
                    System.nanoTime(),
                )
                for (j in (i + 1) until ready.size) {
                    try {
                        handle.codec.releaseOutputBuffer(ready[j].index, false)
                        traceRelease(ready[j], false, TraceReason.CODEC_ERROR, handle.generation)
                    } catch (releaseErr: Exception) {
                        Log.w(TAG, "failed to release pending output buffer", releaseErr)
                        traceDrop(
                            TraceStage.OUTPUT_RELEASED,
                            TraceReason.CODEC_ERROR,
                            traceSessionId,
                            traceGeneration,
                            TRACE_UNKNOWN,
                            System.nanoTime(),
                        )
                    }
                }
                return showed to true
            }
            if (!isConfig && show) {
                showed = true
            }
        }
        return showed to false
    }

    /**
     * Phase 2: applies one drain batch under the decoder monitor.
     *
     * Caller holds the decoder monitor and verified `activeHandle === handle`.
     * Mirrors [releaseBatch] accounting 1:1 for frames, rate window, hitch
     * log, and lag logs, then feeds parked AUs.
     *
     * @param handle Verified active handle.
     * @param pass Phase 1 batch outcome.
     * @return true when pending depth moved.
     */
    private fun applyDrainPass(handle: CodecHandle, pass: DrainPass): Boolean {
        if (pass.codecError) {
            repeat(pass.releasedFrames) {
                inFlightConfigs.pollFirst()?.unpin(parameterStore)
            }
            stopCodec()
            awaitingKeyframe = true
            requestKeyframeSoon()
            return false
        }
        if (pass.formatChanged) {
            repeat(pass.releasedFrames) {
                inFlightConfigs.pollFirst()?.unpin(parameterStore)
            }
            if (applyOutputSize(lastSpsWidth, lastSpsHeight)) {
                stopCodec()
                awaitingKeyframe = true
                requestKeyframeSoon()
            }
            return false
        }
        if (pass.releasedFrames <= 0) {
            val pendingBefore = pending.size
            if (pending.isNotEmpty()) {
                drainPending()
            }
            maybeNudgeStalledPipeline()
            maybeLogStats("drain")
            return pending.size != pendingBefore
        }
        repeat(pass.releasedFrames) {
            inFlightConfigs.pollFirst()?.unpin(parameterStore)
        }
        frames += pass.releasedFrames
        if (pass.showedFrame) {
            val nowElapsed = elapsedRealtimeMillis.asLong
            val gap = if (lastFrameElapsedRealtimeMs > 0L) {
                nowElapsed - lastFrameElapsedRealtimeMs
            } else {
                0L
            }
            rateWindowFrames++
            lastFrameElapsedRealtimeMs = nowElapsed
            if (gap >= PRESENT_HITCH_MS) {
                val nowUp = SystemClock.uptimeMillis()
                if (nowUp - lastPresentGapLogMs >= 200L) {
                    lastPresentGapLogMs = nowUp
                    Log.w(
                        TAG,
                        "present hitch gap_ms=$gap ready=${pass.readyCount} " +
                            "pending=${pending.size} in=$submitted out=$frames",
                    )
                }
            }
            maybeLogTouchToFrameLag()
        }
        repeat(pass.releasedFrames) {
            maybeLogSubmitToFrameLag()
        }
        val pendingBefore = pending.size
        if (pending.isNotEmpty()) {
            drainPending()
        }
        maybeNudgeStalledPipeline()
        maybeLogStats("drain")
        return pending.size != pendingBefore
    }



    private fun stopDrainThread() {
        // Never join here: callers hold the decoder monitor and the drain thread
        // needs that same monitor to finish its current releaseOutput pass.
        drainAlive = false
        drainThread?.interrupt()
        drainThread = null
    }



    private fun maybeLogStats(where: String) {
        val now = SystemClock.uptimeMillis()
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
    internal fun maybeNudgeStalledPipeline() {
        if (videoW <= 0 || awaitingKeyframe) {
            return
        }
        val lastFrame = lastFrameElapsedRealtimeMs
        if (lastFrame <= 0L) {
            return
        }
        val idleMs = elapsedRealtimeMillis.asLong - lastFrame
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
            traceClearLocked(TraceReason.HARD_BACKLOG_CLEARED, System.nanoTime())
            clearPendingBacklogLocked()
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
        val now = requestUptimeMillis()
        val minIntervalMs = if (force) 500L else KEYFRAME_REQUEST_MIN_MS
        if (now - lastKeyframeRequestMs < minIntervalMs) {
            return
        }
        lastKeyframeRequestMs = now
        onNeedKeyframe?.invoke()
    }



    private fun stopCodec() {
        val oldHandle = activeHandle
        activeHandle = null
        oldHandle?.retired = true
        stopRenderListenerLocked()
        stopDrainThread()
        while (inFlightConfigs.isNotEmpty()) {
            inFlightConfigs.removeFirst().unpin(parameterStore)
        }
        if (oldHandle != null) {
            // Strict order this -> outputLock; drain never holds outputLock while taking this.
            oldHandle.outputLock.withLock {
                try {
                    oldHandle.codec.stop()
                } catch (err: Exception) {
                    Log.w(TAG, "decoder stop failed", err)
                }
                try {
                    oldHandle.codec.release()
                } catch (err: Exception) {
                    Log.w(TAG, "decoder release failed", err)
                }
            }
        }
        codec = null
    }

    /**
     * Registers the async render callback on a dedicated thread when traced.
     *
     * Only created when tracing is enabled and an actual codec runs; torn
     * down on reset/stop. The callback timestamp is the callback-provided
     * nanoTime, and codec-stale callbacks are dropped by generation guard.
     * Caller must hold the decoder monitor.
     *
     * @param active Active codec to observe.
     */
    private fun ensureRenderListenerLocked(active: AvcCodecInput) {
        if (!TraceBridge.isEnabled() || traceSessionId == TRACE_UNKNOWN ||
            traceGeneration == TRACE_UNKNOWN
        ) {
            if (renderThread != null) {
                stopRenderListenerLocked()
            }
            return
        }
        if (renderThread != null && renderCodecGeneration == codecGeneration &&
            renderSessionId == traceSessionId && renderSessionGeneration == traceGeneration
        ) {
            return
        }
        stopRenderListenerLocked()
        val thread = HandlerThread("mirax-h264-render")
        thread.start()
        renderThread = thread
        renderCodecGeneration = codecGeneration
        renderSessionId = traceSessionId
        renderSessionGeneration = traceGeneration
        val capturedCodecGeneration = codecGeneration
        val capturedSessionId = traceSessionId
        val capturedGeneration = traceGeneration
        try {
            active.setOnFrameRenderedListener(
                MediaCodec.OnFrameRenderedListener { _, presentationTimeUs, nanoTime ->
                    onRenderCallback(
                        capturedSessionId,
                        capturedGeneration,
                        capturedCodecGeneration,
                        presentationTimeUs,
                        nanoTime,
                    )
                },
                Handler(thread.looper),
            )
        } catch (err: Exception) {
            Log.w(TAG, "render callback unavailable", err)
            stopRenderListenerLocked()
        }
    }

    /**
     * Handles one async surface-render callback.
     *
     * Codec-stale callbacks are dropped by generation guard; session
     * staleness is filtered by the bridge. Request (release with
     * render=true) and callback are distinct stages.
     *
     * @param sessionId Session captured at callback registration.
     * @param generation Session generation captured at registration.
     * @param callbackCodecGeneration Codec generation captured at registration.
     * @param presentationTimeUs Callback-provided PTS in microseconds.
     * @param nanoTime Callback-provided time in the `System.nanoTime` domain.
     */
    private fun onRenderCallback(
        sessionId: Long,
        generation: Long,
        callbackCodecGeneration: Long,
        presentationTimeUs: Long,
        nanoTime: Long,
    ) {
        val shouldRecord = synchronized(this) {
            codec != null && callbackCodecGeneration == codecGeneration &&
                callbackCodecGeneration == renderCodecGeneration &&
                sessionId == traceSessionId && generation == traceGeneration &&
                TraceBridge.isEnabled()
        }
        if (!shouldRecord) {
            return
        }
        // Some device codecs echo the frame PTS back through this callback's
        // nanoTime argument instead of a System.nanoTime reading (field evidence:
        // 4,091/4,091 rows had monoNanos == outputPtsUs * 1000). Recording that
        // value makes the trace's monotonic clock a PTS label and permanently
        // defeats presentation-interval measurement, so take our own reading at
        // callback arrival. The PTS keeps its own field, unchanged.
        TraceBridge.onSurfaceRendered(
            sessionId,
            generation,
            System.nanoTime(),
            TRACE_UNKNOWN,
            presentationTimeUs,
            callbackCodecGeneration,
        )
    }

    /** Tears down the render callback thread. Caller must hold the monitor. */
    private fun stopRenderListenerLocked() {
        renderCodecGeneration = TRACE_UNKNOWN
        renderSessionId = TRACE_UNKNOWN
        renderSessionGeneration = TRACE_UNKNOWN
        val thread = renderThread
        renderThread = null
        if (thread == null) {
            return
        }
        try {
            codec?.setOnFrameRenderedListener(null, null)
        } catch (err: Exception) {
            Log.w(TAG, "render listener detach failed", err)
        }
        try {
            thread.quitSafely()
        } catch (err: Exception) {
            Log.w(TAG, "render callback thread quit failed", err)
        }
    }

    /**
     * Emits one queued event with queue context. Debug-only numeric trace.
     *
     * @param unit Pending unit just queued.
     */
    private fun traceQueued(unit: PendingUnit) {
        if (!TraceBridge.isEnabled()) {
            return
        }
        val eventNanos = System.nanoTime()
        TraceBridge.onDecoderQueued(
            unit.traceSessionId,
            unit.traceGeneration,
            eventNanos,
            unit.pesSequence,
            pending.size,
            if (unit.enqueuedNanos == 0L) 0L else
                (eventNanos - unit.enqueuedNanos).coerceAtLeast(0L),
        )
    }

    /** Record a local startup milestone only for the currently armed session. */
    private fun traceMilestone(stage: TraceStage) {
        if (!TraceBridge.isEnabled() || traceSessionId == TRACE_UNKNOWN ||
            traceGeneration == TRACE_UNKNOWN
        ) return
        TraceBridge.onDecoderMilestone(
            traceSessionId,
            traceGeneration,
            System.nanoTime(),
            stage,
            pending.size,
        )
    }

    /**
     * Emits one explicit drop with its exact reason. Debug-only numeric trace.
     *
     * @param stage Stage where the drop was observed.
     * @param reason Exact drop reason, never NONE.
     * @param sessionId Owning session, or -1L when unknown.
     * @param generation Session generation, or -1L when unknown.
     * @param pesSequence PES assembly ordinal, or -1L when unknown.
     * @param monoNanos `System.nanoTime` taken at the event.
     */
    private fun traceDrop(
        stage: TraceStage,
        reason: TraceReason,
        sessionId: Long,
        generation: Long,
        pesSequence: Long,
        monoNanos: Long,
    ) {
        if (!TraceBridge.isEnabled()) {
            return
        }
        TraceBridge.onDrop(sessionId, generation, monoNanos, stage, reason, pesSequence)
    }

    /**
     * Emits one drop per queued item before a backlog clear. Caller holds
     * the monitor and clears the queue right after. Debug-only numeric trace.
     *
     * @param reason Either IDR_BACKLOG_CLEARED or HARD_BACKLOG_CLEARED.
     * @param monoNanos `System.nanoTime` taken at the clear event.
     */
    private fun traceClearLocked(reason: TraceReason, monoNanos: Long) {
        if (!TraceBridge.isEnabled()) {
            return
        }
        for (unit in pending) {
            TraceBridge.onDrop(
                unit.traceSessionId,
                unit.traceGeneration,
                monoNanos,
                TraceStage.DECODER_QUEUED,
                reason,
                unit.pesSequence,
            )
        }
    }

    /**
     * Emits one codec input attempt. Debug-only numeric trace.
     *
     * @param unit Pending unit attempted.
     * @param inputPtsUs Synthetic input PTS, used only on success.
     * @param queueDepth Pending depth observed at the attempt.
     * @param reason Exact reason, or NONE on success.
     * @param codecGeneration Codec generation of this attempt, same value passed to queueInput.
     */
    private fun traceInput(
        unit: PendingUnit,
        inputPtsUs: Long,
        queueDepth: Int,
        reason: TraceReason,
        codecGeneration: Long,
    ) {
        if (!TraceBridge.isEnabled()) {
            return
        }
        TraceBridge.onDecoderInput(
            unit.traceSessionId,
            unit.traceGeneration,
            System.nanoTime(),
            unit.pesSequence,
            if (reason == TraceReason.NONE) inputPtsUs else null,
            queueDepth,
            reason,
            unit.sourcePts90k,
            codecGeneration,
        )
    }

    /**
     * Emits one codec output dequeue with copied BufferInfo fields.
     *
     * Output PTS is synthetic and may repeat, so pesSequence stays unknown:
     * output never auto-pairs to a PES sample.
     *
     * @param output Dequeued output with copied fields.
     * @param generation Codec generation owning the output.
     */
    private fun traceOutput(output: DequeuedOutput, generation: Long = codecGeneration) {
        if (!TraceBridge.isEnabled()) {
            return
        }
        TraceBridge.onCodecOutput(
            traceSessionId,
            traceGeneration,
            output.dequeuedNanos,
            TRACE_UNKNOWN,
            output.ptsUs,
            output.flags,
            output.size,
            generation,
        )
    }

    /**
     * Emits one output release with render intent and explicit reason.
     *
     * Request (release) and callback (render) are distinct stages. Suppressed
     * renders distinguish burst catch-up from an invalid surface.
     *
     * @param output Dequeued output being released.
     * @param show Release render intent.
     * @param reason Exact decision reason captured at release.
     * @param generation Codec generation owning the output.
     */
    private fun traceRelease(output: DequeuedOutput, show: Boolean, reason: TraceReason, generation: Long = codecGeneration) {
        if (!TraceBridge.isEnabled()) {
            return
        }
        TraceBridge.onOutputReleased(
            traceSessionId,
            traceGeneration,
            System.nanoTime(),
            show,
            reason,
            TRACE_UNKNOWN,
            output.ptsUs,
            generation,
        )
    }



    companion object {
        private const val TAG = "MiraxH264"
        /** Sentinel for unknown trace identity; never armed, never changes behavior. */
        internal const val TRACE_UNKNOWN: Long = -1L
        /** Soft catch-up nudge (~200 ms at 60 fps) without freezing decode. */
        private const val SOFT_PENDING_FRAMES = 12



        /** Freeze for IDR when backlog is ~400 ms at 60 fps / ~800 ms at 30. */
        private const val HARD_PENDING_FRAMES = 24

        /** Log when two presents are this far apart (source RTP idle signal). */
        private const val PRESENT_HITCH_MS = 80L



        /** Minimum gap between wfd_idr_request SET_PARAMETERs. */
        private const val KEYFRAME_REQUEST_MIN_MS = 4_000L
        /**
         * Soft IDR nudge when RTP is backed up and output has been idle this long.
         * Must stay above typical sparse-desktop frame gaps (~250–500ms).
         */
        private const val OUTPUT_SOFT_STALL_MS = 1_500L
        // 1Hz source bursts idle ~1000ms; hard wedge gate only, never sparse park.
        private const val OUTPUT_HARD_STALL_MS = 1_500L
        /** In-flight AUs that count as a codec wedge (not sparse-park). */
        private const val OUTPUT_WEDGE_IN_FLIGHT = 6
        private const val DRAIN_SLEEP_MS = 2L
        /** Bounded blocking wait for drain dequeue; wakes immediately on frame. */
        private const val DEQUEUE_OUTPUT_TIMEOUT_US = 10_000L
        private const val STATS_INTERVAL_MS = 1_000L
        private const val TOUCH_LAG_LOG_INTERVAL_MS = 500L
        private const val SUBMIT_LAG_LOG_INTERVAL_MS = 500L
        /** Overlay rate smoothing; higher = snappier, lower = calmer. */
        private const val RATE_EMA_ALPHA = 0.2f
        /** Hold last non-zero overlay rate across brief gaps (not multi-second stalls). */
        private const val RATE_HOLD_MS = 1500L
    }
}

