package me.trinitrix.mirax.gesture

import android.app.Application
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.os.Binder
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.IInterface
import android.os.Looper
import android.os.Process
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
import rikka.shizuku.Shizuku

/**
 * Real separate Shizuku/AMS bindings, independent IO/default timers, H MAIN heartbeats, and one process-lifetime H root looper.
 * When the Shizuku Binder is absent, preflight and per-epoch connections fall back to the Helper-spawned
 * watchdog path through one shared [HelperGestureActivationBindings]; a denied Shizuku grant never falls back.
 *
 * That [HandlerThread] starts once and is never quit or replaced. The companion stores only the thread and its [Handler].
 * [contentFactory] runs on the root looper inside [HostRootLifetime.create], never on MAIN.
 * It may only build a plain unparented view from the supplied WindowContext. Activity, UIBC,
 * and PictureContactState stay on MAIN; later UI must copy a MotionEvent and post the existing mapping there.
 * Renewal stays on MAIN. This class does not renew from IO or from the root looper.
 *
 * @param applicationContext Own normal H application context, validated before any binding.
 * @param retirementTrace Null in production; shared primitive-only diagnostics for one native-retirement case.
 * @param contentFactory Own-WindowContext content. Invoked on the dedicated root looper only.
 * @param helper Socket transport for the fallback UID probe; production is [SocketHelperGestureTransport].
 */
internal class AndroidGestureActivationBindings(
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

    private val helperFallback: HelperGestureActivationBindings by lazy {
        HelperGestureActivationBindings(applicationContext, retirementTrace, contentFactory, helper)
    }

    override val hostPid: Int get() = Process.myPid()

    override fun preflight(): Failure? = preflightDecision(
        sdkInt = Build.VERSION.SDK_INT,
        checkIdentity = ::checkAppIdentity,
        probeContract = ::probeContract,
        checkShizuku = ::checkShizuku,
        checkHelper = ::checkHelper,
    )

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

    private fun probeContract(): Failure? {
        platform = GesturePlatformContract.resolve(Build.VERSION.SDK_INT)
        return null
    }

    private fun checkShizuku(): Failure? = try {
        when {
            !Shizuku.pingBinder() -> Failure(Reason.MANAGER_UNAVAILABLE, "Shizuku Binder is unavailable")
            Shizuku.checkSelfPermission() != PackageManager.PERMISSION_GRANTED ->
                Failure(Reason.PERMISSION_REQUIRED, "Shizuku permission must already be granted")
            Shizuku.getUid() !in GestureLeaseUserService.ALLOWED_SERVICE_UIDS ->
                Failure(Reason.WRONG_SHIZUKU_UID, "Shizuku must run as UID 0 or 2000")
            else -> null
        }
    } catch (error: Exception) {
        Failure(Reason.MANAGER_UNAVAILABLE, "Shizuku capability preflight failed", error)
    }

    /**
     * Helper fallback probe; identical failures to `HelperGestureActivationBindings.checkHelper`.
     *
     * @return Null when a usable Helper is present, otherwise an honest typed denial.
     */
    private fun checkHelper(): Failure? = try {
        when (helper.helperUid()) {
            null -> Failure(Reason.MANAGER_UNAVAILABLE, "Helper is unavailable")
            in GestureLeaseUserService.ALLOWED_SERVICE_UIDS -> null
            else -> Failure(Reason.WRONG_SHIZUKU_UID, "Helper must run as UID 0 or 2000")
        }
    } catch (error: Exception) {
        Failure(Reason.MANAGER_UNAVAILABLE, "Helper capability preflight failed", error)
    }

    override fun ownerDeath(): IBinder = Binder()

    /**
     * Creates one per-epoch connection on the Shizuku or Helper transport.
     *
     * The transport is chosen deterministically at creation from the same Shizuku grant
     * observation as preflight. The controller calls this on its IO worker (never MAIN),
     * so the synchronous [Shizuku.pingBinder] grant probe stays off the UI thread.
     */
    override fun connection(tag: String, slot: BrokerSlot, events: Events): Connection =
        if (shizukuGrantOk()) AndroidConnection(tag, slot, events)
        else helperFallback.connection(tag, slot, events)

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
        val thread = synchronized(RootOwnerLock) { rootThread } ?: return false
        return Looper.myLooper() === thread.looper
    }

    override fun postRoot(token: RootToken, delayMs: Long, action: Runnable): Boolean =
        ensureRootHandler().postDelayed(action, token, delayMs)

    override fun cancelRoot(token: RootToken) {
        val handler = peekRootHandler() ?: return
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

    /** Immutable activation-specific W args and two distinct platform ServiceConnection objects. */
    private inner class AndroidConnection(tag: String, private val slot: BrokerSlot, private val events: Events) : Connection {
        private val args = Shizuku.UserServiceArgs(
            ComponentName(applicationContext.packageName, GestureLeaseUserService::class.java.name),
        ).daemon(false).processNameSuffix(slot.watchdogProcessSuffix()).tag(tag).version(USER_SERVICE_VERSION)
        private val managerDied = Shizuku.OnBinderDeadListener {
            events.lost(Member.MANAGER, "Shizuku Binder died")
        }
        private val watchdogConnection = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
                if (binder == null) {
                    events.lost(Member.WATCHDOG, "null connected Binder")
                    return
                }
                try {
                    val service = IGestureLeaseService.Stub.asInterface(binder)
                        ?: error("No W interface")
                    events.watchdogConnected(service)
                } catch (error: Exception) {
                    events.lost(Member.WATCHDOG, "W interface conversion failed", error)
                }
            }
            override fun onServiceDisconnected(name: ComponentName?) {
                events.lost(Member.WATCHDOG, "service disconnected")
            }
            override fun onBindingDied(name: ComponentName?) {
                events.lost(Member.WATCHDOG, "binding died")
            }
            override fun onNullBinding(name: ComponentName?) {
                events.lost(Member.WATCHDOG, "null binding")
            }
        }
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

        init {
            try {
                Shizuku.addBinderDeadListener(managerDied)
            } catch (error: Exception) {
                try { Shizuku.removeBinderDeadListener(managerDied) }
                catch (cleanup: Exception) { error.addSuppressed(cleanup) }
                throw error
            }
        }

        override fun bindWatchdog() { Shizuku.bindUserService(args, watchdogConnection) }

        override fun bindManaged() {
            val target = if (slot == BrokerSlot.A) ManagedSessionBrokerSlotA::class.java else ManagedSessionBrokerSlotB::class.java
            check(applicationContext.bindService(Intent(applicationContext, target),
                managedConnection, Context.BIND_AUTO_CREATE)) { "AMS refused dedicated G binding" }
        }

        override fun removeWatchdog() { Shizuku.unbindUserService(args, watchdogConnection, true) }

        override fun unbindManaged() { applicationContext.unbindService(managedConnection) }

        override fun stopWatchingManager() { Shizuku.removeBinderDeadListener(managerDied) }
    }

    companion object {
        private const val USER_SERVICE_VERSION = 1

        /**
         * Production admission order: SDK, ordinary app identity, Shizuku grant, contract shape.
         * Any denied grant short-circuits to its own failure without contract probing or any
         * window allocation/binding/request. Only a granted observation proceeds to the
         * platform contract; Shizuku grant never confers window authority by itself.
         */
        internal fun preflightDecision(
            sdkInt: Int,
            checkIdentity: () -> Failure?,
            probeContract: () -> Failure?,
            checkShizuku: () -> Failure?,
        ): Failure? {
            if (!GestureSessionProcess.supportsSdk(sdkInt)) {
                return Failure(Reason.UNSUPPORTED_SDK, "Platform is below minSdk 34")
            }
            checkIdentity()?.let { return it }
            try {
                checkShizuku()?.let { return it }
            } catch (error: Exception) {
                return Failure(Reason.MANAGER_UNAVAILABLE, "Shizuku capability preflight failed", error)
            }
            return try {
                probeContract()
            } catch (error: Exception) {
                Failure(Reason.UNSUPPORTED_CONTRACT, "Required platform contract unavailable", error)
            } catch (error: LinkageError) {
                Failure(Reason.UNSUPPORTED_CONTRACT, "Required platform linkage unavailable", error)
            }
        }

        /**
         * Production admission order with Helper fallback: SDK, ordinary app identity, Shizuku grant,
         * then the Helper probe only when the Shizuku Binder is absent, and finally contract shape.
         * A denied Shizuku grant returns honestly without fallback; only [Reason.MANAGER_UNAVAILABLE]
         * from Shizuku evaluates [checkHelper], whose failure is then returned or whose success
         * proceeds to the platform contract. Any denied grant short-circuits without contract
         * probing or any window allocation/binding/request. Only a granted observation proceeds
         * to the platform contract; a Shizuku grant never confers window authority by itself.
         *
         * @param sdkInt Device SDK used only for min eligibility.
         * @param checkIdentity Validates the sole-package normal H application context.
         * @param probeContract Resolves the platform contract before any binding.
         * @param checkShizuku Probes the Shizuku grant; only its absence admits Helper fallback.
         * @param checkHelper Probes the Helper path; evaluated only after absent Shizuku Binder.
         * @return Denial for the failing stage, or null when a transport may proceed.
         */
        internal fun preflightDecision(
            sdkInt: Int,
            checkIdentity: () -> Failure?,
            probeContract: () -> Failure?,
            checkShizuku: () -> Failure?,
            checkHelper: () -> Failure?,
        ): Failure? {
            if (!GestureSessionProcess.supportsSdk(sdkInt)) {
                return Failure(Reason.UNSUPPORTED_SDK, "Platform is below minSdk 34")
            }
            checkIdentity()?.let { return it }
            val shizukuDenied = try {
                checkShizuku()
            } catch (error: Exception) {
                return Failure(Reason.MANAGER_UNAVAILABLE, "Shizuku capability preflight failed", error)
            }
            if (shizukuDenied != null && shizukuDenied.reason != Reason.MANAGER_UNAVAILABLE) return shizukuDenied
            if (shizukuDenied != null) {
                try {
                    checkHelper()?.let { return it }
                } catch (error: Exception) {
                    return Failure(Reason.MANAGER_UNAVAILABLE, "Helper capability preflight failed", error)
                }
            }
            return try {
                probeContract()
            } catch (error: Exception) {
                Failure(Reason.UNSUPPORTED_CONTRACT, "Required platform contract unavailable", error)
            } catch (error: LinkageError) {
                Failure(Reason.UNSUPPORTED_CONTRACT, "Required platform linkage unavailable", error)
            }
        }

        /** @return Whether the same Shizuku grant probes used by `checkShizuku` all pass. */
        internal fun shizukuGrantOk(): Boolean = try {
            Shizuku.pingBinder() &&
                Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED &&
                Shizuku.getUid() in GestureLeaseUserService.ALLOWED_SERVICE_UIDS
        } catch (error: Exception) {
            false
        }
        private object RootOwnerLock
        private var rootThread: HandlerThread? = null
        private var rootHandler: Handler? = null

        /**
         * @return The process-lifetime root handler, or null before the first root post.
         * Cancel uses this so a token removed before start does not create the thread.
         */
        internal fun peekRootHandler(): Handler? = synchronized(RootOwnerLock) { rootHandler }

        /**
         * Starts the one ordinary-H `mirax-gesture-root` looper.
         * Later calls return the same handler. The thread is never quit or replaced.
         */
        internal fun ensureRootHandler(): Handler = synchronized(RootOwnerLock) {
            val existing = rootHandler
            if (existing != null) return@synchronized existing
            val created = HandlerThread("mirax-gesture-root")
            created.start()
            Handler(created.looper).also { createdHandler ->
                rootThread = created
                rootHandler = createdHandler
            }
        }
    }
}
