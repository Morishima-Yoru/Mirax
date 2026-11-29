package me.trinitrix.mirax.wfd

import com.google.common.truth.Truth.assertThat
import me.trinitrix.mirax.wfd.trace.TraceBridge
import me.trinitrix.mirax.wfd.trace.TraceReason
import me.trinitrix.mirax.wfd.trace.TraceStage
import org.junit.Test

/** JVM regression tests for pending PES identity and decoder drop policy. */
class H264DecoderTraceLaneTest {
    private val idr = byteArrayOf(0, 0, 0, 1, 0x65, 0)
    private val inter = byteArrayOf(0, 0, 0, 1, 0x41, 0)

    @Test
    fun pendingIdentity_survivesIdrClearWithoutParallelQueue() {
        val session = 25001L
        val generation = TraceBridge.arm(session)
        try {
            val decoder = H264SurfaceDecoder()
            decoder.submitAccessUnit(inter, session, generation, 9L)
            decoder.submitAccessUnit(idr, session, generation, 10L)
            decoder.submitAccessUnit(inter, session, generation, 11L)
            decoder.submitAccessUnit(inter, session, generation, 12L)
            assertThat(decoder.pendingFrames).isEqualTo(3)
            decoder.submitAccessUnit(idr, session, generation, 13L)
            assertThat(decoder.pendingFrames).isEqualTo(1)

            val events = TraceBridge.snapshotForTests().events
            val queued = events.filter { it.stage == TraceStage.DECODER_QUEUED && it.reason == TraceReason.NONE }
            assertThat(queued.map { it.pesSequence }).containsExactly(10L, 11L, 12L, 13L).inOrder()
            assertThat(queued.map { it.queueDepth }).containsExactly(1, 2, 3, 1).inOrder()
            val awaiting = events.filter { it.reason == TraceReason.AWAIT_IDR }
            assertThat(awaiting.map { it.pesSequence }).containsExactly(9L)
            val cleared = events.filter { it.reason == TraceReason.IDR_BACKLOG_CLEARED }
            assertThat(cleared.map { it.pesSequence }).containsExactly(10L, 11L, 12L).inOrder()
            assertThat(events.map { it.sessionId }.distinct()).containsExactly(session)
            assertThat(events.map { it.generation }.distinct()).containsExactly(generation)
        } finally {
            TraceBridge.endSession(session, generation)
        }
    }

    @Test
    fun hardBacklog_dropsEachPendingAndIncomingPesWithExactReason() {
        val session = 25002L
        val generation = TraceBridge.arm(session)
        try {
            val decoder = H264SurfaceDecoder()
            decoder.submitAccessUnit(idr, session, generation, 100L)
            for (sequence in 101L..123L) {
                decoder.submitAccessUnit(inter, session, generation, sequence)
            }
            assertThat(decoder.pendingFrames).isEqualTo(24)
            decoder.submitAccessUnit(inter, session, generation, 124L)
            assertThat(decoder.pendingFrames).isEqualTo(0)
            assertThat(decoder.isAwaitingKeyframe).isTrue()

            val events = TraceBridge.snapshotForTests().events
            val dropped = events.filter { it.reason == TraceReason.HARD_BACKLOG_CLEARED }
            assertThat(dropped.map { it.pesSequence }).containsExactlyElementsIn(100L..124L).inOrder()
            assertThat(dropped.all { it.stage == TraceStage.DECODER_QUEUED }).isTrue()
            assertThat(events.filter { it.stage == TraceStage.DECODER_QUEUED && it.reason == TraceReason.NONE })
                .hasSize(24)
        } finally {
            TraceBridge.endSession(session, generation)
        }
    }

    @Test
    fun rearm_filtersStalePendingDropWithoutContaminatingNewSession() {
        val oldSession = 25004L
        val oldGeneration = TraceBridge.arm(oldSession)
        val decoder = H264SurfaceDecoder()
        decoder.submitAccessUnit(idr, oldSession, oldGeneration, 1L)

        val newSession = 25005L
        val newGeneration = TraceBridge.arm(newSession)
        try {
            decoder.submitAccessUnit(idr, newSession, newGeneration, 2L)
            assertThat(decoder.pendingFrames).isEqualTo(1)
            val events = TraceBridge.snapshotForTests().events
            assertThat(events.map { it.pesSequence }).containsExactly(2L)
            assertThat(events.map { it.sessionId }).containsExactly(newSession)
            assertThat(events.map { it.generation }).containsExactly(newGeneration)
        } finally {
            TraceBridge.endSession(newSession, newGeneration)
        }
    }

    @Test
    fun reset_clearsPendingWithIdentityAndLegacyUnknownIsNotRecorded() {
        val session = 25003L
        val generation = TraceBridge.arm(session)
        try {
            val decoder = H264SurfaceDecoder()
            decoder.submitAccessUnit(idr, session, generation, 7L)
            decoder.reset()
            assertThat(decoder.pendingFrames).isEqualTo(0)
            assertThat(TraceBridge.snapshotForTests().events.filter { it.reason == TraceReason.BACKLOG_CLEARED }
                .map { it.pesSequence }).containsExactly(7L)

            decoder.submitAccessUnit(idr)
            assertThat(decoder.pendingFrames).isEqualTo(1)
            assertThat(TraceBridge.snapshotForTests().events.map { it.pesSequence })
                .containsExactly(7L, 7L).inOrder()
        } finally {
            TraceBridge.endSession(session, generation)
        }
    }
}
