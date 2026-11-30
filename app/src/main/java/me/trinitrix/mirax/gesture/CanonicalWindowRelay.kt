package me.trinitrix.mirax.gesture

import android.os.Binder
import android.os.IBinder
import android.os.Parcel
import android.util.Log

/**
 * W-owned canonical R1, forwarding original oneway payloads only to exact H A1 under a live lease.
 * SYSTEM-only extras are opaque inbound notifications on trusted local IWindow/Stub codes, not
 * privileged Session API admission. Paired App UID still needs one of the two fully typed callbacks
 * proven to traverse ordinary G's observed transaction mode. PID0 is unavailable, not G proof:
 * this retains the explicit whole-App-UID trust boundary for Binder oneway callbacks.
 */
internal class CanonicalWindowRelay(
    private val callbacks: GesturePlatformContract.Callbacks,
    private val appUid: Int,
    private val managedPid: Int,
    private val clientWindow: IBinder,
    private val isPaired: () -> Boolean,
    private val isLive: () -> Boolean,
) : Binder() {
    init { attachInterface(null, DESCRIPTOR) }

    override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
        if (code == IBinder.INTERFACE_TRANSACTION) {
            val callerUid = Binder.getCallingUid()
            val callerPid = Binder.getCallingPid()
            if (!permitsDescriptorQuery(callerUid, callerPid, flags, appUid, managedPid)) {
                reject("unauthorized descriptor query: uid=$callerUid pid=$callerPid flags=$flags")
            }
            return super.onTransact(code, data, reply, flags)
        }
        val callerUid = Binder.getCallingUid()
        val callerPid = Binder.getCallingPid()
        val paired = isPaired()
        if (!permitsCallback(callbacks, callerUid, callerPid, code, flags, appUid, managedPid, paired, true)) {
            reject("unauthorized callback: uid=$callerUid pid=$callerPid code=$code flags=$flags")
        }
        val position = data.dataPosition()
        try {
            data.enforceInterface(DESCRIPTOR)
        } catch (error: RuntimeException) {
            reject("malformed or mismatched interface descriptor: ${error.message}", error)
        } finally {
            data.setDataPosition(position)
        }
        if (!permitsCallback(callbacks, callerUid, callerPid, code, flags, appUid, managedPid, paired, isLive())) {
            Log.w(TAG, "drop callback after terminal route/lease: code=$code")
            return true
        }
        return try {
            clientWindow.transact(code, data, reply, flags)
        } catch (error: Exception) {
            Log.w(TAG, "failed to forward callback to client window: code=$code", error)
            true
        }
    }

    /** @return Never returns; an unauthenticated callback cannot touch H or decoded native handles. */
    private fun reject(reason: String, cause: RuntimeException? = null): Nothing {
        val message = "rejected uid=${Binder.getCallingUid()} pid=${Binder.getCallingPid()}: $reason"
        if (cause == null) Log.w(TAG, message) else Log.w(TAG, message, cause)
        throw SecurityException(reason, cause)
    }

    internal companion object {
        private const val TAG = "CanonicalWindowRelay"
        const val DESCRIPTOR = "android.view.IWindow"
        const val SYSTEM_UID = 1000

        /**
         * @param isLive Local final-delivery check; sender authentication precedes descriptor validation.
         * @return Whether kernel identity/oneway/code, pairing and live delivery all permit this callback.
         */
        fun permitsCallback(
            callbacks: GesturePlatformContract.Callbacks,
            callerUid: Int,
            callerPid: Int,
            code: Int,
            flags: Int,
            appUid: Int,
            managedPid: Int,
            isPaired: Boolean,
            isLive: Boolean,
        ): Boolean {
            if (!isLive || flags and IBinder.FLAG_ONEWAY == 0 || code !in callbacks.methods) return false
            if (callerUid == SYSTEM_UID) return true
            if (callerUid != appUid || !isPaired || managedPid <= 0 || code !in callbacks.managedCodes) return false
            return callerPid == 0 || (callerPid > 0 && callerPid == managedPid)
        }

        /** @return Only the system or the fixed App UID can query this descriptor. */
        fun permitsDescriptorQuery(callerUid: Int, callerPid: Int, flags: Int, appUid: Int, managedPid: Int): Boolean {
            if (callerUid == SYSTEM_UID) return true
            if (callerUid != appUid) return false
            return if (flags and IBinder.FLAG_ONEWAY != 0) callerPid == 0 || callerPid == managedPid else callerPid > 0
        }
    }
}
