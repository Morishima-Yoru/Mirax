package me.trinitrix.mirax.wfd.trace

/**
 * Debug-only bounded receiver trace buffer.
 *
 * Records [TraceEvent] values into a fixed ring that overwrites the oldest
 * entry once full and counts every overwrite in [droppedCount]. Recording is
 * O(1), performs no file IO, and only runs after explicit [enable] opt-in.
 *
 * Thread policy: all public entry points are synchronized on this instance,
 * so RTP receive, drain, and render callbacks may record from different
 * threads. Returned [TraceSnapshot] values are detached copies unaffected by
 * later records.
 */
class ReceiverTraceRecorder internal constructor(
    private val capacity: Int,
) {
    private val guard: Any = Any()
    private val buffer: Array<TraceEvent?> = arrayOfNulls(capacity)
    private var sessionId: Long = NO_SESSION
    private var generation: Long = 0L
    private var enabled: Boolean = false
    private var nextIndex: Int = 0
    private var bufferedCount: Int = 0
    private var droppedCount: Long = 0L
    private var exportOwner: Boolean = false
    private var nextOrdinal: Long = 0L
    private var drainedOrdinal: Long = 0L

    companion object {
        /** Session id reported by snapshots before the first [enable]. */
        const val NO_SESSION: Long = -1L

        /** Upper bound on ring capacity; keeps snapshots bounded in RAM. */
        const val MAX_CAPACITY: Int = 65536

        /**
         * Creates a recorder with the requested capacity.
         *
         * @param capacity Maximum retained events, from 1 to [MAX_CAPACITY].
         * @return New disabled recorder.
         */
        fun create(capacity: Int): ReceiverTraceRecorder {
            require(capacity >= 1) { "capacity must be >= 1" }
            require(capacity <= MAX_CAPACITY) { "capacity must be <= $MAX_CAPACITY" }
            return ReceiverTraceRecorder(capacity)
        }
    }

    /**
     * Enables tracing for the given session, clearing prior events.
     *
     * The assigned session generation is returned while holding the same
     * lock that installs the session, so callers can capture it atomically.
     * Prior callers ignoring the return value still compile.
     *
     * @param sessionId Session owning subsequent records; must be >= 0.
     * @return Session generation assigned to this arm.
     */
    fun enable(sessionId: Long): Long {
        require(sessionId >= 0) { "sessionId must be >= 0" }
        synchronized(guard) {
            resetState(sessionId, generation + 1L, true)
            return generation
        }
    }

    /** Disables tracing; buffered events remain readable via [snapshot]. */
    fun disable() {
        synchronized(guard) {
            enabled = false
        }
    }

    /**
     * Disables tracing only when the given session owns the active session.
     *
     * A stale worker finishing after a newer [enable] must not disable the
     * newer session: mismatched session/generation pairs return false and
     * leave the current session active.
     *
     * @param sessionId Session claiming ownership.
     * @param generation Session generation claimed by the caller.
     * @return True when the matching active session was ended.
     */
    fun disableIfOwned(sessionId: Long, generation: Long): Boolean {
        synchronized(guard) {
            if (!enabled) {
                return false
            }
            if (sessionId != this.sessionId || generation != this.generation) {
                return false
            }
            enabled = false
            return true
        }
    }

    /**
     * Starts a new generation for the same session, clearing prior events.
     *
     * Does nothing while disabled.
     */
    fun resetSession() {
        synchronized(guard) {
            if (!enabled) {
                return
            }
            resetState(sessionId, generation + 1L, true)
        }
    }

    /**
     * Records one event when enabled and attached to its session.
     *
     * Invalid events and events for another session/generation are ignored.
     * A full buffer overwrites the oldest entry and bumps [droppedCount].
     *
     * @param event Event already stamped with `System.nanoTime` by caller.
     */
    fun record(event: TraceEvent) {
        synchronized(guard) {
            if (!enabled) {
                return
            }
            if (!TraceEvent.isValid(event)) {
                return
            }
            if (event.sessionId != sessionId || event.generation != generation) {
                return
            }
            if (exportOwner && droppedCount > 0L) {
                return
            }
            if (bufferedCount == capacity) {
                droppedCount += 1
                if (exportOwner) {
                    return
                }
            } else {
                bufferedCount += 1
            }
            buffer[nextIndex] = event
            nextIndex = (nextIndex + 1) % capacity
            if (exportOwner) {
                nextOrdinal += 1L
            }
        }
    }

    /**
     * Returns an immutable oldest-first snapshot of buffered events.
     *
     * @return Copy of buffered events plus drop/capacity metadata.
     */
    fun snapshot(): TraceSnapshot {
        synchronized(guard) {
            val events = ArrayList<TraceEvent>(bufferedCount)
            val start = (nextIndex - bufferedCount + capacity) % capacity
            for (offset in 0 until bufferedCount) {
                val event = buffer[(start + offset) % capacity]
                checkNotNull(event)
                events.add(event)
            }
            return TraceSnapshot(sessionId, generation, events, droppedCount, capacity)
        }
    }

    /**
     * Returns true while [enable] is active and [disable] was not called.
     *
     * @return Current opt-in state.
     */
    fun isEnabled(): Boolean {
        synchronized(guard) {
            return enabled
        }
    }

    /**
     * Returns events overwritten after the buffer filled.
     *
     * @return Lifetime drop count for the current session/generation.
     */
    fun droppedCount(): Long {
        synchronized(guard) {
            return droppedCount
        }
    }

    /** Enables a single export owner without changing ordinary snapshot behavior. */
    internal fun beginExport(sessionId: Long, generation: Long): Boolean {
        return synchronized(guard) {
            if (!enabled || this.sessionId != sessionId || this.generation != generation ||
                exportOwner || droppedCount != 0L || bufferedCount == capacity
            ) {
                return@synchronized false
            }
            exportOwner = true
            nextOrdinal = bufferedCount.toLong()
            drainedOrdinal = 0L
            return@synchronized true
        }
    }

    /** Returns a detached bounded batch atomically for the active owner. */
    internal fun drainExport(sessionId: Long, generation: Long): TraceBatch? = synchronized(guard) {
        if (!exportOwner || this.sessionId != sessionId || this.generation != generation) {
            return@synchronized null
        }
        val enabledNow = enabled
        val events = ArrayList<TraceEvent>(bufferedCount)
        val start = (nextIndex - bufferedCount + capacity) % capacity
        for (offset in 0 until bufferedCount) {
            val index = (start + offset) % capacity
            val event = buffer[index] ?: error("missing trace event")
            events.add(event)
            buffer[index] = null
        }
        val batch = TraceBatch(sessionId, generation, drainedOrdinal, events, droppedCount,
            enabledNow, nextOrdinal)
        drainedOrdinal += bufferedCount
        bufferedCount = 0
        batch
    }

    /** Releases the export owner only when its generation still matches. */
    internal fun endExport(sessionId: Long, generation: Long): Boolean {
        return synchronized(guard) {
            if (!exportOwner || this.sessionId != sessionId || this.generation != generation) {
                return@synchronized false
            }
            exportOwner = false
            return@synchronized true
        }
    }

    private fun resetState(nextSession: Long, nextGeneration: Long, nextEnabled: Boolean) {
        exportOwner = false
        nextOrdinal = 0L
        drainedOrdinal = 0L
        sessionId = nextSession
        generation = nextGeneration
        enabled = nextEnabled
        nextIndex = 0
        bufferedCount = 0
        droppedCount = 0L
        buffer.fill(null)
    }
}
