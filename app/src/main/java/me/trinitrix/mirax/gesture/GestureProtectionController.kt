package me.trinitrix.mirax.gesture

import android.content.Context
import android.os.Binder
import android.os.DeadObjectException
import android.os.IBinder
import android.os.IInterface
import android.os.SystemClock
import android.util.Log
import android.view.View
import android.view.ViewParent
import java.lang.ref.WeakReference
import java.lang.reflect.InvocationTargetException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.atomic.AtomicReferenceArray
import java.util.concurrent.locks.ReentrantLock
import java.util.UUID
import kotlin.concurrent.withLock
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/**
 * Explicit H bootstrap/retirement owner for one activation at a time, never a protection certificate.
 *
 * Every epoch owns separate W/G connections, capabilities and callbacks. Close publishes terminal
 * intent before dispatch; native root disposal and independent W/G retirement are distinct results.
 * No WFD, Activity, global Session, permission UI, process killing, or implicit retry is involved.
 *
 * @param bindings Real Android operations by default; the same boundary is consumed deterministically in tests.
 */
internal class GestureProtectionController internal constructor(private val bindings: Bindings) : AutoCloseable {
    /** Typed failure/closure causes, usable without parsing exception strings. */
    enum class Reason {
        NOT_STARTED, STOPPED, UNSUPPORTED_SDK, UNSUPPORTED_CONTRACT, FOREIGN_CONTEXT, MANAGER_UNAVAILABLE,
        PERMISSION_REQUIRED, WRONG_SHIZUKU_UID, BINDING_FAILED, BINDING_LOST, RECONNECTED,
        INVALID_PEER, INVALID_MANAGED_IDENTITY, SPENT_MANAGED_IDENTITY, ARM_FAILED,
        RENEW_FAILED, LEASE_TERMINAL, OPEN_FAILED, SESSION_UNAVAILABLE, ROOT_FAILED,
        POST_REJECTED, START_TIMEOUT, CLEANUP_FAILED,
    }

    /** Bootstrap observation only; worker progress cannot renew H. */
    enum class Stage { PREFLIGHT, BINDING, ARMING, OPENING, ROOT }

    /** Independently owned binding/death sources. */
    enum class Member { MANAGER, WATCHDOG, MANAGED }

    /** Pending cleanup requests, not proof that peers/native resources have disappeared. */
    enum class CleanupStep {
        MAIN_CALLBACKS, TIMEOUT, MANAGER_LISTENER, W_RELEASE, G_CLOSE,
        W_REMOVE_EARLY, W_REMOVE, G_UNBIND_EARLY, G_UNBIND, DEATH_LINK, ROOT_REQUEST,
    }

    /**
     * Optional fixed-size diagnostic storage; never invokes observers or logs on the retirement path.
     * Marks contain only a fixed point, elapsedRealtime and the actual Java Thread.id, not a Linux TID.
     * Slots preserve reservation order; a concurrent snapshot reports unpublished reservations honestly.
     */
    internal class RetirementTrace {
        /** Fixed points on the actual controller/root path, never an acceptance oracle. */
        enum class Point {
            TERMINAL_CAS, TERMINAL_PUBLICATION_ENTER, TERMINAL_PUBLICATION_EXIT,
            DEATH_DISPATCH_ENTER, DEATH_DISPATCH_EXIT,
            MAIN_CALLBACKS_DISPATCH_ENTER, MAIN_CALLBACKS_DISPATCH_EXIT,
            TIMEOUT_DISPATCH_ENTER, TIMEOUT_DISPATCH_EXIT,
            MANAGER_LISTENER_DISPATCH_ENTER, MANAGER_LISTENER_DISPATCH_EXIT,
            W_RELEASE_DISPATCH_ENTER, W_RELEASE_DISPATCH_EXIT,
            G_CLOSE_DISPATCH_ENTER, G_CLOSE_DISPATCH_EXIT,
            W_REMOVE_EARLY_DISPATCH_ENTER, W_REMOVE_EARLY_DISPATCH_EXIT,
            W_REMOVE_DISPATCH_ENTER, W_REMOVE_DISPATCH_EXIT,
            G_UNBIND_EARLY_DISPATCH_ENTER, G_UNBIND_EARLY_DISPATCH_EXIT,
            G_UNBIND_DISPATCH_ENTER, G_UNBIND_DISPATCH_EXIT,
            DEATH_LINK_DISPATCH_ENTER, DEATH_LINK_DISPATCH_EXIT,
            ROOT_REQUEST_DISPATCH_ENTER, ROOT_REQUEST_DISPATCH_EXIT,
            ROOT_CLOSE_CAS, ROOT_OWNER_POST_ENTER, ROOT_OWNER_POST_EXIT, ROOT_OWNER_CALLBACK_ENTER,
            DIE_ENTER, DIE_EXIT, CONTEXT_RELEASE_ENTER, CONTEXT_RELEASE_EXIT,
            FULL_PROBE_COMPLETION,
        }

        /** Primitive diagnostic receipt; no capabilities or platform objects are retained. */
        data class Mark(val point: Point, val elapsedMs: Long, val threadId: Long)

        /** Bounded immutable copy; inFlight slots and dropped marks are not silently omitted. */
        data class Snapshot(val marks: List<Mark>, val dropped: Long, val inFlight: Int)

        private val reserved = AtomicInteger()
        private val dropped = AtomicLong()
        private val marks = AtomicReferenceArray<Mark>(CAPACITY)

        /** @param point Fixed stage to record without IPC, monitors, callbacks or logging. */
        fun mark(point: Point) {
            val slot = reserved.getAndUpdate { if (it < CAPACITY) it + 1 else it }
            if (slot == CAPACITY) {
                dropped.incrementAndGet()
                return
            }
            marks.set(slot, Mark(point, SystemClock.elapsedRealtime(), Thread.currentThread().id))
        }

        /** @return At most [CAPACITY] records in reservation order, not a cross-thread timing sort. */
        fun snapshot(): Snapshot {
            val count = reserved.get()
            val copy = (0 until count).mapNotNull { marks.get(it) }
            return Snapshot(copy, dropped.get(), count - copy.size)
        }

        /** @param step Exact existing cleanup dispatch whose entry is being sampled. */
        fun dispatchEnter(step: CleanupStep) = mark(when (step) {
            CleanupStep.MAIN_CALLBACKS -> Point.MAIN_CALLBACKS_DISPATCH_ENTER
            CleanupStep.TIMEOUT -> Point.TIMEOUT_DISPATCH_ENTER
            CleanupStep.MANAGER_LISTENER -> Point.MANAGER_LISTENER_DISPATCH_ENTER
            CleanupStep.W_RELEASE -> Point.W_RELEASE_DISPATCH_ENTER
            CleanupStep.G_CLOSE -> Point.G_CLOSE_DISPATCH_ENTER
            CleanupStep.W_REMOVE_EARLY -> Point.W_REMOVE_EARLY_DISPATCH_ENTER
            CleanupStep.W_REMOVE -> Point.W_REMOVE_DISPATCH_ENTER
            CleanupStep.G_UNBIND_EARLY -> Point.G_UNBIND_EARLY_DISPATCH_ENTER
            CleanupStep.G_UNBIND -> Point.G_UNBIND_DISPATCH_ENTER
            CleanupStep.DEATH_LINK -> Point.DEATH_LINK_DISPATCH_ENTER
            CleanupStep.ROOT_REQUEST -> Point.ROOT_REQUEST_DISPATCH_ENTER
        })

        /** @param step Exact existing cleanup dispatch whose return/throw is being sampled. */
        fun dispatchExit(step: CleanupStep) = mark(when (step) {
            CleanupStep.MAIN_CALLBACKS -> Point.MAIN_CALLBACKS_DISPATCH_EXIT
            CleanupStep.TIMEOUT -> Point.TIMEOUT_DISPATCH_EXIT
            CleanupStep.MANAGER_LISTENER -> Point.MANAGER_LISTENER_DISPATCH_EXIT
            CleanupStep.W_RELEASE -> Point.W_RELEASE_DISPATCH_EXIT
            CleanupStep.G_CLOSE -> Point.G_CLOSE_DISPATCH_EXIT
            CleanupStep.W_REMOVE_EARLY -> Point.W_REMOVE_EARLY_DISPATCH_EXIT
            CleanupStep.W_REMOVE -> Point.W_REMOVE_DISPATCH_EXIT
            CleanupStep.G_UNBIND_EARLY -> Point.G_UNBIND_EARLY_DISPATCH_EXIT
            CleanupStep.G_UNBIND -> Point.G_UNBIND_DISPATCH_EXIT
            CleanupStep.DEATH_LINK -> Point.DEATH_LINK_DISPATCH_EXIT
            CleanupStep.ROOT_REQUEST -> Point.ROOT_REQUEST_DISPATCH_EXIT
        })

        companion object {
            const val CAPACITY = 256
        }
    }

    /** First primary cause or a separately observed cleanup failure, retaining the original cause. */
    data class Failure(val reason: Reason, val detail: String, val cause: Throwable? = null)

    /**
     * Whether this epoch retained an H root handle. Not a native FD or renderer proof.
     * [NEVER_QUEUED] is only the epoch-0 [Reason.NOT_STARTED] initial. It is not absence.
     * [QUEUED] means a root callback may still create, including inside [Bindings.root] before retention.
     * [OBSERVED] means this epoch holds a [HostRootLifetime]; a later null read must not clear it.
     * [ABSENT] means the callback was rejected, removed, or skipped before [Bindings.root] returned.
     * [UNPROVED] means [Bindings.root] failed before this controller retained a handle.
     */
    enum class RootFact { NEVER_QUEUED, QUEUED, OBSERVED, ABSENT, UNPROVED }

    /**
     * Actual root observation plus outstanding/failed requests; deliberately has no complete flag.
     * Empty [pending] and a null [rootState] do not prove that no late root can appear.
     * [rootFact] defaults to [RootFact.NEVER_QUEUED], which is unknown rather than proof of absence.
     * [managedRetirementProven] means no claim can occur, or the exact claimed G Binder died.
     * It is not proof of native reclamation, and is not required to open controls.
     */
    data class Cleanup(
        val pending: Set<CleanupStep> = emptySet(),
        val rootState: HostRootLifetime.State? = null,
        val rootFailure: Throwable? = null,
        val issues: List<Failure> = emptyList(),
        val revision: Long = 0L,
        val rootFact: RootFact = RootFact.NEVER_QUEUED,
        val managedRetirementProven: Boolean = false,
    )

    /** ATTACHED means local setView returned; CLOSED means terminal intent, not native reclamation. */
    sealed interface State {
        val epoch: Long
        data class Starting(override val epoch: Long, val stage: Stage, val effectiveDeadlineMs: Long?) : State
        data class Attached(override val epoch: Long, val effectiveDeadlineMs: Long) : State
        data class Unavailable(override val epoch: Long, val failure: Failure, val cleanup: Cleanup) : State
        data class Closed(override val epoch: Long, val reason: Reason, val cleanup: Cleanup) : State
    }

    /** Exact callback token, never a global Handler cancellation. */
    class MainToken

    /** Exact root-looper token. Distinct from [MainToken] so MAIN cancellation cannot drop root cleanup. */
    class RootToken

    /** One scheduler registration that may be cancelled without awaiting a blocked IPC. */
    interface Cancellation {
        /** Cancels only this registration. */
        fun cancel()
    }

    /** Callbacks from the actual dedicated Shizuku/AMS connections, including terminal rebind events. */
    interface Events {
        /** Receives the exact connected W interface, not a PID supplied by H. */
        fun watchdogConnected(watchdog: IGestureLeaseService)
        /** Receives the exact connected G interface. */
        fun managedConnected(broker: IManagedSessionBroker)
        /** Marks disconnect, binding death, null binding, or manager death terminal. */
        fun lost(member: Member, detail: String, cause: Throwable? = null)
    }

    /** Separate exact W args/connection and AMS G connection for a single unique activation tag. */
    interface Connection {
        /** Registers only this activation's W binding. */
        fun bindWatchdog()
        /** Registers only this activation's G binding, throwing if AMS refuses. */
        fun bindManaged()
        /** Removes only this activation-specific Shizuku tag and connection. */
        fun removeWatchdog()
        /** Unbinds only this exact AMS ServiceConnection. */
        fun unbindManaged()
        /** Removes only this activation's manager-death listener. */
        fun stopWatchingManager()
    }

    /** Small consumed Android/scheduler/root boundary; the default performs real APIs/protocols. */
    interface Bindings {
        val hostPid: Int
        /** Null unless a bounded native-retirement diagnostic case explicitly supplies it. */
        val retirementTrace: RetirementTrace? get() = null
        /** @return A typed preflight failure, or null for already-granted live shell Shizuku. */
        fun preflight(): Failure?
        /** @return A new genuine local H owner-death Binder. */
        fun ownerDeath(): IBinder
        /**
         * @param tag Unique activation tag for the Shizuku user-service binding.
         * @param slot Fixed dedicated broker slot alternating across epochs.
         * @param events Activation callbacks for the supplied tag and slot.
         * @return Dedicated connections/listener for the supplied unique tag and slot.
         */
        fun connection(tag: String, slot: BrokerSlot, events: Events): Connection
        /** @return Whether an independent IO coroutine accepted this task. Never runs inline. */
        fun execute(action: Runnable): Boolean
        /** @return Independent startup timeout registration; it never renews H. */
        fun timeout(delayMs: Long, action: Runnable): Cancellation
        /** @return Whether this call is on H MAIN, the only H-renewal source. */
        fun isMainThread(): Boolean
        /** @return Trusted monotonic elapsed time, including sleep, for root heartbeat freshness. */
        fun elapsedRealtimeNanos(): Long = SystemClock.elapsedRealtimeNanos()
        /** @return Whether the exact main callback was accepted. */
        fun postMain(token: MainToken, delayMs: Long, action: Runnable): Boolean
        /** Removes only callbacks carrying this exact token. */
        fun cancelMain(token: MainToken)
        /** @return Whether this call is on the dedicated H root looper, never MAIN. */
        fun isRootThread(): Boolean
        /** @return Whether the exact root-looper callback was accepted. Never runs inline. */
        fun postRoot(token: RootToken, delayMs: Long, action: Runnable): Boolean
        /** Removes only root-looper callbacks carrying this exact token. Must not start the looper. */
        fun cancelRoot(token: RootToken)
        /** @return Typed fixed S1 for the exact returned Binder, never the global Session. */
        fun fixedSession(binder: IBinder): IInterface
        /**
         * @return Whether this boundary admits a second unarmed binding pair for standby prewarm.
         * The real Android boundary admits it; doubles opt in only where a test needs it.
         */
        val standbySupported: Boolean get() = false
        /** @return An unstarted root bound to the caller looper. Call only from the H root looper. */
        fun root(session: IInterface, watchdog: IGestureLeaseService, lease: IBinder,
            broker: IManagedSessionBroker, lifetime: IBinder): Result<HostRootLifetime>
    }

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

    /** OPEN can be sealed by terminal intent; only the worker holding CLAIMING can finish that claim. */
    private enum class ManagedClaim { OPEN, CLAIMING, UNCLAIMED, CLAIMED }

    /** Keeps the watched BinderProxy reachable from the proof source, not from any Activity. */
    private class Observations(state: MutableStateFlow<State>) : StateFlow<State> by state.asStateFlow() {
        var managedWitness: AtomicReference<IBinder?>? = null
    }

    /** Small proof retained by the exact broker death recipient, without retaining H or an Activity. */
    private class ManagedRetirement(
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
    private class Epoch(val number: Long, val tag: String, val slot: BrokerSlot, val managedRetirement: ManagedRetirement) {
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
    private class BindAttempt {
        val begun = AtomicBoolean(false)
        val finished = AtomicBoolean(false)
        val earlyRemoved = AtomicBoolean(false)
        val finallyRemoved = AtomicBoolean(false)
    }

    /** Exact linked endpoint; a link completing after cancellation is unlinked again. */
    private class DeathLink(val binder: IBinder, val recipient: IBinder.DeathRecipient) {
        val linked = AtomicBoolean(false)
    }

    /** First actual received peer; reconnects never replace it. */
    private class Peer<T : IInterface>(val service: T, val death: DeathLink) {
        val ready = AtomicBoolean(false)
    }

    /** G token is owned for close only after unspent identity validation and the sole claim. */
    private class ManagedIdentity(val pid: Int, val lifetime: IBinder, val death: DeathLink)

    private val retirementTrace = bindings.retirementTrace
    private val instanceTag = UUID.randomUUID().toString()
    private val sequence = AtomicLong(0L)
    private val standbySequence = AtomicLong(0L)
    // At most one unarmed standby pair; it survives a panel release and only a proven terminal clears it.
    private val standby = AtomicReference<GestureStandbyPrewarm?>(null)
    private val current = AtomicReference<Epoch?>(null)
    // Per-controller slot retirement ledger: each value is the last epoch proven dead on that slot.
    private val slotRetirement = ReentrantLock()
    private val slotRetiredEpoch = mutableMapOf<BrokerSlot, Long>()
    private val mutableState = MutableStateFlow<State>(State.Closed(0L, Reason.NOT_STARTED, Cleanup()))
    private val observations = Observations(mutableState)
    // shortcut: roots stay retained for this controller's lifetime, prune only after a proven native late-copy fence.
    private val retainedRoots = mutableListOf<HostRootLifetime>()

    /** Read-only local observations, never an Active/native-input claim. */
    val state: StateFlow<State> = observations

    /** @return Whether a new explicit epoch was admitted; a live epoch is never implicitly replaced. */
    fun start(): Boolean {
        val epoch = synchronized(this) {
            val previous = current.get()
            if (previous != null && previous.terminal.get() == null) {
                return false
            }
            val number = sequence.incrementAndGet()
            val witness = AtomicReference<IBinder?>()
            observations.managedWitness = witness
            val slot = if (number % 2L == 1L) BrokerSlot.A else BrokerSlot.B
            Epoch(number, "mirax-gesture-$instanceTag-$number", slot, ManagedRetirement(number, mutableState, witness)).also {
                current.set(it)
            }
        }
        progress(epoch)
        try {
            val timer = bindings.timeout(GestureLeaseState.BOOTSTRAP_MS, Runnable {
                if (!epoch.attached.get()) unavailable(epoch, Failure(Reason.START_TIMEOUT, "Bootstrap exceeded the fixed lease window"))
            })
            epoch.timeout.set(timer)
            if (!live(epoch)) cancelTimeout(epoch)
        } catch (error: Throwable) {
            unavailable(epoch, failure(Reason.POST_REJECTED, "Startup timeout rejected", error))
        }
        worker(epoch, Reason.BINDING_FAILED, "preflight/binding setup") {
            if (!live(epoch)) return@worker
            val denied = bindings.preflight()
            if (denied != null) {
                unavailable(epoch, denied)
                return@worker
            }
            if (!live(epoch)) return@worker
            epoch.owner.set(bindings.ownerDeath())
            when (adoptStandby(epoch)) {
                StandbyAdoption.ADOPTED -> {
                    starting(epoch, Stage.BINDING)
                    bootstrap(epoch)
                    return@worker
                }
                StandbyAdoption.NONE -> Unit
            }
            val connection = bindings.connection(epoch.tag, epoch.slot, object : Events {
                override fun watchdogConnected(watchdog: IGestureLeaseService) {
                    receive(epoch, Member.WATCHDOG, watchdog, epoch.wSeen, epoch.watchdog, IGestureLeaseService.DESCRIPTOR)
                }
                override fun managedConnected(broker: IManagedSessionBroker) {
                    receive(epoch, Member.MANAGED, broker, epoch.gSeen, epoch.managed, IManagedSessionBroker.DESCRIPTOR)
                }
                override fun lost(member: Member, detail: String, cause: Throwable?) {
                    retirementTrace?.mark(RetirementTrace.Point.DEATH_DISPATCH_ENTER)
                    try {
                        if (live(epoch)) unavailable(epoch, Failure(Reason.BINDING_LOST, "$member: $detail", cause))
                    } finally {
                        retirementTrace?.mark(RetirementTrace.Point.DEATH_DISPATCH_EXIT)
                    }
                }
            })
            epoch.connection.set(connection)
            if (!live(epoch)) {
                cleanup(epoch)
                return@worker
            }
            starting(epoch, Stage.BINDING)
            bind(epoch, Member.WATCHDOG, epoch.wBind) { connection.bindWatchdog() }
            bind(epoch, Member.MANAGED, epoch.gBind) { connection.bindManaged() }
        }
        return true
    }

    /** Terminates the current epoch before dispatch; explicit later start creates a different epoch. */
    override fun close() = close(preserveStandby = false)

    /**
     * @param preserveStandby Keep the unarmed standby pair alive for the next epoch. Only the panel
     * and confirmation-dialog paths may preserve it; every other close discards it.
     */
    fun close(preserveStandby: Boolean) {
        if (!preserveStandby) clearStandby()
        current.get()?.let { terminate(it, Failure(Reason.STOPPED, "Explicit host stop")) }
    }

    /** Discards exactly the one unarmed standby pair, if any. Never touches the live epoch. */
    private fun clearStandby() {
        standby.getAndSet(null)?.close()
    }

    /**
     * Records that [epoch]'s managed process is proven dead. A slot may host a standby only after
     * its previous owner's death proof arrived; the proof may arrive after attach, so any attached
     * live epoch whose standby is still missing is reconsidered here.
     *
     * @param epoch Terminal epoch whose managed death proof just became available.
     */
    private fun markSlotDeathProven(epoch: Epoch) {
        slotRetirement.withLock { slotRetiredEpoch[epoch.slot] = epoch.number }
        val live = current.get()
        if (live != null && live.attached.get()) startStandby(live)
    }

    /**
     * @param slot Fixed slot proposed for the standby pair.
     * @return Whether no live armed process can conflict with a standby on the slot. The opposite
     * slot's latest owner is always an older epoch, so only its death proof admits the standby.
     */
    private fun slotAdmitsStandby(slot: BrokerSlot): Boolean {
        val previousOwner = sequence.get().let { current ->
            var candidate = current
            while (candidate > 0L) {
                val candidateSlot = if (candidate % 2L == 1L) BrokerSlot.A else BrokerSlot.B
                if (candidateSlot == slot) break
                candidate--
            }
            candidate
        }
        if (previousOwner <= 0L) return true
        return slotRetirement.withLock { slotRetiredEpoch[slot] ?: 0L } >= previousOwner
    }

    /**
     * Binds exactly one standby pair for the opposite fixed slot once this epoch is attached.
     * The standby is bound and death-linked only; it never arms, renews, opens, pairs, or registers.
     * If the opposite slot's previous death proof has not arrived yet, the standby stays unrequested
     * and the proof handler retries it.
     *
     * @param epoch Live attached epoch whose opposite slot should host the standby.
     */
    private fun startStandby(epoch: Epoch) {
        if (!bindings.standbySupported) return
        if (!live(epoch) || !epoch.attached.get()) return
        if (standby.get() != null) return
        val slot = epoch.slot.opposite()
        if (!slotAdmitsStandby(slot)) return
        if (!epoch.standbyRequested.compareAndSet(false, true)) return
        val tag = "mirax-gesture-$instanceTag-standby-${standbySequence.incrementAndGet()}"
        worker(epoch, Reason.BINDING_FAILED, "standby bind") {
            if (!live(epoch) || standby.get() != null) return@worker
            val created = try {
                GestureStandbyPrewarm(tag, slot) { events -> bindings.connection(tag, slot, events) }
            } catch (error: Throwable) {
                Log.d(TAG, "epoch=${epoch.number} standby connection unavailable", error)
                return@worker
            }
            if (!standby.compareAndSet(null, created)) {
                created.close()
                return@worker
            }
            try {
                val bound = created.issueBinds(
                    bindWatchdog = { created.connection.bindWatchdog() },
                    bindManaged = { created.connection.bindManaged() },
                )
                if (!bound) {
                    if (standby.compareAndSet(created, null)) created.close()
                    return@worker
                }
            } catch (error: Throwable) {
                Log.d(TAG, "epoch=${epoch.number} standby bind failed", error)
                if (standby.compareAndSet(created, null)) created.close()
                return@worker
            }
            if (!live(epoch)) {
                if (standby.compareAndSet(created, null)) created.close()
                return@worker
            }
            Log.d(TAG, "epoch=${epoch.number} standby bound slot=$slot tag=$tag")
        }
    }

    /** How a new epoch relates to the surviving standby, if any. */
    private enum class StandbyAdoption { ADOPTED, NONE }

    /**
     * @param epoch New epoch that may adopt the standby bound for its own slot.
     * @return ADOPTED when ready peers were installed and binding must be skipped, NONE when no
     * usable standby exists and the normal cold path runs. A standby for the other slot is kept
     * because it still belongs to a future generation; a same-slot standby that is still binding
     * or poisoned is discarded so the epoch falls back to a single clean cold bind.
     */
    private fun adoptStandby(epoch: Epoch): StandbyAdoption {
        val created = standby.get() ?: return StandbyAdoption.NONE
        if (created.slot != epoch.slot) return StandbyAdoption.NONE
        if (!created.isReady()) {
            if (standby.compareAndSet(created, null)) created.close()
            return StandbyAdoption.NONE
        }
        // Claim the standby slot first: after consume() the peers are detached and must land on
        // this epoch, so a lost claim race must fall back before consuming, never after.
        if (!standby.compareAndSet(created, null)) return StandbyAdoption.NONE
        val peers = created.consume { member, detail, cause ->
            retirementTrace?.mark(RetirementTrace.Point.DEATH_DISPATCH_ENTER)
            try {
                if (live(epoch)) unavailable(epoch, Failure(Reason.BINDING_LOST, "$member: $detail", cause))
            } finally {
                retirementTrace?.mark(RetirementTrace.Point.DEATH_DISPATCH_EXIT)
            }
        }
        if (peers == null) {
            created.close()
            return StandbyAdoption.NONE
        }
        val (watchdog, broker) = peers
        try {
            val watchdogLink = deathLink(epoch, watchdog.binder, "WATCHDOG Binder died")
            link(epoch, watchdogLink)
            epoch.watchdog.set(Peer(watchdog.service, watchdogLink).also { it.ready.set(true) })
            val brokerLink = deathLink(epoch, broker.binder, "MANAGED Binder died", managed = true)
            link(epoch, brokerLink)
            epoch.managed.set(Peer(broker.service, brokerLink).also { it.ready.set(true) })
            epoch.wSeen.set(true)
            epoch.gSeen.set(true)
            epoch.wBind.begun.set(true)
            epoch.wBind.finished.set(true)
            epoch.gBind.begun.set(true)
            epoch.gBind.finished.set(true)
            epoch.connection.set(created.connection)
        } catch (error: Throwable) {
            Log.d(TAG, "epoch=${epoch.number} standby adoption failed", error)
            created.closeForFailedAdoption()
            return StandbyAdoption.NONE
        }
        Log.d(TAG, "epoch=${epoch.number} adopted standby slot=${created.slot}")
        return StandbyAdoption.ADOPTED
    }

    /** @return Whether only this exact epoch can still admit work. */
    private fun live(epoch: Epoch): Boolean = current.get() === epoch && epoch.terminal.get() == null

    /** Discards the unarmed standby pair; the live epoch keeps its own bindings. Only the coordinator calls this. */
    fun discardStandby() {
        clearStandby()
    }

    /** Runs a binding independently; finally reconciles registration that outlived early cleanup. */
    private fun bind(epoch: Epoch, member: Member, attempt: BindAttempt, action: () -> Unit) {
        worker(epoch, Reason.BINDING_FAILED, "$member bind") {
            if (!live(epoch)) return@worker
            attempt.begun.set(true)
            try {
                if (live(epoch)) action()
            } finally {
                attempt.finished.set(true)
                if (!live(epoch)) removeBinding(epoch, member, attempt)
            }
        }
    }

    /** Pins only the first actual interface and links its exact Binder before bootstrap admission. */
    private fun <T : IInterface> receive(
        epoch: Epoch, member: Member, service: T, seen: AtomicBoolean,
        target: AtomicReference<Peer<T>?>, descriptor: String,
    ) {
        if (!live(epoch)) {
            removeBinding(epoch, member, if (member == Member.WATCHDOG) epoch.wBind else epoch.gBind, force = true)
            return
        }
        if (!seen.compareAndSet(false, true)) {
            unavailable(epoch, Failure(Reason.RECONNECTED, "$member connected more than once; no auto-rebind"))
            return
        }
        worker(epoch, Reason.INVALID_PEER, "$member identity/death link") {
            if (!live(epoch)) return@worker
            val binder = requireNotNull(service.asBinder())
            val link = deathLink(epoch, binder, "$member Binder died", managed = member == Member.MANAGED)
            val peer = Peer(service, link)
            target.set(peer)
            checkRemote(binder, descriptor)
            if (!live(epoch)) return@worker
            link(epoch, link)
            if (!live(epoch)) return@worker
            peer.ready.set(true)
            bootstrap(epoch)
        }
    }

    /** Arms once after both real connections/death links; only MAIN's first renewal opens G. */
    private fun bootstrap(epoch: Epoch) {
        if (!live(epoch) || epoch.watchdog.get()?.ready?.get() != true || epoch.managed.get()?.ready?.get() != true) return
        if (!epoch.bootstrap.compareAndSet(false, true)) return
        starting(epoch, Stage.ARMING)
        worker(epoch, Reason.ARM_FAILED, "W arm") {
            if (!live(epoch)) return@worker
            val watchdog = requireNotNull(epoch.watchdog.get()).service
            val lease = watchdog.arm(requireNotNull(epoch.owner.get())) ?: error("W arm refused")
            epoch.lease.set(lease)
            if (!live(epoch)) {
                releaseLease(epoch)
                return@worker
            }
            check(lease !is Binder && lease.isBinderAlive) { "W returned a dead/local lease" }
            postActive(epoch, 0L, Runnable { renewMain(epoch) })
        }
    }

    /** One bootstrap renewal before G opens; all later H renewals consume exact root progress on MAIN. */
    private fun renewMain(epoch: Epoch, heartbeat: RootHeartbeat? = null) {
        if (!live(epoch)) return
        try {
            check(bindings.isMainThread()) { "H renewal did not originate on MAIN" }
            if (heartbeat == null && !epoch.bootstrapRenewal.compareAndSet(false, true)) return
            val watchdog = requireNotNull(epoch.watchdog.get()).service
            val lease = requireNotNull(epoch.lease.get())
            if (heartbeat != null && (!ownsAttachedRoot(epoch, heartbeat.root) ||
                    !heartbeat.consume(bindings.elapsedRealtimeNanos()))) return
            if (!live(epoch)) return
            val startedMs = SystemClock.elapsedRealtime()
            val gapMs = epoch.lastHostRenewStartMs?.let { startedMs - it }
            Log.d(TAG, "epoch=${epoch.number} H renew phase=begin elapsedMs=$startedMs gapMs=$gapMs")
            val deadline = watchdog.renew(lease)
            epoch.lastHostRenewStartMs = startedMs
            if (!live(epoch)) return
            if (deadline <= 0L) {
                unavailable(epoch, Failure(Reason.LEASE_TERMINAL, "W returned terminal effective deadline $deadline"))
                return
            }
            epoch.effectiveDeadline.set(deadline)
            Log.d(TAG, "epoch=${epoch.number} W effectiveDeadline=$deadline elapsedMs=${SystemClock.elapsedRealtime()}")
            progress(epoch)
            if (heartbeat == null) openManaged(epoch)
            postActive(epoch, GestureLeaseState.MAIN_HEARTBEAT_MS, Runnable { requestRootHeartbeat(epoch) })
        } catch (error: Throwable) {
            val cause = failure(Reason.RENEW_FAILED, "H MAIN renewal failed", error)
            if (live(epoch)) unavailable(epoch, cause) else issue(epoch, cause)
        }
    }

    /** Starts one round trip on a due MAIN tick. Only a successful renewal schedules the next tick. */
    private fun requestRootHeartbeat(epoch: Epoch) {
        if (!live(epoch)) return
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
            if (!live(epoch)) cancelQueuedRoot(epoch)
        } catch (error: Throwable) {
            val cause = failure(Reason.POST_REJECTED, "H root heartbeat dispatch failed", error)
            if (live(epoch)) unavailable(epoch, cause) else issue(epoch, cause)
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
            val cause = failure(Reason.RENEW_FAILED, "H root heartbeat acknowledgement failed", error)
            if (live(epoch)) unavailable(epoch, cause) else issue(epoch, cause)
        }
    }

    /** @return Whether [root] is still the current epoch's attached root, without Binder or native calls. */
    private fun ownsAttachedRoot(epoch: Epoch, root: HostRootLifetime): Boolean =
        live(epoch) && epoch.attached.get() && epoch.root.get() === root && root.state == HostRootLifetime.State.ATTACHED

    /** Claims a real unspent G identity, then consumes G's existing W/C1/open/pair handshake once. */
    private fun openManaged(epoch: Epoch) {
        starting(epoch, Stage.OPENING)
        worker(epoch, Reason.INVALID_MANAGED_IDENTITY, "G identity") {
            if (!live(epoch)) return@worker
            val managed = requireNotNull(epoch.managed.get())
            val broker = managed.service
            val lifetime = broker.lifetime() ?: error("G lifetime unavailable/retired")
            checkRemote(lifetime, ManagedSessionPairing.LIFETIME_DESCRIPTOR)
            val pid = broker.processId()
            val ownerPid = broker.ownerProcessId()
            check(pid > 0 && pid != bindings.hostPid && ownerPid == 0) { "G is local, invalid, or already spent (pid=$pid owner=$ownerPid)" }
            val identity = ManagedIdentity(pid, lifetime, deathLink(epoch, lifetime, "G lifetime died", managed = true))
            val retirement = epoch.managedRetirement
            if (!live(epoch) || !retirement.claim.compareAndSet(ManagedClaim.OPEN, ManagedClaim.CLAIMING)) return@worker
            retirement.retainEndpoint(managed.death.binder)
            if (!live(epoch) || !claimManaged(pid, lifetime)) {
                retirement.claim.set(ManagedClaim.UNCLAIMED)
                if (live(epoch)) unavailable(epoch, Failure(Reason.SPENT_MANAGED_IDENTITY, "G PID/lifetime was already claimed"))
                retirement.publishProof()
                unlinkManagedAfterProof(epoch)
                return@worker
            }
            epoch.identity.set(identity)
            retirement.claim.set(ManagedClaim.CLAIMED)
            if (!live(epoch)) {
                closeManaged(epoch)
                retirement.publishProof()
                unlinkManagedAfterProof(epoch)
                return@worker
            }
            link(epoch, identity.death)
            if (!live(epoch)) return@worker
            worker(epoch, Reason.OPEN_FAILED, "G openSession") openSession@ {
                if (!live(epoch)) return@openSession
                val watchdog = requireNotNull(epoch.watchdog.get()).service
                val sessionBinder = broker.openSession(lifetime, requireNotNull(epoch.owner.get()), watchdog,
                    requireNotNull(epoch.lease.get())) ?: error("G's sole S1 open unavailable")
                if (!live(epoch)) {
                    closeManaged(epoch)
                    return@openSession
                }
                check(broker.ownerProcessId() == bindings.hostPid) { "G did not pin the real H owner" }
                checkRemote(sessionBinder, WindowAddGatePolicy.DESCRIPTOR)
                val sessionDeath = deathLink(epoch, sessionBinder, "Fixed S1 died")
                epoch.sessionLink.set(sessionDeath)
                link(epoch, sessionDeath)
                if (live(epoch)) prepareRoot(epoch, sessionBinder)
            }
        }
    }

    /** Converts only the returned fixed S1 off MAIN, then constructs/starts the actual root on its looper. */
    private fun prepareRoot(epoch: Epoch, sessionBinder: IBinder) {
        worker(epoch, Reason.SESSION_UNAVAILABLE, "fixed S1 conversion") {
            if (!live(epoch)) return@worker
            val session = bindings.fixedSession(sessionBinder)
            check(session.asBinder() === sessionBinder) { "Fixed S1 Binder identity changed" }
            if (!live(epoch)) return@worker
            starting(epoch, Stage.ROOT)
            postRootActive(epoch, Runnable {
                if (!live(epoch)) return@Runnable
                try {
                    check(bindings.isRootThread()) { "Root creation requires the H root looper" }
                    check(!bindings.isMainThread()) { "Root creation must not run on H MAIN" }
                    epoch.rootFactoryEntered.set(true)
                    val root = bindings.root(session, requireNotNull(epoch.watchdog.get()).service,
                        requireNotNull(epoch.lease.get()), requireNotNull(epoch.managed.get()).service,
                        requireNotNull(epoch.identity.get()).lifetime).getOrThrow()
                    epoch.root.set(root)
                    synchronized(this) { retainedRoots.add(root) }
                    synchronized(epoch) { assignRootFact(epoch, RootFact.OBSERVED) }
                    if (epoch.terminal.get() != null) refreshTerminal(epoch)
                    if (!live(epoch)) {
                        requestRootClose(epoch)
                        return@Runnable
                    }
                    root.start().getOrThrow()
                    if (live(epoch)) {
                        epoch.attached.set(true)
                        progress(epoch)
                        cancelTimeout(epoch)
                        // A standby is bound only after the live generation is actually attached.
                        startStandby(epoch)
                        // If the first tick already came due during startup, let MAIN resume it now.
                        postActive(epoch, 0L, Runnable {
                            if (epoch.heartbeatAwaitingRoot) requestRootHeartbeat(epoch)
                        })
                    } else requestRootClose(epoch)
                } catch (error: Throwable) {
                    val cause = failure(Reason.ROOT_FAILED, "Actual H root startup failed", error)
                    if (cause.cause is HostRootLifetime.AdmissionRevoked) {
                        clearStandby()
                        terminate(epoch, Failure(Reason.STOPPED, "Protection admission revoked"))
                        requestRootClose(epoch)
                    } else if (live(epoch)) {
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
        if (!live(epoch)) return
        try {
            if (!bindings.postMain(epoch.mainToken, delayMs, Runnable { if (live(epoch)) action.run() })) {
                val cause = Failure(Reason.POST_REJECTED, "H MAIN rejected activation callback")
                if (live(epoch)) unavailable(epoch, cause) else issue(epoch, cause)
            }
            if (!live(epoch)) bindings.cancelMain(epoch.mainToken)
        } catch (error: Throwable) {
            val cause = failure(Reason.POST_REJECTED, "H MAIN enqueue/cancel failed", error)
            if (live(epoch)) unavailable(epoch, cause) else issue(epoch, cause)
        }
    }

    /** Queues owned-root close before publication or peer cleanup, once for this epoch. */
    private fun terminate(epoch: Epoch, cause: Failure) {
        if (!epoch.terminal.compareAndSet(null, cause)) return
        retirementTrace?.mark(RetirementTrace.Point.TERMINAL_CAS)
        epoch.managedRetirement.claim.compareAndSet(ManagedClaim.OPEN, ManagedClaim.UNCLAIMED)
        epoch.activation.incrementAndGet()
        // A non-stop terminal never preserves a standby: only an explicit panel close may do that,
        // and only its own close(preserveStandby = true) call runs before termination.
        if (cause.reason != Reason.STOPPED) clearStandby()
        // Owner-thread die would block W/G; queue it before any collector or IO dispatch can stall.
        enqueueOwnedRootClose(epoch)
        noteIdleRoot(epoch)
        refreshTerminal(epoch)
        if (cause.reason == Reason.STOPPED) Log.i(TAG, "epoch=${epoch.number} stopped")
        else Log.e(TAG, "epoch=${epoch.number} ${cause.reason}: ${cause.detail}", cause.cause)
        cleanup(epoch)
    }

    /** Records an unavailable primary result without changing another epoch's observations. */
    private fun unavailable(epoch: Epoch, cause: Failure) = terminate(epoch, cause)

    /** Fans out independent operations; none waits for the root looper or a different remote IPC. */
    private fun cleanup(epoch: Epoch) {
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
                Log.d(TAG, "epoch=${epoch.number} captured W endpoint already dead; release not sent")
            } else {
                try {
                    watchdog.service.release(lease)
                } catch (error: DeadObjectException) {
                    if (endpoint.isBinderAlive) throw error
                    Log.d(TAG, "epoch=${epoch.number} captured W endpoint died during release", error)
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
                Log.d(TAG, "epoch=${epoch.number} captured G endpoint already dead; close not sent")
            } else {
                try {
                    managed.service.close(identity.lifetime)
                    return@enqueueCleanup
                } catch (error: DeadObjectException) {
                    if (endpoint.isBinderAlive) throw error
                    Log.d(TAG, "epoch=${epoch.number} captured G endpoint died during close", error)
                }
            }
            epoch.managedRetirement.noteDeath()
            unlinkManagedAfterProof(epoch)
        }
    }

    /** Drops the retained exact G death link only after proof and the ordered cleanup handoff. */
    private fun unlinkManagedAfterProof(epoch: Epoch) {
        if (epoch.managedUnlinkReady.get() && epoch.managedRetirement.proven) {
            markSlotDeathProven(epoch)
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
    private fun cancelTimeout(epoch: Epoch) {
        val timer = epoch.timeout.get() ?: return
        if (epoch.timeoutCancelled.compareAndSet(false, true)) {
            enqueueCleanup(epoch, CleanupStep.TIMEOUT) { timer.cancel() }
        }
    }

    /** Registers exact death ownership, reconciling a registration that returns after cancellation. */
    private fun link(epoch: Epoch, link: DeathLink) {
        link.binder.linkToDeath(link.recipient, 0)
        link.linked.set(true)
        if (!live(epoch)) unlink(epoch, link)
        else check(link.binder.isBinderAlive) { "Binder died during link" }
    }

    /** Attempts only this link's removal; a dead kernel endpoint may already have removed it. */
    private fun unlink(epoch: Epoch, link: DeathLink) {
        if (!link.linked.compareAndSet(true, false)) return
        enqueueCleanup(epoch, CleanupStep.DEATH_LINK) {
            try {
                if (!link.binder.unlinkToDeath(link.recipient, 0)) Log.d(TAG, "Own death link already gone")
            } catch (error: NoSuchElementException) {
                Log.d(TAG, "Own death registration already removed", error)
            }
        }
    }

    /** @return A recipient fenced to this epoch, never the newest binding/connection. */
    private fun deathLink(epoch: Epoch, binder: IBinder, detail: String, managed: Boolean = false): DeathLink {
        if (!managed) return DeathLink(binder, IBinder.DeathRecipient { onPeerDeath(epoch, detail) })
        // The broker link may outlive this controller; the old StateFlow reader needs the proof, not its owner.
        val controller = WeakReference(this)
        val owner = WeakReference(epoch)
        val retirement = epoch.managedRetirement
        return DeathLink(binder, IBinder.DeathRecipient {
            retirement.noteDeath()
            val coordinator = controller.get()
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
            if (live(epoch)) unavailable(epoch, Failure(Reason.BINDING_LOST, detail))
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
            if (cancelQueuedRoot(epoch) && epoch.rootTask.compareAndSet(1, 3)) sealUnretainedRoot(epoch)
            requestRootClose(epoch)
        } finally {
            retirementTrace?.dispatchExit(CleanupStep.ROOT_REQUEST)
        }
    }

    /** Queues root creation on the root looper and drops it when this epoch is no longer current. */
    private fun postRootActive(epoch: Epoch, action: Runnable) {
        val admit = synchronized(epoch) {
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
        if (admit == 0) {
            if (epoch.terminal.get() != null) refreshTerminal(epoch)
            return
        }
        if (admit < 0) {
            val cause = Failure(Reason.POST_REJECTED, "H root task already queued")
            if (live(epoch)) unavailable(epoch, cause) else issue(epoch, cause)
            return
        }
        val stamp = epoch.activation.get()
        try {
            val accepted = bindings.postRoot(epoch.rootToken, 0L, Runnable {
                if (!epoch.rootTask.compareAndSet(1, 2)) {
                    if (epoch.rootTask.get() == 3) sealUnretainedRoot(epoch)
                    return@Runnable
                }
                try {
                    if (epoch.activation.get() != stamp || !live(epoch)) {
                        if (epoch.root.get() != null) requestRootClose(epoch)
                        return@Runnable
                    }
                    action.run()
                } finally {
                    epoch.rootTask.set(3)
                    sealUnretainedRoot(epoch)
                }
            })
            if (!accepted) {
                epoch.rootTask.set(3)
                sealUnretainedRoot(epoch)
                val cause = Failure(Reason.POST_REJECTED, "H root looper rejected activation callback")
                if (live(epoch)) unavailable(epoch, cause) else issue(epoch, cause)
            } else if (!live(epoch)) {
                if (cancelQueuedRoot(epoch) && epoch.rootTask.compareAndSet(1, 3)) sealUnretainedRoot(epoch)
            }
        } catch (error: Throwable) {
            if (cancelQueuedRoot(epoch) && epoch.rootTask.compareAndSet(1, 3)) sealUnretainedRoot(epoch)
            val cause = failure(Reason.POST_REJECTED, "H root enqueue/cancel failed", error)
            if (live(epoch)) unavailable(epoch, cause) else issue(epoch, cause)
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
            issue(epoch, failure(Reason.CLEANUP_FAILED, "Root close request failed", error))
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
            refreshTerminal(epoch)
            return
        }
        try {
            root.requestClose(Runnable {
                if (epoch.rootObserved.compareAndSet(false, true)) {
                    if (root.state == HostRootLifetime.State.CLEANUP_FAILED) {
                        issue(epoch, Failure(Reason.CLEANUP_FAILED, "Actual root cleanup incomplete", root.failure))
                    } else {
                        refreshTerminal(epoch)
                    }
                }
            })
        } catch (error: Throwable) {
            issue(epoch, failure(Reason.CLEANUP_FAILED, "Root close request failed", error))
        } finally {
            refreshTerminal(epoch)
        }
    }

    /** @return Whether the attached root accepted an owner-thread inspection. */
    internal fun inspectRoot(action: (ViewParent) -> Unit): Boolean {
        val root = current.get()?.root?.get() ?: return false
        return root.inspect(action)
    }

    /** @return Whether the attached root will run [probe] on its looper before CLOSED. */
    internal fun watchRootRetirement(probe: (ViewParent) -> Unit): Boolean {
        val root = current.get()?.root?.get() ?: return false
        root.retirementProbe = probe
        return true
    }

    /** Dispatches independent work, exposing scheduler rejection rather than leaving healthy Starting. */
    private fun worker(epoch: Epoch, reason: Reason, detail: String, action: () -> Unit) {
        try {
            if (!bindings.execute(Runnable {
                try {
                    action()
                } catch (error: Throwable) {
                    val cause = failure(reason, detail, error)
                    if (live(epoch)) unavailable(epoch, cause) else issue(epoch, cause)
                }
            })) {
                val cause = Failure(Reason.POST_REJECTED, "IO rejected $detail")
                if (live(epoch)) unavailable(epoch, cause) else issue(epoch, cause)
            }
        } catch (error: Throwable) {
            val cause = failure(Reason.POST_REJECTED, "IO dispatch failed: $detail", error)
            if (live(epoch)) unavailable(epoch, cause) else issue(epoch, cause)
        }
    }

    /** Launches one cleanup without awaiting another; counts overlapping late-bind reconciliations. */
    private fun enqueueCleanup(epoch: Epoch, step: CleanupStep, action: () -> Unit) {
        retirementTrace?.dispatchEnter(step)
        try {
            synchronized(epoch) { epoch.pending[step] = (epoch.pending[step] ?: 0) + 1 }
            refreshTerminal(epoch)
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
        if (error != null) issue(epoch, failure(Reason.CLEANUP_FAILED, "$step failed", error))
        else refreshTerminal(epoch)
    }

    /** Preserves cleanup errors separately from the terminal primary reason. */
    private fun issue(epoch: Epoch, cause: Failure) {
        Log.e(TAG, "epoch=${epoch.number} ${cause.detail}", cause.cause)
        synchronized(epoch) { epoch.issues.add(cause) }
        if (live(epoch)) unavailable(epoch, cause) else refreshTerminal(epoch)
    }

    /** Stores stage progress without performing IPC or renewal. */
    private fun starting(epoch: Epoch, stage: Stage) {
        epoch.stage.set(stage)
        progress(epoch)
    }

    /** Publishes only actual observed deadlines, not a client-side elapsed/uptime estimate. */
    private fun progress(epoch: Epoch) {
        if (!live(epoch)) return
        val deadline = epoch.effectiveDeadline.get().takeIf { it > 0L }
        val next = if (epoch.attached.get() && deadline != null) State.Attached(epoch.number, deadline)
        else State.Starting(epoch.number, epoch.stage.get(), deadline)
        publish(epoch, next)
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
    private fun noteIdleRoot(epoch: Epoch) {
        synchronized(epoch) { classifyIdleRoot(epoch) }
    }

    /** Seals a creator that has finished or cannot enter, then republishes an already terminal epoch. */
    private fun sealUnretainedRoot(epoch: Epoch) {
        noteIdleRoot(epoch)
        if (epoch.terminal.get() != null) refreshTerminal(epoch)
    }

    /** @return False when [Bindings.cancelRoot] threw; the queued callback may still run. */
    private fun cancelQueuedRoot(epoch: Epoch): Boolean = try {
        bindings.cancelRoot(epoch.rootToken)
        true
    } catch (error: Throwable) {
        issue(epoch, failure(Reason.CLEANUP_FAILED, "Root callback cancel failed", error))
        false
    }

    /** Snapshots local receipts under a short monitor; root getters perform no IPC. */
    private fun refreshTerminal(epoch: Epoch) {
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
        private const val TAG = "GestureProtection"
        private const val MAIN_HEARTBEAT_NS = GestureLeaseState.MAIN_HEARTBEAT_MS * 1_000_000L
        // Process-wide claims prevent two controllers from opening the same apparently unspent G.
        private val managedClaims = mutableListOf<Pair<Int, IBinder>>()

        /** @return Sole in-H claim of the actual G PID/token, with no Binder method under the lock. */
        private fun claimManaged(pid: Int, lifetime: IBinder): Boolean = synchronized(managedClaims) {
            if (managedClaims.any { it.first == pid || it.second === lifetime }) false
            else {
                managedClaims.add(pid to lifetime)
                true
            }
        }

        /** @return A typed failure retaining the underlying platform/reflection exception. */
        private fun failure(reason: Reason, detail: String, error: Throwable): Failure =
            Failure(reason, detail, if (error is InvocationTargetException) error.targetException ?: error else error)

        /**
         * Whether product input may resume for this observation.
         * [HostRootLifetime.State.CLOSED] is an actual lifetime close. [HostRootLifetime.State.CLEANUP_FAILED] is not.
         * Epoch 0 [Reason.NOT_STARTED] with [RootFact.NEVER_QUEUED] is the only safe not-started state.
         * Empty pending and a null [Cleanup.rootState] are not enough.
         *
         * @param state One published controller observation.
         * @return True only when no late root for this observation can still materialize or remain open.
         */
        internal fun rootInputGone(state: State): Boolean {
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
        internal fun canRebind(state: State): Boolean {
            if (!rootInputGone(state)) return false
            return when (state) {
                is State.Closed -> (state.epoch == 0L && state.reason == Reason.NOT_STARTED) ||
                    state.cleanup.managedRetirementProven
                is State.Unavailable -> state.cleanup.managedRetirementProven
                else -> false
            }
        }

        /**
         * Creates a dormant coordinator; only explicit start may bind/arm/open/add.
         *
         * @param applicationContext Own normal H application context, never an Activity wrapper.
         * @param contentFactory Plain own-WindowContext content invoked on the root looper, not MAIN.
         * It must not call Activity, UIBC, or PictureContactState. Later UI copies MotionEvent fields and posts them to MAIN.
         * @return Controller with separate real Android activation bindings and read-only observations.
         */
        fun create(applicationContext: Context, contentFactory: (Context) -> View): GestureProtectionController =
            GestureProtectionController(AndroidGestureActivationBindings(applicationContext, contentFactory = contentFactory))
    }
}
