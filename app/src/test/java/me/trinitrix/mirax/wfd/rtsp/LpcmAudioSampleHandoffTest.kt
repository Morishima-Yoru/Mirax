package me.trinitrix.mirax.wfd.rtsp

import com.google.common.truth.Truth.assertThat
import me.trinitrix.mirax.wfd.LpcmAudioPlayer
import me.trinitrix.mirax.wfd.PcmOutput
import me.trinitrix.mirax.wfd.submitAudioSample
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/** Checks the approved source-PTS seam from the demux Sample into the audio owner. */
class LpcmAudioSampleHandoffTest {
    @Test
    fun demuxSamplePtsAndBytesReachAcceptedPcmWithoutChange() {
        val delivered = LinkedBlockingQueue<MpegTsDepacketizer.Sample>()
        val demux = MpegTsDepacketizer(object : MpegTsDepacketizer.Delivery {
            override fun onSample(sample: MpegTsDepacketizer.Sample, audio: Boolean, completedAtNanos: Long) {
                if (audio) delivered.add(sample)
            }

            override fun onDamage(damage: MpegTsDepacketizer.Damage) {}
        })
        fun send(payload: ByteArray, sequence: Int) {
            val rtp = RtpVectors.rtp(sequence, payload)
            demux.pushRtp(rtp, rtp.size)
        }
        // Lpcm PCM is byte-swapped on PES completion; the sample holds Android little-endian PCM16.
        val wirePcm = ByteArray(1920) { ((it xor 1) and 0xff).toByte() }
        send(RtpVectors.tables(), 0)
        send(RtpVectors.lpcm(pts = ptsBytes(123_456L), blocks = 6), 1)
        val sample = requireNotNull(delivered.poll(2, TimeUnit.SECONDS))
        assertThat(sample.pts90kHz).isEqualTo(123_456L)
        assertThat(sample.bytes).isEqualTo(wirePcm)

        val writes = LinkedBlockingQueue<ByteArray>()
        val closed = CountDownLatch(1)
        val output = object : PcmOutput {
            override fun start(): Boolean = true
            override fun write(pcm: ByteArray, offset: Int, length: Int): Int {
                writes.add(pcm.copyOfRange(offset, offset + length))
                return length
            }
            override fun close() {
                closed.countDown()
            }
        }
        val player = LpcmAudioPlayer { output }
        try {
            player.start()
            val session = requireNotNull(player.snapshot()).sessionId
            submitAudioSample(player, sample, session, "source-a")
            assertThat(writes.poll(2, TimeUnit.SECONDS)).isEqualTo(wirePcm)
            val snapshot = requireNotNull(player.snapshot())
            assertThat(snapshot.sourcePts90k).isEqualTo(123_456L)
            assertThat(snapshot.source).isEqualTo("source-a")
            assertThat(snapshot.acceptedFrames).isEqualTo(480L)
        } finally {
            player.stop()
            assertThat(closed.await(2, TimeUnit.SECONDS)).isTrue()
        }
    }

    private fun ptsBytes(pts: Long): ByteArray = byteArrayOf(
        (0x21 or (((pts shr 30).toInt() and 7) shl 1)).toByte(),
        (pts shr 22).toByte(),
        ((((pts shr 15).toInt() and 0x7F) shl 1) or 1).toByte(),
        (pts shr 7).toByte(),
        (((pts.toInt() and 0x7F) shl 1) or 1).toByte(),
    )
}
