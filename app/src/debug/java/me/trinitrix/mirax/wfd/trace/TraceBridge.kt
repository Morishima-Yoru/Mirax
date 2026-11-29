package me.trinitrix.mirax.wfd.trace

/**
 * Debug-only variant-owned trace hook.
 *
 * Disabled by default. [arm] is EXPLICIT ONLY: it starts one session and
 * clears prior events. Services must never call [arm] unconditionally on
 * connection; arming is a one-session developer opt-in, never automatic on
 * WFD connect. [endSession] ends the session only for the matching
 * session/generation pair, so a stale worker cannot disable a newer session.
 * Only one session is
 * armed at a time: arming a new session clears the previous buffer and bumps
 * the session generation, and stale session/generation events are ignored by
 * the underlying recorder. No file IO, export, host path, receiver, or UI is
 * involved.
 *
 * A demux PES sample is NOT a verified H264 access unit and NOT a displayed
 * frame: [onPesAssembled] stores only a PES assembly ordinal. Repeated codec
 * PTS values are preserved as-is and never auto-paired to a PES sample;
 * correlation needs an independent session/generation/PES identity join.
 *
 * Session generation and codec generation differ. [onCodecOutput],
 * [onOutputReleased], and [onSurfaceRendered] carry an optional
 * `codecGeneration` as metadata only: the bridge never rejects codec-stale
 * callbacks itself. The decoder integrator must capture the codec generation
 * at registration and compare it before interpreting those events.
 *
 * Bounded buffer: [DEFAULT_CAPACITY] events. Once
 * `snapshotForTests().droppedCount > 0` the run has overflowed and is an
 * incomplete sample, never a complete full-run capture. Sustained RTP
 * overflows any RAM-only ring within seconds; complete full-run capture needs
 * a streaming export that is not built here.
 */
object TraceBridge {
    /**
     * Default ring capacity for the debug session buffer.
     *
     * Raised within the tested recorder bound, but sustained RTP still
     * overflows it within seconds; see class KDoc for overflow semantics.
     */
    const val DEFAULT_CAPACITY: Int = 16384

    internal val recorder: ReceiverTraceRecorder =
        ReceiverTraceRecorder.create(DEFAULT_CAPACITY)

    /**
     * Arms tracing for one session, clearing prior events. EXPLICIT ONLY.
     *
     * Services must never call this unconditionally on connection; it is a
     * one-session developer opt-in. Only one session is armed at a time;
     * arming clears any previous session buffer. Callers capture the returned
     * session generation and pass it back on every record so stale session
     * callbacks are ignored after re-arm.
     *
     * @param sessionId Session owning subsequent records; must be >= 0.
     * @return Session generation assigned to this arm; pass back on every record.
     */
    @JvmStatic
    fun arm(sessionId: Long): Long {
        return recorder.enable(sessionId)
    }

    /** Starts authenticated export only on explicit owner-scoped opt-in. */
    @JvmStatic
    fun beginExport(sessionId: Long, generation: Long, token: String): Boolean =
        TraceExport.begin(sessionId, generation, token)

    /**
     * Ends the session only when it still owns the active session.
     *
     * A stale worker finishing after a newer [arm] must pass its own
     * session/generation here; mismatched pairs return false and leave the
     * newer session active instead of blindly disabling it.
     *
     * @param sessionId Session claiming ownership.
     * @param generation Session generation claimed by the caller.
     * @return True when the matching active session was ended.
     */
    @JvmStatic
    fun endSession(sessionId: Long, generation: Long): Boolean {
        val ended = recorder.disableIfOwned(sessionId, generation)
        if (ended) TraceExport.ended(sessionId, generation)
        return ended
    }

    /**
     * Returns true while armed and the owning [endSession] was not called.
     *
     * @return Current opt-in state.
     */
    @JvmStatic
    fun isEnabled(): Boolean {
        return recorder.isEnabled()
    }

    /**
     * Records one receiver-local surface or codec startup milestone.
     *
     * The stage never represents decoded or displayed pixels; an early
     * surface attachment may predate the traced session and be absent.
     *
     * @param sessionId Owning session.
     * @param generation Session generation held by the decoder.
     * @param monoNanos `System.nanoTime` reading at the milestone.
     * @param stage One of SURFACE_READY, CODEC_STARTING, or CODEC_STARTED.
     * @param queueDepth Pending decoder input count at the milestone.
     */
    @JvmStatic
    fun onDecoderMilestone(
        sessionId: Long,
        generation: Long,
        monoNanos: Long,
        stage: TraceStage,
        queueDepth: Int,
    ) {
        require(stage == TraceStage.SURFACE_READY ||
            stage == TraceStage.CODEC_STARTING ||
            stage == TraceStage.CODEC_STARTED)
        if (!recorder.isEnabled()) return
        recorder.record(
            TraceEvent(
                sessionId = sessionId,
                generation = generation,
                stage = stage,
                reason = TraceReason.NONE,
                monoNanos = monoNanos,
                queueDepth = queueDepth,
            ),
        )
    }

    /**
     * Returns an immutable oldest-first snapshot for tests only.
     *
     * A `droppedCount > 0` means the run overflowed and is incomplete.
     *
     * @return Copy of buffered events plus drop/capacity metadata.
     */
    @JvmStatic
    fun snapshotForTests(): TraceSnapshot {
        return recorder.snapshot()
    }

    /**
     * Records a received datagram with RTP identity.
     *
     * @param sessionId Owning session.
     * @param generation Session generation held by the caller.
     * @param monoNanos `System.nanoTime` reading taken at the event.
     * @param rtpSequence RTP sequence number.
     * @param rtpTimestamp RTP timestamp, or [TraceEvent.UNKNOWN] when unknown.
     * @param packetBytes Datagram payload bytes, 0 when unknown.
     */
    @JvmStatic
    @JvmOverloads
    fun onPacketReceived(
        sessionId: Long,
        generation: Long,
        monoNanos: Long,
        rtpSequence: Int,
        rtpTimestamp: Long = TraceEvent.UNKNOWN,
        packetBytes: Int = 0,
    ) {
        if (!recorder.isEnabled()) {
            return
        }
        recorder.record(
            TraceEvent(
                sessionId = sessionId,
                generation = generation,
                stage = TraceStage.PACKET_RECEIVED,
                reason = TraceReason.NONE,
                monoNanos = monoNanos,
                rtpSequence = rtpSequence,
                rtpTimestamp = rtpTimestamp,
                packetBytes = packetBytes,
            ),
        )
    }

    /**
     * Records one assembled PES sample with source identity.
     *
     * One PES sample is NOT one AU/frame: [pesSequence] is a PES assembly
     * ordinal only, never a displayed frame.
     *
     * @param sessionId Owning session.
     * @param generation Session generation held by the caller.
     * @param monoNanos `System.nanoTime` reading taken at the event.
     * @param pesSequence PES assembly ordinal.
     * @param sourcePts90k PES source PTS in 90 kHz ticks, null when unknown.
     * @param firstRtpSequence First RTP sequence of the PES.
     * @param lastRtpSequence Last RTP sequence of the PES.
     * @param healthFlags Advisory health mask from [TracePesHealth]; 0 keeps
     * reason [TraceReason.NONE]. Never a drop.
     */
    @JvmStatic
    @JvmOverloads
    fun onPesAssembled(
        sessionId: Long,
        generation: Long,
        monoNanos: Long,
        pesSequence: Long,
        sourcePts90k: Long? = null,
        firstRtpSequence: Int = TraceEvent.UNKNOWN_RTP,
        lastRtpSequence: Int = TraceEvent.UNKNOWN_RTP,
        healthFlags: Int = 0,
    ) {
        if (!recorder.isEnabled()) {
            return
        }
        recorder.record(
            TraceEvent(
                sessionId = sessionId,
                generation = generation,
                stage = TraceStage.PES_ASSEMBLED,
                reason = TraceReason.NONE,
                monoNanos = monoNanos,
                pesSequence = pesSequence,
                sourcePts90k = sourcePts90k,
                firstRtpSequence = firstRtpSequence,
                lastRtpSequence = lastRtpSequence,
                pesHealthFlags = healthFlags,
            ),
        )
    }

    /**
     * Records a PES sample queued toward the decoder with queue context.
     *
     * Queueing here is distinct from the codec input attempt in
     * [onDecoderInput].
     *
     * @param sessionId Owning session.
     * @param generation Session generation held by the caller.
     * @param monoNanos `System.nanoTime` reading taken at the event.
     * @param pesSequence PES assembly ordinal.
     * @param queueDepth Decoder input queue depth observed at record time.
     * @param queueAgeNanos Pending queue age in nanoseconds.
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
        if (!recorder.isEnabled()) {
            return
        }
        recorder.record(
            TraceEvent(
                sessionId = sessionId,
                generation = generation,
                stage = TraceStage.DECODER_QUEUED,
                reason = TraceReason.NONE,
                monoNanos = monoNanos,
                pesSequence = pesSequence,
                queueDepth = queueDepth,
                queueAgeNanos = queueAgeNanos,
            ),
        )
    }

    /**
     * Records a codec input buffer attempt without auto-pairing to output.
     *
     * @param sessionId Owning session.
     * @param generation Session generation held by the caller.
     * @param monoNanos `System.nanoTime` reading taken at the event.
     * @param pesSequence PES assembly ordinal.
     * @param inputPtsUs Codec input PTS in microseconds, null when unknown.
     * @param queueDepth Decoder input queue depth observed at record time.
     * @param reason Exact drop reason, or [TraceReason.NONE].
     * @param sourcePts90k PES source PTS in 90 kHz ticks, null when unknown.
     * @param codecGeneration Codec generation captured by the caller.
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
        codecGeneration: Long = TraceEvent.UNKNOWN,
    ) {
        if (!recorder.isEnabled()) {
            return
        }
        recorder.record(
            TraceEvent(
                sessionId = sessionId,
                generation = generation,
                stage = TraceStage.CODEC_INPUT,
                reason = reason,
                monoNanos = monoNanos,
                pesSequence = pesSequence,
                queueDepth = queueDepth,
                inputPtsUs = inputPtsUs,
                sourcePts90k = sourcePts90k,
                codecGeneration = codecGeneration,
            ),
        )
    }

    /**
     * Records a codec output dequeue with copied BufferInfo fields.
     *
     * Callers copy `BufferInfo.flags`/`size` at dequeue time into
     * [bufferFlags]/[bufferSize]. Output PTS never auto-pairs to a PES
     * sample. `codecGeneration` is metadata only; the bridge does not filter
     * on it.
     *
     * @param sessionId Owning session.
     * @param generation Session generation held by the caller.
     * @param monoNanos `System.nanoTime` reading taken at the event.
     * @param pesSequence PES assembly ordinal when independently known.
     * @param outputPtsUs Codec output PTS in microseconds, null when unknown.
     * @param bufferFlags Copied BufferInfo flags at dequeue.
     * @param bufferSize Copied BufferInfo size at dequeue.
     * @param codecGeneration Codec generation captured by the caller.
     * @param reason Exact drop reason, or [TraceReason.NONE].
     */
    @JvmStatic
    @JvmOverloads
    fun onCodecOutput(
        sessionId: Long,
        generation: Long,
        monoNanos: Long,
        pesSequence: Long = TraceEvent.UNKNOWN,
        outputPtsUs: Long? = null,
        bufferFlags: Int = 0,
        bufferSize: Int = 0,
        codecGeneration: Long = TraceEvent.UNKNOWN,
        reason: TraceReason = TraceReason.NONE,
    ) {
        if (!recorder.isEnabled()) {
            return
        }
        recorder.record(
            TraceEvent(
                sessionId = sessionId,
                generation = generation,
                stage = TraceStage.CODEC_OUTPUT,
                reason = reason,
                monoNanos = monoNanos,
                pesSequence = pesSequence,
                outputPtsUs = outputPtsUs,
                codecGeneration = codecGeneration,
                bufferFlags = bufferFlags,
                bufferSize = bufferSize,
            ),
        )
    }

    /**
     * Records a codec output release with render intent and exact reason.
     *
     * This is the release/drop counterpart of [onCodecOutput]: dequeue and
     * release are separate events. `codecGeneration` is metadata only; the
     * bridge does not filter on it.
     *
     * @param sessionId Owning session.
     * @param generation Session generation held by the caller.
     * @param monoNanos `System.nanoTime` reading taken at the event.
     * @param renderRequested Release render intent (render=true path).
     * @param reason Exact reason, e.g. [TraceReason.BURST_SUPPRESSED].
     * @param pesSequence PES assembly ordinal when independently known.
     * @param outputPtsUs Codec output PTS in microseconds, null when unknown.
     * @param codecGeneration Codec generation captured by the caller.
     */
    @JvmStatic
    @JvmOverloads
    fun onOutputReleased(
        sessionId: Long,
        generation: Long,
        monoNanos: Long,
        renderRequested: Boolean,
        reason: TraceReason,
        pesSequence: Long = TraceEvent.UNKNOWN,
        outputPtsUs: Long? = null,
        codecGeneration: Long = TraceEvent.UNKNOWN,
    ) {
        if (!recorder.isEnabled()) {
            return
        }
        recorder.record(
            TraceEvent(
                sessionId = sessionId,
                generation = generation,
                stage = TraceStage.OUTPUT_RELEASED,
                reason = reason,
                monoNanos = monoNanos,
                pesSequence = pesSequence,
                outputPtsUs = outputPtsUs,
                codecGeneration = codecGeneration,
                renderRequested = renderRequested,
            ),
        )
    }

    /**
     * Records an output-surface render callback using its own timestamp.
     *
     * Callers must pass the callback-provided time, not handler delivery
     * time. The bridge records `codecGeneration` as metadata only and does
     * not reject codec-stale callbacks itself; the decoder integrator must
     * compare the generation captured at callback registration before
     * interpreting this event. Only session re-arm staleness is filtered.
     *
     * @param sessionId Owning session.
     * @param generation Session generation held by the caller.
     * @param callbackNanos Callback-provided time in the `System.nanoTime` domain.
     * @param pesSequence PES assembly ordinal when independently known.
     * @param outputPtsUs Codec output PTS in microseconds, null when unknown.
     * @param codecGeneration Codec generation captured at registration.
     */
    @JvmStatic
    @JvmOverloads
    fun onSurfaceRendered(
        sessionId: Long,
        generation: Long,
        callbackNanos: Long,
        pesSequence: Long = TraceEvent.UNKNOWN,
        outputPtsUs: Long? = null,
        codecGeneration: Long = TraceEvent.UNKNOWN,
    ) {
        if (!recorder.isEnabled()) {
            return
        }
        recorder.record(
            TraceEvent(
                sessionId = sessionId,
                generation = generation,
                stage = TraceStage.SURFACE_RENDERED,
                reason = TraceReason.NONE,
                monoNanos = callbackNanos,
                pesSequence = pesSequence,
                outputPtsUs = outputPtsUs,
                codecGeneration = codecGeneration,
            ),
        )
    }

    /**
     * Records an explicit drop with its exact reason.
     *
     * @param sessionId Owning session.
     * @param generation Session generation held by the caller.
     * @param monoNanos `System.nanoTime` reading taken at the event.
     * @param stage Stage where the drop was observed.
     * @param reason Exact drop reason; never [TraceReason.NONE].
     * @param pesSequence PES assembly ordinal when known.
     */
    @JvmStatic
    @JvmOverloads
    fun onDrop(
        sessionId: Long,
        generation: Long,
        monoNanos: Long,
        stage: TraceStage,
        reason: TraceReason,
        pesSequence: Long = TraceEvent.UNKNOWN,
    ) {
        if (!recorder.isEnabled()) {
            return
        }
        recorder.record(
            TraceEvent(
                sessionId = sessionId,
                generation = generation,
                stage = stage,
                reason = reason,
                monoNanos = monoNanos,
                pesSequence = pesSequence,
            ),
        )
    }
}
