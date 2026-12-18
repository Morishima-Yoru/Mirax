package me.trinitrix.mirax.wfd.rtsp

import java.io.IOException
import java.net.DatagramPacket
import java.net.InetAddress
import java.nio.ByteBuffer
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RtcpReporterTest {
    private val peer = InetAddress.getByAddress(byteArrayOf(192.toByte(), 0, 2, 1))

    @Test
    fun reportsJitterAcrossRtpTimestampWrap() {
        var nowNanos = 0L
        val reporter = RtcpReporter(19001, clockNanos = { nowNanos })
        reporter.receiveRtp(65535, 0xffffff00.toInt())
        nowNanos = 18_000_000L
        reporter.receiveRtp(0, 0x284)
        nowNanos = 20_000_000L
        reporter.receiveRtp(0, 0x284)

        nowNanos = 500_000_000L
        val reports = mutableListOf<ByteBuffer>()
        assertTrue(reporter.maybeSend({ reports += ByteBuffer.wrap(it.data) }))

        assertEquals("jitter in 90 kHz ticks", 53, reports.single().getInt(20))
    }

    @Test
    fun reportsSignedLossIncludingDuplicatesAndLatePackets() {
        var nowNanos = 0L
        val reporter = RtcpReporter(19001, clockNanos = { nowNanos })
        reporter.receiveRtp(65535, 0xffffff00.toInt())
        nowNanos = 18_000_000L
        reporter.receiveRtp(0, 0x284)
        nowNanos = 20_000_000L
        reporter.receiveRtp(0, 0x284)

        val reports = mutableListOf<ByteBuffer>()
        nowNanos = 500_000_000L
        assertTrue(reporter.maybeSend({ reports += ByteBuffer.wrap(it.data) }))
        val duplicateReport = reports.single()
        assertEquals(65536, duplicateReport.getInt(16))
        assertEquals(0, duplicateReport[12].toInt())
        assertEquals("signed 24-bit cumulative loss after duplicate", 0xffffff, duplicateReport.getInt(12))

        reporter.receiveRtp(65534, 0xfffffd7c.toInt())
        nowNanos = 1_000_000_000L
        assertTrue(reporter.maybeSend({ reports += ByteBuffer.wrap(it.data) }))
        assertEquals(65536, reports.last().getInt(16))
        assertEquals("signed 24-bit cumulative loss after late packet", 0xfffffe, reports.last().getInt(12))
    }

    @Test
    fun failedSendDoesNotConsumeReportInterval() {
        var nowNanos = 0L
        val reporter = RtcpReporter(19001, clockNanos = { nowNanos })
        reporter.receiveRtp(100, 0)
        val reports = mutableListOf<ByteBuffer>()
        val send: (DatagramPacket) -> Unit = { reports += ByteBuffer.wrap(it.data) }
        nowNanos = 500_000_000L
        assertTrue(reporter.maybeSend(send))
        reporter.receiveRtp(103, 45_000)
        nowNanos = 1_000_000_000L
        assertFalse(reporter.maybeSend({ throw IOException("write failed") }))
        assertTrue(reporter.maybeSend(send))

        assertEquals("retry interval fraction lost", 170, reports.last()[12].toInt() and 0xff)
        assertEquals(2, reports.last().getInt(12) and 0xffffff)
    }

    @Test
    fun sendsOneSnapshotAtATimeAndPacesTheNextReport() {
        var nowNanos = 500_000_001L
        val reporter = RtcpReporter(19001, clockNanos = { nowNanos })
        reporter.receiveRtp(100, 0)
        val reports = mutableListOf<ByteBuffer>()
        val otherRoute = FutureTask {
            reporter.receiveRtp(103, 45_000)
            reporter.maybeSend({})
        }
        assertTrue(reporter.maybeSend({
            reports += ByteBuffer.wrap(it.data)
            Thread(otherRoute).apply { isDaemon = true }.start()
            assertFalse("another route sent while the first write was in flight", otherRoute.get(5, TimeUnit.SECONDS))
        }))
        assertEquals(100, reports.single().getInt(16))

        nowNanos = 1_000_000_000L
        assertFalse(reporter.maybeSend({ reports += ByteBuffer.wrap(it.data) }))
        nowNanos++
        assertTrue(reporter.maybeSend({ reports += ByteBuffer.wrap(it.data) }))
        assertEquals("arrivals during the write belong to the next interval", 170, reports.last()[12].toInt() and 0xff)
    }

    @Test
    fun onlyValidMp2tRtpContributesToReport() {
        val reporter = RtcpReporter(19001, clockNanos = { 500_000_000L })
        val valid = rtpPacket(10, 0).copyOf(26).apply {
            this[0] = 0xb1.toByte() // V=2, padding, extension, and one CSRC.
            this[1] = 0xa1.toByte() // Marker and PT33.
            this[19] = 1 // One word of extension data.
            this[24] = 0x47
            this[25] = 1
        }
        reporter.onRtpPacket(valid, valid.size, peer)

        val outsider = InetAddress.getByAddress(byteArrayOf(192.toByte(), 0, 2, 2))
        val packet = rtpPacket(99, 0, ssrc = 2)
        reporter.onRtpPacket(packet, 11, outsider)
        reporter.onRtpPacket(packet, packet.size + 1, outsider)
        for (invalid in listOf(
            packet.clone().apply { this[0] = 0x40 },
            packet.clone().apply { this[1] = 96 },
            packet.clone().apply { this[0] = 0x81.toByte() },
            packet.clone().apply { this[0] = 0x90.toByte() },
            valid.clone().apply { this[19] = 10 },
            packet.clone().apply { this[0] = 0xa0.toByte() },
            packet.clone().apply {
                this[0] = 0xa0.toByte()
                this[12] = 2
            },
        )) {
            reporter.onRtpPacket(invalid, invalid.size, outsider)
        }

        val reports = mutableListOf<ByteBuffer>()
        assertTrue(reporter.maybeSend({
            assertEquals(peer, it.address)
            reports += ByteBuffer.wrap(it.data)
        }))
        val report = reports.single()
        assertEquals("only the valid PT33 sequence advances the report", 10, report.getInt(16))
        assertEquals(0, report.getInt(12))
    }

    @Test
    fun sourceReplacementCannotCommitAnOldInFlightReport() {
        val initialPeer = InetAddress.getByAddress(byteArrayOf(192.toByte(), 0, 2, 1))
        val nextPeer = InetAddress.getByAddress(byteArrayOf(192.toByte(), 0, 2, 2))
        val reporter = RtcpReporter(19001, clockNanos = { 500_000_000L })
        reporter.receiveRtp(100, 0, ssrc = 0, from = initialPeer)
        assertTrue(reporter.maybeSend({
            assertEquals(initialPeer, it.address)
            assertEquals(0, ByteBuffer.wrap(it.data).getInt(8))
            reporter.receiveRtp(200, 45_000, ssrc = 7, from = initialPeer)
        }))
        assertTrue("the old write cannot pace the replacement SSRC", reporter.maybeSend({
            val report = ByteBuffer.wrap(it.data)
            assertEquals(7, report.getInt(8))
            assertEquals(0, report.getInt(12))
            assertEquals(200, report.getInt(16))
            assertEquals(0, report.getInt(20))
        }))

        reporter.receiveRtp(10, 0, ssrc = 7, from = nextPeer)
        assertTrue("a new peer starts a new sequence range even with the same SSRC", reporter.maybeSend({
            assertEquals(nextPeer, it.address)
            assertEquals(10, ByteBuffer.wrap(it.data).getInt(16))
        }))
    }

    @Test
    fun publishesOnlyCommittedFeedbackAndMarksCompleteIntervals() {
        var nowNanos = 0L
        val reporter = RtcpReporter(19001, clockNanos = { nowNanos })
        reporter.receiveRtp(100, 0)
        assertTrue(reporter.maybeSend({
            assertNull(reporter.latestFeedback)
            nowNanos = 100_000_000L
        }))
        assertNotNull("the first successful write publishes feedback", reporter.latestFeedback)
        val first = requireNotNull(reporter.latestFeedback)
        assertEquals(1L, first.reportOrdinal)
        assertEquals(0L, first.snapshotTimeNanos)
        assertFalse(first.hasCompleteInterval)

        nowNanos = 500_000_000L
        reporter.receiveRtp(103, 45_000)
        assertFalse(reporter.maybeSend({ throw AssertionError("500 ms starts at successful write") }))
        nowNanos = 600_000_000L
        assertFalse(reporter.maybeSend({ throw IOException("write failed") }))
        assertEquals(first, reporter.latestFeedback)
        assertTrue(reporter.maybeSend({ assertEquals(first, reporter.latestFeedback) }))
        val next = requireNotNull(reporter.latestFeedback)
        assertEquals(first.sourceEpoch, next.sourceEpoch)
        assertEquals(2L, next.reportOrdinal)
        assertEquals(nowNanos, next.snapshotTimeNanos)
        assertTrue(next.hasCompleteInterval)
        assertEquals(170, next.fractionLost)
        assertEquals(0u, next.jitter90kHz)

        nowNanos = 1_100_000_000L
        assertTrue(reporter.maybeSend({}))
        assertFalse(requireNotNull(reporter.latestFeedback).hasCompleteInterval)
        reporter.receiveRtp(10, 0, ssrc = 2)
        assertNull(reporter.latestFeedback)
        assertTrue(reporter.maybeSend({}))
        assertTrue(requireNotNull(reporter.latestFeedback).sourceEpoch > first.sourceEpoch)
    }

    @Test
    fun senderReportsFollowRtpSourceAndMeasureDelayFromZero() {
        var nowNanos = 0L
        val reporter = RtcpReporter(19001, clockNanos = { nowNanos })
        val otherPeer = InetAddress.getByAddress(byteArrayOf(192.toByte(), 0, 2, 2))
        val ntpMid = 0x89abcdef.toInt()
        reporter.receiveSr(0, ntpMid)
        reporter.receiveSr(0, 0x12345678, from = otherPeer)
        reporter.receiveSr(1, 0x12345678)
        reporter.receiveRtp(100, 0, ssrc = 0)

        nowNanos = 500_000_000L
        assertTrue(reporter.maybeSend({
            val report = ByteBuffer.wrap(it.data)
            assertEquals("delay from SR received at time zero", 32768, report.getInt(28))
            assertEquals(ntpMid, report.getInt(24))
        }))

        nowNanos = 750_000_000L
        reporter.receiveSr(0, 0x56789abc, from = otherPeer)
        reporter.receiveSr(1, 0x56789abc)
        nowNanos = 1_000_000_000L
        assertTrue(reporter.maybeSend({
            val report = ByteBuffer.wrap(it.data)
            assertEquals(ntpMid, report.getInt(24))
            assertEquals(65536, report.getInt(28))
        }))

        reporter.receiveRtp(10, 0, ssrc = 1)
        assertTrue(reporter.maybeSend({ assertEquals(0L, ByteBuffer.wrap(it.data).getLong(24)) }))
    }

    @Test
    fun malformedRtcpCompoundCannotReplaceTheLastSenderReport() {
        var nowNanos = 0L
        val reporter = RtcpReporter(19001, clockNanos = { nowNanos })
        reporter.receiveRtp(100, 0)
        reporter.receiveSr(1, 0x12345678)

        nowNanos = 250_000_000L
        val replacement = senderReport(1, 0x23456789)
        val rr = byteArrayOf(0x80.toByte(), 201.toByte(), 0, 1, 0, 0, 0, 1)
        val padded = replacement.copyOf(32).apply {
            this[0] = 0xa0.toByte()
            this[3] = 7
            this[31] = 4
        }
        for (malformed in listOf(
            replacement + rr.copyOf(4),
            replacement + rr.clone().apply { this[0] = 0x40 },
            replacement + rr.clone().apply { this[1] = 33 },
            replacement + byteArrayOf(0),
            replacement.clone().apply { this[0] = 0x81.toByte() },
            padded.clone().apply { this[31] = 0 },
            padded + rr,
        )) {
            reporter.onRtcpPacket(malformed, malformed.size, peer)
        }
        nowNanos = 500_000_000L
        assertTrue(reporter.maybeSend({
            val report = ByteBuffer.wrap(it.data)
            assertEquals("malformed compound cannot change LSR", 0x12345678, report.getInt(24))
            assertEquals(32768, report.getInt(28))
        }))

        val compound = replacement + rr
        reporter.onRtcpPacket(compound, compound.size, peer)
        nowNanos = 1_000_000_000L
        assertTrue(reporter.maybeSend({ assertEquals(0x23456789, ByteBuffer.wrap(it.data).getInt(24)) }))
    }

    @Test
    fun deactivationClearsFeedbackAndRejectsInFlightCommit() {
        var nowNanos = 0L
        val reporter = RtcpReporter(19001, clockNanos = { nowNanos })
        reporter.receiveRtp(100, 0)
        assertTrue(reporter.maybeSend({}))
        assertNotNull(reporter.latestFeedback)

        nowNanos = 500_000_000L
        assertTrue(reporter.maybeSend({ reporter.deactivate() }))
        assertNull("retired reporter cannot publish feedback from an old write", reporter.latestFeedback)

        nowNanos = 1_000_000_000L
        reporter.receiveSr(1, 0x12345678)
        reporter.receiveRtp(101, 90_000)
        assertFalse(reporter.maybeSend({ throw AssertionError("retired reporter must not send") }))
        assertNull(reporter.latestFeedback)
    }

    private fun RtcpReporter.receiveSr(ssrc: Int, ntpMid: Int, from: InetAddress = peer) {
        val sr = senderReport(ssrc, ntpMid)
        onRtcpPacket(sr, sr.size, from)
    }

    private fun senderReport(ssrc: Int, ntpMid: Int): ByteArray =
        ByteBuffer.allocate(28)
            .put(0x80.toByte())
            .put(200.toByte())
            .putShort(6)
            .putInt(ssrc)
            .putLong(ntpMid.toLong() shl 16)
            .array()

    private fun RtcpReporter.receiveRtp(
        sequence: Int,
        timestamp: Int,
        ssrc: Int = 1,
        from: InetAddress = peer,
    ) {
        val packet = rtpPacket(sequence, timestamp, ssrc)
        onRtpPacket(packet, packet.size, from)
    }

    private fun rtpPacket(sequence: Int, timestamp: Int, ssrc: Int = 1): ByteArray =
        ByteBuffer.allocate(13)
            .put(0x80.toByte())
            .put(33)
            .putShort(sequence.toShort())
            .putInt(timestamp)
            .putInt(ssrc)
            .put(0)
            .array()
}
