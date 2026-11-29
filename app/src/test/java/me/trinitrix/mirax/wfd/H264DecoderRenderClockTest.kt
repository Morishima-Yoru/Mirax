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

/**
 * SURFACE_RENDERED must carry a receiver-monotonic clock, not the codec-echoed PTS.
 *
 * Field evidence (run ddc27632, trace.csv sha256 902450bb..78ff6b): all 4,091 nonzero
 * SURFACE_RENDERED rows had monoNanos == outputPtsUs * 1000. The device codec echoes
 * the PTS back through the OnFrameRenderedListener nanoTime argument, so the recorder
 * stores a PTS-derived label where the schema promises a System.nanoTime reading. That
 * keeps displayed_pixels_verified and callback_timebase_verified false in
 * trace_summary.py and leaves PLY-005's presentation-interval metric uncomputable.
 *
 * The callback is driven reflectively because the platform MediaCodec token cannot be
 * constructed off-device; only the two timestamp arguments are under test.
 */
class H264DecoderRenderClockTest {

    private class Codec : AvcCodecInput {
        override val name: String = "test.avc.decoder"
        var failQueueFrom: Int = Int.MAX_VALUE
        private var accepted: Int = 0

        override var lastInputCapacityBytes: Int = -1
            private set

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
            if (accepted >= failQueueFrom) {
                lastInputCapacityBytes = -1
                return false
            }
            accepted++
            lastInputCapacityBytes = -1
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

    private fun driveRenderCallback(
        decoder: H264SurfaceDecoder,
        session: Long,
        generation: Long,
        presentationTimeUs: Long,
        platformNanos: Long,
    ) {
        val m = H264SurfaceDecoder::class.java.getDeclaredMethod(
            "onRenderCallback",
            Long::class.javaPrimitiveType,
            Long::class.javaPrimitiveType,
            Long::class.javaPrimitiveType,
            Long::class.javaPrimitiveType,
            Long::class.javaPrimitiveType,
        )
        m.isAccessible = true
        m.invoke(decoder, session, generation, 1L, presentationTimeUs, platformNanos)
    }

    @Test
    fun surfaceRendered_recordsReceiverMonotonicClock_notCodecEchoedPts() {
        val session = 25301L
        val generation = TraceBridge.arm(session)
        try {
            val codec = Codec()
            val decoder = H264SurfaceDecoder(
                requestUptimeMillis = { 1_000L },
                createCodecInput = { codec },
                elapsedRealtimeMillis = { 1_000L },
            )
            val f = fixture()
            decoder.setFormat(16, 16, 30)
            decoder.attachSurface(surface())
            decoder.submitAccessUnit(f.copyOfRange(0, 35), session, generation, 1L)
            decoder.submitAccessUnit(f.copyOfRange(35, 224), session, generation, 2L)

            // The device codec echoes PTS microseconds back as the nanoTime argument.
            val echoedPtsUs = 2_000_000L
            val codecEchoedNanos = echoedPtsUs * 1000L

            val before = System.nanoTime()
            driveRenderCallback(decoder, session, generation, echoedPtsUs, codecEchoedNanos)
            val after = System.nanoTime()

            val rendered = TraceBridge.snapshotForTests().events
                .filter { it.stage == TraceStage.SURFACE_RENDERED }
            assertThat(rendered).hasSize(1)
            val clock = rendered.single().monoNanos

            // The codec-echoed value must never become the recorded render clock.
            assertThat(clock).isNotEqualTo(codecEchoedNanos)

            // The recorded clock is a real receiver monotonic reading.
            assertThat(clock).isAtLeast(before)
            assertThat(clock).isAtMost(after)

            // The PTS is still preserved in its own field, unchanged.
            assertThat(rendered.single().outputPtsUs).isEqualTo(echoedPtsUs)

            codec.failQueueFrom = 0
            decoder.submitAccessUnit(f.copyOfRange(35, 224), session, generation, 3L)
            val inputs = TraceBridge.snapshotForTests().events.filter { it.stage == TraceStage.CODEC_INPUT }
            assertThat(inputs.map { it.reason })
                .containsExactly(TraceReason.NONE, TraceReason.INPUT_STARVED).inOrder()
            assertThat(inputs.map { it.inputPtsUs }).containsExactly(0L, null).inOrder()
        } finally {
            TraceBridge.endSession(session, generation)
        }
    }

    @Test
    fun codecInput_keepsEqualSourcePtsIndividuallyIdentifiable() {
        val session = 25302L
        val generation = TraceBridge.arm(session)
        val targetSurface = surface()
        try {
            var codec = Codec()
            val decoder = H264SurfaceDecoder(
                requestUptimeMillis = { 1_000L },
                createCodecInput = { codec },
                elapsedRealtimeMillis = { 1_000L },
            )
            val f = fixture()
            decoder.setFormat(16, 16, 30)
            decoder.attachSurface(targetSurface)
            decoder.submitAccessUnit(f.copyOfRange(0, 35), session, generation, 1L)
            val sourcePts = 810000L
            decoder.submitAccessUnit(f.copyOfRange(35, 224), session, generation, 2L, sourcePts)
            decoder.submitAccessUnit(f.copyOfRange(224, 233), session, generation, 3L, sourcePts)

            val inputs = TraceBridge.snapshotForTests().events
                .filter { it.stage == TraceStage.CODEC_INPUT }
            assertThat(inputs).hasSize(2)
            assertThat(inputs.map { it.sessionId }).containsExactly(session, session)
            assertThat(inputs.map { it.generation }).containsExactly(generation, generation)
            assertThat(inputs.map { it.pesSequence }).containsExactly(2L, 3L).inOrder()
            assertThat(inputs.map { it.sourcePts90k }).containsExactly(sourcePts, sourcePts)
            assertThat(inputs.map { it.reason })
                .containsExactly(TraceReason.NONE, TraceReason.NONE)
            assertThat(inputs.map { it.inputPtsUs }).containsExactly(0L, 1_000L).inOrder()
            assertThat(inputs.map { it.codecGeneration }).containsExactly(1L, 1L)

            // Rebuild on the same trace epoch: the next IDR reuses codec PTS 0,
            // but its input codecGeneration increments so the reused PTS stays distinct.
            codec = Codec()
            decoder.reset()
            decoder.setFormat(16, 16, 30)
            decoder.attachSurface(targetSurface)
            decoder.submitAccessUnit(f.copyOfRange(0, 35), session, generation, 4L)
            decoder.submitAccessUnit(f.copyOfRange(35, 224), session, generation, 5L, sourcePts)

            val rebuilt = TraceBridge.snapshotForTests().events
                .filter { it.stage == TraceStage.CODEC_INPUT }
            assertThat(rebuilt).hasSize(3)
            assertThat(rebuilt.map { it.pesSequence }).containsExactly(2L, 3L, 5L).inOrder()
            assertThat(rebuilt.map { it.inputPtsUs }).containsExactly(0L, 1_000L, 0L).inOrder()
            assertThat(rebuilt.map { it.codecGeneration }).containsExactly(1L, 1L, 2L).inOrder()
            assertThat(rebuilt[2].sourcePts90k).isEqualTo(sourcePts)
            assertThat(rebuilt[2].reason).isEqualTo(TraceReason.NONE)
        } finally {
            TraceBridge.endSession(session, generation)
            targetSurface.release()
        }
    }
}
