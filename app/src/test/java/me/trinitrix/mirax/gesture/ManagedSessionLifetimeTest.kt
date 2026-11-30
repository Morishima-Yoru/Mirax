package me.trinitrix.mirax.gesture

import com.google.common.truth.Truth.assertThat
import java.util.concurrent.CountDownLatch
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.junit.Test

/** Exercises the same process-lifetime state used by the real broker, not Android Binder stubs. */
class ManagedSessionLifetimeTest {
    @Test
    fun initialClaimAndSingleCompletionRecordRealOwnerIdentity() {
        val lifetime = ManagedSessionLifetime()
        assertThat(lifetime.phase()).isEqualTo(ManagedSessionLifetime.Phase.NEW)
        assertThat(lifetime.ownerPid()).isEqualTo(0)
        assertThat(lifetime.claimOpen(123)).isTrue()
        assertThat(lifetime.phase()).isEqualTo(ManagedSessionLifetime.Phase.OPENING)
        assertThat(lifetime.ownerPid()).isEqualTo(123)
        assertThat(lifetime.completeOpen()).isTrue()
        assertThat(lifetime.phase()).isEqualTo(ManagedSessionLifetime.Phase.OPEN)
        assertThat(lifetime.completeOpen()).isFalse()
    }

    @Test
    fun invalidPidDoesNotClaimAnActivation() {
        val lifetime = ManagedSessionLifetime()
        assertThat(lifetime.claimOpen(0)).isFalse()
        assertThat(lifetime.claimOpen(-1)).isFalse()
        assertThat(lifetime.phase()).isEqualTo(ManagedSessionLifetime.Phase.NEW)
        assertThat(lifetime.ownerPid()).isEqualTo(0)
        assertThat(lifetime.claimOpen(123)).isTrue()
    }

    @Test
    fun duplicateOpenNeverReplacesTheFirstOwner() {
        val lifetime = ManagedSessionLifetime()
        assertThat(lifetime.claimOpen(123)).isTrue()
        assertThat(lifetime.claimOpen(456)).isFalse()
        assertThat(lifetime.ownerPid()).isEqualTo(123)
        assertThat(lifetime.completeOpen()).isTrue()
        assertThat(lifetime.claimOpen(123)).isFalse()
    }

    @Test
    fun closeBeforeClaimIsPermanentAndIdempotent() {
        val lifetime = ManagedSessionLifetime()
        assertThat(lifetime.close()).isTrue()
        assertThat(lifetime.close()).isFalse()
        assertThat(lifetime.claimOpen(123)).isFalse()
        assertThat(lifetime.completeOpen()).isFalse()
        assertThat(lifetime.phase()).isEqualTo(ManagedSessionLifetime.Phase.CLOSED)
    }

    @Test
    fun closeDuringNativeOpenRejectsLateCompletion() {
        val lifetime = ManagedSessionLifetime()
        assertThat(lifetime.claimOpen(123)).isTrue()
        assertThat(lifetime.close()).isTrue()
        assertThat(lifetime.completeOpen()).isFalse()
        assertThat(lifetime.claimOpen(123)).isFalse()
        assertThat(lifetime.ownerPid()).isEqualTo(123)
    }

    @Test
    fun sharedProcessLifetimeRemainsTerminalAcrossServiceGenerations() {
        val processLifetime = ManagedSessionLifetime()
        val firstServiceGeneration = processLifetime
        assertThat(firstServiceGeneration.claimOpen(123)).isTrue()
        assertThat(firstServiceGeneration.completeOpen()).isTrue()
        assertThat(firstServiceGeneration.close()).isTrue()
        val laterServiceGeneration = processLifetime
        assertThat(laterServiceGeneration.claimOpen(456)).isFalse()
        assertThat(laterServiceGeneration.completeOpen()).isFalse()
        assertThat(laterServiceGeneration.phase()).isEqualTo(ManagedSessionLifetime.Phase.CLOSED)
        assertThat(laterServiceGeneration.ownerPid()).isEqualTo(123)
    }

    @Test
    fun ownerCloseBeforeOpenPinsCallerAndCannotBeReopened() {
        val lifetime = ManagedSessionLifetime()
        assertThat(lifetime.closeOwner(0)).isEqualTo(ManagedSessionLifetime.OwnerCloseResult.REJECTED)
        assertThat(lifetime.closeOwner(123)).isEqualTo(ManagedSessionLifetime.OwnerCloseResult.CLOSED)
        assertThat(lifetime.closeOwner(123)).isEqualTo(ManagedSessionLifetime.OwnerCloseResult.ALREADY_CLOSED)
        assertThat(lifetime.closeOwner(456)).isEqualTo(ManagedSessionLifetime.OwnerCloseResult.REJECTED)
        assertThat(lifetime.ownerPid()).isEqualTo(123)
        assertThat(lifetime.claimOpen(123)).isFalse()
    }

    @Test
    fun stalePreClaimAuthorizationCannotCloseAnotherOpeningOwner() {
        val lifetime = ManagedSessionLifetime()
        assertThat(lifetime.ownerPid()).isEqualTo(0)
        assertThat(lifetime.claimOpen(123)).isTrue()
        assertThat(lifetime.closeOwner(456)).isEqualTo(ManagedSessionLifetime.OwnerCloseResult.REJECTED)
        assertThat(lifetime.phase()).isEqualTo(ManagedSessionLifetime.Phase.OPENING)
        assertThat(lifetime.completeOpen()).isTrue()
        assertThat(lifetime.closeOwner(123)).isEqualTo(ManagedSessionLifetime.OwnerCloseResult.CLOSED)
    }

    @Test
    fun concurrentOpenClaimsHaveExactlyOneWinner() {
        val lifetime = ManagedSessionLifetime()
        val start = CyclicBarrier(4)
        val executor = Executors.newFixedThreadPool(4)
        try {
            val claims = (1..4).map { pid ->
                executor.submit<Boolean> {
                    start.await(5, TimeUnit.SECONDS)
                    lifetime.claimOpen(pid)
                }
            }
            assertThat(claims.count { it.get(10, TimeUnit.SECONDS) }).isEqualTo(1)
            assertThat(lifetime.ownerPid()).isIn(listOf(1, 2, 3, 4))
            assertThat(lifetime.completeOpen()).isTrue()
            assertThat(lifetime.claimOpen(999)).isFalse()
        } finally {
            executor.shutdownNow()
        }
    }

    @Test
    fun concurrentCloseWinsBeforeOpenCompletionWithoutRearming() {
        val lifetime = ManagedSessionLifetime()
        val opening = CountDownLatch(1)
        val closed = CountDownLatch(1)
        val executor = Executors.newFixedThreadPool(2)
        try {
            val opener = executor.submit<Boolean> {
                check(lifetime.claimOpen(123))
                opening.countDown()
                check(closed.await(5, TimeUnit.SECONDS))
                lifetime.completeOpen()
            }
            val closer = executor.submit {
                check(opening.await(5, TimeUnit.SECONDS))
                check(lifetime.close())
                closed.countDown()
            }
            closer.get(10, TimeUnit.SECONDS)
            assertThat(opener.get(10, TimeUnit.SECONDS)).isFalse()
            assertThat(lifetime.claimOpen(456)).isFalse()
            assertThat(lifetime.phase()).isEqualTo(ManagedSessionLifetime.Phase.CLOSED)
        } finally {
            executor.shutdownNow()
        }
    }
}
