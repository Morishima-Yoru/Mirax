package me.trinitrix.mirax.gesture

import android.os.IBinder
import android.os.IInterface
import android.util.Log

/** Ordinary-App WMS openSession access; never reads or replaces the global ordinary Session. */
internal object PrivateWindowSession {
    private const val TAG = "MiraxPrivateSession"

    /**
     * @param callback Exact remote W-owned C1, after G's identity/observer readiness checks.
     * @param platform G's independently resolved local structural contract, never supplied over IPC.
     * @return Real S1 under G's actual AMS UID/PID, or logged unavailable without permission adoption.
     */
    fun open(callback: IBinder, platform: GesturePlatformContract): IInterface? = try {
        val windowManagerBinder = platform.getService.invoke(null, "window") as? IBinder
            ?: error("Window manager Binder unavailable")
        check(windowManagerBinder.interfaceDescriptor == "android.view.IWindowManager")
        val manager = platform.managerAsInterface.invoke(null, windowManagerBinder) as? IInterface
            ?: error("Invalid window manager interface")
        val callbackInterface = platform.callbackAsInterface.invoke(null, callback) as? IInterface
            ?: error("Invalid Session callback interface")
        check(callbackInterface.asBinder() === callback) { "Session callback Binder changed" }
        platform.openSession.invoke(manager, callbackInterface) as? IInterface ?: error("Private Session unavailable")
    } catch (error: Exception) {
        // Preserve the reflection wrapper and its original platform cause in the logged traceback.
        Log.e(TAG, "Private openSession failed; activation must retire", error)
        null
    } catch (error: LinkageError) {
        Log.e(TAG, "Hidden-API linkage unavailable; activation must retire", error)
        null
    }
}
