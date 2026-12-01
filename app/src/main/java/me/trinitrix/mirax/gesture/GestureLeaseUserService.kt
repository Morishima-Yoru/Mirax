package me.trinitrix.mirax.gesture

import android.content.Context
import android.os.Binder
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Looper
import android.os.Parcel
import android.os.Process
import android.os.RemoteException
import android.os.SystemClock
import android.util.Log
import androidx.annotation.Keep
import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.system.exitProcess
import me.trinitrix.mirax.gesture.GestureLeaseState.CloseReason

/**
 * Dedicated privileged-UID lease watchdog, not an AMS Service or the shared WFD UserService.
 *
 * Later binding must use its own component/tag, non-daemon mode, and process suffix. No client binding
 * exists yet. This process owns no windows/InputChannels and does not indicate protection is active.
 * One armed activation may hold one partial wake lock so CPU suspend cannot stop the watchdog.
 * That hold is not screen wake, protection, or native-input proof. Process death drops its wake token.
 * Future native ownership must make this process's death invalidate only its own tokens/callbacks.
 *
 * @param context Package Context supplied by Shizuku API v13's Context-constructor contract.
 * @param allowedServiceUids Service UIDs accepted as this process and its destroy caller.
 */
class GestureLeaseUserService internal constructor(
    context: Context,
    private val allowedServiceUids: Set<Int>,
) : IGestureLeaseService.Stub() {
    /**
     * Shizuku Context-constructor contract entry; production allows privileged UIDs {0, 2000}.
     *
     * @param context Package Context supplied by Shizuku API v13's Context-constructor contract.
     */
    @Keep
    constructor(context: Context) : this(context, ALLOWED_SERVICE_UIDS)

    private val packageContext = context
    private val packageManager = context.packageManager
    private val trustedAppUid: Int

    init {
        if (Process.myUid() !in allowedServiceUids || context.packageName != APP_PACKAGE) {
            reject("constructor requires dedicated privileged UID and expected package Context")
        }
        trustedAppUid = try {
            packageManager.getApplicationInfo(APP_PACKAGE, 0).uid
        } catch (error: Exception) {
            Log.e(TAG, "Cannot resolve expected App UID", error)
            throw SecurityException("Cannot resolve expected App UID", error)
        }
        if (trustedAppUid < FIRST_APP_UID || !hasSoleAppPackage()) {
            reject("expected App must have a sole, non-shared application UID")
        }
    }

    // W resolves independently before arm, never trusting an H/G-supplied schema or SDK hint.
    private val platform = GesturePlatformContract.resolve(Build.VERSION.SDK_INT)
    private val owner = AtomicReference<Owner?>(null)
    private val retired = AtomicBoolean(false)
    // shortcut: partial wake lock is not screen-off proof, upgrade when a device 3500ms gate exists.
    private val watchdogThread = HandlerThread("MiraxGestureLeaseWatchdog").apply { start() }
    private val watchdog = Handler(watchdogThread.looper)
    private val checkExpiry = Runnable { checkDeadline() }
    private val wakeListenerExecutor = Executor { command ->
        // shortcut: no live watchdog, exit without release; process death drops the wake token.
        if (!watchdog.post(command)) {
            Log.e(TAG, "wake-state listener lost watchdog; exiting own helper")
            exitProcess(0)
        }
    }
    private val sleepFence = GestureLeaseSleepFence(
        newHold = { createGestureLeaseSleepHold(packageContext, wakeListenerExecutor, APP_PACKAGE) },
        onEnabledLost = { retire(CloseReason.DESTROYED) },
        releaseHold = ::releaseWakeHold,
    )
    private val hostDeath = AtomicReference<HostDeathLink?>(null)

    /** One H-process death link attached by the privileged spawner before arm. */
    private data class HostDeathLink(val binder: IBinder, val recipient: IBinder.DeathRecipient) {
        val linked = AtomicBoolean(true)
    }

    /**
     * One immutable Binder capability/owner pair; registration never spans the lease state's lock.
     *
     * @param pid Actual PID captured from the arming Binder transaction.
     * @param uid Actual UID captured from the arming Binder transaction.
     * @param deathBinder Owner's lifetime signal; no caller-controlled identity values are accepted.
     */
    private inner class Owner(val pid: Int, val uid: Int, val deathBinder: IBinder) {
        val token = Binder()
        val state = GestureLeaseState(SystemClock::elapsedRealtime)
        val pairing = ManagedSessionPairing<IBinder>(state, pid, Process.myPid())
        val routeState = WindowRouteState<IBinder>(state, pid)
        val disableToken = Binder()
        val disableLease = statusBarDisableLease(this)
        val managed = AtomicReference<ManagedOwner?>(null)
        val route = AtomicReference<RegisteredRoute?>(null)
        val linked = AtomicBoolean(false)
        val died = IBinder.DeathRecipient { retire(CloseReason.OWNER_DIED) }
    }

    /** One registered H client window route with W-owned canonical relay and add-only gate. */
    private inner class RegisteredRoute(
        val clientWindow: IBinder,
        val relay: CanonicalWindowRelay,
        val gate: WindowAddGate,
        val capability: IWindowRoute,
    ) {
        val linked = AtomicBoolean(false)
        val died = IBinder.DeathRecipient { retire(CloseReason.OWNER_DIED) }
    }

    /** Pinned AIDL capability returning canonical R1 and add gate to H. */
    private class WindowRouteImpl(
        private val relay: IBinder,
        private val gate: IBinder,
    ) : IWindowRoute.Stub() {
        override fun getCanonicalWindow(): IBinder = relay
        override fun getAddGate(): IBinder = gate
    }

    /** One actual G caller/lifetime and W-local C1, never identities supplied by H as integer data. */
    private inner class ManagedOwner(val pid: Int, val uid: Int, val lifetime: IBinder, current: Owner) {
        val linked = AtomicBoolean(false)
        val died = IBinder.DeathRecipient { retire(CloseReason.OWNER_DIED) }
        val callback = OwnedWindowSessionCallback(platform.animator, uid, pid) {
            managedRegistrationIsLive(current, this)
        }
    }

    /** Rejects callers before unmarshalling; reserved destroy requires privileged UID and the oneway bit. */
    override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
        when (code) {
            IBinder.INTERFACE_TRANSACTION -> {
                if (Binder.getCallingUid() !in allowedServiceUids) enforceAppCaller()
            }
            DESTROY_TRANSACTION -> {
                if (!permitsStockDestroy(Binder.getCallingUid(), flags, allowedServiceUids)) {
                    reject("stock destroy requires privileged UID {0, 2000} and oneway")
                }
            }
            else -> {
                enforceAppCaller()
                if (flags and IBinder.FLAG_ONEWAY != 0) reject("App lease/pairing calls must be synchronous")
            }
        }
        return super.onTransact(code, data, reply, flags)
    }

    /**
     * @param ownerDeath Owner-death Binder from the trusted arming App process.
     * @return Opaque local Binder token, or null if already armed, closed, or the owner is dead.
     */
    override fun arm(ownerDeath: IBinder?): IBinder? {
        enforceAppCaller()
        val deathBinder = ownerDeath ?: reject("arm requires owner-death Binder")
        if (deathBinder is Binder) reject("owner-death Binder must be remote")
        val created = Owner(Binder.getCallingPid(), Binder.getCallingUid(), deathBinder)
        if (!owner.compareAndSet(null, created)) {
            val existing = owner.get() ?: reject("missing claimed owner")
            enforceOwnerCaller(existing)
            Log.w(TAG, "arm refused: activation already used now=${SystemClock.elapsedRealtime()}")
            return null
        }
        if (retired.get()) {
            created.state.close(CloseReason.DESTROYED)
            Log.w(TAG, "arm refused: helper retired now=${SystemClock.elapsedRealtime()}")
            return null
        }
        try {
            deathBinder.linkToDeath(created.died, 0)
            created.linked.set(true)
        } catch (error: RemoteException) {
            Log.w(TAG, "owner already dead pid=${created.pid}", error)
            retire(CloseReason.OWNER_DIED)
            return null
        }
        // Death/destroy may win before linkToDeath returns; do not leave a late registration behind.
        if (retired.get()) {
            unlinkOwner(created)
            return null
        }
        val snapshot = created.state.snapshot()
        logState("arm", snapshot)
        if (snapshot.closeReason != null) {
            retire(snapshot.closeReason)
            return null
        }
        // Queue the absolute deadline before power IPC so a blocked acquire cannot erase the watchdog.
        scheduleCheck(snapshot)
        if (retired.get()) return null
        if (!acquireSleepFence(created)) {
            Log.w(TAG, "sleep fence unavailable; retiring own helper")
            retire(CloseReason.DESTROYED)
            return null
        }
        val afterAck = created.state.snapshot()
        if (!allowArmedPublication(owner.get() === created, retired.get(), afterAck.activeDeadlineMs)) {
            Log.w(TAG, "sleep fence ack is not a live lease; retiring own helper")
            retire(afterAck.closeReason ?: CloseReason.DESTROYED)
            return null
        }
        return created.token
    }

    /** @return Effective server minimum after renewing only H, or the documented terminal sentinel. */
    override fun renew(lease: IBinder?): Long = observe("host-renew", requireOwner(lease).state.renew())

    /** @return Current authoritative server minimum, or the documented terminal sentinel. */
    override fun deadline(lease: IBinder?): Long = observe("host-deadline", requireOwner(lease).state.snapshot())

    /** @return The terminal deadline sentinel; repeated closure does not re-arm the helper. */
    override fun release(lease: IBinder?): Long {
        requireOwner(lease)
        return retire(CloseReason.RELEASED)?.activeDeadlineMs ?: GestureLeaseState.NO_DEADLINE_MS
    }

    /**
     * @return W-owned C1 only after linking the sole actual G lifetime under the active exact lease.
     * Same-App-UID trusted code supplies its own Binder; a descriptor cannot attest native ownership.
     */
    override fun registerManagedOwner(lease: IBinder?, managedLifetime: IBinder?): IBinder? {
        val current = requireLeaseToken(lease)
        val lifetime = managedLifetime ?: reject("null G lifetime")
        if (lifetime is Binder) reject("G lifetime must be remote")
        val pid = Binder.getCallingPid()
        if (!acceptManagedTransition(current, current.pairing.claimOwner(pid, lifetime), "claim-G")) return null
        val managed = ManagedOwner(pid, Binder.getCallingUid(), lifetime, current)
        current.managed.set(managed)
        if (retired.get()) return null
        return try {
            lifetime.linkToDeath(managed.died, 0)
            managed.linked.set(true)
            if (retired.get()) {
                unlinkManagedOwner(managed)
                return null
            }
            if (!lifetime.isBinderAlive) {
                Log.w(TAG, "G already dead during registration pid=$pid")
                retire(CloseReason.OWNER_DIED)
                return null
            }
            if (lifetime.interfaceDescriptor != ManagedSessionPairing.LIFETIME_DESCRIPTOR) {
                reject("unexpected G lifetime descriptor")
            }
            if (!acceptManagedTransition(current, current.pairing.completeRegistration(pid, lifetime), "register-G")) {
                unlinkManagedOwner(managed)
                return null
            }
            val tracking = current.state.beginManagedTracking()
            if (observe("begin-managed-main", tracking) == GestureLeaseState.NO_DEADLINE_MS) return null
            if (managedRegistrationIsLive(current, managed)) managed.callback else null
        } catch (error: Exception) {
            Log.e(TAG, "G registration/link failed; retiring own W", error)
            retire(CloseReason.DESTROYED)
            if (error is SecurityException) throw error
            null
        }
    }

    /**
     * @return Actual effective deadline after renewing only registered G-main, even before S1 pairs.
     * Binder authenticates the G process; trusted G code, not calling PID, establishes main dispatch.
     */
    override fun noteManagedMainPulse(lease: IBinder?, managedLifetime: IBinder?): Long {
        val current = requireLeaseToken(lease)
        val managed = requireRegisteredManagedCaller(current, managedLifetime, "main-pulse")
        if (!managedRegistrationIsLive(current, managed) || !managed.lifetime.isBinderAlive) {
            retire(current.state.snapshot().closeReason ?: CloseReason.OWNER_DIED)
            return GestureLeaseState.NO_DEADLINE_MS
        }
        val snapshot = current.state.renewManaged()
        if (snapshot == null) {
            Log.w(TAG, "G main pulse refused before managed tracking initialization")
            retire(CloseReason.DESTROYED)
            return GestureLeaseState.NO_DEADLINE_MS
        }
        return observe("managed-main-pulse", snapshot)
    }

    /** @return True only for the one exact private S1 paired by the already registered actual G. */
    override fun pairManagedSession(lease: IBinder?, managedLifetime: IBinder?, session: IBinder?): Boolean {
        val current = requireLeaseToken(lease)
        val managed = requireRegisteredManagedCaller(current, managedLifetime, "pair")
        val exactSession = session ?: reject("null private Session")
        if (exactSession is Binder) reject("private Session must be remote")
        val claim = current.pairing.claimSession(managed.pid, managed.lifetime, exactSession)
        if (!acceptManagedTransition(current, claim, "claim-S1")) return false
        return try {
            if (!exactSession.isBinderAlive || exactSession.interfaceDescriptor != "android.view.IWindowSession") {
                reject("dead or invalid private Session")
            }
            val paired = current.pairing.completePair(managed.pid, managed.lifetime, exactSession)
            if (!acceptManagedTransition(current, paired, "pair-S1")) return false
            val live = managedRegistrationIsLive(current, managed) &&
                current.pairing.isPaired(managed.pid, managed.lifetime, exactSession)
            Log.i(TAG, "pair-S1 G=${managed.pid} live=$live")
            live
        } catch (error: Exception) {
            Log.e(TAG, "Private Session pairing failed; retiring own W", error)
            retire(CloseReason.DESTROYED)
            if (error is SecurityException) throw error
            false
        }
    }

    /**
     * Pins H-attested genuine applyTokens identities, not a claim of native token ownership proof.
     *
     * @param windowToken Exact own LayoutParams.token, including null when applyTokens leaves it unset.
     * @param windowContextToken Exact own WindowContext token applied to the feature attributes.
     * @return W capability after linking exact A1 death; no caller-selected user/display/flags.
     */
    override fun registerWindowRoute(
        lease: IBinder?,
        clientWindow: IBinder?,
        windowToken: IBinder?,
        windowContextToken: IBinder?,
    ): IWindowRoute? {
        val current = requireOwner(lease)
        val window = clientWindow ?: reject("null client window")
        if (window is Binder) reject("client window must be remote")
        val contextToken = windowContextToken ?: reject("own WindowContext token is required")
        if (contextToken is Binder || windowToken is Binder) reject("H activation tokens must be remote")
        if (!contextToken.isBinderAlive || windowToken?.isBinderAlive == false) reject("dead activation token")
        val activation = WindowAddGatePolicy.Activation(
            layout = platform.layout.expected,
            userId = current.uid / 100_000,
            windowToken = windowToken,
            windowContextToken = contextToken,
        )

        val managed = current.managed.get() ?: reject("managed G must be registered before window route")
        val session = current.pairing.getPairedSession() ?: reject("private S1 must be paired before window route")

        val relay = CanonicalWindowRelay(
            callbacks = platform.callbacks,
            appUid = trustedAppUid,
            managedPid = managed.pid,
            clientWindow = window,
            isPaired = { current.pairing.hasPairedSession() },
            isLive = { current.routeState.isLiveRoute() },
        )

        val gate = WindowAddGate(
            session = session,
            canonicalRelay = relay,
            routeState = current.routeState,
            trustedUid = trustedAppUid,
            hostPid = current.pid,
            activation = activation,
            platform = platform,
            isLive = { current.routeState.isLiveRoute() },
            onBeforeAdd = { applyStatusBarDisable(current) },
            onAddAborted = { retire(CloseReason.DESTROYED) },
        )

        val routeCapability = WindowRouteImpl(relay, gate)
        val registeredRoute = RegisteredRoute(window, relay, gate, routeCapability)

        // W links A1 BEFORE exposure of R1 / gate
        try {
            window.linkToDeath(registeredRoute.died, 0)
            registeredRoute.linked.set(true)
        } catch (error: RemoteException) {
            Log.w(TAG, "Client window already dead during route registration", error)
            retire(CloseReason.OWNER_DIED)
            return null
        }

        val regResult = current.routeState.register(current.pid, window, relay, gate)
        if (regResult != WindowRouteState.Result.ACCEPTED) {
            if (registeredRoute.linked.compareAndSet(true, false)) {
                try {
                    window.unlinkToDeath(registeredRoute.died, 0)
                } catch (error: Exception) {
                    Log.w(TAG, "Cannot unlink rejected window route", error)
                }
            }
            reject("duplicate or terminal window route registration: $regResult")
        }

        current.route.set(registeredRoute)
        if (retired.get() || !current.routeState.matchesRelay(relay)) {
            // Death may close W before this late route publication; undo only its own death link.
            unlinkRegisteredRoute(current)
            retire(current.state.snapshot().closeReason ?: CloseReason.DESTROYED)
            return null
        }
        Log.i(TAG, "register-window-route H=${current.pid} R1=${System.identityHashCode(relay)}")
        return routeCapability
    }

    /**
     * @return One exact REGISTERED-to-READY acknowledgement directly from the recorded G.
     * Actual Binder identity authorizes G, not an H-supplied PID. This never renews H's lease.
     */
    override fun noteManagedRootReady(
        lease: IBinder?,
        managedLifetime: IBinder?,
        canonicalR1: IBinder?,
    ): Boolean {
        val current = requireLeaseToken(lease)
        val managed = requireRegisteredManagedCaller(current, managedLifetime, "root-ready")
        return try {
            if (!managedRegistrationIsLive(current, managed)) {
                retire(current.state.snapshot().closeReason ?: CloseReason.DESTROYED)
                return false
            }
            val registered = current.route.get() ?: reject("root must be registered before readiness")
            val relay = canonicalR1 ?: reject("null canonical R1")
            if (relay !== registered.relay || !current.routeState.matchesRelay(relay)) {
                reject("root-ready relay is not the current registered R1")
            }
            val session = current.pairing.getPairedSession() ?: reject("root-ready requires paired S1")
            if (!managedRegistrationIsLive(current, managed) ||
                !current.pairing.isPaired(managed.pid, managed.lifetime, session) ||
                !managed.lifetime.isBinderAlive || !registered.clientWindow.isBinderAlive || !session.isBinderAlive
            ) {
                retire(current.state.snapshot().closeReason ?: CloseReason.OWNER_DIED)
                return false
            }
            when (current.routeState.markReady(relay)) {
                WindowRouteState.Result.REJECTED -> reject("duplicate or foreign root-ready acknowledgement")
                WindowRouteState.Result.TERMINAL -> {
                    retire(current.state.snapshot().closeReason ?: CloseReason.DESTROYED)
                    return false
                }
                WindowRouteState.Result.ACCEPTED -> Unit
            }
            if (retired.get() || current.managed.get() !== managed || current.route.get() !== registered ||
                !current.pairing.isPaired(managed.pid, managed.lifetime, session) ||
                !managed.lifetime.isBinderAlive || !registered.clientWindow.isBinderAlive || !session.isBinderAlive ||
                !current.routeState.isReady()
            ) {
                retire(current.state.snapshot().closeReason ?: CloseReason.OWNER_DIED)
                return false
            }
            true
        } catch (error: Exception) {
            Log.e(TAG, "Managed root-ready acknowledgement failed; retiring own W", error)
            retire(CloseReason.DESTROYED)
            if (error is SecurityException) throw error
            false
        }
    }

    /** Retires only this helper, even before arm; onTransact separately enforces the oneway bit. */
    override fun destroy() {
        if (Binder.getCallingUid() !in allowedServiceUids) reject("destroy caller is not privileged UID {0, 2000}")
        retire(CloseReason.DESTROYED)
    }

    /**
     * Attaches the H process-death Binder from the rendezvous publish, once, before arm.
     *
     * @param hostDeath Remote H death token; a local Binder or an already-retired state is rejected.
     * @return Whether the death link is attached to a live host.
     */
    internal fun attachHostDeath(hostDeath: IBinder): Boolean {
        if (hostDeath is Binder) return false
        if (retired.get()) return false
        val recipient = IBinder.DeathRecipient { if (!retired.get()) retire(CloseReason.OWNER_DIED) }
        val link = HostDeathLink(hostDeath, recipient)
        if (!this.hostDeath.compareAndSet(null, link)) return false
        try {
            hostDeath.linkToDeath(recipient, 0)
        } catch (_ignored: RemoteException) {
            unlinkHostDeath(link)
            this.hostDeath.compareAndSet(link, null)
            retire(CloseReason.OWNER_DIED)
            return false
        } catch (_ignored: RuntimeException) {
            unlinkHostDeath(link)
            this.hostDeath.compareAndSet(link, null)
            return false
        }
        if (!hostDeath.isBinderAlive) {
            unlinkHostDeath(link)
            this.hostDeath.compareAndSet(link, null)
            retire(CloseReason.OWNER_DIED)
            return false
        }
        if (retired.get()) {
            unlinkHostDeath(link)
            this.hostDeath.compareAndSet(link, null)
            return false
        }
        return true
    }

    /** @return Whether the fixed expected App UID still maps solely to the fixed App package. */
    private fun hasSoleAppPackage(): Boolean = try {
        packageManager.getPackagesForUid(trustedAppUid)?.singleOrNull() == APP_PACKAGE
    } catch (error: RuntimeException) {
        Log.e(TAG, "Cannot validate sole App package; refusing caller", error)
        false
    }

    /** Enforces real Binder identity plus package ownership, never caller-supplied UID/package. */
    private fun enforceAppCaller() {
        if (Binder.getCallingUid() != trustedAppUid || Binder.getCallingPid() <= 0 || !hasSoleAppPackage()) {
            reject("caller is not the sole expected App UID")
        }
    }

    /** @param current Only the process that armed this activation may use its capability. */
    private fun enforceOwnerCaller(current: Owner) {
        if (Binder.getCallingUid() != current.uid || Binder.getCallingPid() != current.pid) {
            reject("caller is not the armed owner process")
        }
    }

    /** @return Exact owner after UID, PID and opaque Binder identity validation. */
    private fun requireOwner(lease: IBinder?): Owner {
        enforceAppCaller()
        val current = owner.get() ?: reject("lease has not armed")
        enforceOwnerCaller(current)
        if (lease == null || lease !== current.token) reject("null, stale, or foreign lease token")
        return current
    }

    /** @return Exact lease for a synchronous G call, without granting G the H renewal/release role. */
    private fun requireLeaseToken(lease: IBinder?): Owner {
        enforceAppCaller()
        val current = owner.get() ?: reject("lease has not armed")
        if (lease == null || lease !== current.token) reject("null, stale, or foreign lease token")
        return current
    }

    /** @return Exact registered G after checking the Binder caller's UID, PID, and lifetime identity. */
    private fun requireRegisteredManagedCaller(current: Owner, managedLifetime: IBinder?, operation: String): ManagedOwner {
        val managed = current.managed.get() ?: reject("G has not registered")
        if (Binder.getCallingUid() != managed.uid || Binder.getCallingPid() != managed.pid ||
            managedLifetime == null || managedLifetime !== managed.lifetime
        ) {
            reject("$operation caller/lifetime is not the registered G")
        }
        return managed
    }

    /** @return Whether a state transition succeeded; terminal is data, duplicate/foreign is rejection. */
    private fun acceptManagedTransition(current: Owner, result: ManagedSessionPairing.Result, event: String): Boolean =
        when (result) {
            ManagedSessionPairing.Result.ACCEPTED -> true
            ManagedSessionPairing.Result.REJECTED -> reject("$event duplicate or foreign G/session claim")
            ManagedSessionPairing.Result.TERMINAL -> {
                val snapshot = current.state.snapshot()
                logState(event, snapshot)
                retire(snapshot.closeReason ?: CloseReason.DESTROYED)
                false
            }
        }

    /** @return A final local registration/lease check, also used by W-owned C1 without remote work. */
    private fun managedRegistrationIsLive(current: Owner, managed: ManagedOwner): Boolean {
        if (retired.get()) return false
        val live = current.pairing.isRegistered(managed.pid, managed.lifetime)
        val snapshot = current.state.snapshot()
        snapshot.closeReason?.let { retire(it) }
        return live && snapshot.closeReason == null && !retired.get()
    }

    /** @return IPC deadline after logging the same authoritative state used by the watchdog. */
    private fun observe(event: String, snapshot: GestureLeaseState.Snapshot): Long {
        logState(event, snapshot)
        snapshot.closeReason?.let { retire(it) }
        return snapshot.activeDeadlineMs
    }

    /** Checks elapsedRealtime on a private Looper; renewal never queues work onto this watchdog. */
    private fun checkDeadline() {
        if (retired.get()) {
            // Another thread started retire() (e.g. blocked in status-bar clear) without exiting by deadline.
            Log.w(TAG, "watchdog deadline reached while retire pending; exiting own helper")
            exitProcess(0)
        }
        val current = owner.get() ?: return
        val snapshot = current.state.snapshot()
        logState("watchdog", snapshot)
        if (snapshot.closeReason != null) retire(snapshot.closeReason)
        else scheduleCheck(snapshot)
    }

    /** @param snapshot Still-open deadline; stale wakeups re-read state instead of expiring early. */
    private fun scheduleCheck(snapshot: GestureLeaseState.Snapshot) {
        if (retired.get()) return
        val uptimeNow = SystemClock.uptimeMillis()
        val elapsedNow = SystemClock.elapsedRealtime()
        val expiryAt = snapshot.expiryUptimeMs(elapsedNow, uptimeNow)
        if (expiryAt == null) {
            retire(snapshot.closeReason ?: CloseReason.INVALID_CLOCK)
            return
        }
        if (!watchdog.postAtTime(checkExpiry, expiryAt)) retire(CloseReason.WATCHDOG_UNAVAILABLE)
    }

    /**
     * Publishes terminal state before callback cancellation or process exit. No WMS/remote call,
     * logging, callback operation, or exit runs under the production state lock.
     *
     * @param reason First terminal reason to request for the sole activation.
     * @return Closed state, or null if destroy arrived before any activation.
     */
    private fun retire(reason: CloseReason): GestureLeaseState.Snapshot? {
        val current = owner.get()
        val snapshot = current?.state?.close(reason)
        current?.pairing?.close()
        current?.routeState?.close()
        current?.disableLease?.close()
        sleepFence.markClosed()
        // Watchdog expiry must exit immediately even if another thread won CAS and blocked in clear().
        // Process death drops the exact WakeLock token and triggers DisableRecord.binderDied().
        if (Looper.myLooper() === watchdogThread.looper) {
            retired.set(true)
            watchdog.removeCallbacksAndMessages(null)
            if (snapshot != null) logState("retire", snapshot)
            else Log.i(TAG, "retire reason=$reason now=${SystemClock.elapsedRealtime()} hostDeadline=-1 " +
                "managedMainDeadline=null effectiveDeadline=-1 activeDeadline=-1")
            exitProcess(0)
        }
        if (!retired.compareAndSet(false, true)) return snapshot
        // Watchdog checkExpiry stays armed while clear() runs, bounding any stalled status-bar IPC.
        current?.disableLease?.clear()
        watchdog.removeCallbacksAndMessages(null)
        hostDeath.getAndSet(null)?.let(::unlinkHostDeath)
        current?.let {
            it.managed.get()?.let { managed -> unlinkManagedOwner(managed) }
            unlinkRegisteredRoute(it)
            unlinkOwner(it)
        }
        if (snapshot != null) logState("retire", snapshot)
        else Log.i(TAG, "retire reason=$reason now=${SystemClock.elapsedRealtime()} hostDeadline=-1 " +
            "managedMainDeadline=null effectiveDeadline=-1 activeDeadline=-1")
        // Only this dedicated privileged helper exits. No App, WFD, Shizuku server or foreign cleanup.
        val exitPosted = watchdog.post { exitProcess(0) }
        if (!exitPosted) {
            Log.e(TAG, "watchdog unavailable; exiting own helper after terminal publication")
            exitProcess(0)
        }
        sleepFence.releaseOutstanding()
        return snapshot
    }

    /**
     * Builds the one status-bar disable lifecycle bound to this owner's exact Binder token.
     *
     * @param current Owner whose privileged UID and token authorize the disable record.
     * @return Lease applying `disableForUser`/`disable2ForUser` under privileged identity.
     */
    private fun statusBarDisableLease(current: Owner): StatusBarDisableLease =
        StatusBarDisableLease(
            calls = object : StatusBarDisableCalls {
                override fun setDisable1(mask: Int) = setStatusBarDisable(current, mask, secondary = false)
                override fun setDisable2(mask: Int) = setStatusBarDisable(current, mask, secondary = true)
            },
            logError = { message, error -> Log.e(TAG, message, error) },
        )

    /** Applies the disable record before the gated add; fails closed and blocks add on error. */
    private fun applyStatusBarDisable(current: Owner): Boolean {
        if (retired.get()) return false
        val applied = try {
            current.disableLease.apply()
        } catch (error: Exception) {
            Log.e(TAG, "status-bar disable apply failed; retiring own W", error)
            false
        } catch (error: LinkageError) {
            Log.e(TAG, "status-bar hidden-API unavailable; retiring own W", error)
            false
        }
        if (applied) {
            Log.i(TAG, "status-bar disable applied")
            return true
        }
        // Never allow an added protection window without status-bar/gesture disable.
        retire(CloseReason.DESTROYED)
        return false
    }

    /** One reflective `IStatusBarService.disable(2)ForUser` call under privileged identity. */
    private fun setStatusBarDisable(current: Owner, mask: Int, secondary: Boolean) {
        val name = if (secondary) "disable2ForUser" else "disableForUser"
        val userId = current.uid / 100_000
        val identity = Binder.clearCallingIdentity()
        try {
            val binder = platform.getService.invoke(null, "statusbar") as? IBinder
                ?: error("status-bar Binder unavailable")
            check(binder.interfaceDescriptor == "com.android.internal.statusbar.IStatusBarService") {
                "unexpected status-bar descriptor"
            }
            val stub = Class.forName(
                "com.android.internal.statusbar.IStatusBarService\$Stub", false, IBinder::class.java.classLoader,
            )
            val service = stub.getDeclaredMethod("asInterface", IBinder::class.java).run {
                isAccessible = true
                invoke(null, binder) ?: error("invalid status-bar interface")
            }
            val callee = service.javaClass.methods
                .singleOrNull {
                    it.name == name && it.parameterTypes.map { type -> type.name } ==
                        listOf("int", "android.os.IBinder", "java.lang.String", "int")
                } ?: error("unknown status-bar method: $name")
            callee.isAccessible = true
            check(callee.invoke(service, mask, current.disableToken, APP_PACKAGE, userId) == null) {
                "unexpected status-bar $name result"
            }
        } finally {
            Binder.restoreCallingIdentity(identity)
        }
    }

    /**
     * Builds and awaits the one partial wake lock as a privileged UID {0, 2000}, outside the lease lock and watchdog.
     *
     * @param created Activation already linked to H. The H caller check stays outside this clear.
     * @return Whether the enabled ack still matches this live lease.
     */
    private fun acquireSleepFence(created: Owner): Boolean {
        val identity = Binder.clearCallingIdentity()
        try {
            return sleepFence.acquireEnabled {
                allowArmedPublication(
                    owner.get() === created,
                    retired.get(),
                    created.state.snapshot().activeDeadlineMs,
                )
            }
        } catch (error: Exception) {
            Log.e(TAG, "sleep fence unavailable", error)
            return false
        } finally {
            Binder.restoreCallingIdentity(identity)
        }
    }

    /** @param hold Exact handle returned by the fence. Exceptions stay in this process's log. */
    private fun releaseWakeHold(hold: GestureLeaseSleepHold) {
        val identity = Binder.clearCallingIdentity()
        try {
            hold.release()
        } catch (error: Exception) {
            Log.e(TAG, "wake lock release failed; native token death remains the fallback", error)
        } finally {
            Binder.restoreCallingIdentity(identity)
        }
    }

    /** @param current Cancels this activation's window route death registration at most once, outside locks. */
    private fun unlinkRegisteredRoute(current: Owner) {
        val registered = current.route.getAndSet(null) ?: return
        if (!registered.linked.compareAndSet(true, false)) return
        try {
            if (!registered.clientWindow.unlinkToDeath(registered.died, 0)) {
                Log.d(TAG, "client window death registration already gone")
            }
        } catch (error: NoSuchElementException) {
            Log.d(TAG, "client window death registration was not registered", error)
        }
    }

    /** @param current Cancels this activation's death registration at most once, outside state locks. */
    private fun unlinkOwner(current: Owner) {
        if (!current.linked.compareAndSet(true, false)) return
        try {
            if (!current.deathBinder.unlinkToDeath(current.died, 0)) {
                Log.d(TAG, "owner death registration already gone pid=${current.pid}")
            }
        } catch (error: NoSuchElementException) {
            Log.d(TAG, "owner death already unlinked pid=${current.pid}", error)
        }
    }

    /** @param managed Unlinks only the exact G registration, including completion after W retirement. */
    private fun unlinkManagedOwner(managed: ManagedOwner) {
        if (!managed.linked.compareAndSet(true, false)) return
        try {
            if (!managed.lifetime.unlinkToDeath(managed.died, 0)) Log.d(TAG, "G death registration already gone")
        } catch (error: NoSuchElementException) {
            Log.d(TAG, "G death registration already unlinked", error)
        }
    }

    /** @param link Cancels the H-process death registration at most once, outside state locks. */
    private fun unlinkHostDeath(link: HostDeathLink) {
        if (!link.linked.compareAndSet(true, false)) return
        try {
            if (!link.binder.unlinkToDeath(link.recipient, 0)) Log.d(TAG, "host death registration already gone")
        } catch (error: NoSuchElementException) {
            Log.d(TAG, "host death registration already unlinked", error)
        }
    }

    /** @param snapshot Actual server clock/deadline and first terminal reason, never a client estimate. */
    private fun logState(event: String, snapshot: GestureLeaseState.Snapshot) {
        Log.i(TAG, "event=$event now=${snapshot.nowMs} hostDeadline=${snapshot.hostDeadlineMs} " +
            "managedMainDeadline=${snapshot.managedMainDeadlineMs} effectiveDeadline=${snapshot.deadlineMs} " +
            "activeDeadline=${snapshot.activeDeadlineMs} reason=${snapshot.closeReason}")
    }

    /** @return Never returns; security failures are logged before rejecting the Binder call. */
    private fun reject(reason: String): Nothing {
        Log.w(TAG, "rejected uid=${Binder.getCallingUid()} pid=${Binder.getCallingPid()} now=${SystemClock.elapsedRealtime()}: $reason")
        throw SecurityException(reason)
    }

    internal companion object {
        private const val TAG = "MiraxGestureLease"
        private const val APP_PACKAGE = "me.trinitrix.mirax"
        private const val ROOT_UID = 0
        private const val SHELL_UID = 2000
        private const val FIRST_APP_UID = 10_000
        private const val DESTROY_TRANSACTION = 16_777_115
        internal val ALLOWED_SERVICE_UIDS = setOf(ROOT_UID, SHELL_UID)

        /**
         * Oneway has no reliable sender PID; another privileged process holding this private Binder is
         * indistinguishable from the stock manager. No descriptor history authenticates its identity.
         *
         * @param callerUid Actual Binder caller UID, not a client-supplied identity.
         * @param flags Actual Binder transaction flags; other bits do not replace the oneway bit.
         * @param allowedUids Service UIDs accepted as the stock destroy caller.
         * @return Whether this transaction may request retirement of this dedicated helper only.
         */
        internal fun permitsStockDestroy(callerUid: Int, flags: Int, allowedUids: Set<Int> = ALLOWED_SERVICE_UIDS): Boolean =
            callerUid in allowedUids && flags and IBinder.FLAG_ONEWAY != 0
    }
}
