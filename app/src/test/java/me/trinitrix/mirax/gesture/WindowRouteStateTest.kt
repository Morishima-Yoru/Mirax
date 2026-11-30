package me.trinitrix.mirax.gesture

import com.google.common.truth.Truth.assertThat
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.junit.Test

/**
 * Pure JVM tests for WindowRouteState concurrency, phase transitions, and single-add gating.
 */
class WindowRouteStateTest {
    /** Keeps window identities distinct without untyped test handles. */
    private class WindowHandle

    private var nowMs = 1_000L
    private val lease = GestureLeaseState { nowMs }
    private val hostPid = 100
    private val windowA1 = WindowHandle()
    private val relayR1 = WindowHandle()
    private val gate = WindowHandle()

    @Test
    fun registerSucceedsOnceUnderValidLeaseAndHostPid() {
        val state = WindowRouteState<WindowHandle>(lease, hostPid)
        assertThat(state.register(hostPid, windowA1, relayR1, gate)).isEqualTo(WindowRouteState.Result.ACCEPTED)
        assertThat(state.isLiveRoute()).isTrue()
        assertThat(state.matchesWindow(windowA1)).isTrue()
        assertThat(state.matchesRelay(relayR1)).isTrue()

        // Duplicate registration rejected
        assertThat(state.register(hostPid, windowA1, relayR1, gate)).isEqualTo(WindowRouteState.Result.REJECTED)
    }

    @Test
    fun registerRejectsForeignOrInvalidCallerPid() {
        val state = WindowRouteState<WindowHandle>(lease, hostPid)
        assertThat(state.register(0, windowA1, relayR1, gate)).isEqualTo(WindowRouteState.Result.REJECTED)
        assertThat(state.register(-1, windowA1, relayR1, gate)).isEqualTo(WindowRouteState.Result.REJECTED)
        assertThat(state.register(200, windowA1, relayR1, gate)).isEqualTo(WindowRouteState.Result.REJECTED)
        assertThat(state.isLiveRoute()).isFalse()
    }

    @Test
    fun registerFailsWhenLeaseIsAlreadyExpiredOrClosed() {
        val state = WindowRouteState<WindowHandle>(lease, hostPid)
        lease.close(GestureLeaseState.CloseReason.RELEASED)

        assertThat(state.register(hostPid, windowA1, relayR1, gate)).isEqualTo(WindowRouteState.Result.TERMINAL)
        assertThat(state.isLiveRoute()).isFalse()
    }

    @Test
    fun claimAddAdmitsOnlyHostPidWithExactRelayOnce() {
        val state = WindowRouteState<WindowHandle>(lease, hostPid)
        assertThat(state.register(hostPid, windowA1, relayR1, gate)).isEqualTo(WindowRouteState.Result.ACCEPTED)

        // Registration alone cannot authorize add; only the exact G acknowledgement enables it.
        assertThat(state.claimAdd(hostPid, relayR1)).isEqualTo(WindowRouteState.Result.REJECTED)
        assertThat(state.completeAdd(hostPid, relayR1)).isEqualTo(WindowRouteState.Result.REJECTED)
        assertThat(state.isReady()).isFalse()
        assertThat(state.markReady(relayR1)).isEqualTo(WindowRouteState.Result.ACCEPTED)
        assertThat(state.isReady()).isTrue()

        // Wrong PID or wrong relay rejected
        assertThat(state.claimAdd(200, relayR1)).isEqualTo(WindowRouteState.Result.REJECTED)
        val foreignRelay = WindowHandle()
        assertThat(state.claimAdd(hostPid, foreignRelay)).isEqualTo(WindowRouteState.Result.REJECTED)

        // First valid claim accepted
        assertThat(state.claimAdd(hostPid, relayR1)).isEqualTo(WindowRouteState.Result.ACCEPTED)

        // Second claim rejected (single-add enforcement)
        assertThat(state.claimAdd(hostPid, relayR1)).isEqualTo(WindowRouteState.Result.REJECTED)
    }

    @Test
    fun completeAddRecordsReturnAndPreventsAnotherClaim() {
        val state = WindowRouteState<WindowHandle>(lease, hostPid)
        state.register(hostPid, windowA1, relayR1, gate)
        assertThat(state.markReady(relayR1)).isEqualTo(WindowRouteState.Result.ACCEPTED)
        state.claimAdd(hostPid, relayR1)

        assertThat(state.hasAddReturned()).isFalse()
        assertThat(state.completeAdd(hostPid, relayR1)).isEqualTo(WindowRouteState.Result.ACCEPTED)
        assertThat(state.hasAddReturned()).isTrue()
        assertThat(state.isLiveRoute()).isTrue()

        // Attempting to re-claim add after completion rejected
        assertThat(state.claimAdd(hostPid, relayR1)).isEqualTo(WindowRouteState.Result.REJECTED)
    }

    @Test
    fun completeAddFailsIfLeaseExpiresInFlight() {
        val state = WindowRouteState<WindowHandle>(lease, hostPid)
        state.register(hostPid, windowA1, relayR1, gate)
        assertThat(state.markReady(relayR1)).isEqualTo(WindowRouteState.Result.ACCEPTED)
        state.claimAdd(hostPid, relayR1)

        // Lease expires while add was in-flight
        lease.close(GestureLeaseState.CloseReason.EXPIRED)

        assertThat(state.completeAdd(hostPid, relayR1)).isEqualTo(WindowRouteState.Result.TERMINAL)
        assertThat(state.hasAddReturned()).isFalse()
        assertThat(state.isLiveRoute()).isFalse()
    }

    @Test
    fun closeIsTerminalAndClearsReferences() {
        val state = WindowRouteState<WindowHandle>(lease, hostPid)
        state.register(hostPid, windowA1, relayR1, gate)
        state.close()

        assertThat(state.isLiveRoute()).isFalse()
        assertThat(state.matchesWindow(windowA1)).isFalse()
        assertThat(state.matchesRelay(relayR1)).isFalse()
        assertThat(state.claimAdd(hostPid, relayR1)).isEqualTo(WindowRouteState.Result.TERMINAL)
        assertThat(state.register(hostPid, windowA1, relayR1, gate)).isEqualTo(WindowRouteState.Result.TERMINAL)
        assertThat(state.markReady(relayR1)).isEqualTo(WindowRouteState.Result.TERMINAL)
        assertThat(state.isReady()).isFalse()
    }

    @Test
    fun readyRequiresRegisteredExactRelayAndCannotBeAcknowledgedTwice() {
        val state = WindowRouteState<WindowHandle>(lease, hostPid)
        assertThat(state.markReady(relayR1)).isEqualTo(WindowRouteState.Result.REJECTED)
        state.register(hostPid, windowA1, relayR1, gate)
        assertThat(state.markReady(WindowHandle())).isEqualTo(WindowRouteState.Result.REJECTED)
        assertThat(state.claimAdd(hostPid, relayR1)).isEqualTo(WindowRouteState.Result.REJECTED)
        assertThat(state.markReady(relayR1)).isEqualTo(WindowRouteState.Result.ACCEPTED)
        assertThat(state.markReady(relayR1)).isEqualTo(WindowRouteState.Result.REJECTED)
        assertThat(state.claimAdd(hostPid, relayR1)).isEqualTo(WindowRouteState.Result.ACCEPTED)
        assertThat(state.markReady(relayR1)).isEqualTo(WindowRouteState.Result.REJECTED)
        assertThat(state.completeAdd(hostPid, relayR1)).isEqualTo(WindowRouteState.Result.ACCEPTED)
        assertThat(state.markReady(relayR1)).isEqualTo(WindowRouteState.Result.REJECTED)
    }

    @Test
    fun ownerDeathOrReleaseBeforeReadyIsTerminal() {
        for (reason in listOf(GestureLeaseState.CloseReason.OWNER_DIED, GestureLeaseState.CloseReason.RELEASED)) {
            val localLease = GestureLeaseState { nowMs }
            val state = WindowRouteState<WindowHandle>(localLease, hostPid)
            state.register(hostPid, windowA1, relayR1, gate)
            localLease.close(reason)
            assertThat(state.markReady(relayR1)).isEqualTo(WindowRouteState.Result.TERMINAL)
            assertThat(state.isReady()).isFalse()
            assertThat(state.claimAdd(hostPid, relayR1)).isEqualTo(WindowRouteState.Result.TERMINAL)
        }
    }

    @Test
    fun readyDoesNotSurviveOwnerDeathOrLeaseExpiryAndNeverRearms() {
        for (reason in listOf(GestureLeaseState.CloseReason.OWNER_DIED, GestureLeaseState.CloseReason.EXPIRED)) {
            val localLease = GestureLeaseState { nowMs }
            val state = WindowRouteState<WindowHandle>(localLease, hostPid)
            state.register(hostPid, windowA1, relayR1, gate)
            assertThat(state.markReady(relayR1)).isEqualTo(WindowRouteState.Result.ACCEPTED)
            localLease.close(reason)
            assertThat(state.isReady()).isFalse()
            assertThat(state.claimAdd(hostPid, relayR1)).isEqualTo(WindowRouteState.Result.TERMINAL)
            assertThat(state.markReady(relayR1)).isEqualTo(WindowRouteState.Result.TERMINAL)
        }
    }

    @Test
    fun actualClockExpiryBeforeReadyRejectsTheLateAcknowledgement() {
        val state = WindowRouteState<WindowHandle>(lease, hostPid)
        state.register(hostPid, windowA1, relayR1, gate)
        nowMs += GestureLeaseState.LEASE_MS
        assertThat(state.markReady(relayR1)).isEqualTo(WindowRouteState.Result.TERMINAL)
        assertThat(state.claimAdd(hostPid, relayR1)).isEqualTo(WindowRouteState.Result.TERMINAL)
        assertThat(state.isReady()).isFalse()
    }

    @Test
    fun concurrentReadyAndCloseCannotLeaveAnAddCapableClosedRoute() {
        val state = WindowRouteState<WindowHandle>(lease, hostPid)
        state.register(hostPid, windowA1, relayR1, gate)
        val start = CountDownLatch(1)
        val workers = Executors.newFixedThreadPool(2)
        try {
            val ready = workers.submit<WindowRouteState.Result> {
                check(start.await(5, TimeUnit.SECONDS))
                state.markReady(relayR1)
            }
            val close = workers.submit {
                check(start.await(5, TimeUnit.SECONDS))
                state.close()
            }
            start.countDown()
            assertThat(ready.get(5, TimeUnit.SECONDS)).isIn(listOf(
                WindowRouteState.Result.ACCEPTED, WindowRouteState.Result.TERMINAL,
            ))
            close.get(5, TimeUnit.SECONDS)
            assertThat(state.isReady()).isFalse()
            assertThat(state.claimAdd(hostPid, relayR1)).isEqualTo(WindowRouteState.Result.TERMINAL)
            assertThat(state.markReady(relayR1)).isEqualTo(WindowRouteState.Result.TERMINAL)
            assertThat(state.matchesRelay(relayR1)).isFalse()
        } finally {
            start.countDown()
            workers.shutdownNow()
        }
    }
}
