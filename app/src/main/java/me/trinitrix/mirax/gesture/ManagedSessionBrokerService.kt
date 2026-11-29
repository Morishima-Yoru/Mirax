package me.trinitrix.mirax.gesture

import android.app.Application
import android.app.Service
import android.content.Intent
import android.os.Binder
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.IInterface
import android.os.Looper
import android.os.Parcel
import android.os.Process
import android.util.Log
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * Ordinary-App AMS-managed G, owning exactly one private S1 attempt for its entire process lifetime.
 * H keeps its Activity/global S0/stage/input/stream/UIBC. This broker creates no windows or channels.
 *
 * G links W, then directly registers its lifetime with W before obtaining W-owned C1/opening S1.
 * Later binding must reject stale epochs after auto-rebind and require a new G PID, never restart H
 * or open S2 here. W/G death coupling is not proof of a native fence or bounded physical cleanup.
 * Own-G controls clean up after dispatch; the explicit R1 acknowledgement gates the future add.
 * Periodic G-main pulses renew only W's managed deadline; H queued/drop and physical-sleep gates remain.
 */
open class ManagedSessionBrokerService : Service() {
    private var expectedAppUid = -1
    private var controls: ManagedWindowControls? = null
    private var platform: GesturePlatformContract? = null
    private var mainHandler: Handler? = null

    private val broker = object : IManagedSessionBroker.Stub() {
        /** Enforces synchronous real H identity before any argument unmarshalling. */
        override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
            enforceHostCaller()
            if (flags and IBinder.FLAG_ONEWAY != 0) reject("broker calls must be synchronous")
            return super.onTransact(code, data, reply, flags)
        }

        /** @return The G-owned capability/death signal registered with W by the later open call. */
        override fun lifetime(): IBinder? {
            enforceHostCaller()
            return if (isClosed()) null else lifetimeToken
        }

        /** @return Actual local G PID. */
        override fun processId(): Int {
            enforceHostCaller()
            return Process.myPid()
        }

        /** @return Captured H PID, or zero before the one open attempt. */
        override fun ownerProcessId(): Int {
            enforceHostCaller()
            return processLifetime.ownerPid()
        }

        /** @return Real private Session Binder, or terminal/unavailable without rearming. */
        override fun openSession(
            lifetime: IBinder?,
            ownerDeath: IBinder?,
            watchdog: IGestureLeaseService?,
            lease: IBinder?,
        ): IBinder? = openPrivateSession(lifetime, ownerDeath, watchdog, lease)

        /** @return One exact-root readiness acknowledgement, never protection/native-input success. */
        override fun prepareWindowRoute(lifetime: IBinder?, canonicalR1: IBinder?): Boolean =
            preparePrivateWindowRoute(lifetime, canonicalR1)

        /** @param lifetime Exact G-issued token; closure is terminal even before open. */
        override fun close(lifetime: IBinder?) {
            enforceHostCaller()
            requireToken(lifetime)
            when (processLifetime.closeOwner(Binder.getCallingPid())) {
                ManagedSessionLifetime.OwnerCloseResult.REJECTED -> reject("close raced another H owner")
                ManagedSessionLifetime.OwnerCloseResult.CLOSED -> finishRetirement("explicit-close")
                ManagedSessionLifetime.OwnerCloseResult.ALREADY_CLOSED -> Unit
            }
        }
    }

    /** Verifies normal App identity before exposing the private bound-service interface. */
    override fun onCreate() {
        super.onCreate()
        expectedAppUid = applicationInfo.uid
        if (packageName != GestureSessionProcess.APP_PACKAGE ||
            !GestureSessionProcess.permitsRetirement(Application.getProcessName(), Process.myUid(), expectedAppUid) ||
            !hasSoleAppPackage()
        ) {
            reject("broker requires its exact dedicated process and sole normal App UID")
        }
        mainHandler = Handler(Looper.getMainLooper())
        try {
            val local = GesturePlatformContract.resolve(Build.VERSION.SDK_INT)
            platform = local
            controls = ManagedWindowControls.install(local.controls, ::retire)
            if (controls == null) retire("managed-control-bridge-unavailable")
        } catch (error: Exception) {
            Log.e(TAG, "Local platform contract unavailable before S1", error)
            retire("unsupported-platform-contract")
        } catch (error: LinkageError) {
            Log.e(TAG, "Local platform linkage unavailable before S1", error)
            retire("unsupported-platform-contract")
        }
    }

    /** @return A broker only; binding alone opens no Session and indicates no protection state. */
    override fun onBind(intent: Intent?): IBinder = broker

    /** @return False: unbinding terminates this process activation, never rearms a Service instance. */
    override fun onUnbind(intent: Intent?): Boolean {
        retire("unbind")
        return false
    }

    /** Terminates the process-scoped activation rather than allowing another Session in this PID. */
    override fun onDestroy() {
        retire("service-destroy")
        super.onDestroy()
    }

    /** One private H/W lifetime pair, followed by W-issued C1 and the genuine opened/paired S1. */
    private class Owner(
        val hostDeath: IBinder,
        val watchdog: IGestureLeaseService,
        val lease: IBinder,
        onDeath: (String) -> Unit,
    ) {
        val watchdogBinder = watchdog.asBinder()
        val hostLinked = AtomicBoolean(false)
        val watchdogLinked = AtomicBoolean(false)
        val callbackLinked = AtomicBoolean(false)
        val hostDied = IBinder.DeathRecipient { onDeath("host-death") }
        val watchdogDied = IBinder.DeathRecipient { onDeath("watchdog-death") }
        val callbackDied = IBinder.DeathRecipient { onDeath("callback-watchdog-death") }
        val callback = AtomicReference<IBinder?>(null)
        val session = AtomicReference<IInterface?>(null)
    }

    /**
     * @return Real S1 Binder only when the sole attempt completes before terminal close.
     * Reflection/Binder work never holds the process-lifetime state lock.
     */
    private fun openPrivateSession(
        token: IBinder?,
        hostDeath: IBinder?,
        watchdog: IGestureLeaseService?,
        lease: IBinder?,
    ): IBinder? {
        enforceHostCaller()
        requireToken(token)
        val host = hostDeath ?: reject("null host-death Binder")
        val remoteWatchdog = watchdog ?: reject("null W interface")
        val exactLease = lease ?: reject("null W lease")
        if (host is Binder || remoteWatchdog.asBinder() is Binder || exactLease is Binder) {
            reject("H/W lifetimes and W lease must be remote")
        }
        if (!processLifetime.claimOpen(Binder.getCallingPid())) {
            Log.w(TAG, "duplicate/terminal open refused phase=${processLifetime.phase()}")
            return null
        }
        val owned = Owner(host, remoteWatchdog, exactLease, ::retire)
        owner.set(owned)
        if (isClosed()) {
            owner.compareAndSet(owned, null)
            return null
        }
        return try {
            val bridge = controls ?: error("Control bridge was not installed before open")
            check(checkOnManagedMain { !isClosed() && bridge.isOwnedObserverStillInstalled() }) {
                "G main control observer is unavailable before S1 open"
            }
            if (!linkOwner(owned)) return null
            check(owned.watchdogBinder.interfaceDescriptor == IGestureLeaseService.DESCRIPTOR) {
                "Unexpected W interface descriptor"
            }
            val remoteCallback = owned.watchdog.registerManagedOwner(exactLease, lifetimeToken)
            if (remoteCallback == null) {
                retire("W-registration-terminal")
                return null
            }
            if (remoteCallback is Binder) reject("W-issued C1 must be remote")
            owned.callback.set(remoteCallback)
            if (!linkCallback(owned, remoteCallback)) return null
            check(remoteCallback.isBinderAlive && remoteCallback.interfaceDescriptor == OwnedWindowSessionCallback.DESCRIPTOR) {
                "Dead or unexpected W Session callback"
            }
            if (!postManagedMainPulse(owned, 0L)) return null
            if (isClosed()) return null
            val opened = PrivateWindowSession.open(remoteCallback, requireNotNull(platform))
            if (opened == null) {
                retire("private-open-unavailable")
                return null
            }
            val sessionBinder = opened.asBinder()
            check(sessionBinder.interfaceDescriptor == "android.view.IWindowSession") { "Invalid private Session" }
            if (isClosed()) return null
            if (!owned.watchdog.pairManagedSession(exactLease, lifetimeToken, sessionBinder)) {
                retire("W-pairing-terminal")
                return null
            }
            if (!owned.watchdogBinder.isBinderAlive || !remoteCallback.isBinderAlive || !host.isBinderAlive) {
                retire("owner-dead-before-pair-handoff")
                return null
            }
            if (!processLifetime.completeOpen()) return null
            owned.session.set(opened)
            if (isClosed()) {
                owned.session.set(null)
                return null
            }
            Log.i(TAG, "private Session opened/paired G=${Process.myPid()} H=${processLifetime.ownerPid()}")
            sessionBinder
        } catch (error: Exception) {
            Log.e(TAG, "Private Session activation failed; retiring own G", error)
            retire("open-or-owner-link-failed")
            null
        }
    }

    /**
     * Posts only this owner's tagged main callback; a close racing a late post cancels that tag again.
     *
     * @param owned Exact activation, used as the Handler token rather than a shared/global tag.
     * @param delayMs Zero for registration handoff, then the fixed main-heartbeat interval.
     * @return Whether an own callback remains queued before terminal closure.
     */
    private fun postManagedMainPulse(owned: Owner, delayMs: Long): Boolean {
        if (isClosed() || owner.get() !== owned) return false
        val handler = mainHandler ?: error("G main Handler unavailable")
        if (!handler.postDelayed({ sendManagedMainPulse(owned) }, owned, delayMs)) {
            retire("G-main-pulse-post-failed")
            return false
        }
        if (isClosed() || owner.get() !== owned) {
            handler.removeCallbacksAndMessages(owned)
            return false
        }
        return true
    }

    /**
     * Renews only G-main from an actual main callback, even while native open blocks a Binder thread.
     *
     * @param owned Exact live OPENING/OPEN activation. Binder proves G's process, not this thread;
     * this trusted source path checks the Looper and own observer before every synchronous W pulse.
     */
    private fun sendManagedMainPulse(owned: Owner) {
        try {
            check(Looper.myLooper() === Looper.getMainLooper()) { "G pulse must originate on main" }
            if (isClosed() || owner.get() !== owned) return
            val phase = processLifetime.phase()
            check(phase == ManagedSessionLifetime.Phase.OPENING || phase == ManagedSessionLifetime.Phase.OPEN) {
                "G pulse has no live opening/open activation"
            }
            check(GestureSessionProcess.permitsRetirement(Application.getProcessName(), Process.myUid(), expectedAppUid)) {
                "G main pulse requires the exact normal-App managed process"
            }
            check(owned.hostDeath.isBinderAlive && owned.watchdogBinder.isBinderAlive &&
                owned.callback.get()?.isBinderAlive == true) { "G main pulse owner/callback died" }
            val bridge = controls ?: error("G control bridge unavailable during main pulse")
            check(bridge.isOwnedObserverStillInstalled()) { "G main control observer was displaced" }
            if (isClosed() || owner.get() !== owned) return
            val deadline = owned.watchdog.noteManagedMainPulse(owned.lease, lifetimeToken)
            if (deadline <= 0L) {
                retire("W-managed-main-pulse-terminal")
                return
            }
            postManagedMainPulse(owned, GestureLeaseState.MAIN_HEARTBEAT_MS)
        } catch (error: Exception) {
            Log.e(TAG, "G main pulse failed; retiring only own G", error)
            retire("managed-main-pulse-failed")
        }
    }

    /**
     * @return True only after the opened owner pins one live remote R1 on G main and W accepts it.
     * Failed acknowledgement is terminal; IPC, Looper checks and reflection never hold state locks.
     */
    private fun preparePrivateWindowRoute(token: IBinder?, canonicalR1: IBinder?): Boolean {
        enforceHostCaller()
        requireToken(token)
        val owned = owner.get()
        if (owned == null || processLifetime.phase() != ManagedSessionLifetime.Phase.OPEN) {
            retire("root-prepare-without-open-session")
            return false
        }
        return try {
            val opened = owned.session.get() ?: error("Opened S1 was not retained")
            check(opened.asBinder().isBinderAlive) { "Paired S1 is dead before root preparation" }
            val relay = canonicalR1 ?: reject("null canonical R1")
            if (relay is Binder) reject("canonical R1 must be remote")
            check(relay.isBinderAlive && relay.interfaceDescriptor == CanonicalWindowRelay.DESCRIPTOR) {
                "Dead or unexpected canonical R1"
            }
            val bridge = controls ?: error("Managed control bridge unavailable")
            check(checkOnManagedMain { !isClosed() && owner.get() === owned && bridge.pinRoot(relay) }) {
                "G main observer lost ownership, root duplicated, or activation closed"
            }
            if (isClosed()) return false
            if (!owned.watchdog.noteManagedRootReady(owned.lease, lifetimeToken, relay)) {
                retire("W-root-ready-ack-failed")
                return false
            }
            if (isClosed() || owner.get() !== owned || owned.session.get() !== opened ||
                !opened.asBinder().isBinderAlive || !relay.isBinderAlive || !owned.watchdogBinder.isBinderAlive
            ) {
                retire("owner-closed-during-root-ready")
                return false
            }
            true
        } catch (error: Exception) {
            Log.e(TAG, "Root readiness failed; retiring own G", error)
            retire("managed-root-prepare-failed")
            false
        }
    }

    /**
     * Runs one open/readiness ownership pulse on G main, not a periodic heartbeat or sleep fence.
     *
     * @param pulse Local observer/pin check, without remote IPC or state locks.
     * @return The main-thread check before the existing fixed main-heartbeat interval elapses.
     */
    private fun checkOnManagedMain(pulse: () -> Boolean): Boolean {
        if (Looper.myLooper() === Looper.getMainLooper()) return pulse()
        val task = FutureTask { pulse() }
        try {
            check(Handler(Looper.getMainLooper()).post(task)) { "G main rejected readiness pulse" }
            return task.get(GestureLeaseState.MAIN_HEARTBEAT_MS, TimeUnit.MILLISECONDS)
        } catch (error: Exception) {
            task.cancel(false)
            if (error is InterruptedException) Thread.currentThread().interrupt()
            throw error
        }
    }

    /** @return Whether H and W linked BEFORE registration/open, including late-link close cleanup. */
    private fun linkOwner(owned: Owner): Boolean {
        owned.hostDeath.linkToDeath(owned.hostDied, 0)
        owned.hostLinked.set(true)
        if (isClosed()) {
            unlinkOwner(owned)
            return false
        }
        owned.watchdogBinder.linkToDeath(owned.watchdogDied, 0)
        owned.watchdogLinked.set(true)
        if (isClosed()) {
            unlinkOwner(owned)
            return false
        }
        return true
    }

    /** @return Whether the newly W-issued C1 linked before any private native open. */
    private fun linkCallback(owned: Owner, callback: IBinder): Boolean {
        if (isClosed()) return false
        callback.linkToDeath(owned.callbackDied, 0)
        owned.callbackLinked.set(true)
        if (isClosed()) {
            unlinkOwner(owned)
            return false
        }
        return true
    }

    /** @return Whether the one process activation has permanently ended. */
    private fun isClosed(): Boolean = processLifetime.phase() == ManagedSessionLifetime.Phase.CLOSED

    /** @return Whether the fixed App UID still maps solely to its expected fixed package. */
    private fun hasSoleAppPackage(): Boolean = try {
        packageManager.getPackagesForUid(expectedAppUid)?.singleOrNull() == GestureSessionProcess.APP_PACKAGE
    } catch (error: RuntimeException) {
        Log.e(TAG, "Cannot validate sole App package", error)
        false
    }

    /** Uses only actual synchronous Binder UID/PID; G and another App-UID process cannot impersonate H. */
    private fun enforceHostCaller() {
        val pid = Binder.getCallingPid()
        if (Binder.getCallingUid() != expectedAppUid || pid <= 0 || pid == Process.myPid() || !hasSoleAppPackage()) {
            reject("caller is not a remote process of the sole expected App UID")
        }
        val hostPid = processLifetime.ownerPid()
        if (hostPid != 0 && hostPid != pid) reject("caller is not the pinned H process")
    }

    /** @param token Exact local G capability; foreign/stale/null handles fail closed. */
    private fun requireToken(token: IBinder?) {
        if (token == null || token !== lifetimeToken) reject("null, stale, or foreign G lifetime token")
    }

    /**
     * Publishes terminal state before cleanup and verifies identity again before killing only this PID.
     * No main-Looper post, remote WMS call, process-tree operation or foreign cleanup gates self-exit.
     *
     * @param reason Terminal cause, recorded outside the short pure state lock.
     */
    private fun retire(reason: String) {
        if (processLifetime.close()) finishRetirement(reason)
    }

    /** @param reason Completes only a previously committed terminal transition, outside state locks. */
    private fun finishRetirement(reason: String) {
        controls?.close()
        try {
            owner.getAndSet(null)?.let { owned ->
                mainHandler?.removeCallbacksAndMessages(owned)
                owned.session.set(null)
                unlinkOwner(owned)
            }
        } catch (error: Exception) {
            Log.e(TAG, "Own-G death-registration cleanup failed during retirement", error)
        } finally {
            Log.i(TAG, "retire reason=$reason G=${Process.myPid()} H=${processLifetime.ownerPid()}")
            if (GestureSessionProcess.permitsRetirement(Application.getProcessName(), Process.myUid(), expectedAppUid)) {
                Process.killProcess(Process.myPid())
            } else {
                Log.e(TAG, "Refusing self-exit outside exact normal-App broker process")
            }
        }
    }

    /** @param owned Cancels only this activation's registrations, including late link completion. */
    private fun unlinkOwner(owned: Owner) {
        unlinkDeath(owned.hostDeath, owned.hostDied, owned.hostLinked)
        unlinkDeath(owned.watchdogBinder, owned.watchdogDied, owned.watchdogLinked)
        owned.callback.get()?.let { unlinkDeath(it, owned.callbackDied, owned.callbackLinked) }
    }

    /** Cancels a registration once, outside state locks; kernel death may already have removed it. */
    private fun unlinkDeath(binder: IBinder, recipient: IBinder.DeathRecipient, registered: AtomicBoolean) {
        if (!registered.compareAndSet(true, false)) return
        try {
            if (!binder.unlinkToDeath(recipient, 0)) Log.d(TAG, "death registration already gone")
        } catch (error: NoSuchElementException) {
            Log.d(TAG, "death registration already removed", error)
        }
    }

    /** @return Never returns; rejected identity/capability is logged before throwing. */
    private fun reject(reason: String): Nothing {
        Log.w(TAG, "rejected uid=${Binder.getCallingUid()} pid=${Binder.getCallingPid()}: $reason")
        throw SecurityException(reason)
    }

    private companion object {
        const val TAG = "MiraxSessionBroker"
        // Process-scoped, not Service-scoped: no recreated instance in this PID may open S2.
        val processLifetime = ManagedSessionLifetime()
        val lifetimeToken = Binder().apply { attachInterface(null, ManagedSessionPairing.LIFETIME_DESCRIPTOR) }
        val owner = AtomicReference<Owner?>(null)
    }
}
