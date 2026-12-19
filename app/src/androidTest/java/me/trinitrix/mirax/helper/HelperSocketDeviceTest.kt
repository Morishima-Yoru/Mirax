package me.trinitrix.mirax.helper

import android.net.LocalServerSocket
import android.os.Bundle
import android.os.DeadObjectException
import android.os.IBinder
import android.os.Parcel
import android.os.Process
import android.os.SystemClock
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.google.common.truth.Truth.assertThat
import me.trinitrix.mirax.host.HelperClient
import me.trinitrix.mirax.host.HelperCommandRendezvousProvider
import me.trinitrix.mirax.baseline.Preconditions
import me.trinitrix.mirax.host.HelperUnavailableException
import me.trinitrix.mirax.host.PrivilegeProbe
import me.trinitrix.mirax.baseline.DeviceBaselineRule
import org.junit.Assert.assertThrows
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.IOException
import java.net.Socket
import java.net.SocketTimeoutException
import java.security.SecureRandom
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** Opt-in tests for the production transports on isolated or explicitly provisioned devices. */
@RunWith(AndroidJUnit4::class)
class HelperSocketDeviceTest {
    @get:Rule
    val baseline = DeviceBaselineRule("helper-socket")

    @Test(timeout = 5_000)
    fun absentListener_is_classified_at_connect_before_any_command() {
        Preconditions.require(testMode() == "isolated", "helperTestMode=isolated required")
        assertThrows(HelperUnavailableException::class.java) {
            HelperClient.exchange("UID", timeoutMs = 1_000)
        }
    }

    @Test(timeout = 5_000)
    fun untrustedUnixListener_receives_no_command_and_no_fallback() {
        Preconditions.require(testMode() == "isolated", "helperTestMode=isolated required")
        LocalServerSocket(Helper.SOCKET_NAME).use { server ->
            val worker = Executors.newSingleThreadExecutor()
            try {
                val served = worker.submit<Int> {
                    server.accept().use { client ->
                        client.soTimeout = 2_000
                        client.inputStream.read()
                    }
                }
                val failure = assertThrows(IOException::class.java) { HelperClient.exchange("UID", timeoutMs = 500) }
                assertThat(failure.cause).isInstanceOf(SecurityException::class.java)
                assertThat(served.get(2, TimeUnit.SECONDS)).isEqualTo(-1)
            } finally {
                worker.shutdownNow()
            }
        }
    }

    @Test(timeout = 5_000)
    fun squat_times_out_and_fake_uid_does_not_prove_readiness() {
        Preconditions.require(testMode() == "squat", "helperTestMode=squat required")
        val start = SystemClock.elapsedRealtime()
        assertThat(PrivilegeProbe.helperUid(250)).isNull()
        val elapsed = SystemClock.elapsedRealtime() - start
        assertThat(elapsed).isLessThan(1_500)
        val failure = assertThrows(IOException::class.java) {
            HelperClient.exchange("STOP_ADVERTISE", timeoutMs = 250)
        }
        assertThat(failure).isNotInstanceOf(HelperUnavailableException::class.java)
        assertThat(failure.cause).isInstanceOf(SocketTimeoutException::class.java)
        Log.i(TAG, "squat client_uid=${Process.myUid()} uid_probe_elapsed_ms=$elapsed stop_is_unknown=true")
    }

    @Test(timeout = 15_000)
    fun partialWakes_expire_without_starving_UID() {
        Preconditions.require(testMode() == "live", "helperTestMode=live required")
        openWake("ab").use { first ->
            openWake("be").use { second ->
                val start = SystemClock.elapsedRealtime()
                assertThat(PrivilegeProbe.helperUid(250)).isEqualTo(2000)
                first.soTimeout = 7_000
                second.soTimeout = 7_000
                assertThat(first.getInputStream().read()).isEqualTo(-1)
                assertThat(second.getInputStream().read()).isEqualTo(-1)
                assertThat(SystemClock.elapsedRealtime() - start).isLessThan(7_000)
            }
        }
        assertThat(PrivilegeProbe.helperUid(250)).isEqualTo(2000)
    }

    @Test(timeout = 12_000)
    fun binder_rejects_wrong_nonce_frame_expiry_replay_and_dropped_wake() {
        Preconditions.require(testMode() == "live", "helperTestMode=live required")
        withOffer { wake, nonce, deadline, endpoint ->
            assertThrows(SecurityException::class.java) { transact(endpoint, "0".repeat(32), deadline, "UID\n") }
            assertThrows(SecurityException::class.java) { transact(endpoint, nonce, deadline, "UID") }
            assertThrows(SecurityException::class.java) { transact(endpoint, nonce, deadline, "UID\nSTOP\n") }
            assertThrows(SecurityException::class.java) { transact(endpoint, nonce, deadline, "a".repeat(4097) + "\n") }
            assertThrows(SecurityException::class.java) { transact(endpoint, nonce, SystemClock.elapsedRealtime(), "UID\n") }
            val response = transact(endpoint, nonce, deadline, "UID\n")
            assertThat(response).isEqualTo("2000\n")
            assertThrows(SecurityException::class.java) { transact(endpoint, nonce, deadline, "UID\n") }
            assertThat(wake.getInputStream().read()).isEqualTo(-1)
            openWake("$nonce\n").use { replay -> assertThat(replay.getInputStream().read()).isEqualTo(-1) }
            Log.i(TAG, "replay nonce_id=${HelperCommandChannel.nonceId(nonce)} binder_reply=${response.toByteArray().contentToString()} tcp_reply_bytes=0")
        }
        withOffer { wake, nonce, deadline, endpoint ->
            wake.shutdownOutput()
            assertThat(wake.getInputStream().read()).isEqualTo(-1)
            assertThrows(SecurityException::class.java) { transact(endpoint, nonce, deadline, "UID\n") }
        }
        assertThat(PrivilegeProbe.helperUid(250)).isEqualTo(2000)
    }

    @Test(timeout = 10_000)
    fun helperDeath_after_publication_leaves_no_command() {
        Preconditions.require(testMode() == "drop", "helperTestMode=drop required")
        withOffer { wake, nonce, deadline, endpoint ->
            val died = CountDownLatch(1)
            val death = IBinder.DeathRecipient(died::countDown)
            endpoint.linkToDeath(death, 0)
            try {
                val ready = "nonce_id=${HelperCommandChannel.nonceId(nonce)} uid=${Process.myUid()} pid=${Process.myPid()}"
                Log.i(TAG, "binder_drop_ready $ready")
                InstrumentationRegistry.getInstrumentation().sendStatus(1, Bundle().apply { putString("binder_drop_ready", ready) })
                assertThat(died.await(3, TimeUnit.SECONDS)).isTrue()
                assertThat(endpoint.isBinderAlive).isFalse()
                assertThat(wake.getInputStream().read()).isEqualTo(-1)
                assertThrows(DeadObjectException::class.java) { transact(endpoint, nonce, deadline, "UID\n") }
                Log.i(TAG, "binder_drop_confirmed $ready tcp_reply_bytes=0")
            } finally {
                endpoint.unlinkToDeath(death, 0)
            }
        }
    }

    @Test(timeout = 35_000)
    fun liveWfdCommands_preserve_probe_group_and_stop_barrier() {
        Preconditions.require(testMode() == "live", "helperTestMode=live required")
        repeat(12) {
            val start = SystemClock.elapsedRealtime()
            assertThat(PrivilegeProbe.helperUid(250)).isEqualTo(2000)
            Log.i(TAG, "UID sample=$it client_uid=${Process.myUid()} elapsed_ms=${SystemClock.elapsedRealtime() - start}")
        }
        assertThat(HelperClient.exchange("ADVERTISE\tMirax-C114-Binder")).isEqualTo("OK")
        try {
            val deadline = SystemClock.elapsedRealtime() + 15_000
            while (HelperClient.exchange("LISTENING", timeoutMs = 750) == "NO") {
                check(SystemClock.elapsedRealtime() < deadline) { "WFD did not start listening" }
                SystemClock.sleep(100)
            }
            assertThat(HelperClient.exchange("LISTENING", timeoutMs = 750)).isEqualTo("YES")
            val group = HelperClient.exchangeBounded("GROUP_V2", 750, 512)
            assertThat(group).startsWith("V2 ")
            assertThat(HelperClient.exchange("GROUP_V2", readAll = true, timeoutMs = 750)).isEqualTo("$group\n")
            val size = HelperClient.exchange("WM_SIZE", readAll = true)
            assertThat(size).contains("size:")
            assertThat(size).endsWith("\n")
            Log.i(TAG, "WFD group='$group' readAll='${size.replace("\n", "\\n")}'")
        } finally {
            assertThat(HelperClient.exchange("STOP_ADVERTISE")).isEqualTo("OK")
        }
        assertThat(HelperClient.exchange("LISTENING", timeoutMs = 750)).isEqualTo("NO")
        Log.i(TAG, "WFD stop_barrier=OK listening=NO")
    }

    @Test(timeout = 5_000)
    fun rootUnix_reports_UID_zero() {
        Preconditions.require(testMode() == "root", "helperTestMode=root required")
        assertThat(PrivilegeProbe.helperUid(250)).isEqualTo(0)
    }

    @Test(timeout = 7_000)
    fun stop_replies_before_helper_exit() {
        Preconditions.require(testMode() == "stop", "helperTestMode=stop required")
        assertThat(HelperClient.exchange("STOP")).isEqualTo("OK")
    }

    private fun withOffer(run: (Socket, String, Long, IBinder) -> Unit) {
        val nonce = ByteArray(16).also(SecureRandom()::nextBytes).toHexString()
        val now = SystemClock.elapsedRealtime()
        val deadline = now + 4_500
        val registry = HelperCommandRendezvousProvider.registry
        val offer = requireNotNull(registry.register(nonce, deadline, now))
        try {
            openWake("$nonce\n").use { socket ->
                val (uid, endpoint) = offer.get(1, TimeUnit.SECONDS)
                assertThat(uid).isEqualTo(2000)
                run(socket, nonce, deadline, endpoint)
            }
        } finally {
            registry.cancel(nonce)
        }
    }

    private fun openWake(wake: String): Socket = Socket().apply {
        connect(HelperCommandChannel.WAKE_ADDRESS, 1_000)
        soTimeout = 4_000
        getOutputStream().write(wake.toByteArray(Charsets.US_ASCII))
    }

    private fun transact(endpoint: IBinder, nonce: String, deadline: Long, frame: String): String {
        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        try {
            data.writeInterfaceToken(HelperCommandChannel.DESCRIPTOR)
            data.writeString(nonce)
            data.writeLong(deadline)
            data.writeByteArray(frame.toByteArray(Charsets.UTF_8))
            check(endpoint.transact(HelperCommandChannel.TRANSACTION_EXCHANGE, data, reply, 0))
            reply.readException()
            return requireNotNull(reply.createByteArray()).toString(Charsets.UTF_8)
        } finally {
            data.recycle()
            reply.recycle()
        }
    }

    private fun testMode(): String? = InstrumentationRegistry.getArguments().getString("helperTestMode")

    private companion object {
        const val TAG = "MiraxHelperDevice"
    }
}
