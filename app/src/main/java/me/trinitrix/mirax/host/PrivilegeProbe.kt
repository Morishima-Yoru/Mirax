package me.trinitrix.mirax.host

import android.content.Context
import android.content.pm.PackageManager
import android.net.wifi.WifiManager
import android.os.Handler
import android.os.Looper
import android.util.Log
import me.trinitrix.mirax.helper.Helper
import me.trinitrix.mirax.session.PrivilegeReport
import rikka.shizuku.Shizuku
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/**
 * Environment adapter that observes Shizuku and the helper without starting them.
 *
 * Never installs, starts, or keeps Shizuku alive. Never spawns the helper when a
 * privilege path disappears. Helper UID probes run on a worker thread and feed
 * a cached state so the main thread never waits on the helper exchange.
 */
object PrivilegeProbe {
    private const val TAG = "MiraxPrivilege"
    private const val REQUEST_CODE = 0x4D58
    internal const val UI_PROBE_TIMEOUT_MS = 250

    private val mainHandler by lazy { Handler(Looper.getMainLooper()) }
    private val helperScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val helperRunning = AtomicBoolean(false)
    private val helperRefreshInFlight = AtomicBoolean(false)
    private val pendingHelperCallback = AtomicReference<(() -> Unit)?>(null)
    private val helperLock = Any()

    /**
     * Test-only exchange seam for the helper socket; production delegates to [HelperClient].
     *
     * @param command command without the trailing newline
     * @param timeoutMs maximum wait for the entire exchange
     */
    internal var exchangeCommand: (command: String, timeoutMs: Int) -> String =
        { command, timeoutMs -> HelperClient.exchange(command, timeoutMs = timeoutMs) }

    /** Test seam for scheduling the worker-side helper probe. */
    internal var ioRunner: (Runnable) -> Unit = { task -> helperScope.launch { task.run() } }

    /** Test seam for posting the helper-changed callback to the main thread. */
    internal var mainPoster: (Runnable) -> Unit = { task -> mainHandler.post(task) }

    /**
     * Observe current privilege paths without blocking on the helper exchange.
     *
     * Helper state reflects the latest asynchronous probe scheduled through
     * [refreshHelperAsync]; Shizuku and cached root state are read directly.
     *
     * @param context Application or activity context used for permission checks.
     * @return Privilege report for the Mirax session.
     */
    fun probe(context: Context): PrivilegeReport {
        if (isHotspotActive(context)) {
            Log.d(TAG, "Hotspot active, skipping privilege probe")
            return PrivilegeReport(rootAvailable = helperPathsAllowed() && RootHelper.availableCached())
        }

        val shizuku = probeShizuku()
        return PrivilegeReport(
            shizukuServiceRunning = shizuku.serviceRunning,
            shizukuAuthorized = shizuku.authorized,
            helperRunning = helperRunning.get(),
            rootAvailable = helperPathsAllowed() && RootHelper.availableCached(),
        )
    }

    /**
     * Observe all privilege paths with a fresh helper UID exchange.
     *
     * Blocking for up to [UI_PROBE_TIMEOUT_MS]; call only from a worker thread.
     *
     * @param context Application or activity context used for permission checks.
     * @return Privilege report with the freshly observed helper state.
     */
    fun probeFresh(context: Context): PrivilegeReport {
        if (isHotspotActive(context)) {
            Log.d(TAG, "Hotspot active, skipping privilege probe")
            return PrivilegeReport(rootAvailable = helperPathsAllowed() && RootHelper.availableCached())
        }

        val shizuku = probeShizuku()
        val uid = helperUid(UI_PROBE_TIMEOUT_MS)
        val running = uid != null
        val previous = helperRunning.getAndSet(running)
        if (previous != running) {
            logHelperTransition(previous, running, uid)
        }
        return PrivilegeReport(
            shizukuServiceRunning = shizuku.serviceRunning,
            shizukuAuthorized = shizuku.authorized,
            helperRunning = running,
            rootAvailable = helperPathsAllowed() && RootHelper.availableCached(),
        )
    }

    /**
     * Refresh cached helper state on a worker thread.
     *
     * Coalesces concurrent requests; the latest callback is invoked on the main
     * thread when the cached state changed.
     *
     * @param onChanged Callback invoked on the main thread after a changed probe.
     */
    fun refreshHelperAsync(onChanged: () -> Unit) {
        synchronized(helperLock) {
            if (helperRefreshInFlight.get()) {
                pendingHelperCallback.set(onChanged)
                return
            }
            helperRefreshInFlight.set(true)
            pendingHelperCallback.set(onChanged)
        }
        ioRunner(Runnable { runHelperRefresh() })
    }

    /**
     * @return cached helper state from the last asynchronous or fresh probe.
     */
    internal fun cachedHelperRunning(): Boolean = helperRunning.get()

    /** Restore production seams and clear cached helper state for unit tests. */
    internal fun resetForTests() {
        synchronized(helperLock) {
            helperRunning.set(false)
            helperRefreshInFlight.set(false)
            pendingHelperCallback.set(null)
        }
        exchangeCommand = { command, timeoutMs -> HelperClient.exchange(command, timeoutMs = timeoutMs) }
        ioRunner = { task -> helperScope.launch { task.run() } }
        mainPoster = { task -> mainHandler.post(task) }
    }

    private fun runHelperRefresh() {
        val uid = helperUid(UI_PROBE_TIMEOUT_MS)
        val running = uid != null
        val previous = helperRunning.getAndSet(running)
        if (previous != running) {
            logHelperTransition(previous, running, uid)
        }
        val callback = synchronized(helperLock) {
            val pending = pendingHelperCallback.getAndSet(null)
            helperRefreshInFlight.set(false)
            pending
        }
        if (previous != running && callback != null) {
            mainPoster(Runnable { callback() })
        }
    }

    private fun logHelperTransition(previous: Boolean, running: Boolean, uid: Int?) {
        if (running) {
            Log.i(TAG, "Helper state: ${if (previous) "running" else "absent"} -> running uid=$uid")
        } else {
            Log.i(TAG, "Helper probe failed: helper state running -> absent (no UID reply within ${UI_PROBE_TIMEOUT_MS}ms)")
        }
    }

    private fun isHotspotActive(context: Context): Boolean {
        // Skip privilege probing when hotspot is active - Wi-Fi Direct conflicts with hotspot
        val appContext = context.applicationContext ?: context
        val wifiManager = appContext.getSystemService(WifiManager::class.java)
        var hotspotActive = false
        try {
            val method = wifiManager?.javaClass?.getDeclaredMethod("isWifiApEnabled")
            val isApEnabled = method?.invoke(wifiManager) as? Boolean
            hotspotActive = isApEnabled == true
        } catch (e: Exception) {
            Log.d(TAG, "Cannot check hotspot state via reflection", e)
        }
        return hotspotActive
    }

    /**
     * Check whether the privileged helper responds to commands.
     *
     * @return true when the helper socket reports a valid UID
     */
    fun isHelperRunning(): Boolean = helperUid() != null

    /**
     * UID reported by the process currently bound to the helper socket.
     *
     * @param timeoutMs maximum wait for a responsive helper
     * @return reported UID, or null when no helper responds within the deadline
     */
    fun helperUid(timeoutMs: Int = Helper.COMMAND_TIMEOUT_MS): Int? {
        // Trial never opens the helper socket.
        if (!helperPathsAllowed()) return null
        return try {
            val response = exchangeCommand("UID", timeoutMs)
            response.toIntOrNull() ?: run {
                Log.w(TAG, "Helper returned invalid UID: $response")
                null
            }
        } catch (err: HelperUnavailableException) {
            Log.d(TAG, "Helper UID query: ${err.message}")
            null
        } catch (err: IOException) {
            Log.w(TAG, "Helper UID query failed: ${err.message ?: err.javaClass.simpleName}")
            null
        } catch (err: RuntimeException) {
            Log.w(TAG, "Helper UID query rejected", err)
            null
        }
    }

    /**
     * Ask Shizuku for permission when the session says this stay should request once.
     *
     * @param context Activity context; unused by Shizuku.requestPermission but kept
     *     for a stable host-facing signature.
     */
    @Suppress("UNUSED_PARAMETER")
    fun requestShizukuPermission(context: Context) {
        try {
            if (!Shizuku.pingBinder()) {
                Log.i(TAG, "Shizuku binder unavailable; skip permission request")
                return
            }
            if (Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED) {
                return
            }
            Shizuku.requestPermission(REQUEST_CODE)
        } catch (err: IllegalStateException) {
            Log.w(TAG, "Shizuku permission request failed", err)
        } catch (err: RuntimeException) {
            Log.w(TAG, "Shizuku permission request failed", err)
        }
    }

    /** Stop the currently listening helper process. */
    fun requestStopHelper() {
        // Trial never signals the shared helper.
        if (!helperPathsAllowed()) return
        try {
            if (exchangeCommand("STOP", Helper.COMMAND_TIMEOUT_MS) != "OK") {
                Log.w(TAG, "Helper stop was rejected")
            }
        } catch (err: IOException) {
            Log.w(TAG, "Helper stop failed (helper may already be gone)", err)
        }
    }

    private data class ShizukuProbe(
        val serviceRunning: Boolean,
        val authorized: Boolean,
    )

    private fun probeShizuku(): ShizukuProbe {
        return try {
            if (!Shizuku.pingBinder()) {
                return ShizukuProbe(serviceRunning = false, authorized = false)
            }
            val authorized =
                Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
            ShizukuProbe(serviceRunning = true, authorized = authorized)
        } catch (err: IllegalStateException) {
            Log.w(TAG, "Shizuku probe failed", err)
            ShizukuProbe(serviceRunning = false, authorized = false)
        } catch (err: RuntimeException) {
            Log.w(TAG, "Shizuku probe failed", err)
            ShizukuProbe(serviceRunning = false, authorized = false)
        }
    }
}
