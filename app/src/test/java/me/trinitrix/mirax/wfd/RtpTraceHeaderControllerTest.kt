package me.trinitrix.mirax.wfd

import com.google.common.truth.Truth.assertThat
import org.junit.Test

/** JVM tests for the controller's numeric-only RTP header observation. */
class RtpTraceHeaderControllerTest {
    @Test
    fun validMp2tHeader_readsUnsignedSequenceAndTimestamp() {
        val packet = byteArrayOf(
            0x80.toByte(), 33, 0xff.toByte(), 0xfe.toByte(),
            0xff.toByte(), 0xff.toByte(), 0xff.toByte(), 0xff.toByte(),
            0, 0, 0, 0,
        )
        val calls = mutableListOf<Pair<Int, Long>>()
        assertThat(parseTraceRtpHeader(packet, packet.size) { sequence, timestamp ->
            calls.add(sequence to timestamp)
        }).isTrue()
        assertThat(calls).containsExactly(65534 to 4294967295L)
    }

    @Test
    fun malformedOrNonMp2tHeader_isNotTraced() {
        val packet = ByteArray(24)
        packet[0] = 0x80.toByte()
        packet[1] = 33
        assertRejected(packet, 11)
        assertRejected(packet, 25)
        packet[0] = 0x40
        assertRejected(packet, packet.size)
        packet[0] = 0x80.toByte()
        packet[1] = 34
        assertRejected(packet, packet.size)
        packet[1] = 33
        packet[0] = 0x8f.toByte()
        assertRejected(packet, packet.size)
    }

    @Test
    fun extensionAndPadding_mustFitDeclaredDatagram() {
        val packet = ByteArray(24)
        packet[0] = 0x90.toByte()
        packet[1] = 33
        packet[14] = 0x00
        packet[15] = 0x02
        assertRejected(packet, 19)
        assertAccepted(packet, 24, 0, 0L)
        packet[0] = 0xa0.toByte()
        packet[23] = 25
        assertRejected(packet, 24)
        packet[23] = 0
        assertRejected(packet, 24)
        packet[23] = 1
        assertAccepted(packet, 24, 0, 0L)
    }

    /**
     * Asserts a rejected header invokes no callback.
     *
     * @param packet datagram storage
     * @param length valid datagram prefix
     */
    private fun assertRejected(packet: ByteArray, length: Int) {
        val calls = mutableListOf<Pair<Int, Long>>()
        assertThat(parseTraceRtpHeader(packet, length) { sequence, timestamp ->
            calls.add(sequence to timestamp)
        }).isFalse()
        assertThat(calls).isEmpty()
    }

    /**
     * Asserts a valid header invokes the callback exactly once with expected fields.
     *
     * @param packet datagram storage
     * @param length valid datagram prefix
     * @param sequence expected unsigned sequence
     * @param timestamp expected unsigned timestamp
     */
    private fun assertAccepted(packet: ByteArray, length: Int, sequence: Int, timestamp: Long) {
        val calls = mutableListOf<Pair<Int, Long>>()
        assertThat(parseTraceRtpHeader(packet, length) { actualSequence, actualTimestamp ->
            calls.add(actualSequence to actualTimestamp)
        }).isTrue()
        assertThat(calls).containsExactly(sequence to timestamp)
    }
}
