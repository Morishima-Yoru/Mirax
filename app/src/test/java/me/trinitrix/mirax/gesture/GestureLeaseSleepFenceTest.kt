package me.trinitrix.mirax.gesture

import com.google.common.truth.Truth.assertThat
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.junit.Test

/** Production fence seam with a typed fake hold. No PowerManager, Binder, or sleep proof. */
class GestureLeaseSleepFenceTest {
    @Test
    fun timeoutWithoutEnabledAckReleasesOnceAndSkipsTheLiveCheck() {
        val started = fence()
        var checks = 0
        val beganNs = System.nanoTime()

        assertThat(started.fence.acquireEnabled { checks += 1; true }).isFalse()

        val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - beganNs)
        assertThat(GestureLeaseSleepFence.ACK_WAIT_MS).isEqualTo(500L)
        assertThat(elapsedMs).isAtLeast(GestureLeaseSleepFence.ACK_WAIT_MS)
        assertThat(checks).isEqualTo(0)
        assertThat(started.hold.acquires).isEqualTo(1)
        assertThat(started.hold.releases).isEqualTo(1)
        started.fence.releaseOutstanding()
        assertThat(started.hold.releases).isEqualTo(1)
    }

    @Test
    fun interruptedAckWaitReleasesOnceAndPreservesBothCauses() {
        val hold = RecordingHold()
        val interruption = InterruptedException("ack wait interrupted")
        val releaseFailure = IllegalStateException("release failed")
        val fence = GestureLeaseSleepFence(
            newHold = { hold },
            onEnabledLost = { error("interrupted hold was published") },
            releaseHold = { claimed ->
                claimed.release()
                throw releaseFailure
            },
            awaitAck = { throw interruption },
        )
        hold.lockHeld = fence::holdsStateLock

        val outcome = try {
            runCatching { fence.acquireEnabled { error("interrupted wait reached live check") } }
                .also { assertThat(Thread.currentThread().isInterrupted).isTrue() }
        } finally {
            Thread.interrupted()
        }

        assertThat(outcome.exceptionOrNull()).isSameInstanceAs(interruption)
        assertThat(interruption.suppressed.asList()).containsExactly(releaseFailure)
        assertThat(hold.releases).isEqualTo(1)
        fence.markClosed()
        fence.releaseOutstanding()
        assertThat(fence.acquireEnabled { true }).isFalse()
        assertThat(hold.acquires).isEqualTo(1)
        assertThat(hold.releases).isEqualTo(1)
    }

    @Test
    fun falseAckReleasesOnceWithoutPublishing() {
        val started = fence(signal = false)
        var checks = 0

        assertThat(started.fence.acquireEnabled { checks += 1; true }).isFalse()

        assertThat(checks).isEqualTo(0)
        assertThat(started.hold.acquires).isEqualTo(1)
        assertThat(started.hold.releases).isEqualTo(1)
        assertThat(started.lost).isEqualTo(0)
    }

    @Test
    fun trueAckPublishesOnceAndRejectsASecondHold() {
        val started = fence(signal = true)
        var checks = 0

        assertThat(started.fence.acquireEnabled { checks += 1; true }).isTrue()
        assertThat(started.fence.acquireEnabled { true }).isFalse()

        assertThat(checks).isEqualTo(1)
        assertThat(started.hold.acquires).isEqualTo(1)
        assertThat(started.hold.releases).isEqualTo(0)
        started.fence.markClosed()
        started.fence.releaseOutstanding()
        assertThat(started.hold.releases).isEqualTo(1)
    }

    @Test
    fun closeBeforeStartCreatesNoHold() {
        var created = 0
        lateinit var fence: GestureLeaseSleepFence
        fence = GestureLeaseSleepFence(
            newHold = { created += 1; error("hold created after close") },
            onEnabledLost = {},
            releaseHold = { error("nothing acquired") },
        )

        fence.markClosed()

        assertThat(fence.acquireEnabled { true }).isFalse()
        assertThat(created).isEqualTo(0)
    }

    @Test
    fun closeWhenListenerInstalledSkipsAcquire() {
        val started = fence()
        started.hold.closeOnListen = { started.fence.markClosed() }

        assertThat(started.fence.acquireEnabled { true }).isFalse()

        assertThat(started.hold.listenerInstalled).isTrue()
        assertThat(started.hold.acquires).isEqualTo(0)
        assertThat(started.hold.releases).isEqualTo(0)
    }

    @Test
    fun closeDuringAcquireReleasesOnlyAfterAcquireReturns() {
        val started = fence()
        val entered = CountDownLatch(1)
        val block = CountDownLatch(1)
        started.hold.entered = entered
        started.hold.block = block
        val pool = Executors.newSingleThreadExecutor()
        try {
            val result = pool.submit<Boolean> { started.fence.acquireEnabled { true } }
            assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue()
            assertThat(started.fence.acquireEnabled { true }).isFalse()
            started.fence.markClosed()
            started.fence.releaseOutstanding()
            assertThat(started.hold.acquires).isEqualTo(1)
            assertThat(started.hold.releases).isEqualTo(0)
            block.countDown()
            assertThat(result.get(5, TimeUnit.SECONDS)).isFalse()
            assertThat(started.hold.releases).isEqualTo(1)
            started.fence.releaseOutstanding()
            assertThat(started.hold.releases).isEqualTo(1)
        } finally {
            block.countDown()
            pool.shutdownNow()
        }
    }

    @Test
    fun lateTrueAfterCloseDoesNotPublish() {
        val started = fence()
        val entered = CountDownLatch(1)
        val block = CountDownLatch(1)
        started.hold.entered = entered
        started.hold.block = block
        val pool = Executors.newSingleThreadExecutor()
        try {
            val result = pool.submit<Boolean> { started.fence.acquireEnabled { true } }
            assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue()
            started.fence.markClosed()
            started.fence.onPlatformState(true)
            assertThat(started.hold.releases).isEqualTo(0)
            block.countDown()
            assertThat(result.get(5, TimeUnit.SECONDS)).isFalse()
            assertThat(started.hold.acquires).isEqualTo(1)
            assertThat(started.hold.releases).isEqualTo(1)
        } finally {
            block.countDown()
            pool.shutdownNow()
        }
    }

    @Test
    fun duplicateCallbacksDoNotReacquireOrDoubleRelease() {
        val accepted = fence(signal = true, signalCount = 2)
        assertThat(accepted.fence.acquireEnabled { true }).isTrue()
        assertThat(accepted.hold.acquires).isEqualTo(1)
        assertThat(accepted.lost).isEqualTo(0)
        accepted.fence.markClosed()
        accepted.fence.releaseOutstanding()
        accepted.fence.releaseOutstanding()
        assertThat(accepted.hold.releases).isEqualTo(1)

        val rejected = fence(signal = false, signalCount = 2)
        assertThat(rejected.fence.acquireEnabled { true }).isFalse()
        assertThat(rejected.hold.acquires).isEqualTo(1)
        assertThat(rejected.hold.releases).isEqualTo(1)
        assertThat(rejected.lost).isEqualTo(0)
        rejected.fence.onPlatformState(true)
        assertThat(rejected.fence.acquireEnabled { true }).isFalse()
        assertThat(rejected.hold.acquires).isEqualTo(1)
    }

    @Test
    fun failedAcquireDoesNotReleaseAndSecondCallCreatesNoHold() {
        val started = fence()
        started.hold.throwOnAcquire = true
        var thrown: Throwable? = null
        try {
            started.fence.acquireEnabled { true }
        } catch (error: IllegalStateException) {
            thrown = error
        }

        assertThat(thrown).isInstanceOf(IllegalStateException::class.java)
        assertThat(started.hold.acquires).isEqualTo(1)
        assertThat(started.hold.releases).isEqualTo(0)
        assertThat(started.fence.acquireEnabled { true }).isFalse()
        assertThat(started.hold.acquires).isEqualTo(1)
        started.fence.releaseOutstanding()
        assertThat(started.hold.releases).isEqualTo(0)
    }

    @Test
    fun unavailableFactoryDoesNotAcquire() {
        var created = 0
        lateinit var fence: GestureLeaseSleepFence
        fence = GestureLeaseSleepFence(
            newHold = { created += 1; error("default display unavailable") },
            onEnabledLost = {},
            releaseHold = { error("nothing acquired") },
        )
        var thrown: Throwable? = null
        try {
            fence.acquireEnabled { true }
        } catch (error: IllegalStateException) {
            thrown = error
        }

        assertThat(thrown).isInstanceOf(IllegalStateException::class.java)
        assertThat(created).isEqualTo(1)
        assertThat(fence.acquireEnabled { true }).isFalse()
        assertThat(created).isEqualTo(1)
    }

    @Test
    fun liveCheckFailureDoesNotPublish() {
        val started = fence(signal = true)
        var checks = 0

        assertThat(started.fence.acquireEnabled { checks += 1; false }).isFalse()

        assertThat(checks).isEqualTo(1)
        assertThat(started.hold.releases).isEqualTo(1)
        assertThat(started.fence.acquireEnabled { true }).isFalse()
        assertThat(started.hold.acquires).isEqualTo(1)
    }

    @Test
    fun enabledLossNotifiesOnceOutsideTheLockAndReleasesOnce() {
        val started = fence(signal = true)
        assertThat(started.fence.acquireEnabled { true }).isTrue()

        started.fence.onPlatformState(false)
        started.fence.onPlatformState(false)

        assertThat(started.lost).isEqualTo(1)
        assertThat(started.lostOutsideLock).isTrue()
        assertThat(started.hold.releases).isEqualTo(0)
        started.fence.releaseOutstanding()
        started.fence.releaseOutstanding()
        assertThat(started.hold.releases).isEqualTo(1)
    }

    @Test
    fun publicationRequiresTheSameOwnerAnOpenHelperAndALiveDeadline() {
        assertThat(allowArmedPublication(sameOwner = true, retired = false, activeDeadlineMs = 3_000L)).isTrue()
        assertThat(allowArmedPublication(sameOwner = false, retired = false, activeDeadlineMs = 3_000L)).isFalse()
        assertThat(allowArmedPublication(sameOwner = true, retired = true, activeDeadlineMs = 3_000L)).isFalse()
        assertThat(
            allowArmedPublication(
                sameOwner = true,
                retired = false,
                activeDeadlineMs = GestureLeaseState.NO_DEADLINE_MS,
            ),
        ).isFalse()
    }

    @Test
    fun failedWaitRejectsEnabledCallbackDeliveredBeforeTheResultIsConsumed() {
        val hold = RecordingHold()
        lateinit var fence: GestureLeaseSleepFence
        val started = Started(hold)
        fence = GestureLeaseSleepFence(
            newHold = { hold },
            onEnabledLost = {
                started.lostOutsideLock = !fence.holdsStateLock()
                started.lost += 1
            },
            releaseHold = { claimed -> claimed.release() },
            awaitAck = { latch ->
                // Real listener runs before the false wait result is consumed.
                hold.dispatchInstalled(true)
                check(latch.count == 0L)
                false
            },
        )
        hold.lockHeld = { fence.holdsStateLock() }
        started.fence = fence
        var checks = 0

        assertThat(fence.acquireEnabled { checks += 1; true }).isFalse()

        assertThat(checks).isEqualTo(0)
        assertThat(hold.acquires).isEqualTo(1)
        assertThat(hold.releases).isEqualTo(1)
        assertThat(started.lost).isEqualTo(0)
        fence.onPlatformState(true)
        fence.onPlatformState(false)
        assertThat(fence.acquireEnabled { true }).isFalse()
        assertThat(hold.acquires).isEqualTo(1)
        assertThat(hold.releases).isEqualTo(1)
        assertThat(started.lost).isEqualTo(0)
        fence.releaseOutstanding()
        assertThat(hold.releases).isEqualTo(1)
    }

    private fun fence(signal: Boolean? = null, signalCount: Int = 1): Started {
        val hold = RecordingHold()
        lateinit var fence: GestureLeaseSleepFence
        val started = Started(hold)
        fence = GestureLeaseSleepFence(
            newHold = { hold },
            onEnabledLost = {
                started.lostOutsideLock = !fence.holdsStateLock()
                started.lost += 1
            },
            releaseHold = { claimed -> claimed.release() },
        )
        hold.lockHeld = { fence.holdsStateLock() }
        hold.signal = signal
        hold.signalCount = signalCount
        started.fence = fence
        return started
    }

    private class Started(val hold: RecordingHold) {
        lateinit var fence: GestureLeaseSleepFence
        var lost: Int = 0
        var lostOutsideLock: Boolean = false
    }

    private class RecordingHold : GestureLeaseSleepHold {
        var acquires: Int = 0
        var releases: Int = 0
        var listenerInstalled: Boolean = false
        var throwOnAcquire: Boolean = false
        var signal: Boolean? = null
        var signalCount: Int = 1
        var block: CountDownLatch? = null
        var entered: CountDownLatch? = null
        var closeOnListen: (() -> Unit)? = null
        lateinit var lockHeld: () -> Boolean
        private var listener: GestureLeaseSleepListener? = null

        override fun setStateListener(listener: GestureLeaseSleepListener) {
            check(acquires == 0)
            listenerInstalled = true
            this.listener = listener
            closeOnListen?.invoke()
        }

        fun dispatchInstalled(enabled: Boolean) {
            requireNotNull(listener).onStateChanged(enabled)
        }

        override fun acquire() {
            check(listener != null)
            acquires += 1
            entered?.countDown()
            block?.let { check(it.await(5, TimeUnit.SECONDS)) { "blocked acquire was not released" } }
            if (throwOnAcquire) error("acquire failed")
            val value = signal ?: return
            val callback = requireNotNull(listener)
            repeat(signalCount) { callback.onStateChanged(value) }
        }

        override fun release() {
            check(!lockHeld())
            releases += 1
        }
    }
}
