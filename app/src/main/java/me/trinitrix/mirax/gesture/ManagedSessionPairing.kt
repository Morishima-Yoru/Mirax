package me.trinitrix.mirax.gesture

import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * The actual W registration/pairing state for one lease, with fixed G/S1 reference identities.
 *
 * @param lease Authoritative production lease; its clock/state are checked on every transition.
 * @param hostPid Actual H PID captured when W armed, never supplied by an IPC identity argument.
 * @param helperPid Actual local W PID, which cannot register as G.
 * @param HandleT Platform Binder references in production, plain identity objects in pure JVM tests.
 */
internal class ManagedSessionPairing<HandleT>(
    private val lease: GestureLeaseState,
    private val hostPid: Int,
    private val helperPid: Int,
) {
    private val lock = ReentrantLock()
    private var phase = Phase.NEW
    private var managedPid = 0
    private var lifetime: HandleT? = null
    private var session: HandleT? = null

    private enum class Phase { NEW, REGISTERING, REGISTERED, PAIRING, PAIRED, CLOSED }

    /** Expected terminal state is data; duplicate/foreign identity is rejected without granting a retry. */
    enum class Result { ACCEPTED, REJECTED, TERMINAL }

    /** @return Whether this is the sole eligible G claim; no foreign work runs under the local lock. */
    fun claimOwner(actualPid: Int, exactLifetime: HandleT): Result = lock.withLock {
        if (!isLive()) return@withLock Result.TERMINAL
        if (actualPid <= 0 || actualPid == hostPid || actualPid == helperPid || phase != Phase.NEW) {
            return@withLock Result.REJECTED
        }
        managedPid = actualPid
        lifetime = exactLifetime
        phase = Phase.REGISTERING
        Result.ACCEPTED
    }

    /** @return Permission to issue C1 only after the exact G death link completed before closure. */
    fun completeRegistration(actualPid: Int, exactLifetime: HandleT): Result = lock.withLock {
        if (!isLive()) return@withLock Result.TERMINAL
        if (!matchesOwner(actualPid, exactLifetime) || phase != Phase.REGISTERING) return@withLock Result.REJECTED
        phase = Phase.REGISTERED
        Result.ACCEPTED
    }

    /** @return Whether this registered G alone claimed the single immutable S1 candidate. */
    fun claimSession(actualPid: Int, exactLifetime: HandleT, exactSession: HandleT): Result = lock.withLock {
        if (!isLive()) return@withLock Result.TERMINAL
        if (!matchesOwner(actualPid, exactLifetime) || phase != Phase.REGISTERED) return@withLock Result.REJECTED
        session = exactSession
        phase = Phase.PAIRING
        Result.ACCEPTED
    }

    /** @return A successful pair only if the fixed candidate was validated before terminal close. */
    fun completePair(actualPid: Int, exactLifetime: HandleT, exactSession: HandleT): Result = lock.withLock {
        if (!isLive()) return@withLock Result.TERMINAL
        if (!matchesOwner(actualPid, exactLifetime) || session !== exactSession || phase != Phase.PAIRING) {
            return@withLock Result.REJECTED
        }
        phase = Phase.PAIRED
        Result.ACCEPTED
    }

    /** @return Whether C1 may still consume resource-free system callbacks for this registration. */
    fun isRegistered(actualPid: Int, exactLifetime: HandleT): Boolean = lock.withLock {
        isLive() && matchesOwner(actualPid, exactLifetime) &&
            (phase == Phase.REGISTERED || phase == Phase.PAIRING || phase == Phase.PAIRED)
    }

    /** @return A final local handoff check, not a guarantee that process death cannot race IPC reply. */
    fun isPaired(actualPid: Int, exactLifetime: HandleT, exactSession: HandleT): Boolean = lock.withLock {
        isLive() && matchesOwner(actualPid, exactLifetime) && phase == Phase.PAIRED && session === exactSession
    }

    /** @return Paired Session handle if pairing completed and lease is live, or null. */
    fun getPairedSession(): HandleT? = lock.withLock {
        if (isLive() && phase == Phase.PAIRED) session else null
    }

    /** @return Whether pairing completed and lease is live. */
    fun hasPairedSession(): Boolean = lock.withLock {
        isLive() && phase == Phase.PAIRED
    }

    /** Makes this claim terminal and drops its Session reference, never clearing it for a retry. */
    fun close() = lock.withLock {
        phase = Phase.CLOSED
        session = null
    }

    /** @return Exact captured G identity, called only under the local state lock. */
    private fun matchesOwner(actualPid: Int, exactLifetime: HandleT): Boolean =
        actualPid == managedPid && lifetime === exactLifetime

    /** @return Open authoritative lease state, without Binder/reflection/logging or external work. */
    private fun isLive(): Boolean {
        if (phase == Phase.CLOSED) return false
        if (lease.snapshot().closeReason != null) {
            phase = Phase.CLOSED
            session = null
            return false
        }
        return true
    }

    companion object {
        const val LIFETIME_DESCRIPTOR = "me.trinitrix.mirax.gesture.ManagedSessionLifetime"
    }
}
