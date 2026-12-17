package me.trinitrix.mirax.gesture.internal

import android.os.Binder
import android.os.DeadObjectException
import android.os.IBinder
import android.os.IInterface
import android.os.SystemClock
import android.util.Log
import java.lang.ref.WeakReference
import java.lang.reflect.InvocationTargetException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import me.trinitrix.mirax.gesture.GestureLeaseState
import me.trinitrix.mirax.gesture.HostRootLifetime
import me.trinitrix.mirax.gesture.IGestureLeaseService
import me.trinitrix.mirax.gesture.IManagedSessionBroker
import me.trinitrix.mirax.gesture.ManagedSessionPairing
import me.trinitrix.mirax.gesture.WindowAddGatePolicy
import me.trinitrix.mirax.gesture.internal.GestureActivationState.BindAttempt
import me.trinitrix.mirax.gesture.internal.GestureActivationState.DeathLink
import me.trinitrix.mirax.gesture.internal.GestureActivationState.Epoch
import me.trinitrix.mirax.gesture.internal.GestureActivationState.ManagedClaim
import me.trinitrix.mirax.gesture.internal.GestureActivationState.ManagedIdentity
import me.trinitrix.mirax.gesture.internal.GestureActivationState.Peer
import me.trinitrix.mirax.gesture.internal.GestureProtectionController.Bindings
import me.trinitrix.mirax.gesture.internal.GestureProtectionController.CleanupStep
import me.trinitrix.mirax.gesture.internal.GestureProtectionController.Events
import me.trinitrix.mirax.gesture.internal.GestureProtectionController.Failure
import me.trinitrix.mirax.gesture.internal.GestureProtectionController.Member
import me.trinitrix.mirax.gesture.internal.GestureProtectionController.Reason
import me.trinitrix.mirax.gesture.internal.GestureProtectionController.RetirementTrace
import me.trinitrix.mirax.gesture.internal.GestureProtectionController.Stage

/**
 * Runs the H lease, root admission and independent recovery requests for exact epochs.
 * W, G and the root looper keep their own teardown responsibilities.
 *
 * @param bindings Existing scheduler and platform operations.
 * @param activationState Epoch fences and state publication.
 * @param prewarm Unarmed standby ownership and managed slot proof sink.
 * @param retirementTrace Optional bounded diagnostics on the existing retirement path.
 */
internal class GestureLeaseRecovery(
    private val bindings: Bindings,
    private val activationState: GestureActivationState,
    private val prewarm: GestureStandby,
    private val retirementTrace: RetirementTrace?,
) {
    /** One round trip for the exact attached root; a missed round leaves expiry to W. */
    private class RootHeartbeat(val root: HostRootLifetime, private val requestedNanos: Long) {
        private val receipt = AtomicLong(UNACKNOWLEDGED)

        /** Records at most one owner dispatch, even when its clock reading is invalid or late. */
        fun acknowledge(nowNanos: Long): Boolean {
            val acknowledgement = if (withinWindow(nowNanos)) nowNanos else SPENT
            return receipt.compareAndSet(UNACKNOWLEDGED, acknowledgement) && acknowledgement != SPENT
        }

        /** @return Whether MAIN took a fresh acknowledgement before the request window closed. */
        fun consume(nowNanos: Long): Boolean {
            val acknowledgedNanos = receipt.getAndSet(SPENT)
            return acknowledgedNanos >= 0L && nowNanos > acknowledgedNanos && withinWindow(nowNanos)
        }

        private fun withinWindow(nowNanos: Long): Boolean =
            requestedNanos >= 0L && nowNanos > requestedNanos && nowNanos - requestedNanos < MAIN_HEARTBEAT_NS

        private companion object {
            const val UNACKNOWLEDGED = -1L
            const val SPENT = -2L
        }
    }

    /** @return Activation callbacks fenced to the same epoch for new and adopted connections. */
    fun events(epoch: Epoch): Events = object : Events {
        override fun watchdogConnected(watchdog: IGestureLeaseService) {
            receive(epoch, Member.WATCHDOG, watchdog, epoch.wSeen, epoch.watchdog, IGestureLeaseService.DESCRIPTOR)
        }

        override fun managedConnected(broker: IManagedSessionBroker) {
            receive(epoch, Member.MANAGED, broker, epoch.gSeen, epoch.managed, IManagedSessionBroker.DESCRIPTOR)
        }

        override fun lost(member: Member, detail: String, cause: Throwable?) {
            retirementTrace?.mark(RetirementTrace.Point.DEATH_DISPATCH_ENTER)
            try {
                if (activationState.live(epoch)) unavailable(epoch, Failure(Reason.BINDING_LOST, "$member: $detail", cause))
            } finally {
                retirementTrace?.mark(RetirementTrace.Point.DEATH_DISPATCH_EXIT)
            }
        }
    }

    /** Runs a binding independently; finally reconciles registration that outlived early cleanup. */
    fun bind(epoch: Epoch, member: Member, attempt: BindAttempt, action: () -> Unit) {
        worker(epoch, Reason.BINDING_FAILED, "$member bind") {
            if (!activationState.live(epoch)) return@worker
            attempt.begun.set(true)
            try {
                if (activationState.live(epoch)) action()
            } finally {
                attempt.finished.set(true)
                if (!activationState.live(epoch)) removeBinding(epoch, member, attempt)
            }
        }
    }

    /** Pins only the first actual interface and links its exact Binder before bootstrap admission. */
    private fun <T : IInterface> receive(
        epoch: Epoch, member: Member, service: T, seen: AtomicBoolean,
        target: AtomicReference<Peer<T>?>, descriptor: String,
    ) {
        if (!activationState.live(epoch)) {
            removeBinding(epoch, member, if (member == Member.WATCHDOG) epoch.wBind else epoch.gBind, force = true)
            return
        }
        if (!seen.compareAndSet(false, true)) {
            unavailable(epoch, Failure(Reason.RECONNECTED, "$member connected more than once; no auto-rebind"))
            return
        }
        worker(epoch, Reason.INVALID_PEER, "$member identity/death link") {
            if (!activationState.live(epoch)) return@worker
            val binder = requireNotNull(service.asBinder())
            val link = deathLink(epoch, binder, "$member Binder died", managed = member == Member.MANAGED)
            val peer = Peer(service, link)
            target.set(peer)
            checkRemote(binder, descriptor)
            if (!activationState.live(epoch)) return@worker
            link(epoch, link)
            if (!activationState.live(epoch)) return@worker
            peer.ready.set(true)
            bootstrap(epoch)
        }
    }

    /** Arms once after both real connections/death links; only MAIN's first renewal opens G. */
    private fun bootstrap(epoch: Epoch) {
        if (!activationState.live(epoch) || epoch.watchdog.get()?.ready?.get() != true || epoch.managed.get()?.ready?.get() != true) return
        if (!epoch.bootstrap.compareAndSet(false, true)) return
        activationState.starting(epoch, Stage.ARMING)
        worker(epoch, Reason.ARM_FAILED, "W arm") {
            if (!activationState.live(epoch)) return@worker
            val watchdog = requireNotNull(epoch.watchdog.get()).service
            val lease = watchdog.arm(requireNotNull(epoch.owner.get())) ?: error("W arm refused")
            epoch.lease.set(lease)
            if (!activationState.live(epoch)) {
                releaseLease(epoch)
                return@worker
            }
            check(lease !is Binder && lease.isBinderAlive) { "W returned a dead/local lease" }
            postActive(epoch, 0L, Runnable { renewMain(epoch) })
        }
    }

    /** One bootstrap renewal before G opens; all later H renewals consume exact root progress on MAIN. */
    private fun renewMain(epoch: Epoch, heartbeat: RootHeartbeat? = null) {
        if (!activationState.live(epoch)) return
        try {
            check(bindings.isMainThread()) { "H renewal did not originate on MAIN" }
            if (heartbeat == null && !epoch.bootstrapRenewal.compareAndSet(false, true)) return
            val watchdog = requireNotNull(epoch.watchdog.get()).service
            val lease = requireNotNull(epoch.lease.get())
            if (heartbeat != null && (!ownsAttachedRoot(epoch, heartbeat.root) ||
                    !heartbeat.consume(bindings.elapsedRealtimeNanos()))) return
            if (!activationState.live(epoch)) return
            val startedMs = SystemClock.elapsedRealtime()
            val gapMs = epoch.lastHostRenewStartMs?.let { startedMs - it }
            Log.d(GESTURE_PROTECTION_TAG, "epoch=${epoch.number} H renew phase=begin elapsedMs=$startedMs gapMs=$gapMs")
            val deadline = watchdog.renew(lease)
            epoch.lastHostRenewStartMs = startedMs
            if (!activationState.live(epoch)) return
            if (deadline <= 0L) {
                unavailable(epoch, Failure(Reason.LEASE_TERMINAL, "W returned terminal effective deadline $deadline"))
                return
            }
            epoch.effectiveDeadline.set(deadline)
            Log.d(GESTURE_PROTECTION_TAG, "epoch=${epoch.number} W effectiveDeadline=$deadline elapsedMs=${SystemClock.elapsedRealtime()}")
            activationState.progress(epoch)
            if (heartbeat == null) openManaged(epoch)
            postActive(epoch, GestureLeaseState.MAIN_HEARTBEAT_MS, Runnable { requestRootHeartbeat(epoch) })
        } catch (error: Throwable) {
            val cause = activationFailure(Reason.RENEW_FAILED, "H MAIN renewal failed", error)
            if (activationState.live(epoch)) unavailable(epoch, cause) else issue(epoch, cause)
        }
    }

    /** Starts one round trip on a due MAIN tick. Only a successful renewal schedules the next tick. */
    private fun requestRootHeartbeat(epoch: Epoch) {
        if (!activationState.live(epoch)) return
        try {
            check(bindings.isMainThread()) { "H heartbeat must be requested on MAIN" }
            if (!epoch.attached.get()) {
                epoch.heartbeatAwaitingRoot = true
                return
            }
            epoch.heartbeatAwaitingRoot = false
            val root = requireNotNull(epoch.root.get())
            if (!ownsAttachedRoot(epoch, root)) return
            val heartbeat = RootHeartbeat(root, bindings.elapsedRealtimeNanos())
            check(bindings.postRoot(epoch.rootToken, 0L, Runnable { acknowledgeRootHeartbeat(epoch, heartbeat) })) {
                "H root looper rejected heartbeat"
            }
            if (!activationState.live(epoch)) cancelQueuedRoot(epoch)
        } catch (error: Throwable) {
            val cause = activationFailure(Reason.POST_REJECTED, "H root heartbeat dispatch failed", error)
            if (activationState.live(epoch)) unavailable(epoch, cause) else issue(epoch, cause)
        }
    }

    /** A queued request is not progress until the exact attached root's owner dispatches it. */
    private fun acknowledgeRootHeartbeat(epoch: Epoch, heartbeat: RootHeartbeat) {
        if (!ownsAttachedRoot(epoch, heartbeat.root)) return
        try {
            check(bindings.isRootThread() && !bindings.isMainThread()) { "H heartbeat requires the root looper" }
            if (heartbeat.acknowledge(bindings.elapsedRealtimeNanos())) {
                postActive(epoch, 0L, Runnable { renewMain(epoch, heartbeat) })
            }
        } catch (error: Throwable) {
            val cause = activationFailure(Reason.RENEW_FAILED, "H root heartbeat acknowledgement failed", error)
            if (activationState.live(epoch)) unavailable(epoch, cause) else issue(epoch, cause)
        }
    }

    /** @return Whether [root] is still the current epoch's attached root, without Binder or native calls. */
    private fun ownsAttachedRoot(epoch: Epoch, root: HostRootLifetime): Boolean =
        activationState.live(epoch) && epoch.attached.get() && epoch.root.get() === root && root.state == HostRootLifetime.State.ATTACHED

    /** Claims a real unspent G identity, then consumes G's existing W/C1/open/pair handshake once. */
    private fun openManaged(epoch: Epoch) {
        activationState.starting(epoch, Stage.OPENING)
        worker(epoch, Reason.INVALID_MANAGED_IDENTITY, "G identity") {
            if (!activationState.live(epoch)) return@worker
            val managed = requireNotNull(epoch.managed.get())
            val broker = managed.service
            val lifetime = broker.lifetime() ?: error("G lifetime unavailable/retired")
            checkRemote(lifetime, ManagedSessionPairing.LIFETIME_DESCRIPTOR)
            val pid = broker.processId()
            val ownerPid = broker.ownerProcessId()
            check(pid > 0 && pid != bindings.hostPid && ownerPid == 0) { "G is local, invalid, or already spent (pid=$pid owner=$ownerPid)" }
            val identity = ManagedIdentity(pid, lifetime, deathLink(epoch, lifetime, "G lifetime died", managed = true))
            val retirement = epoch.managedRetirement
            if (!activationState.live(epoch) || !retirement.claim.compareAndSet(ManagedClaim.OPEN, ManagedClaim.CLAIMING)) return@worker
            retirement.retainEndpoint(managed.death.binder)
            if (!activationState.live(epoch) || !claimManaged(pid, lifetime)) {
                retirement.claim.set(ManagedClaim.UNCLAIMED)
                if (activationState.live(epoch)) unavailable(epoch, Failure(Reason.SPENT_MANAGED_IDENTITY, "G PID/lifetime was already claimed"))
                retirement.publishProof()
                unlinkManagedAfterProof(epoch)
                return@worker
            }
            epoch.identity.set(identity)
            retirement.claim.set(ManagedClaim.CLAIMED)
            if (!activationState.live(epoch)) {
                closeManaged(epoch)
                retirement.publishProof()
                unlinkManagedAfterProof(epoch)
                return@worker
            }
            link(epoch, identity.death)
            if (!activationState.live(epoch)) return@worker
            worker(epoch, Reason.OPEN_FAILED, "G openSession") openSession@ {
                if (!activationState.live(epoch)) return@openSession
                val watchdog = requireNotNull(epoch.watchdog.get()).service
                val sessionBinder = broker.openSession(lifetime, requireNotNull(epoch.owner.get()), watchdog,
                    requireNotNull(epoch.lease.get())) ?: error("G's sole S1 open unavailable")
                if (!activationState.live(epoch)) {
                    closeManaged(epoch)
                    return@openSession
                }
                check(broker.ownerProcessId() == bindings.hostPid) { "G did not pin the real H owner" }
                checkRemote(sessionBinder, WindowAddGatePolicy.DESCRIPTOR)
                val sessionDeath = deathLink(epoch, sessionBinder, "Fixed S1 died")
                epoch.sessionLink.set(sessionDeath)
                link(epoch, sessionDeath)
                if (activationState.live(epoch)) prepareRoot(epoch, sessionBinder)
            }
        }
    }

    /** Converts only the returned fixed S1 off MAIN, then constructs/starts the actual root on its looper. */
    private fun prepareRoot(epoch: Epoch, sessionBinder: IBinder) {
        worker(epoch, Reason.SESSION_UNAVAILABLE, "fixed S1 conversion") {
            if (!activationState.live(epoch)) return@worker
            val session = bindings.fixedSession(sessionBinder)
            check(session.asBinder() === sessionBinder) { "Fixed S1 Binder identity changed" }
            if (!activationState.live(epoch)) return@worker
            activationState.starting(epoch, Stage.ROOT)
            postRootActive(epoch, Runnable {
                if (!activationState.live(epoch)) return@Runnable
                try {
                    check(bindings.isRootThread()) { "Root creation requires the H root looper" }
                    check(!bindings.isMainThread()) { "Root creation must not run on H MAIN" }
                    epoch.rootFactoryEntered.set(true)
                    val root = bindings.root(session, requireNotNull(epoch.watchdog.get()).service,
                        requireNotNull(epoch.lease.get()), requireNotNull(epoch.managed.get()).service,
                        requireNotNull(epoch.identity.get()).lifetime).getOrThrow()
                    activationState.retainRoot(epoch, root)
                    if (!activationState.live(epoch)) {
                        requestRootClose(epoch)
                        return@Runnable
                    }
                    root.start().getOrThrow()
                    if (activationState.live(epoch)) {
                        activationState.attached(epoch)
                        cancelTimeout(epoch)
                        // A standby is bound only after the live generation is actually attached.
                        prewarm.onAttached(epoch.number)
                        // If the first tick already came due during startup, let MAIN resume it now.
                        postActive(epoch, 0L, Runnable {
                            if (epoch.heartbeatAwaitingRoot) requestRootHeartbeat(epoch)
                        })
                    } else requestRootClose(epoch)
                } catch (error: Throwable) {
                    val cause = activationFailure(Reason.ROOT_FAILED, "Actual H root startup failed", error)
                    if (cause.cause is HostRootLifetime.AdmissionRevoked) {
                        prewarm.discard()
                        terminate(epoch, Failure(Reason.STOPPED, "Protection admission revoked"))
                        requestRootClose(epoch)
                    } else if (activationState.live(epoch)) {
                        unavailable(epoch, cause)
                    } else {
                        if (cause.cause !is HostRootLifetime.ClosedDuringPreparation) issue(epoch, cause)
                        requestRootClose(epoch)
                    }
                }
            })
        }
    }

    /** Rejects stale queued work and cancels an exact token again if cancellation raced enqueue. */
    private fun postActive(epoch: Epoch, delayMs: Long, action: Runnable) {
        if (!activationState.live(epoch)) return
        try {
            if (!bindings.postMain(epoch.mainToken, delayMs, Runnable { if (activationState.live(epoch)) action.run() })) {
                val cause = Failure(Reason.POST_REJECTED, "H MAIN rejected activation callback")
                if (activationState.live(epoch)) unavailable(epoch, cause) else issue(epoch, cause)
            }
            if (!activationState.live(epoch)) bindings.cancelMain(epoch.mainToken)
        } catch (error: Throwable) {
            val cause = activationFailure(Reason.POST_REJECTED, "H MAIN enqueue/cancel failed", error)
            if (activationState.live(epoch)) unavailable(epoch, cause) else issue(epoch, cause)
        }
    }

    /** Queues owned-root close before publication or peer cleanup, once for this epoch. */
    fun terminate(epoch: Epoch, cause: Failure) {
        if (!activationState.beginTermination(epoch, cause)) return
        // A non-stop terminal never preserves a standby: only an explicit control close may do that.
        if (cause.reason != Reason.STOPPED) prewarm.discard()
        // Owner-thread die would block W/G; queue it before any collector or IO dispatch can stall.
        enqueueOwnedRootClose(epoch)
        activationState.noteIdleRoot(epoch)
        activationState.refreshTerminal(epoch)
        if (cause.reason == Reason.STOPPED) Log.i(GESTURE_PROTECTION_TAG, "epoch=${epoch.number} stopped")
        else Log.e(GESTURE_PROTECTION_TAG, "epoch=${epoch.number} ${cause.reason}: ${cause.detail}", cause.cause)
        cleanup(epoch)
    }

    /** Records an unavailable primary result without changing another epoch's observations. */
    private fun unavailable(epoch: Epoch, cause: Failure) = terminate(epoch, cause)

    /** Fans out independent operations; none waits for the root looper or a different remote IPC. */
    fun cleanup(epoch: Epoch) {
        releaseLease(epoch)
        closeManaged(epoch)
        if (epoch.mainCancelled.compareAndSet(false, true)) {
            enqueueCleanup(epoch, CleanupStep.MAIN_CALLBACKS) { bindings.cancelMain(epoch.mainToken) }
        }
        cancelTimeout(epoch)
        val connection = epoch.connection.get()
        if (connection != null && epoch.listenerRemoved.compareAndSet(false, true)) {
            enqueueCleanup(epoch, CleanupStep.MANAGER_LISTENER) { connection.stopWatchingManager() }
        }
        removeBinding(epoch, Member.WATCHDOG, epoch.wBind)
        removeBinding(epoch, Member.MANAGED, epoch.gBind)
        epoch.watchdog.get()?.death?.let { unlink(epoch, it) }
        epoch.managedUnlinkReady.set(true)
        unlinkManagedAfterProof(epoch)
        epoch.identity.get()?.death?.let { unlink(epoch, it) }
        epoch.sessionLink.get()?.let { unlink(epoch, it) }
        retireRoot(epoch)
    }

    /** Releases exactly the one received opaque lease, including publication after a cancelled arm. */
    private fun releaseLease(epoch: Epoch) {
        val lease = epoch.lease.get() ?: return
        val watchdog = epoch.watchdog.get() ?: return
        if (!epoch.leaseReleased.compareAndSet(false, true)) return
        // Only the endpoint captured and death-linked for this epoch can make release idempotent.
        val endpoint = watchdog.death.binder
        enqueueCleanup(epoch, CleanupStep.W_RELEASE) {
            if (!endpoint.isBinderAlive) {
                Log.d(GESTURE_PROTECTION_TAG, "epoch=${epoch.number} captured W endpoint already dead; release not sent")
            } else {
                try {
                    watchdog.service.release(lease)
                } catch (error: DeadObjectException) {
                    if (endpoint.isBinderAlive) throw error
                    Log.d(GESTURE_PROTECTION_TAG, "epoch=${epoch.number} captured W endpoint died during release", error)
                }
            }
        }
    }

    /** Closes only an identity actually claimed unspent by this epoch, never a foreign spent G. */
    private fun closeManaged(epoch: Epoch) {
        val identity = epoch.identity.get() ?: return
        val managed = epoch.managed.get() ?: return
        if (!epoch.managedClosed.compareAndSet(false, true)) return
        // G killProcess inside close drops the reply; only the pinned endpoint can prove that death.
        val endpoint = managed.death.binder
        enqueueCleanup(epoch, CleanupStep.G_CLOSE) {
            if (!endpoint.isBinderAlive) {
                Log.d(GESTURE_PROTECTION_TAG, "epoch=${epoch.number} captured G endpoint already dead; close not sent")
            } else {
                try {
                    managed.service.close(identity.lifetime)
                    return@enqueueCleanup
                } catch (error: DeadObjectException) {
                    if (endpoint.isBinderAlive) throw error
                    Log.d(GESTURE_PROTECTION_TAG, "epoch=${epoch.number} captured G endpoint died during close", error)
                }
            }
            epoch.managedRetirement.noteDeath()
            unlinkManagedAfterProof(epoch)
        }
    }

    /** Drops the retained exact G death link only after proof and the ordered cleanup handoff. */
    private fun unlinkManagedAfterProof(epoch: Epoch) {
        if (epoch.managedUnlinkReady.get() && epoch.managedRetirement.proven) {
            prewarm.onRetirementProven(epoch.number)
            epoch.managed.get()?.death?.let { unlink(epoch, it) }
        }
    }

    /** Handles both sides of a pending bind and reconciles terminal late connection callbacks. */
    private fun removeBinding(epoch: Epoch, member: Member, attempt: BindAttempt, force: Boolean = false) {
        val connection = epoch.connection.get() ?: return
        if (!attempt.begun.get() && !force) return
        val finished = attempt.finished.get()
        val once = if (finished) attempt.finallyRemoved else attempt.earlyRemoved
        if (!force && !once.compareAndSet(false, true)) return
        val step = when {
            member == Member.WATCHDOG && finished -> CleanupStep.W_REMOVE
            member == Member.WATCHDOG -> CleanupStep.W_REMOVE_EARLY
            finished -> CleanupStep.G_UNBIND
            else -> CleanupStep.G_UNBIND_EARLY
        }
        enqueueCleanup(epoch, step) {
            if (member == Member.WATCHDOG) connection.removeWatchdog() else connection.unbindManaged()
        }
    }

    /** Cancels only the startup bound; an attached activation has no worker heartbeat/renewal. */
    fun cancelTimeout(epoch: Epoch) {
        val timer = epoch.timeout.get() ?: return
        if (epoch.timeoutCancelled.compareAndSet(false, true)) {
            enqueueCleanup(epoch, CleanupStep.TIMEOUT) { timer.cancel() }
        }
    }

    /** Registers exact death ownership, reconciling a registration that returns after cancellation. */
    private fun link(epoch: Epoch, link: DeathLink) {
        link.binder.linkToDeath(link.recipient, 0)
        link.linked.set(true)
        if (!activationState.live(epoch)) unlink(epoch, link)
        else check(link.binder.isBinderAlive) { "Binder died during link" }
    }

    /** Attempts only this link's removal; a dead kernel endpoint may already have removed it. */
    private fun unlink(epoch: Epoch, link: DeathLink) {
        if (!link.linked.compareAndSet(true, false)) return
        enqueueCleanup(epoch, CleanupStep.DEATH_LINK) {
            try {
                if (!link.binder.unlinkToDeath(link.recipient, 0)) Log.d(GESTURE_PROTECTION_TAG, "Own death link already gone")
            } catch (error: NoSuchElementException) {
                Log.d(GESTURE_PROTECTION_TAG, "Own death registration already removed", error)
            }
        }
    }

    /** @return A recipient fenced to this epoch, never the newest binding/connection. */
    private fun deathLink(epoch: Epoch, binder: IBinder, detail: String, managed: Boolean = false): DeathLink {
        if (!managed) return DeathLink(binder, IBinder.DeathRecipient { onPeerDeath(epoch, detail) })
        // The broker link may outlive its owner; the old StateFlow reader needs only the proof.
        val recovery = WeakReference(this)
        val owner = WeakReference(epoch)
        val retirement = epoch.managedRetirement
        return DeathLink(binder, IBinder.DeathRecipient {
            retirement.noteDeath()
            val coordinator = recovery.get()
            val exactEpoch = owner.get()
            if (coordinator != null && exactEpoch != null) {
                coordinator.onPeerDeath(exactEpoch, detail)
                coordinator.unlinkManagedAfterProof(exactEpoch)
            }
        })
    }

    /** Delivers one endpoint's terminal cause through the existing exact-epoch fence. */
    private fun onPeerDeath(epoch: Epoch, detail: String) {
        retirementTrace?.mark(RetirementTrace.Point.DEATH_DISPATCH_ENTER)
        try {
            if (activationState.live(epoch)) unavailable(epoch, Failure(Reason.BINDING_LOST, detail))
        } finally {
            retirementTrace?.mark(RetirementTrace.Point.DEATH_DISPATCH_EXIT)
        }
    }

    /** Validates exact ordinary remote endpoints; descriptors alone are not native-owner proof. */
    private fun checkRemote(binder: IBinder, descriptor: String) {
        check(binder !is Binder && binder.isBinderAlive && binder.interfaceDescriptor == descriptor) {
            "Dead, local, or unexpected $descriptor endpoint"
        }
    }

    /**
     * Drops a queued root start, then requests close for any root already created.
     * Native teardown remains on the root looper.
     */
    private fun retireRoot(epoch: Epoch) {
        retirementTrace?.dispatchEnter(CleanupStep.ROOT_REQUEST)
        try {
            if (cancelQueuedRoot(epoch) && epoch.rootTask.compareAndSet(1, 3)) activationState.sealUnretainedRoot(epoch)
            requestRootClose(epoch)
        } finally {
            retirementTrace?.dispatchExit(CleanupStep.ROOT_REQUEST)
        }
    }

    /** Queues root creation on the root looper and drops it when this epoch is no longer current. */
    private fun postRootActive(epoch: Epoch, action: Runnable) {
        val admit = activationState.reserveRoot(epoch)
        if (admit == 0) {
            if (epoch.terminal.get() != null) activationState.refreshTerminal(epoch)
            return
        }
        if (admit < 0) {
            val cause = Failure(Reason.POST_REJECTED, "H root task already queued")
            if (activationState.live(epoch)) unavailable(epoch, cause) else issue(epoch, cause)
            return
        }
        val stamp = epoch.activation.get()
        try {
            val accepted = bindings.postRoot(epoch.rootToken, 0L, Runnable {
                if (!epoch.rootTask.compareAndSet(1, 2)) {
                    if (epoch.rootTask.get() == 3) activationState.sealUnretainedRoot(epoch)
                    return@Runnable
                }
                try {
                    if (epoch.activation.get() != stamp || !activationState.live(epoch)) {
                        if (epoch.root.get() != null) requestRootClose(epoch)
                        return@Runnable
                    }
                    action.run()
                } finally {
                    epoch.rootTask.set(3)
                    activationState.sealUnretainedRoot(epoch)
                }
            })
            if (!accepted) {
                epoch.rootTask.set(3)
                activationState.sealUnretainedRoot(epoch)
                val cause = Failure(Reason.POST_REJECTED, "H root looper rejected activation callback")
                if (activationState.live(epoch)) unavailable(epoch, cause) else issue(epoch, cause)
            } else if (!activationState.live(epoch)) {
                if (cancelQueuedRoot(epoch) && epoch.rootTask.compareAndSet(1, 3)) activationState.sealUnretainedRoot(epoch)
            }
        } catch (error: Throwable) {
            if (cancelQueuedRoot(epoch) && epoch.rootTask.compareAndSet(1, 3)) activationState.sealUnretainedRoot(epoch)
            val cause = activationFailure(Reason.POST_REJECTED, "H root enqueue/cancel failed", error)
            if (activationState.live(epoch)) unavailable(epoch, cause) else issue(epoch, cause)
        }
    }

    /**
     * Queues [HostRootLifetime.enqueueClose] when a handle already exists.
     * No settle callback here: that publication must not run before peer cleanup is dispatched.
     * Post rejection stays on the lifetime as [HostRootLifetime.State.CLEANUP_FAILED], not [HostRootLifetime.State.CLOSED].
     */
    private fun enqueueOwnedRootClose(epoch: Epoch) {
        val root = epoch.root.get() ?: return
        try {
            root.enqueueClose()
        } catch (error: Throwable) {
            issue(epoch, activationFailure(Reason.CLEANUP_FAILED, "Root close request failed", error))
        }
    }

    /**
     * Records root close without waiting for MAIN.
     * A close already queued by [enqueueOwnedRootClose] only receives the settle callback.
     * The callback publishes the terminal root state and may run synchronously off-owner.
     */
    private fun requestRootClose(epoch: Epoch) {
        val root = epoch.root.get() ?: return
        if (!epoch.rootRequested.compareAndSet(false, true)) {
            activationState.refreshTerminal(epoch)
            return
        }
        try {
            root.requestClose(Runnable {
                if (epoch.rootObserved.compareAndSet(false, true)) {
                    if (root.state == HostRootLifetime.State.CLEANUP_FAILED) {
                        issue(epoch, Failure(Reason.CLEANUP_FAILED, "Actual root cleanup incomplete", root.failure))
                    } else {
                        activationState.refreshTerminal(epoch)
                    }
                }
            })
        } catch (error: Throwable) {
            issue(epoch, activationFailure(Reason.CLEANUP_FAILED, "Root close request failed", error))
        } finally {
            activationState.refreshTerminal(epoch)
        }
    }

    /** @return False when [Bindings.cancelRoot] threw; the queued callback may still run. */
    private fun cancelQueuedRoot(epoch: Epoch): Boolean = try {
        bindings.cancelRoot(epoch.rootToken)
        true
    } catch (error: Throwable) {
        issue(epoch, activationFailure(Reason.CLEANUP_FAILED, "Root callback cancel failed", error))
        false
    }

    /** Dispatches independent work, exposing scheduler rejection rather than leaving healthy Starting. */
    fun worker(epoch: Epoch, reason: Reason, detail: String, action: () -> Unit) {
        try {
            if (!bindings.execute(Runnable {
                try {
                    action()
                } catch (error: Throwable) {
                    val cause = activationFailure(reason, detail, error)
                    if (activationState.live(epoch)) unavailable(epoch, cause) else issue(epoch, cause)
                }
            })) {
                val cause = Failure(Reason.POST_REJECTED, "IO rejected $detail")
                if (activationState.live(epoch)) unavailable(epoch, cause) else issue(epoch, cause)
            }
        } catch (error: Throwable) {
            val cause = activationFailure(Reason.POST_REJECTED, "IO dispatch failed: $detail", error)
            if (activationState.live(epoch)) unavailable(epoch, cause) else issue(epoch, cause)
        }
    }

    /** Launches one cleanup without awaiting another; counts overlapping late-bind reconciliations. */
    private fun enqueueCleanup(epoch: Epoch, step: CleanupStep, action: () -> Unit) {
        retirementTrace?.dispatchEnter(step)
        try {
            synchronized(epoch) { epoch.pending[step] = (epoch.pending[step] ?: 0) + 1 }
            activationState.refreshTerminal(epoch)
            val task = Runnable {
                val error = runCatching { action() }.exceptionOrNull()
                completeCleanup(epoch, step, error)
            }
            try {
                if (!bindings.execute(task)) completeCleanup(epoch, step, IllegalStateException("IO rejected $step"))
            } catch (error: Throwable) {
                completeCleanup(epoch, step, error)
            }
        } finally {
            retirementTrace?.dispatchExit(step)
        }
    }

    /** Records a completed attempt, never equating IPC return with native/process reclamation. */
    private fun completeCleanup(epoch: Epoch, step: CleanupStep, error: Throwable?) {
        synchronized(epoch) {
            val remaining = (epoch.pending[step] ?: 1) - 1
            if (remaining == 0) epoch.pending.remove(step) else epoch.pending[step] = remaining
        }
        if (error != null) issue(epoch, activationFailure(Reason.CLEANUP_FAILED, "$step failed", error))
        else activationState.refreshTerminal(epoch)
    }

    /** Preserves cleanup errors separately from the terminal primary reason. */
    private fun issue(epoch: Epoch, cause: Failure) {
        Log.e(GESTURE_PROTECTION_TAG, "epoch=${epoch.number} ${cause.detail}", cause.cause)
        synchronized(epoch) { epoch.issues.add(cause) }
        // A cleanup failure landing after a STOPPED terminal must not keep a preserved standby.
        if (cause.reason == Reason.CLEANUP_FAILED) {
            Log.d(GESTURE_PROTECTION_TAG, "epoch=${epoch.number} standby discarded after cleanup failure")
            prewarm.discard()
        }
        if (activationState.live(epoch)) unavailable(epoch, cause) else activationState.refreshTerminal(epoch)
    }

    private companion object {
        const val MAIN_HEARTBEAT_NS = GestureLeaseState.MAIN_HEARTBEAT_MS * 1_000_000L
        // Process-wide claims prevent two controllers from opening the same apparently unspent G.
        val managedClaims = mutableListOf<Pair<Int, IBinder>>()

        /** @return Sole in-H claim of the actual G PID/token, with no Binder method under the lock. */
        fun claimManaged(pid: Int, lifetime: IBinder): Boolean = synchronized(managedClaims) {
            if (managedClaims.any { it.first == pid || it.second === lifetime }) false
            else {
                managedClaims.add(pid to lifetime)
                true
            }
        }
    }
}

/** @return A typed failure retaining the underlying platform/reflection exception. */
internal fun activationFailure(reason: Reason, detail: String, error: Throwable): Failure =
    Failure(reason, detail, if (error is InvocationTargetException) error.targetException ?: error else error)
