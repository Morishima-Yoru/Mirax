package me.trinitrix.mirax.gesture

import android.content.Context
import android.hardware.display.DisplayManager
import android.os.PowerManager
import android.view.Display
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * One unacquired partial-wake hold for a single W activation.
 *
 * @param newHold Builds the platform hold. It must not acquire.
 * @param onEnabledLost Runs only after a published hold later reports disabled.
 *   The callback must not run under [stateLock]; W retires from it.
 * @param releaseHold Releases the exact claimed handle outside [stateLock].
 * @param awaitAck Completes the enabled wait. A false result is terminal even when the listener already stored the first ack.
 */
internal class GestureLeaseSleepFence(
    private val newHold: () -> GestureLeaseSleepHold,
    private val onEnabledLost: () -> Unit,
    private val releaseHold: (GestureLeaseSleepHold) -> Unit,
    private val awaitAck: (CountDownLatch) -> Boolean = { latch ->
        latch.await(ACK_WAIT_MS, TimeUnit.MILLISECONDS)
    },
) {
    private val stateLock = ReentrantLock()
    private val ack = CountDownLatch(1)
    private var started = false
    private var terminal = false
    private var enabled = false
    private var lostNotified = false
    private var acquireReturned = false
    private var acquireFailed = false
    private var releaseTaken = false
    private var firstAck: Boolean? = null
    private var hold: GestureLeaseSleepHold? = null

    /**
     * @param stillLive Authoritative owner/lease recheck after the enabled ack, never under [stateLock].
     * @return Whether this call published the one hold. Failures release it when [GestureLeaseSleepHold.acquire] returned.
     * @throws InterruptedException If the ack wait was interrupted; closes the fence and restores the interrupt flag.
     */
    fun acquireEnabled(stillLive: () -> Boolean): Boolean {
        val begin = stateLock.withLock {
            if (terminal || started) false else {
                started = true
                true
            }
        }
        if (!begin) return false
        val created = try {
            newHold()
        } catch (error: Exception) {
            stateLock.withLock {
                terminal = true
                acquireFailed = true
            }
            throw error
        }
        try {
            created.setStateListener(::onPlatformState)
        } catch (error: Exception) {
            stateLock.withLock {
                terminal = true
                acquireFailed = true
            }
            throw error
        }
        val skipAcquire = stateLock.withLock {
            hold = created
            terminal
        }
        if (skipAcquire) return false
        try {
            created.acquire()
        } catch (error: Exception) {
            stateLock.withLock {
                terminal = true
                acquireFailed = true
            }
            throw error
        }
        stateLock.withLock { acquireReturned = true }
        val waitCompleted = try {
            awaitAck(ack)
        } catch (error: InterruptedException) {
            try {
                stopAndRelease()
            } catch (releaseError: Exception) {
                if (releaseError !== error) error.addSuppressed(releaseError)
            } finally {
                Thread.currentThread().interrupt()
            }
            throw error
        }
        if (!waitCompleted) return stopAndRelease()
        val acked = stateLock.withLock { !terminal && firstAck == true }
        if (!acked || !stillLive()) return stopAndRelease()
        val published = stateLock.withLock {
            if (terminal || firstAck != true) {
                false
            } else {
                enabled = true
                true
            }
        }
        if (!published) return stopAndRelease()
        return true
    }

    /** Local terminal. Wakes the ack wait and does not release. */
    fun markClosed() {
        stateLock.withLock { terminal = true }
        ack.countDown()
    }

    /** @return After the lock is dropped, releases the one acquired handle at most once. */
    fun releaseOutstanding() {
        val claimed = stateLock.withLock { claimLocked() }
        if (claimed != null) releaseHold(claimed)
    }

    /**
     * Records one platform callback. A disable after publication reports [onEnabledLost] outside the lock.
     *
     * @param enabledNow Server enabled acknowledgement, not the client held flag.
     */
    fun onPlatformState(enabledNow: Boolean) {
        val notifyLost = stateLock.withLock {
            if (terminal) return@withLock false
            if (firstAck == null) firstAck = enabledNow
            if (enabledNow) return@withLock false
            terminal = true
            if (enabled && !lostNotified) {
                lostNotified = true
                true
            } else {
                false
            }
        }
        ack.countDown()
        if (notifyLost) onEnabledLost()
    }

    /** @return Whether the caller already holds the fence lock. Tests use this to reject nested release. */
    fun holdsStateLock(): Boolean = stateLock.isHeldByCurrentThread

    /** @return False after the one handle was claimed, never acquired, or acquire failed. */
    private fun claimLocked(): GestureLeaseSleepHold? {
        val current = hold ?: return null
        if (!acquireReturned || acquireFailed || releaseTaken) return null
        releaseTaken = true
        return current
    }

    private fun stopAndRelease(): Boolean {
        stateLock.withLock { terminal = true }
        releaseOutstanding()
        return false
    }

    companion object {
        const val ACK_WAIT_MS = 500L
        const val PARTIAL_WAKE_LOCK_TAG = "Mirax:GestureLease"
    }
}

/**
 * @param sameOwner Exact activation that linked H, not a later caller.
 * @param retired Helper already chose a terminal exit.
 * @param activeDeadlineMs Server effective deadline, or [GestureLeaseState.NO_DEADLINE_MS] when closed.
 * @return Whether arm may publish the opaque token.
 */
internal fun allowArmedPublication(sameOwner: Boolean, retired: Boolean, activeDeadlineMs: Long): Boolean =
    sameOwner && !retired && activeDeadlineMs != GestureLeaseState.NO_DEADLINE_MS

/**
 * Public PowerManager hold bound to the default display child context.
 * Caller sets the listener and calls [GestureLeaseSleepHold.acquire] once. This function does neither.
 *
 * @param context W's package context, not a shell context.
 * @param executor Callback executor. It must not be the thread that waits, and it must not release.
 * @param expectedOpPackage Attribution package required before any acquire.
 */
internal fun createGestureLeaseSleepHold(
    context: Context,
    executor: Executor,
    expectedOpPackage: String,
): GestureLeaseSleepHold {
    val displayManager = context.getSystemService(DisplayManager::class.java)
        ?: error("DisplayManager unavailable")
    val display = displayManager.getDisplay(Display.DEFAULT_DISPLAY)
        ?: error("default display unavailable")
    val displayContext = context.createDisplayContext(display)
    if (displayContext.opPackageName != expectedOpPackage) error("display context op package mismatch")
    val powerManager = displayContext.getSystemService(PowerManager::class.java)
        ?: error("PowerManager unavailable")
    val wakeLock = powerManager.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, GestureLeaseSleepFence.PARTIAL_WAKE_LOCK_TAG)
    return PlatformGestureLeaseSleepHold(wakeLock, executor)
}

/** One public partial wake lock. No timeout acquire, work source, or wakeup flag. */
internal interface GestureLeaseSleepHold {
    /** @param listener Installed before [acquire]. */
    fun setStateListener(listener: GestureLeaseSleepListener)

    /** Untimed acquire. A second call on this instance is not a server retry. */
    fun acquire()

    /** One matching release after [acquire] has returned. */
    fun release()
}

/** @param enabled True only for this hold's own server enabled notification. */
internal fun interface GestureLeaseSleepListener {
    fun onStateChanged(enabled: Boolean)
}

private class PlatformGestureLeaseSleepHold(
    private val wakeLock: PowerManager.WakeLock,
    private val executor: Executor,
) : GestureLeaseSleepHold {
    override fun setStateListener(listener: GestureLeaseSleepListener) {
        wakeLock.setStateListener(executor, PowerManager.WakeLockStateListener { enabled ->
            listener.onStateChanged(enabled)
        })
    }

    override fun acquire() {
        wakeLock.acquire()
    }

    override fun release() {
        wakeLock.release()
    }
}
