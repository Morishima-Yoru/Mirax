package me.trinitrix.mirax.gesture

import android.app.Application
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.Binder
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.IInterface
import android.os.Looper
import android.os.Process
import android.os.SystemClock
import android.util.Log
import android.view.View
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import me.trinitrix.mirax.gesture.internal.GestureProtectionController
import me.trinitrix.mirax.gesture.internal.GestureProtectionController.Cancellation
import me.trinitrix.mirax.gesture.internal.GestureProtectionController.Connection
import me.trinitrix.mirax.gesture.internal.GestureProtectionController.Events
import me.trinitrix.mirax.gesture.internal.GestureProtectionController.Failure
import me.trinitrix.mirax.gesture.internal.GestureProtectionController.MainToken
import me.trinitrix.mirax.gesture.internal.GestureProtectionController.Member
import me.trinitrix.mirax.gesture.internal.GestureProtectionController.Reason
import me.trinitrix.mirax.gesture.internal.GestureProtectionController.RootToken
import me.trinitrix.mirax.helper.Helper
import me.trinitrix.mirax.host.HelperClient
import me.trinitrix.mirax.host.PrivilegeProbe
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Real separate Helper-spawner/AMS bindings, independent IO/default timers, H MAIN heartbeats, and the shared process-lifetime H root looper.
 *
 * Shizuku is NEVER used or probed here. The watchdog path is a `mirax-helper` socket spawn plus a
 * [GestureLeaseRendezvousProvider] publish; everything else is identical to [AndroidGestureActivationBindings],
 * including the shared root looper from [AndroidGestureActivationBindings.ensureRootHandler] (never a second one).
 * [contentFactory] runs on the root looper inside [HostRootLifetime.create], never on MAIN.
 * It may only build a plain unparented view from the supplied WindowContext. Activity, UIBC,
 * and PictureContactState stay on MAIN; later UI must copy a MotionEvent and post the existing mapping there.
 * Renewal stays on MAIN. This class does not renew from IO or from the root looper.
 *
 * @param applicationContext Own normal H application context, validated before any binding.
 * @param retirementTrace Null in production; shared primitive-only diagnostics for one native-retirement case.
 * @param contentFactory Own-WindowContext content. Invoked on the dedicated root looper only.
 * @param helper Socket transport for UID/spawn/kill; production is [SocketHelperGestureTransport].
 */
internal class HelperGestureActivationBindings(
    private val applicationContext: Context,
    override val retirementTrace: GestureProtectionController.RetirementTrace? = null,
    private val contentFactory: (Context) -> View,
    private val helper: HelperGestureTransport = SocketHelperGestureTransport,
) : GestureProtectionController.Bindings {
    private val io = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val timers = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val main = Handler(Looper.getMainLooper())
    @Volatile
    private var platform: GesturePlatformContract? = null

    override val hostPid: Int get() = Process.myPid()

    override fun preflight(): Failure? = AndroidGestureActivationBindings.preflightDecision(
        sdkInt = Build.VERSION.SDK_INT,
        checkIdentity = ::checkAppIdentity,
        probeContract = ::probeContract,
        checkShizuku = ::checkHelper,
    )

    /**
     * @return Null for the sole-package normal H context, otherwise a typed denial.
     */
    private fun checkAppIdentity(): Failure? {
        try {
            if (applicationContext !== applicationContext.applicationContext ||
                applicationContext.packageName != GestureSessionProcess.APP_PACKAGE ||
                applicationContext.applicationInfo.uid != Process.myUid() ||
                Application.getProcessName() != GestureSessionProcess.APP_PACKAGE ||
                applicationContext.packageManager.getPackagesForUid(Process.myUid())?.singleOrNull() != GestureSessionProcess.APP_PACKAGE
            ) return Failure(Reason.FOREIGN_CONTEXT, "Own sole-package normal H application context required")
        } catch (error: Exception) {
            return Failure(Reason.FOREIGN_CONTEXT, "Cannot validate own H application context", error)
        }
        return null
    }

    /**
     * @return Null after resolving the platform contract; throws on an unknown contract.
     */
    private fun probeContract(): Failure? {
        platform = GesturePlatformContract.resolve(Build.VERSION.SDK_INT)
        return null
    }

    /**
     * @return Null when a usable Helper is present, otherwise an honest typed denial.
     */
    private fun checkHelper(): Failure? = try {
        when (val uid = helper.helperUid()) {
            null -> Failure(Reason.MANAGER_UNAVAILABLE, "Helper is unavailable")
            in GestureLeaseUserService.ALLOWED_SERVICE_UIDS -> null
            else -> Failure(Reason.WRONG_SHIZUKU_UID, "Helper must run as UID 0 or 2000")
        }
    } catch (error: Exception) {
        Failure(Reason.MANAGER_UNAVAILABLE, "Helper capability preflight failed", error)
    }

    override fun ownerDeath(): IBinder = Binder()

    override fun connection(tag: String, slot: BrokerSlot, events: Events): Connection = HelperConnection(tag, slot, events)

    /** The real Android boundary admits one extra unarmed binding pair for standby prewarm. */
    override val standbySupported: Boolean get() = true

    override fun execute(action: Runnable): Boolean {
        io.launch { action.run() }
        return true
    }

    override fun timeout(delayMs: Long, action: Runnable): Cancellation {
        val job = timers.launch {
            delay(delayMs)
            action.run()
        }
        return object : Cancellation {
            override fun cancel() { job.cancel() }
        }
    }

    override fun isMainThread(): Boolean = Looper.myLooper() === Looper.getMainLooper()

    override fun postMain(token: MainToken, delayMs: Long, action: Runnable): Boolean =
        main.postDelayed(action, token, delayMs)

    override fun cancelMain(token: MainToken) { main.removeCallbacksAndMessages(token) }

    override fun isRootThread(): Boolean {
        val handler = AndroidGestureActivationBindings.peekRootHandler() ?: return false
        return Looper.myLooper() === handler.looper
    }

    override fun postRoot(token: RootToken, delayMs: Long, action: Runnable): Boolean =
        AndroidGestureActivationBindings.ensureRootHandler().postDelayed(action, token, delayMs)

    override fun cancelRoot(token: RootToken) {
        val handler = AndroidGestureActivationBindings.peekRootHandler() ?: return
        handler.removeCallbacksAndMessages(token)
    }

    override fun fixedSession(binder: IBinder): IInterface {
        val session = requireNotNull(platform).root.sessionAsInterface
            .invoke(null, binder) as? IInterface ?: error("G returned no platform fixed S1 interface")
        check(session.asBinder() === binder) { "Fixed S1 conversion changed Binder identity" }
        return session
    }

    override fun root(session: IInterface, watchdog: IGestureLeaseService, lease: IBinder,
        broker: IManagedSessionBroker, lifetime: IBinder): Result<HostRootLifetime> {
        check(isRootThread()) { "Actual root factory must execute on the H root looper" }
        check(!isMainThread()) { "Actual root factory must not execute on H MAIN" }
        return HostRootLifetime.create(applicationContext, session, watchdog, lease, broker, lifetime,
            platform = requireNotNull(platform), retirementTrace = retirementTrace, contentFactory = contentFactory)
    }

    /** Immutable activation-specific W nonce/slot and one distinct platform ServiceConnection object. */
    private inner class HelperConnection(private val tag: String, private val slot: BrokerSlot, private val events: Events) : Connection {
        private val nonce = GestureLeaseNonce.generate()
        private val nonceRegistered = AtomicBoolean(false)
        private val watchdogPublished = AtomicBoolean(false)
        private val removed = AtomicBoolean(false)
        private val managedConnection = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
                if (binder == null) {
                    events.lost(Member.MANAGED, "null connected Binder")
                    return
                }
                try {
                    val service = IManagedSessionBroker.Stub.asInterface(binder)
                        ?: error("No G interface")
                    events.managedConnected(service)
                } catch (error: Exception) {
                    events.lost(Member.MANAGED, "G interface conversion failed", error)
                }
            }
            override fun onServiceDisconnected(name: ComponentName?) {
                events.lost(Member.MANAGED, "service disconnected")
            }
            override fun onBindingDied(name: ComponentName?) {
                events.lost(Member.MANAGED, "binding died")
            }
            override fun onNullBinding(name: ComponentName?) {
                events.lost(Member.MANAGED, "null binding")
            }
        }

        /**
         * Registers the rendezvous nonce, then performs blocking socket IO to spawn W.
         * Callers run this off-MAIN, exactly like `Shizuku.bindUserService` semantics.
         */
        override fun bindWatchdog() {
            val now = SystemClock.elapsedRealtime()
            val accepted = GestureLeaseRendezvousProvider.registry.register(
                nonce, slot, now + RENDEZVOUS_TIMEOUT_MS, now,
            ) { received -> onPublished(received.handle) }
            if (!accepted) {
                events.lost(Member.WATCHDOG, "rendezvous register refused")
                return
            }
            nonceRegistered.set(true)
            try {
                val result = helper.spawnGestureLease(slot, tag, nonce)
                if (result != "OK") {
                    events.lost(Member.WATCHDOG, "helper spawn refused: $result")
                }
            } catch (error: IOException) {
                events.lost(Member.WATCHDOG, "helper spawn failed", error)
            }
        }

        override fun bindManaged() {
            val target = if (slot == BrokerSlot.A) ManagedSessionBrokerSlotA::class.java else ManagedSessionBrokerSlotB::class.java
            check(applicationContext.bindService(Intent(applicationContext, target),
                managedConnection, Context.BIND_AUTO_CREATE)) { "AMS refused dedicated G binding" }
        }

        /**
         * @param service Published watchdog handle for the registered nonce.
         */
        private fun onPublished(service: IGestureLeaseService) {
            // Late publish after remove: kill already sent; the W attachHostDeath death-link self-terminates it.
            if (removed.get()) return
            watchdogPublished.set(true)
            events.watchdogConnected(service)
        }

        override fun removeWatchdog() {
            if (!removed.compareAndSet(false, true)) return
            if (nonceRegistered.get()) GestureLeaseRendezvousProvider.registry.cancel(nonce)
            // Always attempt kill, even if spawn failed: KILL is idempotent, and spawn may have
            // succeeded server-side while the "OK" reply was lost.
            runCatching { helper.killGestureLease(tag) }.onFailure { error ->
                Log.w(TAG, "helper kill failed tag=$tag", error)
            }
        }

        override fun unbindManaged() { applicationContext.unbindService(managedConnection) }

        override fun stopWatchingManager() {
            // No Shizuku manager listener; death detection is the armed-epoch W.asBinder().linkToDeath
            // in GestureProtectionController.receive plus the attachHostDeath host-death link.
        }
    }

    companion object {
        private const val TAG = "MiraxHelperGesture"
        internal const val RENDEZVOUS_TIMEOUT_MS = 8_000L
    }
}

/**
 * Socket seam for the Helper-spawned watchdog path; test-only fakes may substitute.
 */
internal interface HelperGestureTransport {
    /**
     * @param timeoutMs Maximum wait for a responsive helper.
     * @return UID reported by the process bound to the helper socket, or null when absent.
     */
    fun helperUid(timeoutMs: Int = Helper.COMMAND_TIMEOUT_MS): Int?

    /**
     * @param slot Watchdog slot for the spawned process suffix.
     * @param tag Unique activation tag.
     * @param nonce Single-use rendezvous key the spawned W must publish.
     * @return Raw helper reply; `"OK"` means the spawn was accepted.
     */
    @Throws(IOException::class)
    fun spawnGestureLease(slot: BrokerSlot, tag: String, nonce: String): String

    /**
     * @param tag Unique activation tag to terminate; idempotent.
     * @return Raw helper reply.
     */
    @Throws(IOException::class)
    fun killGestureLease(tag: String): String
}

/**
 * Production [HelperGestureTransport] over the `mirax-helper` socket.
 *
 * `slot`/`tag`/`nonce` pass through unescaped ONLY because `Helper.java` re-validates strictly;
 * test-only fakes may substitute this transport.
 */
internal object SocketHelperGestureTransport : HelperGestureTransport {
    internal const val SPAWN_TIMEOUT_MS = 8_000
    internal const val KILL_TIMEOUT_MS = 2_000

    override fun helperUid(timeoutMs: Int): Int? = PrivilegeProbe.helperUid(timeoutMs)

    @Throws(IOException::class)
    override fun spawnGestureLease(slot: BrokerSlot, tag: String, nonce: String): String =
        HelperClient.exchange("SPAWN_GESTURE_LEASE\t${slot.name}\t$tag\t$nonce", timeoutMs = SPAWN_TIMEOUT_MS)

    @Throws(IOException::class)
    override fun killGestureLease(tag: String): String =
        HelperClient.exchange("KILL_GESTURE_LEASE\t$tag", timeoutMs = KILL_TIMEOUT_MS)
}
