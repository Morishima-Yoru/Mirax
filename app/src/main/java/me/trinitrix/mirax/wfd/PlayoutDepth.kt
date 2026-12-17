package me.trinitrix.mirax.wfd

import me.trinitrix.mirax.wfd.rtsp.RtcpReporter

/**
 * Derives the shared audio/video target depth from fresh committed RTCP reports.
 *
 * The controller feeds only successfully sent receiver reports and monotonic receive time.
 * Raw RTP arrivals, RTP gaps and uncommitted or stale reports never move the depth.
 * Depth advances 20 ms on poor loss or jitter (capped at 80 ms) and retreats 20 ms after
 * three consecutive clean complete intervals without a report gap (floored at 0 ms).
 */
internal class PlayoutDepthPacer {
    /** Target shared audio/video depth in nanoseconds, always a 0..80 ms 20 ms step. */
    var depthNanos: Long = 0L
        private set

    /** Target depth in milliseconds, always 0, 20, 40, 60 or 80. */
    val depthMs: Long
        get() = depthNanos / NANOS_PER_MS

    private var sourceEpoch = 0L
    private var reportOrdinal = 0L
    private var cleanReports = 0

    /** Discards state for source, route or PLAY replacement; both queues restart at depth 0. */
    fun reset() {
        depthNanos = 0L
        sourceEpoch = 0L
        reportOrdinal = 0L
        cleanReports = 0
    }

    /** Discards a clean streak after media damage or a skipped RTP gap without changing depth. */
    fun onMediaDiscontinuity() {
        cleanReports = 0
    }

    /**
     * Applies one committed receiver report.
     *
     * @param feedback Statistics committed by one successful RR send.
     * @param nowNanos Current monotonic time on the same clock as [feedback.snapshotTimeNanos].
     * @param expectedSourceEpoch Active source epoch, or null before any source is admitted.
     * @return True when the target depth changed.
     */
    fun onCommitted(
        feedback: RtcpReporter.Feedback,
        nowNanos: Long,
        expectedSourceEpoch: Long? = null,
    ): Boolean {
        val activeEpoch = expectedSourceEpoch ?: feedback.sourceEpoch
        if (activeEpoch <= 0L || feedback.sourceEpoch != activeEpoch) return false
        if (feedback.sourceEpoch == sourceEpoch && feedback.reportOrdinal <= reportOrdinal) return false
        val age = nowNanos - feedback.snapshotTimeNanos
        // Freshness is checked before consuming the ordinal or moving either PES depth.
        if (age !in 0L..MAX_FEEDBACK_AGE_NANOS) return false
        val before = depthNanos
        if (feedback.sourceEpoch != sourceEpoch) {
            depthNanos = 0L
            sourceEpoch = feedback.sourceEpoch
            reportOrdinal = 0L
            cleanReports = 0
        }
        if (feedback.reportOrdinal != reportOrdinal + 1) cleanReports = 0
        reportOrdinal = feedback.reportOrdinal
        when {
            !feedback.hasCompleteInterval -> cleanReports = 0
            feedback.fractionLost >= POOR_LOSS || feedback.jitter90kHz >= POOR_JITTER_TICKS -> {
                depthNanos = (depthNanos + DEPTH_STEP_NANOS).coerceAtMost(MAX_DEPTH_NANOS)
                cleanReports = 0
            }
            feedback.fractionLost <= CLEAN_LOSS && feedback.jitter90kHz <= CLEAN_JITTER_TICKS -> {
                if (++cleanReports == CLEAN_INTERVALS) {
                    depthNanos = (depthNanos - DEPTH_STEP_NANOS).coerceAtLeast(0L)
                    cleanReports = 0
                }
            }
            else -> cleanReports = 0
        }
        return depthNanos != before
    }

    companion object {
        private const val NANOS_PER_MS = 1_000_000L
        private const val DEPTH_STEP_NANOS = 20_000_000L
        private const val MAX_DEPTH_NANOS = 80_000_000L
        private const val MAX_FEEDBACK_AGE_NANOS = 1_000_000_000L
        private const val POOR_LOSS = 13
        private const val POOR_JITTER_TICKS = 1_800u
        private const val CLEAN_LOSS = 2
        private const val CLEAN_JITTER_TICKS = 720u
        private const val CLEAN_INTERVALS = 3
    }
}
