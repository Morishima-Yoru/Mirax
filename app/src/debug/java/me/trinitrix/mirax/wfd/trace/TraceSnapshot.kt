package me.trinitrix.mirax.wfd.trace

/**
 * Immutable snapshot of buffered trace events.
 *
 * Event order is oldest first. [events] is a defensive unmodifiable copy taken
 * at snapshot time; later records never mutate a returned snapshot, and
 * callers cannot mutate it through casts either. Repeated `outputPtsUs`
 * values are preserved as-is and do NOT correlate frames by themselves;
 * correlation needs an independent session/generation/PES identity join.
 *
 * @param sessionId Session that owned the buffered events.
 * @param generation Session generation at snapshot time.
 * @param bufferedEvents Buffered events, oldest first; copied defensively.
 * @param droppedCount Events overwritten after the buffer filled.
 * @param capacity Buffer capacity at snapshot time.
 */
class TraceSnapshot(
    val sessionId: Long,
    val generation: Long,
    bufferedEvents: List<TraceEvent>,
    val droppedCount: Long,
    val capacity: Int,
) {
    /** Buffered events, oldest first; mutation attempts throw. */
    val events: List<TraceEvent> = java.util.Collections.unmodifiableList(ArrayList(bufferedEvents))

    override fun equals(other: Any?): Boolean {
        if (this === other) {
            return true
        }
        if (other !is TraceSnapshot) {
            return false
        }
        return sessionId == other.sessionId &&
            generation == other.generation &&
            events == other.events &&
            droppedCount == other.droppedCount &&
            capacity == other.capacity
    }

    override fun hashCode(): Int {
        var result = sessionId.hashCode()
        result = 31 * result + generation.hashCode()
        result = 31 * result + events.hashCode()
        result = 31 * result + droppedCount.hashCode()
        result = 31 * result + capacity
        return result
    }

    override fun toString(): String =
        "TraceSnapshot(sessionId=$sessionId, generation=$generation, " +
            "events=$events, droppedCount=$droppedCount, capacity=$capacity)"
}
