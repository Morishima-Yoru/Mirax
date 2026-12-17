package me.trinitrix.mirax.wfd

/** Explains unavailable observations without invalidating independent PCM accounting. */
internal enum class AudioObservationReason {
    NOT_MEASURED, UNSUPPORTED, TIMESTAMP_UNAVAILABLE, OBSERVATION_FAILED,
    WARMUP, ROUTE_UNKNOWN, ROUTE_CHANGED, SOURCE_CHANGED, SOURCE_PTS_MISSING,
    SOURCE_DISCONTINUITY, TIMEBASE_UNSUPPORTED, RESET, RESET_OR_WRAP_AMBIGUOUS,
    POSITION_OUT_OF_RANGE, POSITION_NOT_COMPARABLE, BACKWARD_TIME, NOT_ADVANCING,
    UNSTABLE, INDEPENDENT_CLOCK_ORIGINS, NO_AV_MARKER, OUTSIDE_AV_WINDOW,
}

/** Identifies the receiver timebase of an output observation. */
internal enum class PcmTimebase { MONOTONIC, UNKNOWN }

/** One optional native observation; it never implies acoustic presentation. */
internal sealed interface PcmClockObservation {
    /** No valid position/time pair was supplied. */
    data class Unavailable(val reason: AudioObservationReason) : PcmClockObservation

    /**
     * Estimated presented OR committed frame position paired with receiver time.
     *
     * @param wrapCount explicit position relation when independently known; Android supplies null.
     * @param reset producer-confirmed reset; a low32 decrease alone does not prove a wrap.
     * @param stable false when the producer explicitly reports an unstable observation.
     */
    data class Sample(
        val framePosition32: Long,
        val nanoTime: Long,
        val route: String?,
        val timebase: PcmTimebase = PcmTimebase.MONOTONIC,
        val wrapCount: Long? = null,
        val reset: Boolean = false,
        val stable: Boolean = true,
        val acceptedFrameOrigin: Long = 0,
        val underrunCount: Int? = null,
    ) : PcmClockObservation
}

/** Deltas matched at write-return boundaries, not source-to-ear latency or A/V drift. */
internal data class AudioSourceReceiptRelation(
    val sourceDelta90k: Double,
    val receiverDeltaNanos: Long,
    val acceptedFrameDelta: Long,
)

/** Cached observation from the single physical writer; snapshot reads do no native I/O. */
internal data class AudioClockDiagnostic(
    val reason: AudioObservationReason? = AudioObservationReason.NOT_MEASURED,
    val route: String? = null,
    val observedAtNanos: Long? = null,
    val timebase: PcmTimebase? = null,
    val estimatedPresentedOrCommittedFrames: Long? = null,
    val acceptedNotYetTimestampedFrames: Long? = null,
    val outputFramesPerSecond: Double? = null,
    val timestampNanos: Long? = null,
    val acceptedFramesAtObservation: Long? = null,
    val acceptedNotYetTimestampedNanos: Long? = null,
    /** Unavailable cumulative position/backlog mapping, independent of local rate recovery. */
    val positionReason: AudioObservationReason? = reason,
    /** Native AudioTrack underrun count at observation time, or null when unreported. */
    val underrunCount: Int? = null,
)

/** Bounded current-session diagnostics, with queue, inflight and accepted PCM kept distinct. */
internal data class AudioDiagnosticSnapshot(
    val sessionId: Long,
    val outputEpoch: Long?,
    val source: String? = null,
    val muted: Boolean = false,
    val queuedBlocks: Int? = null,
    val queuedContentNanos: Long? = null,
    val oldestQueuedAgeNanos: Long? = null,
    val inFlightBytes: Int? = null,
    val acceptedFrames: Long? = null,
    val acceptedDurationNanos: Long? = null,
    val lastWriteNanos: Long? = null,
    val totalWriteNanos: Long? = null,
    val accountingReason: AudioObservationReason? = AudioObservationReason.NOT_MEASURED,
    val sourcePts90k: Long? = null,
    val sourceReceiptRelation: AudioSourceReceiptRelation? = null,
    val sourceRelationReason: AudioObservationReason? = AudioObservationReason.SOURCE_PTS_MISSING,
    val clock: AudioClockDiagnostic = AudioClockDiagnostic(),
    val sourceOffsetReason: AudioObservationReason = AudioObservationReason.INDEPENDENT_CLOCK_ORIGINS,
    val avDriftReason: AudioObservationReason? = AudioObservationReason.NO_AV_MARKER,
)

/** One real queued/inflight block; split offsets remain relative to the original PES PTS. */
internal data class AudioBlock(
    val pcm: ByteArray,
    val enqueuedAtNanos: Long,
    val sourcePts90k: Long?,
    val sourceFrameOffset: Int,
    val source: String?,
    val playoutEpoch: Long? = null,
) {
    val sourceTicks8: Long? get() = sourcePts90k?.let { it * 8 + sourceFrameOffset * PresentationClock.PCM_FRAME_TICKS8 }
}

/** Accounting owned by one Session, accessed only under that Session's queue lock. */
internal class AudioDiagnosticState(private val sessionId: Long) {
    private var outputEpoch: Long? = null
    var inFlightBytes = 0
    var revision = 0L
        private set
    private var source: String? = null
    private var sourcePts90k: Long? = null
    var acceptedFrames = 0L
        private set
    private var lastWriteNanos: Long = -1L
    private var totalWriteNanos: Long = 0L
    private var totalWriteNanosValid = true
    private var receipt: Receipt? = null
    private var sourceRelation: AudioSourceReceiptRelation? = null
    private var sourceReason: AudioObservationReason? = AudioObservationReason.SOURCE_PTS_MISSING
    var clock = AudioClockDiagnostic()
        private set
    private var previousClock: ClockPoint? = null
    private var positionMappingReason: AudioObservationReason? = null
    private var lastObservationAt: Long? = null
    private var muted = false
    private var underrunCount: Int? = null

    /** Records the physical output only after initialization has returned to its owner. */
    fun outputInitialized() {
        outputEpoch = sessionId
    }

    /** Records the latest requested mute state; native volume application stays on the writer. */
    fun setMuted(value: Boolean) {
        muted = value
    }

    private data class Receipt(var endTicks: Double, var acceptedFrames: Long, var nanoTime: Long)
    private data class ClockPoint(val sample: PcmClockObservation.Sample, val absolutePosition: Long, val localPosition: Long)

    /** Invalidates dependent relations before a new source can be observed. */
    fun enqueued(pts: Long?, nextSource: String?) {
        if (source != nextSource) {
            source = nextSource
            revision++
            clearReceipt(AudioObservationReason.SOURCE_CHANGED)
            previousClock = null
            clock = AudioClockDiagnostic(reason = AudioObservationReason.SOURCE_CHANGED)
        } else if (pts == null) {
            clearReceipt(AudioObservationReason.SOURCE_PTS_MISSING)
        }
        sourcePts90k = pts
    }

    /** A drop breaks source continuity but does not alter actual accepted output frames. */
    fun dropped() = clearReceipt(AudioObservationReason.SOURCE_DISCONTINUITY)

    /** Counts exactly one validated write result and its independent elapsed call time. */
    fun written(block: AudioBlock, endOffset: Int, written: Int, startedAt: Long, returnedAt: Long) {
        acceptedFrames += written / 4
        inFlightBytes = block.pcm.size - endOffset
        val elapsed = returnedAt - startedAt
        lastWriteNanos = elapsed
        if (elapsed < 0) {
            totalWriteNanosValid = false
        } else if (totalWriteNanosValid) {
            totalWriteNanos += elapsed
        }
        if (written == 0 || endOffset != block.pcm.size || block.source != source) return
        val pts = block.sourcePts90k ?: run {
            clearReceipt(AudioObservationReason.SOURCE_PTS_MISSING)
            return
        }
        val startTicks = pts + block.sourceFrameOffset * (90_000.0 / 48_000)
        val endTicks = startTicks + block.pcm.size / 4 * (90_000.0 / 48_000)
        val old = receipt
        sourceRelation = null
        sourceReason = AudioObservationReason.WARMUP
        if (old != null) {
            val elapsedReceipt = returnedAt - old.nanoTime
            if (startTicks != old.endTicks) {
                sourceReason = AudioObservationReason.SOURCE_DISCONTINUITY
            } else if (elapsedReceipt <= 0) {
                sourceReason = if (elapsedReceipt < 0) AudioObservationReason.BACKWARD_TIME else AudioObservationReason.NOT_ADVANCING
            } else {
                sourceRelation = AudioSourceReceiptRelation(endTicks - old.endTicks, elapsedReceipt, acceptedFrames - old.acceptedFrames)
                sourceReason = null
            }
            old.endTicks = endTicks
            old.acceptedFrames = acceptedFrames
            old.nanoTime = returnedAt
        } else {
            receipt = Receipt(endTicks, acceptedFrames, returnedAt)
        }
    }

    /** @return a revision ticket at most once per documented 10s interval, including warmup. */
    fun prepareObservation(now: Long): Long? {
        val previous = lastObservationAt
        if (previous != null) {
            val elapsed = now - previous
            if (elapsed < 0) {
                previousClock = null
                clock = AudioClockDiagnostic(reason = AudioObservationReason.BACKWARD_TIME)
                lastObservationAt = now
                return null
            }
            if (elapsed < 10_000_000_000L) return null
        }
        lastObservationAt = now
        return revision
    }
    /** Validates a native pair without guessing a wrap, clock origin or latency tolerance. */
    fun observed(observation: PcmClockObservation, now: Long) {
        if (observation is PcmClockObservation.Unavailable) {
            invalidateClock(observation.reason, now)
            return
        }
        val sample = observation as PcmClockObservation.Sample
        sample.underrunCount?.let { underrunCount = it }
        val previous = previousClock
        val invalid = when {
            sample.timebase != PcmTimebase.MONOTONIC -> AudioObservationReason.TIMEBASE_UNSUPPORTED
            sample.route == null -> AudioObservationReason.ROUTE_UNKNOWN
            sample.reset -> AudioObservationReason.RESET
            !sample.stable -> AudioObservationReason.UNSTABLE
            sample.framePosition32 !in 0..0xFFFF_FFFFL -> AudioObservationReason.POSITION_OUT_OF_RANGE
            sample.acceptedFrameOrigin < 0 -> AudioObservationReason.POSITION_NOT_COMPARABLE
            previous != null && previous.sample.route != sample.route -> AudioObservationReason.ROUTE_CHANGED
            previous != null && previous.sample.acceptedFrameOrigin != sample.acceptedFrameOrigin -> AudioObservationReason.RESET
            previous != null && sample.nanoTime - previous.sample.nanoTime < 0 -> AudioObservationReason.BACKWARD_TIME
            previous != null && sample.nanoTime == previous.sample.nanoTime -> AudioObservationReason.NOT_ADVANCING
            previous != null && ((sample.wrapCount == null) != (previous.sample.wrapCount == null)) -> AudioObservationReason.RESET_OR_WRAP_AMBIGUOUS
            previous != null && sample.wrapCount == null && sample.framePosition32 < previous.sample.framePosition32 -> AudioObservationReason.RESET_OR_WRAP_AMBIGUOUS
            else -> null
        }
        if (invalid != null) {
            invalidateClock(invalid, now, sample)
            return
        }
        val wraps = sample.wrapCount
        if (wraps != null && (wraps < 0 || wraps > (Long.MAX_VALUE - sample.framePosition32) / 0x1_0000_0000L)) {
            invalidateClock(AudioObservationReason.POSITION_OUT_OF_RANGE, now, sample)
            return
        }
        val absolute = if (wraps != null) wraps * 0x1_0000_0000L + sample.framePosition32 else sample.framePosition32
        val comparable = positionMappingReason == null || wraps != null
        if (comparable && (absolute < sample.acceptedFrameOrigin || absolute - sample.acceptedFrameOrigin > acceptedFrames)) {
            invalidateClock(AudioObservationReason.POSITION_NOT_COMPARABLE, now, sample)
            return
        }
        val localPosition = absolute - sample.acceptedFrameOrigin
        if (previous != null && localPosition <= previous.localPosition) {
            invalidateClock(
                if (localPosition < previous.localPosition) AudioObservationReason.RESET else AudioObservationReason.NOT_ADVANCING,
                now, sample,
            )
            return
        }
        previousClock = ClockPoint(sample, absolute, localPosition)
        if (wraps != null) positionMappingReason = null
        val positionKnown = previous != null && positionMappingReason == null
        val rate = previous?.let { (localPosition - it.localPosition) * 1_000_000_000.0 / (sample.nanoTime - it.sample.nanoTime) }
        clock = AudioClockDiagnostic(
            reason = if (previous == null) AudioObservationReason.WARMUP else null,
            route = sample.route,
            observedAtNanos = now,
            timebase = sample.timebase,
            estimatedPresentedOrCommittedFrames = localPosition.takeIf { positionKnown },
            acceptedNotYetTimestampedFrames = (acceptedFrames - localPosition).takeIf { positionKnown },
            outputFramesPerSecond = rate,
            timestampNanos = sample.nanoTime,
            acceptedFramesAtObservation = acceptedFrames,
            acceptedNotYetTimestampedNanos = (acceptedFrames - localPosition).takeIf { positionKnown }?.let(::framesToNanos),
            positionReason = positionMappingReason ?: AudioObservationReason.WARMUP.takeIf { previous == null },
            underrunCount = underrunCount,
        )
    }

    /** Reads the actual bounded queue; retains no second copy of blocks or PCM history. */
    fun snapshot(queue: java.util.ArrayDeque<AudioBlock>, now: Long): AudioDiagnosticSnapshot {
        val age = queue.peekFirst()?.let { (now - it.enqueuedAtNanos).takeIf { elapsed -> elapsed >= 0 } }
        return AudioDiagnosticSnapshot(
            sessionId = sessionId,
            outputEpoch = outputEpoch,
            source = source,
            muted = muted,
            queuedBlocks = queue.size,
            queuedContentNanos = framesToNanos(queue.sumOf { it.pcm.size.toLong() / 4 }),
            oldestQueuedAgeNanos = age,
            inFlightBytes = inFlightBytes,
            acceptedFrames = acceptedFrames,
            acceptedDurationNanos = framesToNanos(acceptedFrames),
            lastWriteNanos = lastWriteNanos.takeIf { it >= 0 },
            totalWriteNanos = totalWriteNanos.takeIf { totalWriteNanosValid },
            accountingReason = if (queue.isNotEmpty() && age == null) AudioObservationReason.BACKWARD_TIME else null,
            sourcePts90k = sourcePts90k,
            sourceReceiptRelation = sourceRelation,
            sourceRelationReason = sourceReason,
            clock = clock,
        )
    }
    private fun clearReceipt(reason: AudioObservationReason) {
        receipt = null
        sourceRelation = null
        sourceReason = reason
    }

    private fun invalidateClock(reason: AudioObservationReason, now: Long, sample: PcmClockObservation.Sample? = null) {
        // Local rate warmup cannot restore a lost cumulative accepted-position anchor.
        if (sample?.reset == true) {
            positionMappingReason = AudioObservationReason.RESET
        } else if (reason == AudioObservationReason.RESET || reason == AudioObservationReason.RESET_OR_WRAP_AMBIGUOUS) {
            positionMappingReason = reason
        }
        previousClock = null
        clock = AudioClockDiagnostic(
            reason = reason,
            route = sample?.route,
            observedAtNanos = now,
            timebase = sample?.timebase,
            timestampNanos = sample?.nanoTime,
            acceptedFramesAtObservation = acceptedFrames,
            positionReason = positionMappingReason ?: reason,
            underrunCount = underrunCount,
        )
    }

    /** Avoids overflowing the intermediate multiplication for long-running sessions. */
    private fun framesToNanos(frames: Long): Long =
        frames / 48_000 * 1_000_000_000 + frames % 48_000 * 1_000_000_000 / 48_000
}
