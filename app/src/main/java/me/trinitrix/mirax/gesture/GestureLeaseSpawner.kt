package me.trinitrix.mirax.gesture

import android.content.AttributionSource
import android.content.Context
import android.hardware.display.DisplayManager
import android.os.Binder
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Process
import android.util.Log
import android.view.Display
import java.io.BufferedReader
import java.io.InputStreamReader
import kotlin.system.exitProcess
import org.lsposed.hiddenapibypass.HiddenApiBypass

/**
 * One parsed stdin spawn request.
 *
 * @param slot Watchdog slot this spawner publishes.
 * @param nonce Single-use rendezvous key for the matching H registration.
 */
internal data class SpawnSpec(val slot: BrokerSlot, val nonce: String)

/**
 * @param line Single stdin line, exactly `<A|B>\t<32..64 lowercase hex nonce>`.
 * @return Parsed spawn request, or null for blank, malformed, or mistyped input.
 */
internal fun parseSpawnInput(line: String?): SpawnSpec? {
    if (line.isNullOrBlank()) return null
    val parts = line.split('\t')
    if (parts.size != 2) return null
    val slot = try {
        BrokerSlot.valueOf(parts[0])
    } catch (_ignored: IllegalArgumentException) {
        return null
    }
    val nonce = parts[1]
    if (!GestureLeaseRendezvous.isValidNonce(nonce)) return null
    return SpawnSpec(slot, nonce)
}

/**
 * Privileged `app_process` entry publishing one watchdog Binder into the H rendezvous.
 *
 * Reads one `<slot>\t<nonce>` line from stdin (never from process arguments), bootstraps the real
 * Mirax app Context, publishes this process's watchdog Binder, attaches H death, then serves Binder
 * until death. Any failure self-terminates with exit 1 so no orphan lingers.
 */
object GestureLeaseSpawner {
    private const val TAG = "MiraxGestureSpawner"
    private const val APP_PACKAGE = "me.trinitrix.mirax"
    private const val PUBLISH_TIMEOUT_MS = 10_000L
    private const val PUBLISH_TAG = "mirax-gesture-lease"

    /**
     * Single-shot publish: stdin line in, watchdog Binder out, then Binder service until death.
     *
     * @param args Unused; the nonce is never read from process arguments.
     */
    @JvmStatic
    fun main(args: Array<String>) {
        try {
            val spec = parseSpawnInput(BufferedReader(InputStreamReader(System.`in`)).readLine())
            if (spec == null) {
                Log.e(TAG, "Invalid spawn input")
                exitProcess(1)
            }
            Looper.prepareMainLooper()
            val mainHandler = Handler(Looper.getMainLooper())
            val prePublishTimeout = Runnable {
                Log.e(TAG, "Publish timed out; exiting own spawner")
                exitProcess(1)
            }
            mainHandler.postDelayed(prePublishTimeout, PUBLISH_TIMEOUT_MS)
            HiddenApiBypass.addHiddenApiExemptions("")
            val packageContext = bootstrapAppContext()
            val service = GestureLeaseUserService(packageContext, GestureLeaseUserService.ALLOWED_SERVICE_UIDS)
            if (!publishWatchdog(spec, service)) {
                exitProcess(1)
            }
            mainHandler.removeCallbacks(prePublishTimeout)
            Log.i(TAG, "Published watchdog slot=${spec.slot}")
            Looper.loop()
        } catch (error: Throwable) {
            Log.e(TAG, "Spawner bootstrap failed", error)
            exitProcess(1)
        }
    }

    /**
     * @return Real Mirax app Context whose op package survives display-context derivation.
     * @throws ReflectiveOperationException If the platform bootstrap or attribution is unavailable.
     */
    private fun bootstrapAppContext(): Context {
        val activityThreadClass = Class.forName("android.app.ActivityThread")
        val activityThread = activityThreadClass.getMethod("systemMain").invoke(null)
        val systemContext = activityThreadClass.getMethod("getSystemContext").invoke(activityThread) as? Context
            ?: error("System Context unavailable")
        val seed = systemContext.createPackageContext(APP_PACKAGE, Context.CONTEXT_IGNORE_SECURITY)
        val loadedApk = seed.javaClass.getDeclaredField("mPackageInfo").apply { isAccessible = true }.get(seed)
            ?: error("Mirax LoadedApk unavailable")
        val contextImplClass = Class.forName("android.app.ContextImpl")
        val loadedApkClass = Class.forName("android.app.LoadedApk")
        val createAppContext = contextImplClass.getDeclaredMethod("createAppContext", activityThreadClass, loadedApkClass)
            .apply { isAccessible = true }
        val appContext = createAppContext.invoke(null, activityThread, loadedApk) as? Context
            ?: error("Mirax app Context unavailable")
        check(appContext.opPackageName == APP_PACKAGE) { "app context op package mismatch" }
        val displayManager = systemContext.getSystemService(DisplayManager::class.java)
            ?: error("display manager unavailable")
        val display = displayManager.getDisplay(Display.DEFAULT_DISPLAY) ?: error("default display unavailable")
        check(appContext.createDisplayContext(display).opPackageName == APP_PACKAGE) {
            "display context op package mismatch"
        }
        return appContext
    }

    /**
     * @param spec Parsed slot and single-use nonce for this publish.
     * @param service Watchdog whose Binder is published exactly once.
     * @return Whether H accepted the publish and host death is now attached.
     * @throws ReflectiveOperationException If the hidden AMS provider APIs are unavailable.
     */
    private fun publishWatchdog(spec: SpawnSpec, service: GestureLeaseUserService): Boolean {
        val token = Binder()
        val manager = Class.forName("android.app.ActivityManager").getDeclaredMethod("getService")
            .apply { isAccessible = true }.invoke(null) ?: run {
            Log.e(TAG, "ActivityManager service unavailable")
            return false
        }
        val getProvider = manager.javaClass.getDeclaredMethod(
            "getContentProviderExternal", String::class.java, Int::class.javaPrimitiveType,
            IBinder::class.java, String::class.java,
        ).apply { isAccessible = true }
        val holder = getProvider.invoke(manager, GestureLeaseRendezvousProvider.AUTHORITY, 0, token, PUBLISH_TAG)
            ?: run {
                Log.e(TAG, "Rendezvous provider unavailable")
                return false
            }
        try {
            val remote = holder.javaClass.getDeclaredField("provider").apply { isAccessible = true }.get(holder)
                ?: run {
                    Log.e(TAG, "Rendezvous provider connection unavailable")
                    return false
                }
            val callMethod = remote.javaClass.getMethod(
                "call", AttributionSource::class.java, String::class.java, String::class.java,
                String::class.java, Bundle::class.java,
            ).apply { isAccessible = true }
            val extras = Bundle().apply {
                putString(GestureLeaseRendezvousProvider.EXTRA_SLOT, spec.slot.name)
                putBinder(GestureLeaseRendezvousProvider.EXTRA_WATCHDOG, service.asBinder())
            }
            val source = AttributionSource.Builder(Process.myUid()).setPackageName(APP_PACKAGE).build()
            val result = callMethod.invoke(
                remote, source, GestureLeaseRendezvousProvider.AUTHORITY,
                GestureLeaseRendezvousProvider.METHOD_REGISTER, spec.nonce, extras,
            ) as? Bundle
            if (result?.getBoolean(GestureLeaseRendezvousProvider.RESULT_OK) != true) {
                Log.e(TAG, "Rendezvous rejected publish slot=${spec.slot}")
                return false
            }
            val hostDeath = result.getBinder(GestureLeaseRendezvousProvider.EXTRA_HOST_DEATH)
            if (hostDeath == null || !service.attachHostDeath(hostDeath)) {
                Log.e(TAG, "Host death attach failed")
                return false
            }
            return true
        } finally {
            try {
                manager.javaClass.getDeclaredMethod(
                    "removeContentProviderExternalAsUser", String::class.java, IBinder::class.java,
                    Int::class.javaPrimitiveType,
                ).apply { isAccessible = true }
                    .invoke(manager, GestureLeaseRendezvousProvider.AUTHORITY, token, 0)
            } catch (error: Exception) {
                Log.w(TAG, "Cannot release rendezvous connection", error)
            }
        }
    }
}
