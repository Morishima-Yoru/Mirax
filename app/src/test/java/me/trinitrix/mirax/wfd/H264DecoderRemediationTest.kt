package me.trinitrix.mirax.wfd

import android.graphics.SurfaceTexture
import android.media.MediaCodec
import android.media.MediaFormat
import android.os.Handler
import android.view.Surface
import com.google.common.truth.Truth.assertThat
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.Test

/**
 * Decoder-level counterexamples for the PLY-013 initial review: stall clears
 * must release pins, an input ring that can never fit a sample must not be
 * retried forever, and generation/config-only paths must stay exact.
 */
class H264DecoderRemediationTest {

    private class RecordingCodec : AvcCodecInput {
        override val name: String = "test.avc.decoder"
        val queued = mutableListOf<Pair<ByteArray, Int>>()
        var failQueueFrom: Int = Int.MAX_VALUE
        var reportedCapacity: Int = -1
        var oneOutputLeft = 0
        /** Released by the first worker blocking no-output dequeue while installed. */
        @Volatile
        var firstNoOutputPass: CountDownLatch? = null
        /** Released when the worker accepts the blocked CSD plus its dependent IDR. */
        @Volatile
        var retryAccepted: CountDownLatch? = null

        override fun configure(format: MediaFormat, surface: Surface) {}
        override fun start() {}
        override fun setOutputSurface(surface: Surface) {}

        override var lastInputCapacityBytes: Int = -1
            private set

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
                lastInputCapacityBytes = reportedCapacity
                return false
            }
            lastInputCapacityBytes = -1
            queued.add(bytes.copyOf() to flags)
            val done = retryAccepted
            if (done != null && Thread.currentThread().name == "mirax-h264-out" &&
                queued.size == 2
            ) {
                done.countDown()
            }
            return true
        }

        override fun dequeueOutputBuffer(info: MediaCodec.BufferInfo, timeoutUs: Long): Int {
            if (Thread.currentThread().name == "mirax-h264-out") {
                val firstPass = firstNoOutputPass
                if (firstPass != null || retryAccepted != null) {
                    if (timeoutUs == 10_000L) firstPass?.countDown()
                    // Synthetic outputs are forbidden here; observed worker reports no output.
                    return -1
                }
            }
            if (timeoutUs != 0L) return -1
            if (oneOutputLeft <= 0) return -1
            oneOutputLeft--
            info.set(0, 4, 0L, 0)
            return 0
        }

        override fun releaseOutputBuffer(index: Int, render: Boolean) {}
        override fun setOnFrameRenderedListener(listener: MediaCodec.OnFrameRenderedListener?, handler: Handler?) {}
        override fun stop() {}
        override fun release() {}
    }

    private fun surface(): Surface = object : Surface(SurfaceTexture(0)) {
        override fun isValid(): Boolean = true
    }

    private fun newDecoder(codec: RecordingCodec, clock: java.util.function.LongSupplier): H264SurfaceDecoder =
        H264SurfaceDecoder(
            requestUptimeMillis = { 10_000L },
            createCodecInput = { codec },
            elapsedRealtimeMillis = clock,
        )

    /** N1: the hard-stall clear must unpin every discarded picture. */
    @Test
    fun hardStallClear_releasesPins_andKeepsParameterStoreBounded() {
        val codec = RecordingCodec()
        var clock = 1_000L
        val decoder = newDecoder(codec) { clock }

        decoder.setFormat(16, 16, 30)
        decoder.attachSurface(surface())

        val idr = AvcTestBytes.au(
            AvcTestBytes.sps(0),
            AvcTestBytes.pps(0, 0),
            AvcTestBytes.slice(0, 5),
        )
        decoder.submitAccessUnit(idr)
        assertThat(decoder.parameterStoreVersions).isEqualTo(2)

        // Let exactly one output through so the idle clock measures from a real frame.
        codec.oneOutputLeft = 1
        clock += 10L
        decoder.submitAccessUnit(AvcTestBytes.au(AvcTestBytes.slice(0, 5)))
        assertThat(decoder.framesDecoded).isEqualTo(1L)

        // Five more in-flight pictures with no new output: the MTK wedge signature.
        for (i in 0 until 5) {
            decoder.submitAccessUnit(AvcTestBytes.au(AvcTestBytes.slice(0, 5)))
        }

        // A newer SPS retires v1 while it is still pinned by the queued pictures.
        decoder.submitAccessUnit(AvcTestBytes.au(AvcTestBytes.sps(0, widthMbs = 2, heightMbs = 2)))
        assertThat(decoder.parameterStoreVersions).isEqualTo(3)

        // One picture the wedged ring cannot take; it binds the current pair.
        codec.failQueueFrom = codec.queued.size
        decoder.submitAccessUnit(AvcTestBytes.au(AvcTestBytes.slice(0, 5)))
        assertThat(decoder.pendingFrames).isEqualTo(1)

        // Retiring that pair now makes the queued picture's pin observable.
        decoder.submitAccessUnit(AvcTestBytes.au(AvcTestBytes.sps(0, widthMbs = 3, heightMbs = 3)))
        assertThat(decoder.parameterStoreVersions).isEqualTo(4)

        clock += 4_000L
        decoder.maybeNudgeStalledPipeline()

        assertThat(decoder.pendingFrames).isEqualTo(0)
        assertThat(decoder.isAwaitingKeyframe).isTrue()
        // The discarded picture released its pin: only genuinely in-flight versions remain.
        assertThat(decoder.parameterStoreVersions).isEqualTo(3)

        // The store is not exhausted: a fresh SPS still binds a picture.
        decoder.submitAccessUnit(AvcTestBytes.au(AvcTestBytes.sps(0, widthMbs = 4, heightMbs = 4)))
        clock += 10L
        decoder.submitAccessUnit(
            AvcTestBytes.au(AvcTestBytes.sps(0, widthMbs = 4, heightMbs = 4), AvcTestBytes.slice(0, 5)),
        )
        assertThat(decoder.pendingFrames).isEqualTo(1)
    }

    /** N8: a ring that can never fit the sample must drop it, not retry forever. */
    @Test
    fun undersizedInputRing_dropsUnitInsteadOfLooping() {
        val codec = RecordingCodec()
        val decoder = newDecoder(codec) { 1_000L }
        decoder.setFormat(16, 16, 30)
        decoder.attachSurface(surface())

        decoder.submitAccessUnit(AvcTestBytes.au(AvcTestBytes.sps(0), AvcTestBytes.pps(0, 0)))
        codec.reportedCapacity = 8
        codec.failQueueFrom = 0
        decoder.submitAccessUnit(
            AvcTestBytes.au(AvcTestBytes.sps(0), AvcTestBytes.pps(0, 0), AvcTestBytes.slice(0, 5)),
        )

        assertThat(decoder.pendingFrames).isEqualTo(0)
        assertThat(decoder.isAwaitingKeyframe).isTrue()
    }

    /** Enter recovery when separated CSD cannot fit, retaining the dependent IDR. */
    @Test
    fun undersizedSeparatedCsdInputRing_entersRecoveryWithPendingIdr() {
        val codec = RecordingCodec()
        val decoder = newDecoder(codec) { 1_000L }
        try {
            decoder.setFormat(16, 16, 30)
            decoder.attachSurface(surface())
            decoder.submitAccessUnit(AvcTestBytes.au(AvcTestBytes.sps(0), AvcTestBytes.pps(0, 0)))
            codec.reportedCapacity = 8
            codec.failQueueFrom = 0
            decoder.submitAccessUnit(AvcTestBytes.au(AvcTestBytes.slice(0, 5)))
            assertThat(codec.lastInputCapacityBytes).isEqualTo(8)
            assertThat(decoder.pendingFrames).isEqualTo(1)
            assertThat(decoder.isAwaitingKeyframe).isTrue()
        } finally {
            decoder.reset()
        }
    }

    /** Retry separated CSD and the original IDR without replacing the codec. */
    @Test
    fun separatedCsdBackpressure_retriesOriginalIdrOnSameCodec() {
        val codec = RecordingCodec().apply { failQueueFrom = 0 }
        var codecCreations = 0
        val decoder = H264SurfaceDecoder(
            requestUptimeMillis = { 10_000L },
            createCodecInput = {
                codecCreations++
                codec
            },
            elapsedRealtimeMillis = java.util.function.LongSupplier { 1_000L },
        )
        val targetSurface = surface()
        val idr = AvcTestBytes.au(AvcTestBytes.slice(0, 5))
        try {
            decoder.setFormat(16, 16, 30)
            decoder.attachSurface(targetSurface)
            decoder.submitAccessUnit(AvcTestBytes.au(AvcTestBytes.sps(0), AvcTestBytes.pps(0, 0)))
            // Install worker observation before the blocked IDR so no worker pass is missed.
            val firstNoOutputPass = CountDownLatch(1)
            val retryAccepted = CountDownLatch(1)
            codec.firstNoOutputPass = firstNoOutputPass
            codec.retryAccepted = retryAccepted
            decoder.submitAccessUnit(idr)
            assertThat(codec.lastInputCapacityBytes).isEqualTo(-1)
            assertThat(firstNoOutputPass.await(5, TimeUnit.SECONDS)).isTrue()
            assertThat(codec.queued).isEmpty()
            assertThat(decoder.pendingFrames).isEqualTo(1)

            // The worker reads capacity under the decoder monitor, so open it there too.
            synchronized(decoder) { codec.failQueueFrom = Int.MAX_VALUE }
            assertThat(retryAccepted.await(5, TimeUnit.SECONDS)).isTrue()

            // The latch fires inside queueInput; re-enter the decoder monitor so the
            // worker's locked pending removal happens before this final state read.
            val finalStats = synchronized(decoder) { decoder.getDebugStats() }
            assertThat(codecCreations).isEqualTo(1)
            assertThat(codec.queued.map { it.second })
                .containsExactly(MediaCodec.BUFFER_FLAG_CODEC_CONFIG, MediaCodec.BUFFER_FLAG_KEY_FRAME)
                .inOrder()
            assertThat(codec.queued[1].first).isEqualTo(idr)
            assertThat(finalStats.pendingFrames).isEqualTo(0)
            assertThat(finalStats.framesDecoded).isEqualTo(0L)
            assertThat(codec.lastInputCapacityBytes).isEqualTo(-1)
        } finally {
            codec.firstNoOutputPass = null
            codec.retryAccepted = null
            decoder.reset()
            targetSurface.release()
        }
    }

    /** N11: generation 2 with an inlined config must not inject a second CSD buffer. */
    @Test
    fun gen2InlinedConfig_doesNotQueueExtraCsd() {
        val codec = RecordingCodec()
        val decoder = newDecoder(codec) { 1_000L }
        val fixture = javaClass.getResourceAsStream("/avc/baseline_id0_16x16.h264")!!.use { it.readBytes() }
        val fullKeyframe = fixture.copyOfRange(0, 224)

        decoder.setFormat(16, 16, 30)
        decoder.attachSurface(surface())
        decoder.submitAccessUnit(fullKeyframe)
        decoder.setFormat(16, 16, 60)
        decoder.attachSurface(surface())
        val before = codec.queued.size
        decoder.submitAccessUnit(fullKeyframe)

        val added = codec.queued.drop(before)
        assertThat(added).hasSize(1)
        assertThat(added[0].second and MediaCodec.BUFFER_FLAG_CODEC_CONFIG).isEqualTo(0)
    }

    /** N11: a config-only AU must not count a frame, move PTS, or ask for a keyframe. */
    @Test
    fun configOnlyAu_doesNotAdvanceFramesPtsOrKeyframeRequests() {
        val codec = RecordingCodec()
        var keyframeRequests = 0
        val decoder = newDecoder(codec) { 1_000L }
        decoder.onNeedKeyframe = { keyframeRequests++ }
        decoder.setFormat(16, 16, 30)
        decoder.attachSurface(surface())
        // Surface attach itself legitimately asks for an IDR; measure only the delta.
        val requestsAfterAttach = keyframeRequests

        val spsPps = AvcTestBytes.au(AvcTestBytes.sps(0), AvcTestBytes.pps(0, 0))
        decoder.submitAccessUnit(spsPps)
        assertThat(codec.queued).isEmpty()
        assertThat(decoder.framesDecoded).isEqualTo(0L)
        assertThat(keyframeRequests).isEqualTo(requestsAfterAttach)

        decoder.submitAccessUnit(AvcTestBytes.au(AvcTestBytes.slice(0, 5)))
        assertThat(keyframeRequests).isEqualTo(requestsAfterAttach)
        // A separated config cannot be inlined, so CSD comes first at PTS 0 and the
        // picture follows; neither is a frame yet because nothing was dequeued.
        assertThat(codec.queued).hasSize(2)
        assertThat(codec.queued[0].second and MediaCodec.BUFFER_FLAG_CODEC_CONFIG)
            .isNotEqualTo(0)
        assertThat(decoder.framesDecoded).isEqualTo(0L)
    }

    /** N11: several slices of the same PPS in one AU are one picture. */
    @Test
    fun multiSliceSamePps_isOneAccessUnit() {
        val codec = RecordingCodec()
        val decoder = newDecoder(codec) { 1_000L }
        decoder.setFormat(16, 16, 30)
        decoder.attachSurface(surface())

        val au = AvcTestBytes.au(
            AvcTestBytes.sps(0),
            AvcTestBytes.pps(0, 0),
            AvcTestBytes.slice(0, 5),
            AvcTestBytes.slice(0, 5),
            AvcTestBytes.slice(0, 5),
        )
        decoder.submitAccessUnit(au)
        assertThat(codec.queued).hasSize(1)
        assertThat(codec.queued[0].first).isEqualTo(au)
    }

    /**
     * Successive equal-ms latency samples carry distinct sample IDs.
     *
     * GREEN: ID 0 until the first real sample, strictly advancing per computed
     * sample including equal ms, stable across repeated snapshots, 0 again after
     * reset, and never reused by the next session's first sample.
     */
    @Test
    fun successiveEqualMsLatencySamples_requireSampleIdToDistinguish() {
        val codec = RecordingCodec()
        var clock = 1_000L
        val decoder = newDecoder(codec) { clock }
        decoder.setFormat(16, 16, 30)
        decoder.attachSurface(surface())

        val idr = AvcTestBytes.au(
            AvcTestBytes.sps(0),
            AvcTestBytes.pps(0, 0),
            AvcTestBytes.slice(0, 5),
        )
        decoder.submitAccessUnit(idr)
        decoder.submitAccessUnit(AvcTestBytes.au(AvcTestBytes.slice(0, 1)))
        decoder.submitAccessUnit(AvcTestBytes.au(AvcTestBytes.slice(0, 1)))
        assertThat(decoder.getDebugStats().submitToFrameSampleId).isEqualTo(0L)

        clock = 1_010L
        codec.oneOutputLeft = 1
        decoder.submitAccessUnit(AvcTestBytes.au(AvcTestBytes.slice(0, 1)))
        val first = decoder.getDebugStats()
        assertThat(first.submitToFrameMs).isEqualTo(10L)
        assertThat(first.framesDecoded).isEqualTo(1L)
        assertThat(first.submitToFrameSampleId).isGreaterThan(0L)
        assertThat(decoder.getDebugStats().submitToFrameSampleId)
            .isEqualTo(first.submitToFrameSampleId)

        codec.oneOutputLeft = 1
        decoder.submitAccessUnit(AvcTestBytes.au(AvcTestBytes.slice(0, 1)))
        val second = decoder.getDebugStats()
        assertThat(second.submitToFrameMs).isEqualTo(10L)
        assertThat(second.framesDecoded).isEqualTo(2L)
        assertThat(second.submitToFrameSampleId).isGreaterThan(first.submitToFrameSampleId)

        decoder.reset()
        decoder.setFormat(16, 16, 30)
        decoder.attachSurface(surface())
        assertThat(decoder.getDebugStats().submitToFrameSampleId).isEqualTo(0L)

        decoder.submitAccessUnit(idr)
        clock = 1_020L
        codec.oneOutputLeft = 1
        decoder.submitAccessUnit(AvcTestBytes.au(AvcTestBytes.slice(0, 1)))
        val resumed = decoder.getDebugStats()
        assertThat(resumed.submitToFrameSampleId).isGreaterThan(0L)
        assertThat(resumed.submitToFrameSampleId).isNotEqualTo(first.submitToFrameSampleId)
        assertThat(resumed.submitToFrameSampleId).isNotEqualTo(second.submitToFrameSampleId)
    }

    /** A 120-entry submit clock overflows by dropping only the oldest timestamp. */
    @Test
    fun submitTimeFifoOverflow_keepsNewest120InOrder() {
        val codec = RecordingCodec()
        var clock = 1_000L
        val decoder = newDecoder(codec, java.util.function.LongSupplier { clock })
        decoder.setFormat(16, 16, 30)
        decoder.attachSurface(surface())

        decoder.submitAccessUnit(
            AvcTestBytes.au(
                AvcTestBytes.sps(0),
                AvcTestBytes.pps(0, 0),
                AvcTestBytes.slice(0, 5),
            ),
        )
        repeat(119) {
            clock += 1L
            decoder.submitAccessUnit(AvcTestBytes.au(AvcTestBytes.slice(0, 1)))
        }
        clock = 1_120L
        codec.oneOutputLeft = 1
        decoder.submitAccessUnit(AvcTestBytes.au(AvcTestBytes.slice(0, 1)))
        assertThat(codec.queued).hasSize(121)
        assertThat(decoder.getDebugStats().submitToFrameMs).isEqualTo(119L)

        codec.oneOutputLeft = 1
        decoder.submitAccessUnit(AvcTestBytes.au(AvcTestBytes.slice(0, 1)))
        assertThat(decoder.getDebugStats().submitToFrameMs).isEqualTo(118L)
    }
}
