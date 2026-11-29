package me.trinitrix.mirax.wfd.trace

import com.google.common.truth.Truth.assertThat
import org.junit.Assert.assertThrows
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** JVM tests for the debug-only receiver trace contract. */
class ReceiverTraceRecorderTest {

    private fun event(
        sessionId: Long = 7L,
        generation: Long = 1L,
        monoNanos: Long = 100L,
        pesSequence: Long = 0L,
        outputPtsUs: Long? = null,
    ): TraceEvent = TraceEvent(
        sessionId = sessionId,
        generation = generation,
        stage = TraceStage.PACKET_RECEIVED,
        reason = TraceReason.NONE,
        monoNanos = monoNanos,
        pesSequence = pesSequence,
        outputPtsUs = outputPtsUs,
    )

    @Test
    fun capacityOne_overwriteCountsLossAndKeepsNewest() {
        val recorder = ReceiverTraceRecorder.create(1)
        recorder.enable(7L)
        recorder.record(event(monoNanos = 1L, pesSequence = 0L))
        recorder.record(event(monoNanos = 2L, pesSequence = 1L))

        val snapshot = recorder.snapshot()
        assertThat(snapshot.events).hasSize(1)
        assertThat(snapshot.events[0].pesSequence).isEqualTo(1L)
        assertThat(snapshot.droppedCount).isEqualTo(1L)
        assertThat(recorder.droppedCount()).isEqualTo(1L)
    }

    @Test
    fun ringBuffer_overwriteKeepsOldestFirstOrder() {
        val recorder = ReceiverTraceRecorder.create(3)
        recorder.enable(7L)
        for (pes in 0L..4L) {
            recorder.record(event(monoNanos = 100L + pes, pesSequence = pes))
        }

        val snapshot = recorder.snapshot()
        assertThat(snapshot.events.map { it.pesSequence }).containsExactly(2L, 3L, 4L).inOrder()
        assertThat(snapshot.droppedCount).isEqualTo(2L)
        assertThat(snapshot.capacity).isEqualTo(3)
    }

    @Test
    fun resetSession_clearsBufferAndBumpsGeneration() {
        val recorder = ReceiverTraceRecorder.create(4)
        recorder.enable(7L)
        recorder.record(event(generation = 1L, pesSequence = 0L))
        recorder.resetSession()

        val cleared = recorder.snapshot()
        assertThat(cleared.events).isEmpty()
        assertThat(cleared.droppedCount).isEqualTo(0L)
        assertThat(cleared.generation).isEqualTo(2L)

        // Stale generation is ignored.
        recorder.record(event(generation = 1L, pesSequence = 9L))
        recorder.record(event(generation = 2L, pesSequence = 1L))
        val snapshot = recorder.snapshot()
        assertThat(snapshot.events).hasSize(1)
        assertThat(snapshot.events[0].pesSequence).isEqualTo(1L)
    }

    @Test
    fun negativeMonoNanos_acceptedAsArbitraryNanoTimeOrigin() {
        val recorder = ReceiverTraceRecorder.create(4)
        recorder.enable(7L)
        recorder.record(event(monoNanos = -5L, pesSequence = 0L))
        recorder.record(event(monoNanos = Long.MIN_VALUE, pesSequence = 1L))

        val snapshot = recorder.snapshot()
        assertThat(snapshot.events).hasSize(2)
        // Replay keeps insertion order with deltas only, never absolute origin.
        val replayed = snapshot.events.map { it.monoNanos }
        assertThat(replayed).containsExactly(-5L, Long.MIN_VALUE).inOrder()
    }

    @Test
    fun snapshot_isImmutableAndKeepsRepeatedPts() {
        val recorder = ReceiverTraceRecorder.create(4)
        recorder.enable(7L)
        recorder.record(event(monoNanos = 1L, pesSequence = 0L, outputPtsUs = 1000L))
        recorder.record(event(monoNanos = 2L, pesSequence = 1L, outputPtsUs = 1000L))
        val first = recorder.snapshot()

        // Repeated output PTS values are retained, never deduplicated.
        assertThat(first.events).hasSize(2)
        assertThat(first.events[0].outputPtsUs).isEqualTo(1000L)
        assertThat(first.events[1].outputPtsUs).isEqualTo(1000L)

        recorder.record(event(monoNanos = 3L, pesSequence = 2L, outputPtsUs = 2000L))
        assertThat(first.events).hasSize(2)
        assertThat(recorder.snapshot().events).hasSize(3)
    }

    @Test
    fun snapshot_mutationThroughCastIsRejected() {
        val recorder = ReceiverTraceRecorder.create(4)
        recorder.enable(7L)
        recorder.record(event(monoNanos = 1L, pesSequence = 0L))
        val snapshot = recorder.snapshot()

        assertThrows(UnsupportedOperationException::class.java) {
            @Suppress("UNCHECKED_CAST")
            (snapshot.events as java.util.List<TraceEvent>).add(event(pesSequence = 1L))
        }
        // Rejected mutation leaves the snapshot unaffected.
        assertThat(snapshot.events).hasSize(1)
        assertThat(snapshot.events[0].pesSequence).isEqualTo(0L)
    }

    @Test
    fun disabled_recorderIgnoresRecords() {
        val recorder = ReceiverTraceRecorder.create(4)
        recorder.record(event())

        recorder.enable(7L)
        recorder.disable()
        recorder.record(event())
        recorder.resetSession()

        assertThat(recorder.isEnabled()).isFalse()
        val snapshot = recorder.snapshot()
        assertThat(snapshot.events).isEmpty()
        assertThat(snapshot.droppedCount).isEqualTo(0L)
    }

    @Test
    fun invalidInputs_rejectedOrIgnored() {
        assertThrows(IllegalArgumentException::class.java) {
            ReceiverTraceRecorder.create(0)
        }
        assertThrows(IllegalArgumentException::class.java) {
            ReceiverTraceRecorder.create(ReceiverTraceRecorder.MAX_CAPACITY + 1)
        }
        val recorder = ReceiverTraceRecorder.create(4)
        assertThrows(IllegalArgumentException::class.java) {
            recorder.enable(-1L)
        }

        recorder.enable(7L)
        // Negative monoNanos is valid: nanoTime origin is arbitrary, may be negative.
        recorder.record(event(monoNanos = -1L, pesSequence = 0L))
        recorder.record(event(pesSequence = -2L))
        recorder.record(event().copy(rtpSequence = 65536))
        recorder.record(event().copy(rtpSequence = -2))
        recorder.record(event().copy(outputPtsUs = -1L))
        recorder.record(event().copy(queueDepth = -1))
        recorder.record(event().copy(sessionId = -1L))
        recorder.record(event(sessionId = 8L))
        assertThat(recorder.snapshot().events).hasSize(1)
        assertThat(recorder.snapshot().events[0].monoNanos).isEqualTo(-1L)
        assertThat(recorder.snapshot().droppedCount).isEqualTo(0L)
    }

    @Test
    fun enable_returnsAssignedGenerationAtomically() {
        val recorder = ReceiverTraceRecorder.create(4)
        val first = recorder.enable(7L)
        val second = recorder.enable(8L)
        assertThat(second).isEqualTo(first + 1L)
        assertThat(recorder.snapshot().generation).isEqualTo(second)
    }

    @Test
    fun disableIfOwned_rejectsStaleSession() {
        val recorder = ReceiverTraceRecorder.create(4)
        val genA = recorder.enable(601L)
        val genB = recorder.enable(602L)

        // Stale A end must not kill B; wrong generation rejected too.
        assertThat(recorder.disableIfOwned(601L, genA)).isFalse()
        val wrongGen = if (genB > 0L) genB - 1L else genB + 1L
        assertThat(recorder.disableIfOwned(602L, wrongGen)).isFalse()
        assertThat(recorder.isEnabled()).isTrue()
        recorder.record(
            event(sessionId = 602L, generation = genB, monoNanos = 10L, pesSequence = 0L),
        )
        assertThat(recorder.snapshot().events).hasSize(1)

        assertThat(recorder.disableIfOwned(602L, genB)).isTrue()
        assertThat(recorder.isEnabled()).isFalse()
        assertThat(recorder.disableIfOwned(602L, genB)).isFalse()
    }

    @Test
    fun concurrentRecorders_raceFreeRetainedEventsAndReset() {
        val capacity = 64
        val recorder = ReceiverTraceRecorder.create(capacity)
        recorder.enable(7L)
        val generation = recorder.snapshot().generation
        val writers = 4
        val perWriter = 50
        val pool = Executors.newFixedThreadPool(writers)
        try {
            val start = CountDownLatch(1)
            val done = CountDownLatch(writers)
            repeat(writers) { writer ->
                pool.execute {
                    try {
                        start.await()
                        for (index in 0 until perWriter) {
                            recorder.record(
                                event(
                                    generation = generation,
                                    monoNanos = writer.toLong() * 1_000L + index,
                                    pesSequence = writer.toLong() * 1_000L + index,
                                ),
                            )
                        }
                    } finally {
                        done.countDown()
                    }
                }
            }
            start.countDown()
            assertThat(done.await(30L, TimeUnit.SECONDS)).isTrue()
        } finally {
            pool.shutdown()
        }

        val total = writers * perWriter
        val snapshot = recorder.snapshot()
        // Ring keeps newest `capacity` of `total`; loss is counted exactly.
        assertThat(snapshot.events).hasSize(capacity)
        assertThat(snapshot.droppedCount).isEqualTo((total - capacity).toLong())
        assertThat(snapshot.events.map { it.generation }.toSet()).containsExactly(generation)
        assertThat(snapshot.events.map { it.pesSequence }.toSet()).hasSize(capacity)

        recorder.resetSession()
        val cleared = recorder.snapshot()
        assertThat(cleared.events).isEmpty()
        assertThat(cleared.droppedCount).isEqualTo(0L)
        assertThat(cleared.generation).isEqualTo(generation + 1L)
    }
}
