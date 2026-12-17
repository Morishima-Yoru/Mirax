package me.trinitrix.mirax.wfd

import com.google.common.truth.Truth.assertThat
import org.junit.After
import org.junit.Before
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.net.Socket
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/**
 * Endpoint and write-order behavior of [UibcTouchChannel] without sockets or Android views.
 *
 * A fake socket captures bytes in memory; the write queue is drained manually so
 * queued MOVE + UP across a cut can be observed on the old writable endpoint.
 */
class UibcEndpointOrderTest {
    private val writes = LinkedBlockingQueue<Runnable>()
    private val outputs = LinkedBlockingQueue<ByteArrayOutputStream>()
    private var previousRunner: ((Runnable) -> Unit)? = null
    private var previousFactory: (() -> Socket)? = null
    private var previousOpenRunner: ((Runnable) -> Unit)? = null
    private var previousBinder: ((android.content.Context?, Socket) -> Boolean)? = null

    @Before
    fun installInMemoryTransport() {
        previousRunner = UibcTouchChannel.writeRunner
        previousFactory = UibcTouchChannel.socketFactory
        previousOpenRunner = UibcTouchChannel.openRunner
        previousBinder = UibcTouchChannel.bindSocket
        UibcTouchChannel.writeRunner = { writes.add(it) }
        UibcTouchChannel.socketFactory = { FakeSocket(outputs) }
        UibcTouchChannel.openRunner = { it.run() }
        UibcTouchChannel.bindSocket = { _, _ -> true }
    }

    @After
    fun restoreTransport() {
        previousRunner?.let { UibcTouchChannel.writeRunner = it }
        previousFactory?.let { UibcTouchChannel.socketFactory = it }
        previousOpenRunner?.let { UibcTouchChannel.openRunner = it }
        previousBinder?.let { UibcTouchChannel.bindSocket = it }
        UibcTouchChannel.close()
    }

    @Test
    fun queuedMoveAndUpAcrossCut_deliversOnlyTerminalLiftToOldEndpoint() {
        val endpoint = UibcTouchChannel.Endpoint("10.0.0.2", 1234, UibcPackets.HID_MULTI_TOUCH)
        assertThat(UibcTouchChannel.admitEndpoint(endpoint, sourceEnable = true, authorized = true)).isTrue()
        UibcTouchChannel.setPictureSize(1920, 1080)
        drainWrites()
        val bytes = outputs.poll(2, TimeUnit.SECONDS) ?: throw AssertionError("no fake UIBC socket admitted")
        bytes.reset()
        val generation = UibcTouchChannel.inputGeneration()
        UibcTouchChannel.submit(listOf(UibcContact(0, 10, 20, tip = true), UibcContact(1, 30, 40, tip = true)), generation)
        UibcTouchChannel.submitPen(UibcPenContact(50, 60, tip = true, inRange = true, pressure = 800), generation)
        drainWrites()
        bytes.reset()
        UibcTouchChannel.submit(listOf(UibcContact(0, 11, 20, tip = true), UibcContact(1, 30, 40, tip = true)), generation)
        UibcTouchChannel.submitPen(UibcPenContact(51, 60, tip = true, inRange = true, pressure = 800), generation)
        UibcTouchChannel.submitPen(UibcPenContact(52, 60, tip = false, inRange = true, pressure = 0), generation)
        UibcTouchChannel.releaseCovered(setOf(0), releasePen = false, generation)
        UibcTouchChannel.submit(listOf(UibcContact(1, 30, 40, tip = true)), generation)
        UibcTouchChannel.setHidDevices(null, setOf(UibcPackets.HID_KEYBOARD))
        assertThat(UibcTouchChannel.inputGeneration()).isGreaterThan(generation)
        drainWrites()
        val packets = splitHidcPackets(bytes.toByteArray())
        // Only terminal lifts go to the old writable endpoint; queued active input is dropped.
        // Then the successor starts descriptor order and neutral initialization on the same socket.
        val keyboardDescriptor = UibcPackets.hidcPacket(
            UibcPackets.HID_KEYBOARD, UibcPackets.USAGE_REPORT_DESCRIPTOR, UibcPackets.keyboardDescriptor(),
        )
        assertThat(packets.map { it.usage to it.payload[1] }).containsExactly(
            UibcPackets.USAGE_INPUT_REPORT to 0x06.toByte(),
            UibcPackets.USAGE_INPUT_REPORT to 0x06.toByte(),
            UibcPackets.USAGE_INPUT_REPORT to 0x00.toByte(),
            UibcPackets.USAGE_REPORT_DESCRIPTOR to keyboardDescriptor[10],
            UibcPackets.USAGE_INPUT_REPORT to 0x00.toByte(),
        ).inOrder()
        assertThat(packets[3].hidType).isEqualTo(UibcPackets.HID_KEYBOARD)
    }

    @Test
    fun enableWhileDialInFlight_reusesPendingEndpointWithoutSecondDial() {
        val pending = mutableListOf<Runnable>()
        UibcTouchChannel.openRunner = { pending.add(it) }
        val endpoint = UibcTouchChannel.Endpoint("10.0.0.2", 1234, UibcPackets.HID_MULTI_TOUCH)
        assertThat(UibcTouchChannel.admitEndpoint(endpoint, sourceEnable = false, authorized = true)).isTrue()
        assertThat(pending).hasSize(1)
        assertThat(UibcTouchChannel.canForwardInput()).isFalse()
        assertThat(UibcTouchChannel.admitEndpoint(endpoint, sourceEnable = true, authorized = true)).isTrue()
        assertThat(pending).hasSize(1)
        UibcTouchChannel.setPictureSize(1920, 1080)
        pending.single().run()
        drainWrites()
        val bytes = outputs.poll(2, TimeUnit.SECONDS) ?: throw AssertionError("no UIBC socket admitted")
        val packets = splitHidcPackets(bytes.toByteArray())
        assertThat(packets.first().usage).isEqualTo(UibcPackets.USAGE_REPORT_DESCRIPTOR)
        assertThat(UibcTouchChannel.canForwardInput()).isTrue()
    }

    @Test
    fun directTypeSwap_samePort_advancesEpochWithoutNewSocket() {
        val multi = UibcTouchChannel.Endpoint("10.0.0.2", 1234, UibcPackets.HID_MULTI_TOUCH)
        assertThat(UibcTouchChannel.admitEndpoint(multi, sourceEnable = true, authorized = true)).isTrue()
        UibcTouchChannel.setPictureSize(1920, 1080)
        drainWrites()
        outputs.poll(2, TimeUnit.SECONDS) ?: throw AssertionError("no fake UIBC socket admitted")
        val epoch = UibcTouchChannel.endpointEpoch()
        val generation = UibcTouchChannel.inputGeneration()
        val single = UibcTouchChannel.Endpoint("10.0.0.2", 1234, UibcPackets.HID_SINGLE_TOUCH)
        assertThat(UibcTouchChannel.admitEndpoint(single, sourceEnable = true, authorized = true)).isTrue()
        drainWrites()
        assertThat(UibcTouchChannel.endpointEpoch()).isGreaterThan(epoch)
        assertThat(UibcTouchChannel.inputGeneration()).isGreaterThan(generation)
        assertThat(outputs.poll(200, TimeUnit.MILLISECONDS)).isNull()
    }

    @Test
    fun disableParksSocketWithoutClose_reenableResumesSameSocket() {
        val endpoint = UibcTouchChannel.Endpoint("10.0.0.2", 1234, UibcPackets.HID_MULTI_TOUCH)
        assertThat(UibcTouchChannel.admitEndpoint(endpoint, sourceEnable = true, authorized = true)).isTrue()
        UibcTouchChannel.setPictureSize(1920, 1080)
        drainWrites()
        outputs.poll(2, TimeUnit.SECONDS) ?: throw AssertionError("no fake UIBC socket admitted")
        UibcTouchChannel.setEnabled(false)
        drainWrites()
        UibcTouchChannel.setEnabled(true)
        drainWrites()
        assertThat(outputs.poll(200, TimeUnit.MILLISECONDS)).isNull()
        assertThat(UibcTouchChannel.canForwardInput()).isTrue()
    }

    @Test
    fun withdrawEndpoint_closesOldSocketAndRetiresStaleIdentity() {
        val endpoint = UibcTouchChannel.Endpoint("10.0.0.2", 1234, UibcPackets.HID_MULTI_TOUCH)
        assertThat(UibcTouchChannel.admitEndpoint(endpoint, sourceEnable = true, authorized = true)).isTrue()
        UibcTouchChannel.setPictureSize(1920, 1080)
        drainWrites()
        val first = outputs.poll(2, TimeUnit.SECONDS) ?: throw AssertionError("no fake UIBC socket admitted")
        val generation = UibcTouchChannel.inputGeneration()
        UibcTouchChannel.withdrawEndpoint()
        assertThat(UibcTouchChannel.inputGeneration()).isGreaterThan(generation)
        assertThat(outputs.poll(200, TimeUnit.MILLISECONDS)).isNull()
        assertThat(UibcTouchChannel.admitEndpoint(endpoint, sourceEnable = true, authorized = true)).isTrue()
        UibcTouchChannel.setPictureSize(1920, 1080)
        drainWrites()
        val second = outputs.poll(2, TimeUnit.SECONDS) ?: throw AssertionError("no successor socket admitted")
        assertThat(second).isNotSameInstanceAs(first)
    }

    @Test
    fun heldKeyThenLocalTakeover_clearsWithoutLeakOrRevival() {
        val endpoint = UibcTouchChannel.Endpoint(
            "10.0.0.2", 1234, UibcPackets.HID_MULTI_TOUCH, setOf(UibcPackets.HID_KEYBOARD),
        )
        assertThat(UibcTouchChannel.admitEndpoint(endpoint, sourceEnable = true, authorized = true)).isTrue()
        UibcTouchChannel.setPictureSize(1920, 1080)
        drainWrites()
        val bytes = outputs.poll(2, TimeUnit.SECONDS) ?: throw AssertionError("no fake UIBC socket admitted")
        bytes.reset()
        val generation = UibcTouchChannel.inputGeneration()
        assertThat(UibcTouchChannel.submitKey(0xE0, down = true, generation)).isTrue()
        drainWrites()
        bytes.reset()
        UibcTouchChannel.releaseDesktopInput(generation)
        drainWrites()
        val packets = splitHidcPackets(bytes.toByteArray())
        assertThat(packets).hasSize(1)
        assertThat(packets[0].payload).isEqualTo(UibcPackets.keyboardReport(emptySet()))
        bytes.reset()
        // Local takeover parks remote input: a fresh Enter down is rejected and the old Ctrl is gone.
        assertThat(UibcTouchChannel.canForwardInput(UibcPackets.HID_KEYBOARD, generation)).isTrue()
        UibcTouchChannel.setEnabled(false)
        drainWrites()
        assertThat(UibcTouchChannel.submitKey(0x28, down = true, generation)).isFalse()
        UibcTouchChannel.setEnabled(true)
        assertThat(UibcTouchChannel.submitKey(0x28, down = false, generation)).isFalse()
        drainWrites()
        val revived = splitHidcPackets(bytes.toByteArray())
            .filter { it.hidType == UibcPackets.HID_KEYBOARD && it.usage == UibcPackets.USAGE_INPUT_REPORT }
            .filter { report -> report.payload.any { it != 0.toByte() } }
        assertThat(revived).isEmpty()
    }

    @Test
    fun directPortSwap_advancesEpochAndRetiresOldSocketWithoutWithdrawal() {
        val portA = UibcTouchChannel.Endpoint("10.0.0.2", 1234, UibcPackets.HID_MULTI_TOUCH)
        assertThat(UibcTouchChannel.admitEndpoint(portA, sourceEnable = true, authorized = true)).isTrue()
        UibcTouchChannel.setPictureSize(1920, 1080)
        drainWrites()
        val first = outputs.poll(2, TimeUnit.SECONDS) ?: throw AssertionError("no fake UIBC socket admitted")
        val epoch = UibcTouchChannel.endpointEpoch()
        val generation = UibcTouchChannel.inputGeneration()
        val portB = UibcTouchChannel.Endpoint("10.0.0.2", 4321, UibcPackets.HID_MULTI_TOUCH)
        assertThat(UibcTouchChannel.admitEndpoint(portB, sourceEnable = true, authorized = true)).isTrue()
        UibcTouchChannel.setPictureSize(1920, 1080)
        drainWrites()
        val second = outputs.poll(2, TimeUnit.SECONDS) ?: throw AssertionError("no successor socket admitted")
        assertThat(second).isNotSameInstanceAs(first)
        assertThat(UibcTouchChannel.endpointEpoch()).isGreaterThan(epoch)
        assertThat(UibcTouchChannel.inputGeneration()).isGreaterThan(generation)
    }

    @Test
    fun failedDial_sameEndpointReopensSuccessorSocket() {
        var attempts = 0
        UibcTouchChannel.socketFactory = {
            attempts++
            if (attempts == 1) throw java.io.IOException("first dial failed")
            FakeSocket(outputs)
        }
        // Match the production runner: a dial failure inside the runner never escapes admitEndpoint.
        UibcTouchChannel.openRunner = { task -> runCatching { task.run() } }
        val endpoint = UibcTouchChannel.Endpoint("10.0.0.2", 1234, UibcPackets.HID_MULTI_TOUCH)
        assertThat(UibcTouchChannel.admitEndpoint(endpoint, sourceEnable = true, authorized = true)).isTrue()
        drainWrites()
        assertThat(UibcTouchChannel.canForwardInput()).isFalse()
        assertThat(UibcTouchChannel.admitEndpoint(endpoint, sourceEnable = true, authorized = true)).isTrue()
        UibcTouchChannel.setPictureSize(1920, 1080)
        drainWrites()
        assertThat(attempts).isEqualTo(2)
        assertThat(outputs.poll(200, TimeUnit.MILLISECONDS)).isNotNull()
        assertThat(UibcTouchChannel.canForwardInput()).isTrue()
    }

    @Test
    fun directHidDeviceSwap_advancesEndpointEpoch() {
        val endpoint = UibcTouchChannel.Endpoint("10.0.0.2", 1234, UibcPackets.HID_MULTI_TOUCH)
        assertThat(UibcTouchChannel.admitEndpoint(endpoint, sourceEnable = true, authorized = true)).isTrue()
        UibcTouchChannel.setPictureSize(1920, 1080)
        drainWrites()
        outputs.poll(2, TimeUnit.SECONDS) ?: throw AssertionError("no fake UIBC socket admitted")
        val epoch = UibcTouchChannel.endpointEpoch()
        UibcTouchChannel.setHidDevices(null, setOf(UibcPackets.HID_KEYBOARD))
        assertThat(UibcTouchChannel.endpointEpoch()).isGreaterThan(epoch)
        val afterDevices = UibcTouchChannel.endpointEpoch()
        UibcTouchChannel.setHidType(UibcPackets.HID_SINGLE_TOUCH)
        assertThat(UibcTouchChannel.endpointEpoch()).isGreaterThan(afterDevices)
        val settled = UibcTouchChannel.endpointEpoch()
        UibcTouchChannel.setHidDevices(UibcPackets.HID_SINGLE_TOUCH)
        assertThat(UibcTouchChannel.endpointEpoch()).isEqualTo(settled)
    }

    private data class HidcPacket(val hidType: Int, val usage: Int, val payload: ByteArray)

    private fun splitHidcPackets(group: ByteArray): List<HidcPacket> {
        val packets = mutableListOf<HidcPacket>()
        var offset = 0
        while (offset + 9 <= group.size) {
            val total = ((group[offset + 2].toInt() and 0xFF) shl 8) or (group[offset + 3].toInt() and 0xFF)
            val size = ((group[offset + 7].toInt() and 0xFF) shl 8) or (group[offset + 8].toInt() and 0xFF)
            if (total <= 0 || offset + total > group.size) break
            val packet = group.copyOfRange(offset, offset + total)
            packets.add(HidcPacket(packet[5].toInt(), packet[6].toInt(), packet.copyOfRange(9, 9 + size)))
            offset += total
        }
        return packets
    }

    private class FakeSocket(outputs: LinkedBlockingQueue<ByteArrayOutputStream>) : Socket() {
        val bytes = ByteArrayOutputStream()

        init {
            outputs.add(bytes)
        }

        override fun connect(endpoint: java.net.SocketAddress?, timeout: Int) {
        }

        override fun getOutputStream(): java.io.OutputStream = bytes

        override fun isConnected(): Boolean = true

        override fun isClosed(): Boolean = false
    }

    private fun drainWrites(timeoutSeconds: Long = 2): Int {
        var ran = 0
        while (true) {
            val task = writes.poll(timeoutSeconds, TimeUnit.SECONDS) ?: break
            task.run()
            ran++
            if (writes.isEmpty()) break
        }
        return ran
    }
}
