package me.trinitrix.mirax.wfd

import com.google.common.truth.Truth.assertThat
import me.trinitrix.mirax.wfd.trace.TraceBridge
import me.trinitrix.mirax.wfd.trace.TraceReason
import me.trinitrix.mirax.wfd.trace.TraceStage
import org.junit.Test

/** Distinguishes "parameter set unusable" from "bitstream corrupt" in the trace lane. */
class H264DecoderConfigTraceTest {

    private val sps = AvcTestBytes.sps(0)
    private val pps = AvcTestBytes.pps(0, 0)
    private val idr = AvcTestBytes.sliceWithPrefixEpbTail(0)

    private fun picture(nalType: Int = 1): ByteArray =
        if (nalType == 1) AvcTestBytes.wrap(idr) else AvcTestBytes.wrap(AvcTestBytes.slice(0, nalType))

    @Test
    fun missingParameterSet_dropsPictureAsInvalidConfig_notCorruptAu() {
        val session = 26_001L
        val generation = TraceBridge.arm(session)
        try {
            val decoder = H264SurfaceDecoder()
            decoder.setFormat(16, 16, 30)
            decoder.submitAccessUnit(picture(), session, generation, 1L)

            val events = TraceBridge.snapshotForTests().events
            assertThat(events.filter { it.reason == TraceReason.INVALID_CONFIG }.map { it.pesSequence })
                .containsExactly(1L)
            assertThat(events.filter { it.reason == TraceReason.CORRUPT_AU }).isEmpty()
        } finally {
            TraceBridge.endSession(session, generation)
        }
    }

    @Test
    fun oversizedAccessUnit_isStillCorruptAu() {
        val session = 26_002L
        val generation = TraceBridge.arm(session)
        try {
            val decoder = H264SurfaceDecoder()
            decoder.setFormat(16, 16, 30)
            decoder.submitAccessUnit(ByteArray(2_000_001), session, generation, 2L)

            val events = TraceBridge.snapshotForTests().events
            assertThat(events.filter { it.reason == TraceReason.CORRUPT_AU }.map { it.pesSequence })
                .containsExactly(2L)
            assertThat(events.filter { it.reason == TraceReason.INVALID_CONFIG }).isEmpty()
        } finally {
            TraceBridge.endSession(session, generation)
        }
    }

    @Test
    fun standaloneRejectedParameterSet_isTracedWithoutBecomingAFrame() {
        val session = 26_003L
        val generation = TraceBridge.arm(session)
        try {
            val decoder = H264SurfaceDecoder()
            decoder.setFormat(16, 16, 30)
            val corrupt = byteArrayOf(0, 0, 0, 1, 0x67, 0x42, 0x00)
            decoder.submitAccessUnit(corrupt, session, generation, 3L)

            val events = TraceBridge.snapshotForTests().events
            assertThat(events.filter { it.reason == TraceReason.INVALID_CONFIG }.map { it.pesSequence })
                .containsExactly(3L)
            assertThat(events.filter { it.stage == TraceStage.DECODER_QUEUED && it.reason == TraceReason.NONE })
                .isEmpty()
            assertThat(decoder.framesDecoded).isEqualTo(0L)
        } finally {
            TraceBridge.endSession(session, generation)
        }
    }

    @Test
    fun validParameters_stillQueueWithoutInvalidConfig() {
        val session = 26_004L
        val generation = TraceBridge.arm(session)
        try {
            val decoder = H264SurfaceDecoder()
            decoder.setFormat(16, 16, 30)
            decoder.submitAccessUnit(AvcTestBytes.au(sps, pps), session, generation, 4L)
            decoder.submitAccessUnit(picture(5), session, generation, 5L)

            val events = TraceBridge.snapshotForTests().events
            assertThat(events.filter { it.reason == TraceReason.INVALID_CONFIG }).isEmpty()
            assertThat(events.filter { it.stage == TraceStage.DECODER_QUEUED && it.reason == TraceReason.NONE }
                .map { it.pesSequence }).containsExactly(5L)
        } finally {
            TraceBridge.endSession(session, generation)
        }
    }
}
