package me.trinitrix.mirax.host

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.net.Uri
import android.os.Binder
import android.os.Bundle
import android.os.IBinder
import android.os.SystemClock
import android.util.Log
import me.trinitrix.mirax.helper.HelperCommandChannel
import java.util.concurrent.CompletableFuture

/** One pending registration per command, independent of gesture leases. */
internal class HelperCommandRendezvous<T : Any> {
    data class Offer<T>(val publisherUid: Int, val endpoint: T)
    enum class Delivery { ACCEPTED, WRONG_CALLER, INVALID, MISSING, EXPIRED }

    private class Pending<T>(val expiry: Long, val future: CompletableFuture<Offer<T>>)
    private val pending = mutableMapOf<String, Pending<T>>()

    /** Registers an unused nonce, expiring old entries before enforcing the cap of eight. */
    fun register(nonce: String, expiry: Long, now: Long): CompletableFuture<Offer<T>>? = synchronized(pending) {
        if (expiry <= now || !HelperCommandChannel.isValidNonce(nonce)) return null
        pending.entries.removeIf { it.value.expiry <= now }
        if (pending.size >= 8 || nonce in pending) return null
        CompletableFuture<Offer<T>>().also { pending[nonce] = Pending(expiry, it) }
    }

    /** Removes a matching entry exactly once; malformed or mismatched offers do not consume it. */
    fun deliver(uid: Int, pid: Int, nonce: String?, endpoint: T?, now: Long): Delivery {
        if (!HelperCommandChannel.isPublisherUid(uid) || pid <= 0) return Delivery.WRONG_CALLER
        if (nonce == null || !HelperCommandChannel.isValidNonce(nonce) || endpoint == null) return Delivery.INVALID
        val attempt = synchronized(pending) { pending.remove(nonce) } ?: return Delivery.MISSING
        if (attempt.expiry <= now) return Delivery.EXPIRED
        attempt.future.complete(Offer(uid, endpoint))
        return Delivery.ACCEPTED
    }

    /** Drops the caller's pending registration when the exchange ends. */
    fun cancel(nonce: String) {
        synchronized(pending) { pending.remove(nonce) }
    }
}

/** Receives shell/root command Binders, never commands, in the main Mirax process. */
class HelperCommandRendezvousProvider : ContentProvider() {
    override fun onCreate(): Boolean = true

    override fun call(method: String, arg: String?, extras: Bundle?): Bundle? {
        val uid = Binder.getCallingUid()
        val pid = Binder.getCallingPid()
        if (!HelperCommandChannel.isPublisherUid(uid) || pid <= 0) {
            Log.d(TAG, "publish caller_uid=$uid caller_pid=$pid outcome=WRONG_CALLER")
            return null
        }
        if (method != HelperCommandChannel.PUBLISH || arg == null || !HelperCommandChannel.isValidNonce(arg)) return null
        val binder = extras?.getBinder(HelperCommandChannel.EXTRA_COMMAND)?.takeUnless { it is Binder || !it.isBinderAlive }
        val delivery = registry.deliver(uid, pid, arg, binder, SystemClock.elapsedRealtime())
        Log.d(TAG, "publish nonce_id=${HelperCommandChannel.nonceId(arg)} caller_uid=$uid caller_pid=$pid outcome=$delivery")
        if (delivery != HelperCommandRendezvous.Delivery.ACCEPTED) return null
        return Bundle().apply {
            putBoolean(HelperCommandChannel.RESULT_OK, true)
            putBinder(HelperCommandChannel.EXTRA_HOST_DEATH, hostDeath)
        }
    }

    override fun query(uri: Uri, projection: Array<out String>?, selection: String?,
        selectionArgs: Array<out String>?, sortOrder: String?): Cursor? = null

    override fun getType(uri: Uri): String? = null
    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int = 0

    companion object {
        private const val TAG = "MiraxHelperRendezvous"
        internal val registry = HelperCommandRendezvous<IBinder>()
        private val hostDeath = Binder()
    }
}
