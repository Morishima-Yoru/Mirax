package me.trinitrix.mirax.helper

import android.os.Bundle
import android.os.IBinder
import android.os.Process
import android.os.SystemClock
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.google.common.truth.Truth.assertThat
import me.trinitrix.mirax.gesture.BrokerSlot
import me.trinitrix.mirax.gesture.GestureLeaseNonce
import me.trinitrix.mirax.gesture.GestureLeaseRendezvous
import me.trinitrix.mirax.gesture.GestureLeaseRendezvousProvider
import me.trinitrix.mirax.gesture.HelperGestureConnections
import me.trinitrix.mirax.gesture.HelperGestureTransport
import me.trinitrix.mirax.gesture.IGestureLeaseService
import me.trinitrix.mirax.baseline.DeviceBaselineRule
import me.trinitrix.mirax.baseline.Preconditions
import me.trinitrix.mirax.gesture.SocketHelperGestureTransport
import me.trinitrix.mirax.host.HelperClient
import org.junit.Assert.assertThrows
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

/** Opt-in tracer for an isolated device with no Shizuku Binder and an APK-classpath shell Helper. */
@RunWith(AndroidJUnit4::class)
class HelperGestureLeaseDeviceTest {
    @get:Rule
    val baseline = DeviceBaselineRule("helper-gesture")

    @Test(timeout = 45_000)
    fun shellHelper_publishesAndKillsUnarmedLease() {
        Preconditions.require(
            InstrumentationRegistry.getArguments().getString("helperTestMode") == "lease",
            "helperTestMode=lease required",
        )
        val app = InstrumentationRegistry.getInstrumentation().targetContext
        val uid = Process.myUid()
        assertThat(app.packageName).isEqualTo("me.trinitrix.mirax")
        assertThat(uid).isAtLeast(Process.FIRST_APPLICATION_UID)
        assertThat(uid).isEqualTo(app.applicationInfo.uid)
        assertThat(app.packageManager.getPackagesForUid(uid)?.singleOrNull()).isEqualTo(app.packageName)
        report("client_uid=$uid client_pid=${Process.myPid()}")

        val helper: HelperGestureTransport = SocketHelperGestureTransport
        assertThat(helper.helperUid()).isEqualTo(SHELL_UID)
        val beaconBefore = beaconState()
        report("beacon_before=$beaconBefore")

        val registry = GestureLeaseRendezvousProvider.registry
        val nonce = GestureLeaseNonce.generate()
        val slot = BrokerSlot.A
        val nonceId = HelperCommandChannel.nonceId(nonce)
        val tag = "c115-$nonceId"
        val published = CompletableFuture<GestureLeaseRendezvous.Received<IGestureLeaseService>>()
        val start = SystemClock.elapsedRealtime()
        val expires = start + HelperGestureConnections.RENDEZVOUS_TIMEOUT_MS
        assertThat(registry.register(nonce, slot, expires, start) { published.complete(it) }).isTrue()
        report("registered lease_nonce_id=$nonceId slot=$slot")
        var deathObserved = false
        try {
            assertThat(helper.spawnGestureLease(slot, tag, nonce)).isEqualTo("OK")
            report("spawn_reply=OK lease_nonce_id=$nonceId elapsed_ms=${SystemClock.elapsedRealtime() - start}")
            val watchdog = published.get((expires - SystemClock.elapsedRealtime()).coerceAtLeast(0), TimeUnit.MILLISECONDS)
            assertThat(watchdog.callingUid).isEqualTo(SHELL_UID)
            assertThat(watchdog.callingPid).isGreaterThan(0)
            assertThat(watchdog.slot).isEqualTo(slot)
            assertThat(registry.cancel(nonce)).isFalse()
            val endpoint = watchdog.handle.asBinder()
            val died = CountDownLatch(1)
            val death = IBinder.DeathRecipient(died::countDown)
            endpoint.linkToDeath(death, 0)
            try {
                val noOwner = assertThrows(SecurityException::class.java) { watchdog.handle.deadline(null) }
                assertThat(noOwner).hasMessageThat().contains("lease has not armed")
                val identity = "lease_nonce_id=$nonceId slot=${watchdog.slot} publisher_uid=${watchdog.callingUid} " +
                    "child_pid=${watchdog.callingPid}"
                report("published unarmed=true $identity elapsed_ms=${SystemClock.elapsedRealtime() - start}")
                wrongSlotDoesNotPublish(helper)
                assertThat(endpoint.isBinderAlive).isTrue()

                val killStart = SystemClock.elapsedRealtime()
                assertThat(helper.killGestureLease(tag)).isEqualTo("OK")
                report("kill_reply=OK $identity elapsed_ms=${SystemClock.elapsedRealtime() - killStart}")
                assertThat(died.await(3, TimeUnit.SECONDS)).isTrue()
                assertThat(endpoint.pingBinder()).isFalse()
                deathObserved = true
                report("binder_dead $identity elapsed_ms=${SystemClock.elapsedRealtime() - killStart}")
                assertThat(helper.killGestureLease(tag)).isEqualTo("OK")
                assertThat(endpoint.pingBinder()).isFalse()
                report("repeat_kill_reply=OK binder_dead=true $identity")
            } finally {
                endpoint.unlinkToDeath(death, 0)
            }
        } finally {
            registry.cancel(nonce)
            if (!deathObserved) cleanup(helper, tag)
        }

        assertThat(helper.helperUid()).isEqualTo(SHELL_UID)
        val beaconAfter = beaconState()
        assertThat(beaconAfter).isEqualTo(beaconBefore)
        report("beacon_after=$beaconAfter elapsed_ms=${SystemClock.elapsedRealtime() - start}")
    }

    /**
     * @param helper Production transport; the wrong-slot child must really start, not publish.
     */
    private fun wrongSlotDoesNotPublish(helper: HelperGestureTransport) {
        val registry = GestureLeaseRendezvousProvider.registry
        val nonce = GestureLeaseNonce.generate()
        val nonceId = HelperCommandChannel.nonceId(nonce)
        val tag = "c115-$nonceId"
        val unexpected = CompletableFuture<GestureLeaseRendezvous.Received<IGestureLeaseService>>()
        val start = SystemClock.elapsedRealtime()
        val expires = start + HelperGestureConnections.RENDEZVOUS_TIMEOUT_MS
        assertThat(registry.register(nonce, BrokerSlot.A, expires, start) { unexpected.complete(it) }).isTrue()
        report("registered lease_nonce_id=$nonceId slot=A")
        try {
            assertThat(helper.spawnGestureLease(BrokerSlot.B, tag, nonce)).isEqualTo("OK")
            report("wrong_slot_spawn_reply=OK lease_nonce_id=$nonceId slot=B")
            assertThrows(TimeoutException::class.java) { unexpected.get(3, TimeUnit.SECONDS) }
            assertThat(registry.cancel(nonce)).isTrue()
            report("no_publication lease_nonce_id=$nonceId slot=B elapsed_ms=${SystemClock.elapsedRealtime() - start}")
        } finally {
            registry.cancel(nonce)
            cleanup(helper, tag)
        }
    }

    /** @return The isolated Helper's read-only WFD state, without advertising or stopping. */
    private fun beaconState(): List<String> {
        val listening = HelperClient.exchange("LISTENING", timeoutMs = 750)
        val group = HelperClient.exchangeBounded("GROUP_V2", timeoutMs = 750, maxSingleLineBytes = 512)
        assertThat(listening).isEqualTo("NO")
        assertThat(group).startsWith("V2 ")
        return listOf(listening, group, HelperClient.exchange("PAIRING_STATE", timeoutMs = 750))
    }

    /**
     * @param helper Production transport for best-effort failure cleanup.
     * @param tag This test's exact launch tag.
     */
    private fun cleanup(helper: HelperGestureTransport, tag: String) {
        runCatching { check(helper.killGestureLease(tag) == "OK") }
            .onFailure { Log.w(TAG, "cleanup failed tag=$tag", it) }
    }

    /** @param event Correlation marker; never contains a raw lease nonce. */
    private fun report(event: String) {
        Log.i(TAG, event)
        InstrumentationRegistry.getInstrumentation().sendStatus(1, Bundle().apply { putString("lease_event", event) })
    }

    private companion object {
        const val SHELL_UID = 2000
        const val TAG = "MiraxHelperLeaseDevice"
    }
}
