package me.trinitrix.mirax.gesture

import java.util.concurrent.atomic.AtomicBoolean

/**
 * One-shot status-bar disable lifecycle for one exact Binder token.
 *
 * Pure state/mask logic with zero Android dependency; [StatusBarDisableCalls] bridges
 * to `IStatusBarService.disableForUser` / `disable2ForUser` under shell identity.
 * `DISABLE_BACK` is deliberately excluded so system Back keeps its existing route.
 */
internal class StatusBarDisableLease(
    private val calls: StatusBarDisableCalls,
    private val logError: (message: String, error: Throwable?) -> Unit = { _, _ -> },
) {
    private val lock = Any()
    private val closed = AtomicBoolean(false)
    private var applied = false

    /**
     * @return True when both masks are applied and the lease remains open; false if closed.
     * @throws Exception The original failure after rolling disable1 back to zero.
     */
    @Throws(Exception::class)
    fun apply(): Boolean = synchronized(lock) {
        if (closed.get()) return false
        if (applied) return true
        try {
            calls.setDisable1(DISABLE1_MASK)
        } catch (error: Exception) {
            logError("status-bar disable1 apply failed", error)
            throw error
        } catch (error: LinkageError) {
            logError("status-bar disable1 hidden-API unavailable", error)
            throw error
        }
        try {
            calls.setDisable2(DISABLE2_MASK)
        } catch (error: Exception) {
            rollbackDisable1()
            logError("status-bar disable2 apply failed; disable1 rolled back", error)
            throw error
        } catch (error: LinkageError) {
            rollbackDisable1()
            logError("status-bar disable2 hidden-API unavailable; disable1 rolled back", error)
            throw error
        }
        applied = true
        if (closed.get()) {
            // Close raced apply; clear under the same lock so no stale disable survives.
            clearLocked()
            return false
        }
        true
    }

    /** Marks the lease closed without taking [lock] or running IPC; safe on watchdog exit. */
    fun close() {
        closed.set(true)
    }

    /** Best-effort idempotent release of both masks if applied; both calls are attempted. */
    fun clear() {
        closed.set(true)
        synchronized(lock) {
            if (!applied) return
            clearLocked()
        }
    }

    private fun clearLocked() {
        applied = false
        try {
            calls.setDisable1(0)
        } catch (error: Exception) {
            logError("status-bar disable1 clear failed", error)
        } catch (error: LinkageError) {
            logError("status-bar disable1 clear hidden-API unavailable", error)
        }
        try {
            calls.setDisable2(0)
        } catch (error: Exception) {
            logError("status-bar disable2 clear failed", error)
        } catch (error: LinkageError) {
            logError("status-bar disable2 clear hidden-API unavailable", error)
        }
    }

    /** Rolls disable1 back to zero; rollback failure is logged, never masks the cause. */
    private fun rollbackDisable1() {
        try {
            calls.setDisable1(0)
        } catch (rollbackError: Exception) {
            logError("status-bar disable1 rollback failed", rollbackError)
        } catch (rollbackError: LinkageError) {
            logError("status-bar disable1 rollback hidden-API unavailable", rollbackError)
        }
    }

    companion object {
        /** DISABLE_EXPAND | NOTIFICATION_ICONS | ALERTS | SYSTEM_INFO | HOME | CLOCK | RECENT | SEARCH. */
        const val DISABLE1_MASK = 0x03B70000
        /** DISABLE2_QUICK_SETTINGS | SYSTEM_ICONS | NOTIFICATION_SHADE | ROTATE_SUGGESTIONS. */
        const val DISABLE2_MASK = 0x00000017
        /** Deliberately excluded from [DISABLE1_MASK]. */
        const val DISABLE_BACK = 0x00400000
    }
}

/** Shell-identity bridge to `IStatusBarService`; each method maps to one exact call. */
internal interface StatusBarDisableCalls {
    @Throws(Exception::class)
    fun setDisable1(mask: Int)

    @Throws(Exception::class)
    fun setDisable2(mask: Int)
}
