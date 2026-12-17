package me.trinitrix.mirax.wfd

import com.google.common.truth.Truth.assertThat
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

/** Runs the documented PCM output vectors through the real player and clock handoff. */
class LpcmAudioPlayerPcmOutputTest {
    @Test(timeout = 60_000)
    fun pcmOutputVector80msRejectsOffsetAndTrimsBlock2001ToItsLast960Bytes() {
        val r = runVector(arrival10Ms = 80, arrival20Ms = 80, expectedAcceptedDeltaFrames = 240L)
        try {
            assertThat(r.observedFrames).containsExactly(160L, 480_160L, 960_160L).inOrder()
            assertThat(r.measurementBeforeTake?.offsetNanos).isEqualTo(-20_000_000L)
            assertThat(r.measurementBeforeTake?.driftPpm).isEqualTo(0.0)
            assertThat(r.writes).hasSize(1)
            assertThat(r.writes.single()).isEqualTo(blockPattern(2001, fromFrame = 240, frames = 240))
            assertThat(r.snapshot.acceptedFrames).isEqualTo(2001L * 480L + 240L)
            assertThat(r.clock.snapshot().droppedAudioFrames).isEqualTo(240L)
            assertThat(r.clock.snapshot().filledAudioFrames).isEqualTo(0L)
            assertThat(r.snapshot.clock.estimatedPresentedOrCommittedFrames).isEqualTo(960_160L)
            assertThat(r.snapshot.clock.acceptedNotYetTimestampedFrames).isEqualTo(80L)
            assertThat(r.snapshot.clock.acceptedFramesAtObservation).isEqualTo(960_240L)
            assertThat(r.snapshot.clock.outputFramesPerSecond).isEqualTo(48_000.0)
            assertThat(r.snapshot.clock.timestampNanos).isEqualTo(20_000_000_000L)
            assertThat(r.snapshot.clock.route).isEqualTo("speaker")
            assertThat(r.snapshot.clock.underrunCount).isEqualTo(7)
        } finally {
            r.close()
        }
    }
    @Test(timeout = 60_000)
    fun pcmOutputVector105And115msFills240ZeroFramesThenIntactPcmAndRewarms() {
        val r = runVector(arrival10Ms = 105, arrival20Ms = 115, expectedAcceptedDeltaFrames = 720L)
        try {
            assertThat(r.observedFrames).containsExactly(160L, 480_160L, 960_160L).inOrder()
            assertThat(r.measurementBeforeTake?.offsetNanos).isEqualTo(15_000_000L)
            assertThat(r.measurementBeforeTake?.driftPpm).isEqualTo(1_000.0)
            assertThat(r.writes).hasSize(2)
            assertThat(r.writes[0]).isEqualTo(ByteArray(960))
            assertThat(r.writes[1]).isEqualTo(blockPattern(2001, fromFrame = 0, frames = 480))
            assertThat(r.clock.snapshot().filledAudioFrames).isEqualTo(240L)
            assertThat(r.clock.snapshot().droppedAudioFrames).isEqualTo(0L)
            assertThat(r.snapshot.acceptedFrames).isEqualTo(2001L * 480L + 240L + 480L)

            // Rewarm: the next block carries intact PCM with no repeated zero fill.
            r.submitAndAwaitBlock(2002, expectedDeltaFrames = 480L)
            assertThat(r.writes).hasSize(3)
            assertThat(r.writes[2]).isEqualTo(blockPattern(2002, fromFrame = 0, frames = 480))
            assertThat(r.clock.snapshot().filledAudioFrames).isEqualTo(240L)
        } finally {
            r.close()
        }
    }

    @Test(timeout = 60_000)
    fun pcmOutputVector102msWritesUnchangedPcm() {
        val r = runVector(arrival10Ms = 102, arrival20Ms = 102, expectedAcceptedDeltaFrames = 480L)
        try {
            assertThat(r.measurementBeforeTake?.offsetNanos).isEqualTo(2_000_000L)
            assertThat(r.measurementBeforeTake?.driftPpm).isEqualTo(0.0)
            assertThat(r.writes).hasSize(1)
            assertThat(r.writes.single()).isEqualTo(blockPattern(2001, fromFrame = 0, frames = 480))
            assertThat(r.clock.snapshot().filledAudioFrames).isEqualTo(0L)
            assertThat(r.clock.snapshot().droppedAudioFrames).isEqualTo(0L)
            r.submitAndAwaitBlock(2002, expectedDeltaFrames = 480L)
            assertThat(r.writes).hasSize(2)
            assertThat(r.writes[1]).isEqualTo(blockPattern(2002, fromFrame = 0, frames = 480))
        } finally {
            r.close()
        }
    }

    @Test(timeout = 60_000)
    fun pcmOutputVectorExpiredOrReboundPendingCorrectionWritesIntactPcm() {
        val expired = runVector(
            arrival10Ms = 105, arrival20Ms = 115, expectedAcceptedDeltaFrames = 480L,
            beforeBlock2001 = { it.now.set(20_250_000_001L) },
        )
        try {
            assertThat(expired.writes).hasSize(1)
            assertThat(expired.writes.single()).isEqualTo(blockPattern(2001, fromFrame = 0, frames = 480))
            assertThat(expired.clock.snapshot().filledAudioFrames).isEqualTo(0L)
            assertThat(expired.clock.snapshot().droppedAudioFrames).isEqualTo(0L)
        } finally {
            expired.close()
        }

        val rebound = runVector(
            arrival10Ms = 105, arrival20Ms = 115, expectedAcceptedDeltaFrames = 480L,
            beforeBlock2001 = { it.clock.reset(AudioObservationReason.RESET) },
        )
        try {
            assertThat(rebound.writes).hasSize(1)
            assertThat(rebound.writes.single()).isEqualTo(blockPattern(2001, fromFrame = 0, frames = 480))
            assertThat(rebound.clock.snapshot().filledAudioFrames).isEqualTo(0L)
            assertThat(rebound.clock.snapshot().droppedAudioFrames).isEqualTo(0L)
            assertThat(rebound.clock.snapshot().measurement).isNull()
        } finally {
            rebound.close()
        }
    }
    private fun runVector(
        arrival10Ms: Long,
        arrival20Ms: Long,
        expectedAcceptedDeltaFrames: Long,
        beforeBlock2001: ((Harness) -> Unit)? = null,
    ): Harness {
        val h = Harness(arrival10Ms, arrival20Ms)
        h.start()
        // Feed blocks 0..999 in <=12-block chunks (the queue capacity) so nothing is evicted.
        var next = 0
        while (next < 1000) {
            val count = minOf(12, 1000 - next)
            h.submitChunk(next, count)
            h.awaitAccepted((next + count).toLong() * 480L)
            next += count
        }
        // Block 1000 is split 960+960 by the fake; its first prefix triggers the 10 s observation.
        h.submitChunk(1000, 1)
        h.awaitAccepted(1001L * 480L)
        assertThat(h.clock.snapshot().measurement?.offsetNanos).isEqualTo(arrival10Ms * 1_000_000L - 100_000_000L)
        assertThat(h.clock.snapshot().measurement?.driftPpm).isNull()
        next = 1001
        while (next < 2000) {
            val count = minOf(12, 2000 - next)
            h.submitChunk(next, count)
            h.awaitAccepted((next + count).toLong() * 480L)
            next += count
        }
        // Block 2000's first prefix triggers the 20 s observation and this vector's A/V match.
        h.submitChunk(2000, 1)
        h.awaitAccepted(2001L * 480L)
        h.measurementBeforeTake = h.clock.snapshot().measurement
        beforeBlock2001?.invoke(h) ?: h.now.set(20_000_000_000L + arrival20Ms * 1_000_000L)
        h.recordWrites = true
        h.submitChunk(2001, 1)
        h.awaitAccepted(2001L * 480L + expectedAcceptedDeltaFrames)
        return h
    }

    private fun blockPattern(block: Int, fromFrame: Int = 0, frames: Int = 480): ByteArray =
        ByteArray(frames * 4).also { bytes ->
            val high = (block + 1) shl 10
            for (index in 0 until frames) {
                val word = high or (fromFrame + index)
                val at = index * 4
                bytes[at] = (word ushr 24).toByte()
                bytes[at + 1] = (word ushr 16).toByte()
                bytes[at + 2] = (word ushr 8).toByte()
                bytes[at + 3] = word.toByte()
            }
        }

    private inner class Harness(
        private val arrival10Ms: Long,
        private val arrival20Ms: Long,
    ) {
        val now = AtomicLong(0L)
        val clock = PresentationClock { now.get() }
        val observedFrames = CopyOnWriteArrayList<Long>()
        val writes = CopyOnWriteArrayList<ByteArray>()
        private val started = CountDownLatch(1)
        private val closed = CountDownLatch(1)
        @Volatile var recordWrites = false
        @Volatile var measurementBeforeTake: PresentationClock.Measurement? = null
        private val marker10: PresentationClock.VideoMarker
        private val marker20: PresentationClock.VideoMarker
        private val output: PcmOutput
        val player: LpcmAudioPlayer

        init {
            // Intervening pictures stay at 2 s spacing; only the 10 s and 20 s markers render.
            var m10: PresentationClock.VideoMarker? = null
            var m20: PresentationClock.VideoMarker? = null
            for (index in 0..10) {
                val submitted = requireNotNull(clock.submitVideo(99_300L + index * 180_000L))
                if (index == 5) m10 = submitted
                if (index == 10) m20 = submitted
            }
            marker10 = requireNotNull(m10)
            marker20 = requireNotNull(m20)
            output = object : PcmOutput {
                override fun start(): Boolean {
                    started.countDown()
                    return true
                }

                override fun write(pcm: ByteArray, offset: Int, length: Int): Int {
                    val word = readInt(pcm, offset)
                    if (word == 0) {
                        if (recordWrites) writes.add(pcm.copyOfRange(offset, offset + length))
                        return length
                    }
                    val block = (word ushr 10) - 1
                    if (offset == 0) {
                        when (block) {
                            0 -> now.set(0L)
                            1000 -> now.set(10_000_000_000L)
                            2000 -> now.set(20_000_000_000L)
                        }
                    }
                    if (block == 0 || block == 1000 || block == 2000) {
                        if (offset == 0) return 960
                        return length
                    }
                    if (recordWrites) writes.add(pcm.copyOfRange(offset, offset + length))
                    return length
                }

                override fun observeClock(): PcmClockObservation {
                    val at = now.get()
                    val frame = when (at) {
                        0L -> 160L
                        10_000_000_000L -> 480_160L
                        20_000_000_000L -> 960_160L
                        else -> error("Observation at unexpected time $at")
                    }
                    observedFrames.add(frame)
                    if (at == 10_000_000_000L) {
                        clock.videoRendered(marker10, at + arrival10Ms * 1_000_000L)
                    } else if (at == 20_000_000_000L) {
                        clock.videoRendered(marker20, at + arrival20Ms * 1_000_000L)
                    }
                    return PcmClockObservation.Sample(frame, at, "speaker", underrunCount = 7)
                }

                override fun close() {
                    closed.countDown()
                }
            }
            player = LpcmAudioPlayer(nowNanos = { now.get() }, waitForRetry = {}, createOutput = { output })
        }
        val snapshot: AudioDiagnosticSnapshot
            get() = requireNotNull(player.snapshot())

        fun start() {
            player.start()
            assertThat(started.await(2, TimeUnit.SECONDS)).isTrue()
        }

        fun submitChunk(fromBlock: Int, count: Int) {
            val bytes = ByteArray(count * 1920)
            for (index in 0 until count) {
                val pattern = blockPattern(fromBlock + index)
                System.arraycopy(pattern, 0, bytes, index * 1920, 1920)
            }
            val session = requireNotNull(player.snapshot()).sessionId
            player.submit(
                bytes,
                sourcePts90k = 90_000L + 900L * fromBlock,
                expectedSessionId = session,
                source = "vector-source",
                presentationClock = clock,
            )
        }

        fun awaitAccepted(targetFrames: Long) {
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(15)
            while (true) {
                val current = requireNotNull(player.snapshot())
                val accepted = current.acceptedFrames ?: 0L
                if (accepted == targetFrames) return
                if (accepted > targetFrames) {
                    error("Accepted frames $accepted exceeded target $targetFrames")
                }
                if (System.nanoTime() > deadline) {
                    error("Timed out awaiting accepted=$targetFrames at $accepted writes=${writes.map { it.size }}")
                }
                Thread.sleep(1)
            }
        }

        fun submitAndAwaitBlock(block: Int, expectedDeltaFrames: Long) {
            val before = requireNotNull(player.snapshot()).acceptedFrames ?: 0L
            submitChunk(block, 1)
            awaitAccepted(before + expectedDeltaFrames)
        }

        fun close() {
            player.stop()
            assertThat(closed.await(2, TimeUnit.SECONDS)).isTrue()
        }
    }

    private fun readInt(pcm: ByteArray, offset: Int): Int =
        ((pcm[offset].toInt() and 0xff) shl 24) or
            ((pcm[offset + 1].toInt() and 0xff) shl 16) or
            ((pcm[offset + 2].toInt() and 0xff) shl 8) or
            (pcm[offset + 3].toInt() and 0xff)
}
