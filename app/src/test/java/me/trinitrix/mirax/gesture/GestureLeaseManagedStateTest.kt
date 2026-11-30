package me.trinitrix.mirax.gesture

import com.google.common.truth.Truth.assertThat
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import org.junit.Test

/** Tests the shared production lease and its actual admission consumers, not a second lease model. */
class GestureLeaseManagedStateTest {
    /** Reference identities for the actual pairing and route state, without Android Binder stubs. */
    private class Handle

    @Test
    fun untrackedManagedRenewalCannotArmOrExtendTheHostOnlyLease() {
        val now = AtomicLong(1_000L)
        val lease = GestureLeaseState(now::get)
        now.set(1_500L)
        assertThat(lease.renewManaged()).isNull()
        val snapshot = lease.snapshot()
        assertThat(snapshot.nowMs).isEqualTo(1_500L)
        assertThat(snapshot.hostDeadlineMs).isEqualTo(4_000L)
        assertThat(snapshot.managedMainDeadlineMs).isNull()
        assertThat(snapshot.deadlineMs).isEqualTo(4_000L)
        assertThat(snapshot.activeDeadlineMs).isEqualTo(4_000L)
    }

    @Test
    fun managedTrackingBeginsOnceWithoutRenewingHostAndKeepsSnapshotsImmutable() {
        val now = AtomicLong(10_000L)
        val lease = GestureLeaseState(now::get)
        now.set(10_731L)
        val first = lease.beginManagedTracking()
        now.set(11_000L)
        val duplicate = lease.beginManagedTracking()
        assertThat(first.nowMs).isEqualTo(10_731L)
        assertThat(first.hostDeadlineMs).isEqualTo(13_000L)
        assertThat(first.managedMainDeadlineMs).isEqualTo(13_731L)
        assertThat(first.deadlineMs).isEqualTo(13_000L)
        assertThat(duplicate.nowMs).isEqualTo(11_000L)
        assertThat(duplicate.hostDeadlineMs).isEqualTo(first.hostDeadlineMs)
        assertThat(duplicate.managedMainDeadlineMs).isEqualTo(first.managedMainDeadlineMs)
        assertThat(duplicate.activeDeadlineMs).isEqualTo(13_000L)
    }

    @Test
    fun eachRenewalUpdatesOnlyItsOwnMemberAndReturnsTheEffectiveMinimum() {
        val now = AtomicLong(0L)
        val lease = GestureLeaseState(now::get)
        val initial = lease.beginManagedTracking()
        now.set(500L)
        val host = lease.renew()
        assertThat(host.nowMs).isEqualTo(500L)
        assertThat(host.hostDeadlineMs).isEqualTo(3_500L)
        assertThat(host.managedMainDeadlineMs).isEqualTo(3_000L)
        assertThat(host.deadlineMs).isEqualTo(3_000L)
        now.set(1_000L)
        val managed = requireNotNull(lease.renewManaged())
        assertThat(managed.nowMs).isEqualTo(1_000L)
        assertThat(managed.hostDeadlineMs).isEqualTo(3_500L)
        assertThat(managed.managedMainDeadlineMs).isEqualTo(4_000L)
        assertThat(managed.activeDeadlineMs).isEqualTo(3_500L)
        assertThat(initial.hostDeadlineMs).isEqualTo(3_000L)
        assertThat(initial.managedMainDeadlineMs).isEqualTo(3_000L)
        assertThat(initial.nowMs).isEqualTo(0L)
    }

    @Test
    fun bothHealthyMembersRemainValidForMoreThan120FiveHundredMillisecondCycles() {
        val now = AtomicLong(0L)
        val lease = GestureLeaseState(now::get)
        lease.beginManagedTracking()
        var previousDeadline = lease.snapshot().deadlineMs
        repeat(121) {
            now.addAndGet(GestureLeaseState.MAIN_HEARTBEAT_MS)
            val host = lease.renew()
            assertThat(host.closeReason).isNull()
            assertThat(host.hostDeadlineMs).isEqualTo(now.get() + 3_000L)
            assertThat(host.deadlineMs).isAtLeast(previousDeadline)
            val managed = requireNotNull(lease.renewManaged())
            assertThat(managed.closeReason).isNull()
            assertThat(managed.managedMainDeadlineMs).isEqualTo(now.get() + 3_000L)
            assertThat(managed.hostDeadlineMs).isEqualTo(now.get() + 3_000L)
            assertThat(managed.activeDeadlineMs).isEqualTo(now.get() + 3_000L)
            previousDeadline = managed.deadlineMs
        }
        assertThat(now.get()).isEqualTo(60_500L)
        assertThat(lease.snapshot().activeDeadlineMs).isEqualTo(63_500L)
    }

    @Test
    fun hostRenewalsCannotMaskManagedMainExpiryAtEquality() {
        val now = AtomicLong(0L)
        val lease = GestureLeaseState(now::get)
        lease.beginManagedTracking()
        repeat(5) {
            now.addAndGet(500L)
            assertThat(lease.renew().activeDeadlineMs).isEqualTo(3_000L)
        }
        now.set(3_000L)
        val expired = lease.renew()
        assertThat(expired.closeReason).isEqualTo(GestureLeaseState.CloseReason.MANAGED_MAIN_EXPIRED)
        assertThat(expired.hostDeadlineMs).isEqualTo(5_500L)
        assertThat(expired.managedMainDeadlineMs).isEqualTo(3_000L)
        assertThat(expired.deadlineMs).isEqualTo(3_000L)
        assertThat(expired.activeDeadlineMs).isEqualTo(GestureLeaseState.NO_DEADLINE_MS)
        assertThat(requireNotNull(lease.renewManaged()).activeDeadlineMs).isEqualTo(GestureLeaseState.NO_DEADLINE_MS)
    }

    @Test
    fun managedPulsesCannotMaskHostExpiryAtEquality() {
        val now = AtomicLong(0L)
        val lease = GestureLeaseState(now::get)
        lease.beginManagedTracking()
        repeat(5) {
            now.addAndGet(500L)
            assertThat(requireNotNull(lease.renewManaged()).activeDeadlineMs).isEqualTo(3_000L)
        }
        now.set(3_000L)
        val expired = requireNotNull(lease.renewManaged())
        assertThat(expired.closeReason).isEqualTo(GestureLeaseState.CloseReason.EXPIRED)
        assertThat(expired.hostDeadlineMs).isEqualTo(3_000L)
        assertThat(expired.managedMainDeadlineMs).isEqualTo(5_500L)
        assertThat(expired.activeDeadlineMs).isEqualTo(GestureLeaseState.NO_DEADLINE_MS)
        assertThat(lease.renew().activeDeadlineMs).isEqualTo(GestureLeaseState.NO_DEADLINE_MS)
    }

    @Test
    fun equalMemberDeadlinesPreserveHostExpiryAndLateBeginCannotRearm() {
        val now = AtomicLong(0L)
        val lease = GestureLeaseState(now::get)
        lease.beginManagedTracking()
        now.set(3_000L)
        val expired = lease.beginManagedTracking()
        assertThat(expired.closeReason).isEqualTo(GestureLeaseState.CloseReason.EXPIRED)
        assertThat(expired.hostDeadlineMs).isEqualTo(3_000L)
        assertThat(expired.managedMainDeadlineMs).isEqualTo(3_000L)
        now.set(4_000L)
        assertThat(lease.beginManagedTracking().activeDeadlineMs).isEqualTo(GestureLeaseState.NO_DEADLINE_MS)
        assertThat(lease.close(GestureLeaseState.CloseReason.RELEASED).closeReason)
            .isEqualTo(GestureLeaseState.CloseReason.EXPIRED)
    }

    @Test
    fun earlierManagedDeadlineWinsEvenWhenBothExpiredBeforeObservation() {
        val now = AtomicLong(0L)
        val lease = GestureLeaseState(now::get)
        lease.beginManagedTracking()
        now.set(2_500L)
        lease.renew()
        now.set(6_000L)
        assertThat(lease.snapshot().closeReason).isEqualTo(GestureLeaseState.CloseReason.MANAGED_MAIN_EXPIRED)
        assertThat(lease.close(GestureLeaseState.CloseReason.DESTROYED).closeReason)
            .isEqualTo(GestureLeaseState.CloseReason.MANAGED_MAIN_EXPIRED)
    }

    @Test
    fun beginAfterHostExpiryReleaseOrInvalidClockCannotCreateManagedTracking() {
        val now = AtomicLong(0L)
        val expired = GestureLeaseState(now::get)
        now.set(3_000L)
        assertThat(expired.beginManagedTracking().managedMainDeadlineMs).isNull()
        assertThat(expired.snapshot().closeReason).isEqualTo(GestureLeaseState.CloseReason.EXPIRED)
        val released = GestureLeaseState { 0L }
        released.close(GestureLeaseState.CloseReason.RELEASED)
        assertThat(released.beginManagedTracking().managedMainDeadlineMs).isNull()
        assertThat(released.snapshot().closeReason).isEqualTo(GestureLeaseState.CloseReason.RELEASED)
        val invalid = GestureLeaseState { -1L }
        assertThat(invalid.beginManagedTracking().managedMainDeadlineMs).isNull()
        assertThat(invalid.snapshot().closeReason).isEqualTo(GestureLeaseState.CloseReason.INVALID_CLOCK)
    }

    @Test
    fun managedRenewalRejectsNegativeAndBackwardTimeWithoutLosingFirstCause() {
        for (invalidNow in listOf(-1L, 99L)) {
            val now = AtomicLong(100L)
            val lease = GestureLeaseState(now::get)
            lease.beginManagedTracking()
            now.set(invalidNow)
            val invalid = requireNotNull(lease.renewManaged())
            assertThat(invalid.closeReason).isEqualTo(GestureLeaseState.CloseReason.INVALID_CLOCK)
            assertThat(invalid.hostDeadlineMs).isEqualTo(3_100L)
            assertThat(invalid.managedMainDeadlineMs).isEqualTo(3_100L)
            now.set(200L)
            assertThat(lease.renew().activeDeadlineMs).isEqualTo(GestureLeaseState.NO_DEADLINE_MS)
            assertThat(requireNotNull(lease.renewManaged()).activeDeadlineMs).isEqualTo(GestureLeaseState.NO_DEADLINE_MS)
        }
    }

    @Test
    fun managedRenewalOverflowFailsClosedWithoutWrappingEitherMember() {
        val now = AtomicLong(Long.MAX_VALUE - 3_000L)
        val lease = GestureLeaseState(now::get)
        lease.beginManagedTracking()
        now.incrementAndGet()
        val invalid = requireNotNull(lease.renewManaged())
        assertThat(invalid.closeReason).isEqualTo(GestureLeaseState.CloseReason.INVALID_CLOCK)
        assertThat(invalid.hostDeadlineMs).isEqualTo(Long.MAX_VALUE)
        assertThat(invalid.managedMainDeadlineMs).isEqualTo(Long.MAX_VALUE)
        assertThat(invalid.activeDeadlineMs).isEqualTo(GestureLeaseState.NO_DEADLINE_MS)
    }

    @Test
    fun initialManagedDeadlineOverflowCannotArmEvenWithALiveHostDeadline() {
        val now = AtomicLong(Long.MAX_VALUE - 3_000L)
        val lease = GestureLeaseState(now::get)
        now.incrementAndGet()
        val invalid = lease.beginManagedTracking()
        assertThat(invalid.closeReason).isEqualTo(GestureLeaseState.CloseReason.INVALID_CLOCK)
        assertThat(invalid.hostDeadlineMs).isEqualTo(Long.MAX_VALUE)
        assertThat(invalid.managedMainDeadlineMs).isNull()
    }

    @Test
    fun concurrentCloseHostAndManagedRenewalCannotReopenOrRearm() {
        val now = AtomicLong(100L)
        val lease = GestureLeaseState(now::get)
        lease.beginManagedTracking()
        now.set(200L)
        val start = CyclicBarrier(3)
        val workers = Executors.newFixedThreadPool(3)
        try {
            val results = listOf(
                workers.submit<GestureLeaseState.Snapshot> { start.await(5, TimeUnit.SECONDS); lease.renew() },
                workers.submit<GestureLeaseState.Snapshot> {
                    start.await(5, TimeUnit.SECONDS)
                    requireNotNull(lease.renewManaged())
                },
                workers.submit<GestureLeaseState.Snapshot> {
                    start.await(5, TimeUnit.SECONDS)
                    lease.close(GestureLeaseState.CloseReason.RELEASED)
                },
            )
            results.forEach { it.get(10, TimeUnit.SECONDS) }
            assertThat(lease.snapshot().closeReason).isEqualTo(GestureLeaseState.CloseReason.RELEASED)
            assertThat(lease.renew().activeDeadlineMs).isEqualTo(GestureLeaseState.NO_DEADLINE_MS)
            assertThat(requireNotNull(lease.renewManaged()).activeDeadlineMs).isEqualTo(GestureLeaseState.NO_DEADLINE_MS)
            assertThat(lease.beginManagedTracking().activeDeadlineMs).isEqualTo(GestureLeaseState.NO_DEADLINE_MS)
        } finally {
            workers.shutdownNow()
        }
    }

    @Test
    fun concurrentManagedExpiryHostRenewalManagedRenewalAndCloseAllObserveExpiry() {
        val now = AtomicLong(0L)
        val lease = GestureLeaseState(now::get)
        lease.beginManagedTracking()
        now.set(500L)
        lease.renew()
        now.set(3_000L)
        val start = CyclicBarrier(3)
        val workers = Executors.newFixedThreadPool(3)
        try {
            val results = listOf(
                workers.submit<GestureLeaseState.Snapshot> { start.await(5, TimeUnit.SECONDS); lease.renew() },
                workers.submit<GestureLeaseState.Snapshot> {
                    start.await(5, TimeUnit.SECONDS)
                    requireNotNull(lease.renewManaged())
                },
                workers.submit<GestureLeaseState.Snapshot> {
                    start.await(5, TimeUnit.SECONDS)
                    lease.close(GestureLeaseState.CloseReason.RELEASED)
                },
            )
            for (result in results) {
                val snapshot = result.get(10, TimeUnit.SECONDS)
                assertThat(snapshot.closeReason).isEqualTo(GestureLeaseState.CloseReason.MANAGED_MAIN_EXPIRED)
                assertThat(snapshot.hostDeadlineMs).isEqualTo(3_500L)
                assertThat(snapshot.managedMainDeadlineMs).isEqualTo(3_000L)
                assertThat(snapshot.activeDeadlineMs).isEqualTo(GestureLeaseState.NO_DEADLINE_MS)
            }
        } finally {
            workers.shutdownNow()
        }
    }

    @Test
    fun managedExpiryInvalidatesTheSamePairingAndReadyRouteWithoutATimerWrapper() {
        val now = AtomicLong(0L)
        val lease = GestureLeaseState(now::get)
        val pairing = ManagedSessionPairing<Handle>(lease, 100, 200)
        val route = WindowRouteState<Handle>(lease, 100)
        val lifetime = Handle()
        val session = Handle()
        val relay = Handle()
        pairing.claimOwner(300, lifetime)
        pairing.completeRegistration(300, lifetime)
        lease.beginManagedTracking()
        pairing.claimSession(300, lifetime, session)
        pairing.completePair(300, lifetime, session)
        route.register(100, Handle(), relay, Handle())
        route.markReady(relay)
        assertThat(pairing.isPaired(300, lifetime, session)).isTrue()
        assertThat(route.isReady()).isTrue()
        now.set(2_500L)
        lease.renew()
        now.set(3_000L)
        assertThat(pairing.isPaired(300, lifetime, session)).isFalse()
        assertThat(pairing.isRegistered(300, lifetime)).isFalse()
        assertThat(route.claimAdd(100, relay)).isEqualTo(WindowRouteState.Result.TERMINAL)
        assertThat(route.isReady()).isFalse()
        assertThat(lease.snapshot().closeReason).isEqualTo(GestureLeaseState.CloseReason.MANAGED_MAIN_EXPIRED)
    }

    @Test
    fun closeRetainsMemberDeadlinesAndFirstCauseWithoutLateResurrection() {
        val now = AtomicLong(100L)
        val lease = GestureLeaseState(now::get)
        lease.beginManagedTracking()
        val closed = lease.close(GestureLeaseState.CloseReason.OWNER_DIED)
        assertThat(lease.close(GestureLeaseState.CloseReason.DESTROYED)).isEqualTo(closed)
        now.set(101L)
        val late = lease.beginManagedTracking()
        assertThat(late.closeReason).isEqualTo(GestureLeaseState.CloseReason.OWNER_DIED)
        assertThat(late.hostDeadlineMs).isEqualTo(3_100L)
        assertThat(late.managedMainDeadlineMs).isEqualTo(3_100L)
        assertThat(late.activeDeadlineMs).isEqualTo(GestureLeaseState.NO_DEADLINE_MS)
    }

    @Test
    fun absoluteMappingUsesCurrentElapsedInsteadOfAStaleSnapshotDelay() {
        val now = AtomicLong(1_000L)
        val lease = GestureLeaseState(now::get)
        val observed = lease.snapshot()
        val elapsedNow = 3_000L
        val uptimeNow = 10_000L
        val mapped = observed.expiryUptimeMs(elapsedNow, uptimeNow)
        val pushedBySnapshotDelay = uptimeNow + (observed.deadlineMs - observed.nowMs)

        assertThat(observed.nowMs).isEqualTo(1_000L)
        assertThat(observed.deadlineMs).isEqualTo(4_000L)
        assertThat(mapped).isEqualTo(11_000L)
        assertThat(mapped).isLessThan(pushedBySnapshotDelay)
    }

    @Test
    fun delayedPostAndExpiredInstantStayOnTheOriginalDeadline() {
        val observed = GestureLeaseState { 1_000L }.snapshot()

        assertThat(observed.expiryUptimeMs(3_999L, 50_000L)).isEqualTo(50_001L)
        assertThat(observed.expiryUptimeMs(4_000L, 50_000L)).isEqualTo(50_000L)
        assertThat(observed.expiryUptimeMs(6_500L, 8_000L)).isEqualTo(5_500L)
        assertThat(observed.expiryUptimeMs(20_000L, 100L)).isEqualTo(0L)
    }

    @Test
    fun staleSnapshotCanOnlyScheduleAnEarlierCheckThanTheLiveDeadline() {
        val now = AtomicLong(0L)
        val lease = GestureLeaseState(now::get)
        val stale = lease.snapshot()
        now.set(1_000L)
        val live = lease.renew()
        val elapsedNow = 1_500L
        val uptimeNow = 20_000L

        assertThat(stale.deadlineMs).isEqualTo(3_000L)
        assertThat(live.deadlineMs).isEqualTo(4_000L)
        assertThat(stale.expiryUptimeMs(elapsedNow, uptimeNow)).isEqualTo(21_500L)
        assertThat(live.expiryUptimeMs(elapsedNow, uptimeNow)).isEqualTo(22_500L)
    }

    @Test
    fun terminalNegativeAndOverflowMappingsProduceNoUptime() {
        val now = AtomicLong(0L)
        val lease = GestureLeaseState(now::get)
        val open = lease.snapshot()
        now.set(3_000L)
        val expired = lease.snapshot()
        val negativeNow = GestureLeaseState.Snapshot(-1L, 2_999L, null)
        val negativeDeadline = GestureLeaseState.Snapshot(1_000L, -1L, null)

        assertThat(expired.closeReason).isEqualTo(GestureLeaseState.CloseReason.EXPIRED)
        assertThat(expired.expiryUptimeMs(3_000L, 9_000L)).isNull()
        assertThat(open.expiryUptimeMs(-1L, 5_000L)).isNull()
        assertThat(open.expiryUptimeMs(1_000L, -1L)).isNull()
        assertThat(negativeNow.expiryUptimeMs(0L, 1L)).isNull()
        assertThat(negativeDeadline.expiryUptimeMs(1_000L, 1L)).isNull()
        assertThat(open.expiryUptimeMs(1_000L, Long.MAX_VALUE - 1_999L)).isNull()
        assertThat(open.expiryUptimeMs(1_000L, Long.MAX_VALUE - 2_000L)).isEqualTo(Long.MAX_VALUE)
    }
}
