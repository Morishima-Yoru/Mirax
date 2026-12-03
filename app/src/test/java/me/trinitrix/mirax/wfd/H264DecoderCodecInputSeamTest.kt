package me.trinitrix.mirax.wfd

import android.graphics.SurfaceTexture
import android.media.MediaCodec
import android.media.MediaFormat
import android.os.Handler
import android.view.Surface
import com.google.common.truth.Truth.assertThat
import com.google.common.truth.Truth.assertWithMessage
import org.junit.Test

/**
 * Validates the behavior-preserving AVC codec input seam and establishes GREEN verification
 * for PLY-013 parameter lifecycle, CSD injection, and version isolation.
 */
class H264DecoderCodecInputSeamTest {

    data class RecordedInput(
        val bytes: ByteArray,
        val ptsUs: Long,
        val flags: Int,
        val traceSessionId: Long,
        val traceGeneration: Long,
        val pesSequence: Long,
        val codecGeneration: Long,
        val order: Int,
    )

    /**
     * @param name reported codec name
     * @param failCodecConfigInput whether to reject CSD before recording accepted input
     */
    class TestAvcCodecInput(
        override val name: String = "test.avc.decoder",
        private val failCodecConfigInput: Boolean = false,
    ) : AvcCodecInput {
        val queued = mutableListOf<RecordedInput>()
        var isConfigured: Boolean = false
        var isStarted: Boolean = false
        var isStopped: Boolean = false
        var isReleased: Boolean = false

        override fun configure(format: MediaFormat, surface: Surface) {
            isConfigured = true
        }

        override fun start() {
            isStarted = true
        }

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
            if (failCodecConfigInput && (flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0) {
                throw IllegalStateException(
                    "Injected CSD input failure session=$traceSessionId generation=$traceGeneration " +
                        "codecGeneration=$codecGeneration",
                )
            }
            queued.add(
                RecordedInput(
                    bytes = bytes.copyOf(),
                    ptsUs = ptsUs,
                    flags = flags,
                    traceSessionId = traceSessionId,
                    traceGeneration = traceGeneration,
                    pesSequence = pesSequence,
                    codecGeneration = codecGeneration,
                    order = queued.size,
                ),
            )
            return true
        }

        override fun dequeueOutputBuffer(info: MediaCodec.BufferInfo, timeoutUs: Long): Int = -1

        override fun releaseOutputBuffer(index: Int, render: Boolean) {}

        override fun setOnFrameRenderedListener(listener: MediaCodec.OnFrameRenderedListener?, handler: Handler?) {}

        override fun stop() {
            isStopped = true
        }

        override fun release() {
            isReleased = true
        }
    }

    private fun createValidSurface(): Surface = object : Surface(SurfaceTexture(0)) {
        override fun isValid(): Boolean = true
    }

    private fun loadFixture(name: String = "baseline_id0_16x16.h264"): ByteArray {
        val stream = javaClass.getResourceAsStream("/avc/$name")
            ?: error("Missing fixture /avc/$name")
        return stream.use { it.readBytes() }
    }

    @Test
    fun seamCharacterization_preservesExistingDropAndQueueBehavior() {
        val testCodec = TestAvcCodecInput()
        val decoder = H264SurfaceDecoder(
            requestUptimeMillis = { 10_000L },
            createCodecInput = { testCodec },
        )
        val fixture = loadFixture("baseline_id0_16x16.h264")
        val spsPpsAu = fixture.copyOfRange(0, 35)
        val idrAu = fixture.copyOfRange(35, 224)
        val pAu = fixture.copyOfRange(224, 233)

        decoder.setFormat(16, 16, 30)
        decoder.attachSurface(createValidSurface())

        // Feed configuration first
        decoder.submitAccessUnit(spsPpsAu, traceSessionId = 1L, traceGeneration = 1L, pesSequence = 1L)

        // 1. Inter P-frame submitted while awaitingKeyframe is dropped without queueing
        decoder.submitAccessUnit(pAu, traceSessionId = 1L, traceGeneration = 1L, pesSequence = 2L)
        assertThat(testCodec.queued).isEmpty()
        assertThat(decoder.pendingFrames).isEqualTo(0)
        assertThat(decoder.isAwaitingKeyframe).isTrue()

        // 2. IDR frame clears awaitingKeyframe and queues CSD + IDR to codec input
        decoder.submitAccessUnit(idrAu, traceSessionId = 1L, traceGeneration = 1L, pesSequence = 3L)
        // Queued contains: [0] = CSD (BUFFER_FLAG_CODEC_CONFIG), [1] = IDR (BUFFER_FLAG_KEY_FRAME)
        assertThat(testCodec.queued).hasSize(2)
        val csdSample = testCodec.queued[0]
        assertThat(csdSample.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG).isNotEqualTo(0)
        val idrSample = testCodec.queued[1]
        assertThat(idrSample.bytes).isEqualTo(idrAu)
        assertThat(idrSample.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME).isNotEqualTo(0)
        assertThat(idrSample.codecGeneration).isEqualTo(1L)
        assertThat(idrSample.pesSequence).isEqualTo(3L)
        assertThat(decoder.isAwaitingKeyframe).isFalse()

        // 3. Reset tears down codec
        decoder.reset()
        assertThat(testCodec.isStopped).isTrue()
        assertThat(testCodec.isReleased).isTrue()
    }

    /** Retired codec must not be reused within the same drain pass after an output failure. */
    @Test
    fun retiredCodecAfterOutputFailure_isNotReusedWithinSamePass() {
        var dequeues = 0
        var outputReleases = 0
        var stops = 0
        var releases = 0
        var failDequeue = false
        val delegate = TestAvcCodecInput()
        val failing = object : AvcCodecInput by delegate {
            override fun dequeueOutputBuffer(info: MediaCodec.BufferInfo, timeoutUs: Long): Int {
                // Drain thread uses blocking timeout; count submit-path dequeues only.
                if (timeoutUs != 0L) {
                    return -1
                }
                dequeues++
                if (failDequeue) {
                    throw IllegalStateException("injected output failure")
                }
                return -1
            }
            override fun releaseOutputBuffer(index: Int, render: Boolean) {
                outputReleases++
            }
            override fun stop() {
                stops++
                delegate.stop()
            }
            override fun release() {
                releases++
                delegate.release()
            }
        }
        val decoder = H264SurfaceDecoder(
            requestUptimeMillis = { 10_000L },
            createCodecInput = { failing },
        )
        val fixture = loadFixture("baseline_id0_16x16.h264")
        val spsPpsAu = fixture.copyOfRange(0, 35)
        val idrAu = fixture.copyOfRange(35, 224)
        val surface = createValidSurface()
        try {
            decoder.setFormat(16, 16, 30)
            decoder.attachSurface(surface)
            decoder.submitAccessUnit(spsPpsAu, traceSessionId = 1L, traceGeneration = 1L, pesSequence = 1L)
            decoder.submitAccessUnit(idrAu, traceSessionId = 1L, traceGeneration = 1L, pesSequence = 2L)
            synchronized(decoder) {
                dequeues = 0
                outputReleases = 0
                stops = 0
                releases = 0
                failDequeue = true
                decoder.submitAccessUnit(idrAu, traceSessionId = 1L, traceGeneration = 1L, pesSequence = 3L)
                assertThat(dequeues).isEqualTo(1)
                assertThat(stops).isEqualTo(1)
                assertThat(releases).isEqualTo(1)
                assertThat(outputReleases).isEqualTo(0)
            }
        } finally {
            decoder.reset()
            surface.release()
        }
    }

    /** One dequeued output is still released exactly once before the codec retires. */
    @Test
    fun singleDequeuedOutput_releasedOnceBeforeRetire() {
        val calls = java.util.Collections.synchronizedList(ArrayList<String>())
        var failDequeue = false
        var returnNext = false
        val delegate = TestAvcCodecInput()
        val failing = object : AvcCodecInput by delegate {
            override fun dequeueOutputBuffer(info: MediaCodec.BufferInfo, timeoutUs: Long): Int {
                // Drain thread uses blocking timeout; submit path uses 0.
                if (timeoutUs != 0L) {
                    return -1
                }
                calls.add("dequeue")
                if (returnNext) {
                    returnNext = false
                    info.set(0, 4, 0L, 0)
                    return 7
                }
                if (failDequeue) {
                    throw IllegalStateException("injected output failure")
                }
                return -1
            }
            override fun releaseOutputBuffer(index: Int, render: Boolean) {
                calls.add("release:$index:$render")
                assertThat(index).isEqualTo(7)
                assertThat(render).isFalse()
            }
            override fun stop() {
                calls.add("stop")
                delegate.stop()
            }
            override fun release() {
                calls.add("release")
                delegate.release()
            }
        }
        val decoder = H264SurfaceDecoder(
            requestUptimeMillis = { 10_000L },
            createCodecInput = { failing },
        )
        val fixture = loadFixture("baseline_id0_16x16.h264")
        val spsPpsAu = fixture.copyOfRange(0, 35)
        val idrAu = fixture.copyOfRange(35, 224)
        val surface = createValidSurface()
        try {
            decoder.setFormat(16, 16, 30)
            decoder.attachSurface(surface)
            decoder.submitAccessUnit(spsPpsAu, traceSessionId = 1L, traceGeneration = 1L, pesSequence = 1L)
            decoder.submitAccessUnit(idrAu, traceSessionId = 1L, traceGeneration = 1L, pesSequence = 2L)
            synchronized(decoder) {
                calls.clear()
                returnNext = true
                failDequeue = true
                decoder.submitAccessUnit(idrAu, traceSessionId = 1L, traceGeneration = 1L, pesSequence = 3L)
                assertThat(calls).containsExactly("dequeue", "dequeue", "release:7:false", "stop", "release").inOrder()
            }
        } finally {
            decoder.reset()
            surface.release()
        }
    }

    /** Malformed or mixed VCL still collects the trailing config, then rejects before binding. */
    @Test
    fun singleWalkVclHeader_rejectedAuThenValidIdr_bindsSameCsdAndPicture() {
        val corruptSlice = byteArrayOf(0, 0, 0, 1, 0x41.toByte())
        val vectors = listOf(
            // Malformed first VCL: trailing SPS/PPS must still be stored, AU rejected.
            AvcTestBytes.au(
                corruptSlice,
                AvcTestBytes.sps(0),
                AvcTestBytes.pps(0, 0),
            ),
            // Two independently valid VCL headers with different PPS ids: mixed ids.
            AvcTestBytes.au(
                AvcTestBytes.slice(0, 5),
                AvcTestBytes.slice(7, 5),
                AvcTestBytes.sps(0),
                AvcTestBytes.pps(0, 0),
            ),
        )
        val fixture = loadFixture("baseline_id0_16x16.h264")
        val idrAu = fixture.copyOfRange(35, 224)
        val expectedCsd = AvcTestBytes.au(AvcTestBytes.sps(0), AvcTestBytes.pps(0, 0))
        for ((index, rejectedAu) in vectors.withIndex()) {
            val testCodec = TestAvcCodecInput()
            val decoder = H264SurfaceDecoder(
                requestUptimeMillis = { 10_000L },
                createCodecInput = { testCodec },
            )
            decoder.setFormat(16, 16, 30)
            decoder.attachSurface(createValidSurface())

            decoder.submitAccessUnit(rejectedAu, traceSessionId = 1L, traceGeneration = 1L, pesSequence = 10L + index)
            assertThat(testCodec.queued).isEmpty()

            // Dependent valid IDR binds the trailing config: exact CSD, then picture.
            decoder.submitAccessUnit(idrAu, traceSessionId = 1L, traceGeneration = 1L, pesSequence = 20L + index)
            assertThat(testCodec.queued).hasSize(2)
            assertThat(testCodec.queued[0].bytes).isEqualTo(expectedCsd)
            assertThat(testCodec.queued[0].flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG).isNotEqualTo(0)
            assertThat(testCodec.queued[1].bytes).isEqualTo(idrAu)
            assertThat(testCodec.queued[1].flags and MediaCodec.BUFFER_FLAG_KEY_FRAME).isNotEqualTo(0)
        }
    }

    @Test
    fun r1_separateConfigAndIdr_deliversCodecConfigBeforeIdr() {
        val testCodec = TestAvcCodecInput()
        val decoder = H264SurfaceDecoder(
            requestUptimeMillis = { 10_000L },
            createCodecInput = { testCodec },
        )
        val fixture = loadFixture("baseline_id0_16x16.h264")
        val spsPpsAu = fixture.copyOfRange(0, 35)
        val idrAu = fixture.copyOfRange(35, 224)

        decoder.setFormat(16, 16, 30)
        decoder.attachSurface(createValidSurface())

        // Source delivers SPS/PPS in separate access unit, then delivers IDR
        decoder.submitAccessUnit(spsPpsAu, traceSessionId = 101L, traceGeneration = 1L, pesSequence = 1L)
        decoder.submitAccessUnit(idrAu, traceSessionId = 101L, traceGeneration = 1L, pesSequence = 2L)

        // CONTRACT ASSERTION:
        // A consolidated CSD buffer ([SPS + PPS]) with BUFFER_FLAG_CODEC_CONFIG must be delivered
        // to the codec before the IDR frame, under the same generation.
        val csdSample = testCodec.queued.firstOrNull {
            (it.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0
        }
        assertWithMessage("Consolidated CSD buffer must be queued before IDR")
            .that(csdSample)
            .isNotNull()
        assertThat(csdSample!!.bytes).isEqualTo(spsPpsAu)
        assertThat(csdSample.codecGeneration).isEqualTo(1L)
        assertThat(csdSample.ptsUs).isEqualTo(0L)

        val idrIndex = testCodec.queued.indexOfFirst { it.bytes.contentEquals(idrAu) }
        val csdIndex = testCodec.queued.indexOf(csdSample)
        assertThat(csdIndex).isLessThan(idrIndex)
        assertThat(testCodec.queued[idrIndex].pesSequence).isEqualTo(2L)
    }

    /** Requires a failed separated CSD input to retain its IDR without escaping public submit. */
    @Test
    fun separatedCsdInputFailure_isContained() {
        val testCodec = TestAvcCodecInput(failCodecConfigInput = true)
        val decoder = H264SurfaceDecoder(
            requestUptimeMillis = { 10_000L },
            createCodecInput = { testCodec },
        )
        val fixture = loadFixture("baseline_id0_16x16.h264")
        val spsPpsAu = fixture.copyOfRange(0, 35)
        val idrAu = fixture.copyOfRange(35, 224)
        val surface = createValidSurface()
        try {
            decoder.setFormat(16, 16, 30)
            decoder.attachSurface(surface)
            decoder.submitAccessUnit(spsPpsAu, traceSessionId = 13013L, traceGeneration = 1L, pesSequence = 1L)
            decoder.submitAccessUnit(idrAu, traceSessionId = 13013L, traceGeneration = 1L, pesSequence = 2L)

            assertThat(testCodec.queued).isEmpty()
            assertThat(decoder.pendingFrames).isEqualTo(1)
            assertThat(decoder.isAwaitingKeyframe).isTrue()
            assertThat(testCodec.isStopped).isTrue()
            assertThat(testCodec.isReleased).isTrue()
        } finally {
            try {
                decoder.reset()
                println(
                    "CSD_FAILURE_CLEANUP stopped=${testCodec.isStopped} released=${testCodec.isReleased} " +
                        "pending=${decoder.pendingFrames}",
                )
            } finally {
                surface.release()
            }
        }
    }

    /** Retains the IDR through consecutive CSD failures and retries it on surface reattachment. */
    @Test
    fun repeatedSeparatedCsdInputFailure_surfaceRetryDeliversPendingIdr() {
        val failingCodecs = List(2) { TestAvcCodecInput(failCodecConfigInput = true) }
        val recoveredCodec = TestAvcCodecInput()
        var codecCreations = 0
        val decoder = H264SurfaceDecoder(
            requestUptimeMillis = { 10_000L },
            createCodecInput = { failingCodecs.getOrNull(codecCreations++) ?: recoveredCodec },
        )
        val fixture = loadFixture("baseline_id0_16x16.h264")
        val spsPpsAu = fixture.copyOfRange(0, 35)
        val idrAu = fixture.copyOfRange(35, 224)
        val surface = createValidSurface()
        try {
            decoder.setFormat(16, 16, 30)
            decoder.attachSurface(surface)
            decoder.submitAccessUnit(spsPpsAu, traceSessionId = 13014L, traceGeneration = 1L, pesSequence = 1L)
            decoder.submitAccessUnit(idrAu, traceSessionId = 13014L, traceGeneration = 1L, pesSequence = 2L)
            failingCodecs.forEachIndexed { index, codec ->
                assertThat(codec.queued).isEmpty()
                assertThat(codec.isStopped).isTrue()
                assertThat(codec.isReleased).isTrue()
                assertThat(decoder.pendingFrames).isEqualTo(1)
                assertThat(decoder.isAwaitingKeyframe).isTrue()
                assertThat(codecCreations).isEqualTo(index + 1)
                decoder.attachSurface(surface)
            }

            assertThat(codecCreations).isEqualTo(3)
            assertThat(recoveredCodec.queued).hasSize(2)
            val csd = recoveredCodec.queued[0]
            val idr = recoveredCodec.queued[1]
            assertThat(csd.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG).isNotEqualTo(0)
            assertThat(csd.bytes).isEqualTo(spsPpsAu)
            assertThat(idr.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG).isEqualTo(0)
            assertThat(idr.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME).isNotEqualTo(0)
            assertThat(idr.bytes).isEqualTo(idrAu)
            assertThat(idr.pesSequence).isEqualTo(2L)
            recoveredCodec.queued.forEach { sample ->
                assertThat(sample.traceSessionId).isEqualTo(13014L)
                assertThat(sample.traceGeneration).isEqualTo(1L)
                assertThat(sample.codecGeneration).isEqualTo(3L)
            }
            assertThat(decoder.pendingFrames).isEqualTo(0)
            assertThat(decoder.isAwaitingKeyframe).isFalse()
            println(
                "CSD_RECOVERY failedAttempts=${failingCodecs.size} order=CSD,IDR " +
                    "csdBytes=${csd.bytes.size} idrBytes=${idr.bytes.size} " +
                    "session=${idr.traceSessionId} generation=${idr.traceGeneration} " +
                    "codecGeneration=${idr.codecGeneration} pes=${idr.pesSequence} pending=${decoder.pendingFrames}",
            )
        } finally {
            try {
                decoder.reset()
            } finally {
                surface.release()
            }
        }
    }

    @Test
    fun r2_codecReconstructionDuringActiveSession_reinjectsCodecConfig() {
        val testCodec = TestAvcCodecInput()
        val decoder = H264SurfaceDecoder(
            requestUptimeMillis = { 10_000L },
            createCodecInput = { testCodec },
        )
        val fixture = loadFixture("baseline_id0_16x16.h264")
        val spsPpsAu = fixture.copyOfRange(0, 35)
        val idrAu = fixture.copyOfRange(35, 224)
        val fullKeyframe = fixture.copyOfRange(0, 224) // SPS + PPS + IDR

        decoder.setFormat(16, 16, 30)
        decoder.attachSurface(createValidSurface())

        // Initial setup with full keyframe under generation 1
        decoder.submitAccessUnit(fullKeyframe, traceSessionId = 201L, traceGeneration = 1L, pesSequence = 1L)
        assertThat(testCodec.queued).isNotEmpty()

        // Codec reconstruction during active connection: format change creates generation 2
        decoder.setFormat(16, 16, 60)
        val newSurface = createValidSurface()
        decoder.attachSurface(newSurface)

        // Source delivers an IDR frame relying on the previously negotiated SPS/PPS
        decoder.submitAccessUnit(idrAu, traceSessionId = 201L, traceGeneration = 1L, pesSequence = 2L)

        // CONTRACT ASSERTION:
        // Following codec reconstruction (generation 2), the decoder must re-inject the consolidated CSD
        // with BUFFER_FLAG_CODEC_CONFIG before the incoming IDR frame is submitted.
        val gen2Samples = testCodec.queued.filter { it.codecGeneration == 2L }
        val gen2Csd = gen2Samples.firstOrNull {
            (it.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0
        }
        assertWithMessage("Consolidated CSD must be re-injected after codec reconstruction (gen 2)")
            .that(gen2Csd)
            .isNotNull()
        assertThat(gen2Csd!!.bytes).isEqualTo(spsPpsAu)

        val gen2IdrIndex = gen2Samples.indexOfFirst { it.bytes.contentEquals(idrAu) }
        val gen2CsdIndex = gen2Samples.indexOf(gen2Csd)
        assertThat(gen2CsdIndex).isLessThan(gen2IdrIndex)
    }

    @Test
    fun sameAu_inlinedSpsPpsAndIdr_doesNotInjectExtraCsdBuffer() {
        val testCodec = TestAvcCodecInput()
        val decoder = H264SurfaceDecoder(
            requestUptimeMillis = { 10_000L },
            createCodecInput = { testCodec },
        )
        val fixture = loadFixture("baseline_id0_16x16.h264")
        val fullKeyframe = fixture.copyOfRange(0, 224) // contains inlined SPS + PPS + IDR

        decoder.setFormat(16, 16, 30)
        decoder.attachSurface(createValidSurface())

        decoder.submitAccessUnit(fullKeyframe, traceSessionId = 301L, traceGeneration = 1L, pesSequence = 1L)

        // Inlined config should NOT cause an extra CSD buffer before the picture
        assertThat(testCodec.queued).hasSize(1)
        assertThat(testCodec.queued[0].flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG).isEqualTo(0)
        assertThat(testCodec.queued[0].bytes).isEqualTo(fullKeyframe)
    }

    @Test
    fun ppsBeforeSps_resolvesWhenSpsArrives() {
        val testCodec = TestAvcCodecInput()
        val decoder = H264SurfaceDecoder(
            requestUptimeMillis = { 10_000L },
            createCodecInput = { testCodec },
        )
        val fixtureId1 = loadFixture("baseline_id1_16x16.h264")
        // NAL #0 SPS id1 (26B: 0..25)
        // NAL #1 PPS id1 (9B: 26..34)
        // NAL #2 IDR referencing pps id1 (35..223)
        val sps1 = fixtureId1.copyOfRange(0, 26)
        val pps1 = fixtureId1.copyOfRange(26, 35)
        val idr1 = fixtureId1.copyOfRange(35, 224)

        decoder.setFormat(16, 16, 30)
        decoder.attachSurface(createValidSurface())

        // 1. PPS id1 arrives FIRST (pending validation)
        decoder.submitAccessUnit(pps1)
        // 2. SPS id1 arrives SECOND (triggers resolution of pending PPS id1)
        decoder.submitAccessUnit(sps1)

        // 3. IDR referencing pps id1 arrives
        decoder.submitAccessUnit(idr1, traceSessionId = 401L, traceGeneration = 1L, pesSequence = 1L)

        // Must deliver CSD with [SPS1 + PPS1] followed by IDR1
        assertThat(testCodec.queued).hasSize(2)
        val csd = testCodec.queued[0]
        assertThat(csd.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG).isNotEqualTo(0)
        assertThat(testCodec.queued[1].bytes).isEqualTo(idr1)
    }

    @Test
    fun sameIdSpsUpdate_withoutPpsResend_bindsLatestSps() {
        val testCodec = TestAvcCodecInput()
        val decoder = H264SurfaceDecoder(
            requestUptimeMillis = { 10_000L },
            createCodecInput = { testCodec },
        )
        val baseFixture = loadFixture("baseline_id0_16x16.h264")
        val highFixture = loadFixture("high_id0_32x16.h264")

        val baseSps = baseFixture.copyOfRange(0, 26) // SPS id0
        val basePps = baseFixture.copyOfRange(26, 35) // PPS id0
        val highSps = highFixture.copyOfRange(0, 27) // SPS id0 (updated high profile)
        val highIdr = highFixture.copyOfRange(37, 397) // IDR referencing PPS id0

        decoder.setFormat(32, 16, 30)
        decoder.attachSurface(createValidSurface())

        // Initial config
        decoder.submitAccessUnit(baseSps)
        decoder.submitAccessUnit(basePps)

        // SPS id0 is updated in-place without resending PPS id0
        decoder.submitAccessUnit(highSps)

        // Picture arrives referencing PPS id0
        decoder.submitAccessUnit(highIdr, traceSessionId = 501L, traceGeneration = 1L, pesSequence = 1L)

        assertThat(testCodec.queued).hasSize(2)
        val csd = testCodec.queued[0]
        assertThat(csd.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG).isNotEqualTo(0)
        // CSD must contain the updated highSps, not the old baseSps!
        assertThat(csd.bytes.asList()).containsAtLeast(highSps[4], highSps[5], highSps[6])
    }

    @Test
    fun tombstoneIsolation_rejectsCorruptedParamUpdate_recoversOnValidResend() {
        val testCodec = TestAvcCodecInput()
        var keyframeRequests = 0
        val decoder = H264SurfaceDecoder(
            requestUptimeMillis = { 10_000L },
            createCodecInput = { testCodec },
        )
        decoder.onNeedKeyframe = { keyframeRequests++ }
        val fixture = loadFixture("baseline_id0_16x16.h264")
        val spsPpsAu = fixture.copyOfRange(0, 35)
        val idrAu = fixture.copyOfRange(35, 224)

        decoder.setFormat(16, 16, 30)
        decoder.attachSurface(createValidSurface())

        // 1. Send valid config
        decoder.submitAccessUnit(spsPpsAu)

        // 2. Send corrupted SPS id0 (truncated EPB 00 00 03 at end)
        val corruptedSps = byteArrayOf(0, 0, 0, 1, 0x67, 0x42, 0, 0, 0x03)
        decoder.submitAccessUnit(corruptedSps)

        // 3. Picture referencing tombstoned SPS id0 must be dropped and request keyframe
        decoder.submitAccessUnit(idrAu)
        assertThat(testCodec.queued).isEmpty()
        assertThat(keyframeRequests).isGreaterThan(0)

        // 4. Valid SPS id0 resent: clears tombstone and restores decoding
        decoder.submitAccessUnit(spsPpsAu)
        decoder.submitAccessUnit(idrAu)
        assertThat(testCodec.queued).hasSize(2)
    }

    @Test
    fun trueReset_clearsParameters_doesNotCarryOverToNewSession() {
        val testCodec = TestAvcCodecInput()
        val decoder = H264SurfaceDecoder(
            requestUptimeMillis = { 10_000L },
            createCodecInput = { testCodec },
        )
        val fixture = loadFixture("baseline_id0_16x16.h264")
        val spsPpsAu = fixture.copyOfRange(0, 35)
        val idrAu = fixture.copyOfRange(35, 224)

        decoder.setFormat(16, 16, 30)
        decoder.attachSurface(createValidSurface())

        // Session 1: configure and verify decode
        decoder.submitAccessUnit(spsPpsAu)
        decoder.submitAccessUnit(idrAu)
        assertThat(testCodec.queued).hasSize(2)

        // True session reset: clears everything
        decoder.reset()
        testCodec.queued.clear()

        // Session 2: attempt to decode IDR without providing SPS/PPS
        decoder.setFormat(16, 16, 30)
        decoder.attachSurface(createValidSurface())
        decoder.submitAccessUnit(idrAu)

        // Must NOT use old session 1 parameters; IDR must be dropped
        assertThat(testCodec.queued).isEmpty()
    }

    @Test
    fun activeDrain_skipsSurfaceValidityProbe() {
        val testCodec = TestAvcCodecInput()
        val decoder = H264SurfaceDecoder(
            requestUptimeMillis = { 10_000L },
            createCodecInput = { testCodec },
        )
        val fixture = loadFixture("baseline_id0_16x16.h264")
        val spsPpsAu = fixture.copyOfRange(0, 35)
        val idrAu = fixture.copyOfRange(35, 224)
        var probes = 0
        val surface = object : Surface(SurfaceTexture(0)) {
            override fun isValid(): Boolean {
                probes++
                return true
            }
        }
        try {
            decoder.setFormat(16, 16, 30)
            decoder.attachSurface(surface)
            decoder.submitAccessUnit(spsPpsAu, traceSessionId = 1L, traceGeneration = 1L, pesSequence = 1L)
            decoder.submitAccessUnit(idrAu, traceSessionId = 1L, traceGeneration = 1L, pesSequence = 2L)
            assertThat(testCodec.isStarted).isTrue()
            synchronized(decoder) {
                probes = 0
                decoder.setFormat(16, 16, 30)
                assertThat(probes).isEqualTo(0)
                assertThat(testCodec.isStarted).isTrue()
                assertThat(decoder.pendingFrames).isEqualTo(0)
            }
        } finally {
            decoder.reset()
            surface.release()
        }
    }

    /** A reused output batch releases only the current burst in dequeue order. */
    @Test
    fun reusedOutputBatch_releasesOnlyCurrentBurstIndices() {
        val withoutCsd = nextInputPtsAfterBurst(withTrailingCsd = false)
        assertThat(withoutCsd).isEqualTo(2_000L)
        assertThat(nextInputPtsAfterBurst(withTrailingCsd = true)).isEqualTo(withoutCsd)
    }

    /**
     * Exercises both bursts on a fresh decoder.
     *
     * @param withTrailingCsd Whether the first burst ends with a configuration buffer.
     * @return Codec input PTS for the picture submitted after the first burst.
     */
    private fun nextInputPtsAfterBurst(withTrailingCsd: Boolean): Long {
        val releases = mutableListOf<String>()
        val scripted = ArrayDeque<Pair<Int, Int>>()
        val delegate = TestAvcCodecInput()
        val codec = object : AvcCodecInput by delegate {
            override fun dequeueOutputBuffer(info: MediaCodec.BufferInfo, timeoutUs: Long): Int {
                // Drain thread uses blocking timeout; script serves submit path only.
                if (timeoutUs != 0L) {
                    return -1
                }
                val next = scripted.removeFirstOrNull() ?: return -1
                // BufferInfo.set is a no-op under unitTests.returnDefaultValues; assign fields directly.
                info.offset = 0
                info.size = 4
                info.presentationTimeUs = 0L
                info.flags = next.second
                return next.first
            }

            override fun releaseOutputBuffer(index: Int, render: Boolean) {
                releases.add("$index:$render")
            }
        }
        val decoder = H264SurfaceDecoder(
            requestUptimeMillis = { 10_000L },
            createCodecInput = { codec },
        )
        val fixture = loadFixture("baseline_id0_16x16.h264")
        val spsPpsAu = fixture.copyOfRange(0, 35)
        val idrAu = fixture.copyOfRange(35, 224)
        val surface = createValidSurface()
        val counters = PlaybackCounters()
        try {
            decoder.setFormat(16, 16, 30, counters)
            decoder.attachSurface(surface)
            decoder.submitAccessUnit(spsPpsAu, 1L, 1L, 1L, null, counters)
            decoder.submitAccessUnit(idrAu, 1L, 1L, 2L, null, counters)
            return synchronized(decoder) {
                scripted.addAll(listOf(11 to 0, 12 to 0))
                if (withTrailingCsd) scripted.addLast(13 to MediaCodec.BUFFER_FLAG_CODEC_CONFIG)
                scripted.addLast(-1 to 0)
                decoder.submitAccessUnit(idrAu, 1L, 1L, 3L, null, counters)
                val expectedReleases = listOf("11:false", "12:true") + if (withTrailingCsd) listOf("13:false") else emptyList()
                assertThat(releases).containsExactlyElementsIn(expectedReleases).inOrder()
                assertThat(decoder.framesDecoded).isEqualTo(2L)
                assertThat(counters.burstSuppressed.get()).isEqualTo(1L)

                releases.clear()
                scripted.addAll(listOf(21 to 0, -1 to 0))
                decoder.submitAccessUnit(idrAu, 1L, 1L, 4L, null, counters)
                assertThat(releases).containsExactly("21:true")
                assertThat(decoder.framesDecoded).isEqualTo(3L)
                assertThat(counters.burstSuppressed.get()).isEqualTo(1L)
                delegate.queued.single { it.pesSequence == 4L }.ptsUs
            }
        } finally {
            decoder.reset()
            surface.release()
        }
    }
}
