package me.trinitrix.mirax.wfd

import com.google.common.truth.Truth.assertThat
import me.trinitrix.mirax.wfd.rtsp.MpegTsDepacketizer
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Uses actual PAT/PMT/audio PES and the Controller's production-used handoff. */
class AudioPesDiagnosticsTest {
    @Test
    fun audioPtsRemainsPairedWithExactPcmAndLegacyPollConsumesSameQueue() {
        val demux = configuredDemux()
        deliver(demux, audioPackets(123_456_789))
        val sample = requireNotNull(demux.pollAudioSample())
        assertThat(sample.sourcePts90k).isEqualTo(123_456_789)
        assertThat(sample.bytes).isEqualTo(littleEndianPcm())
        assertThat(demux.pollAudio()).isNull()
        deliver(demux, audioPackets(8_589_934_591, firstContinuity = 11))
        assertThat(demux.pollAudio()).isEqualTo(littleEndianPcm())
        assertThat(demux.pollAudioSample()).isNull()
    }

    @Test
    fun absentAndMalformedAudioPtsAreUnknownWithoutDroppingPcm() {
        val vectors = listOf(
            audioPackets(null),
            audioPackets(90_000, corruptMarker = true),
            audioPackets(90_000, wrongPrefix = true),
        )
        for (packets in vectors) {
            val demux = configuredDemux()
            deliver(demux, packets)
            val sample = requireNotNull(demux.pollAudioSample())
            assertThat(sample.sourcePts90k).isNull()
            assertThat(sample.bytes).isEqualTo(littleEndianPcm())
        }
    }

    @Test
    fun lossDoesNotLeakOldPtsIntoRecoveredAudio() {
        val demux = configuredDemux()
        val broken = audioPackets(111)
        deliver(demux, broken.filterIndexed { index, _ -> index != 1 })
        assertThat(demux.pollAudioSample()).isNull()
        deliver(demux, audioPackets(222, firstContinuity = 11))
        val recovered = requireNotNull(demux.pollAudioSample())
        assertThat(recovered.sourcePts90k).isEqualTo(222)
        assertThat(recovered.bytes).isEqualTo(littleEndianPcm())
    }

    @Test
    fun realControllerHandoffCarriesPtsSourceAndSessionTokenWithoutChangingPcm() {
        val demux = configuredDemux()
        deliver(demux, audioPackets(77_000))
        val sample = requireNotNull(demux.pollAudioSample())
        val firstEntered = CountDownLatch(1)
        val resume = CountDownLatch(1)
        val secondEntered = CountDownLatch(1)
        val resumeSecond = CountDownLatch(1)
        val closed = CountDownLatch(1)
        var delivered: ByteArray? = null
        var calls = 0
        val output = object : PcmOutput {
            override fun start() = true
            override fun write(pcm: ByteArray, offset: Int, length: Int): Int {
                if (++calls == 1) {
                    firstEntered.countDown()
                    check(resume.await(2, TimeUnit.SECONDS))
                } else {
                    delivered = pcm.copyOfRange(offset, offset + length)
                    secondEntered.countDown()
                    check(resumeSecond.await(2, TimeUnit.SECONDS))
                }
                return length
            }
            override fun close() { closed.countDown() }
        }
        val player = LpcmAudioPlayer { output }
        try {
            player.start()
            val session = requireNotNull(player.snapshot()).sessionId
            player.submit(ByteArray(4))
            assertThat(firstEntered.await(2, TimeUnit.SECONDS)).isTrue()
            submitAudioSample(player, sample, session, "fixture-source/session=9/generation=3")
            val queued = requireNotNull(player.snapshot())
            assertThat(queued.sourcePts90k).isEqualTo(77_000)
            assertThat(queued.source).isEqualTo("fixture-source/session=9/generation=3")
            assertThat(queued.queuedContentNanos).isEqualTo(10_000_000)
            resume.countDown()
            assertThat(secondEntered.await(2, TimeUnit.SECONDS)).isTrue()
            assertThat(delivered).isEqualTo(littleEndianPcm())
        } finally {
            player.stop()
            resume.countDown()
            resumeSecond.countDown()
            assertThat(closed.await(2, TimeUnit.SECONDS)).isTrue()
        }
    }

    @Test
    fun twoDistinctPcmSamples_completeInOrderWithoutScratchTail() {
        // Longer accepted first, then a valid 320-byte second: both queued
        // before either poll, so scratch reuse cannot alias or leave a tail.
        val first = littleEndianPcm()
        val secondPcm = ByteArray(320) { ((it * 3 + 1) and 0xFF).toByte() }
        val expectedSecond = ByteArray(320) { secondPcm[it xor 1] }
        val firstPackets = audioPackets(111L)
        val demux = configuredDemux()
        deliver(demux, firstPackets)
        deliver(demux, audioPackets(222L, pcm = secondPcm, firstContinuity = firstPackets.size))
        val one = requireNotNull(demux.pollAudioSample())
        val two = requireNotNull(demux.pollAudioSample())
        assertThat(one.sourcePts90k).isEqualTo(111L)
        assertThat(two.sourcePts90k).isEqualTo(222L)
        assertThat(one.bytes).isEqualTo(littleEndianPcm())
        assertThat(two.bytes).isEqualTo(expectedSecond)
        assertThat(demux.pollAudioSample()).isNull()
    }

    /** @return a parser configured through actual PSI, never private state mutation. */
    private fun configuredDemux(): MpegTsDepacketizer {
        val pat = byteArrayOf(0, 0, 0xB0.toByte(), 0x0D, 0, 1, 0xC1.toByte(), 0, 0, 0, 1, 0xE1.toByte(), 0, 0, 0, 0, 0)
        val pmt = byteArrayOf(0, 2, 0xB0.toByte(), 0x17, 0, 1, 0xC1.toByte(), 0, 0, 0xE1.toByte(), 1, 0xF0.toByte(), 0,
            0x1B, 0xE1.toByte(), 1, 0xF0.toByte(), 0, 0x83.toByte(), 0xE1.toByte(), 2, 0xF0.toByte(), 0, 0, 0, 0, 0)
        return MpegTsDepacketizer().also {
            deliver(it, listOf(MpegTsDepacketizer.tsPacket(0, true, 0, pat), MpegTsDepacketizer.tsPacket(0x100, true, 0, pmt)))
        }
    }

    /** @return an exact PCM vector in the Android byte order. */
    private fun littleEndianPcm() = ByteArray(1920) { if (it % 2 == 0) 0x34 else 0x12 }

    /** Builds wire vectors only; all parsing and metadata calculations remain production code. */
    private fun audioPackets(
        pts: Long?,
        pcm: ByteArray = ByteArray(1920) { if (it % 2 == 0) 0x12 else 0x34 },
        firstContinuity: Int = 0,
        corruptMarker: Boolean = false,
        wrongPrefix: Boolean = false,
    ): List<ByteArray> {
        val ptsBytes = if (pts == null) byteArrayOf() else byteArrayOf(
            (0x21 or (((pts shr 30).toInt() and 7) shl 1)).toByte(),
            (pts shr 22).toByte(),
            ((((pts shr 15).toInt() and 0x7F) shl 1) or 1).toByte(),
            (pts shr 7).toByte(),
            (((pts.toInt() and 0x7F) shl 1) or 1).toByte(),
        )
        if (corruptMarker) ptsBytes[4] = (ptsBytes[4].toInt() and 0xFE).toByte()
        if (wrongPrefix) ptsBytes[0] = (ptsBytes[0].toInt() or 0x10).toByte()
        val payload = byteArrayOf(0xA0.toByte(), (pcm.size / 320).toByte(), 0, 0x11) + pcm
        val length = 3 + ptsBytes.size + payload.size
        val pes = byteArrayOf(0, 0, 1, 0xBD.toByte(), (length shr 8).toByte(), length.toByte(), 0x80.toByte(),
            if (pts == null) 0 else 0x80.toByte(), ptsBytes.size.toByte()) + ptsBytes + payload
        return pes.indices.step(184).map { offset ->
            MpegTsDepacketizer.tsPacket(0x102, offset == 0, (firstContinuity + offset / 184) and 15,
                pes.copyOfRange(offset, minOf(offset + 184, pes.size)))
        }
    }

    /** Delivers genuine RTP/TS bytes to the parser. */
    private fun deliver(demux: MpegTsDepacketizer, packets: List<ByteArray>) {
        val rtp = MpegTsDepacketizer.rtpWrap(packets.fold(byteArrayOf()) { bytes, packet -> bytes + packet })
        demux.pushRtp(rtp, rtp.size)
    }
}
