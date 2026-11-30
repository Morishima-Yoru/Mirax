package me.trinitrix.mirax.gesture

import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * Pins one R1 for G-local after-dispatch cleanup, including queued items after terminal close.
 *
 * @param HandleT Binder identity in production, plain reference identity in pure ownership tests.
 */
internal class ManagedWindowControlOwnership<HandleT> {
    private val lock = ReentrantLock()
    private var relay: HandleT? = null
    private var closed = false

    /** @return Whether this is the sole root pin before closure; duplicate or replacement pins fail. */
    fun pin(exactRelay: HandleT): Boolean = lock.withLock {
        if (closed || relay != null) return@withLock false
        relay = exactRelay
        true
    }

    /**
     * Releases only an item addressed to the pinned R1, outside the ownership lock.
     *
     * @param candidate Actual transaction item's IWindow Binder.
     * @param release Real platform array release, or a controlled counter in pure tests.
     * @return Whether this item's controls belonged to the pinned root.
     */
    fun releaseAfterDispatch(candidate: HandleT, release: () -> Unit): Boolean {
        val owned = lock.withLock { relay != null && relay === candidate }
        if (!owned) return false
        release()
        return true
    }

    /** Retains the pin until own G exit: closure must not forget late queued native copies. */
    fun close() = lock.withLock {
        closed = true
    }
}
