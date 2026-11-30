package me.trinitrix.mirax.gesture

import com.google.common.truth.Truth.assertThat
import java.util.concurrent.CountDownLatch
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import org.junit.Test

/** Exercises the production lease state without Android stubs or a second lease implementation. */
class GestureLeaseStateTest {
    @Test
    fun initialDeadlineUsesFixedServerDuration() {
        val now = AtomicLong(10_000L)
        val lease = GestureLeaseState(now::get)

        assertThat(lease.snapshot().deadlineMs).isEqualTo(13_000L)
        assertThat(lease.snapshot().closeReason).isNull()
        assertThat(GestureLeaseState.LEASE_MS).isEqualTo(3_000L)
        // Bootstrap must be strictly larger than the steady-state lease: it also covers a cold
        // Shizuku UserService process start, measured at 2.8-3.7s on the reference device.
        assertThat(GestureLeaseState.BOOTSTRAP_MS).isGreaterThan(GestureLeaseState.LEASE_MS)
        assertThat(GestureLeaseState.MAIN_HEARTBEAT_MS).isEqualTo(500L)
    }

    @Test
    fun renewalReturnsExactNewServerDeadline() {
        val now = AtomicLong(10_000L)
        val lease = GestureLeaseState(now::get)
        now.set(10_731L)

        val renewed = lease.renew()

        assertThat(renewed.nowMs).isEqualTo(10_731L)
        assertThat(renewed.deadlineMs).isEqualTo(13_731L)
        assertThat(renewed.activeDeadlineMs).isEqualTo(13_731L)
        assertThat(lease.snapshot()).isEqualTo(renewed)
    }

    @Test
    fun healthyRenewalsRemainValidBeyondFiftySeconds() {
        val now = AtomicLong(0L)
        val lease = GestureLeaseState(now::get)

        repeat(240) {
            now.addAndGet(GestureLeaseState.MAIN_HEARTBEAT_MS)
            val renewed = lease.renew()
            assertThat(renewed.closeReason).isNull()
            assertThat(renewed.activeDeadlineMs).isEqualTo(now.get() + 3_000L)
        }

        assertThat(now.get()).isEqualTo(120_000L)
        assertThat(lease.snapshot().activeDeadlineMs).isEqualTo(123_000L)
    }

    @Test
    fun oneMillisecondBeforeDeadlineMayRenew() {
        val now = AtomicLong(0L)
        val lease = GestureLeaseState(now::get)
        now.set(2_999L)

        assertThat(lease.renew().activeDeadlineMs).isEqualTo(5_999L)
    }

    @Test
    fun renewalAtDeadlineExpiresWithoutExtendingIt() {
        val now = AtomicLong(0L)
        val lease = GestureLeaseState(now::get)
        now.set(3_000L)

        val expired = lease.renew()

        assertThat(expired.closeReason).isEqualTo(GestureLeaseState.CloseReason.EXPIRED)
        assertThat(expired.deadlineMs).isEqualTo(3_000L)
        assertThat(expired.activeDeadlineMs).isEqualTo(GestureLeaseState.NO_DEADLINE_MS)
    }

    @Test
    fun observationExpiresAndLaterRenewalCannotResurrect() {
        val now = AtomicLong(5L)
        val lease = GestureLeaseState(now::get)
        now.set(3_006L)
        assertThat(lease.snapshot().closeReason).isEqualTo(GestureLeaseState.CloseReason.EXPIRED)
        now.set(50_000L)

        assertThat(lease.renew().activeDeadlineMs).isEqualTo(GestureLeaseState.NO_DEADLINE_MS)
        assertThat(lease.renew().deadlineMs).isEqualTo(3_005L)
    }

    @Test
    fun closePreventsRenewalAndPreservesFirstReason() {
        val now = AtomicLong(5L)
        val lease = GestureLeaseState(now::get)

        val closed = lease.close(GestureLeaseState.CloseReason.RELEASED)
        assertThat(lease.close(GestureLeaseState.CloseReason.DESTROYED)).isEqualTo(closed)
        now.set(6L)

        assertThat(lease.renew().closeReason).isEqualTo(GestureLeaseState.CloseReason.RELEASED)
        assertThat(lease.renew().activeDeadlineMs).isEqualTo(GestureLeaseState.NO_DEADLINE_MS)
        assertThat(lease.renew().deadlineMs).isEqualTo(3_005L)
    }

    @Test
    fun closeAtDeadlineRecordsExpiryRatherThanRelease() {
        val now = AtomicLong(0L)
        val lease = GestureLeaseState(now::get)
        now.set(3_000L)

        assertThat(lease.close(GestureLeaseState.CloseReason.RELEASED).closeReason)
            .isEqualTo(GestureLeaseState.CloseReason.EXPIRED)
    }

    @Test
    fun negativeInitialTimeFailsClosedPermanently() {
        val now = AtomicLong(-1L)
        val lease = GestureLeaseState(now::get)
        assertThat(lease.snapshot().closeReason).isEqualTo(GestureLeaseState.CloseReason.INVALID_CLOCK)
        now.set(0L)

        assertThat(lease.renew().activeDeadlineMs).isEqualTo(GestureLeaseState.NO_DEADLINE_MS)
    }

    @Test
    fun backwardsTimeFailsClosedWithoutResurrection() {
        val now = AtomicLong(100L)
        val lease = GestureLeaseState(now::get)
        now.set(150L)
        lease.snapshot()
        now.set(149L)
        assertThat(lease.renew().closeReason).isEqualTo(GestureLeaseState.CloseReason.INVALID_CLOCK)
        now.set(200L)

        assertThat(lease.renew().activeDeadlineMs).isEqualTo(GestureLeaseState.NO_DEADLINE_MS)
    }

    @Test
    fun initialDeadlineOverflowFailsClosed() {
        val lease = GestureLeaseState { Long.MAX_VALUE - 2_999L }

        assertThat(lease.snapshot().closeReason).isEqualTo(GestureLeaseState.CloseReason.INVALID_CLOCK)
        assertThat(lease.snapshot().activeDeadlineMs).isEqualTo(GestureLeaseState.NO_DEADLINE_MS)
    }

    @Test
    fun renewalOverflowFailsClosedInsteadOfWrappingOrShorteningDuration() {
        val now = AtomicLong(Long.MAX_VALUE - 3_000L)
        val lease = GestureLeaseState(now::get)
        assertThat(lease.snapshot().deadlineMs).isEqualTo(Long.MAX_VALUE)
        now.incrementAndGet()

        assertThat(lease.renew().closeReason).isEqualTo(GestureLeaseState.CloseReason.INVALID_CLOCK)
        assertThat(lease.snapshot().deadlineMs).isEqualTo(Long.MAX_VALUE)
    }

    @Test
    fun maximumRepresentableDeadlineExpiresAtEquality() {
        val now = AtomicLong(Long.MAX_VALUE - 3_000L)
        val lease = GestureLeaseState(now::get)
        now.set(Long.MAX_VALUE)

        assertThat(lease.snapshot().closeReason).isEqualTo(GestureLeaseState.CloseReason.EXPIRED)
    }

    @Test
    fun equalClockReadingsRemainValid() {
        val lease = GestureLeaseState { 0L }

        assertThat(lease.renew().activeDeadlineMs).isEqualTo(3_000L)
        assertThat(lease.renew().closeReason).isNull()
    }

    @Test
    fun concurrentRenewalBeforeAndAfterCloseCannotReopenLease() {
        val now = AtomicLong(100L)
        val lease = GestureLeaseState(now::get)
        val renewed = CountDownLatch(1)
        val closed = CountDownLatch(1)
        val executor = Executors.newFixedThreadPool(2)
        try {
            val renewer = executor.submit<Long> {
                now.set(200L)
                assertThat(lease.renew().activeDeadlineMs).isEqualTo(3_200L)
                renewed.countDown()
                check(closed.await(5, TimeUnit.SECONDS))
                lease.renew().activeDeadlineMs
            }
            val closer = executor.submit {
                check(renewed.await(5, TimeUnit.SECONDS))
                lease.close(GestureLeaseState.CloseReason.RELEASED)
                closed.countDown()
            }

            closer.get(10, TimeUnit.SECONDS)
            assertThat(renewer.get(10, TimeUnit.SECONDS)).isEqualTo(GestureLeaseState.NO_DEADLINE_MS)
            assertThat(lease.snapshot().closeReason).isEqualTo(GestureLeaseState.CloseReason.RELEASED)
        } finally {
            executor.shutdownNow()
        }
    }

    @Test
    fun concurrentCloseRenewAndExpiryAtDeadlineAllObserveExpiredState() {
        val now = AtomicLong(0L)
        val lease = GestureLeaseState(now::get)
        now.set(3_000L)
        val start = CyclicBarrier(3)
        val executor = Executors.newFixedThreadPool(3)
        try {
            val results = listOf(
                executor.submit<GestureLeaseState.Snapshot> {
                    start.await(5, TimeUnit.SECONDS)
                    lease.renew()
                },
                executor.submit<GestureLeaseState.Snapshot> {
                    start.await(5, TimeUnit.SECONDS)
                    lease.close(GestureLeaseState.CloseReason.RELEASED)
                },
                executor.submit<GestureLeaseState.Snapshot> {
                    start.await(5, TimeUnit.SECONDS)
                    lease.snapshot()
                },
            )

            results.forEach { result ->
                val snapshot = result.get(10, TimeUnit.SECONDS)
                assertThat(snapshot.closeReason).isEqualTo(GestureLeaseState.CloseReason.EXPIRED)
                assertThat(snapshot.deadlineMs).isEqualTo(3_000L)
                assertThat(snapshot.activeDeadlineMs).isEqualTo(GestureLeaseState.NO_DEADLINE_MS)
            }
        } finally {
            executor.shutdownNow()
        }
    }
}
