package me.trinitrix.mirax.gesture.internal

import android.content.Context
import android.os.IBinder
import android.os.IInterface
import android.os.SystemClock
import android.util.Log
import android.view.View
import android.view.ViewParent
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReferenceArray
import kotlinx.coroutines.flow.StateFlow
import me.trinitrix.mirax.gesture.AndroidGestureActivationBindings
import me.trinitrix.mirax.gesture.BrokerSlot
import me.trinitrix.mirax.gesture.GestureLeaseState
import me.trinitrix.mirax.gesture.HostRootLifetime
import me.trinitrix.mirax.gesture.IGestureLeaseService
import me.trinitrix.mirax.gesture.IManagedSessionBroker
import me.trinitrix.mirax.gesture.internal.GestureActivationState.Epoch

internal const val GESTURE_PROTECTION_TAG = "GestureProtection"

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

    private val retirementTrace = bindings.retirementTrace
    private val instanceTag = UUID.randomUUID().toString()
    private val activationState = GestureActivationState(instanceTag, retirementTrace)
    private val prewarm = GestureStandby(bindings, activationState, instanceTag)
    private val recovery = GestureLeaseRecovery(bindings, activationState, prewarm, retirementTrace)

    /** Read-only local observations, never an Active/native-input claim. */
    val state: StateFlow<State> = activationState.state

    /** @return Whether a new explicit epoch was admitted; a live epoch is never implicitly replaced. */
    fun start(): Boolean {
        val epoch = activationState.admit() ?: return false
        activationState.progress(epoch)
        try {
            val timer = bindings.timeout(GestureLeaseState.BOOTSTRAP_MS, Runnable {
                if (!epoch.attached.get()) recovery.terminate(epoch, Failure(Reason.START_TIMEOUT, "Bootstrap exceeded the fixed lease window"))
            })
            epoch.timeout.set(timer)
            if (!activationState.live(epoch)) recovery.cancelTimeout(epoch)
        } catch (error: Throwable) {
            recovery.terminate(epoch, activationFailure(Reason.POST_REJECTED, "Startup timeout rejected", error))
        }
        recovery.worker(epoch, Reason.BINDING_FAILED, "preflight/binding setup") {
            if (!activationState.live(epoch)) return@worker
            val denied = bindings.preflight()
            if (denied != null) {
                recovery.terminate(epoch, denied)
                return@worker
            }
            if (!activationState.live(epoch)) return@worker
            epoch.owner.set(bindings.ownerDeath())
            val epochEvents = recovery.events(epoch)
            if (adoptStandby(epoch, epochEvents)) return@worker
            val connection = bindings.connection(epoch.tag, epoch.slot, epochEvents)
            epoch.connection.set(connection)
            if (!activationState.live(epoch)) {
                recovery.cleanup(epoch)
                return@worker
            }
            activationState.starting(epoch, Stage.BINDING)
            recovery.bind(epoch, Member.WATCHDOG, epoch.wBind) { connection.bindWatchdog() }
            recovery.bind(epoch, Member.MANAGED, epoch.gBind) { connection.bindManaged() }
        }
        return true
    }

    /** @return Whether this epoch took a standby, including when terminal cleanup took ownership. */
    private fun adoptStandby(epoch: Epoch, epochEvents: Events): Boolean {
        val adopted = prewarm.take(epoch.slot, epochEvents) ?: return false
        epoch.connection.set(adopted.connection)
        epoch.wBind.begun.set(true)
        epoch.wBind.finished.set(true)
        epoch.gBind.begun.set(true)
        epoch.gBind.finished.set(true)
        if (!activationState.live(epoch)) {
            recovery.cleanup(epoch)
            return true
        }
        activationState.starting(epoch, Stage.BINDING)
        adopted.watchdog?.let { epochEvents.watchdogConnected(it) }
        adopted.broker?.let { epochEvents.managedConnected(it) }
        Log.d(GESTURE_PROTECTION_TAG, "epoch=${epoch.number} adopted standby slot=${epoch.slot} " +
            "wReady=${adopted.watchdog != null} gReady=${adopted.broker != null}")
        return true
    }

    /** Terminates the current epoch before dispatch; explicit later start creates a different epoch. */
    override fun close() = close(preserveStandby = false)

    /**
     * @param preserveStandby Keep the unarmed standby pair alive for the next epoch. Only the panel
     * and confirmation-dialog paths may preserve it; every other close discards it.
     */
    fun close(preserveStandby: Boolean) {
        if (!preserveStandby) prewarm.discard()
        activationState.currentEpoch?.let { recovery.terminate(it, Failure(Reason.STOPPED, "Explicit host stop")) }
    }

    /** Discards the unarmed standby pair; the live epoch keeps its own bindings. Only the coordinator calls this. */
    fun discardStandby() = prewarm.discard()

    /** @return Whether the attached root accepted an owner-thread inspection. */
    internal fun inspectRoot(action: (ViewParent) -> Unit): Boolean {
        val root = activationState.currentEpoch?.root?.get() ?: return false
        return root.inspect(action)
    }

    /** @return Whether the attached root will run [probe] on its looper before CLOSED. */
    internal fun watchRootRetirement(probe: (ViewParent) -> Unit): Boolean {
        val root = activationState.currentEpoch?.root?.get() ?: return false
        root.retirementProbe = probe
        return true
    }

    companion object {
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
