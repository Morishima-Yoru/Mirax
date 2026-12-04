package me.trinitrix.mirax.gesture.internal

import android.os.IBinder
import android.os.IInterface
import java.lang.ref.WeakReference
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import me.trinitrix.mirax.gesture.BrokerSlot
import me.trinitrix.mirax.gesture.GestureLeaseState
import me.trinitrix.mirax.gesture.HostRootLifetime
import me.trinitrix.mirax.gesture.IGestureLeaseService
import me.trinitrix.mirax.gesture.IManagedSessionBroker
import me.trinitrix.mirax.gesture.internal.GestureProtectionController.Cancellation
import me.trinitrix.mirax.gesture.internal.GestureProtectionController.Cleanup
import me.trinitrix.mirax.gesture.internal.GestureProtectionController.CleanupStep
import me.trinitrix.mirax.gesture.internal.GestureProtectionController.Connection
import me.trinitrix.mirax.gesture.internal.GestureProtectionController.Failure
import me.trinitrix.mirax.gesture.internal.GestureProtectionController.MainToken
import me.trinitrix.mirax.gesture.internal.GestureProtectionController.Reason
import me.trinitrix.mirax.gesture.internal.GestureProtectionController.RetirementTrace
import me.trinitrix.mirax.gesture.internal.GestureProtectionController.RootFact
import me.trinitrix.mirax.gesture.internal.GestureProtectionController.RootToken
import me.trinitrix.mirax.gesture.internal.GestureProtectionController.Stage
import me.trinitrix.mirax.gesture.internal.GestureProtectionController.State

/**
 * Owns epoch admission and the one observation source carried through root and managed retirement.
 *
 * @param instanceTag Controller identity shared by its live and standby tags.
 * @param retirementTrace Optional bounded diagnostics on the existing retirement path.
 */
internal class GestureActivationState(
    private val instanceTag: String,
    private val retirementTrace: RetirementTrace?,
) {
    /** OPEN can be sealed by terminal intent; only the worker holding CLAIMING can finish that claim. */
    enum class ManagedClaim { OPEN, CLAIMING, UNCLAIMED, CLAIMED }

    /** Keeps the watched BinderProxy reachable from the proof source, not from any Activity. */
    private class Observations(state: MutableStateFlow<State>) : StateFlow<State> by state.asStateFlow() {
        var managedWitness: AtomicReference<IBinder?>? = null
    }

    /** Small proof retained by the exact broker death recipient, without retaining H or an Activity. */
    class ManagedRetirement(
        private val epoch: Long,
        state: MutableStateFlow<State>,
        witness: AtomicReference<IBinder?>,
    ) {
        val claim = AtomicReference(ManagedClaim.OPEN)
        private val binderDead = AtomicBoolean(false)
        private val state = WeakReference(state)
        private val witness = WeakReference(witness)

        val proven: Boolean
            get() = when (claim.get()) {
                ManagedClaim.UNCLAIMED -> true
                ManagedClaim.CLAIMED -> binderDead.get()
                ManagedClaim.OPEN, ManagedClaim.CLAIMING -> false
            }

        /** Records only death of the pinned broker or its exact lifetime Binder. */
        fun noteDeath() {
            binderDead.set(true)
            publishProof()
        }

        /** Keeps the pinned BinderProxy reachable while an owner retains its proof source. */
        fun retainEndpoint(endpoint: IBinder) {
            witness.get()?.set(endpoint)
        }

        /** Updates an already published terminal epoch even if only its StateFlow survives. */
        fun publishProof() {
            if (!proven) return
            witness.get()?.set(null)
            state.get()?.update { if (it.epoch == epoch) withManagedRetirement(it) else it }
        }
    }

    /** Mutable ownership receipts only; no Binder/native call runs under its snapshot monitor. */
    class Epoch(val number: Long, val tag: String, val slot: BrokerSlot, val managedRetirement: ManagedRetirement) {
        val activation = AtomicLong(0L)
        val rootTask = AtomicInteger(0)
        val rootFact = AtomicReference(RootFact.NEVER_QUEUED)
        val rootFactoryEntered = AtomicBoolean(false)
        // Only MAIN reads or writes the cadence and diagnostics.
        var heartbeatAwaitingRoot = false
        var lastHostRenewStartMs: Long? = null
        val terminal = AtomicReference<Failure?>(null)
        val owner = AtomicReference<IBinder?>(null)
        val connection = AtomicReference<Connection?>(null)
        val watchdog = AtomicReference<Peer<IGestureLeaseService>?>(null)
        val managed = AtomicReference<Peer<IManagedSessionBroker>?>(null)
        val wSeen = AtomicBoolean(false)
        val gSeen = AtomicBoolean(false)
        val wBind = BindAttempt()
        val gBind = BindAttempt()
        val bootstrap = AtomicBoolean(false)
        val bootstrapRenewal = AtomicBoolean(false)
        val attached = AtomicBoolean(false)
        val stage = AtomicReference(Stage.PREFLIGHT)
        val lease = AtomicReference<IBinder?>(null)
        val identity = AtomicReference<ManagedIdentity?>(null)
        val sessionLink = AtomicReference<DeathLink?>(null)
        val root = AtomicReference<HostRootLifetime?>(null)
        val effectiveDeadline = AtomicLong(GestureLeaseState.NO_DEADLINE_MS)
        val timeout = AtomicReference<Cancellation?>(null)
        val timeoutCancelled = AtomicBoolean(false)
        val mainCancelled = AtomicBoolean(false)
        val listenerRemoved = AtomicBoolean(false)
        val leaseReleased = AtomicBoolean(false)
        val managedClosed = AtomicBoolean(false)
        val managedUnlinkReady = AtomicBoolean(false)
        val standbyRequested = AtomicBoolean(false)
        val rootRequested = AtomicBoolean(false)
        val rootObserved = AtomicBoolean(false)
        val mainToken = MainToken()
        val rootToken = RootToken()
        val pending = mutableMapOf<CleanupStep, Int>()
        val issues = mutableListOf<Failure>()
        var snapshotRevision = 0L
    }

    /** Both early removal and post-bind reconciliation are needed if bind registration is in flight. */
    class BindAttempt {
        val begun = AtomicBoolean(false)
        val finished = AtomicBoolean(false)
        val earlyRemoved = AtomicBoolean(false)
        val finallyRemoved = AtomicBoolean(false)
    }

    /** Exact linked endpoint; a link completing after cancellation is unlinked again. */
    class DeathLink(val binder: IBinder, val recipient: IBinder.DeathRecipient) {
        val linked = AtomicBoolean(false)
    }

    /** First actual received peer; reconnects never replace it. */
    class Peer<T : IInterface>(val service: T, val death: DeathLink) {
        val ready = AtomicBoolean(false)
    }

    /** G token is owned for close only after unspent identity validation and the sole claim. */
    class ManagedIdentity(val pid: Int, val lifetime: IBinder, val death: DeathLink)

    private val sequence = AtomicLong(0L)
    private val current = AtomicReference<Epoch?>(null)
    private val mutableState = MutableStateFlow<State>(State.Closed(0L, Reason.NOT_STARTED, Cleanup()))
    private val observations = Observations(mutableState)
    // shortcut: roots stay retained for this controller's lifetime, prune only after a proven native late-copy fence.
    private val retainedRoots = mutableListOf<HostRootLifetime>()

    val currentEpoch: Epoch? get() = current.get()
    val currentEpochNumber: Long? get() = current.get()?.number
    val lastEpoch: Long get() = sequence.get()

    /** @return Whether the numbered epoch is current, live and attached. */
    fun isLiveAndAttached(epochNumber: Long): Boolean {
        val epoch = current.get() ?: return false
        return epoch.number == epochNumber && epoch.terminal.get() == null && epoch.attached.get()
    }

    /** @return Whether this request won the current epoch's one standby reservation. */
    fun tryReserveStandby(epochNumber: Long): Boolean {
        val epoch = current.get() ?: return false
        return epoch.number == epochNumber && epoch.standbyRequested.compareAndSet(false, true)
    }

    /** Read-only local observations, never an Active/native-input claim. */
    val state: StateFlow<State> = observations

    /** @return A new explicit epoch, or null rather than replacing a live epoch. */
    fun admit(): Epoch? = synchronized(this) {
        val previous = current.get()
        if (previous != null && previous.terminal.get() == null) return null
        val number = sequence.incrementAndGet()
        val witness = AtomicReference<IBinder?>()
        observations.managedWitness = witness
        val slot = BrokerSlot.forEpoch(number)
        Epoch(number, "mirax-gesture-$instanceTag-$number", slot, ManagedRetirement(number, mutableState, witness)).also {
            current.set(it)
        }
    }

    /** @return Whether only this exact epoch can still admit work. */
    fun live(epoch: Epoch): Boolean = current.get() === epoch && epoch.terminal.get() == null

    /** @return Whether this cause won terminal intent, without publishing or dispatching cleanup. */
    fun beginTermination(epoch: Epoch, cause: Failure): Boolean {
        if (!epoch.terminal.compareAndSet(null, cause)) return false
        retirementTrace?.mark(RetirementTrace.Point.TERMINAL_CAS)
        epoch.managedRetirement.claim.compareAndSet(ManagedClaim.OPEN, ManagedClaim.UNCLAIMED)
        epoch.activation.incrementAndGet()
        return true
    }

    /** Stores stage progress without performing IPC or renewal. */
    fun starting(epoch: Epoch, stage: Stage) {
        epoch.stage.set(stage)
        progress(epoch)
    }

    /** Records local setView completion for this epoch. */
    fun attached(epoch: Epoch) {
        epoch.attached.set(true)
        progress(epoch)
    }

    /** Publishes only actual observed deadlines, not a client-side elapsed/uptime estimate. */
    fun progress(epoch: Epoch) {
        if (!live(epoch)) return
        val deadline = epoch.effectiveDeadline.get().takeIf { it > 0L }
        val next = if (epoch.attached.get() && deadline != null) State.Attached(epoch.number, deadline)
        else State.Starting(epoch.number, epoch.stage.get(), deadline)
        publish(epoch, next)
    }

    /** Retains the exact observed root and does not regress it to absence. */
    fun retainRoot(epoch: Epoch, root: HostRootLifetime) {
        epoch.root.set(root)
        synchronized(this) { retainedRoots.add(root) }
        synchronized(epoch) { assignRootFact(epoch, RootFact.OBSERVED) }
        if (epoch.terminal.get() != null) refreshTerminal(epoch)
    }

    /** @return 1 if reserved, 0 if stale, or -1 if this epoch has already queued a root. */
    fun reserveRoot(epoch: Epoch): Int = synchronized(epoch) {
        if (epoch.terminal.get() != null || !live(epoch)) {
            if (epoch.rootTask.get() == 0) classifyIdleRoot(epoch)
            0
        } else if (!epoch.rootTask.compareAndSet(0, 1)) {
            -1
        } else {
            assignRootFact(epoch, RootFact.QUEUED)
            1
        }
    }

    /**
     * Caller holds `synchronized(epoch)`. [RootFact.OBSERVED] and [RootFact.UNPROVED] do not regress.
     * [RootFact.ABSENT] is refused while rootTask is still 1 or 2.
     */
    private fun assignRootFact(epoch: Epoch, next: RootFact) {
        val current = epoch.rootFact.get()
        val task = epoch.rootTask.get()
        val resolved = when {
            epoch.root.get() != null || current == RootFact.OBSERVED -> RootFact.OBSERVED
            current == RootFact.UNPROVED -> RootFact.UNPROVED
            next == RootFact.ABSENT && (task == 1 || task == 2) -> current
            else -> next
        }
        epoch.rootFact.set(resolved)
    }

    /** Caller holds `synchronized(epoch)`. Task 1 or 2 is left untouched so creation can still finish. */
    private fun classifyIdleRoot(epoch: Epoch) {
        val task = epoch.rootTask.get()
        if (task == 1 || task == 2) return
        if (epoch.root.get() != null) {
            assignRootFact(epoch, RootFact.OBSERVED)
        } else if (epoch.rootFactoryEntered.get()) {
            // shortcut: Bindings.root failure retains no handle, but the interface does not prove the binding created no window; upgrade when a failed root() is specified side-effect free before return.
            assignRootFact(epoch, RootFact.UNPROVED)
        } else {
            assignRootFact(epoch, RootFact.ABSENT)
        }
    }

    /** Records an idle acquisition fact without publishing. Terminal CAS and owned close already ran. */
    fun noteIdleRoot(epoch: Epoch) {
        synchronized(epoch) { classifyIdleRoot(epoch) }
    }

    /** Seals a creator that has finished or cannot enter, then republishes an already terminal epoch. */
    fun sealUnretainedRoot(epoch: Epoch) {
        noteIdleRoot(epoch)
        if (epoch.terminal.get() != null) refreshTerminal(epoch)
    }

    /** Snapshots local receipts under a short monitor; root getters perform no IPC. */
    fun refreshTerminal(epoch: Epoch) {
        val cause = epoch.terminal.get() ?: return
        retirementTrace?.mark(RetirementTrace.Point.TERMINAL_PUBLICATION_ENTER)
        try {
            val snapshot = synchronized(epoch) {
                val root = epoch.root.get()
                epoch.snapshotRevision++
                Cleanup(epoch.pending.keys.toSet(), root?.state, root?.failure, epoch.issues.toList(),
                    epoch.snapshotRevision, epoch.rootFact.get())
            }
            val next = if (cause.reason == Reason.STOPPED) State.Closed(epoch.number, cause.reason, snapshot)
            else State.Unavailable(epoch.number, cause, snapshot)
            publish(epoch, next)
            // A death receipt racing the first terminal publication may have found no terminal state yet.
            epoch.managedRetirement.publishProof()
        } finally {
            retirementTrace?.mark(RetirementTrace.Point.TERMINAL_PUBLICATION_EXIT)
        }
    }

    /** CAS publication never resumes StateFlow collectors while holding a lifecycle monitor. */
    private fun publish(epoch: Epoch, next: State) {
        while (current.get() === epoch) {
            val previous = mutableState.value
            if (previous.epoch > epoch.number) return
            if (previous.epoch == epoch.number) {
                val previousRevision = when (previous) {
                    is State.Closed -> previous.cleanup.revision
                    is State.Unavailable -> previous.cleanup.revision
                    else -> -1L
                }
                val nextRevision = when (next) {
                    is State.Closed -> next.cleanup.revision
                    is State.Unavailable -> next.cleanup.revision
                    else -> -1L
                }
                if (nextRevision >= 0L && previousRevision > nextRevision) return
                if (previous is State.Attached && next is State.Starting) return
            }
            if (next is State.Starting || next is State.Attached) {
                if (epoch.terminal.get() != null ||
                    (previous.epoch == epoch.number && (previous is State.Closed || previous is State.Unavailable))) return
            }
            val resolved = if (epoch.managedRetirement.proven) withManagedRetirement(next) else next
            if (mutableState.compareAndSet(previous, resolved)) return
        }
    }

    companion object {
        /**
         * Whether product input may resume for this observation.
         * [HostRootLifetime.State.CLOSED] is an actual lifetime close. [HostRootLifetime.State.CLEANUP_FAILED] is not.
         * Epoch 0 [Reason.NOT_STARTED] with [RootFact.NEVER_QUEUED] is the only safe not-started state.
         * Empty pending and a null [Cleanup.rootState] are not enough.
         *
         * @param state One published controller observation.
         * @return True only when no late root for this observation can still materialize or remain open.
         */
        fun rootInputGone(state: State): Boolean {
            val cleanup = when (state) {
                is State.Closed -> state.cleanup
                is State.Unavailable -> state.cleanup
                else -> return false
            }
            if (state is State.Closed && state.epoch == 0L && state.reason == Reason.NOT_STARTED) {
                return cleanup.rootFact == RootFact.NEVER_QUEUED
            }
            return when (cleanup.rootFact) {
                RootFact.ABSENT -> cleanup.rootState == null
                RootFact.OBSERVED -> cleanup.rootState == HostRootLifetime.State.CLOSED
                RootFact.NEVER_QUEUED, RootFact.QUEUED, RootFact.UNPROVED -> false
            }
        }

        /** Adds managed proof without changing root observations or their snapshot order. */
        private fun withManagedRetirement(state: State): State = when (state) {
            is State.Closed -> if (state.cleanup.managedRetirementProven) state
                else state.copy(cleanup = state.cleanup.copy(managedRetirementProven = true))
            is State.Unavailable -> if (state.cleanup.managedRetirementProven) state
                else state.copy(cleanup = state.cleanup.copy(managedRetirementProven = true))
            else -> state
        }

        /** @return Whether [state] proves both root input retirement and safe managed rebind. */
        fun canRebind(state: State): Boolean {
            if (!rootInputGone(state)) return false
            return when (state) {
                is State.Closed -> (state.epoch == 0L && state.reason == Reason.NOT_STARTED) ||
                    state.cleanup.managedRetirementProven
                is State.Unavailable -> state.cleanup.managedRetirementProven
                else -> false
            }
        }
    }
}
