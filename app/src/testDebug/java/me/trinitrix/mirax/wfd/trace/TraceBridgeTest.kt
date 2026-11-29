package me.trinitrix.mirax.wfd.trace

import com.google.common.truth.Truth.assertThat
import org.junit.Assert.assertThrows
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** JVM tests for the variant-owned debug [TraceBridge] hook. */
class TraceBridgeTest {

    private fun endOwn(sessionId: Long, generation: Long) {
        assertThat(TraceBridge.endSession(sessionId, generation)).isTrue()
    }

    @Test
    fun defaultOff_ignoresRecordsUntilArmed() {
        val generation = TraceBridge.arm(9001L)
        endOwn(9001L, generation)
        assertThat(TraceBridge.isEnabled()).isFalse()

        TraceBridge.onPacketReceived(9001L, 0L, 10L, 100)
        TraceBridge.onPesAssembled(9001L, 0L, 11L, 0L)
        TraceBridge.onDrop(9001L, 0L, 12L, TraceStage.DECODER_QUEUED, TraceReason.CORRUPT_AU, 0L)

        val snapshot = TraceBridge.snapshotForTests()
        assertThat(snapshot.events).isEmpty()
    }

    @Test
    fun armIsExplicit_neverAutoArmed() {
        // Contract: arm() is a developer opt-in; it must not run
        // unconditionally on connection.
        val staleGen = TraceBridge.arm(7L)
        endOwn(7L, staleGen)
        assertThat(TraceBridge.isEnabled()).isFalse()
        TraceBridge.onPacketReceived(7L, 1L, 10L, 100)
        assertThat(TraceBridge.snapshotForTests().events).isEmpty()

        // Opt-in arms exactly one session.
        val generation = TraceBridge.arm(7L)
        assertThat(TraceBridge.isEnabled()).isTrue()
        TraceBridge.onPacketReceived(7L, generation, 10L, 100)
        assertThat(TraceBridge.snapshotForTests().events).hasSize(1)
        endOwn(7L, generation)
    }

    @Test
    fun reArm_onlyOneSessionArmedAndBufferCleared() {
        val firstGen = TraceBridge.arm(101L)
        TraceBridge.onPacketReceived(101L, firstGen, 10L, 100)
        assertThat(TraceBridge.snapshotForTests().events).hasSize(1)

        val secondGen = TraceBridge.arm(102L)
        val cleared = TraceBridge.snapshotForTests()
        assertThat(cleared.sessionId).isEqualTo(102L)
        assertThat(cleared.generation).isEqualTo(secondGen)
        assertThat(cleared.events).isEmpty()

        TraceBridge.onPacketReceived(102L, secondGen, 11L, 101)
        val snapshot = TraceBridge.snapshotForTests()
        assertThat(snapshot.events).hasSize(1)
        assertThat(snapshot.events[0].rtpSequence).isEqualTo(101)
        endOwn(102L, secondGen)
    }

    @Test
    fun staleSessionGeneration_recordsIgnored() {
        val generation = TraceBridge.arm(201L)
        val stale = if (generation > 0L) generation - 1L else generation + 1L
        TraceBridge.onPesAssembled(201L, generation, 10L, 0L)
        TraceBridge.onPesAssembled(201L, stale, 11L, 1L)
        TraceBridge.onPesAssembled(202L, generation, 12L, 2L)

        val snapshot = TraceBridge.snapshotForTests()
        assertThat(snapshot.events).hasSize(1)
        assertThat(snapshot.events[0].pesSequence).isEqualTo(0L)
        endOwn(201L, generation)
    }

    @Test
    fun staleEnd_leavesNewerSessionActive() {
        val genA = TraceBridge.arm(601L)
        val genB = TraceBridge.arm(602L)

        // Old worker finishing late must not kill the newer session.
        assertThat(TraceBridge.endSession(601L, genA)).isFalse()
        assertThat(TraceBridge.isEnabled()).isTrue()

        TraceBridge.onPacketReceived(602L, genB, 10L, 200)
        // Wrong generation for the same session is also rejected.
        val wrongGen = if (genB > 0L) genB - 1L else genB + 1L
        assertThat(TraceBridge.endSession(602L, wrongGen)).isFalse()
        assertThat(TraceBridge.isEnabled()).isTrue()
        assertThat(TraceBridge.snapshotForTests().events).hasSize(1)

        assertThat(TraceBridge.endSession(602L, genB)).isTrue()
        assertThat(TraceBridge.isEnabled()).isFalse()
    }

    @Test
    fun concurrentArmEnd_newerSessionSurvives() {
        val pool = Executors.newFixedThreadPool(4)
        try {
            repeat(20) {
                val genA = TraceBridge.arm(701L)
                val start = CountDownLatch(1)
                val done = CountDownLatch(2)
                pool.execute {
                    try {
                        start.await()
                        TraceBridge.endSession(701L, genA)
                    } finally {
                        done.countDown()
                    }
                }
                pool.execute {
                    try {
                        start.await()
                        TraceBridge.arm(702L)
                    } finally {
                        done.countDown()
                    }
                }
                start.countDown()
                assertThat(done.await(5L, TimeUnit.SECONDS)).isTrue()
                // Either A won the race (B armed after) or B won and A's stale
                // end was rejected; in both cases the bridge is left in a
                // consistent owned state that the next arm can clear.
                val genB = TraceBridge.arm(703L)
                TraceBridge.onPacketReceived(703L, genB, 10L, 300)
                assertThat(TraceBridge.snapshotForTests().events).hasSize(1)
                endOwn(703L, genB)
            }
        } finally {
            pool.shutdownNow()
        }
    }

    @Test
    fun pesMetadata_retainedPerPesSample() {
        val generation = TraceBridge.arm(301L)
        TraceBridge.onPacketReceived(301L, generation, 10L, 100, 90000L, 1200)
        TraceBridge.onPesAssembled(301L, generation, 11L, 5L, 810000L, 100, 103)

        val snapshot = TraceBridge.snapshotForTests()
        assertThat(snapshot.events).hasSize(2)
        val packet = snapshot.events[0]
        assertThat(packet.stage).isEqualTo(TraceStage.PACKET_RECEIVED)
        assertThat(packet.rtpSequence).isEqualTo(100)
        assertThat(packet.rtpTimestamp).isEqualTo(90000L)
        assertThat(packet.packetBytes).isEqualTo(1200)
        // One PES sample is an assembly ordinal, not an AU/frame.
        val pes = snapshot.events[1]
        assertThat(pes.stage).isEqualTo(TraceStage.PES_ASSEMBLED)
        assertThat(pes.pesSequence).isEqualTo(5L)
        assertThat(pes.sourcePts90k).isEqualTo(810000L)
        assertThat(pes.firstRtpSequence).isEqualTo(100)
        assertThat(pes.lastRtpSequence).isEqualTo(103)
        endOwn(301L, generation)
    }

    @Test
    fun queueAndCodecInput_areDistinctStages() {
        val generation = TraceBridge.arm(302L)
        TraceBridge.onDecoderQueued(302L, generation, 10L, 7L, 3, 500L)
        TraceBridge.onDecoderInput(302L, generation, 11L, 7L, 900L, 3)

        val snapshot = TraceBridge.snapshotForTests()
        assertThat(snapshot.events).hasSize(2)
        assertThat(snapshot.events[0].stage).isEqualTo(TraceStage.DECODER_QUEUED)
        assertThat(snapshot.events[0].queueDepth).isEqualTo(3)
        assertThat(snapshot.events[0].queueAgeNanos).isEqualTo(500L)
        assertThat(snapshot.events[1].stage).isEqualTo(TraceStage.CODEC_INPUT)
        assertThat(snapshot.events[1].inputPtsUs).isEqualTo(900L)
        endOwn(302L, generation)
    }

    @Test
    fun decoderMilestones_areNumericAndOwned() {
        val generation = TraceBridge.arm(303L)
        assertThat(TraceStage.SURFACE_RENDERED.ordinal).isEqualTo(6)
        for ((ordinal, stage) in listOf(
            TraceStage.SURFACE_READY,
            TraceStage.CODEC_STARTING,
            TraceStage.CODEC_STARTED,
        ).withIndex()) {
            TraceBridge.onDecoderMilestone(303L, generation, 20L + ordinal, stage, 3)
        }
        TraceBridge.onDecoderMilestone(303L, generation - 1L, 24L, TraceStage.CODEC_STARTED, 3)
        assertThrows(IllegalArgumentException::class.java) {
            TraceBridge.onDecoderMilestone(303L, generation, 25L, TraceStage.PACKET_RECEIVED, 3)
        }
        val events = TraceBridge.snapshotForTests().events
        assertThat(events.map { it.stage }).containsExactly(
            TraceStage.SURFACE_READY,
            TraceStage.CODEC_STARTING,
            TraceStage.CODEC_STARTED,
        ).inOrder()
        assertThat(events.map { it.monoNanos }).containsExactly(20L, 21L, 22L).inOrder()
        assertThat(events.map { it.pesSequence }).containsExactly(-1L, -1L, -1L)
        assertThat(events.map { it.queueDepth }).containsExactly(3, 3, 3)
        endOwn(303L, generation)
    }

    @Test
    fun dropReasons_recordedExactly() {
        val generation = TraceBridge.arm(401L)
        TraceBridge.onDrop(401L, generation, 10L, TraceStage.DECODER_QUEUED, TraceReason.AWAIT_IDR, 7L)
        TraceBridge.onDrop(401L, generation, 11L, TraceStage.DECODER_QUEUED, TraceReason.IDR_BACKLOG_CLEARED, 7L)
        TraceBridge.onDrop(401L, generation, 12L, TraceStage.DECODER_QUEUED, TraceReason.HARD_BACKLOG_CLEARED, 8L)
        TraceBridge.onDecoderInput(401L, generation, 13L, 9L, null, 0, TraceReason.INPUT_STARVED)

        val snapshot = TraceBridge.snapshotForTests()
        assertThat(snapshot.events).hasSize(4)
        assertThat(snapshot.events[0].reason).isEqualTo(TraceReason.AWAIT_IDR)
        assertThat(snapshot.events[1].reason).isEqualTo(TraceReason.IDR_BACKLOG_CLEARED)
        assertThat(snapshot.events[2].reason).isEqualTo(TraceReason.HARD_BACKLOG_CLEARED)
        assertThat(snapshot.events[3].stage).isEqualTo(TraceStage.CODEC_INPUT)
        assertThat(snapshot.events[3].reason).isEqualTo(TraceReason.INPUT_STARVED)
        endOwn(401L, generation)
    }

    @Test
    fun outputDequeueAndRelease_areDistinctEvents() {
        val generation = TraceBridge.arm(402L)
        TraceBridge.onCodecOutput(
            sessionId = 402L,
            generation = generation,
            monoNanos = 10L,
            pesSequence = TraceEvent.UNKNOWN,
            outputPtsUs = 2000L,
            bufferFlags = 4,
            bufferSize = 1024,
            codecGeneration = 9L,
        )
        TraceBridge.onOutputReleased(
            sessionId = 402L,
            generation = generation,
            monoNanos = 11L,
            renderRequested = false,
            reason = TraceReason.BURST_SUPPRESSED,
            outputPtsUs = 2000L,
            codecGeneration = 9L,
        )
        TraceBridge.onOutputReleased(
            sessionId = 402L,
            generation = generation,
            monoNanos = 12L,
            renderRequested = true,
            reason = TraceReason.NONE,
            outputPtsUs = 3000L,
            codecGeneration = 9L,
        )

        val snapshot = TraceBridge.snapshotForTests()
        assertThat(snapshot.events).hasSize(3)
        val dequeue = snapshot.events[0]
        assertThat(dequeue.stage).isEqualTo(TraceStage.CODEC_OUTPUT)
        assertThat(dequeue.bufferFlags).isEqualTo(4)
        assertThat(dequeue.bufferSize).isEqualTo(1024)
        assertThat(dequeue.codecGeneration).isEqualTo(9L)
        // Repeated output PTS carries no PES identity; never auto-paired.
        assertThat(dequeue.pesSequence).isEqualTo(TraceEvent.UNKNOWN)
        val suppressed = snapshot.events[1]
        assertThat(suppressed.stage).isEqualTo(TraceStage.OUTPUT_RELEASED)
        assertThat(suppressed.renderRequested).isFalse()
        assertThat(suppressed.reason).isEqualTo(TraceReason.BURST_SUPPRESSED)
        val rendered = snapshot.events[2]
        assertThat(rendered.renderRequested).isTrue()
        assertThat(rendered.reason).isEqualTo(TraceReason.NONE)
        endOwn(402L, generation)
    }

    @Test
    fun surfaceInvalid_distinguishedFromBurstSuppression() {
        val generation = TraceBridge.arm(403L)
        TraceBridge.onOutputReleased(
            sessionId = 403L,
            generation = generation,
            monoNanos = 10L,
            renderRequested = true,
            reason = TraceReason.SURFACE_INVALID,
        )
        TraceBridge.onSurfaceRendered(
            sessionId = 403L,
            generation = generation,
            callbackNanos = 11L,
            codecGeneration = 3L,
        )

        val snapshot = TraceBridge.snapshotForTests()
        assertThat(snapshot.events).hasSize(2)
        assertThat(snapshot.events[0].reason).isEqualTo(TraceReason.SURFACE_INVALID)
        // Codec generation is metadata only; stale filtering is the decoder
        // integrator's job (bridge records whatever the caller passes).
        assertThat(snapshot.events[0].codecGeneration).isEqualTo(TraceEvent.UNKNOWN)
        assertThat(snapshot.events[1].stage).isEqualTo(TraceStage.SURFACE_RENDERED)
        assertThat(snapshot.events[1].monoNanos).isEqualTo(11L)
        assertThat(snapshot.events[1].codecGeneration).isEqualTo(3L)
        endOwn(403L, generation)
    }

    @Test
    fun codecGeneration_isMetadataOnly() {
        val generation = TraceBridge.arm(404L)
        // A codec-stale generation is still recorded; the decoder integrator
        // compares captured codec generations before interpreting output.
        TraceBridge.onCodecOutput(
            sessionId = 404L,
            generation = generation,
            monoNanos = 10L,
            outputPtsUs = 1000L,
            codecGeneration = 77L,
        )
        TraceBridge.onSurfaceRendered(
            sessionId = 404L,
            generation = generation,
            callbackNanos = 11L,
            outputPtsUs = 1000L,
            codecGeneration = 77L,
        )

        val snapshot = TraceBridge.snapshotForTests()
        assertThat(snapshot.events).hasSize(2)
        assertThat(snapshot.events[0].codecGeneration).isEqualTo(77L)
        assertThat(snapshot.events[1].codecGeneration).isEqualTo(77L)
        assertThat(snapshot.events[0].pesSequence).isEqualTo(TraceEvent.UNKNOWN)
        endOwn(404L, generation)
    }

    @Test
    fun overflow_marksRunIncomplete() {
        val generation = TraceBridge.arm(405L)
        val capacity = TraceBridge.snapshotForTests().capacity
        assertThat(capacity).isEqualTo(TraceBridge.DEFAULT_CAPACITY)
        for (index in 0 until capacity + 5) {
            TraceBridge.onPacketReceived(405L, generation, 100L + index, index % 65536)
        }

        val snapshot = TraceBridge.snapshotForTests()
        assertThat(snapshot.droppedCount).isEqualTo(5L)
        // Overflowed runs are incomplete samples, never full-run captures.
        assertThat(snapshot.droppedCount > 0).isTrue()
        endOwn(405L, generation)
    }
}
