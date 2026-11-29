package me.trinitrix.mirax.wfd.trace

/**
 * Single numeric-only receiver trace event.
 *
 * Nominal identity only: session/codec generations plus a PES assembly
 * ordinal, stage, reason, and a [monoNanos] timestamp in the `System.nanoTime`
 * domain. No packets, addresses, strings, or wall-clock readings are stored
 * here.
 *
 * One demux PES sample is NOT a verified H264 access unit and NOT a
 * displayed frame: [pesSequence] is a PES assembly ordinal only, until an
 * H264 AU split is verified.
 *
 * Repeated [outputPtsUs] values are preserved as-is. Duplicate PTS values do
 * NOT correlate frames by themselves; correlation needs an independent
 * session/generation/PES identity join.
 *
 * Session [generation] and [codecGeneration] differ: the session generation
 * filters session re-arm staleness, while the codec generation is metadata
 * the decoder integrator compares to reject codec-stale callbacks. The
 * bridge itself never filters on [codecGeneration].
 *
 * @param sessionId Owning session, assigned at enable/reset time.
 * @param generation Session generation; bumped on every session reset.
 * @param stage Where in the receiver pipeline the event was observed.
 * @param reason Exact drop reason, or [TraceReason.NONE] for normal events.
 * @param monoNanos `System.nanoTime` reading taken by the caller. Origin is
 * arbitrary and values may be negative per Java docs; only differences
 * between readings are meaningful.
 * @param pesSequence PES assembly ordinal, or [UNKNOWN] before PES assembly.
 * @param rtpSequence RTP sequence number, or [UNKNOWN_RTP] when not known.
 * @param outputPtsUs Codec output PTS in microseconds, when known.
 * @param queueDepth Decoder input queue depth observed at record time.
 * @param rtpTimestamp RTP timestamp (32-bit), or [UNKNOWN] when not known.
 * @param packetBytes Datagram payload bytes observed, 0 when unknown.
 * @param sourcePts90k PES source PTS in 90 kHz ticks, null when unknown.
 * @param firstRtpSequence First RTP sequence of the PES, or [UNKNOWN_RTP].
 * @param lastRtpSequence Last RTP sequence of the PES, or [UNKNOWN_RTP].
 * @param queueAgeNanos Pending queue age in nanoseconds, 0 when not applicable.
 * @param inputPtsUs Codec input snapshot PTS in microseconds, null when unknown.
 * @param codecGeneration Codec generation captured by the caller, or [UNKNOWN].
 * @param bufferFlags Copied codec BufferInfo flags at dequeue, 0 when unknown.
 * @param bufferSize Copied codec BufferInfo size at dequeue, 0 when unknown.
 * @param renderRequested Release intent observed at [TraceStage.OUTPUT_RELEASED].
 * @param pesHealthFlags Advisory PES health bitmask from [TracePesHealth]; 0
 * when healthy. Never a drop: submitted bytes keep [TraceReason.NONE].
 */
data class TraceEvent(
    val sessionId: Long,
    val generation: Long,
    val stage: TraceStage,
    val reason: TraceReason,
    val monoNanos: Long,
    val pesSequence: Long = UNKNOWN,
    val rtpSequence: Int = UNKNOWN_RTP,
    val outputPtsUs: Long? = null,
    val queueDepth: Int = 0,
    val rtpTimestamp: Long = UNKNOWN,
    val packetBytes: Int = 0,
    val sourcePts90k: Long? = null,
    val firstRtpSequence: Int = UNKNOWN_RTP,
    val lastRtpSequence: Int = UNKNOWN_RTP,
    val queueAgeNanos: Long = 0L,
    val inputPtsUs: Long? = null,
    val codecGeneration: Long = UNKNOWN,
    val bufferFlags: Int = 0,
    val bufferSize: Int = 0,
    val renderRequested: Boolean = false,
    val pesHealthFlags: Int = 0,
) {
    companion object {
        /** Sentinel for "PES sequence / codec generation not known". */
        const val UNKNOWN: Long = -1L

        /** Sentinel for "RTP sequence not known". */
        const val UNKNOWN_RTP: Int = -1

        /** Maximum valid RTP sequence number (16-bit). */
        const val MAX_RTP_SEQUENCE: Int = 65535

        /** Maximum valid RTP timestamp (32-bit unsigned). */
        const val MAX_RTP_TIMESTAMP: Long = 4294967295L

        /**
         * Returns true when every numeric field is in range.
         *
         * `System.nanoTime` has an arbitrary origin and may be negative, so
         * [TraceEvent.monoNanos] accepts any `Long` value.
         *
         * @return true for a recordable event.
         */
        fun isValid(event: TraceEvent): Boolean {
            if (event.sessionId < 0 || event.generation < 0) {
                return false
            }
            if (event.pesSequence < UNKNOWN) {
                return false
            }
            if (event.rtpSequence < UNKNOWN_RTP || event.rtpSequence > MAX_RTP_SEQUENCE) {
                return false
            }
            val pts = event.outputPtsUs
            if (pts != null && pts < 0) {
                return false
            }
            if (event.queueDepth < 0) {
                return false
            }
            if (event.rtpTimestamp != UNKNOWN &&
                (event.rtpTimestamp < 0 || event.rtpTimestamp > MAX_RTP_TIMESTAMP)
            ) {
                return false
            }
            if (event.packetBytes < 0) {
                return false
            }
            val sourcePts = event.sourcePts90k
            if (sourcePts != null && sourcePts < 0) {
                return false
            }
            if (event.firstRtpSequence < UNKNOWN_RTP || event.firstRtpSequence > MAX_RTP_SEQUENCE) {
                return false
            }
            if (event.lastRtpSequence < UNKNOWN_RTP || event.lastRtpSequence > MAX_RTP_SEQUENCE) {
                return false
            }
            if (event.queueAgeNanos < 0) {
                return false
            }
            val inputPts = event.inputPtsUs
            if (inputPts != null && inputPts < 0) {
                return false
            }
            if (event.codecGeneration < UNKNOWN) {
                return false
            }
            if (event.bufferFlags < 0) {
                return false
            }
            if (event.bufferSize < 0) {
                return false
            }
            if (event.pesHealthFlags < 0 || event.pesHealthFlags > 15) {
                return false
            }
            return true
        }
    }
}
