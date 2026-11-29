package me.trinitrix.mirax.wfd.rtsp

import com.google.common.truth.Truth.assertThat
import org.junit.Test
import java.util.Arrays

/**
 * Focused JVM coverage for the typed video PES sample seam.
 *
 * <p>Samples are PES payloads, not displayed frames.
 */
class VideoPesDemuxMetadataTest {

    @Test
    fun pollSampleSharesSingleQueueWithPoll() {
        val payload = byteArrayOf(0x11, 0x22, 0x33)
        val ts = tsOf(pat(), pmt(), videoPusi(pesPacket(payload), 0))
        val rtp = rtpWrapSeq(ts, 7, 90_000L)

        val viaSample = MpegTsDepacketizer()
        viaSample.pushRtp(rtp, rtp.size)
        val sample = viaSample.pollSample()
        assertThat(sample).isNotNull()
        val got = sample?.bytes
        assertThat(got).isNotNull()
        assertThat(Arrays.equals(payload, got)).isTrue()
        assertThat(viaSample.pollSample()).isNull()
        assertThat(viaSample.poll()).isNull()

        val viaBytes = MpegTsDepacketizer()
        viaBytes.pushRtp(rtp, rtp.size)
        val bytes = viaBytes.poll()
        assertThat(bytes).isNotNull()
        assertThat(Arrays.equals(payload, bytes)).isTrue()
        assertThat(viaBytes.pollSample()).isNull()
    }

    @Test
    fun rtpSequenceWrapAcrossRtpPackets() {
        val payload = ByteArray(200) { i -> (i * 3 + 1).toByte() }
        val pes = pesPacket(payload)
        val first = pes.copyOfRange(0, 184)
        val second = pes.copyOfRange(184, pes.size)
        val firstTs = tsOf(pat(), pmt(), MpegTsDepacketizer.tsPacket(0x101, true, 0, first))
        val secondTs = tsOf(MpegTsDepacketizer.tsPacket(0x101, false, 1, second))
        val firstRtp = rtpWrapSeq(firstTs, 65535, 1_000L)
        val secondRtp = rtpWrapSeq(secondTs, 0, 1_000L)
        val demux = MpegTsDepacketizer()
        demux.pushRtp(firstRtp, firstRtp.size)
        assertThat(demux.pollSample()).isNull()
        demux.pushRtp(secondRtp, secondRtp.size)
        val sample = demux.pollSample()
        assertThat(sample).isNotNull()
        val got = sample?.bytes
        assertThat(Arrays.equals(payload, got)).isTrue()
        assertThat(sample?.rtpFirstSeq).isEqualTo(65535)
        assertThat(sample?.rtpLastSeq).isEqualTo(0)
        assertThat(sample?.rtpFirstTimestamp).isEqualTo(1_000L)
        assertThat(sample?.rtpLastTimestamp).isEqualTo(1_000L)
        assertThat(sample?.continuityAnomalies).isEqualTo(0)
        assertThat(sample?.boundaryGap).isFalse()
        assertThat(sample?.firstArrivalNanoTime).isNull()
        assertThat(sample?.lastArrivalNanoTime).isNull()
    }

    @Test
    fun ptsWrapStaysNumeric() {
        val maxPts = (1L shl 33) - 1
        val firstPayload = byteArrayOf(0x11, 0x22)
        val secondPayload = byteArrayOf(0x33, 0x44)
        val firstPes = pesWithPts(firstPayload, maxPts, malformed = false)
        val secondPes = pesWithPts(secondPayload, 0L, malformed = false)
        val firstTs = tsOf(pat(), pmt(), MpegTsDepacketizer.tsPacket(0x101, true, 0, firstPes))
        val secondTs = tsOf(MpegTsDepacketizer.tsPacket(0x101, true, 1, secondPes))
        val firstRtp = rtpWrapSeq(firstTs, 50, 11_000L)
        val secondRtp = rtpWrapSeq(secondTs, 51, 11_000L)
        val demux = MpegTsDepacketizer()
        demux.pushRtp(firstRtp, firstRtp.size)
        demux.pushRtp(secondRtp, secondRtp.size)
        val first = demux.pollSample()
        val second = demux.pollSample()
        assertThat(first).isNotNull()
        assertThat(second).isNotNull()
        assertThat(first?.sourcePts90k).isEqualTo(maxPts)
        assertThat(second?.sourcePts90k).isEqualTo(0L)
    }

    @Test
    fun pusiBoundaryGapFlaggedSeparately() {
        val firstPayload = byteArrayOf(0x11, 0x22)
        val secondPayload = byteArrayOf(0x33, 0x44)
        val firstPes = pesWithPts(firstPayload, 1_000L, malformed = false)
        val secondPes = pesWithPts(secondPayload, 2_000L, malformed = false)
        // CC jumps 5 -> 7: the gap belongs to the boundary, not inside either PES.
        val firstTs = tsOf(pat(), pmt(), MpegTsDepacketizer.tsPacket(0x101, true, 5, firstPes))
        val secondTs = tsOf(MpegTsDepacketizer.tsPacket(0x101, true, 7, secondPes))
        val firstRtp = rtpWrapSeq(firstTs, 60, 12_000L)
        val secondRtp = rtpWrapSeq(secondTs, 61, 12_000L)
        val demux = MpegTsDepacketizer()
        demux.pushRtp(firstRtp, firstRtp.size)
        demux.pushRtp(secondRtp, secondRtp.size)
        val first = demux.pollSample()
        val second = demux.pollSample()
        assertThat(first).isNotNull()
        assertThat(second).isNotNull()
        assertThat(first?.boundaryGap).isFalse()
        assertThat(first?.continuityAnomalies).isEqualTo(0)
        assertThat(first?.sourcePts90k).isEqualTo(1_000L)
        assertThat(Arrays.equals(firstPayload, first?.bytes)).isTrue()
        assertThat(second?.boundaryGap).isTrue()
        assertThat(second?.continuityAnomalies).isEqualTo(0)
        assertThat(second?.sourcePts90k).isEqualTo(2_000L)
        assertThat(Arrays.equals(secondPayload, second?.bytes)).isTrue()
    }

    @Test
    fun arrivalTimestampsFollowFragmentsAcrossRtp() {
        val payload = ByteArray(200) { i -> (i * 3 + 1).toByte() }
        val pes = pesPacket(payload)
        val first = pes.copyOfRange(0, 184)
        val second = pes.copyOfRange(184, pes.size)
        val firstTs = tsOf(pat(), pmt(), MpegTsDepacketizer.tsPacket(0x101, true, 0, first))
        val secondTs = tsOf(MpegTsDepacketizer.tsPacket(0x101, false, 1, second))
        val firstRtp = rtpWrapSeq(firstTs, 70, 1_000L)
        val secondRtp = rtpWrapSeq(secondTs, 71, 1_000L)
        val demux = MpegTsDepacketizer()
        // Negative nanoTime values are kept as-is; the origin is arbitrary.
        demux.pushRtp(firstRtp, firstRtp.size, 5_000L)
        assertThat(demux.pollSample()).isNull()
        demux.pushRtp(secondRtp, secondRtp.size, -5L)
        val sample = demux.pollSample()
        assertThat(sample).isNotNull()
        assertThat(Arrays.equals(payload, sample?.bytes)).isTrue()
        assertThat(sample?.firstArrivalNanoTime).isEqualTo(5_000L)
        assertThat(sample?.lastArrivalNanoTime).isEqualTo(-5L)
        assertThat(sample?.rtpFirstSeq).isEqualTo(70)
        assertThat(sample?.rtpLastSeq).isEqualTo(71)
    }

    @Test
    fun arrivalNotAttributedAcrossPusiAndNullWhenUnknown() {
        val firstPayload = byteArrayOf(0x11, 0x22)
        val secondPayload = byteArrayOf(0x33, 0x44)
        val firstTs = tsOf(pat(), pmt(), MpegTsDepacketizer.tsPacket(0x101, true, 3, pesPacket(firstPayload)))
        val secondTs = tsOf(MpegTsDepacketizer.tsPacket(0x101, true, 4, pesPacket(secondPayload)))
        val tailTs = tsOf(MpegTsDepacketizer.tsPacket(0x101, true, 5, pesPacket(byteArrayOf(0x55.toByte()))))
        val demux = MpegTsDepacketizer()
        demux.pushRtp(rtpWrapSeq(firstTs, 80, 13_000L), firstTs.size + 12, 100L)
        demux.pushRtp(rtpWrapSeq(secondTs, 81, 13_000L), secondTs.size + 12, 200L)
        demux.pushRtp(rtpWrapSeq(tailTs, 82, 13_000L), tailTs.size + 12, 300L)
        val first = demux.pollSample()
        val second = demux.pollSample()
        assertThat(first).isNotNull()
        assertThat(second).isNotNull()
        assertThat(first?.firstArrivalNanoTime).isEqualTo(100L)
        assertThat(first?.lastArrivalNanoTime).isEqualTo(100L)
        assertThat(second?.firstArrivalNanoTime).isEqualTo(200L)
        assertThat(second?.lastArrivalNanoTime).isEqualTo(200L)

        // Legacy two-arg push leaves arrival unknown.
        val plain = MpegTsDepacketizer()
        val plainTs = tsOf(pat(), pmt(), MpegTsDepacketizer.tsPacket(0x101, true, 0, pesPacket(firstPayload)))
        val plainRtp = rtpWrapSeq(plainTs, 83, 14_000L)
        plain.pushRtp(plainRtp, plainRtp.size)
        val plainSample = plain.pollSample()
        assertThat(plainSample).isNotNull()
        assertThat(plainSample?.firstArrivalNanoTime).isNull()
        assertThat(plainSample?.lastArrivalNanoTime).isNull()
    }

    @Test
    fun pesAcrossPacketsCarriesPts() {
        val payload = ByteArray(200) { i -> (i + 5).toByte() }
        val pts = 81_000L
        val pes = pesWithPts(payload, pts, malformed = false)
        val first = pes.copyOfRange(0, 184)
        val second = pes.copyOfRange(184, pes.size)
        val ts = tsOf(pat(), pmt(), MpegTsDepacketizer.tsPacket(0x101, true, 4, first), MpegTsDepacketizer.tsPacket(0x101, false, 5, second))
        val rtp = rtpWrapSeq(ts, 10, 2_000L)
        val demux = MpegTsDepacketizer()
        demux.pushRtp(rtp, rtp.size)
        val sample = demux.pollSample()
        assertThat(sample).isNotNull()
        assertThat(sample?.sourcePts90k).isEqualTo(pts)
        assertThat(Arrays.equals(payload, sample?.bytes)).isTrue()
    }

    @Test
    fun malformedPtsMarkersYieldNull() {
        val payload = byteArrayOf(0x01, 0x02, 0x03, 0x04)
        val pes = pesWithPts(payload, 90_000L, malformed = true)
        val ts = tsOf(pat(), pmt(), MpegTsDepacketizer.tsPacket(0x101, true, 0, pes))
        val rtp = rtpWrapSeq(ts, 11, 3_000L)
        val demux = MpegTsDepacketizer()
        demux.pushRtp(rtp, rtp.size)
        val first = demux.pollSample()
        assertThat(first).isNotNull()
        assertThat(first?.sourcePts90k).isNull()
        assertThat(Arrays.equals(payload, first?.bytes)).isTrue()
    }

    @Test
    fun missingPtsYieldsNull() {
        val payload = byteArrayOf(0x0A, 0x0B)
        val ts = tsOf(pat(), pmt(), MpegTsDepacketizer.tsPacket(0x101, true, 0, pesPacket(payload)))
        val rtp = rtpWrapSeq(ts, 13, 4_000L)
        val demux = MpegTsDepacketizer()
        demux.pushRtp(rtp, rtp.size)
        val first = demux.pollSample()
        assertThat(first).isNotNull()
        assertThat(first?.sourcePts90k).isNull()
    }

    @Test
    fun videoContinuityGapCounted() {
        val payload = ByteArray(200) { i -> i.toByte() }
        val pes = pesPacket(payload)
        val first = pes.copyOfRange(0, 184)
        val second = pes.copyOfRange(184, pes.size)
        val ts = tsOf(
            pat(),
            pmt(),
            MpegTsDepacketizer.tsPacket(0x101, true, 0, first),
            MpegTsDepacketizer.tsPacket(0x101, false, 2, second),
        )
        val rtp = rtpWrapSeq(ts, 20, 5_000L)
        val demux = MpegTsDepacketizer()
        demux.pushRtp(rtp, rtp.size)
        val sample = demux.pollSample()
        assertThat(sample).isNotNull()
        assertThat(sample?.continuityAnomalies).isEqualTo(1)
        assertThat(sample?.transportError).isFalse()
    }

    @Test
    fun videoContinuityDuplicateAndTeiFlagged() {
        val payload = ByteArray(200) { i -> (i * 2).toByte() }
        val pes = pesPacket(payload)
        val first = pes.copyOfRange(0, 184)
        val second = pes.copyOfRange(184, pes.size)
        val dup = MpegTsDepacketizer.tsPacket(0x101, false, 0, second)
        dup[1] = (dup[1].toInt() or 0x80).toByte()
        val ts = tsOf(pat(), pmt(), MpegTsDepacketizer.tsPacket(0x101, true, 0, first), dup)
        val rtp = rtpWrapSeq(ts, 21, 6_000L)
        val demux = MpegTsDepacketizer()
        demux.pushRtp(rtp, rtp.size)
        val sample = demux.pollSample()
        assertThat(sample).isNotNull()
        assertThat(sample?.continuityAnomalies).isEqualTo(1)
        assertThat(sample?.transportError).isTrue()
    }

    @Test
    fun newPusiFinishesPreviousWithoutAttribution() {
        val firstPayload = byteArrayOf(0x11, 0x22)
        val secondPayload = byteArrayOf(0x33, 0x44)
        val firstPes = pesWithPts(firstPayload, 1_000L, malformed = false)
        val secondPes = pesWithPts(secondPayload, 2_000L, malformed = false)
        val firstTs = tsOf(pat(), pmt(), MpegTsDepacketizer.tsPacket(0x101, true, 0, firstPes))
        val secondTs = tsOf(MpegTsDepacketizer.tsPacket(0x101, true, 1, secondPes))
        val firstRtp = rtpWrapSeq(firstTs, 30, 7_000L)
        val secondRtp = rtpWrapSeq(secondTs, 31, 8_000L)
        val demux = MpegTsDepacketizer()
        demux.pushRtp(firstRtp, firstRtp.size)
        demux.pushRtp(secondRtp, secondRtp.size)
        // Second PES still open; terminate it.
        val tail = tsOf(MpegTsDepacketizer.tsPacket(0x101, true, 2, pesPacket(byteArrayOf(0x55.toByte()))))
        val tailRtp = rtpWrapSeq(tail, 32, 9_000L)
        demux.pushRtp(tailRtp, tailRtp.size)
        val first = demux.pollSample()
        val second = demux.pollSample()
        assertThat(first).isNotNull()
        assertThat(second).isNotNull()
        assertThat(first?.rtpFirstSeq).isEqualTo(30)
        assertThat(first?.rtpLastSeq).isEqualTo(30)
        assertThat(first?.sourcePts90k).isEqualTo(1_000L)
        assertThat(second?.rtpFirstSeq).isEqualTo(31)
        assertThat(second?.rtpLastSeq).isEqualTo(31)
        assertThat(second?.sourcePts90k).isEqualTo(2_000L)
        assertThat(Arrays.equals(firstPayload, first?.bytes)).isTrue()
        assertThat(Arrays.equals(secondPayload, second?.bytes)).isTrue()
    }

    @Test
    fun declaredLengthCutShortByNewPusiMarkedTruncated() {
        val bigPayload = ByteArray(200) { i -> (i * 3 + 1).toByte() }
        val bigPes = pesPacket(bigPayload)
        // PES header plus only the first 175 payload bytes; declared length needs 200.
        val head = bigPes.copyOfRange(0, 184)
        val realHead = bigPayload.copyOfRange(0, 175)
        val nextPayload = byteArrayOf(0x55.toByte())
        val firstTs = tsOf(pat(), pmt(), MpegTsDepacketizer.tsPacket(0x101, true, 0, head))
        val secondTs = tsOf(MpegTsDepacketizer.tsPacket(0x101, true, 1, pesPacket(nextPayload)))
        val firstRtp = rtpWrapSeq(firstTs, 90, 15_000L)
        val secondRtp = rtpWrapSeq(secondTs, 91, 15_000L)
        val demux = MpegTsDepacketizer()
        demux.pushRtp(firstRtp, firstRtp.size, 1_000L)
        assertThat(demux.pollSample()).isNull()
        demux.pushRtp(secondRtp, secondRtp.size, 2_000L)

        val partial = demux.pollSample()
        val next = demux.pollSample()
        assertThat(partial).isNotNull()
        assertThat(next).isNotNull()
        // Partial bytes preserved exactly, flagged so trace cannot claim completeness.
        assertThat(Arrays.equals(realHead, partial?.bytes)).isTrue()
        assertThat(partial?.truncated).isTrue()
        assertThat(partial?.rtpFirstSeq).isEqualTo(90)
        assertThat(partial?.rtpLastSeq).isEqualTo(90)
        assertThat(partial?.firstArrivalNanoTime).isEqualTo(1_000L)
        assertThat(partial?.lastArrivalNanoTime).isEqualTo(1_000L)
        // New PES keeps its own provenance and is complete by declared length.
        assertThat(Arrays.equals(nextPayload, next?.bytes)).isTrue()
        assertThat(next?.truncated).isFalse()
        assertThat(next?.rtpFirstSeq).isEqualTo(91)
        assertThat(next?.rtpLastSeq).isEqualTo(91)
        assertThat(next?.firstArrivalNanoTime).isEqualTo(2_000L)
        assertThat(next?.lastArrivalNanoTime).isEqualTo(2_000L)
        assertThat(next?.boundaryGap).isFalse()
    }

    @Test
    fun legacyPollStillPopsSameBytes() {
        val payload = byteArrayOf(0x09, 0x08)
        val ts = tsOf(pat(), pmt(), MpegTsDepacketizer.tsPacket(0x101, true, 0, pesPacket(payload)))
        val rtp = rtpWrapSeq(ts, 40, 10_000L)
        val demux = MpegTsDepacketizer()
        demux.pushRtp(rtp, rtp.size)
        val tail = tsOf(MpegTsDepacketizer.tsPacket(0x101, true, 1, pesPacket(byteArrayOf(0x55.toByte()))))
        val tailRtp = rtpWrapSeq(tail, 41, 10_000L)
        demux.pushRtp(tailRtp, tailRtp.size)
        val viaPoll = demux.poll()
        assertThat(viaPoll).isNotNull()
        assertThat(Arrays.equals(payload, viaPoll)).isTrue()
    }

    private fun tsOf(vararg packets: ByteArray): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        packets.forEach { out.write(it) }
        return out.toByteArray()
    }

    private fun videoPusi(pes: ByteArray, cc: Int): ByteArray {
        return MpegTsDepacketizer.tsPacket(0x101, true, cc, pes)
    }

    private fun rtpWrapSeq(payload: ByteArray, seq: Int, timestamp: Long): ByteArray {
        val out = ByteArray(12 + payload.size)
        out[0] = 0x80.toByte()
        out[1] = 33
        out[2] = ((seq shr 8) and 0xFF).toByte()
        out[3] = (seq and 0xFF).toByte()
        out[4] = ((timestamp shr 24) and 0xFF).toByte()
        out[5] = ((timestamp shr 16) and 0xFF).toByte()
        out[6] = ((timestamp shr 8) and 0xFF).toByte()
        out[7] = (timestamp and 0xFF).toByte()
        System.arraycopy(payload, 0, out, 12, payload.size)
        return out
    }

    private fun pesPacket(payload: ByteArray): ByteArray {
        val afterLength = 3 + payload.size
        val pes = ByteArray(6 + afterLength)
        pes[2] = 1
        pes[3] = 0xE0.toByte()
        pes[4] = ((afterLength shr 8) and 0xFF).toByte()
        pes[5] = (afterLength and 0xFF).toByte()
        pes[6] = 0x80.toByte()
        pes[7] = 0x00
        pes[8] = 0x00
        System.arraycopy(payload, 0, pes, 9, payload.size)
        return pes
    }

    private fun pesWithPts(payload: ByteArray, pts: Long, malformed: Boolean): ByteArray {
        val headerLen = 5
        val afterLength = 3 + headerLen + payload.size
        val pes = ByteArray(6 + afterLength)
        pes[2] = 1
        pes[3] = 0xE0.toByte()
        pes[4] = ((afterLength shr 8) and 0xFF).toByte()
        pes[5] = (afterLength and 0xFF).toByte()
        pes[6] = 0x80.toByte()
        pes[7] = 0x80.toByte()
        pes[8] = headerLen.toByte()
        var b0 = (0x20 or (((pts shr 30) and 0x07).toInt() shl 1) or 0x01).toByte()
        val b1 = ((pts shr 22) and 0xFF).toByte()
        var b2 = ((((pts shr 15) and 0x7F).toInt() shl 1) or 0x01).toByte()
        val b3 = ((pts shr 7) and 0xFF).toByte()
        val b4 = (((pts and 0x7F).toInt() shl 1) or 0x01).toByte()
        if (malformed) {
            b0 = (b0.toInt() and 0xFE).toByte()
            b2 = (b2.toInt() and 0xFE).toByte()
        }
        pes[9] = b0
        pes[10] = b1
        pes[11] = b2
        pes[12] = b3
        pes[13] = b4
        System.arraycopy(payload, 0, pes, 14, payload.size)
        return pes
    }

    private fun pat(): ByteArray {
        val section = byteArrayOf(
            0x00,
            0xB0.toByte(), 0x0D,
            0x00, 0x01,
            0xC1.toByte(),
            0x00, 0x00,
            0x00, 0x01,
            0xE1.toByte(), 0x00,
            0x00, 0x00, 0x00, 0x00,
        )
        val payload = ByteArray(1 + section.size)
        payload[0] = 0x00
        System.arraycopy(section, 0, payload, 1, section.size)
        return MpegTsDepacketizer.tsPacket(0x000, true, 0, payload)
    }

    private fun pmt(): ByteArray {
        val streams = byteArrayOf(
            0x1B, 0xE1.toByte(), 0x01, 0xF0.toByte(), 0x00,
        )
        val section = byteArrayOf(
            0x02,
            0xB0.toByte(), (0x0D + streams.size).toByte(),
            0x00, 0x01,
            0xC1.toByte(),
            0x00, 0x00,
            0xE1.toByte(), 0x01,
            0xF0.toByte(), 0x00,
        ) + streams + byteArrayOf(0x00, 0x00, 0x00, 0x00)
        val payload = ByteArray(1 + section.size)
        payload[0] = 0x00
        System.arraycopy(section, 0, payload, 1, section.size)
        return MpegTsDepacketizer.tsPacket(0x100, true, 0, payload)
    }
}
