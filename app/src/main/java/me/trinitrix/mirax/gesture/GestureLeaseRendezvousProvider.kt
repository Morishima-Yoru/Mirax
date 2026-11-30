package me.trinitrix.mirax.gesture

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.net.Uri
import android.os.Binder
import android.os.Bundle
import android.os.SystemClock
import android.util.Log

/**
 * Single-use nonce rendezvous matching one privileged watchdog publish to its pending H registration.
 *
 * Pure JVM-testable protocol core: no Binder, clock, or provider dependencies. At most one delivery
 * consumes each nonce; a mismatched slot rejects without consuming so the legitimate publish still works.
 *
 * @param HandleT Published watchdog handle type, delivered exactly once per accepted nonce.
 * @param allowedUids Caller UIDs accepted as the privileged publisher.
 * @param maxPending Maximum simultaneous pending registrations before new ones are refused.
 */
internal class GestureLeaseRendezvous<HandleT>(
    private val allowedUids: Set<Int> = GestureLeaseRendezvousProvider.ALLOWED_PRIVILEGED_UIDS,
    private val maxPending: Int = GestureLeaseRendezvousProvider.MAX_PENDING,
) {
    /**
     * One accepted publish, carrying actual caller identity and the registered slot.
     *
     * @param callingUid Actual publisher UID, never a client-supplied identity.
     * @param callingPid Actual publisher PID.
     * @param slot Slot recorded at registration, not the publisher-supplied name.
     * @param handle Published watchdog handle.
     */
    data class Received<HandleT>(
        val callingUid: Int,
        val callingPid: Int,
        val slot: BrokerSlot,
        val handle: HandleT,
    )

    private class Entry<H>(
        val slot: BrokerSlot,
        val expiresAtMs: Long,
        val onReceived: (Received<H>) -> Unit,
    )

    private val lock = Any()
    private val pending = mutableMapOf<String, Entry<HandleT>>()

    /**
     * @param nonce Single-use 32..64 lowercase hex registration key.
     * @param slot Expected watchdog slot for the matching publish.
     * @param expiresAtMs Absolute expiry; must be after [nowMs].
     * @param nowMs Current time in the same basis as [expiresAtMs].
     * @param onReceived Invoked exactly once outside the lock on accepted delivery.
     * @return Whether the registration is now pending.
     */
    fun register(
        nonce: String,
        slot: BrokerSlot,
        expiresAtMs: Long,
        nowMs: Long,
        onReceived: (Received<HandleT>) -> Unit,
    ): Boolean {
        if (!isValidNonce(nonce)) return false
        if (expiresAtMs <= nowMs) return false
        synchronized(lock) {
            pending.entries.removeIf { it.value.expiresAtMs <= nowMs }
            if (pending.size >= maxPending) return false
            if (pending.containsKey(nonce)) return false
            pending[nonce] = Entry(slot, expiresAtMs, onReceived)
        }
        return true
    }

    /**
     * Delivers one pending registration to its callback outside the lock.
     *
     * @param callerUid Actual publisher UID from the Binder transaction.
     * @param callerPid Actual publisher PID from the Binder transaction.
     * @param nonce Single-use registration key supplied by the publisher.
     * @param slotName Slot name supplied by the publisher for cross-check.
     * @param handle Published watchdog handle.
     * @param nowMs Current time in the same basis as registration expiry.
     * @return Whether the nonce was present, live, slot-matching, and delivered exactly once.
     */
    fun deliver(
        callerUid: Int,
        callerPid: Int,
        nonce: String?,
        slotName: String?,
        handle: HandleT?,
        nowMs: Long,
    ): Boolean {
        if (callerUid !in allowedUids) return false
        if (callerPid <= 0) return false
        if (nonce == null || !isValidNonce(nonce)) return false
        val liveHandle = handle ?: return false
        if (slotName == null) return false
        val entry = synchronized(lock) {
            val found = pending[nonce] ?: return false
            if (found.expiresAtMs <= nowMs) {
                pending.remove(nonce)
                return false
            }
            if (slotName != found.slot.name) {
                Log.w(TAG, "rendezvous slot mismatch slot=$slotName")
                return false
            }
            pending.remove(nonce)
            found
        }
        entry.onReceived(Received(callerUid, callerPid, entry.slot, liveHandle))
        return true
    }

    /**
     * @param nonce Registration key to drop.
     * @return Whether a pending registration was removed.
     */
    fun cancel(nonce: String): Boolean = synchronized(lock) { pending.remove(nonce) != null }

    /** @return Current pending registration count, for tests and capacity checks. */
    fun pendingCount(): Int = synchronized(lock) { pending.size }

    companion object {
        private const val TAG = "MiraxGestureRendezvous"
        private val NONCE_PATTERN = Regex("[0-9a-f]{32,64}")

        /**
         * @param nonce Candidate registration key.
         * @return Whether it is 32..64 lowercase hex characters.
         */
        internal fun isValidNonce(nonce: String): Boolean = NONCE_PATTERN.matches(nonce)
    }
}

/**
 * Exported single-method provider accepting one watchdog Binder per registered nonce.
 *
 * Only [METHOD_REGISTER][GestureLeaseRendezvousProvider.METHOD_REGISTER] is served; every other
 * provider operation is an inert no-op. An accepted publish receives a process-lifetime host-death
 * Binder so an unarmed standby W can detect H death.
 */
class GestureLeaseRendezvousProvider : ContentProvider() {
    override fun onCreate(): Boolean = true

    override fun call(method: String, arg: String?, extras: Bundle?): Bundle? {
        if (method != METHOD_REGISTER || arg == null || extras == null) return null
        val slot = extras.getString(EXTRA_SLOT)
        val rawBinder = extras.getBinder(EXTRA_WATCHDOG)
        if (rawBinder == null || rawBinder is Binder) return null
        val service = IGestureLeaseService.Stub.asInterface(rawBinder) ?: return null
        val accepted = registry.deliver(
            Binder.getCallingUid(),
            Binder.getCallingPid(),
            arg,
            slot,
            service,
            SystemClock.elapsedRealtime(),
        )
        if (!accepted) return null
        return Bundle().apply {
            putBoolean(RESULT_OK, true)
            putBinder(EXTRA_HOST_DEATH, hostDeathToken)
        }
    }

    override fun query(
        uri: Uri,
        projection: Array<out String>?,
        selection: String?,
        selectionArgs: Array<out String>?,
        sortOrder: String?,
    ): Cursor? = null

    override fun getType(uri: Uri): String? = null

    override fun insert(uri: Uri, values: ContentValues?): Uri? = null

    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0

    override fun update(
        uri: Uri,
        values: ContentValues?,
        selection: String?,
        selectionArgs: Array<out String>?,
    ): Int = 0

    companion object {
        const val AUTHORITY = "me.trinitrix.mirax.gesture.rendezvous"
        const val METHOD_REGISTER = "register"
        const val EXTRA_SLOT = "slot"
        const val EXTRA_WATCHDOG = "watchdog"
        const val EXTRA_HOST_DEATH = "hostDeath"
        const val RESULT_OK = "ok"
        internal val ALLOWED_PRIVILEGED_UIDS = setOf(0, 2000)
        internal const val MAX_PENDING = 8
        internal val registry = GestureLeaseRendezvous<IGestureLeaseService>()
        private val hostDeathToken = Binder()
    }
}
