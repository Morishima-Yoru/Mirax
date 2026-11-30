package me.trinitrix.mirax.gesture

import android.os.Binder
import android.os.IBinder
import android.os.Parcel
import android.util.Log

/**
 * Real W-owned C1 for the trusted one-method, typed oneway IWindowSessionCallback contract.
 * Animator scale carries no handles/resources; it is validated and consumed, not forwarded to H.
 *
 * @param animator Actual local Stub-derived callback contract, never an IPC argument.
 * @param managedUid Fixed expected App UID captured by W registration.
 * @param managedPid Actual synchronous G caller PID captured by W registration.
 * @param isLive Local authoritative registration/lease check; terminal callbacks are dropped.
 */
internal class OwnedWindowSessionCallback(
    private val animator: GesturePlatformContract.Animator,
    private val managedUid: Int,
    private val managedPid: Int,
    private val isLive: () -> Boolean,
) : Binder() {
    init {
        attachInterface(null, DESCRIPTOR)
    }

    /** Authenticates kernel caller UID/flags before consuming the single known float payload. */
    override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
        if (code == IBinder.INTERFACE_TRANSACTION) {
            if (!permitsDescriptorQuery(Binder.getCallingUid(), Binder.getCallingPid(), flags, managedUid, managedPid)) {
                reject("foreign/asynchronous descriptor query")
            }
            return super.onTransact(code, data, reply, flags)
        }
        if (!permitsAnimatorCallback(animator, Binder.getCallingUid(), code, flags)) {
            reject("unsupported or unauthorized transaction=$code flags=$flags")
        }
        val scale = try {
            data.enforceInterface(DESCRIPTOR)
            if (!acceptsPayloadSize(data.dataAvail())) reject("animator callback requires exactly one float")
            data.readFloat().also { data.enforceNoDataAvail() }
        } catch (error: RuntimeException) {
            Log.w(TAG, "Malformed animator callback payload", error)
            throw error
        }
        if (!acceptsScale(scale)) reject("invalid animator scale=$scale")
        if (!isLive()) {
            Log.w(TAG, "drop animator scale after terminal registration")
            return true
        }
        Log.d(TAG, "consume animator scale=$scale")
        return true
    }

    /** @return Never returns; rejecting unknown data must not silently accept future resource methods. */
    private fun reject(reason: String): Nothing {
        Log.w(TAG, "rejected uid=${Binder.getCallingUid()} pid=${Binder.getCallingPid()}: $reason")
        throw SecurityException(reason)
    }

    internal companion object {
        private const val TAG = "MiraxSessionCallback"
        const val DESCRIPTOR = "android.view.IWindowSessionCallback"
        private const val SYSTEM_UID = 1000

        /**
         * @return Only the fixed system UID may deliver the pinned oneway callback transaction.
         * Oneway has no reliable PID; this authenticates the system UID, not a unique system process.
         */
        fun permitsAnimatorCallback(animator: GesturePlatformContract.Animator, callerUid: Int, code: Int, flags: Int): Boolean =
            callerUid == SYSTEM_UID && code == animator.transactionCode && flags and IBinder.FLAG_ONEWAY != 0

        /** @return Whether a synchronous descriptor read is from WMS or the registered G process. */
        fun permitsDescriptorQuery(callerUid: Int, callerPid: Int, flags: Int, managedUid: Int, managedPid: Int): Boolean =
            flags and IBinder.FLAG_ONEWAY == 0 &&
                (callerUid == SYSTEM_UID || (callerUid == managedUid && callerPid > 0 && callerPid == managedPid))

        /** @return Whether decoding can consume exactly one float, including explicit underflow rejection. */
        fun acceptsPayloadSize(bytes: Int): Boolean = bytes == Float.SIZE_BYTES

        /** @return Whether this resource-free scalar has the platform's finite non-negative shape. */
        fun acceptsScale(scale: Float): Boolean = scale.isFinite() && scale >= 0f
    }
}
