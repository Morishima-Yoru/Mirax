package me.trinitrix.mirax.gesture

import android.os.IBinder
import android.os.IInterface
import android.view.IWindow
import android.view.IWindowSession
import android.view.InputChannel
import android.view.ViewParent
import me.trinitrix.mirax.gesture.internal.GestureProtectionController.RetirementTrace
import me.trinitrix.mirax.gesture.internal.GestureProtectionController.RetirementTrace.Point
import com.google.common.truth.Truth.assertThat
import java.lang.reflect.InvocationHandler
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Proxy
import java.util.concurrent.CancellationException
import java.util.concurrent.RejectedExecutionException
import org.junit.Assert.assertThrows
import org.junit.Test

/** Consumed lifetime/proxy sequencing only; no native root, Android Looper, Parcel, or FD emulation. */
class HostRootLifetimeTest {
    /** Exact capabilities and real facade targets around the one native/Looper boundary. */
    private class Fixture {
        val events = mutableListOf<String>()
        val lease = binder()
        val managedLifetime = binder()
        val clientBinder = binder()
        val relayBinder = binder()
        val fixedBinder = binder()
        val gateBinder = binder()
        val routeBinder = binder()
        val contextToken = binder()
        val windowToken = binder()
        val client = window(clientBinder)
        val relay = window(relayBinder)
        var gateCalls = 0
        var fixedCalls = 0
        var registrationFailure: IllegalStateException? = null
        var registrationAvailable = true
        var readyFailure: IllegalStateException? = null
        var ready = true
        var onRegister: (() -> Unit)? = null
        var onReady: (() -> Unit)? = null

        val fixed = Proxy.newProxyInstance(
            IWindowSession::class.java.classLoader, arrayOf(IWindowSession::class.java),
            InvocationHandler { _, method, arguments ->
                when (method.name) {
                    "asBinder" -> fixedBinder
                    "remove" -> {
                        fixedCalls++
                        events += "remove"
                        assertThat(arguments?.get(0)).isSameInstanceAs(relayBinder)
                        null
                    }
                    else -> error("Unexpected fixed-session call: ${method.name}")
                }
            },
        ) as IWindowSession

        val gate = Proxy.newProxyInstance(
            IWindowSession::class.java.classLoader, arrayOf(IWindowSession::class.java),
            InvocationHandler { _, method, arguments ->
                when (method.name) {
                    "asBinder" -> {
                        events += "bind"
                        gateBinder
                    }
                    "addToDisplayAsUser" -> {
                        gateCalls++
                        events += "add"
                        assertThat(arguments?.get(0)).isSameInstanceAs(relay)
                        27
                    }
                    else -> error("Unexpected add-gate call: ${method.name}")
                }
            },
        ) as IWindowSession

        val route = Proxy.newProxyInstance(
            IWindowRoute::class.java.classLoader, arrayOf(IWindowRoute::class.java),
            InvocationHandler { _, method, _ ->
                when (method.name) {
                    "getCanonicalWindow" -> relayBinder
                    "getAddGate" -> gateBinder
                    "asBinder" -> routeBinder
                    else -> error("Unexpected route call: ${method.name}")
                }
            },
        ) as IWindowRoute

        val watchdog = Proxy.newProxyInstance(
            IGestureLeaseService::class.java.classLoader, arrayOf(IGestureLeaseService::class.java),
            InvocationHandler { _, method, arguments ->
                check(method.name == "registerWindowRoute") { "Coordinator-owned W operation: ${method.name}" }
                events += "register"
                assertThat(arguments?.get(0)).isSameInstanceAs(lease)
                assertThat(arguments?.get(1)).isSameInstanceAs(clientBinder)
                assertThat(arguments?.get(2)).isSameInstanceAs(windowToken)
                assertThat(arguments?.get(3)).isSameInstanceAs(contextToken)
                onRegister?.invoke()
                registrationFailure?.let { throw it }
                if (registrationAvailable) route else null
            },
        ) as IGestureLeaseService

        val broker = Proxy.newProxyInstance(
            IManagedSessionBroker::class.java.classLoader, arrayOf(IManagedSessionBroker::class.java),
            InvocationHandler { _, method, arguments ->
                check(method.name == "prepareWindowRoute") { "Coordinator-owned G operation: ${method.name}" }
                events += "READY"
                assertThat(arguments?.get(0)).isSameInstanceAs(managedLifetime)
                assertThat(arguments?.get(1)).isSameInstanceAs(relayBinder)
                onReady?.invoke()
                readyFailure?.let { throw it }
                ready
            },
        ) as IManagedSessionBroker

        val boundary = FakeBoundary(this)

        /** @return Actual product lifetime with the real accepted facade and exact protocol proxies. */
        fun lifetime(fixedSession: IInterface = fixed, retirementTrace: RetirementTrace? = null): HostRootLifetime = HostRootLifetime(
            GesturePlatformContract.resolveSession(), fixedSession, watchdog, lease, broker, managedLifetime, boundary, retirementTrace,
        )
    }

    /** Deterministic owned-resource/queue double, consumed directly by HostRootLifetime. */
    private class FakeBoundary(private val fixture: Fixture) : HostRootLifetime.Boundary {
        override var hasContext = false
        override var hasRoot = false
        override val clientWindow: IInterface get() = fixture.client
        override val windowToken: IBinder get() = fixture.windowToken
        override val contextToken: IBinder get() = fixture.contextToken
        override var ownedRoot: ViewParent? = null
        var owner = true
        var acceptPost = true
        var invalidGate = false
        val queue = ArrayDeque<Runnable>()
        var prepareFailure: Throwable? = null
        var constructorFailure: Throwable? = null
        var contentFailure: Throwable? = null
        var attachFailure: Throwable? = null
        var onAttach: (() -> Unit)? = null
        var dieFailure: Throwable? = null
        var releaseFailure: Throwable? = null
        var deferDie = false
        var dieCompletes = true
        var detached = false
        var attached = false
        var dieCalls = 0
        var releaseCalls = 0
        private var session: IWindowSession? = null

        override fun isOwnerThread(): Boolean = owner

        override fun post(action: Runnable): Boolean {
            fixture.events += "post"
            if (acceptPost) queue.addLast(action)
            return acceptPost
        }

        override fun prepare(session: IInterface) {
            check(owner)
            prepareFailure?.let { throw it }
            fixture.events += "context"
            hasContext = true
            fixture.events += "constructor"
            constructorFailure?.let { throw it }
            hasRoot = true
            val platformSession = session as IWindowSession
            this.session = platformSession
            assertThat(platformSession.asBinder()).isSameInstanceAs(fixture.fixedBinder)
            assertThrows(IllegalStateException::class.java) { platformSession.clearTouchableRegion(fixture.client) }
            fixture.events += "content"
            contentFailure?.let { throw it }
        }

        override fun windowFromBinder(binder: IBinder): IInterface {
            assertThat(binder).isSameInstanceAs(fixture.relayBinder)
            return fixture.relay
        }

        override fun sessionFromBinder(binder: IBinder): IInterface {
            assertThat(binder).isSameInstanceAs(fixture.gateBinder)
            return if (invalidGate) fixture.client else fixture.gate
        }

        override fun attach() {
            check(owner)
            fixture.events += "setView"
            onAttach?.invoke()
            assertThat(requireNotNull(session).addToDisplayAsUser(fixture.client, null,
                0, 0, 0, -9, InputChannel(), null, null, null, floatArrayOf(1f))).isEqualTo(27)
            attached = true
            attachFailure?.let { throw it }
        }

        override fun die(): Boolean {
            check(owner)
            fixture.events += "die"
            dieCalls++
            if (deferDie) {
                queue.addLast(Runnable {
                    fixture.events += "MSG_DIE"
                    if (dieCompletes) detach()
                })
                return true
            }
            if (dieCompletes) detach()
            dieFailure?.let { throw it }
            return false
        }

        override fun isRootDetached(): Boolean = detached

        override fun releaseContext() {
            check(owner)
            check(!hasRoot || detached)
            fixture.events += "releaseContext"
            releaseCalls++
            releaseFailure?.let { throw it }
        }

        /** Emulates only ordinary dispatch through the real bound facade, not native disposal. */
        private fun detach() {
            if (attached) requireNotNull(session).remove(fixture.clientBinder)
            detached = true
        }
    }

    @Test
    fun actualFacadeOrdersRegistrationReadyBindingAndSetViewBeforeNormalClose() {
        val fixture = Fixture()
        val lifetime = fixture.lifetime()
        assertThat(lifetime.start().isSuccess).isTrue()
        assertThat(lifetime.state).isEqualTo(HostRootLifetime.State.ATTACHED)
        assertThat(lifetime.registeredRoute).isSameInstanceAs(fixture.route)
        assertThat(fixture.events).containsExactly("context", "constructor", "content", "register",
            "READY", "bind", "setView", "add").inOrder()
        assertThat(lifetime.requestClose().isSuccess).isTrue()
        assertThat(fixture.events.takeLast(3)).containsExactly("die", "remove", "releaseContext").inOrder()
        assertThat(fixture.gateCalls).isEqualTo(1)
        assertThat(fixture.fixedCalls).isEqualTo(1)
        assertThat(lifetime.state).isEqualTo(HostRootLifetime.State.CLOSED)
        assertThat(fixture.boundary.hasRoot).isTrue()
    }

    @Test
    fun registrationFailureRetainsOriginalCauseAndCleansOnlyOwnedRootAndContext() {
        val fixture = Fixture()
        val cause = IllegalStateException("registration rejected")
        fixture.registrationFailure = cause
        val lifetime = fixture.lifetime()
        assertThat(lifetime.start().exceptionOrNull()).isSameInstanceAs(cause)
        assertThat(lifetime.failure).isSameInstanceAs(cause)
        assertThat(fixture.events).containsExactly("context", "constructor", "content", "register",
            "die", "releaseContext").inOrder()
        assertThat(lifetime.registeredRoute).isNull()
        assertThat(fixture.gateCalls + fixture.fixedCalls).isEqualTo(0)
    }

    @Test
    fun missingRegistrationNeverCallsReadyOrAttaches() {
        val fixture = Fixture()
        fixture.registrationAvailable = false
        val lifetime = fixture.lifetime()
        assertThat(lifetime.start().isFailure).isTrue()
        assertThat(fixture.events).doesNotContain("READY")
        assertThat(fixture.events).doesNotContain("bind")
        assertThat(fixture.boundary.dieCalls).isEqualTo(1)
        assertThat(fixture.boundary.releaseCalls).isEqualTo(1)
    }

    @Test
    fun rejectedOrFailedReadyNeverBindsOrAttaches() {
        for (readyThrows in listOf(false, true)) {
            val fixture = Fixture()
            val cause = IllegalStateException("READY failed")
            fixture.ready = false
            if (readyThrows) fixture.readyFailure = cause
            val lifetime = fixture.lifetime()
            val result = lifetime.start()
            assertThat(result.isFailure).isTrue()
            if (readyThrows) assertThat(result.exceptionOrNull()).isSameInstanceAs(cause)
            assertThat(lifetime.registeredRoute).isSameInstanceAs(fixture.route)
            assertThat(fixture.events).doesNotContain("bind")
            assertThat(fixture.events).doesNotContain("setView")
            assertThat(fixture.boundary.dieCalls).isEqualTo(1)
            assertThat(fixture.boundary.releaseCalls).isEqualTo(1)
        }
    }

    @Test
    fun failedActualFacadeBindNeverCallsSetViewAndCleansPreparedRoot() {
        val fixture = Fixture()
        fixture.boundary.invalidGate = true
        val lifetime = fixture.lifetime()
        assertThat(lifetime.start().exceptionOrNull()).isInstanceOf(IllegalArgumentException::class.java)
        assertThat(fixture.events).contains("READY")
        assertThat(fixture.events).doesNotContain("setView")
        assertThat(fixture.gateCalls + fixture.fixedCalls).isEqualTo(0)
        assertThat(fixture.boundary.dieCalls).isEqualTo(1)
        assertThat(fixture.boundary.releaseCalls).isEqualTo(1)
    }

    @Test
    fun preparationConstructorAndContentFaultsReleaseOnlyAcquiredResources() {
        for (stage in 0..2) {
            val fixture = Fixture()
            val cause = IllegalStateException("preparation stage $stage")
            when (stage) {
                0 -> fixture.boundary.prepareFailure = cause
                1 -> fixture.boundary.constructorFailure = cause
                2 -> fixture.boundary.contentFailure = InvocationTargetException(cause)
            }
            val lifetime = fixture.lifetime()
            assertThat(lifetime.start().exceptionOrNull()).isSameInstanceAs(cause)
            assertThat(lifetime.failure).isSameInstanceAs(cause)
            assertThat(fixture.events).doesNotContain("register")
            assertThat(fixture.boundary.dieCalls).isEqualTo(if (stage == 2) 1 else 0)
            assertThat(fixture.boundary.releaseCalls).isEqualTo(if (stage == 0) 0 else 1)
            assertThat(lifetime.state).isEqualTo(HostRootLifetime.State.CLOSED)
        }
    }

    @Test
    fun reflectedAdmissionRevocationClosesPreparedResourcesAndKeepsActualReleaseFailure() {
        for (releaseFails in listOf(false, true)) {
            val fixture = Fixture()
            val revoked = HostRootLifetime.AdmissionRevoked()
            val releaseError = IllegalStateException("WindowContext.release failed")
            fixture.boundary.contentFailure = InvocationTargetException(InvocationTargetException(revoked))
            if (releaseFails) fixture.boundary.releaseFailure = releaseError
            val lifetime = fixture.lifetime()
            assertThat(lifetime.start().exceptionOrNull()).isSameInstanceAs(revoked)
            assertThat(fixture.events).containsExactly("context", "constructor", "content", "die", "releaseContext").inOrder()
            assertThat(fixture.gateCalls + fixture.fixedCalls).isEqualTo(0)
            if (releaseFails) {
                assertThat(lifetime.failure).isSameInstanceAs(releaseError)
                assertThat(lifetime.state).isEqualTo(HostRootLifetime.State.CLEANUP_FAILED)
            } else {
                assertThat(lifetime.failure).isNull()
                assertThat(lifetime.state).isEqualTo(HostRootLifetime.State.CLOSED)
            }
        }
    }

    @Test
    fun closeDuringPendingRegistrationOrReadyPreventsLateReplyFromAttaching() {
        for (duringRegistration in listOf(true, false)) {
            val fixture = Fixture()
            val lifetime = fixture.lifetime()
            val closeWhileBlocked = {
                fixture.boundary.owner = false
                assertThat(lifetime.requestClose().isSuccess).isTrue()
                assertThat(lifetime.isCloseRequested).isTrue()
                assertThat(lifetime.state).isEqualTo(HostRootLifetime.State.CLOSE_PENDING)
                assertThat(fixture.boundary.dieCalls).isEqualTo(0)
                fixture.boundary.owner = true
            }
            if (duringRegistration) fixture.onRegister = closeWhileBlocked else fixture.onReady = closeWhileBlocked
            assertThat(lifetime.start().exceptionOrNull()).isInstanceOf(CancellationException::class.java)
            assertThat(lifetime.registeredRoute).isSameInstanceAs(fixture.route)
            assertThat(fixture.events).doesNotContain("bind")
            assertThat(fixture.events).doesNotContain("setView")
            if (duringRegistration) assertThat(fixture.events).doesNotContain("READY")
            assertThat(fixture.boundary.dieCalls).isEqualTo(1)
            assertThat(fixture.boundary.releaseCalls).isEqualTo(1)
            fixture.boundary.queue.removeFirst().run()
            assertThat(fixture.boundary.dieCalls).isEqualTo(1)
            assertThat(lifetime.state).isEqualTo(HostRootLifetime.State.CLOSED)
        }
    }

    @Test
    fun terminalReceiptInsideSetViewDefersCleanupUntilThatCallReturnsAndCannotRevive() {
        val fixture = Fixture()
        val lifetime = fixture.lifetime()
        fixture.boundary.onAttach = {
            assertThat(lifetime.requestClose().isSuccess).isTrue()
            assertThat(fixture.boundary.dieCalls).isEqualTo(0)
        }
        assertThat(lifetime.start().exceptionOrNull()).isInstanceOf(CancellationException::class.java)
        assertThat(fixture.events.takeLast(4)).containsExactly("add", "die", "remove", "releaseContext").inOrder()
        assertThat(lifetime.state).isEqualTo(HostRootLifetime.State.CLOSED)
        assertThat(lifetime.isCloseRequested).isTrue()
    }

    @Test
    fun duplicateStartCloseAndReuseNeverConstructOrDestroyAnotherRoot() {
        val fixture = Fixture()
        val lifetime = fixture.lifetime()
        assertThat(lifetime.start().isSuccess).isTrue()
        assertThat(lifetime.start().isFailure).isTrue()
        assertThat(lifetime.requestClose().isSuccess).isTrue()
        assertThat(lifetime.requestClose().isSuccess).isTrue()
        assertThat(lifetime.start().isFailure).isTrue()
        assertThat(fixture.events.count { it == "constructor" }).isEqualTo(1)
        assertThat(fixture.boundary.dieCalls).isEqualTo(1)
        assertThat(fixture.boundary.releaseCalls).isEqualTo(1)
        val unusedFixture = Fixture()
        val unused = unusedFixture.lifetime()
        assertThat(unused.requestClose().isSuccess).isTrue()
        assertThat(unused.start().isFailure).isTrue()
        assertThat(unusedFixture.events).isEmpty()
    }

    @Test
    fun wrongOwnerStartRejectsAndOffOwnerCloseOnlyPostsOnce() {
        val fixture = Fixture()
        val lifetime = fixture.lifetime()
        fixture.boundary.owner = false
        assertThat(lifetime.start().isFailure).isTrue()
        assertThat(fixture.events).isEmpty()
        fixture.boundary.owner = true
        assertThat(lifetime.start().isSuccess).isTrue()
        fixture.boundary.owner = false
        assertThat(lifetime.requestClose().isSuccess).isTrue()
        assertThat(lifetime.requestClose().isSuccess).isTrue()
        assertThat(fixture.boundary.queue.size).isEqualTo(1)
        assertThat(fixture.boundary.dieCalls).isEqualTo(0)
        assertThat(lifetime.state).isEqualTo(HostRootLifetime.State.CLOSE_PENDING)
        fixture.boundary.owner = true
        fixture.boundary.queue.removeFirst().run()
        assertThat(fixture.boundary.dieCalls).isEqualTo(1)
        assertThat(lifetime.state).isEqualTo(HostRootLifetime.State.CLOSED)
    }

    @Test
    fun rejectedClosePostRetainsOwnershipAndReportsFailureNotCompletion() {
        val fixture = Fixture()
        val lifetime = fixture.lifetime()
        assertThat(lifetime.start().isSuccess).isTrue()
        fixture.boundary.owner = false
        fixture.boundary.acceptPost = false
        assertThat(lifetime.requestClose().exceptionOrNull()).isInstanceOf(RejectedExecutionException::class.java)
        assertThat(lifetime.state).isEqualTo(HostRootLifetime.State.CLEANUP_FAILED)
        assertThat(lifetime.isCloseRequested).isTrue()
        assertThat(fixture.boundary.hasContext).isTrue()
        assertThat(fixture.boundary.hasRoot).isTrue()
        assertThat(fixture.boundary.dieCalls + fixture.boundary.releaseCalls).isEqualTo(0)
        assertThat(lifetime.start().isFailure).isTrue()
    }

    @Test
    fun cleanupCallbackDispatchedOnWrongOwnerNeverTouchesNativeResources() {
        val fixture = Fixture()
        val lifetime = fixture.lifetime()
        assertThat(lifetime.start().isSuccess).isTrue()
        fixture.boundary.owner = false
        lifetime.requestClose()
        fixture.boundary.queue.removeFirst().run()
        assertThat(lifetime.state).isEqualTo(HostRootLifetime.State.CLEANUP_FAILED)
        assertThat(lifetime.failure).isInstanceOf(IllegalStateException::class.java)
        assertThat(fixture.boundary.dieCalls + fixture.boundary.releaseCalls).isEqualTo(0)
    }

    @Test
    fun deferredDieRetainsContextUntilOwnedMessageAndQueuedContinuation() {
        val fixture = Fixture()
        val lifetime = fixture.lifetime()
        assertThat(lifetime.start().isSuccess).isTrue()
        fixture.boundary.deferDie = true
        assertThat(lifetime.requestClose().isSuccess).isTrue()
        assertThat(lifetime.state).isEqualTo(HostRootLifetime.State.CLOSE_PENDING)
        assertThat(fixture.boundary.releaseCalls).isEqualTo(0)
        assertThat(fixture.boundary.queue.size).isEqualTo(2)
        fixture.boundary.queue.removeFirst().run()
        assertThat(fixture.events.takeLast(2)).containsExactly("MSG_DIE", "remove").inOrder()
        assertThat(fixture.boundary.releaseCalls).isEqualTo(0)
        assertThat(lifetime.requestClose().isSuccess).isTrue()
        fixture.boundary.queue.removeFirst().run()
        assertThat(fixture.boundary.releaseCalls).isEqualTo(1)
        assertThat(fixture.boundary.dieCalls).isEqualTo(1)
        assertThat(lifetime.state).isEqualTo(HostRootLifetime.State.CLOSED)
    }

    @Test
    fun deferredDieWithoutDetachOrRejectedContinuationNeverReleasesContext() {
        for (rejectContinuation in listOf(false, true)) {
            val fixture = Fixture()
            val lifetime = fixture.lifetime()
            assertThat(lifetime.start().isSuccess).isTrue()
            fixture.boundary.deferDie = true
            fixture.boundary.dieCompletes = false
            fixture.boundary.acceptPost = !rejectContinuation
            lifetime.requestClose()
            while (fixture.boundary.queue.isNotEmpty()) fixture.boundary.queue.removeFirst().run()
            assertThat(lifetime.state).isEqualTo(HostRootLifetime.State.CLEANUP_FAILED)
            assertThat(lifetime.failure).isNotNull()
            assertThat(fixture.boundary.releaseCalls).isEqualTo(0)
            assertThat(fixture.boundary.dieCalls).isEqualTo(1)
            lifetime.requestClose()
            assertThat(fixture.boundary.dieCalls).isEqualTo(1)
        }
    }

    @Test
    fun attachFailurePreservesCauseAndDoesNotSkipPossibleDieAndContextRelease() {
        val fixture = Fixture()
        val attachCause = IllegalStateException("setView failed after add")
        val dieCause = IllegalStateException("die failed after local detach")
        val releaseCause = IllegalStateException("WindowContext.release failed")
        fixture.boundary.attachFailure = InvocationTargetException(attachCause)
        fixture.boundary.dieFailure = InvocationTargetException(dieCause)
        fixture.boundary.releaseFailure = InvocationTargetException(releaseCause)
        val lifetime = fixture.lifetime()
        assertThat(lifetime.start().exceptionOrNull()).isSameInstanceAs(attachCause)
        assertThat(lifetime.failure).isSameInstanceAs(attachCause)
        assertThat(attachCause.suppressed.toList()).containsExactly(dieCause, releaseCause).inOrder()
        assertThat(fixture.events.takeLast(3)).containsExactly("die", "remove", "releaseContext").inOrder()
        assertThat(fixture.boundary.dieCalls).isEqualTo(1)
        assertThat(fixture.boundary.releaseCalls).isEqualTo(1)
        assertThat(lifetime.state).isEqualTo(HostRootLifetime.State.CLEANUP_FAILED)
        assertThat(lifetime.requestClose().exceptionOrNull()).isSameInstanceAs(attachCause)
        assertThat(fixture.boundary.dieCalls + fixture.boundary.releaseCalls).isEqualTo(2)
    }

    @Test
    fun failedDieBeforeDetachRetainsContextAndOriginalFailure() {
        val fixture = Fixture()
        val lifetime = fixture.lifetime()
        assertThat(lifetime.start().isSuccess).isTrue()
        val cause = IllegalStateException("die failed before receiver disposal")
        fixture.boundary.dieCompletes = false
        fixture.boundary.dieFailure = InvocationTargetException(cause)
        assertThat(lifetime.requestClose().exceptionOrNull()).isSameInstanceAs(cause)
        assertThat(lifetime.failure).isSameInstanceAs(cause)
        assertThat(cause.suppressed).hasLength(1)
        assertThat(lifetime.state).isEqualTo(HostRootLifetime.State.CLEANUP_FAILED)
        assertThat(fixture.boundary.releaseCalls).isEqualTo(0)
        lifetime.requestClose()
        assertThat(fixture.boundary.dieCalls).isEqualTo(1)
    }

    @Test
    fun boundedTraceFollowsActualOffOwnerCloseThroughFullProbeOnlyOnce() {
        val fixture = Fixture()
        val trace = RetirementTrace()
        val lifetime = fixture.lifetime(retirementTrace = trace)
        val root = Proxy.newProxyInstance(ViewParent::class.java.classLoader, arrayOf(ViewParent::class.java),
            InvocationHandler { _, method, _ -> error("Unexpected root call: ${method.name}") }) as ViewParent
        fixture.boundary.ownedRoot = root
        var probeCalls = 0
        var settledCalls = 0
        lifetime.retirementProbe = { owned ->
            assertThat(owned).isSameInstanceAs(root)
            assertThat(lifetime.state).isEqualTo(HostRootLifetime.State.CLOSE_PENDING)
            assertThat(settledCalls).isEqualTo(0)
            assertThat(fixture.boundary.releaseCalls).isEqualTo(1)
            assertThat(trace.snapshot().marks.map { it.point }).doesNotContain(Point.FULL_PROBE_COMPLETION)
            probeCalls++
        }
        assertThat(lifetime.start().isSuccess).isTrue()
        assertThat(trace.snapshot().marks).isEmpty()
        fixture.boundary.owner = false
        lifetime.requestClose { settledCalls++ }
        lifetime.requestClose()
        assertThat(trace.snapshot().marks.map { it.point }).containsExactly(
            Point.ROOT_CLOSE_CAS, Point.ROOT_OWNER_POST_ENTER, Point.ROOT_OWNER_POST_EXIT,
        ).inOrder()
        fixture.boundary.owner = true
        fixture.boundary.queue.removeFirst().run()
        assertThat(settledCalls).isEqualTo(1)
        assertThat(lifetime.state).isEqualTo(HostRootLifetime.State.CLOSED)
        lifetime.requestClose()
        assertThat(settledCalls).isEqualTo(1)
        val snapshot = trace.snapshot()
        assertThat(snapshot.marks.map { it.point }).containsExactly(
            Point.ROOT_CLOSE_CAS, Point.ROOT_OWNER_POST_ENTER, Point.ROOT_OWNER_POST_EXIT,
            Point.ROOT_OWNER_CALLBACK_ENTER, Point.DIE_ENTER, Point.DIE_EXIT,
            Point.CONTEXT_RELEASE_ENTER, Point.CONTEXT_RELEASE_EXIT, Point.FULL_PROBE_COMPLETION,
        ).inOrder()
        assertThat(snapshot.dropped).isEqualTo(0L)
        assertThat(snapshot.inFlight).isEqualTo(0)
        assertThat(probeCalls).isEqualTo(1)
        assertThat(fixture.boundary.dieCalls).isEqualTo(1)
        assertThat(fixture.boundary.releaseCalls).isEqualTo(1)
        assertThat(lifetime.state).isEqualTo(HostRootLifetime.State.CLOSED)
    }

    @Test
    fun traceExitMarksDoNotHideActualDieOrContextReleaseFailures() {
        for (stage in listOf("die", "context")) {
            val fixture = Fixture()
            val trace = RetirementTrace()
            val lifetime = fixture.lifetime(retirementTrace = trace)
            lifetime.start().getOrThrow()
            val failure = IllegalStateException("$stage failed")
            if (stage == "die") fixture.boundary.dieFailure = failure else fixture.boundary.releaseFailure = failure
            assertThat(lifetime.requestClose().exceptionOrNull()).isSameInstanceAs(failure)
            val points = trace.snapshot().marks.map { it.point }
            assertThat(points).containsAtLeast(Point.DIE_ENTER, Point.DIE_EXIT, Point.CONTEXT_RELEASE_ENTER, Point.CONTEXT_RELEASE_EXIT)
            assertThat(points).doesNotContain(Point.FULL_PROBE_COMPLETION)
            assertThat(fixture.boundary.dieCalls).isEqualTo(1)
            assertThat(fixture.boundary.releaseCalls).isEqualTo(1)
        }
    }

    @Test
    fun enqueueCloseOnOwnerDefersDieAndRejectionStaysCleanupFailed() {
        val fixture = Fixture()
        val lifetime = fixture.lifetime()
        assertThat(lifetime.start().isSuccess).isTrue()
        assertThat(lifetime.enqueueClose().isSuccess).isTrue()
        assertThat(lifetime.requestClose().isSuccess).isTrue()
        assertThat(lifetime.state).isEqualTo(HostRootLifetime.State.CLOSE_PENDING)
        assertThat(fixture.boundary.dieCalls).isEqualTo(0)
        assertThat(fixture.boundary.queue.size).isEqualTo(1)
        assertThat(lifetime.enqueueClose().isSuccess).isTrue()
        assertThat(fixture.boundary.queue.size).isEqualTo(1)
        fixture.boundary.queue.removeFirst().run()
        assertThat(fixture.boundary.dieCalls).isEqualTo(1)
        assertThat(lifetime.state).isEqualTo(HostRootLifetime.State.CLOSED)

        val rejected = Fixture()
        val rejectedLifetime = rejected.lifetime()
        assertThat(rejectedLifetime.start().isSuccess).isTrue()
        rejected.boundary.acceptPost = false
        assertThat(rejectedLifetime.enqueueClose().exceptionOrNull()).isInstanceOf(RejectedExecutionException::class.java)
        assertThat(rejectedLifetime.state).isEqualTo(HostRootLifetime.State.CLEANUP_FAILED)
        assertThat(rejected.boundary.hasRoot).isTrue()
        assertThat(rejected.boundary.dieCalls + rejected.boundary.releaseCalls).isEqualTo(0)

        val stale = Fixture()
        val unused = stale.lifetime()
        assertThat(unused.enqueueClose().isSuccess).isTrue()
        assertThat(unused.start().isFailure).isTrue()
        assertThat(stale.events).containsExactly("post")
        assertThat(stale.boundary.queue.size).isEqualTo(1)
        stale.boundary.queue.removeFirst().run()
        assertThat(unused.state).isEqualTo(HostRootLifetime.State.CLOSED)
        assertThat(unused.start().isFailure).isTrue()
        assertThat(stale.boundary.dieCalls).isEqualTo(0)
    }

    @Test
    fun rejectedEnqueueCloseDuringPrepareKeepsCleanupFailedAfterOwnerTeardown() {
        val fixture = Fixture()
        val lifetime = fixture.lifetime()
        fixture.onRegister = {
            fixture.boundary.acceptPost = false
            val rejected = lifetime.enqueueClose().exceptionOrNull()
            assertThat(rejected).isInstanceOf(RejectedExecutionException::class.java)
            assertThat(rejected?.message).isEqualTo("Owner Looper rejected root cleanup")
            assertThat(lifetime.failure).isSameInstanceAs(rejected)
            assertThat(lifetime.state).isEqualTo(HostRootLifetime.State.CLEANUP_FAILED)
            assertThat(fixture.boundary.dieCalls).isEqualTo(0)
            assertThat(fixture.boundary.queue).isEmpty()
        }
        val started = lifetime.start()
        assertThat(started.exceptionOrNull()).isInstanceOf(CancellationException::class.java)
        assertThat(lifetime.failure).isInstanceOf(RejectedExecutionException::class.java)
        assertThat(lifetime.state).isEqualTo(HostRootLifetime.State.CLEANUP_FAILED)
        assertThat(fixture.boundary.dieCalls).isEqualTo(1)
        assertThat(fixture.boundary.releaseCalls).isEqualTo(1)
        assertThat(lifetime.isCloseRequested).isTrue()
    }

    @Test
    fun missingFixedSessionCapabilityFailsBeforeAnyNativeBoundaryOrProtocolCall() {
        val fixture = Fixture()
        val lifetime = fixture.lifetime(fixture.client)
        assertThat(lifetime.start().exceptionOrNull()).isInstanceOf(IllegalArgumentException::class.java)
        assertThat(fixture.events).isEmpty()
        assertThat(lifetime.isCloseRequested).isTrue()
        assertThat(lifetime.state).isEqualTo(HostRootLifetime.State.CLOSED)
    }

    companion object {
        /** @return Distinct local test identity, without native Android Binder construction. */
        private fun binder(): IBinder = Proxy.newProxyInstance(
            IBinder::class.java.classLoader, arrayOf(IBinder::class.java),
            InvocationHandler { proxy, method, arguments ->
                when (method.name) {
                    "equals" -> proxy === arguments?.get(0)
                    "hashCode" -> System.identityHashCode(proxy)
                    "toString" -> "ownedRootFixtureBinder"
                    else -> null
                }
            },
        ) as IBinder

        /** @return Real declared IWindow fixture with an exact local Binder identity. */
        private fun window(binder: IBinder): IWindow = object : IWindow {
            override fun asBinder(): IBinder = binder
        }
    }
}
