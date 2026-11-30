package me.trinitrix.mirax.gesture

import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * One activation with independent fixed-duration H and optional G-main deadlines; either may expire it.
 *
 * @param elapsedRealtime Trusted, non-blocking server monotonic clock, never caller-supplied time.
 */
internal class GestureLeaseState(private val elapsedRealtime: () -> Long) {
    private val lock = ReentrantLock()
    private var lastNowMs = elapsedRealtime()
    private var hostDeadlineMs = if (canAddLease(lastNowMs)) lastNowMs + LEASE_MS else NO_DEADLINE_MS
    private var managedMainDeadlineMs: Long? = null
    private var closeReason = if (hostDeadlineMs == NO_DEADLINE_MS) CloseReason.INVALID_CLOCK else null

    /** Terminal causes; the first cause is retained across every subsequent operation. */
    enum class CloseReason {
        EXPIRED,
        MANAGED_MAIN_EXPIRED,
        INVALID_CLOCK,
        RELEASED,
        OWNER_DIED,
        DESTROYED,
        WATCHDOG_UNAVAILABLE,
    }

    /**
     * Immutable observation at one server clock reading, retaining actual deadlines after closure.
     *
     * @param nowMs Server clock reading made inside the state lock.
     * @param deadlineMs Effective minimum member deadline, or [NO_DEADLINE_MS] if initialization failed.
     * @param closeReason Null only while this activation remains open.
     * @param hostDeadlineMs Last H-issued deadline, never extended by G.
     * @param managedMainDeadlineMs Last G-main deadline, null until the sole managed registration.
     */
    data class Snapshot(
        val nowMs: Long,
        val deadlineMs: Long,
        val closeReason: CloseReason?,
        val hostDeadlineMs: Long = deadlineMs,
        val managedMainDeadlineMs: Long? = null,
    ) {
        /** Deadline returned over IPC, with terminal states represented by [NO_DEADLINE_MS]. */
        val activeDeadlineMs: Long
            get() = if (closeReason == null) deadlineMs else NO_DEADLINE_MS

        /**
         * Maps the effective elapsed deadline to an absolute uptime, not a fresh enqueue-time delay.
         *
         * @param elapsedNow Current trusted elapsedRealtime, not this snapshot's observed now.
         * @param uptimeNow Trusted uptime sampled immediately before elapsedNow to avoid a later target.
         * @return Absolute uptime (zero if overdue before boot uptime), or null for invalid/terminal mapping.
         */
        fun expiryUptimeMs(elapsedNow: Long, uptimeNow: Long): Long? {
            if (closeReason != null || nowMs < 0L || deadlineMs <= nowMs ||
                elapsedNow < nowMs || uptimeNow < 0L
            ) return null
            return if (deadlineMs >= elapsedNow) {
                val remainingMs = deadlineMs - elapsedNow
                if (uptimeNow > Long.MAX_VALUE - remainingMs) null else uptimeNow + remainingMs
            } else {
                (uptimeNow - (elapsedNow - deadlineMs)).coerceAtLeast(0L)
            }
        }
    }

    /** @return Current state, first making either member's expiry or clock regression terminal. */
    fun snapshot(): Snapshot = lock.withLock {
        val nowMs = elapsedRealtime()
        observe(nowMs)
        snapshotAt(nowMs)
    }

    /** @return State after renewing only H; an expired G-main member cannot be masked or resurrected. */
    fun renew(): Snapshot = lock.withLock {
        val nowMs = elapsedRealtime()
        observe(nowMs)
        if (closeReason == null) {
            if (canAddLease(nowMs)) hostDeadlineMs = nowMs + LEASE_MS
            else closeReason = CloseReason.INVALID_CLOCK
        }
        snapshotAt(nowMs)
    }

    /** @return Sole G-main tracking initialization; duplicates observe but never extend or rearm it. */
    fun beginManagedTracking(): Snapshot = lock.withLock {
        val nowMs = elapsedRealtime()
        observe(nowMs)
        if (closeReason == null && managedMainDeadlineMs == null) {
            if (canAddLease(nowMs)) managedMainDeadlineMs = nowMs + LEASE_MS
            else closeReason = CloseReason.INVALID_CLOCK
        }
        snapshotAt(nowMs)
    }

    /** @return State after renewing only G, or null if tracking never began; never implicitly arms G. */
    fun renewManaged(): Snapshot? = lock.withLock {
        val nowMs = elapsedRealtime()
        observe(nowMs)
        if (managedMainDeadlineMs == null) return@withLock null
        if (closeReason == null) {
            if (canAddLease(nowMs)) managedMainDeadlineMs = nowMs + LEASE_MS
            else closeReason = CloseReason.INVALID_CLOCK
        }
        snapshotAt(nowMs)
    }

    /**
     * Closes idempotently; an already elapsed member deadline wins over an explicit close.
     *
     * @param reason Cause to record only if the lease is still open.
     * @return Terminal state, observable before the service starts retiring its own process.
     */
    fun close(reason: CloseReason): Snapshot = lock.withLock {
        val nowMs = elapsedRealtime()
        observe(nowMs)
        if (closeReason == null) closeReason = reason
        snapshotAt(nowMs)
    }

    /** @return One immutable member/effective snapshot, called only under the short state lock. */
    private fun snapshotAt(nowMs: Long): Snapshot = Snapshot(
        nowMs = nowMs,
        deadlineMs = minOf(hostDeadlineMs, managedMainDeadlineMs ?: hostDeadlineMs),
        closeReason = closeReason,
        hostDeadlineMs = hostDeadlineMs,
        managedMainDeadlineMs = managedMainDeadlineMs,
    )

    /** @param nowMs Clock reading; observe both members before any mutation, inside the state lock. */
    private fun observe(nowMs: Long) {
        if (closeReason == null) {
            val managedDeadline = managedMainDeadlineMs
            closeReason = when {
                nowMs < 0L || nowMs < lastNowMs -> CloseReason.INVALID_CLOCK
                managedDeadline != null && managedDeadline < hostDeadlineMs && nowMs >= managedDeadline ->
                    CloseReason.MANAGED_MAIN_EXPIRED
                nowMs >= hostDeadlineMs -> CloseReason.EXPIRED
                else -> null
            }
        }
        lastNowMs = nowMs
    }

    /** @return Whether adding the fixed duration is valid without overflow. */
    private fun canAddLease(nowMs: Long): Boolean = nowMs >= 0L && nowMs <= Long.MAX_VALUE - LEASE_MS

    companion object {
        /** Steady-state renewal window once protection is attached. */
        const val LEASE_MS = 3_000L

        /**
         * Startup budget for one activation. Bounded separately from [LEASE_MS] because it must also
         * cover a cold Shizuku UserService process start, measured at 2.8-3.7s on the reference
         * device. Sharing [LEASE_MS] made every activation race process startup and report
         * START_TIMEOUT before any window work.
         */
        const val BOOTSTRAP_MS = 8_000L
        const val MAIN_HEARTBEAT_MS = 500L
        const val NO_DEADLINE_MS = -1L
    }
}
