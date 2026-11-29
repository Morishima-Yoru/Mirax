package me.trinitrix.mirax.wfd.trace

/**
 * Stage of a receiver-side trace event in the per-frame evidence chain.
 *
 * A demux PES sample is NOT a verified H264 access unit and NOT a displayed
 * frame; [PES_ASSEMBLED] carries only a PES assembly ordinal until an H264 AU
 * split is verified. Queueing toward the decoder ([DECODER_QUEUED]) and the
 * codec input attempt ([CODEC_INPUT]) are distinct stages, as are output
 * dequeue ([CODEC_OUTPUT]) and output release ([OUTPUT_RELEASED]).
 */
enum class TraceStage {
    /** Datagram dequeued in userspace with RTP/TS identity. */
    PACKET_RECEIVED,

    /** One PES payload assembled; ordinal is a PES sequence, not an AU/frame. */
    PES_ASSEMBLED,

    /** PES sample queued toward the decoder, with queue context. */
    DECODER_QUEUED,

    /** Codec input buffer dequeue/submit attempt for one PES sample. */
    CODEC_INPUT,

    /** Codec output dequeued; flags/size copied at dequeue, PTS never auto-paired. */
    CODEC_OUTPUT,

    /** Codec output released back with render intent and explicit reason. */
    OUTPUT_RELEASED,

    /** Output surface render callback observed. */
    SURFACE_RENDERED,

    /** A valid output surface was attached to the decoder. */
    SURFACE_READY,

    /** A synchronous codec creation/configuration attempt began. */
    CODEC_STARTING,

    /** Codec startup returned successfully. */
    CODEC_STARTED,
}
