package me.trinitrix.mirax.wfd.trace

/**
 * Exact reason attached to a trace event.
 *
 * Events that are not drops use [NONE]. Dropped or discarded work must use
 * one of the specific reasons so percentiles are never silently biased toward
 * surviving frames. Backlog clears distinguish IDR-driven clears from hard
 * caps; release suppression distinguishes burst catch-up from an invalid
 * surface.
 */
enum class TraceReason {
    /** No drop or failure; normal observation. */
    NONE,

    /** Access unit incomplete and discarded before decode. */
    INCOMPLETE_AU,

    /** Access unit corrupt and discarded before decode. */
    CORRUPT_AU,

    /** Backlog cleared on IDR/restart, pending units discarded. */
    BACKLOG_CLEARED,

    /** No codec input buffer available within budget. */
    INPUT_STARVED,

    /** Decoder reported an error for this unit. */
    CODEC_ERROR,

    /** Codec output released without rendering (render=false path). */
    SUPPRESSED,

    /** Sample dropped while awaiting the next IDR after a discontinuity. */
    AWAIT_IDR,

    /** Pending units discarded by a backlog clear on IDR. */
    IDR_BACKLOG_CLEARED,

    /** Pending units discarded by a hard backlog cap (non-IDR). */
    HARD_BACKLOG_CLEARED,

    /** Output released without rendering to catch up after a burst. */
    BURST_SUPPRESSED,

    /** Output released or callback observed while the surface is invalid. */
    SURFACE_INVALID,

    /**
     * Parameter set rejected, isolated, or insufficient for the access unit.
     *
     * Appended last so existing encoded reason values stay stable.
     */
    INVALID_CONFIG,
}
