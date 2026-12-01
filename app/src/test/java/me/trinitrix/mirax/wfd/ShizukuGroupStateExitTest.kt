package me.trinitrix.mirax.wfd

import com.google.common.truth.Truth.assertThat
import me.trinitrix.mirax.session.WfdOwner
import me.trinitrix.mirax.shell.IMiraxShellService
import org.junit.After
import org.junit.Before
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * PLY-015 AC8: bounded SHIZUKU sync query.
 *
 * A never-returning Binder getter must not park groupState() past the frozen
 * helper budget (250 ms per wait, 1,000 ms total); the caller exits with null
 * and the next query still runs after the binding changes.
 */
class ShizukuGroupStateExitTest {
    private var previousBinding: WfdOwnerBridge.OwnerBinding? = null
    private var oldReadTimeoutMs = 0L
    private var oldQuantum: ((Int) -> Long)? = null

    @Before
    fun captureSeams() {
        oldReadTimeoutMs = WfdOwnerBridge.groupReadTimeoutMs
        oldQuantum = WfdOwnerBridge.groupReadQuantumNanos
        WfdOwnerBridge.groupReadTimeoutMs = 10L
        WfdOwnerBridge.groupReadQuantumNanos = { _ -> TimeUnit.MILLISECONDS.toNanos(10L) }
    }

    @After
    fun restoreSeams() {
        WfdOwnerBridge.groupReadTimeoutMs = oldReadTimeoutMs
        oldQuantum?.let { WfdOwnerBridge.groupReadQuantumNanos = it }
        previousBinding?.let { WfdOwnerBridge.restoreBindingForTest(it) }
        previousBinding = null
    }

    /** Never-returning getter: caller exits with null within the request deadline. */
    @Test(timeout = 10_000)
    fun blockedShizukuQuery_exitsWithNullWithinDeadline() {
        val started = System.nanoTime()
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val calls = AtomicInteger()
        previousBinding = WfdOwnerBridge.setBindingForTest(
            WfdOwner.SHIZUKU,
            stubService(
                onGroupState = {
                    calls.incrementAndGet()
                    entered.countDown()
                    // Park past the real 1,000 ms deadline; release in finally.
                    check(release.await(5, TimeUnit.SECONDS)) { "query worker leaked" }
                    "UP 192.0.2.9"
                },
            ),
        )
        try {
            val reply = WfdOwnerBridge.groupState()

            assertThat(reply).isNull()
            check(entered.await(5, TimeUnit.SECONDS)) { "query never ran" }
            assertThat(calls.get()).isEqualTo(1)
            val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started)
            assertThat(elapsedMs).isLessThan(5_000L)
        } finally {
            release.countDown()
        }
    }

    /** Stuck worker then binding change: replacement query runs and returns. */
    @Test(timeout = 10_000)
    fun stuckWorker_thenBindingChange_replacementQuerySucceeds() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        previousBinding = WfdOwnerBridge.setBindingForTest(
            WfdOwner.SHIZUKU,
            stubService(
                onGroupState = {
                    entered.countDown()
                    release.await(5, TimeUnit.SECONDS)
                    "STALE"
                },
            ),
        )
        try {
            assertThat(WfdOwnerBridge.groupState()).isNull()
            check(entered.await(5, TimeUnit.SECONDS)) { "first query never ran" }
            // Same owner + new service clears the stuck slot; next query must pass.
            WfdOwnerBridge.setBindingForTest(WfdOwner.SHIZUKU, stubService { "UP 192.0.2.9" })

            assertThat(WfdOwnerBridge.groupState()).isEqualTo("UP 192.0.2.9")
        } finally {
            release.countDown()
        }
    }

    /** Timely getter: reply preserved, both wait seam and deadline observed. */
    @Test(timeout = 10_000)
    fun timelyShizukuQuery_returnsReply() {
        val waits = AtomicInteger()
        WfdOwnerBridge.groupReadQuantumNanos = { _ ->
            waits.incrementAndGet()
            TimeUnit.MILLISECONDS.toNanos(10L)
        }
        previousBinding = WfdOwnerBridge.setBindingForTest(
            WfdOwner.SHIZUKU,
            stubService { "UP 192.0.2.9" },
        )

        val reply = WfdOwnerBridge.groupState()

        assertThat(reply).isEqualTo("UP 192.0.2.9")
        assertThat(waits.get()).isAtLeast(1)
    }

    /** Throwing getter: caller exits with null, no stuck slot. */
    @Test(timeout = 10_000)
    fun throwingShizukuQuery_returnsNullAndReleasesSlot() {
        previousBinding = WfdOwnerBridge.setBindingForTest(
            WfdOwner.SHIZUKU,
            stubService { throw android.os.RemoteException("fixture down") },
        )

        assertThat(WfdOwnerBridge.groupState()).isNull()
        // Slot released: a later timely query must still run.
        WfdOwnerBridge.setBindingForTest(WfdOwner.SHIZUKU, stubService { "DOWN" })

        assertThat(WfdOwnerBridge.groupState()).isEqualTo("DOWN")
    }

    private fun stubService(onGroupState: () -> String?): IMiraxShellService =
        object : IMiraxShellService {
            override fun asBinder(): android.os.IBinder? = null
            override fun advertise(broadcastName: String?, modesCsv: String?) = Unit
            override fun stopAdvertise() = Unit
            override fun endSession() = Unit
            override fun groupState(): String? = onGroupState()
            override fun wmSize(displayId: Int): String? = null
            override fun forgetAllPairings() = Unit
            override fun getPairingState(): String = "UNPAIRED"
            override fun isListening(): Boolean = false
            override fun destroy() = Unit
        }
}
