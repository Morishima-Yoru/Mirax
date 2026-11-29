package me.trinitrix.mirax.wfd.rtsp

import android.os.SystemClock
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.SocketAddress
import java.util.concurrent.CountDownLatch
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertFalse
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Public packet-boundary regression vectors for RFC 3550 receiver reports. */
class RtcpReporterTest {
    @Test
    fun duplicate_reception_produces_signed_negative_cumulative_loss() {
        val reporter = reporter()
        reporter.onRtpPacket(rtp(10), 12)
        reporter.onRtpPacket(rtp(10), 12)
        assertEquals(-1, signedLoss(report(reporter)))
    }

    @Test
    fun truncated_compound_does_not_commit_valid_sr_prefix() {
        val reporter = reporter()
        reporter.onRtpPacket(rtp(10), 12)
        val compound = sr(1, 0x12345678) + byteArrayOf(0x80.toByte(), 201.toByte(), 0, 7)
        reporter.onRtcpPacket(compound, compound.size)
        assertEquals(0L, word(report(reporter), 24))
    }

    @Test
    fun zero_ssrc_is_a_real_source_and_resets_on_change() {
        val reporter = reporter()
        reporter.onRtpPacket(rtp(10, ssrc = 0), 12)
        reporter.onRtpPacket(rtp(1000, ssrc = 1), 12)
        assertEquals(0, signedLoss(report(reporter)))
    }

    @Test
    fun rfc_jitter_is_not_hardcoded_zero() {
        // Android local unit tests explicitly return zero for unmocked clock calls.
        assertEquals(0L, SystemClock.elapsedRealtime())
        assertEquals(0L, SystemClock.elapsedRealtimeNanos())
        val reporter = reporter()
        reporter.onRtpPacket(rtp(10, timestamp = 0), 12)
        reporter.onRtpPacket(rtp(11, timestamp = 9000), 12)
        assertEquals(562L, word(report(reporter), 20))
    }

    @Test
    fun jitter_exact_iir_uniform_spacing_wrap_and_clock_offset() {
        fun replay(offset: Long, arrivals: List<Long>, timestamps: List<Long>): Long {
            val reporter = reporter { offset + 1_000_000_000L }
            arrivals.indices.forEach { index ->
                reporter.onRtpPacket(rtp(index, timestamps[index]), 12, offset + arrivals[index])
            }
            return word(report(reporter), 20)
        }
        assertEquals(1089L, replay(0, listOf(0, 0, 0), listOf(0, 9000, 18000)))
        assertEquals(0L, replay(0, listOf(0, 100_000_000, 200_000_000), listOf(0, 9000, 18000)))
        assertEquals(2L, replay(0, listOf(0, 0), listOf(0xfffffff0L, 0x10)))
        val arrivals = listOf(0L, 100_000_000L, 250_000_000L)
        val timestamps = listOf(0L, 9000L, 18000L)
        assertEquals(281L, replay(0, arrivals, timestamps))
        assertEquals(281L, replay(8_000_000_000_000_000L, arrivals, timestamps))
    }

    @Test
    fun sequence_wrap_late_and_duplicate_keep_extended_highest() {
        val reporter = reporter()
        listOf(65534, 0, 65535, 0).forEach { reporter.onRtpPacket(rtp(it), 12) }
        val bytes = report(reporter)
        assertEquals(65536L, word(bytes, 16))
        assertEquals(-1, signedLoss(bytes))
        assertEquals(0, bytes[12].toInt() and 0xff)
    }

    @Test
    fun fraction_uses_successful_report_intervals_and_nonpositive_loss_is_zero() {
        val reporter = reporter()
        reporter.onRtpPacket(rtp(1), 12)
        reporter.onRtpPacket(rtp(3), 12)
        var bytes = report(reporter)
        assertEquals(85, bytes[12].toInt() and 0xff)
        assertEquals(1, signedLoss(bytes))
        reporter.onRtpPacket(rtp(2), 12)
        bytes = report(reporter)
        assertEquals(0, bytes[12].toInt() and 0xff)
        assertEquals(0, signedLoss(bytes))
        reporter.onRtpPacket(rtp(2), 12)
        bytes = report(reporter)
        assertEquals(0, bytes[12].toInt() and 0xff)
        assertEquals(-1, signedLoss(bytes))
        reporter.onRtpPacket(rtp(4), 12)
        reporter.onRtpPacket(rtp(6), 12)
        bytes = report(reporter)
        assertEquals(85, bytes[12].toInt() and 0xff)
        assertEquals(0, signedLoss(bytes))
    }

    @Test
    fun cumulative_loss_saturates_at_signed_24_bit_limits() {
        val positive = reporter()
        positive.onRtpPacket(rtp(0), 12)
        repeat(281) { positive.onRtpPacket(rtp(((it + 1) * 30000) and 0xffff), 12) }
        assertEquals(0x7fffff, signedLoss(report(positive)))
        val negative = reporter()
        val duplicate = rtp(0)
        val hotArrival = 2_000_000_000L
        repeat(0x800002) { negative.onRtpPacket(duplicate, duplicate.size, hotArrival) }
        assertEquals(-0x800000, signedLoss(report(negative)))
    }

    @Test
    fun source_changes_reset_sr_jitter_and_interval_including_zero_ssrc() {
        var now = 0L
        val reporter = reporter { now }
        reporter.onRtpPacket(rtp(100), 12)
        reporter.onRtpPacket(rtp(102, 9000), 12)
        reporter.onRtcpPacket(sr(1, 0x12345678), 28)
        assertEquals(562L, word(report(reporter), 20))
        now = 2_000_000_000L
        reporter.onRtpPacket(rtp(7, ssrc = 0), 12)
        var bytes = report(reporter)
        assertEquals(0L, word(bytes, 8))
        assertEquals(0, signedLoss(bytes))
        assertEquals(0, bytes[12].toInt() and 0xff)
        assertEquals(0L, word(bytes, 20))
        assertEquals(0L, word(bytes, 24))
        assertEquals(0L, word(bytes, 28))
        reporter.onRtcpPacket(sr(0, 0x24681357), 28)
        now += 1_000_000_000L
        bytes = report(reporter)
        assertEquals(0x24681357L, word(bytes, 24))
        assertEquals(65536L, word(bytes, 28))
        reporter.onRtpPacket(rtp(500, ssrc = 1), 12)
        bytes = report(reporter)
        assertEquals(0, signedLoss(bytes))
        assertEquals(0L, word(bytes, 24))
    }

    @Test
    fun sr_at_clock_zero_and_zero_lsr_are_valid_not_sentinels() {
        var now = 0L
        val reporter = reporter { now }
        reporter.onRtpPacket(rtp(1), 12)
        reporter.onRtcpPacket(sr(1, 0), 28)
        now = 1_500_000_000L
        var bytes = report(reporter)
        assertEquals(0L, word(bytes, 24))
        assertEquals(98304L, word(bytes, 28))
        reporter.onRtcpPacket(sr(1, 0x89abcdef.toInt()), 28, 0)
        bytes = report(reporter)
        assertEquals(0x89abcdefL, word(bytes, 24))
        assertEquals(98304L, word(bytes, 28))
    }

    @Test
    fun unrelated_sr_before_or_after_rtp_cannot_own_report_delay() {
        var now = 0L
        val reporter = reporter { now }
        reporter.onRtcpPacket(sr(2, 123), 28)
        reporter.onRtpPacket(rtp(1), 12)
        reporter.onRtcpPacket(sr(2, 456), 28)
        now = 2_000_000_000L
        val bytes = report(reporter)
        assertEquals(0L, word(bytes, 24))
        assertEquals(0L, word(bytes, 28))
    }

    @Test
    fun valid_destination_and_rtp_send_without_sr_but_missing_peer_port_or_rtp_cannot() {
        val reporter = reporter()
        RecordingSocket().use { socket ->
            assertFalse(reporter.maybeSend(socket, true))
            reporter.onRtpPacket(rtp(1), 12)
            reporter.remoteAddress = null
            assertFalse(reporter.maybeSend(socket, true))
            reporter.remoteAddress = peer()
            listOf(-1, 0, 65536).forEach {
                reporter.remoteRtcpPort = it
                assertFalse(reporter.maybeSend(socket, true))
            }
        }
        reporter.remoteRtcpPort = 19001
        val bytes = report(reporter)
        assertEquals(32, bytes.size)
        assertEquals(0x81, bytes[0].toInt() and 0xff)
        assertEquals(201, bytes[1].toInt() and 0xff)
        assertEquals(7L, word(bytes, 4))
        assertEquals(0L, word(bytes, 24))
        assertEquals(0L, word(bytes, 28))
    }

    @Test
    fun malformed_rtp_never_changes_source_reception_jitter_or_sr() {
        val reporter = reporter { 0L }
        reporter.onRtpPacket(rtp(10), 12)
        reporter.onRtcpPacket(sr(1, 1234), 28)
        val malformed = listOf(
            rtp(11, ssrc = 2) to -1,
            rtp(11, ssrc = 2) to 13,
            rtp(11, ssrc = 2) to 11,
            rtp(11, ssrc = 2).apply { this[0] = 0x40 } to 12,
            rtp(11, ssrc = 2).apply { this[0] = 0x81.toByte() } to 12,
            rtp(11, ssrc = 2).apply { this[0] = 0x90.toByte() } to 12,
            (rtp(11, ssrc = 2) + byteArrayOf(0, 0, 0, 1)).apply { this[0] = 0x90.toByte() } to 16,
            (rtp(11, ssrc = 2) + byteArrayOf(0)).apply { this[0] = 0xa0.toByte() } to 13,
            (rtp(11, ssrc = 2) + byteArrayOf(2)).apply { this[0] = 0xa0.toByte() } to 13,
        )
        malformed.forEach { (packet, length) -> assertFalse(reporter.onRtpPacket(packet, length, 0)) }
        assertFalse(reporter.onRtpPacket(rtp(11, ssrc = 2), 12, -1))
        val bytes = report(reporter)
        assertEquals(1L, word(bytes, 8))
        assertEquals(10L, word(bytes, 16))
        assertEquals(0, signedLoss(bytes))
        assertEquals(0L, word(bytes, 20))
        assertEquals(1234L, word(bytes, 24))
    }

    @Test
    fun valid_rtp_csrc_extension_padding_are_accepted_without_payload_forwarding() {
        val reporter = reporter { 0L }
        val packet = rtp(10) + ByteArray(4) + byteArrayOf(0, 0, 0, 1) + ByteArray(4) + byteArrayOf(1)
        packet[0] = 0xb1.toByte()
        assertTrue(reporter.onRtpPacket(packet, packet.size))
        assertEquals(0, signedLoss(report(reporter)))
        assertEquals(10L, word(report(reporter), 16))
    }

    @Test
    fun malformed_compound_is_atomic_for_all_framing_and_sr_count_failures() {
        val reporter = reporter { 0L }
        reporter.onRtpPacket(rtp(10), 12)
        reporter.onRtcpPacket(sr(1, 1234), 28)
        val prefix = sr(1, 5678)
        val malformed = listOf(
            prefix to -1,
            prefix to 29,
            prefix to 27,
            prefix + byteArrayOf(0) to 29,
            prefix + byteArrayOf(0x80.toByte(), 201.toByte(), 0, 7) to 32,
            prefix + sr(1, 99).apply { this[0] = 0x40 } to 56,
            prefix + sr(1, 99).apply { this[0] = 0x81.toByte() } to 56,
            prefix.copyOf().apply { this[0] = 0xa0.toByte() } + sr(1, 99) to 56,
            (sr(1, 99) + ByteArray(4)).apply { this[0] = 0xa0.toByte(); this[3] = 7 } to 32,
            (sr(1, 99) + ByteArray(4)).apply { this[0] = 0xa0.toByte(); this[3] = 7; this[31] = 32 } to 32,
            sr(1, 99).apply { this[0] = 0xa0.toByte(); this[27] = 4 } to 28,
        )
        malformed.forEach { (packet, length) -> assertFalse(reporter.onRtcpPacket(packet, length, 0)) }
        assertEquals(1234L, word(report(reporter), 24))
    }

    @Test
    fun valid_compound_and_final_padding_keep_exact_ntp_middle_bits() {
        val reporter = reporter { 0L }
        reporter.onRtpPacket(rtp(1), 12)
        val rr = byteArrayOf(0x80.toByte(), 201.toByte(), 0, 1, 0, 0, 0, 0)
        val paddedSr = (sr(1, 0x89abcdef.toInt()) + byteArrayOf(0, 0, 0, 4)).apply {
            this[0] = 0xa0.toByte()
            this[3] = 7
        }
        val compound = rr + paddedSr
        assertTrue(reporter.onRtcpPacket(compound, compound.size))
        assertEquals(0x89abcdefL, word(report(reporter), 24))
    }

    @Test
    fun channel_uses_captured_arrival_not_delayed_handoff_clock() {
        var now = 0L
        val channel = RtcpChannel { now }
        channel.stats.remoteRtcpPort = 19001
        val firstArrival = channel.arrivalTimeNanos()
        now = 7_000_000_000L
        channel.onRtp(rtp(1, 0), 12, peer(), firstArrival)
        now = 100_000_000L
        val secondArrival = channel.arrivalTimeNanos()
        now = 20_000_000_000L
        channel.onRtp(rtp(2, 9000), 12, peer(), secondArrival)
        assertEquals(0L, word(report(channel.stats), 20))
        val before = report(channel.stats)
        channel.onRtp(ByteArray(1), 1, InetAddress.getByAddress(byteArrayOf(127, 0, 0, 2)))
        assertEquals(peer(), channel.stats.remoteAddress)
        assertArrayEquals(before, report(channel.stats))
    }

    @Test
    fun failed_send_does_not_consume_interval_or_pacing_state() {
        var now = 0L
        val reporter = reporter { now }
        reporter.onRtpPacket(rtp(1), 12)
        reporter.onRtpPacket(rtp(3), 12)
        RecordingSocket().use { socket ->
            socket.failSend = true
            assertFalse(reporter.maybeSend(socket))
            socket.failSend = false
            assertTrue(reporter.maybeSend(socket))
            assertEquals(85, socket.bytes[12].toInt() and 0xff)
            assertFalse(reporter.maybeSend(socket))
            now = 1_000_000_000L
            assertTrue(reporter.maybeSend(socket))
            assertEquals(0, socket.bytes[12].toInt() and 0xff)
        }
    }

    @Test
    fun unavailable_clock_cannot_mutate_source_or_send_and_source_change_resets_pacing() {
        var now = 0L
        val reporter = reporter { now }
        reporter.onRtpPacket(rtp(1), 12)
        RecordingSocket().use { socket ->
            assertTrue(reporter.maybeSend(socket))
            assertFalse(reporter.maybeSend(socket))
            now = -1L
            assertFalse(reporter.onRtpPacket(rtp(500, ssrc = 0), 12))
            assertFalse(reporter.onRtcpPacket(sr(1, 1234), 28))
            assertFalse(reporter.maybeSend(socket, true))
            now = 0L
            reporter.onRtpPacket(rtp(500, ssrc = 0), 12)
            assertTrue(reporter.maybeSend(socket))
            assertEquals(0L, word(socket.bytes, 8))
            assertEquals(0, signedLoss(socket.bytes))
        }
    }

    @Test
    fun jitter_field_is_unsigned_and_saturates_without_wrapping() {
        val reporter = reporter { 1_000_000_000_000_000L }
        reporter.onRtpPacket(rtp(1), 12, 0)
        reporter.onRtpPacket(rtp(2), 12, 500_000_000_000_000L)
        assertEquals(2_812_500_000L, word(report(reporter), 20))
        reporter.onRtpPacket(rtp(3), 12, 1_000_000_000_000_000L)
        assertEquals(0xffffffffL, word(report(reporter), 20))
    }

    @Test
    fun matching_sr_before_first_rtp_retains_lsr_and_actual_arrival() {
        assertPreRtpSenderReport(1)
    }

    @Test
    fun matching_zero_ssrc_sr_before_first_rtp_retains_lsr_and_actual_arrival() {
        assertPreRtpSenderReport(0)
    }

    private fun assertPreRtpSenderReport(ssrc: Int) {
        var now = 0L
        val reporter = reporter { now }
        assertTrue(reporter.onRtcpPacket(sr(ssrc, 0x12345678), 28))
        RecordingSocket().use { assertFalse(reporter.maybeSend(it, true)) }
        now = 1_000_000_000L
        reporter.onRtpPacket(rtp(10, ssrc = ssrc), 12)
        now = 2_000_000_000L
        val bytes = report(reporter)
        assertEquals(0x12345678L, word(bytes, 24))
        assertEquals(131072L, word(bytes, 28))
    }

    @Test
    fun pending_sr_uses_latest_valid_compound_and_is_consumed_by_first_source() {
        var now = 0L
        val reporter = reporter { now }
        reporter.onRtcpPacket(sr(1, 123), 28)
        now = 500_000_000L
        reporter.onRtcpPacket(sr(1, 456), 28)
        val malformed = sr(1, 789) + byteArrayOf(0x80.toByte(), 201.toByte(), 0, 7)
        assertFalse(reporter.onRtcpPacket(malformed, malformed.size))
        now = 2_000_000_000L
        reporter.onRtpPacket(rtp(1), 12)
        val bytes = report(reporter)
        assertEquals(456L, word(bytes, 24))
        assertEquals(98304L, word(bytes, 28))
        reporter.onRtpPacket(rtp(1, ssrc = 2), 12)
        reporter.onRtpPacket(rtp(1, ssrc = 1), 12)
        val reset = report(reporter)
        assertEquals(0L, word(reset, 24))
        assertEquals(0L, word(reset, 28))
    }

    @Test
    fun blocked_send_allows_rtp_arrival_and_commits_only_captured_interval() {
        val reporter = reporter { 0L }
        reporter.onRtpPacket(rtp(1), 12)
        reporter.onRtpPacket(rtp(3), 12)
        duringBlockedSend(reporter) {
            assertTrue(reporter.onRtpPacket(rtp(4), 12))
        }
        reporter.onRtpPacket(rtp(6), 12)
        val bytes = report(reporter)
        // Captured [1,3] leaves [4,6] for the next expected=3, received=2 interval.
        assertEquals(85, bytes[12].toInt() and 0xff)
        assertEquals(2, signedLoss(bytes))
    }

    @Test
    fun concurrent_maybe_send_fails_fast_while_another_send_is_blocked() {
        val reporter = reporter { 0L }
        reporter.onRtpPacket(rtp(1), 12)
        duringBlockedSend(reporter) {
            RecordingSocket().use { assertFalse(reporter.maybeSend(it, true)) }
        }
    }

    @Test
    fun source_a_b_a_during_send_cannot_commit_old_interval_or_pacing() {
        val reporter = reporter { 0L }
        reporter.onRtpPacket(rtp(1), 12)
        reporter.onRtpPacket(rtp(3), 12)
        duringBlockedSend(reporter) {
            reporter.onRtpPacket(rtp(10, ssrc = 2), 12)
            reporter.onRtpPacket(rtp(100, ssrc = 1), 12)
            reporter.onRtpPacket(rtp(102, ssrc = 1), 12)
        }
        RecordingSocket().use { socket ->
            // A stale successful send must not pace or consume the new incarnation of A.
            assertTrue(reporter.maybeSend(socket))
            assertEquals(85, socket.bytes[12].toInt() and 0xff)
            assertEquals(102L, word(socket.bytes, 16))
        }
    }

    @Test
    fun source_switch_adopts_sr_received_while_another_source_is_active() {
        assertPendingSourceSwitch(2)
    }

    @Test
    fun zero_source_switch_adopts_sr_received_while_another_source_is_active() {
        assertPendingSourceSwitch(0)
    }

    private fun assertPendingSourceSwitch(nextSsrc: Int) {
        var now = 0L
        val reporter = reporter { now }
        reporter.onRtpPacket(rtp(10, ssrc = 1), 12)
        assertTrue(reporter.onRtcpPacket(sr(1, 0x12345678), 28))
        now = 500_000_000L
        assertTrue(reporter.onRtcpPacket(sr(nextSsrc, 0x24681357), 28))
        val current = report(reporter)
        assertEquals(1L, word(current, 8))
        assertEquals(0x12345678L, word(current, 24))
        assertEquals(32768L, word(current, 28))
        val malformed = sr(nextSsrc, 0x56781234) + byteArrayOf(0x80.toByte(), 201.toByte(), 0, 7)
        assertFalse(reporter.onRtcpPacket(malformed, malformed.size))
        now = 1_000_000_000L
        reporter.onRtpPacket(rtp(100, ssrc = nextSsrc), 12)
        now = 2_000_000_000L
        val switched = report(reporter)
        assertEquals(nextSsrc.toLong(), word(switched, 8))
        assertEquals(0x24681357L, word(switched, 24))
        assertEquals(98304L, word(switched, 28))
    }

    /** Watchdogs bound fixture failure, not network or physical latency. */
    private fun duringBlockedSend(reporter: RtcpReporter, operation: () -> Unit) {
        BlockingSocket().use { socket ->
            val sender = FutureTask { reporter.maybeSend(socket, true) }
            val completed = CountDownLatch(1)
            val worker = FutureTask {
                try {
                    operation()
                } finally {
                    completed.countDown()
                }
            }
            val senderThread = Thread(sender, "rtcp-test-sender")
            val workerThread = Thread(worker, "rtcp-test-contender")
            try {
                senderThread.start()
                assertTrue("send entered recording socket", socket.entered.await(5, TimeUnit.SECONDS))
                workerThread.start()
                assertTrue("public operation completes while send remains blocked", completed.await(2, TimeUnit.SECONDS))
                worker.get(5, TimeUnit.SECONDS)
                socket.release.countDown()
                assertTrue(sender.get(5, TimeUnit.SECONDS))
                assertEquals(32, socket.bytes.size)
            } finally {
                socket.release.countDown()
                senderThread.join(5000)
                workerThread.join(5000)
                assertFalse("sender fixture terminated", senderThread.isAlive)
                assertFalse("contender fixture terminated", workerThread.isAlive)
            }
        }
    }

    /** A latch-controlled send override with no bind, listener or UDP transmission. */
    private class BlockingSocket : DatagramSocket(null as SocketAddress?) {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        var bytes = ByteArray(0)

        override fun send(packet: DatagramPacket) {
            bytes = packet.data.copyOfRange(packet.offset, packet.offset + packet.length)
            entered.countDown()
            check(release.await(30, TimeUnit.SECONDS)) { "recording socket release watchdog" }
        }
    }

    private fun peer(): InetAddress = InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1))

    private fun reporter(clockNanos: java.util.function.LongSupplier = java.util.function.LongSupplier { SystemClock.elapsedRealtimeNanos() }): RtcpReporter = RtcpReporter(7, clockNanos).apply {
        remoteAddress = InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1))
        remoteRtcpPort = 19001
    }

    private fun report(reporter: RtcpReporter): ByteArray = RecordingSocket().use { socket ->
        assertTrue(reporter.maybeSend(socket, force = true))
        assertEquals(19001, socket.sentPort)
        socket.bytes
    }

    private fun rtp(sequence: Int, timestamp: Long = 0, ssrc: Int = 1): ByteArray =
        ByteArray(12).apply {
            this[0] = 0x80.toByte()
            this[1] = 33
            this[2] = (sequence ushr 8).toByte()
            this[3] = sequence.toByte()
            putWord(this, 4, timestamp)
            putWord(this, 8, ssrc.toLong())
        }

    private fun sr(ssrc: Int, middle: Int): ByteArray = ByteArray(28).apply {
        this[0] = 0x80.toByte()
        this[1] = 200.toByte()
        this[3] = 6
        putWord(this, 4, ssrc.toLong())
        this[10] = (middle ushr 24).toByte()
        this[11] = (middle ushr 16).toByte()
        this[12] = (middle ushr 8).toByte()
        this[13] = middle.toByte()
    }

    private fun putWord(bytes: ByteArray, offset: Int, value: Long) {
        repeat(4) { bytes[offset + it] = (value ushr (24 - it * 8)).toByte() }
    }

    private fun word(bytes: ByteArray, offset: Int): Long =
        (0..3).fold(0L) { value, index ->
            (value shl 8) or (bytes[offset + index].toLong() and 0xff)
        }

    private fun signedLoss(bytes: ByteArray): Int =
        ((word(bytes, 12).toInt() shl 8) shr 8)

    /** Unbound socket whose send override records bytes without contacting a peer. */
    private class RecordingSocket : DatagramSocket(null as SocketAddress?) {
        var bytes = ByteArray(0)
        var sentPort = -1
        var failSend = false

        override fun send(packet: DatagramPacket) {
            if (failSend) throw java.io.IOException("recording socket failure")
            bytes = packet.data.copyOfRange(packet.offset, packet.offset + packet.length)
            sentPort = packet.port
        }
    }
}
