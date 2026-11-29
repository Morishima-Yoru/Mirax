package me.trinitrix.mirax.wfd.trace

/**
 * Bitmask annotating assembled PES health without dropping bytes.
 *
 * Health is advisory only: a non-zero mask never discards the sample and
 * never counts as a decoder drop. Reserved for the controller lane to pass
 * via `TraceBridge.onPesAssembled`.
 */
object TracePesHealth {
    /** Continuity counter anomaly observed while assembling this PES. */
    const val CONTINUITY_ANOMALY: Int = 1

    /** RTP boundary gap observed while assembling this PES. */
    const val BOUNDARY_GAP: Int = 2

    /** Transport error flag observed while assembling this PES. */
    const val TRANSPORT_ERROR: Int = 4

    /** PES truncated but still submitted downstream. */
    const val TRUNCATED: Int = 8
}
