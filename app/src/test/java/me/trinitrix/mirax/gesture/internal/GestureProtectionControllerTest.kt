package me.trinitrix.mirax.gesture.internal

import android.os.DeadObjectException
import android.os.IBinder
import android.os.IInterface
import android.view.IWindow
import android.view.IWindowSession
import android.view.InputChannel
import com.google.common.truth.Truth.assertThat
import com.google.common.truth.Truth.assertWithMessage
import java.lang.reflect.InvocationHandler
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Proxy
import java.util.concurrent.CancellationException
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import me.trinitrix.mirax.gesture.AndroidGestureActivationBindings
import me.trinitrix.mirax.gesture.BrokerSlot
import me.trinitrix.mirax.gesture.GestureLeaseState
import me.trinitrix.mirax.gesture.GesturePlatformContract
import me.trinitrix.mirax.gesture.HostRootLifetime
import me.trinitrix.mirax.gesture.IGestureLeaseService
import me.trinitrix.mirax.gesture.IManagedSessionBroker
import me.trinitrix.mirax.gesture.IWindowRoute
import me.trinitrix.mirax.gesture.ManagedSessionPairing
import me.trinitrix.mirax.gesture.ManagedWindowControlOwnership
import me.trinitrix.mirax.gesture.PerRootSessionFacade
import me.trinitrix.mirax.gesture.PictureGestureProtection.ControlReleaseOutcome
import me.trinitrix.mirax.gesture.WindowAddGatePolicy
import me.trinitrix.mirax.gesture.internal.GestureProtectionController.Cancellation
import me.trinitrix.mirax.gesture.internal.GestureProtectionController.Events
import me.trinitrix.mirax.gesture.internal.GestureProtectionController.Failure
import me.trinitrix.mirax.gesture.internal.GestureProtectionController.MainToken
import me.trinitrix.mirax.gesture.internal.GestureProtectionController.Member
import me.trinitrix.mirax.gesture.internal.GestureProtectionController.Reason
import me.trinitrix.mirax.gesture.internal.GestureProtectionController.RetirementTrace
import me.trinitrix.mirax.gesture.internal.GestureProtectionController.RetirementTrace.Point
import me.trinitrix.mirax.gesture.internal.GestureProtectionController.RootFact
import me.trinitrix.mirax.gesture.internal.GestureProtectionController.RootToken
import me.trinitrix.mirax.gesture.internal.GestureProtectionController.State
import me.trinitrix.mirax.gesture.probeDirectMode
import me.trinitrix.mirax.gesture.probeObservedMode
import me.trinitrix.mirax.gesture.probeVanillaMixedDeclarations
import org.junit.Assert.assertThrows
import org.junit.Test

/** Actual controller/protocol/facade/root sequencing; no AMS, Shizuku, Binder or native timing proof. */
class GestureProtectionControllerTest {
    private enum class Lane { CALLER, IO, MAIN, TIMER, ROOT }

    /** Typed local Binder double, including real consumed death-recipient registrations. */
    private class Endpoint(var descriptor: String) {
        var alive = true
        var onLink: (() -> Unit)? = null
        val recipients = mutableListOf<IBinder.DeathRecipient>()
        val binder = Proxy.newProxyInstance(IBinder::class.java.classLoader, arrayOf(IBinder::class.java),
            InvocationHandler { proxy, method, arguments ->
                when (method.name) {
                    "getInterfaceDescriptor" -> descriptor
                    "isBinderAlive", "pingBinder" -> alive
                    "linkToDeath" -> {
                        onLink?.invoke()
                        recipients.add(arguments?.get(0) as IBinder.DeathRecipient)
                        null
                    }
                    "unlinkToDeath" -> recipients.remove(arguments?.get(0) as IBinder.DeathRecipient)
                    "equals" -> proxy === arguments?.get(0)
                    "hashCode" -> System.identityHashCode(proxy)
                    "toString" -> "endpoint:$descriptor"
                    else -> null
                }
            }) as IBinder

        /** Delivers only already registered recipients, without a fabricated controller transition. */
        fun die() {
            alive = false
            recipients.toList().forEach { it.binderDied() }
        }
    }

    private data class MainTask(val due: Long, val token: MainToken, val action: Runnable)
    private data class RootTask(val due: Long, val token: RootToken, val action: Runnable)

    /** Virtual scheduled registration, not a second activation state machine. */
    private class Timer(val due: Long, val action: Runnable) : Cancellation {
        var cancelled = false
        override fun cancel() { cancelled = true }
    }

    /** The production boundary only; real controller, protocol proxies and HostRootLifetime run above it. */
    private class FakeBindings(override val retirementTrace: RetirementTrace? = null) : GestureProtectionController.Bindings {
        override val hostPid = 123
        var lane = Lane.CALLER
        var now = 0L
        var elapsedNanosOverride: Long? = null
        private var dispatchNanos = 0L
        val workers = ArrayDeque<Runnable>()
        val main = mutableListOf<MainTask>()
        val rootTasks = mutableListOf<RootTask>()
        var pauseRoot = false
        var pauseMain = false
        var ownerStarted = false
        val timers = mutableListOf<Timer>()
        val connections = mutableListOf<FakeConnection>()
        val log = mutableListOf<String>()
        var sdkInt = 34
        var identity: Failure? = null
        var grant: Failure? = null
        var grantError: Exception? = null
        var contractCheck: (() -> Boolean?)? = { probeDirectMode() }
        var selectedMode: Boolean? = null
        var contractProbes = 0
        var rejectNextIO = false
        // Passes one execute, then rejects the following one; arms standby-task rejection past cancelTimeout.
        var passOneThenRejectNext = false
        var rejectMain = false
        var rejectTimeout = false
        var conversionFailure = false
        var rootFactoryFailure = false
        var rejectRootPost = false
        var inlineNextRootPost = false
        var holdNewRootPosts = false
        val heldRootPosts = mutableListOf<RootTask>()
        var failCancelRoot = false
        var onRootFactory: (() -> Unit)? = null
        var onConnection: ((FakeConnection) -> Unit)? = null
        var rootCreations = 0
        val ownerTokens = mutableListOf<IBinder>()
        override var standbySupported = false

        override fun preflight(): Failure? = AndroidGestureActivationBindings.preflightDecision(
            sdkInt = sdkInt,
            checkIdentity = { identity },
            probeContract = {
                contractProbes++
                selectedMode = contractCheck?.invoke()
                null
            },
            checkShizuku = { grantError?.let { throw it } ?: grant },
        )
        override fun ownerDeath(): IBinder = Endpoint("H-owner").binder.also { ownerTokens.add(it) }
        override fun connection(tag: String, slot: BrokerSlot, events: Events): GestureProtectionController.Connection =
            FakeConnection(this, tag, slot, events, connections.size).also {
                connections.add(it)
                onConnection?.invoke(it)
            }
        override fun execute(action: Runnable): Boolean {
            if (rejectNextIO) {
                rejectNextIO = false
                return false
            }
            if (passOneThenRejectNext) {
                passOneThenRejectNext = false
                workers.addLast(action)
                rejectNextIO = true
                return true
            }
            workers.addLast(action)
            return true
        }
        override fun timeout(delayMs: Long, action: Runnable): Cancellation {
            check(delayMs == GestureLeaseState.BOOTSTRAP_MS)
            check(!rejectTimeout) { "timer rejected" }
            return Timer(now + delayMs, action).also { timers.add(it) }
        }
        override fun isMainThread(): Boolean = lane == Lane.MAIN
        override fun elapsedRealtimeNanos(): Long = elapsedNanosOverride ?: maxOf(now * 1_000_000L, dispatchNanos)
        override fun postMain(token: MainToken, delayMs: Long, action: Runnable): Boolean {
            if (rejectMain) return false
            main.add(MainTask(now + delayMs, token, action))
            return true
        }
        override fun cancelMain(token: MainToken) { main.removeAll { it.token === token } }
        override fun isRootThread(): Boolean = lane == Lane.ROOT
        override fun postRoot(token: RootToken, delayMs: Long, action: Runnable): Boolean {
            if (rejectRootPost) return false
            ownerStarted = true
            val task = RootTask(now + delayMs, token, action)
            if (inlineNextRootPost) {
                inlineNextRootPost = false
                runLane(Lane.ROOT, task.action)
                return true
            }
            if (holdNewRootPosts) {
                heldRootPosts.add(task)
            } else {
                rootTasks.add(task)
            }
            return true
        }
        override fun cancelRoot(token: RootToken) {
            if (failCancelRoot) throw IllegalStateException("cancel unavailable")
            if (!ownerStarted) return
            rootTasks.removeAll { it.token === token }
            heldRootPosts.removeAll { it.token === token }
        }
        override fun fixedSession(binder: IBinder): IInterface {
            check(!conversionFailure) { "fixed interface unavailable" }
            return connections.single { it.sessionEndpoint.binder === binder }.fixed
        }
        override fun root(session: IInterface, watchdog: IGestureLeaseService, lease: IBinder,
            broker: IManagedSessionBroker, lifetime: IBinder): Result<HostRootLifetime> = runCatching {
            check(isRootThread()) { "root factory off root looper" }
            check(!isMainThread())
            check(!rootFactoryFailure) { "root factory unavailable" }
            val connection = connections.single { it.watchdog === watchdog && it.broker === broker }
            assertThat(lease).isSameInstanceAs(connection.lease.binder)
            assertThat(lifetime).isSameInstanceAs(connection.lifetime.binder)
            assertThat(session).isSameInstanceAs(connection.fixed)
            rootCreations++
            log += "${connection.index}:rootFactory"
            onRootFactory?.invoke()
            HostRootLifetime(GesturePlatformContract.resolveSession(), session, watchdog, lease, broker, lifetime,
                connection.nativeRoot, retirementTrace)
                .also { connection.root = it }
        }

        /** Runs queued IO tasks, allowing deterministic reentrant progress during a pending fake IPC. */
        fun drainWorkers() {
            var count = 0
            while (workers.isNotEmpty()) {
                check(count++ < 500) { "Unexpected worker loop" }
                runLane(Lane.IO, workers.removeFirst())
            }
        }

        /** Runs only currently due MAIN callbacks, never IO progress disguised as a heartbeat. */
        fun mainReady() {
            if (pauseMain) return
            var count = 0
            while (true) {
                val task = main.filter { it.due <= now }.minByOrNull { it.due } ?: return
                check(count++ < 500) { "Unexpected main loop" }
                main.remove(task)
                runLane(Lane.MAIN, task.action)
            }
        }

        /** Runs the root looper without taking a due MAIN heartbeat. */
        fun drainRoot() {
            if (pauseRoot) return
            var count = 0
            while (true) {
                var chosen = -1
                var due = Long.MAX_VALUE
                rootTasks.forEachIndexed { index, task ->
                    if (task.due <= now && (chosen < 0 || task.due < due)) {
                        chosen = index
                        due = task.due
                    }
                }
                if (chosen < 0) return
                check(count++ < 500) { "Unexpected root loop" }
                runLane(Lane.ROOT, rootTasks.removeAt(chosen).action)
            }
        }

        /** Advances virtual timer/MAIN/root scheduling without sleeping or spawning threads. */
        fun advance(durationMs: Long, runMain: Boolean = true) {
            val target = now + durationMs
            while (true) {
                val timer = timers.filter { !it.cancelled }.minByOrNull { it.due }
                val nextMain = if (runMain && !pauseMain) main.minOfOrNull { it.due } else null
                val nextRoot = if (!pauseRoot) rootTasks.minOfOrNull { it.due } else null
                val due = listOfNotNull(timer?.due, nextMain, nextRoot).minOrNull() ?: break
                if (due > target) break
                now = due.coerceAtLeast(now)
                when {
                    timer != null && timer.due == due -> {
                        timers.remove(timer)
                        runLane(Lane.TIMER, timer.action)
                    }
                    nextMain == due -> mainReady()
                    else -> drainRoot()
                }
            }
            now = target
        }

        /** Preserves the caller lane across nested fake IPC work. */
        private fun runLane(next: Lane, action: Runnable) {
            val previous = lane
            // Dispatches at the same virtual millisecond still have a strict monotonic order.
            dispatchNanos = maxOf(now * 1_000_000L, dispatchNanos + 1L)
            lane = next
            try { action.run() } finally { lane = previous }
        }
    }

    /** Real generated protocol interfaces with exact observed identities; no actual G process emulation. */
    private class FakeConnection(val bindings: FakeBindings, val tag: String, val slot: BrokerSlot, val events: Events, val index: Int) :
        GestureProtectionController.Connection {
        val wEndpoint = Endpoint(IGestureLeaseService.DESCRIPTOR)
        var watchdogBinder = wEndpoint.binder
        var watchdogBinderCalls = 0
        val gEndpoint = Endpoint(IManagedSessionBroker.DESCRIPTOR)
        var lifetime = Endpoint(ManagedSessionPairing.LIFETIME_DESCRIPTOR)
        val lease = Endpoint("opaque-lease")
        val sessionEndpoint = Endpoint(WindowAddGatePolicy.DESCRIPTOR)
        val relayEndpoint = Endpoint("android.view.IWindow")
        val gateEndpoint = Endpoint(WindowAddGatePolicy.DESCRIPTOR)
        val clientEndpoint = Endpoint("android.view.IWindow")
        val contextEndpoint = Endpoint("own-context-token")
        val windowEndpoint = Endpoint("own-window-token")
        val routeEndpoint = Endpoint("route")
        val client = window(clientEndpoint.binder)
        val relay = window(relayEndpoint.binder)
        var pid = nextPid.incrementAndGet()
        var ownerPid = 0
        var armCalls = 0
        val renewTimes = mutableListOf<Long>()
        val renewCalls: Int get() = renewTimes.size
        var openCalls = 0
        var releaseCalls = 0
        var closeCalls = 0
        var removeCalls = 0
        var unbindCalls = 0
        var listenerRemovals = 0
        var adds = 0
        var removes = 0
        var lastDeadline = -1L
        var armAvailable = true
        var lifetimeAvailable = true
        var openAvailable = true
        var pinOwnerDuringOpen = true
        var terminalDeadline = false
        var armFailure = false
        var renewFailure = false
        var openFailure = false
        var bindWFailure = false
        var bindGFailure = false
        var releaseFailure = false
        var closeFailure = false
        var requireRegisteredOnRemove = false
        var wRegistered = false
        var gRegistered = false
        var deferWatchdogConnect = false
        var deferManagedConnect = false
        var onBindW: (() -> Unit)? = null
        var onBindG: (() -> Unit)? = null
        var onArm: (() -> Unit)? = null
        var onRenew: (() -> Long)? = null
        var onOwnerProcessId: (() -> Unit)? = null
        var onOpen: (() -> Unit)? = null
        var onRelease: (() -> Unit)? = null
        var onClose: (() -> Unit)? = null
        var ownerSeen: IBinder? = null
        var root: HostRootLifetime? = null
        val nativeRoot = NativeRoot(this)
        val ownership = ManagedWindowControlOwnership<IBinder>()
        var ownedReleases = 0

        val watchdog = Proxy.newProxyInstance(IGestureLeaseService::class.java.classLoader,
            arrayOf(IGestureLeaseService::class.java), InvocationHandler { _, method, arguments ->
                when (method.name) {
                    "asBinder" -> {
                        watchdogBinderCalls++
                        watchdogBinder
                    }
                    "arm" -> {
                        armCalls++
                        bindings.log += "$index:arm"
                        ownerSeen = arguments?.get(0) as IBinder
                        onArm?.invoke()
                        check(!armFailure) { "arm IPC failed" }
                        if (armAvailable) lease.binder else null
                    }
                    "renew" -> {
                        check(bindings.isMainThread()) { "Non-MAIN attempted H renewal" }
                        assertThat(arguments?.get(0)).isSameInstanceAs(lease.binder)
                        renewTimes.add(bindings.now)
                        bindings.log += "$index:renew"
                        check(!renewFailure) { "renew IPC failed" }
                        lastDeadline = if (terminalDeadline) -1L else onRenew?.invoke() ?: (10_000_000L + bindings.now + 1_701L)
                        lastDeadline
                    }
                    "release" -> {
                        assertThat(arguments?.get(0)).isSameInstanceAs(lease.binder)
                        releaseCalls++
                        bindings.log += "$index:releaseEnter"
                        onRelease?.invoke()
                        check(!releaseFailure) { "release failed" }
                        bindings.log += "$index:releaseReturn"
                        -1L
                    }
                    "registerWindowRoute" -> {
                        bindings.log += "$index:register"
                        assertThat(arguments?.get(0)).isSameInstanceAs(lease.binder)
                        assertThat(arguments?.get(1)).isSameInstanceAs(clientEndpoint.binder)
                        assertThat(arguments?.get(2)).isSameInstanceAs(windowEndpoint.binder)
                        assertThat(arguments?.get(3)).isSameInstanceAs(contextEndpoint.binder)
                        route
                    }
                    else -> error("Unexpected H W call: ${method.name}")
                }
            }) as IGestureLeaseService

        val broker = Proxy.newProxyInstance(IManagedSessionBroker::class.java.classLoader,
            arrayOf(IManagedSessionBroker::class.java), InvocationHandler { _, method, arguments ->
                when (method.name) {
                    "asBinder" -> gEndpoint.binder
                    "lifetime" -> if (lifetimeAvailable) lifetime.binder else null
                    "processId" -> pid
                    "ownerProcessId" -> {
                        onOwnerProcessId?.invoke()
                        ownerPid
                    }
                    "openSession" -> {
                        openCalls++
                        bindings.log += "$index:open"
                        assertThat(arguments?.get(0)).isSameInstanceAs(lifetime.binder)
                        assertThat(arguments?.get(1)).isSameInstanceAs(ownerSeen)
                        assertThat(arguments?.get(2)).isSameInstanceAs(watchdog)
                        assertThat(arguments?.get(3)).isSameInstanceAs(lease.binder)
                        check(ownerPid == 0)
                        if (pinOwnerDuringOpen) ownerPid = bindings.hostPid
                        onOpen?.invoke()
                        check(!openFailure) { "open IPC failed" }
                        if (openAvailable) sessionEndpoint.binder else null
                    }
                    "prepareWindowRoute" -> {
                        assertThat(arguments?.get(0)).isSameInstanceAs(lifetime.binder)
                        assertThat(arguments?.get(1)).isSameInstanceAs(relayEndpoint.binder)
                        // Real selection governs readiness; missing selection is not ready for ADD.
                        val observed = bindings.selectedMode ?: return@InvocationHandler false
                        // Observed mode owns one local copy; direct mode has no local copy to pin.
                        if (observed) check(ownership.pin(relayEndpoint.binder)) {
                            "Observed mode must pin its local copy before READY"
                        }
                        bindings.log += "$index:READY"
                        true
                    }
                    "close" -> {
                        assertThat(arguments?.get(0)).isSameInstanceAs(lifetime.binder)
                        closeCalls++
                        bindings.log += "$index:Gclose"
                        // Only the exact pinned local copy releases; foreign/double release never runs.
                        val observed = bindings.selectedMode
                        if (observed == true) {
                            check(ownership.releaseAfterDispatch(relayEndpoint.binder) { ownedReleases++ }) {
                                "Observed mode must release exactly its pinned local copy"
                            }
                            check(!ownership.releaseAfterDispatch(gEndpoint.binder) { ownedReleases++ }) {
                                "Foreign release must not run"
                            }
                        } else {
                            check(!ownership.releaseAfterDispatch(relayEndpoint.binder) { ownedReleases++ }) {
                                "Direct or missing mode has no local copy to release"
                            }
                        }
                        ownership.close()
                        onClose?.invoke()
                        check(!closeFailure) { "G close failed" }
                        null
                    }
                    else -> error("Unexpected broker call: ${method.name}")
                }
            }) as IManagedSessionBroker

        val route = Proxy.newProxyInstance(IWindowRoute::class.java.classLoader, arrayOf(IWindowRoute::class.java),
            InvocationHandler { _, method, _ ->
                when (method.name) {
                    "asBinder" -> routeEndpoint.binder
                    "getCanonicalWindow" -> relayEndpoint.binder
                    "getAddGate" -> gateEndpoint.binder
                    else -> error("Unexpected route call")
                }
            }) as IWindowRoute

        val fixed = Proxy.newProxyInstance(IWindowSession::class.java.classLoader, arrayOf(IWindowSession::class.java),
            InvocationHandler { _, method, arguments ->
                when (method.name) {
                    "asBinder" -> sessionEndpoint.binder
                    "remove" -> {
                        assertThat(arguments?.get(0)).isSameInstanceAs(relayEndpoint.binder)
                        checkNotNull(bindings.selectedMode) { "No selected mode for remove" }
                        bindings.log += "$index:removeRoot"
                        removes++
                        null
                    }
                    else -> error("Unexpected fixed S1 call: ${method.name}")
                }
            }) as IWindowSession
        val gate = Proxy.newProxyInstance(IWindowSession::class.java.classLoader, arrayOf(IWindowSession::class.java),
            InvocationHandler { _, method, arguments ->
                when (method.name) {
                    "asBinder" -> gateEndpoint.binder
                    "addToDisplayAsUser" -> {
                        assertThat(arguments?.get(0)).isSameInstanceAs(relay)
                        // Missing selection is never scored as an ADD attempt.
                        checkNotNull(bindings.selectedMode) { "No selected mode for ADD" }
                        adds++
                        bindings.log += "$index:add"
                        27
                    }
                    else -> error("Unexpected gate call: ${method.name}")
                }
            }) as IWindowSession

        override fun bindWatchdog() {
            bindings.log += "$index:bindW"
            check(!bindWFailure) { "W bind failed" }
            onBindW?.invoke()
            wRegistered = true
            bindings.log += "$index:registeredW"
            if (!deferWatchdogConnect) events.watchdogConnected(watchdog)
        }
        override fun bindManaged() {
            bindings.log += "$index:bindG"
            check(!bindGFailure) { "G bind refused" }
            onBindG?.invoke()
            gRegistered = true
            bindings.log += "$index:registeredG"
            if (!deferManagedConnect) events.managedConnected(broker)
        }
        override fun removeWatchdog() {
            removeCalls++
            bindings.log += "$index:removeW"
            check(!requireRegisteredOnRemove || wRegistered) { "W registration not present yet" }
            wRegistered = false
        }
        override fun unbindManaged() {
            unbindCalls++
            bindings.log += "$index:unbindG"
            check(!requireRegisteredOnRemove || gRegistered) { "G registration not present yet" }
            gRegistered = false
        }
        override fun stopWatchingManager() { listenerRemovals++ }
    }

    /** Root-looper double for HostRootLifetime. Close is not a MAIN heartbeat. */
    private class NativeRoot(private val connection: FakeConnection) : HostRootLifetime.Boundary {
        override var hasContext = false
        override var hasRoot = false
        override val clientWindow: IInterface get() = connection.client
        override val windowToken: IBinder get() = connection.windowEndpoint.binder
        override val contextToken: IBinder get() = connection.contextEndpoint.binder
        private val token = RootToken()
        var onDie: (() -> Unit)? = null
        private var prepared: IWindowSession? = null
        private var attached = false
        private var detached = false
        var dieCalls = 0
        var releases = 0
        var deferDie = false
        var rejectPost = false
        var failPrepare = false
        var failDie = false
        var onPrepare: (() -> Unit)? = null

        override fun isOwnerThread(): Boolean = connection.bindings.isRootThread()
        override fun post(action: Runnable): Boolean =
            !rejectPost && connection.bindings.postRoot(token, 0L, action)
        override fun prepare(session: IInterface) {
            check(isOwnerThread())
            hasContext = true
            hasRoot = true
            prepared = session as IWindowSession
            connection.bindings.log += "${connection.index}:rootPrepare"
            onPrepare?.invoke()
            check(!failPrepare) { "native preparation unavailable" }
        }
        override fun windowFromBinder(binder: IBinder): IInterface {
            assertThat(binder).isSameInstanceAs(connection.relayEndpoint.binder)
            return connection.relay
        }
        override fun sessionFromBinder(binder: IBinder): IInterface {
            assertThat(binder).isSameInstanceAs(connection.gateEndpoint.binder)
            return connection.gate
        }
        override fun attach() {
            check(isOwnerThread())
            check(requireNotNull(prepared).addToDisplayAsUser(connection.client, null,
                0, 0, 0, -9, InputChannel(), null, null, null, floatArrayOf(1f)) == 27)
            attached = true
        }
        override fun die(): Boolean {
            check(isOwnerThread())
            onDie?.invoke()
            dieCalls++
            check(!failDie) { "die failed before detach" }
            if (deferDie) {
                post(Runnable { detach() })
                return true
            }
            detach()
            return false
        }
        private fun detach() {
            if (attached) requireNotNull(prepared).remove(connection.clientEndpoint.binder)
            detached = true
        }
        override fun isRootDetached(): Boolean = detached
        override fun releaseContext() {
            check(isOwnerThread() && detached)
            releases++
        }
    }

    /** Drives the actual coordinator, never a separately implemented lifecycle policy. */
    private class Fixture(retirementTrace: RetirementTrace? = null) {
        val bindings = FakeBindings(retirementTrace)
        val controller = GestureProtectionController(bindings)

        /** Drains finite immediate tasks without advancing MAIN's heartbeat clock. */
        fun pump() {
            repeat(10) {
                bindings.drainWorkers()
                bindings.drainRoot()
                bindings.mainReady()
            }
        }

        /** @return The connected exact activation after real root/facade sequencing completed. */
        fun attached(): FakeConnection {
            assertThat(controller.start()).isTrue()
            pump()
            assertThat(controller.state.value).isInstanceOf(State.Attached::class.java)
            return bindings.connections.last()
        }

        /** Stops an epoch and observes its actual cooperative root after one virtual observation tick. */
        fun closeAndObserve() {
            controller.close()
            pump()
            bindings.advance(GestureLeaseState.MAIN_HEARTBEAT_MS)
            pump()
        }
    }

    @Test
    fun brokerSlotAlternatesAcrossEpochsAndEachRetirementTerminates() {
        val fixture = Fixture()
        val slots = mutableListOf<BrokerSlot>()
        repeat(3) {
            val connection = fixture.attached()
            slots.add(connection.slot)
            fixture.closeAndObserve()
            assertThat(connection.closeCalls).isEqualTo(1)
        }
        assertThat(slots).containsExactly(BrokerSlot.A, BrokerSlot.B, BrokerSlot.A).inOrder()
    }

    @Test
    fun attachedEpochBindsExactlyOneUnarmedStandbyForTheOppositeSlot() {
        val fixture = Fixture()
        fixture.bindings.standbySupported = true
        fixture.attached()
        fixture.pump()
        assertThat(fixture.bindings.connections).hasSize(2)
        val live = fixture.bindings.connections.single { it.armCalls == 1 }
        val standby = fixture.bindings.connections.single { it.armCalls == 0 }
        assertThat(standby.slot).isEqualTo(live.slot.opposite())
        assertThat(standby.tag).contains("standby")
        // Unarmed means zero arming, renewal, session open, pairing, or window work on the standby.
        assertThat(standby.renewTimes).isEmpty()
        assertThat(standby.openCalls).isEqualTo(0)
        assertThat(standby.ownerSeen).isNull()
        assertThat(standby.adds).isEqualTo(0)
        assertThat(standby.root).isNull()
        assertThat(standby.wRegistered && standby.gRegistered).isTrue()
        assertThat(fixture.bindings.log.filter { it.startsWith(standby.index.toString() + ":") })
            .containsExactly("${standby.index}:bindW", "${standby.index}:registeredW",
                "${standby.index}:bindG", "${standby.index}:registeredG").inOrder()
        fixture.closeAndObserve()
    }

    @Test
    fun collapseAdoptsTheReadyStandbyWithoutAnyNewBinding() {
        val fixture = Fixture()
        fixture.bindings.standbySupported = true
        fixture.attached()
        fixture.pump()
        val first = fixture.bindings.connections.single { it.armCalls == 1 }
        val standby = fixture.bindings.connections.single { it.armCalls == 0 }
        val firstEpoch = (fixture.controller.state.value as State.Attached).epoch

        // Panel expansion releases the live epoch but keeps the unarmed standby pair.
        fixture.controller.close(preserveStandby = true)
        fixture.pump()
        first.gEndpoint.die()
        fixture.pump()

        assertThat(fixture.controller.start()).isTrue()
        fixture.pump()
        val adopted = fixture.controller.state.value
        assertThat(adopted).isInstanceOf(State.Attached::class.java)
        assertThat(adopted.epoch).isGreaterThan(firstEpoch)
        // No third connection: the new generation reused the standby bindings.
        assertThat(fixture.bindings.connections).hasSize(3)
        assertThat(standby.armCalls).isEqualTo(1)
        assertThat(standby.openCalls).isEqualTo(1)
        assertThat(first.armCalls).isEqualTo(1)
        assertThat(first.releaseCalls).isEqualTo(1)
        // The adopted generation prewarmed exactly one new standby for the freed slot.
        val next = fixture.bindings.connections.single { it.armCalls == 0 && it.openCalls == 0 }
        assertThat(next.slot).isEqualTo(first.slot)
        assertThat(next.renewTimes).isEmpty()
        fixture.closeAndObserve()
    }

    @Test
    fun repeatedCollapseCyclesAlternateSlotsAndKeepPrewarmingOneStandby() {
        val fixture = Fixture()
        fixture.bindings.standbySupported = true
        val epochs = mutableListOf<Long>()
        val armedStandbys = mutableListOf<Int>()
        repeat(3) { round ->
            val ready = fixture.bindings.connections.filter { it.armCalls == 0 && it.openCalls == 0 }
            val live = if (round == 0) fixture.attached() else {
                assertThat(fixture.controller.start()).isTrue()
                fixture.pump()
                ready.single()
            }
            fixture.pump()
            epochs.add((fixture.controller.state.value as State.Attached).epoch)
            assertThat(fixture.bindings.connections.count { it.armCalls == 0 && it.openCalls == 0 }).isAtMost(1)
            armedStandbys.add(fixture.bindings.connections.count { it.armCalls == 1 })
            fixture.controller.close(preserveStandby = true)
            fixture.pump()
            live.gEndpoint.die()
            fixture.pump()
        }
        assertThat(epochs).containsExactly(1L, 2L, 3L).inOrder()
        assertThat(armedStandbys).containsExactly(1, 2, 3).inOrder()
    }

    @Test
    fun normalCloseTerminatesTheIdleStandbyPairWithoutTouchingTheLiveEpoch() {
        val fixture = Fixture()
        fixture.bindings.standbySupported = true
        fixture.attached()
        fixture.pump()
        val live = fixture.bindings.connections.single { it.armCalls == 1 }
        val standby = fixture.bindings.connections.single { it.armCalls == 0 }
        fixture.controller.close()
        fixture.pump()
        assertThat(standby.removeCalls).isEqualTo(1)
        assertThat(standby.unbindCalls).isEqualTo(1)
        assertThat(standby.listenerRemovals).isEqualTo(1)
        assertThat(standby.wEndpoint.recipients).isEmpty()
        assertThat(standby.gEndpoint.recipients).isEmpty()
        assertThat(live.releaseCalls).isEqualTo(1)
        assertThat(live.closeCalls).isEqualTo(1)
    }

    @Test
    fun idleStandbyLossWhileAnotherEpochAttachedIsSilentlyDiscarded() {
        // #52 AC2: a standby lost while its generation is already attached is silently discarded
        // through its own events; the live epoch is never notified from the standby path.
        val fixture = Fixture()
        fixture.bindings.standbySupported = true
        fixture.attached()
        fixture.pump()
        val live = fixture.bindings.connections.single { it.armCalls == 1 }
        val standby = fixture.bindings.connections.single { it.armCalls == 0 }
        standby.events.lost(Member.MANAGED, "idle standby connection dropped")
        fixture.pump()
        assertThat(fixture.controller.state.value).isInstanceOf(State.Attached::class.java)
        assertThat(standby.removeCalls).isEqualTo(1)
        assertThat(standby.unbindCalls).isEqualTo(1)
        assertThat(standby.listenerRemovals).isEqualTo(1)
        assertThat(live.armCalls).isEqualTo(1)
        assertThat(live.openCalls).isEqualTo(1)
        // The live generation re-arms exactly one replacement standby on its next attach cycle.
        fixture.controller.close(preserveStandby = true)
        fixture.pump()
        live.gEndpoint.die()
        fixture.pump()
        assertThat(fixture.controller.start()).isTrue()
        fixture.pump()
        assertThat(fixture.controller.state.value).isInstanceOf(State.Attached::class.java)
        fixture.closeAndObserve()
    }

    @Test
    fun standbyDeathWhileIdleNeverDisturbsTheLiveAttachedEpoch() {
        // #52 AC2: an idle standby that dies is silently discarded; Active is untouched.
        val fixture = Fixture()
        fixture.bindings.standbySupported = true
        fixture.attached()
        fixture.pump()
        val live = fixture.bindings.connections.single { it.armCalls == 1 }
        val standby = fixture.bindings.connections.single { it.armCalls == 0 }
        standby.gEndpoint.die()
        fixture.pump()
        assertThat(fixture.controller.state.value).isInstanceOf(State.Attached::class.java)
        assertThat(standby.removeCalls).isEqualTo(1)
        assertThat(standby.unbindCalls).isEqualTo(1)
        assertThat(live.armCalls).isEqualTo(1)
        assertThat(live.openCalls).isEqualTo(1)
        fixture.closeAndObserve()
    }

    @Test
    fun standbyWatchdogLossAndBindFailureAreSilentlyDiscardedWithColdRecovery() {
        // #52 AC2 remainder: W-side loss and standby bind failure discard the standby without
        // touching the live epoch; the next collapse recovers through the cold path.
        for (poison in listOf("watchdog-lost", "watchdog-died", "bind-failed")) {
            val fixture = Fixture()
            fixture.bindings.standbySupported = true
            if (poison == "bind-failed") {
                fixture.bindings.onConnection = { connection ->
                    if (connection.tag.contains("standby")) connection.bindWFailure = true
                }
            }
            fixture.attached()
            fixture.pump()
            val live = fixture.bindings.connections.single { it.armCalls == 1 }
            val standby = fixture.bindings.connections.single { it.armCalls == 0 }
            when (poison) {
                "watchdog-lost" -> standby.events.lost(Member.WATCHDOG, "idle standby watchdog dropped")
                "watchdog-died" -> standby.wEndpoint.die()
                // bind-failed: the standby bind already threw during attach; nothing more to poison.
                else -> Unit
            }
            fixture.pump()
            assertThat(fixture.controller.state.value).isInstanceOf(State.Attached::class.java)
            if (poison == "bind-failed") {
                assertThat(standby.listenerRemovals).isEqualTo(1)
            } else {
                assertThat(standby.removeCalls + standby.unbindCalls).isAtLeast(1)
            }
            assertThat(live.openCalls).isEqualTo(1)
            // Next collapse recovers: the poisoned standby is gone, so a cold bind runs.
            fixture.controller.close(preserveStandby = true)
            fixture.pump()
            live.gEndpoint.die()
            fixture.pump()
            val before = fixture.bindings.connections.size
            assertThat(fixture.controller.start()).isTrue()
            fixture.pump()
            assertThat(fixture.controller.state.value).isInstanceOf(State.Attached::class.java)
            // Cold bind for the epoch plus its own fresh standby for the freed slot.
            assertThat(fixture.bindings.connections).hasSize(before + 2)
            fixture.closeAndObserve()
        }
    }

    @Test
    fun lateOppositeDeathProofAdmitsTheSuppressedStandbyWithoutConflict() {
        // #52 AC4: no standby is prewarmed for the opposite slot before its previous death proof
        // arrives. Epoch 2 adopts and attaches with no new standby (2 connections); the late
        // proof then admits exactly one unarmed standby for the freed slot without conflicts.
        val fixture = Fixture()
        fixture.bindings.standbySupported = true
        fixture.attached()
        fixture.pump()
        val first = fixture.bindings.connections.single { it.armCalls == 1 }
        fixture.controller.close(preserveStandby = true)
        fixture.pump()
        // Adopt WITHOUT the old slot's death proof: the adopted epoch attaches, but its own
        // standby for the unproven slot is suppressed.
        assertThat(fixture.controller.start()).isTrue()
        fixture.pump()
        assertThat(fixture.controller.state.value).isInstanceOf(State.Attached::class.java)
        assertThat(fixture.bindings.connections).hasSize(2)
        // The late proof arrives; Epoch 2 stays Attached and prewarms the freed slot.
        first.gEndpoint.die()
        fixture.pump()
        val live = fixture.controller.state.value as State.Attached
        assertThat(live.epoch).isEqualTo(2L)
        assertThat(fixture.bindings.connections).hasSize(3)
        val standby = fixture.bindings.connections.single { it.armCalls == 0 }
        assertThat(standby.slot).isEqualTo(first.slot)
        assertThat(standby.openCalls).isEqualTo(0)
        assertThat(standby.renewTimes).isEmpty()
        fixture.closeAndObserve()
    }

    @Test
    fun terminalFailureDiscardsTheIdleStandbyPair() {
        // #52 AC1: an epoch that ends in a non-stop terminal discards the idle standby even
        // while the session is still protectable; zero residual requests remain.
        val fixture = Fixture()
        fixture.bindings.standbySupported = true
        fixture.attached()
        fixture.pump()
        val standby = fixture.bindings.connections.single { it.armCalls == 0 }
        val live = fixture.bindings.connections.single { it.armCalls == 1 }
        live.events.lost(Member.WATCHDOG, "live watchdog dropped")
        fixture.pump()
        assertThat(fixture.controller.state.value).isInstanceOf(State.Unavailable::class.java)
        assertThat(standby.removeCalls).isEqualTo(1)
        assertThat(standby.unbindCalls).isEqualTo(1)
        assertThat(standby.listenerRemovals).isEqualTo(1)
        assertThat(standby.wEndpoint.recipients).isEmpty()
        assertThat(standby.gEndpoint.recipients).isEmpty()
        fixture.controller.close()
        fixture.pump()
    }

    @Test
    fun collapseDuringInFlightStandbyBindJoinsWithoutDuplicateBind() {
        val fixture = Fixture()
        fixture.bindings.standbySupported = true
        fixture.bindings.onConnection = { connection ->
            if (connection.tag.contains("standby")) connection.deferWatchdogConnect = true
        }
        fixture.attached()
        fixture.pump()
        val live = fixture.bindings.connections.single { it.armCalls == 1 }
        val standby = fixture.bindings.connections.single { it.armCalls == 0 }
        assertThat(standby.wRegistered && standby.gRegistered).isTrue()
        fixture.controller.close(preserveStandby = true)
        fixture.pump()
        assertThat(fixture.controller.start()).isTrue()
        fixture.pump()
        // Adopted in-flight: no third connection, one bind pair only, still Starting, no RECONNECTED.
        assertThat(fixture.bindings.connections).hasSize(2)
        assertThat(fixture.bindings.log.count { it == "${standby.index}:bindW" }).isEqualTo(1)
        assertThat(fixture.bindings.log.count { it == "${standby.index}:bindG" }).isEqualTo(1)
        val starting = fixture.controller.state.value
        assertThat(starting).isInstanceOf(State.Starting::class.java)
        assertThat(starting.epoch).isEqualTo(2L)
        standby.events.watchdogConnected(standby.watchdog)
        fixture.pump()
        val attached = fixture.controller.state.value as State.Attached
        assertThat(attached.epoch).isEqualTo(2L)
        assertThat(standby.armCalls).isEqualTo(1)
        assertThat(live.armCalls).isEqualTo(1)
        fixture.closeAndObserve()
    }

    @Test
    fun collapseDuringInFlightStandbyWithNeitherPeerConnectedJoinsCleanly() {
        val fixture = Fixture()
        fixture.bindings.standbySupported = true
        fixture.bindings.onConnection = { connection ->
            if (connection.tag.contains("standby")) {
                connection.deferWatchdogConnect = true
                connection.deferManagedConnect = true
            }
        }
        fixture.attached()
        fixture.pump()
        val standby = fixture.bindings.connections.single { it.armCalls == 0 }
        fixture.controller.close(preserveStandby = true)
        fixture.pump()
        assertThat(fixture.controller.start()).isTrue()
        fixture.pump()
        assertThat(fixture.bindings.connections).hasSize(2)
        assertThat(fixture.controller.state.value).isInstanceOf(State.Starting::class.java)
        standby.events.watchdogConnected(standby.watchdog)
        fixture.pump()
        assertThat(fixture.controller.state.value).isInstanceOf(State.Starting::class.java)
        standby.events.managedConnected(standby.broker)
        fixture.pump()
        val attached = fixture.controller.state.value as State.Attached
        assertThat(attached.epoch).isEqualTo(2L)
        assertThat(fixture.bindings.log.count { it == "${standby.index}:bindW" }).isEqualTo(1)
        assertThat(fixture.bindings.log.count { it == "${standby.index}:bindG" }).isEqualTo(1)
        assertThat(standby.armCalls).isEqualTo(1)
        fixture.closeAndObserve()
    }

    @Test
    fun standbyWorkerRejectionNeverDisturbsLiveAttachedEpoch() {
        val fixture = Fixture()
        fixture.bindings.standbySupported = true
        fixture.bindings.onRootFactory = { fixture.bindings.passOneThenRejectNext = true }
        fixture.attached()
        fixture.pump()
        val attached = fixture.controller.state.value as State.Attached
        assertThat(attached.epoch).isEqualTo(1L)
        // The standby bind task was rejected; the live epoch stays Attached, never Unavailable.
        assertThat(fixture.controller.state.value).isInstanceOf(State.Attached::class.java)
        assertThat(fixture.bindings.connections).hasSize(1)
        fixture.closeAndObserve()
    }

    @Test
    fun panelOpenWhileStandbyQueuedLetsPrewarmCompleteForCollapse() {
        for (preserve in listOf(true, false)) {
            val fixture = Fixture()
            fixture.bindings.standbySupported = true
            assertThat(fixture.controller.start()).isTrue()
            for (step in 0 until 10) {
                fixture.bindings.drainWorkers()
                fixture.bindings.drainRoot()
                fixture.bindings.mainReady()
                if (fixture.controller.state.value is State.Attached) break
            }
            assertThat(fixture.controller.state.value).isInstanceOf(State.Attached::class.java)
            // Pause before the standby IO task runs, then open the panel.
            val queued = fixture.bindings.workers.toList()
            fixture.bindings.workers.clear()
            if (preserve) fixture.controller.close(preserveStandby = true)
            else fixture.controller.discardStandby()
            queued.forEach { fixture.bindings.workers.addLast(it) }
            fixture.pump()
            if (preserve) {
                // Prewarm still completes: the collapse adopts it with no extra bind.
                assertThat(fixture.bindings.connections).hasSize(2)
                val live = fixture.bindings.connections.single { it.armCalls == 1 }
                live.gEndpoint.die()
                fixture.pump()
                assertThat(fixture.controller.start()).isTrue()
                fixture.pump()
                assertThat((fixture.controller.state.value as State.Attached).epoch).isEqualTo(2L)
                assertThat(fixture.bindings.connections).hasSize(3)
            } else {
                // Discard aborts the queued prewarm before any bind is issued.
                assertThat(fixture.bindings.connections).hasSize(1)
                assertThat(fixture.bindings.log.none { it.endsWith(":bindW") && it.startsWith("1:") }).isTrue()
                assertThat(fixture.bindings.log.none { it.endsWith(":bindG") && it.startsWith("1:") }).isTrue()
            }
            fixture.controller.close()
            fixture.pump()
        }
    }

    @Test
    fun deadBinderOnReadyStandbyFallsBackToColdStart() {
        val fixture = Fixture()
        fixture.bindings.standbySupported = true
        fixture.attached()
        fixture.pump()
        val live = fixture.bindings.connections.single { it.armCalls == 1 }
        val standby = fixture.bindings.connections.single { it.armCalls == 0 }
        fixture.controller.close(preserveStandby = true)
        fixture.pump()
        // Race: the standby W binder dies without delivering its DeathRecipient yet.
        standby.wEndpoint.alive = false
        live.gEndpoint.die()
        fixture.pump()
        val before = fixture.bindings.connections.size
        assertThat(fixture.controller.start()).isTrue()
        fixture.pump()
        assertThat(fixture.controller.state.value).isInstanceOf(State.Attached::class.java)
        // Dead standby discarded; cold bind for the epoch plus its own fresh standby.
        assertThat(fixture.bindings.connections).hasSize(before + 2)
        assertThat(standby.armCalls).isEqualTo(0)
        fixture.closeAndObserve()
    }

    @Test
    fun duplicateStandbyCallbackDiscardsStandbyWithoutDisturbingLive() {
        val fixture = Fixture()
        fixture.bindings.standbySupported = true
        fixture.bindings.onConnection = { connection ->
            if (connection.tag.contains("standby")) connection.deferManagedConnect = true
        }
        fixture.attached()
        fixture.pump()
        val live = fixture.bindings.connections.single { it.armCalls == 1 }
        val standby = fixture.bindings.connections.single { it.armCalls == 0 }
        // Standby is BINDING with W connected; a duplicate W callback discards it.
        standby.events.watchdogConnected(standby.watchdog)
        fixture.pump()
        assertThat(fixture.controller.state.value).isInstanceOf(State.Attached::class.java)
        assertThat(standby.removeCalls).isEqualTo(1)
        assertThat(standby.unbindCalls).isEqualTo(1)
        assertThat(standby.listenerRemovals).isEqualTo(1)
        assertThat(live.armCalls).isEqualTo(1)
        assertThat(live.openCalls).isEqualTo(1)
        fixture.closeAndObserve()
    }

    @Test
    fun collapseDuringStandbyBindFallsBackToOneCleanColdBind() {
        // A same-slot standby poisoned before the collapse is discarded, and the epoch runs
        // exactly one clean cold bind: one new connection, no RECONNECTED, attached exactly once.
        val fixture = Fixture()
        fixture.bindings.standbySupported = true
        fixture.attached()
        fixture.pump()
        val live = fixture.bindings.connections.single { it.armCalls == 1 }
        val standby = fixture.bindings.connections.single { it.armCalls == 0 }
        fixture.controller.close(preserveStandby = true)
        fixture.pump()
        // Poison the preserved standby before the collapse: the next start finds a non-ready
        // same-slot standby and must fall back to a single clean cold bind.
        standby.events.lost(Member.WATCHDOG, "standby poisoned before collapse")
        fixture.pump()
        live.gEndpoint.die()
        fixture.pump()
        val before = fixture.bindings.connections.size
        assertThat(fixture.controller.start()).isTrue()
        fixture.pump()
        assertThat(fixture.controller.state.value).isInstanceOf(State.Attached::class.java)
        // Cold bind for the epoch plus its own fresh standby for the freed slot.
        assertThat(fixture.bindings.connections).hasSize(before + 2)
        fixture.closeAndObserve()
    }

    @Test
    fun stoppedCleanupFailureAfterPreservedCloseDiscardsStandbyAndRecoversCold() {
        val fixture = Fixture()
        fixture.bindings.standbySupported = true
        fixture.attached()
        fixture.pump()
        val live = fixture.bindings.connections.single { it.armCalls == 1 }
        val standby = fixture.bindings.connections.single { it.armCalls == 0 }
        // Panel expansion preserves the standby, but the stopped epoch's cleanup then fails.
        live.releaseFailure = true
        fixture.controller.close(preserveStandby = true)
        fixture.pump()
        val closed = fixture.controller.state.value as State.Closed
        assertThat(closed.reason).isEqualTo(Reason.STOPPED)
        assertThat(closed.cleanup.issues.map { it.reason }).contains(Reason.CLEANUP_FAILED)
        assertThat(standby.removeCalls).isEqualTo(1)
        assertThat(standby.unbindCalls).isEqualTo(1)
        assertThat(standby.listenerRemovals).isEqualTo(1)
        live.gEndpoint.die()
        fixture.pump()
        val before = fixture.bindings.connections.size
        assertThat(fixture.controller.start()).isTrue()
        fixture.pump()
        val attached = fixture.controller.state.value as State.Attached
        assertThat(attached.epoch).isEqualTo(2L)
        // The discarded standby is never adopted: cold bind plus its own fresh standby.
        assertThat(fixture.bindings.connections).hasSize(before + 2)
        assertThat(standby.armCalls).isEqualTo(0)
        val cold = fixture.bindings.connections.filter { it.armCalls == 1 }.single { it !== live }
        assertThat(cold.tag).doesNotContain("standby")
        fixture.closeAndObserve()
    }

    @Test
    fun duplicateStandbyCallbackAfterReadyAdoptIsDiscardedWithoutReconnect() {
        val fixture = Fixture()
        fixture.bindings.standbySupported = true
        fixture.attached()
        fixture.pump()
        val live = fixture.bindings.connections.single { it.armCalls == 1 }
        val standby = fixture.bindings.connections.single { it.armCalls == 0 }
        fixture.controller.close(preserveStandby = true)
        fixture.pump()
        live.gEndpoint.die()
        fixture.pump()
        assertThat(fixture.controller.start()).isTrue()
        fixture.pump()
        assertThat(fixture.controller.state.value).isInstanceOf(State.Attached::class.java)
        // A repeated G callback after READY adoption is dropped, never a second epoch receive.
        standby.events.managedConnected(standby.broker)
        fixture.pump()
        val state = fixture.controller.state.value
        assertThat(state).isInstanceOf(State.Attached::class.java)
        assertThat((state as State.Attached).epoch).isEqualTo(2L)
        assertThat(standby.armCalls).isEqualTo(1)
        fixture.closeAndObserve()
    }

    @Test
    fun duplicateStandbyCallbacksAfterBindingAdoptAreDiscardedWithoutReconnect() {
        val fixture = Fixture()
        fixture.bindings.standbySupported = true
        fixture.bindings.onConnection = { connection ->
            if (connection.tag.contains("standby")) connection.deferManagedConnect = true
        }
        fixture.attached()
        fixture.pump()
        val standby = fixture.bindings.connections.single { it.armCalls == 0 }
        fixture.controller.close(preserveStandby = true)
        fixture.pump()
        assertThat(fixture.controller.start()).isTrue()
        fixture.pump()
        assertThat(fixture.controller.state.value).isInstanceOf(State.Starting::class.java)
        // First late G arrival forwards normally; repeats on both sides are dropped.
        standby.events.managedConnected(standby.broker)
        fixture.pump()
        assertThat(fixture.controller.state.value).isInstanceOf(State.Attached::class.java)
        standby.events.watchdogConnected(standby.watchdog)
        standby.events.managedConnected(standby.broker)
        fixture.pump()
        val state = fixture.controller.state.value
        assertThat(state).isInstanceOf(State.Attached::class.java)
        assertThat((state as State.Attached).epoch).isEqualTo(2L)
        assertThat(standby.armCalls).isEqualTo(1)
        fixture.closeAndObserve()
    }

    @Test
    fun adoptedGenerationKeepsTheTouchFenceOnTheNewAdmissionOnly() {
        val fixture = Fixture()
        fixture.bindings.standbySupported = true
        val first = fixture.attached()
        fixture.pump()
        fixture.controller.close(preserveStandby = true)
        fixture.pump()
        first.gEndpoint.die()
        fixture.pump()
        assertThat(fixture.controller.start()).isTrue()
        fixture.pump()
        val adopted = fixture.controller.state.value as State.Attached
        // Adoption always advances the epoch, so the product fence admits only the new admission:
        // fence.stampDownTimeFence on re-admission drops the panel-spanning old press by down-time.
        assertThat(adopted.epoch).isGreaterThan(first.let { 1L })
        val fence = PictureGestureProtectionGate.EventFence(
            activeAdmissionToken = adopted.epoch,
            activeEpoch = adopted.epoch,
            activeGeometryGeneration = 1L,
            activeChannel = me.trinitrix.mirax.wfd.UibcTouchChannel.InputIdentity(1L, -1L),
            lastAdmittedDownTime = 100L,
        )
        val stale = fence.checkTouch(
            admissionToken = adopted.epoch,
            epoch = adopted.epoch - 1L,
            geometryGeneration = 1L,
            channel = me.trinitrix.mirax.wfd.UibcTouchChannel.InputIdentity(1L, -1L),
            eventDownTime = 90L,
            isActionDown = true,
            isActionCancel = false,
            isActionUp = false,
        )
        assertThat(stale).isEqualTo(PictureGestureProtectionGate.TouchFenceResult.REJECT_STALE_EPOCH)
        val fresh = fence.checkTouch(
            admissionToken = adopted.epoch,
            epoch = adopted.epoch,
            geometryGeneration = 1L,
            channel = me.trinitrix.mirax.wfd.UibcTouchChannel.InputIdentity(1L, -1L),
            eventDownTime = 100L,
            isActionDown = true,
            isActionCancel = false,
            isActionUp = false,
        )
        assertThat(fresh).isEqualTo(PictureGestureProtectionGate.TouchFenceResult.ADMIT)
        fixture.closeAndObserve()
    }

    @Test
    fun happyExactCapabilitiesArmRenewOpenAndActualRootAreConsumedOnce() {
        val fixture = Fixture()
        val connection = fixture.attached()
        assertThat(connection.ownerSeen).isSameInstanceAs(fixture.bindings.ownerTokens.single())
        assertThat(connection.armCalls).isEqualTo(1)
        assertThat(connection.openCalls).isEqualTo(1)
        assertThat(connection.adds).isEqualTo(1)
        assertThat(connection.root?.state).isEqualTo(HostRootLifetime.State.ATTACHED)
        assertThat(fixture.bindings.log.filter { it.substringAfter(':') in setOf(
            "bindW", "bindG", "arm", "renew", "open", "rootFactory", "rootPrepare", "register", "READY", "add",
        ) }).containsExactly("0:bindW", "0:bindG", "0:arm", "0:renew", "0:open", "0:rootFactory",
            "0:rootPrepare", "0:register", "0:READY", "0:add").inOrder()
        assertThat(fixture.controller.start()).isFalse()
        fixture.closeAndObserve()
        assertThat(connection.releaseCalls).isEqualTo(1)
        assertThat(connection.closeCalls).isEqualTo(1)
        assertThat(connection.nativeRoot.dieCalls).isEqualTo(1)
        assertThat(connection.nativeRoot.releases).isEqualTo(1)
        assertThat(connection.removes).isEqualTo(1)
        assertThat(connection.listenerRemovals).isEqualTo(1)
        assertThat(connection.wEndpoint.recipients).isEmpty()
        assertThat(connection.lifetime.recipients).isEmpty()
        assertThat(connection.sessionEndpoint.recipients).isEmpty()
        assertThat(connection.gEndpoint.recipients).hasSize(1)
        connection.gEndpoint.die()
        fixture.bindings.drainWorkers()
        assertThat(connection.gEndpoint.recipients).isEmpty()
    }

    @Test
    fun rootGoneReleasesControlsButOnlyExactManagedDeathPermitsRebind() {
        val fixture = Fixture()
        assertThat(GestureActivationState.canRebind(fixture.controller.state.value)).isTrue()
        val connection = fixture.attached()
        val epoch = fixture.controller.state.value.epoch
        var outcome: ControlReleaseOutcome? = null
        val controls = ProtectionCloseRequest(epoch) { _, result -> outcome = result }
        fixture.controller.close()
        fixture.bindings.drainRoot()
        val rootGone = fixture.controller.state.value as State.Closed
        assertThat(rootGone.cleanup.pending).contains(GestureProtectionController.CleanupStep.G_CLOSE)
        controls.observe(rootGone)
        assertThat(outcome).isEqualTo(ControlReleaseOutcome.RELEASED)
        assertThat(GestureActivationState.canRebind(rootGone)).isFalse()

        fixture.bindings.drainWorkers()
        assertThat(connection.closeCalls).isEqualTo(1)
        assertThat(connection.unbindCalls).isEqualTo(1)
        assertThat((fixture.controller.state.value as State.Closed).cleanup.pending).isEmpty()
        connection.events.lost(Member.MANAGED, "binding lost is not endpoint death")
        connection.wEndpoint.die()
        assertThat(GestureActivationState.canRebind(fixture.controller.state.value)).isFalse()

        connection.gEndpoint.die()
        val proof = fixture.controller.state.value
        assertThat(proof.epoch).isEqualTo(epoch)
        assertThat(GestureActivationState.canRebind(proof)).isTrue()
        fixture.bindings.drainWorkers()
        assertThat(connection.gEndpoint.recipients).isEmpty()
        val fresh = fixture.attached()
        assertThat(fresh.openCalls).isEqualTo(1)
        assertThat(fixture.controller.state.value.epoch).isGreaterThan(epoch)
        fixture.closeAndObserve()
    }

    @Test
    fun mainAndRootFiveHundredMillisecondScheduleRetainsActualDeadlinesForOverFiftySeconds() {
        val fixture = Fixture()
        val connection = fixture.attached()
        fixture.bindings.advance(50_500L)
        fixture.bindings.drainWorkers()
        assertThat(connection.renewTimes).containsExactlyElementsIn(
            (0L..50_500L step GestureLeaseState.MAIN_HEARTBEAT_MS).toList(),
        ).inOrder()
        val state = fixture.controller.state.value as State.Attached
        assertThat(state.effectiveDeadlineMs).isEqualTo(connection.lastDeadline)
        assertThat(state.effectiveDeadlineMs).isNotEqualTo(fixture.bindings.now + GestureLeaseState.LEASE_MS)
        assertThat(connection.armCalls).isEqualTo(1)
        assertThat(connection.openCalls).isEqualTo(1)
        fixture.closeAndObserve()
    }

    @Test
    fun lateBootstrapAttachmentResumesDueHeartbeatWithoutRenewingBeforeRootProgress() {
        val fixture = Fixture()
        val bindings = fixture.bindings
        val watchdog = GestureLeaseState { bindings.now }
        bindings.onConnection = { connection -> connection.onRenew = { watchdog.renew().activeDeadlineMs } }
        bindings.pauseRoot = true
        assertThat(fixture.controller.start()).isTrue()
        fixture.pump()
        val connection = bindings.connections.single()
        bindings.advance(GestureLeaseState.LEASE_MS - 1L)
        assertThat(fixture.controller.state.value).isInstanceOf(State.Starting::class.java)
        assertThat(connection.renewCalls).isEqualTo(1)
        assertThat(connection.adds).isEqualTo(0)

        bindings.pauseRoot = false
        fixture.pump()
        val attached = fixture.controller.state.value as State.Attached
        assertThat(attached.effectiveDeadlineMs).isEqualTo(2 * GestureLeaseState.LEASE_MS - 1L)
        assertThat(connection.renewTimes).containsExactly(0L, GestureLeaseState.LEASE_MS - 1L).inOrder()
        fixture.closeAndObserve()
    }

    @Test
    fun rootDispatchAndMainConsumptionAreSingleUseAndDelayedTicksDoNotCatchUp() {
        val fixture = Fixture()
        val connection = fixture.attached()
        val bindings = fixture.bindings
        val interval = GestureLeaseState.MAIN_HEARTBEAT_MS
        bindings.pauseRoot = true
        bindings.advance(interval)
        val request = bindings.rootTasks.single()
        assertThat(connection.renewCalls).isEqualTo(1)
        assertThat(bindings.main).isEmpty()

        bindings.pauseRoot = false
        bindings.drainRoot()
        val acknowledgement = bindings.main.single()
        assertThat(connection.renewCalls).isEqualTo(1)
        bindings.rootTasks.add(request)
        bindings.drainRoot()
        assertThat(bindings.main).containsExactly(acknowledgement)
        bindings.mainReady()
        assertThat(connection.renewTimes).containsExactly(0L, interval).inOrder()
        bindings.main.add(acknowledgement)
        bindings.mainReady()
        assertThat(connection.renewCalls).isEqualTo(2)

        bindings.advance(1_200L, runMain = false)
        bindings.advance(0L)
        assertThat(connection.renewTimes).containsExactly(0L, interval, interval + 1_200L).inOrder()
        bindings.advance(interval - 1L)
        assertThat(connection.renewCalls).isEqualTo(3)
        bindings.advance(1L)
        assertThat(connection.renewCalls).isEqualTo(4)
        fixture.closeAndObserve()
    }

    @Test
    fun workerProgressCannotRenewHostOrOpenBeforeMainAndBootstrapHasIndependentBound() {
        val fixture = Fixture()
        fixture.controller.start()
        fixture.bindings.drainWorkers()
        val connection = fixture.bindings.connections.single()
        assertThat(connection.armCalls).isEqualTo(1)
        assertThat(connection.renewCalls).isEqualTo(0)
        assertThat(connection.openCalls).isEqualTo(0)
        repeat(20) { fixture.bindings.drainWorkers() }
        assertThat(connection.renewCalls).isEqualTo(0)
        fixture.bindings.advance(GestureLeaseState.BOOTSTRAP_MS, runMain = false)
        fixture.pump()
        assertThat((fixture.controller.state.value as State.Unavailable).failure.reason).isEqualTo(Reason.START_TIMEOUT)
        assertThat(connection.renewCalls).isEqualTo(0)
        assertThat(connection.releaseCalls).isEqualTo(1)
        assertThat(connection.openCalls).isEqualTo(0)
    }

    @Test
    fun deferredActualRootCloseRemainsObservedWithoutHoldingUpPeerRetirement() {
        val fixture = Fixture()
        val connection = fixture.attached()
        connection.nativeRoot.deferDie = true
        fixture.controller.close()
        assertThat((fixture.controller.state.value as State.Closed).cleanup.rootState)
            .isEqualTo(HostRootLifetime.State.CLOSE_PENDING)
        fixture.bindings.drainWorkers()
        assertThat(connection.releaseCalls).isEqualTo(1)
        assertThat(connection.closeCalls).isEqualTo(1)
        assertThat(connection.nativeRoot.releases).isEqualTo(0)
        assertThat(connection.nativeRoot.dieCalls).isEqualTo(0)
        fixture.bindings.drainRoot()
        assertThat((fixture.controller.state.value as State.Closed).cleanup.rootState).isEqualTo(HostRootLifetime.State.CLOSED)
        assertThat(connection.nativeRoot.dieCalls).isEqualTo(1)
        assertThat(connection.nativeRoot.releases).isEqualTo(1)
        fixture.controller.close()
        fixture.pump()
        assertThat(connection.releaseCalls + connection.closeCalls).isEqualTo(2)
    }

    @Test
    fun closeInsideEitherPendingBindReconcilesAfterActualRegistrationReturns() {
        for (member in listOf(Member.WATCHDOG, Member.MANAGED)) {
            val fixture = Fixture()
            fixture.bindings.onConnection = { connection ->
                connection.requireRegisteredOnRemove = true
                val pending = {
                    fixture.controller.close()
                    fixture.bindings.drainWorkers()
                }
                if (member == Member.WATCHDOG) connection.onBindW = pending else connection.onBindG = pending
            }
            fixture.controller.start()
            fixture.pump()
            val connection = fixture.bindings.connections.single()
            val removal = if (member == Member.WATCHDOG) "0:removeW" else "0:unbindG"
            val registration = if (member == Member.WATCHDOG) "0:registeredW" else "0:registeredG"
            assertThat(fixture.bindings.log.indexOf(removal)).isLessThan(fixture.bindings.log.indexOf(registration))
            assertThat(fixture.bindings.log.lastIndexOf(removal)).isGreaterThan(fixture.bindings.log.indexOf(registration))
            assertThat(connection.wRegistered).isFalse()
            assertThat(connection.gRegistered).isFalse()
            assertThat(connection.armCalls + connection.openCalls).isEqualTo(0)
            assertThat((fixture.controller.state.value as State.Closed).cleanup.issues).isNotEmpty()
        }
    }

    @Test
    fun oldCleanupDeathAndLateCallbacksCannotRemoveOrResurrectNewEpoch() {
        val fixture = Fixture()
        val old = fixture.attached()
        fixture.controller.close()
        val delayedCleanup = fixture.bindings.workers.toList()
        fixture.bindings.workers.clear()
        assertThat(fixture.controller.start()).isTrue()
        fixture.pump()
        val fresh = fixture.bindings.connections.last()
        val epoch = (fixture.controller.state.value as State.Attached).epoch
        assertThat(old.tag).isNotEqualTo(fresh.tag)
        old.events.watchdogConnected(old.watchdog)
        old.events.managedConnected(old.broker)
        old.events.lost(Member.MANAGED, "late old auto-rebind")
        old.wEndpoint.die()
        delayedCleanup.forEach { fixture.bindings.workers.addLast(it) }
        fixture.pump()
        assertThat((fixture.controller.state.value as State.Attached).epoch).isEqualTo(epoch)
        assertThat(fresh.wRegistered && fresh.gRegistered).isTrue()
        assertThat(fresh.releaseCalls + fresh.closeCalls + fresh.removeCalls + fresh.unbindCalls).isEqualTo(0)
        assertThat(old.removeCalls).isAtLeast(1)
        assertThat(old.unbindCalls).isAtLeast(1)
        fixture.closeAndObserve()
    }

    @Test
    fun cancelledArmReleasesLateLeaseOrSurfacesLateFailureWithoutOpeningG() {
        for (ipcFailure in listOf(false, true)) {
            val fixture = Fixture()
            fixture.bindings.onConnection = { connection ->
                connection.armFailure = ipcFailure
                connection.onArm = {
                    fixture.controller.close()
                    fixture.bindings.drainWorkers()
                }
            }
            fixture.controller.start()
            fixture.pump()
            val connection = fixture.bindings.connections.single()
            assertThat(connection.armCalls).isEqualTo(1)
            assertThat(connection.releaseCalls).isEqualTo(if (ipcFailure) 0 else 1)
            assertThat(connection.openCalls).isEqualTo(0)
            assertThat(fixture.bindings.rootCreations).isEqualTo(0)
            val closed = fixture.controller.state.value as State.Closed
            assertThat(closed.reason).isEqualTo(Reason.STOPPED)
            if (ipcFailure) {
                assertThat(closed.cleanup.issues.map { it.reason }).contains(Reason.ARM_FAILED)
                assertThat(closed.cleanup.issues.map { it.cause?.message }).contains("arm IPC failed")
            }
        }
    }

    @Test
    fun terminalDuringManagedIdentityQueryOrPublishedClaimLinkKeepsExactRebindProof() {
        for (claimed in listOf(false, true)) {
            val fixture = Fixture()
            var observed = false
            fixture.bindings.onConnection = { connection ->
                val stop = {
                    observed = true
                    fixture.controller.close()
                    val stopped = fixture.controller.state.value
                    assertThat(GestureActivationState.rootInputGone(stopped)).isTrue()
                    assertThat(GestureActivationState.canRebind(stopped)).isEqualTo(!claimed)
                    fixture.bindings.drainWorkers()
                    assertThat(GestureActivationState.canRebind(fixture.controller.state.value)).isEqualTo(!claimed)
                }
                if (claimed) connection.lifetime.onLink = stop else connection.onOwnerProcessId = stop
            }
            assertThat(fixture.controller.start()).isTrue()
            fixture.pump()
            val old = fixture.bindings.connections.single()
            assertThat(observed).isTrue()
            assertThat(old.openCalls).isEqualTo(0)
            assertThat(old.closeCalls).isEqualTo(if (claimed) 1 else 0)
            assertThat(old.lifetime.recipients).isEmpty()
            if (claimed) {
                assertThat(old.gEndpoint.recipients).hasSize(1)
                old.gEndpoint.die()
            } else {
                assertThat(old.gEndpoint.recipients).isEmpty()
            }
            assertThat(GestureActivationState.canRebind(fixture.controller.state.value)).isTrue()
            fixture.bindings.onConnection = { fresh ->
                if (!claimed) {
                    fresh.pid = old.pid
                    fresh.lifetime = old.lifetime
                }
            }
            assertThat(fixture.attached().openCalls).isEqualTo(1)
            fixture.closeAndObserve()
        }
    }

    @Test
    fun cancelledOpenCleansClaimedGAndNeverConsumesLateS1ForRoot() {
        val fixture = Fixture()
        fixture.bindings.onConnection = { connection ->
            connection.onOpen = {
                fixture.controller.close()
                fixture.bindings.drainWorkers()
            }
        }
        fixture.controller.start()
        fixture.pump()
        val connection = fixture.bindings.connections.single()
        assertThat(connection.openCalls).isEqualTo(1)
        assertThat(connection.closeCalls).isEqualTo(1)
        assertThat(connection.releaseCalls).isEqualTo(1)
        assertThat(fixture.bindings.rootCreations).isEqualTo(0)
        assertThat(connection.adds).isEqualTo(0)
    }

    @Test
    fun cancelledRootFactoryClosesActualLateHandleBeforeStart() {
        val fixture = Fixture()
        fixture.bindings.onRootFactory = {
            fixture.controller.close()
            fixture.bindings.drainWorkers()
        }
        fixture.controller.start()
        fixture.pump()
        val connection = fixture.bindings.connections.single()
        assertThat(connection.root?.state).isEqualTo(HostRootLifetime.State.CLOSED)
        assertThat(connection.nativeRoot.hasContext).isFalse()
        assertThat(connection.adds).isEqualTo(0)
        assertThat(connection.releaseCalls + connection.closeCalls).isEqualTo(2)
    }

    @Test
    fun closeDuringActualRootPreparationPreventsRegistrationReadyAndAdd() {
        for (nativeFailure in listOf(false, true)) {
            val fixture = Fixture()
            fixture.bindings.onConnection = { connection ->
                connection.nativeRoot.failPrepare = nativeFailure
                connection.nativeRoot.onPrepare = {
                    fixture.controller.close()
                    assertThat(connection.root?.isCloseRequested).isTrue()
                    fixture.bindings.drainWorkers()
                }
            }
            fixture.controller.start()
            fixture.pump()
            val connection = fixture.bindings.connections.single()
            assertThat(fixture.bindings.log).doesNotContain("0:register")
            assertThat(fixture.bindings.log).doesNotContain("0:READY")
            assertThat(connection.adds).isEqualTo(0)
            assertThat(connection.nativeRoot.dieCalls).isEqualTo(1)
            assertThat(connection.nativeRoot.releases).isEqualTo(1)
            assertThat(connection.root?.state).isEqualTo(HostRootLifetime.State.CLOSED)
            if (nativeFailure) {
                val cleanup = (fixture.controller.state.value as State.Closed).cleanup
                assertThat(cleanup.issues.map { it.reason }).contains(Reason.ROOT_FAILED)
                assertThat(cleanup.rootFailure?.message).isEqualTo("native preparation unavailable")
            }
        }
    }

    @Test
    fun wrappedAdmissionRevocationIsAStopUnlessEarlierTerminalWinsAndKeepsRealCleanupFailure() {
        for (terminalWon in listOf(false, true)) {
            for (dieFails in listOf(false, true)) {
                val fixture = Fixture()
                fixture.bindings.onConnection = { connection ->
                    connection.nativeRoot.failDie = dieFails
                    connection.nativeRoot.onPrepare = {
                        if (terminalWon) connection.events.lost(Member.WATCHDOG, "W lost before revocation")
                        throw InvocationTargetException(HostRootLifetime.AdmissionRevoked())
                    }
                }
                assertThat(fixture.controller.start()).isTrue()
                fixture.pump()
                val connection = fixture.bindings.connections.single()
                val terminal = fixture.controller.state.value
                val cleanup = if (terminalWon) {
                    val unavailable = terminal as State.Unavailable
                    assertThat(unavailable.failure.reason).isEqualTo(Reason.BINDING_LOST)
                    unavailable.cleanup
                } else {
                    val closed = terminal as State.Closed
                    assertThat(closed.reason).isEqualTo(Reason.STOPPED)
                    closed.cleanup
                }
                assertThat(connection.adds).isEqualTo(0)
                assertThat(connection.nativeRoot.dieCalls).isEqualTo(1)
                assertThat(connection.closeCalls).isEqualTo(1)
                assertThat(GestureActivationState.rootInputGone(terminal)).isEqualTo(!dieFails)
                assertThat(cleanup.issues.map { it.reason }).doesNotContain(Reason.ROOT_FAILED)
                if (dieFails) {
                    assertThat(cleanup.rootState).isEqualTo(HostRootLifetime.State.CLEANUP_FAILED)
                    assertThat(cleanup.rootFailure?.message).isEqualTo("die failed before detach")
                    assertThat(cleanup.issues.map { it.cause }).contains(cleanup.rootFailure)
                } else {
                    assertThat(cleanup.rootState).isEqualTo(HostRootLifetime.State.CLOSED)
                    assertThat(cleanup.rootFailure).isNull()
                    assertThat(cleanup.issues).isEmpty()
                }
            }
        }
    }

    @Test
    fun unrelatedPreparationCancellationAfterTerminalRemainsVisible() {
        val fixture = Fixture()
        val unexpected = CancellationException("Unexpected preparation cancellation")
        fixture.bindings.onConnection = { connection ->
            connection.nativeRoot.onPrepare = {
                fixture.controller.close()
                throw unexpected
            }
        }
        fixture.controller.start()
        fixture.pump()
        val cleanup = (fixture.controller.state.value as State.Closed).cleanup
        assertThat(cleanup.rootFailure).isSameInstanceAs(unexpected)
        assertThat(cleanup.issues.map { it.cause }).contains(unexpected)
    }

    @Test
    fun disconnectBindingDeathNullBindingAndManagerLossAreTerminal() {
        for (member in Member.entries) {
            for (event in listOf("disconnected", "binding died", "null binding")) {
                val fixture = Fixture()
                val connection = fixture.attached()
                connection.events.lost(member, event)
                fixture.pump()
                val state = fixture.controller.state.value as State.Unavailable
                assertThat(state.failure.reason).isEqualTo(Reason.BINDING_LOST)
                assertThat(state.failure.detail).contains(event)
                assertThat(connection.openCalls).isEqualTo(1)
                assertThat(connection.armCalls).isEqualTo(1)
            }
        }
    }

    @Test
    fun repeatedWatchdogOrManagedConnectionNeverOpensAnotherSession() {
        for (member in listOf(Member.WATCHDOG, Member.MANAGED)) {
            val fixture = Fixture()
            val connection = fixture.attached()
            if (member == Member.WATCHDOG) connection.events.watchdogConnected(connection.watchdog)
            else connection.events.managedConnected(connection.broker)
            fixture.pump()
            assertThat((fixture.controller.state.value as State.Unavailable).failure.reason).isEqualTo(Reason.RECONNECTED)
            assertThat(connection.armCalls).isEqualTo(1)
            assertThat(connection.openCalls).isEqualTo(1)
        }
    }

    @Test
    fun localInvalidOrAlreadyOwnedManagedIdentityIsNotOpenedOrClosedAsOurs() {
        for (bad in listOf("zero", "negative", "local", "our-spent", "foreign-owner")) {
            val fixture = Fixture()
            fixture.bindings.onConnection = { connection ->
                when (bad) {
                    "zero" -> connection.pid = 0
                    "negative" -> connection.pid = -2
                    "local" -> connection.pid = fixture.bindings.hostPid
                    "our-spent" -> connection.ownerPid = fixture.bindings.hostPid
                    "foreign-owner" -> connection.ownerPid = 999
                }
            }
            fixture.controller.start()
            fixture.pump()
            val connection = fixture.bindings.connections.single()
            assertThat((fixture.controller.state.value as State.Unavailable).failure.reason)
                .isEqualTo(Reason.INVALID_MANAGED_IDENTITY)
            assertThat(connection.openCalls + connection.closeCalls).isEqualTo(0)
            assertThat(connection.unbindCalls).isEqualTo(1)
        }
    }

    @Test
    fun spentPidOrLifetimeCannotBeReclaimedEvenByAnotherController() {
        for (reusePid in listOf(true, false)) {
            val first = Fixture()
            val spent = first.attached()
            first.closeAndObserve()
            val next = Fixture()
            next.bindings.onConnection = { connection ->
                if (reusePid) connection.pid = spent.pid else connection.lifetime = spent.lifetime
            }
            next.controller.start()
            next.pump()
            val connection = next.bindings.connections.single()
            assertThat((next.controller.state.value as State.Unavailable).failure.reason).isEqualTo(Reason.SPENT_MANAGED_IDENTITY)
            assertThat(connection.openCalls + connection.closeCalls).isEqualTo(0)
        }
    }

    @Test
    fun actualEndpointDeathsAtLinkArmOpenAndRootStagesCannotAttachLate() {
        for (stage in listOf("link", "arm", "open", "root")) {
            val fixture = Fixture()
            fixture.bindings.onConnection = { connection ->
                when (stage) {
                    "link" -> connection.gEndpoint.onLink = { connection.gEndpoint.die() }
                    "arm" -> connection.onArm = { connection.wEndpoint.die() }
                    "open" -> connection.onOpen = { connection.lifetime.die() }
                    "root" -> connection.nativeRoot.onPrepare = { connection.gEndpoint.die() }
                }
            }
            fixture.controller.start()
            fixture.pump()
            val connection = fixture.bindings.connections.single()
            val terminal = fixture.controller.state.value
            assertThat(terminal).isInstanceOf(State.Unavailable::class.java)
            assertThat(connection.adds).isEqualTo(0)
            assertThat(connection.armCalls).isAtMost(1)
            assertThat(connection.openCalls).isAtMost(1)
            if (stage == "open") {
                assertThat(connection.gEndpoint.alive).isTrue()
                assertThat(GestureActivationState.canRebind(terminal)).isTrue()
            }
        }
    }

    @Test
    fun independentCleanupContinuesWhileWReleaseIsPendingAndBothPeerCallsThrow() {
        val fixture = Fixture()
        val connection = fixture.attached()
        connection.releaseFailure = true
        connection.closeFailure = true
        var otherCleanupRanInsideRelease = false
        connection.onRelease = {
            fixture.bindings.drainWorkers()
            assertThat(connection.closeCalls).isEqualTo(1)
            assertThat(connection.removeCalls).isEqualTo(1)
            assertThat(connection.unbindCalls).isEqualTo(1)
            val cleanup = (fixture.controller.state.value as State.Closed).cleanup
            assertThat(cleanup.pending).contains(GestureProtectionController.CleanupStep.W_RELEASE)
            otherCleanupRanInsideRelease = true
        }
        fixture.closeAndObserve()
        assertThat(otherCleanupRanInsideRelease).isTrue()
        val state = fixture.controller.state.value as State.Closed
        assertThat(state.cleanup.issues.map { it.cause?.message }).containsAtLeast("release failed", "G close failed")
        assertThat(state.cleanup.rootState).isEqualTo(HostRootLifetime.State.CLOSED)
        assertThat(connection.nativeRoot.releases).isEqualTo(1)
    }

    @Test
    fun preflightDenialsAreTypedAndNeverAllocateOwnerOrBindAnything() {
        for (reason in listOf(Reason.MANAGER_UNAVAILABLE, Reason.PERMISSION_REQUIRED, Reason.WRONG_SHIZUKU_UID)) {
            val fixture = Fixture()
            fixture.bindings.grant = Failure(reason, "preflight refused")
            fixture.bindings.contractCheck = { error("denied grant must not probe contract") }
            fixture.controller.start()
            fixture.pump()
            assertThat((fixture.controller.state.value as State.Unavailable).failure.reason).isEqualTo(reason)
            assertThat(fixture.bindings.connections).isEmpty()
            assertThat(fixture.bindings.ownerTokens).isEmpty()
            assertThat(fixture.bindings.contractProbes).isEqualTo(0)
        }
        for (reason in listOf(Reason.UNSUPPORTED_SDK, Reason.FOREIGN_CONTEXT, Reason.UNSUPPORTED_CONTRACT)) {
            val fixture = Fixture()
            if (reason == Reason.UNSUPPORTED_SDK) fixture.bindings.sdkInt = 33
            if (reason == Reason.FOREIGN_CONTEXT) fixture.bindings.identity = Failure(reason, "foreign host")
            fixture.bindings.contractCheck = { error("contract unavailable") }
            fixture.controller.start()
            fixture.pump()
            assertThat((fixture.controller.state.value as State.Unavailable).failure.reason).isEqualTo(reason)
            assertThat(fixture.bindings.contractProbes).isEqualTo(if (reason == Reason.UNSUPPORTED_CONTRACT) 1 else 0)
            assertThat(fixture.bindings.connections).isEmpty()
            assertThat(fixture.bindings.ownerTokens).isEmpty()
        }
    }

    @Test
    fun actualContractDenialsHaveZeroOwnerConnectionArmOpenAndRootCalls() {
        val actual = android.view.IWindowSession::class.java.declaredMethods.map { GesturePlatformContract.shape(it) }
        val insets = actual.single { it.name == "setInsets" }
        val rest = actual.filterNot { it.name == "setInsets" }
        listOf(rest, actual + insets, rest + insets.copy(ownerName = "foreign.Session"),
            rest + insets.copy(parameterTypes = listOf("android.os.IBinder") + insets.parameterTypes.drop(1)),
            rest + insets.copy(parameterTypes = insets.parameterTypes + "android.os.IBinder")).forEach { invalid ->
            val fixture = Fixture()
            fixture.bindings.contractCheck = { GesturePlatformContract.selectSessionMethods(invalid); null }
            fixture.controller.start()
            fixture.pump()
            assertThat((fixture.controller.state.value as State.Unavailable).failure.reason).isEqualTo(Reason.UNSUPPORTED_CONTRACT)
            assertThat(fixture.bindings.ownerTokens).isEmpty()
            assertThat(fixture.bindings.connections).isEmpty()
            assertThat(fixture.bindings.log).isEmpty()
        }
    }

    @Test
    fun missingApi35LegacyRelayoutOrHapticsRejectsBeforeAnyActivationCapability() {
        val source = android.view.Api35WindowSessionDeclarations::class.java.methods.map { method ->
            PerRootSessionFacade.SessionMethod(method.name, method.returnType.name, method.parameterTypes.map { it.name })
        }
        listOf(setOf("relayoutLegacy"), setOf("performHapticFeedback", "performHapticFeedbackAsync")).forEach { missing ->
            val fixture = Fixture()
            fixture.bindings.contractCheck = {
                val selected = GesturePlatformContract.selectSessionMethods(source.filterNot { it.name in missing })
                GesturePlatformContract.validateTraversalOperations(selected, java.lang.reflect.Modifier.PRIVATE)
                null
            }
            fixture.controller.start()
            fixture.pump()
            assertThat((fixture.controller.state.value as State.Unavailable).failure.reason).isEqualTo(Reason.UNSUPPORTED_CONTRACT)
            assertThat(fixture.bindings.ownerTokens).isEmpty()
            assertThat(fixture.bindings.connections).isEmpty()
            assertThat(fixture.bindings.rootCreations).isEqualTo(0)
            assertThat(fixture.bindings.log).isEmpty()
        }
    }

    @Test
    fun bootstrapHalfFailuresStayTerminalAndCleanOnlyAcquiredCapabilities() {
        for (stage in listOf("bindW", "bindG", "arm", "armIPC", "renew", "renewIPC", "open", "openIPC", "convert", "factory", "prepare")) {
            val fixture = Fixture()
            fixture.bindings.conversionFailure = stage == "convert"
            fixture.bindings.rootFactoryFailure = stage == "factory"
            fixture.bindings.onConnection = { connection ->
                when (stage) {
                    "bindW" -> connection.bindWFailure = true
                    "bindG" -> connection.bindGFailure = true
                    "arm" -> connection.armAvailable = false
                    "armIPC" -> connection.armFailure = true
                    "renew" -> connection.terminalDeadline = true
                    "renewIPC" -> connection.renewFailure = true
                    "open" -> connection.openAvailable = false
                    "openIPC" -> connection.openFailure = true
                    "prepare" -> connection.nativeRoot.failPrepare = true
                }
            }
            fixture.controller.start()
            fixture.pump()
            val state = fixture.controller.state.value as State.Unavailable
            val expected = when (stage) {
                "bindW", "bindG" -> Reason.BINDING_FAILED
                "arm", "armIPC" -> Reason.ARM_FAILED
                "renew" -> Reason.LEASE_TERMINAL
                "renewIPC" -> Reason.RENEW_FAILED
                "open", "openIPC" -> Reason.OPEN_FAILED
                "convert" -> Reason.SESSION_UNAVAILABLE
                else -> Reason.ROOT_FAILED
            }
            assertThat(state.failure.reason).isEqualTo(expected)
            val connection = fixture.bindings.connections.single()
            assertThat(connection.armCalls).isAtMost(1)
            assertThat(connection.openCalls).isAtMost(1)
            assertThat(connection.adds).isEqualTo(0)
            assertThat(connection.wRegistered || connection.gRegistered).isFalse()
            val calls = connection.armCalls + connection.openCalls
            fixture.bindings.advance(5_000L)
            fixture.pump()
            assertThat(connection.armCalls + connection.openCalls).isEqualTo(calls)
            assertThat(fixture.controller.state.value).isInstanceOf(State.Unavailable::class.java)
        }
    }

    @Test
    fun ioMainAndTimeoutRejectionsCannotLeaveHealthyStarting() {
        for (scheduler in listOf("io", "main", "timeout")) {
            val fixture = Fixture()
            fixture.bindings.rejectNextIO = scheduler == "io"
            fixture.bindings.rejectMain = scheduler == "main"
            fixture.bindings.rejectTimeout = scheduler == "timeout"
            fixture.controller.start()
            fixture.pump()
            assertThat((fixture.controller.state.value as State.Unavailable).failure.reason).isEqualTo(Reason.POST_REJECTED)
            assertThat(fixture.bindings.rootCreations).isEqualTo(0)
        }
    }

    @Test
    fun actualRootPostRejectionOrDieFailureRemainsVisibleWithoutSkippingWAndG() {
        for (rejectPost in listOf(true, false)) {
            val fixture = Fixture()
            val connection = fixture.attached()
            connection.nativeRoot.rejectPost = rejectPost
            connection.nativeRoot.failDie = !rejectPost
            fixture.closeAndObserve()
            val cleanup = (fixture.controller.state.value as State.Closed).cleanup
            assertThat(cleanup.rootState).isEqualTo(HostRootLifetime.State.CLEANUP_FAILED)
            assertThat(cleanup.rootFailure).isNotNull()
            assertThat(cleanup.issues).isNotEmpty()
            assertThat(connection.releaseCalls + connection.closeCalls).isEqualTo(2)
            assertThat(connection.nativeRoot.releases).isEqualTo(0)
        }
    }

    @Test
    fun deathLinkCompletingAfterCancellationIsUnlinkedAndCannotBootstrap() {
        val fixture = Fixture()
        fixture.bindings.onConnection = { connection ->
            connection.wEndpoint.onLink = {
                fixture.controller.close()
                fixture.bindings.drainWorkers()
            }
        }
        fixture.controller.start()
        fixture.pump()
        val connection = fixture.bindings.connections.single()
        assertThat(connection.wEndpoint.recipients).isEmpty()
        assertThat(connection.armCalls + connection.openCalls).isEqualTo(0)
        assertThat(fixture.controller.state.value).isInstanceOf(State.Closed::class.java)
    }

    @Test
    fun attachedMainStallCannotBeRenewedByQueuedWorkerProgress() {
        val fixture = Fixture()
        val connection = fixture.attached()
        fixture.bindings.advance(50_500L, runMain = false)
        repeat(100) {
            fixture.bindings.execute(Runnable {
                assertThat(connection.broker.ownerProcessId()).isEqualTo(fixture.bindings.hostPid)
            })
            fixture.bindings.drainWorkers()
        }
        assertThat(connection.renewCalls).isEqualTo(1)
        assertThat(connection.armCalls + connection.openCalls).isEqualTo(2)
        connection.wEndpoint.die()
        fixture.pump()
        assertThat((fixture.controller.state.value as State.Unavailable).failure.reason).isEqualTo(Reason.BINDING_LOST)
        assertThat(connection.renewCalls).isEqualTo(1)
    }

    @Test
    fun attachedRootStallWithdrawsHostRenewalWhileMainAndManagedProgressUntilWatchdogExpiry() {
        val fixture = Fixture()
        val bindings = fixture.bindings
        val watchdog = GestureLeaseState { bindings.now }
        bindings.onConnection = { connection -> connection.onRenew = { watchdog.renew().activeDeadlineMs } }
        val connection = fixture.attached()
        watchdog.beginManagedTracking()
        val interval = GestureLeaseState.MAIN_HEARTBEAT_MS
        bindings.advance(interval)
        assertThat(connection.renewTimes).containsExactly(0L, interval).inOrder()
        val leaseEnd = watchdog.snapshot().hostDeadlineMs
        assertThat(leaseEnd).isEqualTo(interval + GestureLeaseState.LEASE_MS)
        bindings.pauseRoot = true
        repeat((GestureLeaseState.LEASE_MS / interval).toInt()) {
            var mainRan = false
            bindings.postMain(MainToken(), interval, Runnable { mainRan = true })
            bindings.advance(interval)
            assertThat(mainRan).isTrue()
            assertThat(connection.renewCalls).isEqualTo(2)
            if (bindings.now < leaseEnd) {
                val managed = requireNotNull(watchdog.renewManaged())
                assertThat(managed.activeDeadlineMs).isEqualTo(leaseEnd)
                assertThat(requireNotNull(managed.managedMainDeadlineMs)).isGreaterThan(leaseEnd)
            }
        }
        assertThat(bindings.rootTasks).hasSize(1)
        val expired = watchdog.snapshot()
        assertThat(expired.closeReason).isEqualTo(GestureLeaseState.CloseReason.EXPIRED)
        assertThat(expired.hostDeadlineMs).isEqualTo(leaseEnd)
        assertThat(requireNotNull(expired.managedMainDeadlineMs)).isGreaterThan(leaseEnd)

        // Deliver the Binder death that W's actual watchdog retirement would cause.
        connection.onClose = {
            assertThat(connection.root?.state).isEqualTo(HostRootLifetime.State.CLOSE_PENDING)
        }
        connection.wEndpoint.die()
        bindings.drainWorkers()
        val terminal = fixture.controller.state.value as State.Unavailable
        assertThat(terminal.failure.reason).isEqualTo(Reason.BINDING_LOST)
        assertThat(terminal.cleanup.rootFact).isEqualTo(RootFact.OBSERVED)
        assertThat(terminal.cleanup.rootState).isEqualTo(HostRootLifetime.State.CLOSE_PENDING)
        assertThat(connection.releaseCalls).isEqualTo(0)
        assertThat(connection.closeCalls).isEqualTo(1)
        assertThat(connection.nativeRoot.dieCalls + connection.nativeRoot.releases).isEqualTo(0)
        assertThat(GestureActivationState.rootInputGone(terminal)).isFalse()

        bindings.pauseRoot = false
        fixture.pump()
        assertThat(connection.renewCalls).isEqualTo(2)
        assertThat(connection.nativeRoot.dieCalls).isEqualTo(1)
        assertThat(connection.nativeRoot.releases).isEqualTo(1)
        assertThat(GestureActivationState.rootInputGone(fixture.controller.state.value)).isTrue()
    }

    @Test
    fun rootOrMainDelayAtFreshnessCutoffCannotRenewAnOtherwiseLiveEpoch() {
        for (delayMain in listOf(false, true)) {
            val fixture = Fixture()
            val connection = fixture.attached()
            val bindings = fixture.bindings
            val interval = GestureLeaseState.MAIN_HEARTBEAT_MS
            bindings.pauseRoot = true
            bindings.advance(interval)
            if (delayMain) {
                bindings.pauseRoot = false
                bindings.drainRoot()
                assertThat(bindings.main).hasSize(1)
            }
            bindings.advance(interval, runMain = !delayMain)
            bindings.pauseRoot = false
            bindings.drainRoot()
            if (!delayMain) assertThat(bindings.main).isEmpty()
            bindings.mainReady()
            assertThat(connection.renewCalls).isEqualTo(1)
            assertThat(bindings.main).isEmpty()
            assertThat(bindings.rootTasks).isEmpty()
            assertThat(fixture.controller.state.value).isInstanceOf(State.Attached::class.java)
            fixture.closeAndObserve()
        }
    }

    @Test
    fun invalidRegressedOrEqualMainClockCannotUseARootAcknowledgement() {
        for (invalidClock in listOf<(Long) -> Long>({ -1L }, { it - 1L }, { it })) {
            val fixture = Fixture()
            val connection = fixture.attached()
            val bindings = fixture.bindings
            bindings.pauseRoot = true
            bindings.advance(GestureLeaseState.MAIN_HEARTBEAT_MS)
            bindings.pauseRoot = false
            bindings.drainRoot()
            val acknowledgement = bindings.main.single()
            bindings.elapsedNanosOverride = invalidClock(bindings.elapsedRealtimeNanos())
            bindings.mainReady()
            assertThat(connection.renewCalls).isEqualTo(1)
            bindings.elapsedNanosOverride = null
            bindings.main.add(acknowledgement)
            bindings.mainReady()
            assertThat(connection.renewCalls).isEqualTo(1)
            assertThat(bindings.main).isEmpty()
            fixture.closeAndObserve()
        }
    }

    @Test
    fun oldHeartbeatTakenBeforeCancellationCannotRenewAfterCloseOrInAReplacementEpoch() {
        for (acknowledgementQueued in listOf(false, true)) {
            val fixture = Fixture()
            val old = fixture.attached()
            val bindings = fixture.bindings
            bindings.pauseRoot = true
            bindings.advance(GestureLeaseState.MAIN_HEARTBEAT_MS)
            val request = bindings.rootTasks.single()
            bindings.pauseRoot = false
            val acknowledgement = if (acknowledgementQueued) {
                bindings.drainRoot()
                bindings.main.single()
            } else null
            fun deliverTakenCallback() {
                if (acknowledgement == null) bindings.rootTasks.add(request) else bindings.main.add(acknowledgement)
                bindings.drainRoot()
                bindings.mainReady()
            }

            fixture.controller.close()
            fixture.pump()
            deliverTakenCallback()
            assertThat(old.renewCalls).isEqualTo(1)
            assertThat(fixture.controller.state.value).isInstanceOf(State.Closed::class.java)
            val fresh = fixture.attached()
            val freshState = fixture.controller.state.value
            deliverTakenCallback()
            assertThat(old.renewCalls).isEqualTo(1)
            assertThat(fresh.renewCalls).isEqualTo(1)
            assertThat(fixture.controller.state.value).isEqualTo(freshState)
            bindings.advance(GestureLeaseState.MAIN_HEARTBEAT_MS)
            assertThat(fresh.renewCalls).isEqualTo(2)
            assertThat(old.renewCalls).isEqualTo(1)
            fixture.closeAndObserve()
        }
    }

    @Test
    fun cleanupDispatchRejectionIsVisibleWithoutSkippingOtherOwnedRetirement() {
        val fixture = Fixture()
        val connection = fixture.attached()
        fixture.bindings.rejectNextIO = true
        fixture.closeAndObserve()
        val cleanup = (fixture.controller.state.value as State.Closed).cleanup
        assertThat(cleanup.issues.map { it.cause?.message }).contains("IO rejected W_RELEASE")
        assertThat(connection.releaseCalls).isEqualTo(0)
        assertThat(connection.closeCalls).isEqualTo(1)
        assertThat(connection.removeCalls).isEqualTo(1)
        assertThat(connection.unbindCalls).isEqualTo(1)
        assertThat(connection.nativeRoot.releases).isEqualTo(1)
        assertThat(cleanup.rootState).isEqualTo(HostRootLifetime.State.CLOSED)
    }

    @Test
    fun invalidReturnedEndpointsAndUnpinnedOwnerFailClosedBeforeRoot() {
        for (bad in listOf("W", "G", "lifetime", "missingLifetime", "lease", "S1", "owner")) {
            val fixture = Fixture()
            fixture.bindings.onConnection = { connection ->
                when (bad) {
                    "W" -> connection.wEndpoint.descriptor = "wrong"
                    "G" -> connection.gEndpoint.descriptor = "wrong"
                    "lifetime" -> connection.lifetime.descriptor = "wrong"
                    "missingLifetime" -> connection.lifetimeAvailable = false
                    "lease" -> connection.lease.alive = false
                    "S1" -> connection.sessionEndpoint.descriptor = "wrong"
                    "owner" -> connection.pinOwnerDuringOpen = false
                }
            }
            fixture.controller.start()
            fixture.pump()
            val expected = when (bad) {
                "W", "G" -> Reason.INVALID_PEER
                "lifetime", "missingLifetime" -> Reason.INVALID_MANAGED_IDENTITY
                "lease" -> Reason.ARM_FAILED
                else -> Reason.OPEN_FAILED
            }
            assertThat((fixture.controller.state.value as State.Unavailable).failure.reason).isEqualTo(expected)
            assertThat(fixture.bindings.rootCreations).isEqualTo(0)
            val connection = fixture.bindings.connections.single()
            assertThat(connection.wRegistered || connection.gRegistered).isFalse()
        }
    }

    @Test
    fun stateFlowCollectorCanStopOnAttachedWithoutRevivalOrCleanupReceiptRegression() {
        val fixture = Fixture()
        var stopped = false
        val revisions = mutableListOf<Long>()
        val observer = CoroutineScope(Dispatchers.Unconfined).launch {
            fixture.controller.state.collect { state ->
                if (state is State.Attached && !stopped) {
                    stopped = true
                    fixture.controller.close()
                }
                if (state is State.Closed && state.epoch != 0L) revisions.add(state.cleanup.revision)
            }
        }
        try {
            fixture.controller.start()
            fixture.pump()
            fixture.bindings.advance(GestureLeaseState.MAIN_HEARTBEAT_MS)
            fixture.pump()
            assertThat(stopped).isTrue()
            assertThat(fixture.controller.state.value).isInstanceOf(State.Closed::class.java)
            assertThat(revisions.zipWithNext().all { it.first <= it.second }).isTrue()
            val connection = fixture.bindings.connections.single()
            assertThat(connection.armCalls + connection.openCalls).isEqualTo(2)
            assertThat(connection.nativeRoot.releases).isEqualTo(1)
        } finally { observer.cancel() }
    }

    // shortcut: proxy isBinderAlive only, replace when a kernel Binder death fixture exists.
    @Test
    fun capturedWatchdogReleaseIsIdempotentOnlyForItsOwnDeathAndPreservesIssues() {
        for (mode in listOf("already-dead", "died-during-release", "live-dead-object", "security", "dead-security", "other", "unexpected-death")) {
            val fixture = Fixture()
            val connection = fixture.attached()
            val binderCalls = connection.watchdogBinderCalls
            val releaseError = when (mode) {
                "died-during-release", "live-dead-object" -> DeadObjectException()
                "security", "dead-security" -> SecurityException("release denied")
                "other" -> IllegalStateException("release rejected")
                else -> null
            }
            // Changing asBinder after admission must not replace the captured epoch endpoint.
            val foreign = Endpoint(IGestureLeaseService.DESCRIPTOR)
            foreign.alive = mode != "live-dead-object"
            connection.watchdogBinder = foreign.binder
            when (mode) {
                "already-dead" -> connection.wEndpoint.alive = false
                "unexpected-death" -> connection.wEndpoint.die()
                else -> connection.onRelease = {
                    if (mode == "died-during-release" || mode == "dead-security") connection.wEndpoint.alive = false
                    releaseError?.let { throw it }
                }
            }
            fixture.controller.close()
            fixture.controller.close()
            fixture.pump()
            val state = fixture.controller.state.value
            assertThat(state).isInstanceOf(if (mode == "unexpected-death") State.Unavailable::class.java else State.Closed::class.java)
            val cleanup = when (state) {
                is State.Closed -> {
                    assertThat(state.reason).isEqualTo(Reason.STOPPED)
                    state.cleanup
                }
                is State.Unavailable -> {
                    assertThat(mode).isEqualTo("unexpected-death")
                    assertThat(state.failure.reason).isEqualTo(Reason.BINDING_LOST)
                    state.cleanup
                }
                else -> error("Expected terminal state: $state")
            }
            assertThat(connection.watchdogBinderCalls).isEqualTo(binderCalls)
            assertThat(connection.releaseCalls).isEqualTo(if (mode == "already-dead" || mode == "unexpected-death") 0 else 1)
            assertThat(connection.closeCalls).isEqualTo(1)
            assertThat(connection.nativeRoot.dieCalls).isEqualTo(1)
            assertThat(cleanup.rootState).isEqualTo(HostRootLifetime.State.CLOSED)
            assertThat(cleanup.pending).isEmpty()
            if (mode in listOf("live-dead-object", "security", "dead-security", "other")) {
                assertThat(cleanup.issues.map { it.detail }).containsExactly("W_RELEASE failed")
                assertThat(cleanup.issues.single().reason).isEqualTo(Reason.CLEANUP_FAILED)
                assertThat(cleanup.issues.single().cause).isSameInstanceAs(releaseError)
            } else {
                assertThat(cleanup.issues).isEmpty()
            }
        }
    }

    @Test
    fun watchdogReleaseRetainsFatalCauseAsVisibleCleanupIssue() {
        val fixture = Fixture()
        val connection = fixture.attached()
        val fatal = LinkageError("fatal release")
        connection.onRelease = { throw fatal }
        fixture.controller.close()
        fixture.bindings.drainWorkers()
        fixture.bindings.drainRoot()
        val state = fixture.controller.state.value
        assertThat(state).isInstanceOf(State.Closed::class.java)
        val cleanup = (state as State.Closed).cleanup
        assertThat(cleanup.pending).isEmpty()
        assertThat(cleanup.issues.map { it.detail }).containsExactly("W_RELEASE failed")
        assertThat(cleanup.issues.single().cause).isSameInstanceAs(fatal)
        assertThat(cleanup.rootState).isEqualTo(HostRootLifetime.State.CLOSED)
        assertThat(connection.releaseCalls).isEqualTo(1)
    }

    @Test
    fun retirementTraceIsBoundedAndSnapshotsPreserveReservationOrderAndDrops() {
        val trace = RetirementTrace()
        val points = Point.entries
        repeat(RetirementTrace.CAPACITY + 7) { trace.mark(points[it % points.size]) }
        val snapshot = trace.snapshot()
        assertThat(snapshot.marks.map { it.point }).containsExactlyElementsIn(
            (0 until RetirementTrace.CAPACITY).map { points[it % points.size] },
        ).inOrder()
        assertThat(snapshot.marks.map { it.threadId }.distinct()).containsExactly(Thread.currentThread().id)
        assertThat(snapshot.marks.all { it.elapsedMs >= 0L }).isTrue()
        assertThat(snapshot.inFlight).isEqualTo(0)
        assertThat(snapshot.dropped).isEqualTo(7L)
        trace.mark(Point.TERMINAL_CAS)
        assertThat(snapshot.dropped).isEqualTo(7L)
        assertThat(trace.snapshot().dropped).isEqualTo(8L)
        assertThat(trace.snapshot().marks).hasSize(RetirementTrace.CAPACITY)
    }

    @Test
    fun optionalTraceUsesActualControllerAndRootSeamsWithoutChangingDefaultCleanup() {
        val disabled = Fixture()
        assertThat(disabled.bindings.retirementTrace).isNull()
        val ordinary = disabled.attached()
        disabled.closeAndObserve()
        assertThat(ordinary.releaseCalls).isEqualTo(1)
        assertThat((disabled.controller.state.value as State.Closed).cleanup.issues).isEmpty()

        val trace = RetirementTrace()
        val fixture = Fixture(trace)
        val connection = fixture.attached()
        connection.wEndpoint.die()
        fixture.pump()
        val state = fixture.controller.state.value as State.Unavailable
        assertThat(state.failure.reason).isEqualTo(Reason.BINDING_LOST)
        assertThat(state.cleanup.issues).isEmpty()
        val snapshot = trace.snapshot()
        val points = snapshot.marks.map { it.point }
        assertThat(points.count { it == Point.TERMINAL_CAS }).isEqualTo(1)
        assertThat(points).containsAtLeast(
            Point.DEATH_DISPATCH_ENTER, Point.DEATH_DISPATCH_EXIT,
            Point.TERMINAL_PUBLICATION_ENTER, Point.TERMINAL_PUBLICATION_EXIT,
            Point.W_RELEASE_DISPATCH_ENTER, Point.W_RELEASE_DISPATCH_EXIT,
            Point.G_CLOSE_DISPATCH_ENTER, Point.G_CLOSE_DISPATCH_EXIT,
            Point.ROOT_REQUEST_DISPATCH_ENTER, Point.ROOT_REQUEST_DISPATCH_EXIT,
        )
        val ordered = listOf(Point.TERMINAL_CAS, Point.ROOT_CLOSE_CAS, Point.ROOT_OWNER_POST_ENTER,
            Point.ROOT_OWNER_POST_EXIT, Point.ROOT_OWNER_CALLBACK_ENTER, Point.DIE_ENTER, Point.DIE_EXIT,
            Point.CONTEXT_RELEASE_ENTER, Point.CONTEXT_RELEASE_EXIT)
        assertThat(ordered.map { points.indexOf(it) }.zipWithNext().all { (before, after) -> before >= 0 && before < after }).isTrue()
        assertThat(snapshot.dropped).isEqualTo(0L)
        assertThat(snapshot.inFlight).isEqualTo(0)
    }

    // shortcut: proxy isBinderAlive only, replace when a kernel Binder death fixture exists.
    @Test
    fun capturedManagedEndpointDeathSkipsOrAcceptsCloseAndLiveErrorsStayVisible() {
        for (mode in listOf("already-dead", "died-during-close", "live-dead-object", "other-failure", "live-die")) {
            val fixture = Fixture()
            val connection = fixture.attached()
            when (mode) {
                "already-dead" -> connection.gEndpoint.alive = false
                "died-during-close" -> connection.onClose = {
                    connection.gEndpoint.alive = false
                    throw DeadObjectException()
                }
                "live-dead-object" -> connection.onClose = { throw DeadObjectException() }
                "other-failure" -> connection.closeFailure = true
                "live-die" -> connection.gEndpoint.die()
            }
            if (mode == "live-die") {
                fixture.pump()
                fixture.bindings.advance(GestureLeaseState.MAIN_HEARTBEAT_MS)
                fixture.pump()
            } else {
                fixture.closeAndObserve()
            }
            val state = fixture.controller.state.value
            val cleanup = when (state) {
                is State.Closed -> state.cleanup
                is State.Unavailable -> state.cleanup
                else -> error("Expected a terminal state, was $state")
            }
            val gClose = cleanup.issues.filter { it.detail == "G_CLOSE failed" }
            assertThat(GestureActivationState.canRebind(state)).isEqualTo(
                mode == "already-dead" || mode == "died-during-close" || mode == "live-die",
            )
            if (mode == "live-die") {
                val unavailable = state as State.Unavailable
                assertThat(unavailable.failure.reason).isEqualTo(Reason.BINDING_LOST)
                assertThat(connection.closeCalls).isEqualTo(0)
                assertThat(gClose).isEmpty()
                assertThat(cleanup.rootState).isEqualTo(HostRootLifetime.State.CLOSED)
            } else {
                val closed = state as State.Closed
                assertThat(closed.reason).isEqualTo(Reason.STOPPED)
                assertThat(cleanup.rootState).isEqualTo(HostRootLifetime.State.CLOSED)
                when (mode) {
                    "already-dead" -> {
                        assertThat(connection.closeCalls).isEqualTo(0)
                        assertThat(gClose).isEmpty()
                        assertThat(cleanup.issues).isEmpty()
                    }
                    "died-during-close" -> {
                        assertThat(connection.closeCalls).isEqualTo(1)
                        assertThat(gClose).isEmpty()
                        assertThat(cleanup.issues).isEmpty()
                    }
                    "live-dead-object" -> {
                        assertThat(connection.closeCalls).isEqualTo(1)
                        assertThat(gClose.map { it.reason }).containsExactly(Reason.CLEANUP_FAILED)
                        assertThat(gClose.single().cause).isInstanceOf(DeadObjectException::class.java)
                    }
                    else -> {
                        assertThat(connection.closeCalls).isEqualTo(1)
                        assertThat(gClose.map { it.reason }).containsExactly(Reason.CLEANUP_FAILED)
                        assertThat(gClose.single().cause?.message).isEqualTo("G close failed")
                    }
                }
            }
        }
    }

    @Test
    fun stalledMainDoesNotPulseWhileRootCloseRunsAndStaleRootWorkStaysClosed() {
        val stalled = Fixture()
        val connection = stalled.attached()
        val pulses = connection.renewCalls
        connection.nativeRoot.onDie = { assertThat(stalled.bindings.ownerStarted).isTrue() }
        stalled.bindings.pauseMain = true
        connection.wEndpoint.die()
        stalled.bindings.drainWorkers()
        stalled.bindings.drainRoot()
        assertThat(connection.renewCalls).isEqualTo(pulses)
        assertThat(connection.nativeRoot.dieCalls).isEqualTo(1)
        assertThat(connection.root?.state).isEqualTo(HostRootLifetime.State.CLOSED)
        assertThat(stalled.bindings.postRoot(RootToken(), 0L, Runnable {})).isTrue()
        assertThat(stalled.bindings.rootTasks).isNotEmpty()
        stalled.bindings.pauseMain = false
        stalled.bindings.advance(1_000L)
        assertThat(connection.renewCalls).isEqualTo(pulses)

        val healthy = Fixture()
        val healthyConnection = healthy.attached()
        val healthyPulses = healthyConnection.renewCalls
        healthy.bindings.advance(1_000L)
        assertThat(healthyConnection.renewCalls).isGreaterThan(healthyPulses)

        val queued = Fixture()
        queued.bindings.pauseRoot = true
        assertThat(queued.controller.start()).isTrue()
        repeat(8) {
            queued.bindings.drainWorkers()
            queued.bindings.mainReady()
        }
        assertThat(queued.bindings.rootTasks).isNotEmpty()
        assertThat(queued.bindings.rootCreations).isEqualTo(0)
        val queuedConnection = queued.bindings.connections.single()
        val queuedPulses = queuedConnection.renewCalls
        queued.controller.close()
        queued.bindings.drainWorkers()
        queued.bindings.pauseRoot = false
        queued.bindings.drainRoot()
        queued.bindings.advance(1_000L)
        assertThat(queued.bindings.rootCreations).isEqualTo(0)
        assertThat(queuedConnection.renewCalls).isEqualTo(queuedPulses)
        assertThat(queued.controller.state.value).isInstanceOf(State.Closed::class.java)
        assertThat(queued.controller.state.value).isNotInstanceOf(State.Attached::class.java)

        val late = Fixture()
        late.bindings.onRootFactory = {
            late.controller.close()
            late.bindings.drainWorkers()
        }
        late.controller.start()
        late.pump()
        val lateConnection = late.bindings.connections.single()
        val latePulses = lateConnection.renewCalls
        assertThat(lateConnection.root?.state).isEqualTo(HostRootLifetime.State.CLOSED)
        assertThat(lateConnection.adds).isEqualTo(0)
        assertThat(late.controller.state.value).isNotInstanceOf(State.Attached::class.java)
        late.bindings.advance(1_000L)
        assertThat(lateConnection.renewCalls).isEqualTo(latePulses)
    }


    @Test
    fun cancelRootBeforePostDoesNotStartOwnerQueue() {
        val bindings = FakeBindings()
        bindings.cancelRoot(RootToken())
        assertThat(bindings.ownerStarted).isFalse()
        assertThat(bindings.rootTasks).isEmpty()
        val queued = RootToken()
        assertThat(bindings.postRoot(queued, 0L, Runnable {})).isTrue()
        assertThat(bindings.ownerStarted).isTrue()
        val sameQueue = bindings.rootTasks
        assertThat(bindings.postRoot(RootToken(), 0L, Runnable {})).isTrue()
        assertThat(bindings.rootTasks).isSameInstanceAs(sameQueue)
        bindings.cancelRoot(queued)
        assertThat(bindings.rootTasks).hasSize(1)
    }

    @Test
    fun terminalPublicationReentryRetiresQueuedRootWhileMainPaused() {
        val trace = RetirementTrace()
        val fixture = Fixture(trace)
        val connection = fixture.attached()
        val pulses = connection.renewCalls
        fixture.bindings.pauseMain = true
        var reentered = false
        // Unconfined collector resumes inside StateFlow publication, before peer cleanup is queued.
        val observer = CoroutineScope(Dispatchers.Unconfined).launch {
            fixture.controller.state.collect { state ->
                if (reentered || state !is State.Closed || state.reason != Reason.STOPPED) return@collect
                reentered = true
                assertThat(connection.root?.state).isEqualTo(HostRootLifetime.State.CLOSE_PENDING)
                assertThat(fixture.bindings.pauseMain).isTrue()
                assertThat(connection.nativeRoot.dieCalls).isEqualTo(0)
                fixture.bindings.drainRoot()
                assertThat(connection.root?.state).isEqualTo(HostRootLifetime.State.CLOSED)
                assertThat(connection.nativeRoot.dieCalls).isEqualTo(1)
                assertThat(connection.releaseCalls + connection.closeCalls).isEqualTo(0)
                assertThat(fixture.bindings.pauseMain).isTrue()
            }
        }
        try {
            fixture.controller.close()
            assertThat(reentered).isTrue()
            assertThat(connection.nativeRoot.dieCalls).isEqualTo(1)
            assertThat(connection.renewCalls).isEqualTo(pulses)
            fixture.bindings.drainWorkers()
            assertThat(connection.releaseCalls).isEqualTo(1)
            assertThat(connection.closeCalls).isEqualTo(1)
            assertThat(connection.renewCalls).isEqualTo(pulses)
            val points = trace.snapshot().marks.map { it.point }
            val posted = points.indexOf(Point.ROOT_OWNER_POST_EXIT)
            val published = points.indexOf(Point.TERMINAL_PUBLICATION_ENTER)
            val release = points.indexOf(Point.W_RELEASE_DISPATCH_ENTER)
            assertThat(posted).isAtLeast(0)
            assertThat(published).isGreaterThan(posted)
            assertThat(release).isGreaterThan(published)
            assertThat(trace.snapshot().dropped).isEqualTo(0L)
        } finally { observer.cancel() }
    }

    @Test
    fun rootLaneTerminalDispatchesWatchdogAndManagedCleanupBeforeBlockedDie() {
        val trace = RetirementTrace()
        val fixture = Fixture(trace)
        val connection = fixture.attached()
        connection.nativeRoot.onDie = {
            assertThat(connection.releaseCalls).isEqualTo(0)
            assertThat(connection.closeCalls).isEqualTo(0)
            fixture.bindings.drainWorkers()
            assertThat(connection.releaseCalls).isEqualTo(1)
            assertThat(connection.closeCalls).isEqualTo(1)
        }
        fixture.bindings.lane = Lane.ROOT
        fixture.controller.close()
        assertThat(connection.nativeRoot.dieCalls).isEqualTo(0)
        assertThat(connection.root?.state).isEqualTo(HostRootLifetime.State.CLOSE_PENDING)
        assertThat(fixture.bindings.rootTasks).isNotEmpty()
        fixture.bindings.drainRoot()
        assertThat(connection.nativeRoot.dieCalls).isEqualTo(1)
        assertThat(connection.root?.state).isEqualTo(HostRootLifetime.State.CLOSED)
        fixture.controller.close()
        fixture.bindings.drainRoot()
        assertThat(connection.nativeRoot.dieCalls).isEqualTo(1)
        val points = trace.snapshot().marks.map { it.point }
        val posted = points.indexOf(Point.ROOT_OWNER_POST_EXIT)
        val release = points.indexOf(Point.W_RELEASE_DISPATCH_ENTER)
        val managed = points.indexOf(Point.G_CLOSE_DISPATCH_ENTER)
        val die = points.indexOf(Point.DIE_ENTER)
        assertThat(posted).isAtLeast(0)
        assertThat(release).isGreaterThan(posted)
        assertThat(managed).isGreaterThan(posted)
        assertThat(die).isGreaterThan(release)
        assertThat(die).isGreaterThan(managed)
        assertThat(trace.snapshot().dropped).isEqualTo(0L)
    }

    @Test
    fun earlyCloseDoesNotReviveStaleQueuedOrLateCreatedRoots() {
        val queued = Fixture()
        queued.bindings.pauseRoot = true
        assertThat(queued.controller.start()).isTrue()
        repeat(8) {
            queued.bindings.drainWorkers()
            queued.bindings.mainReady()
        }
        assertThat(queued.bindings.rootCreations).isEqualTo(0)
        assertThat(queued.bindings.rootTasks).isNotEmpty()
        var drainedDuringPublication = false
        val queuedObserver = CoroutineScope(Dispatchers.Unconfined).launch {
            queued.controller.state.collect { state ->
                if (drainedDuringPublication || state !is State.Closed || state.reason != Reason.STOPPED) return@collect
                drainedDuringPublication = true
                queued.bindings.pauseRoot = false
                queued.bindings.drainRoot()
                val connection = queued.bindings.connections.single()
                assertThat(queued.bindings.rootCreations).isEqualTo(0)
                assertThat(connection.adds).isEqualTo(0)
                assertThat(connection.root?.state).isNotEqualTo(HostRootLifetime.State.ATTACHED)
                assertThat(queued.controller.state.value).isNotInstanceOf(State.Attached::class.java)
            }
        }
        try {
            queued.controller.close()
            assertThat(drainedDuringPublication).isTrue()
            queued.bindings.pauseRoot = false
            queued.pump()
            val queuedConnection = queued.bindings.connections.single()
            val queuedPulses = queuedConnection.renewCalls
            assertThat(queued.bindings.rootCreations).isEqualTo(0)
            assertThat(queuedConnection.adds).isEqualTo(0)
            assertThat(queued.controller.state.value).isInstanceOf(State.Closed::class.java)
            queued.bindings.advance(1_000L)
            assertThat(queuedConnection.renewCalls).isEqualTo(queuedPulses)
            assertThat(queued.controller.state.value).isNotInstanceOf(State.Attached::class.java)
        } finally { queuedObserver.cancel() }

        val late = Fixture()
        late.bindings.onRootFactory = {
            late.controller.close()
            late.bindings.drainWorkers()
            late.bindings.drainRoot()
        }
        late.controller.start()
        late.pump()
        val lateConnection = late.bindings.connections.single()
        assertThat(lateConnection.adds).isEqualTo(0)
        assertThat(lateConnection.root?.isCloseRequested).isTrue()
        assertThat(lateConnection.root?.state).isEqualTo(HostRootLifetime.State.CLOSED)
        assertThat(late.controller.state.value).isNotInstanceOf(State.Attached::class.java)
        val latePulses = lateConnection.renewCalls
        late.bindings.advance(1_000L)
        assertThat(lateConnection.renewCalls).isEqualTo(latePulses)
        assertThat(lateConnection.adds).isEqualTo(0)
    }

    @Test
    fun rejectedEnqueueCloseDuringPrepareStaysVisibleAfterTeardownWithoutBlockingPeers() {
        val trace = RetirementTrace()
        val fixture = Fixture(trace)
        fixture.bindings.onConnection = { connection ->
            connection.nativeRoot.onPrepare = {
                connection.nativeRoot.rejectPost = true
                fixture.controller.close()
                val rejected = connection.root?.failure
                assertThat(rejected).isInstanceOf(RejectedExecutionException::class.java)
                assertThat(rejected?.message).isEqualTo("Owner Looper rejected root cleanup")
                assertThat(connection.root?.state).isEqualTo(HostRootLifetime.State.CLEANUP_FAILED)
                assertThat(connection.nativeRoot.dieCalls).isEqualTo(0)
                assertThat(connection.releaseCalls).isEqualTo(0)
                assertThat(connection.closeCalls).isEqualTo(0)
                assertThat(fixture.bindings.workers).isNotEmpty()
                val closed = fixture.controller.state.value as State.Closed
                assertThat(closed.cleanup.issues.map { it.cause }).contains(rejected)
            }
        }
        fixture.controller.start()
        fixture.pump()
        val connection = fixture.bindings.connections.single()
        val rejected = connection.root?.failure
        assertThat(rejected).isInstanceOf(RejectedExecutionException::class.java)
        assertThat(connection.root?.state).isEqualTo(HostRootLifetime.State.CLEANUP_FAILED)
        assertThat(connection.nativeRoot.dieCalls).isEqualTo(1)
        assertThat(connection.nativeRoot.releases).isEqualTo(1)
        assertThat(connection.releaseCalls).isEqualTo(1)
        assertThat(connection.closeCalls).isEqualTo(1)
        val closed = fixture.controller.state.value as State.Closed
        assertThat(closed.cleanup.rootState).isEqualTo(HostRootLifetime.State.CLEANUP_FAILED)
        assertThat(closed.cleanup.rootFailure).isSameInstanceAs(rejected)
        val incomplete = closed.cleanup.issues.filter { it.detail == "Actual root cleanup incomplete" }
        assertThat(incomplete).hasSize(1)
        assertThat(incomplete.single().cause).isSameInstanceAs(rejected)
        val points = trace.snapshot().marks.map { it.point }
        val posted = points.indexOf(Point.ROOT_OWNER_POST_EXIT)
        val published = points.indexOf(Point.TERMINAL_PUBLICATION_ENTER)
        val release = points.indexOf(Point.W_RELEASE_DISPATCH_ENTER)
        val die = points.indexOf(Point.DIE_ENTER)
        assertThat(posted).isAtLeast(0)
        assertThat(published).isGreaterThan(posted)
        assertThat(release).isGreaterThan(posted)
        assertThat(die).isGreaterThan(release)
    }

    @Test
    fun prepareFailureWithClosedOrClosingRootDoesNotInventPostRejection() {
        for (deferred in listOf(false, true)) {
            val fixture = Fixture()
            fixture.bindings.onConnection = { connection ->
                connection.nativeRoot.failPrepare = true
                connection.nativeRoot.deferDie = deferred
            }
            fixture.controller.start()
            fixture.pump()
            val state = fixture.controller.state.value as State.Unavailable
            val connection = fixture.bindings.connections.single()
            assertThat(state.failure.reason).isEqualTo(Reason.ROOT_FAILED)
            assertThat(state.cleanup.rootFailure).isSameInstanceAs(state.failure.cause)
            assertThat(state.cleanup.rootState).isEqualTo(HostRootLifetime.State.CLOSED)
            assertThat(state.cleanup.pending).isEmpty()
            assertThat(state.cleanup.issues).isEmpty()
            assertThat(connection.nativeRoot.dieCalls).isEqualTo(1)
            assertThat(connection.nativeRoot.releases).isEqualTo(1)
            assertThat(connection.releaseCalls).isEqualTo(1)
            assertThat(connection.closeCalls).isEqualTo(1)
        }
    }

    @Test
    fun queuedRootCloseStaysUnsafeUntilCallbackDefinitivelySkips() {
        val fixture = Fixture()
        fixture.bindings.pauseRoot = true
        assertThat(fixture.controller.start()).isTrue()
        repeat(8) {
            fixture.bindings.drainWorkers()
            fixture.bindings.mainReady()
        }
        assertThat(fixture.bindings.rootTasks).isNotEmpty()

        fixture.bindings.failCancelRoot = true
        fixture.controller.close()
        val intermediate = fixture.controller.state.value as State.Closed
        assertThat(intermediate.cleanup.rootFact).isEqualTo(RootFact.QUEUED)
        assertThat(intermediate.cleanup.rootState).isNull()
        assertThat(GestureActivationState.rootInputGone(intermediate)).isFalse()
        assertThat(fixture.bindings.rootCreations).isEqualTo(0)
        assertThat(intermediate.cleanup.issues.map { it.reason }).contains(Reason.CLEANUP_FAILED)
        assertThat(fixture.bindings.rootTasks).isNotEmpty()

        fixture.bindings.pauseRoot = false
        fixture.bindings.drainRoot()
        fixture.pump()

        val finalState = fixture.controller.state.value as State.Closed
        assertThat(finalState.cleanup.rootFact).isEqualTo(RootFact.ABSENT)
        assertThat(finalState.cleanup.rootState).isNull()
        assertThat(finalState.cleanup.pending).isEmpty()
        assertThat(fixture.bindings.rootCreations).isEqualTo(0)
        assertThat(GestureActivationState.rootInputGone(finalState)).isTrue()
    }

    @Test
    fun cancelRootWinsThenCallbackSkipsReachesAbsentImmediately() {
        val fixture = Fixture()
        fixture.bindings.pauseRoot = true
        assertThat(fixture.controller.start()).isTrue()
        repeat(8) {
            fixture.bindings.drainWorkers()
            fixture.bindings.mainReady()
        }
        assertThat(fixture.bindings.rootTasks).isNotEmpty()

        fixture.bindings.failCancelRoot = false
        fixture.controller.close()
        val terminal = fixture.controller.state.value as State.Closed
        assertThat(terminal.cleanup.rootFact).isEqualTo(RootFact.ABSENT)
        assertThat(terminal.cleanup.rootState).isNull()
        // Root absence is independent of the peer cleanup still queued on workers.
        assertThat(terminal.cleanup.pending).isNotEmpty()
        assertThat(fixture.bindings.rootTasks).isEmpty()
        assertThat(fixture.bindings.rootCreations).isEqualTo(0)
        assertThat(GestureActivationState.rootInputGone(terminal)).isTrue()

        fixture.bindings.pauseRoot = false
        fixture.bindings.drainRoot()
    }

    @Test
    fun closeDuringRootFactoryNeverReportsSafeWhileInFlightAndResolvesOnActualClosed() {
        val fixture = Fixture()
        var observedInFlightDuringFactory: State? = null
        fixture.bindings.onRootFactory = {
            fixture.controller.close()
            fixture.bindings.drainWorkers()
            observedInFlightDuringFactory = fixture.controller.state.value
        }

        assertThat(fixture.controller.start()).isTrue()
        fixture.pump()
        val connection = fixture.bindings.connections.single()

        val inFlight = requireNotNull(observedInFlightDuringFactory)
        val inFlightCleanup = (inFlight as State.Closed).cleanup
        assertThat(inFlightCleanup.rootFact).isEqualTo(RootFact.QUEUED)
        assertThat(inFlightCleanup.rootState).isNull()
        assertThat(GestureActivationState.rootInputGone(inFlight)).isFalse()

        val postPumpState = fixture.controller.state.value as State.Closed
        assertThat(postPumpState.cleanup.rootFact).isEqualTo(RootFact.OBSERVED)
        assertThat(postPumpState.cleanup.rootState).isEqualTo(HostRootLifetime.State.CLOSED)
        assertThat(connection.root?.state).isEqualTo(HostRootLifetime.State.CLOSED)
        assertThat(GestureActivationState.rootInputGone(postPumpState)).isTrue()
        assertThat(fixture.bindings.rootCreations).isEqualTo(1)
    }

    @Test
    fun closeWithDeferredDieReachesClosePendingUnsafeThenClosedSafe() {
        val fixture = Fixture()
        val connection = fixture.attached()
        connection.nativeRoot.deferDie = true

        fixture.controller.close()
        fixture.bindings.drainWorkers()
        fixture.bindings.mainReady()

        val inPending = fixture.controller.state.value as State.Closed
        assertThat(inPending.cleanup.rootFact).isEqualTo(RootFact.OBSERVED)
        assertThat(inPending.cleanup.rootState).isEqualTo(HostRootLifetime.State.CLOSE_PENDING)
        assertThat(GestureActivationState.rootInputGone(inPending)).isFalse()

        fixture.bindings.advance(GestureLeaseState.MAIN_HEARTBEAT_MS)
        fixture.pump()

        val closed = fixture.controller.state.value as State.Closed
        assertThat(closed.cleanup.rootFact).isEqualTo(RootFact.OBSERVED)
        assertThat(closed.cleanup.rootState).isEqualTo(HostRootLifetime.State.CLOSED)
        assertThat(GestureActivationState.rootInputGone(closed)).isTrue()
    }

    @Test
    fun rejectedOwnerCleanupPostWithAttachedRootStaysCleanupFailedAndNeverSafe() {
        val fixture = Fixture()
        val connection = fixture.attached()
        connection.nativeRoot.rejectPost = true

        fixture.closeAndObserve()

        val state = fixture.controller.state.value as State.Closed
        assertThat(state.cleanup.rootFact).isEqualTo(RootFact.OBSERVED)
        assertThat(state.cleanup.rootState).isEqualTo(HostRootLifetime.State.CLEANUP_FAILED)
        assertThat(state.cleanup.pending).isEmpty()
        assertThat(state.cleanup.issues.map { it.reason }).contains(Reason.CLEANUP_FAILED)
        assertThat(GestureActivationState.rootInputGone(state)).isFalse()
    }

    @Test
    fun preRootFailureAndRootPostRejectionConclusivelyNeverCreateAndResolveSafe() {
        val postRejectFixture = Fixture()
        postRejectFixture.bindings.rejectRootPost = true
        assertThat(postRejectFixture.controller.start()).isTrue()
        postRejectFixture.pump()

        val postRejectState = postRejectFixture.controller.state.value as State.Unavailable
        assertThat(postRejectState.failure.reason).isEqualTo(Reason.POST_REJECTED)
        assertThat(postRejectState.cleanup.rootFact).isEqualTo(RootFact.ABSENT)
        assertThat(postRejectState.cleanup.rootState).isNull()
        assertThat(postRejectFixture.bindings.rootCreations).isEqualTo(0)
        assertThat(GestureActivationState.rootInputGone(postRejectState)).isTrue()

        val preflightDenied = Fixture()
        preflightDenied.bindings.grant = Failure(Reason.PERMISSION_REQUIRED, "Shizuku permission not granted")
        assertThat(preflightDenied.controller.start()).isTrue()
        preflightDenied.pump()

        val deniedState = preflightDenied.controller.state.value as State.Unavailable
        assertThat(deniedState.failure.reason).isEqualTo(Reason.PERMISSION_REQUIRED)
        assertThat(deniedState.cleanup.rootFact).isEqualTo(RootFact.ABSENT)
        assertThat(deniedState.cleanup.rootState).isNull()
        assertThat(preflightDenied.bindings.rootCreations).isEqualTo(0)
        assertThat(GestureActivationState.rootInputGone(deniedState)).isTrue()

        val factoryFailFixture = Fixture()
        factoryFailFixture.bindings.rootFactoryFailure = true
        assertThat(factoryFailFixture.controller.start()).isTrue()
        factoryFailFixture.pump()

        val factoryFailState = factoryFailFixture.controller.state.value as State.Unavailable
        assertThat(factoryFailState.cleanup.rootFact).isEqualTo(RootFact.UNPROVED)
        assertThat(factoryFailState.cleanup.rootState).isNull()
        assertThat(GestureActivationState.rootInputGone(factoryFailState)).isFalse()
    }

    @Test
    fun inlineRootDispatcherRaceDoesNotExposeSafeUntilTerminalSettles() {
        val fixture = Fixture()
        fixture.bindings.inlineNextRootPost = true
        fixture.bindings.onRootFactory = {
            fixture.controller.close()
        }

        assertThat(fixture.controller.start()).isTrue()
        fixture.pump()

        val state = fixture.controller.state.value as State.Closed
        assertThat(state.cleanup.rootFact).isEqualTo(RootFact.OBSERVED)
        assertThat(state.cleanup.rootState).isEqualTo(HostRootLifetime.State.CLOSED)
        assertThat(GestureActivationState.rootInputGone(state)).isTrue()
    }

    @Test
    fun productionAdmissionDeniesBeforeAnyWindowAttemptAndAdmitsMatchedOwnerOnce() {
        // Denied permission with a failing contract probe: PERMISSION_REQUIRED, zero probe/owner/ADD.
        val denied = Fixture()
        denied.bindings.grant = Failure(Reason.PERMISSION_REQUIRED, "Shizuku permission must already be granted")
        denied.bindings.contractCheck = { error("denied grant must not probe contract") }
        assertThat(denied.controller.start()).isTrue()
        denied.pump()
        assertThat((denied.controller.state.value as State.Unavailable).failure.reason)
            .isEqualTo(Reason.PERMISSION_REQUIRED)
        assertThat(denied.bindings.contractProbes).isEqualTo(0)
        assertThat(denied.bindings.selectedMode).isNull()
        assertThat(denied.bindings.connections).isEmpty()
        assertThat(denied.bindings.ownerTokens).isEmpty()
        assertThat(denied.bindings.rootCreations).isEqualTo(0)

        // Granted + independently selected observed mode + matched owner: one ADD, one owned release.
        val admitted = Fixture()
        admitted.bindings.contractCheck = { probeObservedMode() }
        assertThat(admitted.controller.start()).isTrue()
        admitted.pump()
        val matched = admitted.bindings.connections.single()
        assertThat(admitted.bindings.contractProbes).isEqualTo(1)
        assertThat(admitted.bindings.selectedMode).isTrue()
        assertThat(matched.adds).isEqualTo(1)
        assertThat(admitted.controller.state.value).isInstanceOf(State.Attached::class.java)
        admitted.controller.close()
        admitted.pump()
        assertThat(matched.ownedReleases).isEqualTo(1)
        assertThat(matched.removes).isEqualTo(1)
        assertThat(matched.closeCalls).isEqualTo(1)

        // Granted + independently selected direct mode: one ADD, no local copy to release.
        val direct = Fixture()
        direct.bindings.contractCheck = { probeDirectMode() }
        assertThat(direct.controller.start()).isTrue()
        direct.pump()
        val directConnection = direct.bindings.connections.single()
        assertThat(direct.bindings.selectedMode).isFalse()
        assertThat(directConnection.adds).isEqualTo(1)
        assertThat(direct.controller.state.value).isInstanceOf(State.Attached::class.java)
        direct.controller.close()
        direct.pump()
        assertThat(directConnection.ownedReleases).isEqualTo(0)
        assertThat(directConnection.removes).isEqualTo(1)

        // Granted + unavailable contract: UNSUPPORTED_CONTRACT, no attempt.
        val unavailable = Fixture()
        unavailable.bindings.contractCheck = { error("Vanilla contract unavailable") }
        assertThat(unavailable.controller.start()).isTrue()
        unavailable.pump()
        assertThat((unavailable.controller.state.value as State.Unavailable).failure.reason)
            .isEqualTo(Reason.UNSUPPORTED_CONTRACT)
        assertThat(unavailable.bindings.contractProbes).isEqualTo(1)
        assertThat(unavailable.bindings.selectedMode).isNull()
        assertThat(unavailable.bindings.connections).isEmpty()
        assertThat(unavailable.bindings.ownerTokens).isEmpty()
        assertThat(unavailable.bindings.rootCreations).isEqualTo(0)

        // Authorized but unpinned owner: zero ADD despite passing admission.
        val foreign = Fixture()
        foreign.bindings.contractCheck = { probeObservedMode() }
        foreign.bindings.onConnection = { connection -> connection.pinOwnerDuringOpen = false }
        assertThat(foreign.controller.start()).isTrue()
        foreign.pump()
        val foreignConnection = foreign.bindings.connections.single()
        assertThat(foreign.bindings.contractProbes).isEqualTo(1)
        assertThat(foreignConnection.adds).isEqualTo(0)
        assertThat(foreignConnection.ownedReleases).isEqualTo(0)
        assertThat((foreign.controller.state.value as State.Unavailable).failure.reason).isEqualTo(Reason.OPEN_FAILED)
        assertThat(foreign.bindings.rootCreations).isEqualTo(0)
    }

    @Test
    fun productionFallbackProbesHelperOnlyWhenShizukuBinderAbsent() {
        // (a) Shizuku ok: contract probed once, helper never touched.
        var helperCalls = 0
        var contractCalls = 0
        val admitted = AndroidGestureActivationBindings.preflightDecision(
            sdkInt = 34,
            checkIdentity = { null },
            probeContract = { contractCalls++; null },
            checkShizuku = { null },
            checkHelper = { helperCalls++; null },
        )
        assertThat(admitted).isNull()
        assertThat(contractCalls).isEqualTo(1)
        assertThat(helperCalls).isEqualTo(0)

        // (b)(c) Honest Shizuku denials: returned directly, helper and contract never touched.
        for (reason in listOf(Reason.PERMISSION_REQUIRED, Reason.WRONG_SHIZUKU_UID)) {
            helperCalls = 0
            contractCalls = 0
            val shizukuFailure = Failure(reason, "shizuku refused")
            val observed = AndroidGestureActivationBindings.preflightDecision(
                sdkInt = 34,
                checkIdentity = { null },
                probeContract = { contractCalls++; null },
                checkShizuku = { shizukuFailure },
                checkHelper = { helperCalls++; null },
            )
            assertThat(observed).isSameInstanceAs(shizukuFailure)
            assertThat(contractCalls).isEqualTo(0)
            assertThat(helperCalls).isEqualTo(0)
        }

        // (d) Shizuku binder absent + Helper ok: contract probed, admitted.
        helperCalls = 0
        contractCalls = 0
        val helperAdmitted = AndroidGestureActivationBindings.preflightDecision(
            sdkInt = 34,
            checkIdentity = { null },
            probeContract = { contractCalls++; null },
            checkShizuku = { Failure(Reason.MANAGER_UNAVAILABLE, "Shizuku Binder is unavailable") },
            checkHelper = { helperCalls++; null },
        )
        assertThat(helperAdmitted).isNull()
        assertThat(helperCalls).isEqualTo(1)
        assertThat(contractCalls).isEqualTo(1)

        // (e) Shizuku binder absent + Helper refused: helper failure returned, contract never.
        helperCalls = 0
        contractCalls = 0
        val helperFailure = Failure(Reason.WRONG_SHIZUKU_UID, "Helper must run as UID 0 or 2000")
        val helperDenied = AndroidGestureActivationBindings.preflightDecision(
            sdkInt = 34,
            checkIdentity = { null },
            probeContract = { contractCalls++; null },
            checkShizuku = { Failure(Reason.MANAGER_UNAVAILABLE, "Shizuku Binder is unavailable") },
            checkHelper = { helperCalls++; helperFailure },
        )
        assertThat(helperDenied).isSameInstanceAs(helperFailure)
        assertThat(helperCalls).isEqualTo(1)
        assertThat(contractCalls).isEqualTo(0)

        // (f) Throwing helper probe: MANAGER_UNAVAILABLE, contract never probed.
        contractCalls = 0
        val thrown = AndroidGestureActivationBindings.preflightDecision(
            sdkInt = 34,
            checkIdentity = { null },
            probeContract = { contractCalls++; null },
            checkShizuku = { Failure(Reason.MANAGER_UNAVAILABLE, "Shizuku Binder is unavailable") },
            checkHelper = { throw SecurityException("helper probe threw") },
        )
        assertThat(thrown?.reason).isEqualTo(Reason.MANAGER_UNAVAILABLE)
        assertThat(contractCalls).isEqualTo(0)
    }

    @Test
    fun productionAdmissionThrowingGrantCheckStaysManagerUnavailableWithoutProbing() {
        val fixture = Fixture()
        fixture.bindings.grantError = SecurityException("grant check threw")
        fixture.bindings.contractCheck = { error("throwing grant must not probe contract") }
        assertThat(fixture.controller.start()).isTrue()
        fixture.pump()
        assertThat((fixture.controller.state.value as State.Unavailable).failure.reason)
            .isEqualTo(Reason.MANAGER_UNAVAILABLE)
        assertThat(fixture.bindings.contractProbes).isEqualTo(0)
        assertThat(fixture.bindings.connections).isEmpty()
        assertThat(fixture.bindings.ownerTokens).isEmpty()
        assertThat(fixture.bindings.rootCreations).isEqualTo(0)
    }

    @Test
    fun archivedVanillaMixedDeclarationsRequestExactlyOneAdd() {
        // r75 direct family through one real start; direct mode has no G-local copy to release.
        val fixture = Fixture()
        fixture.bindings.contractCheck = { probeVanillaMixedDeclarations() }
        assertThat(fixture.controller.start()).isTrue()
        fixture.pump()
        val adds = fixture.bindings.connections.sumOf { it.adds }
        assertThat(fixture.bindings.contractProbes).isEqualTo(1)
        assertThat(fixture.bindings.selectedMode).isFalse()
        val connection = fixture.bindings.connections.single()
        assertThat(fixture.bindings.ownerTokens).hasSize(1)
        assertThat(fixture.bindings.rootCreations).isEqualTo(1)
        assertThat(fixture.controller.state.value).isInstanceOf(State.Attached::class.java)
        assertWithMessage(
            "mode=direct-r75 probes=${fixture.bindings.contractProbes} " +
                "connections=${fixture.bindings.connections.size} owners=${fixture.bindings.ownerTokens.size} " +
                "roots=${fixture.bindings.rootCreations}",
        ).that(adds).isEqualTo(1)
        fixture.controller.close()
        fixture.pump()
        assertThat(connection.ownedReleases).isEqualTo(0)
        assertThat(connection.removes).isEqualTo(1)
        assertThat(connection.closeCalls).isEqualTo(1)
    }

    companion object {
        private val nextPid = AtomicInteger(30_000)

        /** @return Exact existing declaration fixture with a distinct typed test identity. */
        private fun window(binder: IBinder): IWindow = object : IWindow {
            override fun asBinder(): IBinder = binder
        }
    }
}
