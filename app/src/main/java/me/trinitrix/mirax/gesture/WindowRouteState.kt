package me.trinitrix.mirax.gesture

import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * Atomic production state for one H window route (A1 -> R1) and its single add claim.
 *
 * @param lease Authoritative production lease; clock/terminal state checked on every transition.
 * @param hostPid Real H PID captured when W armed.
 * @param HandleT Representation of platform Binder identities (or test identity objects).
 */
internal class WindowRouteState<HandleT>(
    private val lease: GestureLeaseState,
    private val hostPid: Int,
) {
    private val lock = ReentrantLock()
    private var phase = Phase.NEW
    private var clientWindow: HandleT? = null
    private var canonicalRelay: HandleT? = null
    private var addGate: HandleT? = null

    enum class Phase { NEW, REGISTERED, READY, ADDING, ADD_RETURNED, CLOSED }

    enum class Result { ACCEPTED, REJECTED, TERMINAL }

    /** Registers A1 and establishes R1/gate only once for this activation. */
    fun register(
        callerPid: Int,
        window: HandleT,
        relay: HandleT,
        gate: HandleT,
    ): Result = lock.withLock {
        if (!isLive()) return@withLock Result.TERMINAL
        if (callerPid <= 0 || callerPid != hostPid || phase != Phase.NEW) return@withLock Result.REJECTED
        clientWindow = window
        canonicalRelay = relay
        addGate = gate
        phase = Phase.REGISTERED
        Result.ACCEPTED
    }

    /**
     * Publishes readiness only for the registered R1 after W authenticated G/lifetime/paired S1.
     *
     * @param relay Exact canonical relay acknowledged directly by the registered G.
     * @return One READY transition, never an add or native-input success.
     */
    fun markReady(relay: HandleT): Result = lock.withLock {
        if (!isLive()) return@withLock Result.TERMINAL
        if (phase != Phase.REGISTERED || canonicalRelay !== relay) return@withLock Result.REJECTED
        phase = Phase.READY
        Result.ACCEPTED
    }

    /** Claims the single add attempt only after G readiness; S1.transact runs outside the lock. */
    fun claimAdd(callerPid: Int, relay: HandleT): Result = lock.withLock {
        if (!isLive()) return@withLock Result.TERMINAL
        if (callerPid != hostPid || phase != Phase.READY || canonicalRelay !== relay) {
            return@withLock Result.REJECTED
        }
        phase = Phase.ADDING
        Result.ACCEPTED
    }

    /** Records that S1.transact returned regardless of its result, if the route is still live. */
    fun completeAdd(callerPid: Int, relay: HandleT): Result = lock.withLock {
        if (!isLive()) return@withLock Result.TERMINAL
        if (callerPid != hostPid || phase != Phase.ADDING || canonicalRelay !== relay) {
            return@withLock Result.REJECTED
        }
        phase = Phase.ADD_RETURNED
        Result.ACCEPTED
    }

    /** @return A final local readiness check, never native-input or protection success. */
    fun isReady(): Boolean = lock.withLock { isLive() && phase == Phase.READY }

    /** @return Whether this route is currently live and unexpired. */
    fun isLiveRoute(): Boolean = lock.withLock {
        isLive() && (phase == Phase.REGISTERED || phase == Phase.READY ||
            phase == Phase.ADDING || phase == Phase.ADD_RETURNED)
    }

    /** @return Whether this live route's single add transact returned, not whether it succeeded. */
    fun hasAddReturned(): Boolean = lock.withLock {
        isLive() && phase == Phase.ADD_RETURNED
    }

    /** @return Whether the candidate matches the registered client window A1. */
    fun matchesWindow(window: HandleT): Boolean = lock.withLock {
        isLive() && clientWindow === window
    }

    /** @return Whether the candidate matches the registered canonical relay R1. */
    fun matchesRelay(relay: HandleT): Boolean = lock.withLock {
        isLive() && canonicalRelay === relay
    }

    /** Closes this route permanently, never allowing re-registration or re-add in this activation. */
    fun close() = lock.withLock {
        phase = Phase.CLOSED
        clientWindow = null
        canonicalRelay = null
        addGate = null
    }

    private fun isLive(): Boolean {
        if (phase == Phase.CLOSED) return false
        if (lease.snapshot().closeReason != null) {
            phase = Phase.CLOSED
            clientWindow = null
            canonicalRelay = null
            addGate = null
            return false
        }
        return true
    }
}
