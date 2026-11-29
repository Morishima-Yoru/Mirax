package me.trinitrix.mirax.wfd.trace

/** Detached bounded owner-checked numeric events, oldest first. */
internal data class TraceBatch(
    val sessionId: Long,
    val generation: Long,
    val firstOrdinal: Long,
    val events: List<TraceEvent>,
    val droppedCount: Long,
    val enabled: Boolean,
    val nextOrdinal: Long,
)
