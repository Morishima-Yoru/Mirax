package me.trinitrix.mirax.wfd.trace

/**
 * Release variant no-op trace hook.
 *
 * Every method is a no-op. No event model, recorder, storage, IO, export,
 * host path, receiver, or UI is referenced here. Main call sites use only
 * primitive numeric arguments plus [TraceStage]/[TraceReason]. Signatures
 * mirror the debug variant one-to-one, except the debug-only
 * test snapshot which has no release model to return.
 */
object TraceBridge {
    /**
     * No-op arm; release never records. EXPLICIT ONLY in debug; services must
     * never arm unconditionally on connection.
     *
     * @param sessionId Ignored session id.
     * @return Always -1 (no session); release ignores every record.
     */
    @JvmStatic
    fun arm(sessionId: Long): Long {
        return -1L
    }

    /** Release never starts a numeric export. */
    @JvmStatic
    fun beginExport(sessionId: Long, generation: Long, token: String): Boolean = false

    /**
     * No-op conditional end; release never records.
     *
     * @param sessionId Ignored session id.
     * @param generation Ignored generation.
     * @return Always false; release has no active session to end.
     */
    @JvmStatic
    fun endSession(sessionId: Long, generation: Long): Boolean {
        return false
    }

    /**
     * Release tracing is never enabled.
     *
     * @return Always false.
     */
    @JvmStatic
    fun isEnabled(): Boolean {
        return false
    }

    /**
     * No-op receiver-local milestone; release never stores a trace.
     *
     * @param sessionId Ignored.
     * @param generation Ignored.
     * @param monoNanos Ignored.
     * @param stage Ignored.
     * @param queueDepth Ignored.
     */
    @JvmStatic
    fun onDecoderMilestone(
        sessionId: Long,
        generation: Long,
        monoNanos: Long,
        stage: TraceStage,
        queueDepth: Int,
    ) {
    }

    /**
     * No-op packet record.
     *
     * @param sessionId Ignored.
     * @param generation Ignored.
     * @param monoNanos Ignored.
     * @param rtpSequence Ignored.
     * @param rtpTimestamp Ignored.
     * @param packetBytes Ignored.
     */
    @JvmStatic
    @JvmOverloads
    fun onPacketReceived(
        sessionId: Long,
        generation: Long,
        monoNanos: Long,
        rtpSequence: Int,
        rtpTimestamp: Long = -1L,
        packetBytes: Int = 0,
    ) {
    }

    /**
     * No-op PES record.
     *
     * @param sessionId Ignored.
     * @param generation Ignored.
     * @param monoNanos Ignored.
     * @param pesSequence Ignored.
     * @param sourcePts90k Ignored.
     * @param firstRtpSequence Ignored.
     * @param lastRtpSequence Ignored.
     * @param healthFlags Ignored.
     */
    @JvmStatic
    @JvmOverloads
    fun onPesAssembled(
        sessionId: Long,
        generation: Long,
        monoNanos: Long,
        pesSequence: Long,
        sourcePts90k: Long? = null,
        firstRtpSequence: Int = -1,
        lastRtpSequence: Int = -1,
        healthFlags: Int = 0,
    ) {
    }

    /**
     * No-op decoder queue record.
     *
     * @param sessionId Ignored.
     * @param generation Ignored.
     * @param monoNanos Ignored.
     * @param pesSequence Ignored.
     * @param queueDepth Ignored.
     * @param queueAgeNanos Ignored.
     */
    @JvmStatic
    @JvmOverloads
    fun onDecoderQueued(
        sessionId: Long,
        generation: Long,
        monoNanos: Long,
        pesSequence: Long,
        queueDepth: Int = 0,
        queueAgeNanos: Long = 0L,
    ) {
    }

    /**
     * No-op codec input record.
     *
     * @param sessionId Ignored.
     * @param generation Ignored.
     * @param monoNanos Ignored.
     * @param pesSequence Ignored.
     * @param inputPtsUs Ignored.
     * @param queueDepth Ignored.
     * @param reason Ignored.
     * @param sourcePts90k Ignored.
     * @param codecGeneration Ignored.
     */
    @JvmStatic
    @JvmOverloads
    fun onDecoderInput(
        sessionId: Long,
        generation: Long,
        monoNanos: Long,
        pesSequence: Long,
        inputPtsUs: Long? = null,
        queueDepth: Int = 0,
        reason: TraceReason = TraceReason.NONE,
        sourcePts90k: Long? = null,
        codecGeneration: Long = -1L,
    ) {
    }

    /**
     * No-op codec output record.
     *
     * @param sessionId Ignored.
     * @param generation Ignored.
     * @param monoNanos Ignored.
     * @param pesSequence Ignored.
     * @param outputPtsUs Ignored.
     * @param bufferFlags Ignored.
     * @param bufferSize Ignored.
     * @param codecGeneration Ignored.
     * @param reason Ignored.
     */
    @JvmStatic
    @JvmOverloads
    fun onCodecOutput(
        sessionId: Long,
        generation: Long,
        monoNanos: Long,
        pesSequence: Long = -1L,
        outputPtsUs: Long? = null,
        bufferFlags: Int = 0,
        bufferSize: Int = 0,
        codecGeneration: Long = -1L,
        reason: TraceReason = TraceReason.NONE,
    ) {
    }

    /**
     * No-op output release record.
     *
     * @param sessionId Ignored.
     * @param generation Ignored.
     * @param monoNanos Ignored.
     * @param renderRequested Ignored.
     * @param reason Ignored.
     * @param pesSequence Ignored.
     * @param outputPtsUs Ignored.
     * @param codecGeneration Ignored.
     */
    @JvmStatic
    @JvmOverloads
    fun onOutputReleased(
        sessionId: Long,
        generation: Long,
        monoNanos: Long,
        renderRequested: Boolean,
        reason: TraceReason,
        pesSequence: Long = -1L,
        outputPtsUs: Long? = null,
        codecGeneration: Long = -1L,
    ) {
    }

    /**
     * No-op render callback record.
     *
     * @param sessionId Ignored.
     * @param generation Ignored.
     * @param callbackNanos Ignored.
     * @param pesSequence Ignored.
     * @param outputPtsUs Ignored.
     * @param codecGeneration Ignored.
     */
    @JvmStatic
    @JvmOverloads
    fun onSurfaceRendered(
        sessionId: Long,
        generation: Long,
        callbackNanos: Long,
        pesSequence: Long = -1L,
        outputPtsUs: Long? = null,
        codecGeneration: Long = -1L,
    ) {
    }

    /**
     * No-op drop record.
     *
     * @param sessionId Ignored.
     * @param generation Ignored.
     * @param monoNanos Ignored.
     * @param stage Ignored.
     * @param reason Ignored.
     * @param pesSequence Ignored.
     */
    @JvmStatic
    @JvmOverloads
    fun onDrop(
        sessionId: Long,
        generation: Long,
        monoNanos: Long,
        stage: TraceStage,
        reason: TraceReason,
        pesSequence: Long = -1L,
    ) {
    }
}
