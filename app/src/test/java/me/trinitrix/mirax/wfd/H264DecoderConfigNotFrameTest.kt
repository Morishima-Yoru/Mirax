package me.trinitrix.mirax.wfd

import android.graphics.SurfaceTexture
import android.media.MediaCodec
import android.media.MediaFormat
import android.os.Handler
import android.view.Surface
import com.google.common.truth.Truth.assertThat
import me.trinitrix.mirax.wfd.trace.TraceBridge
import me.trinitrix.mirax.wfd.trace.TraceReason
import me.trinitrix.mirax.wfd.trace.TraceStage
import org.junit.Test

/** PLY-013 AC10: a codec-config submit is not a presented frame. */
class H264DecoderConfigNotFrameTest {

    private data class Rec(val bytes: ByteArray, val flags: Int, val pesSequence: Long)

    private class Codec : AvcCodecInput {
        override val name: String = "test.avc.decoder"
        val queued = mutableListOf<Rec>()

        override var lastInputCapacityBytes: Int = -1
            private set
        var failQueueFrom: Int = Int.MAX_VALUE

        override fun configure(format: MediaFormat, surface: Surface) {}
        override fun start() {}
        override fun setOutputSurface(surface: Surface) {}

        override fun queueInput(
            bytes: ByteArray,
            ptsUs: Long,
            flags: Int,
            traceSessionId: Long,
            traceGeneration: Long,
            pesSequence: Long,
            codecGeneration: Long,
        ): Boolean {
            if (queued.size >= failQueueFrom) {
                lastInputCapacityBytes = -1
                return false
            }
            lastInputCapacityBytes = -1
            queued.add(Rec(bytes.copyOf(), flags, pesSequence))
            return true
        }

        override fun dequeueOutputBuffer(info: MediaCodec.BufferInfo, timeoutUs: Long): Int = -1
        override fun releaseOutputBuffer(index: Int, render: Boolean) {}
        override fun setOnFrameRenderedListener(
            listener: MediaCodec.OnFrameRenderedListener?,
            handler: Handler?,
        ) {}
        override fun stop() {}
        override fun release() {}
    }

    private fun surface(): Surface = object : Surface(SurfaceTexture(0)) {
        override fun isValid(): Boolean = true
    }

    private fun fixture(): ByteArray {
        val s = javaClass.getResourceAsStream("/avc/baseline_id0_16x16.h264")
            ?: error("missing fixture")
        return s.use { it.readBytes() }
    }

    @Test
    fun configSubmitIsNotAPresentedFrameAndKeepsPesIdentity() {
        val session = 25201L
        val generation = TraceBridge.arm(session)
        try {
            val codec = Codec()
            val decoder = H264SurfaceDecoder(
                requestUptimeMillis = { 1_000L },
                createCodecInput = { codec },
                elapsedRealtimeMillis = { 1_000L },
            )
            val f = fixture()
            val csdOnly = f.copyOfRange(0, 35)
            val idrOnly = f.copyOfRange(35, 224)

            decoder.setFormat(16, 16, 30)
            decoder.attachSurface(surface())

            decoder.submitAccessUnit(csdOnly, session, generation, 10L)
            assertThat(codec.queued).isEmpty()
            assertThat(decoder.pendingFrames).isEqualTo(0)
            assertThat(decoder.framesDecoded).isEqualTo(0L)

            decoder.submitAccessUnit(idrOnly, session, generation, 11L)
            val csd = codec.queued.filter { it.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0 }
            val pics = codec.queued.filter { it.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0 }
            assertThat(csd).hasSize(1)
            assertThat(pics).hasSize(1)
            assertThat(decoder.framesDecoded).isEqualTo(0L)
            assertThat(csd.single().pesSequence).isEqualTo(-1L)
            assertThat(pics.single().pesSequence).isEqualTo(11L)
        } finally {
            TraceBridge.endSession(session, generation)
        }
    }

    /**
     * PLY-013 AC4: an IDR backlog clear drops parked pictures but must leave the
     * retained parameter set usable, so a later IDR still decodes without the
     * source re-sending SPS/PPS, and the clear creates no config rejection.
     */
    @Test
    fun idrBacklogClear_retainsParameterSetForNextIdr() {
        val session = 25202L
        val generation = TraceBridge.arm(session)
        try {
            val codec = Codec()
            val decoder = H264SurfaceDecoder(
                requestUptimeMillis = { 1_000L },
                createCodecInput = { codec },
                elapsedRealtimeMillis = { 1_000L },
            )
            val f = fixture()
            val csdOnly = f.copyOfRange(0, 35)
            val idrOnly = f.copyOfRange(35, 224)
            val pAu = f.copyOfRange(224, 233)

            decoder.setFormat(16, 16, 30)
            decoder.attachSurface(surface())

            decoder.submitAccessUnit(csdOnly, session, generation, 1L)
            decoder.submitAccessUnit(idrOnly, session, generation, 2L)
            assertThat(decoder.isAwaitingKeyframe).isFalse()
            val parsesAfterPrime =
                decoder.parameterStoreSpsParses + decoder.parameterStorePpsParses

            // Input rings full: parked pictures cannot reach the codec, so they
            // accumulate in pending exactly like a squeezed live ring.
            codec.failQueueFrom = codec.queued.size
            for (sequence in 3L..6L) {
                decoder.submitAccessUnit(pAu, session, generation, sequence)
            }
            assertThat(decoder.pendingFrames).isEqualTo(4)

            // The ring stays full while the IDR arrives. If it were released first, the
            // background drain thread could move the parked AUs and the clear would have
            // nothing left to report -- that race made this assertion flaky.
            codec.queued.clear()
            decoder.submitAccessUnit(idrOnly, session, generation, 7L)

            val cleared = TraceBridge.snapshotForTests().events
                .filter { it.reason == TraceReason.IDR_BACKLOG_CLEARED }
            assertThat(cleared).hasSize(4)
            codec.failQueueFrom = Int.MAX_VALUE
            // The IDR itself reached the codec: the clear freed the park, it did not
            // wedge the ring or discard the retained configuration.
            assertThat(decoder.isAwaitingKeyframe).isFalse()

            val rejections = TraceBridge.snapshotForTests().events.filter {
                it.stage == TraceStage.DECODER_QUEUED &&
                    (it.reason == TraceReason.INVALID_CONFIG ||
                        it.reason == TraceReason.CORRUPT_AU)
            }
            assertThat(rejections).isEmpty()

            codec.queued.clear()
            decoder.submitAccessUnit(idrOnly, session, generation, 8L)

            val pics = codec.queued.filter {
                it.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0
            }
            assertThat(pics.map { it.pesSequence }).contains(8L)
            assertThat(decoder.parameterStoreSpsParses + decoder.parameterStorePpsParses)
                .isEqualTo(parsesAfterPrime)
        } finally {
            TraceBridge.endSession(session, generation)
        }
    }
}
