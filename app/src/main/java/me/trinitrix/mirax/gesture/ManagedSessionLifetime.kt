package me.trinitrix.mirax.gesture

import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * One private Session attempt for an entire G process, shared across Service instances.
 * No Binder, reflection, logging, waiting, or process exit runs under this local state lock.
 */
internal class ManagedSessionLifetime {
    private val lock = ReentrantLock()
    private var phase = Phase.NEW
    private var ownerPid = 0

    /** OPEN describes an actual completed Session open, never protection or native-input readiness. */
    enum class Phase { NEW, OPENING, OPEN, CLOSED }

    /** @return A local state observation; CLOSED never changes again. */
    fun phase(): Phase = lock.withLock { phase }

    /** @return Actual arming/closing Binder caller PID, or zero before activation. */
    fun ownerPid(): Int = lock.withLock { ownerPid }

    /**
     * @param actualOwnerPid Positive PID captured by the service, not caller-supplied IPC data.
     * @return Whether this is the sole open attempt allowed in this process lifetime.
     */
    fun claimOpen(actualOwnerPid: Int): Boolean = lock.withLock {
        if (phase != Phase.NEW || actualOwnerPid <= 0) return@withLock false
        ownerPid = actualOwnerPid
        phase = Phase.OPENING
        true
    }

    /** @return Whether native open completed before terminal close; late completion is rejected. */
    fun completeOpen(): Boolean = lock.withLock {
        if (phase != Phase.OPENING) return@withLock false
        phase = Phase.OPEN
        true
    }

    /** Authorization and transition result for a synchronous App close racing the first open. */
    enum class OwnerCloseResult { REJECTED, CLOSED, ALREADY_CLOSED }

    /**
     * @param actualOwnerPid Real synchronous Binder caller PID captured by the service.
     * @return Atomic authorization/closure result; a pre-open close pins its caller and prevents open.
     */
    fun closeOwner(actualOwnerPid: Int): OwnerCloseResult = lock.withLock {
        if (actualOwnerPid <= 0 || (ownerPid != 0 && ownerPid != actualOwnerPid)) {
            return@withLock OwnerCloseResult.REJECTED
        }
        if (phase == Phase.CLOSED) return@withLock OwnerCloseResult.ALREADY_CLOSED
        if (ownerPid == 0) ownerPid = actualOwnerPid
        phase = Phase.CLOSED
        OwnerCloseResult.CLOSED
    }

    /** @return Whether this internal death/lifecycle operation made the activation terminal. */
    fun close(): Boolean = lock.withLock {
        if (phase == Phase.CLOSED) return@withLock false
        phase = Phase.CLOSED
        true
    }
}
