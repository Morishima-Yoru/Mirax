package me.trinitrix.mirax.wfd

import com.google.common.truth.Truth.assertThat
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/** Exercises the real owner, queue and clock path using gated native ports only. */
class AudioDiagnosticsTest {
    @Test
    fun queuedAgeIsNotInflightDurationOrCapacity() {
        val h = Harness(ByteArray(1920))
        try {
            h.now.set(10_000_000)
            h.player.submit(ByteArray(1920))
            h.now.set(50_000_000)
            val snapshot = h.snapshot()
            assertThat(snapshot.queuedBlocks).isEqualTo(1)
            assertThat(snapshot.queuedContentNanos).isEqualTo(10_000_000)
            assertThat(snapshot.oldestQueuedAgeNanos).isEqualTo(40_000_000)
            assertThat(snapshot.inFlightBytes).isEqualTo(1920)
            assertThat(snapshot.acceptedFrames).isEqualTo(0)
            h.advance(50_000_000, 1920, enqueue = false)
            assertThat(h.snapshot().queuedBlocks).isEqualTo(0)
            assertThat(h.snapshot().oldestQueuedAgeNanos).isNull()
            assertThat(h.snapshot().inFlightBytes).isEqualTo(1920)
        } finally {
            h.close()
        }
    }

    @Test
    fun overflowAndNegativeClockOriginsHaveNoPhantomOldestBlock() {
        val h = Harness(ByteArray(1920), initialNanos = -1_000_000_000)
        try {
            repeat(13) { index ->
                h.now.set(-990_000_000 + index * 1_000_000L)
                h.player.submit(ByteArray(1920) { (index + 1).toByte() })
            }
            h.now.set(-950_000_000)
            val snapshot = h.snapshot()
            assertThat(snapshot.queuedBlocks).isEqualTo(12)
            assertThat(snapshot.queuedContentNanos).isEqualTo(120_000_000)
            assertThat(snapshot.oldestQueuedAgeNanos).isEqualTo(39_000_000)
            h.advance(-950_000_000, 1920, enqueue = false)
            assertThat(h.pending.pcm[0]).isEqualTo(2.toByte())
            assertThat(h.snapshot().queuedBlocks).isEqualTo(11)
            assertThat(h.snapshot().oldestQueuedAgeNanos).isEqualTo(38_000_000)
            h.player.stop()
            assertThat(h.player.snapshot()).isNull()
        } finally {
            h.close()
        }
    }

    @Test
    fun partialAndZeroWritesCountOnlyAcceptedFramesAndActualWriteTime() {
        val h = Harness(ByteArray(20), initialNanos = -1_000_000_000)
        try {
            h.advance(-999_000_000, 4, enqueue = false)
            assertThat(h.snapshot().acceptedFrames).isEqualTo(1)
            assertThat(h.pending.offset).isEqualTo(4)
            assertThat(h.pending.length).isEqualTo(16)
            assertThat(h.snapshot().lastWriteNanos).isEqualTo(1_000_000)
            h.advance(-996_000_000, 8, enqueue = false)
            assertThat(h.snapshot().acceptedFrames).isEqualTo(3)
            assertThat(h.pending.offset).isEqualTo(12)
            assertThat(h.snapshot().lastWriteNanos).isEqualTo(3_000_000)
            h.advance(-994_000_000, 0, enqueue = false)
            assertThat(h.snapshot().acceptedFrames).isEqualTo(3)
            assertThat(h.pending.offset).isEqualTo(12)
            assertThat(h.pending.length).isEqualTo(8)
            h.advance(-990_000_000, 8)
            val snapshot = h.snapshot()
            assertThat(snapshot.acceptedFrames).isEqualTo(5)
            assertThat(snapshot.acceptedDurationNanos).isEqualTo(104_166)
            assertThat(snapshot.lastWriteNanos).isEqualTo(4_000_000)
            assertThat(snapshot.totalWriteNanos).isEqualTo(10_000_000)
            assertThat(snapshot.clock.reason).isEqualTo(AudioObservationReason.UNSUPPORTED)
            assertThat(snapshot.sourceRelationReason).isEqualTo(AudioObservationReason.SOURCE_PTS_MISSING)
            assertThat(snapshot.avDriftReason).isEqualTo(AudioObservationReason.NO_AV_MARKER)
        } finally {
            h.close()
        }
    }

    @Test
    fun invalidWriteDiscardsQueueWithoutInventingAcceptedFrames() {
        val h = Harness(ByteArray(20))
        h.player.submit(ByteArray(1920))
        h.pending.finish(3)
        assertThat(h.output.closed.await(2, TimeUnit.SECONDS)).isTrue()
        assertThat(h.player.snapshot()).isNull()
    }

    @Test
    fun writeDurations_recoverLastButKeepTotalInvalidAfterNegativeElapsed() {
        val state = AudioDiagnosticState(7L)
        val queue = java.util.ArrayDeque<AudioBlock>()
        val block = AudioBlock(ByteArray(4), 0L, null, 0, null)
        assertThat(state.snapshot(queue, 0L).lastWriteNanos).isNull()
        assertThat(state.snapshot(queue, 0L).totalWriteNanos).isEqualTo(0L)

        state.written(block, block.pcm.size, 4, 1_000L, 4_000L)
        var snapshot = state.snapshot(queue, 4_000L)
        assertThat(snapshot.lastWriteNanos).isEqualTo(3_000L)
        assertThat(snapshot.totalWriteNanos).isEqualTo(3_000L)

        state.written(block, block.pcm.size, 4, 9_000L, 7_000L)
        snapshot = state.snapshot(queue, 7_000L)
        assertThat(snapshot.lastWriteNanos).isNull()
        assertThat(snapshot.totalWriteNanos).isNull()

        state.written(block, block.pcm.size, 4, 11_000L, 11_000L)
        snapshot = state.snapshot(queue, 11_000L)
        assertThat(snapshot.lastWriteNanos).isEqualTo(0L)
        assertThat(snapshot.totalWriteNanos).isNull()
    }

    @Test
    fun sourceReceiptDeltasKeepClockOriginsIndependent() {
        val h = Harness(ByteArray(1920), initialPts = 7_000_000, initialNanos = -1_000_000_000)
        try {
            h.advance(-900_000_000, 1920, next = ByteArray(1920), pts = 7_000_900)
            h.advance(-880_000_000, 1920, next = ByteArray(1920), pts = 7_001_800)
            val snapshot = h.snapshot()
            assertThat(snapshot.sourceReceiptRelation).isEqualTo(AudioSourceReceiptRelation(900.0, 20_000_000, 480))
            assertThat(snapshot.sourceOffsetReason).isEqualTo(AudioObservationReason.INDEPENDENT_CLOCK_ORIGINS)
            assertThat(snapshot.avDriftReason).isEqualTo(AudioObservationReason.NO_AV_MARKER)
        } finally {
            h.close()
        }
    }

    @Test
    fun missingPtsAndSourceChangeInvalidateOnlyDependentRelations() {
        val h = Harness(ByteArray(1920), initialPts = 90_000)
        try {
            h.advance(1_000_000, 1920, next = ByteArray(1920), pts = 90_900)
            h.advance(2_000_000, 1920, next = ByteArray(1920), pts = 91_800)
            h.player.submit(ByteArray(4), source = "replacement")
            val snapshot = h.snapshot()
            assertThat(snapshot.sourceReceiptRelation).isNull()
            assertThat(snapshot.sourceRelationReason).isEqualTo(AudioObservationReason.SOURCE_CHANGED)
            assertThat(snapshot.acceptedFrames).isEqualTo(960)
            assertThat(snapshot.queuedBlocks).isEqualTo(1)
        } finally {
            h.close()
        }
    }

    @Test
    fun rtpSourceLabel_sameEndpointRetainsReceipt_ipOrPortChangeInvalidates() {
        val base = "RTP=192.0.2.1:5000/connection=101/generation=7"
        val ipChanged = "RTP=192.0.2.2:5000/connection=101/generation=7"
        val portChanged = "RTP=192.0.2.1:5001/connection=101/generation=7"
        for (changed in listOf(ipChanged, portChanged)) {
            val h = Harness(ByteArray(1920), initialPts = 90_000, initialSource = base)
            try {
                h.advance(1_000_000, 1920, next = ByteArray(1920), pts = 90_900, source = base)
                h.advance(2_000_000, 1920, next = ByteArray(1920), pts = 91_800, source = base)
                val retained = h.snapshot()
                assertThat(retained.sourceReceiptRelation)
                    .isEqualTo(AudioSourceReceiptRelation(900.0, 1_000_000, 480))
                assertThat(retained.sourceRelationReason).isNull()
                assertThat(retained.source).isEqualTo(base)
                assertThat(retained.acceptedFrames).isEqualTo(960)

                h.player.submit(ByteArray(1920), sourcePts90k = 92_700, source = changed)
                val invalidated = h.snapshot()
                assertThat(invalidated.sourceReceiptRelation).isNull()
                assertThat(invalidated.sourceRelationReason).isEqualTo(AudioObservationReason.SOURCE_CHANGED)
                assertThat(invalidated.source).isEqualTo(changed)
                assertThat(invalidated.acceptedFrames).isEqualTo(960)

                h.player.submit(ByteArray(1920), sourcePts90k = 93_600, source = changed)
                h.advance(3_000_000, 1920, enqueue = false)
                val oldFinished = h.snapshot()
                assertThat(oldFinished.sourceReceiptRelation).isNull()
                assertThat(oldFinished.sourceRelationReason).isEqualTo(AudioObservationReason.SOURCE_CHANGED)
                h.advance(4_000_000, 1920, enqueue = false)
                val warming = h.snapshot()
                assertThat(warming.sourceReceiptRelation).isNull()
                assertThat(warming.sourceRelationReason).isEqualTo(AudioObservationReason.WARMUP)
                h.advance(5_000_000, 1920, next = ByteArray(1920), pts = 94_500, source = changed)
                val resumed = h.snapshot()
                assertThat(resumed.sourceReceiptRelation)
                    .isEqualTo(AudioSourceReceiptRelation(900.0, 1_000_000, 480))
                assertThat(resumed.sourceRelationReason).isNull()
                assertThat(resumed.source).isEqualTo(changed)
            } finally {
                h.close()
            }
        }
    }

    @Test
    fun matchedNativeDeltasReportRateNotAnAbsoluteSourceOffset() {
        val h = Harness(ByteArray(4))
        try {
            h.observe(PcmClockObservation.Sample(0, -5_000_000_000, "speaker"), 0)
            h.observe(PcmClockObservation.Sample(1, 5_000_000_000, "speaker"), 10_000_000_000)
            val clock = h.snapshot().clock
            assertThat(clock.reason).isNull()
            assertThat(clock.estimatedPresentedOrCommittedFrames).isEqualTo(1)
            assertThat(clock.acceptedNotYetTimestampedFrames).isEqualTo(1)
            assertThat(clock.outputFramesPerSecond).isWithin(0.000001).of(0.1)
            assertThat(clock.timebase).isEqualTo(PcmTimebase.MONOTONIC)
        } finally {
            h.close()
        }
    }

    @Test
    fun explicitPositionRelationCanCrossLow32Wrap() {
        val h = Harness(ByteArray(4))
        try {
            val origin = 0xFFFF_FFFFL
            h.observe(PcmClockObservation.Sample(origin, 1, "speaker", wrapCount = 0, acceptedFrameOrigin = origin), 0)
            h.observe(PcmClockObservation.Sample(0, 10_000_000_001, "speaker", wrapCount = 1, acceptedFrameOrigin = origin), 10_000_000_000)
            assertThat(h.snapshot().clock.estimatedPresentedOrCommittedFrames).isEqualTo(1)
            assertThat(h.snapshot().clock.reason).isNull()
        } finally {
            h.close()
        }
    }

    @Test
    fun low32DecreaseWithoutAnExplicitRelationIsAmbiguous() {
        val h = Harness(ByteArray(4))
        try {
            val origin = 0xFFFF_FFFFL
            h.observe(PcmClockObservation.Sample(origin, 1, "speaker", acceptedFrameOrigin = origin), 0)
            h.observe(PcmClockObservation.Sample(0, 10_000_000_001, "speaker", acceptedFrameOrigin = origin), 10_000_000_000)
            assertThat(h.snapshot().clock.reason).isEqualTo(AudioObservationReason.RESET_OR_WRAP_AMBIGUOUS)
            assertThat(h.snapshot().clock.outputFramesPerSecond).isNull()
        } finally {
            h.close()
        }
    }

    @Test
    fun resetInvalidatesBeforeRebuilding() = checkInvalidation(AudioObservationReason.RESET) {
        PcmClockObservation.Sample(1, 11_000_000_000, "speaker", reset = true)
    }

    @Test
    fun backwardTimestampInvalidatesBeforeRebuilding() = checkInvalidation(AudioObservationReason.BACKWARD_TIME) {
        PcmClockObservation.Sample(1, 0, "speaker")
    }

    @Test
    fun unstableTimestampInvalidatesBeforeRebuilding() = checkInvalidation(AudioObservationReason.UNSTABLE) {
        PcmClockObservation.Sample(1, 11_000_000_000, "speaker", stable = false)
    }

    @Test
    fun routeChangeInvalidatesBeforeRebuilding() = checkInvalidation(AudioObservationReason.ROUTE_CHANGED) {
        PcmClockObservation.Sample(1, 11_000_000_000, "headphones")
    }

    @Test
    fun unknownTimebaseIsNotComparedWithMonotonicTime() = checkInvalidation(AudioObservationReason.TIMEBASE_UNSUPPORTED) {
        PcmClockObservation.Sample(1, 11_000_000_000, "speaker", PcmTimebase.UNKNOWN)
    }

    @Test
    fun unavailableTimestampDoesNotInvalidateAcceptedAccounting() = checkInvalidation(AudioObservationReason.TIMESTAMP_UNAVAILABLE) {
        PcmClockObservation.Unavailable(AudioObservationReason.TIMESTAMP_UNAVAILABLE)
    }

    @Test
    fun stationaryTimestampIsExplicitlyUnavailable() = checkInvalidation(AudioObservationReason.NOT_ADVANCING) {
        PcmClockObservation.Sample(0, 1_000_000_000, "speaker")
    }

    @Test
    fun impossibleNativePositionIsNotConvertedToUnpresentedDuration() = checkInvalidation(AudioObservationReason.POSITION_NOT_COMPARABLE) {
        PcmClockObservation.Sample(99, 11_000_000_000, "speaker")
    }

    @Test
    fun observationExceptionDoesNotDropAudio() {
        val h = Harness(ByteArray(4))
        try {
            h.output.failObservation.set(true)
            h.advance(0, 4)
            assertThat(h.snapshot().clock.reason).isEqualTo(AudioObservationReason.OBSERVATION_FAILED)
            assertThat(h.snapshot().acceptedFrames).isEqualTo(1)
            assertThat(h.pending.length).isEqualTo(4)
        } finally {
            h.close()
        }
    }

    @Test
    fun sparseObservationHasOneTenSecondDeadlineEvenWhenUnavailable() {
        val h = Harness(ByteArray(4))
        try {
            h.advance(0, 4)
            h.advance(1, 4)
            h.advance(9_999_999_999, 4)
            h.advance(10_000_000_000, 4)
            h.advance(10_000_000_001, 4)
            assertThat(h.output.observations.get()).isEqualTo(2)
            assertThat(h.snapshot().acceptedFrames).isEqualTo(5)
        } finally {
            h.close()
        }
    }

    @Test
    fun sourceChangeCannotPublishAnObservationStartedForTheOldSource() {
        val h = Harness(ByteArray(4))
        try {
            val entered = CountDownLatch(1)
            val resume = CountDownLatch(1)
            h.output.observationGate.set(entered to resume)
            h.output.observation.set(PcmClockObservation.Sample(0, 1, "speaker"))
            h.player.submit(ByteArray(4), source = "first")
            h.pending.finish(4)
            assertThat(entered.await(2, TimeUnit.SECONDS)).isTrue()
            h.player.submit(ByteArray(4), source = "second")
            resume.countDown()
            h.pending = h.output.take()
            assertThat(h.snapshot().clock.reason).isEqualTo(AudioObservationReason.SOURCE_CHANGED)
            assertThat(h.snapshot().clock.route).isNull()
        } finally {
            h.output.observationGate.get()?.second?.countDown()
            h.close()
        }
    }

    @Test
    fun lateOldObservationCannotReviveStoppedSessionOrPublishIntoReplacement() {
        val a = ScriptOutput()
        val b = ScriptOutput()
        val outputs = LinkedBlockingQueue<ScriptOutput>().apply { add(a); add(b) }
        val player = LpcmAudioPlayer(createOutput = { outputs.remove() })
        val entered = CountDownLatch(1)
        val resume = CountDownLatch(1)
        a.observationGate.set(entered to resume)
        a.observation.set(PcmClockObservation.Sample(0, 1, "old"))
        player.start()
        val oldId = requireNotNull(player.snapshot()).sessionId
        player.submit(ByteArray(4))
        a.take().finish(4)
        try {
            assertThat(entered.await(2, TimeUnit.SECONDS)).isTrue()
            player.stop()
            assertThat(player.snapshot()).isNull()
            player.start()
            val newId = requireNotNull(player.snapshot()).sessionId
            player.submit(ByteArray(8))
            player.submit(ByteArray(1920), expectedSessionId = oldId)
            resume.countDown()
            val newCall = b.take()
            val snapshot = requireNotNull(player.snapshot())
            assertThat(snapshot.sessionId).isEqualTo(newId)
            assertThat(snapshot.outputEpoch).isEqualTo(newId)
            assertThat(snapshot.queuedBlocks).isEqualTo(0)
            assertThat(snapshot.acceptedFrames).isEqualTo(0)
            assertThat(snapshot.clock.route).isNull()
            assertThat(a.closed.await(2, TimeUnit.SECONDS)).isTrue()
            assertThat(a.callsAfterClose.get()).isEqualTo(0)
            player.stop()
            newCall.finish(8)
            assertThat(b.closed.await(2, TimeUnit.SECONDS)).isTrue()
        } finally {
            resume.countDown()
            player.stop()
            a.releaseAll()
            b.releaseAll()
        }
    }

    @Test
    fun pendingInitializationHasNoPhysicalOutputEpoch() {
        val entered = CountDownLatch(1)
        val resume = CountDownLatch(1)
        val output = ScriptOutput()
        val player = LpcmAudioPlayer(createOutput = {
            entered.countDown()
            check(resume.await(2, TimeUnit.SECONDS))
            output
        })
        player.start()
        try {
            assertThat(entered.await(2, TimeUnit.SECONDS)).isTrue()
            assertThat(requireNotNull(player.snapshot()).outputEpoch).isNull()
        } finally {
            player.stop()
            resume.countDown()
            assertThat(output.closed.await(2, TimeUnit.SECONDS)).isTrue()
        }
    }

    @Test
    fun staleSessionTokenCannotEnqueueIntoTheReplacementRequest() {
        val a = ScriptOutput()
        val b = ScriptOutput()
        val outputs = LinkedBlockingQueue<ScriptOutput>().apply { add(a); add(b) }
        val player = LpcmAudioPlayer(createOutput = { outputs.remove() })
        player.start()
        val oldId = requireNotNull(player.snapshot()).sessionId
        player.submit(ByteArray(4))
        val oldCall = a.take()
        player.stop()
        oldCall.finish(4)
        assertThat(a.closed.await(2, TimeUnit.SECONDS)).isTrue()
        player.start()
        val newId = requireNotNull(player.snapshot()).sessionId
        player.submit(ByteArray(4) { 0x11 }, expectedSessionId = oldId)
        player.submit(ByteArray(4) { 0x22 }, expectedSessionId = newId)
        val received = b.take()
        try {
            assertThat(received.pcm).isEqualTo(ByteArray(4) { 0x22 })
        } finally {
            player.stop()
            received.finish(4)
            assertThat(b.closed.await(2, TimeUnit.SECONDS)).isTrue()
        }
    }

    @Test
    fun ambiguousPositionCannotRebuildAcceptedMappingFromLocalRate() = checkLostPositionMapping(false)

    @Test
    fun confirmedResetCannotRebuildAcceptedMappingFromLocalRate() = checkLostPositionMapping(true)

    @Test
    fun reliableExplicitPositionRelationRestoresMappingAfterAmbiguity() {
        val h = Harness(ByteArray(4))
        try {
            h.observe(PcmClockObservation.Sample(1, 0, "speaker"), 0)
            h.observe(PcmClockObservation.Sample(0, 10_000_000_000, "speaker"), 10_000_000_000)
            h.observe(PcmClockObservation.Sample(1, 20_000_000_000, "speaker", wrapCount = 0), 20_000_000_000)
            h.observe(PcmClockObservation.Sample(2, 30_000_000_000, "speaker", wrapCount = 0), 30_000_000_000)
            val clock = h.snapshot().clock
            assertThat(clock.positionReason).isNull()
            assertThat(clock.estimatedPresentedOrCommittedFrames).isEqualTo(2)
            assertThat(clock.acceptedNotYetTimestampedFrames).isEqualTo(2)
            assertThat(clock.outputFramesPerSecond).isWithin(0.000001).of(0.1)
        } finally {
            h.close()
        }
    }

    @Test
    fun newPhysicalOutputStartsWithAFreshAcceptedPositionMapping() {
        val a = ScriptOutput()
        val b = ScriptOutput()
        val outputs = LinkedBlockingQueue<ScriptOutput>().apply { add(a); add(b) }
        val now = AtomicLong()
        val player = LpcmAudioPlayer(nowNanos = now::get, createOutput = { outputs.remove() })
        try {
            player.start()
            val oldId = requireNotNull(player.snapshot()).sessionId
            player.submit(ByteArray(4))
            var pending = a.take()
            for ((index, position) in listOf(1L, 0L, 1L, 2L).withIndex()) {
                val time = index * 10_000_000_000L
                a.observation.set(PcmClockObservation.Sample(position, time, "speaker"))
                now.set(time)
                player.submit(ByteArray(4))
                pending.finish(4)
                pending = a.take()
            }
            assertThat(requireNotNull(player.snapshot()).clock.positionReason)
                .isEqualTo(AudioObservationReason.RESET_OR_WRAP_AMBIGUOUS)
            player.stop()
            pending.finish(4)
            assertThat(a.closed.await(2, TimeUnit.SECONDS)).isTrue()
            player.start()
            player.submit(ByteArray(4))
            pending = b.take()
            for (index in 0..1) {
                val time = 40_000_000_000L + index * 10_000_000_000L
                b.observation.set(PcmClockObservation.Sample(index.toLong(), time, "speaker"))
                now.set(time)
                player.submit(ByteArray(4))
                pending.finish(4)
                pending = b.take()
            }
            val snapshot = requireNotNull(player.snapshot())
            assertThat(snapshot.outputEpoch).isNotEqualTo(oldId)
            assertThat(snapshot.acceptedFrames).isEqualTo(2)
            assertThat(snapshot.clock.positionReason).isNull()
            assertThat(snapshot.clock.estimatedPresentedOrCommittedFrames).isEqualTo(1)
            assertThat(snapshot.clock.acceptedNotYetTimestampedFrames).isEqualTo(1)
            assertThat(snapshot.clock.outputFramesPerSecond).isWithin(0.000001).of(0.1)
        } finally {
            player.stop()
            a.releaseAll()
            b.releaseAll()
            assertThat(b.closed.await(2, TimeUnit.SECONDS)).isTrue()
            assertThat(a.callsAfterClose.get()).isEqualTo(0)
            assertThat(b.callsAfterClose.get()).isEqualTo(0)
        }
    }

    @Test
    fun confirmedResetSurvivesUnknownRoutePriority() = checkMaskedReset(
        PcmClockObservation.Sample(0, 10_000_000_000, null, reset = true),
        AudioObservationReason.ROUTE_UNKNOWN,
    )

    @Test
    fun confirmedResetSurvivesUnknownTimebasePriority() = checkMaskedReset(
        PcmClockObservation.Sample(0, 10_000_000_000, "speaker", PcmTimebase.UNKNOWN, reset = true),
        AudioObservationReason.TIMEBASE_UNSUPPORTED,
    )

    /** Keeps primary unavailability separate from the producer-confirmed reset fact. */
    private fun checkMaskedReset(sample: PcmClockObservation.Sample, primaryReason: AudioObservationReason) {
        val h = Harness(ByteArray(4))
        try {
            h.observe(PcmClockObservation.Sample(1, 0, "speaker"), 0)
            h.observe(sample, 10_000_000_000)
            assertThat(h.snapshot().clock.reason).isEqualTo(primaryReason)
            h.observe(PcmClockObservation.Sample(1, 20_000_000_000, "speaker"), 20_000_000_000)
            h.observe(PcmClockObservation.Sample(2, 30_000_000_000, "speaker"), 30_000_000_000)
            val snapshot = h.snapshot()
            assertThat(snapshot.acceptedFrames).isEqualTo(4)
            assertThat(snapshot.acceptedDurationNanos).isEqualTo(83_333)
            assertThat(snapshot.queuedBlocks).isEqualTo(0)
            assertThat(snapshot.inFlightBytes).isEqualTo(4)
            assertThat(snapshot.lastWriteNanos).isEqualTo(10_000_000_000)
            assertThat(snapshot.clock.reason).isNull()
            assertThat(snapshot.clock.outputFramesPerSecond).isWithin(0.000001).of(0.1)
            assertThat(snapshot.clock.estimatedPresentedOrCommittedFrames).isNull()
            assertThat(snapshot.clock.acceptedNotYetTimestampedFrames).isNull()
            assertThat(snapshot.clock.acceptedNotYetTimestampedNanos).isNull()
            assertThat(snapshot.clock.positionReason).isEqualTo(AudioObservationReason.RESET)
        } finally {
            h.close()
        }
    }

    /** Replays actual writes; local rate recovery does not establish a cumulative anchor. */
    private fun checkLostPositionMapping(reset: Boolean) {
        val h = Harness(ByteArray(4))
        try {
            h.observe(PcmClockObservation.Sample(1, 0, "speaker"), 0)
            h.observe(PcmClockObservation.Sample(0, 10_000_000_000, "speaker", reset = reset), 10_000_000_000)
            h.observe(PcmClockObservation.Sample(1, 20_000_000_000, "speaker"), 20_000_000_000)
            h.observe(PcmClockObservation.Sample(2, 30_000_000_000, "speaker"), 30_000_000_000)
            val snapshot = h.snapshot()
            assertThat(snapshot.acceptedFrames).isEqualTo(4)
            assertThat(snapshot.acceptedDurationNanos).isEqualTo(83_333)
            assertThat(snapshot.queuedBlocks).isEqualTo(0)
            assertThat(snapshot.inFlightBytes).isEqualTo(4)
            assertThat(snapshot.lastWriteNanos).isEqualTo(10_000_000_000)
            assertThat(snapshot.clock.outputFramesPerSecond).isWithin(0.000001).of(0.1)
            assertThat(snapshot.clock.reason).isNull()
            assertThat(snapshot.clock.estimatedPresentedOrCommittedFrames).isNull()
            assertThat(snapshot.clock.acceptedNotYetTimestampedFrames).isNull()
            assertThat(snapshot.clock.acceptedNotYetTimestampedNanos).isNull()
        } finally {
            h.close()
        }
    }

    /** Asserts the targeted final reason first, so each missing behavior has its own RED. */
    private fun checkInvalidation(reason: AudioObservationReason, next: () -> PcmClockObservation) {
        val h = Harness(ByteArray(4))
        try {
            h.observe(PcmClockObservation.Sample(0, 1_000_000_000, "speaker"), 0)
            h.observe(next(), 10_000_000_000)
            assertThat(h.snapshot().clock.reason).isEqualTo(reason)
            assertThat(h.snapshot().clock.outputFramesPerSecond).isNull()
            assertThat(h.snapshot().acceptedFrames).isEqualTo(2)
            h.observe(PcmClockObservation.Sample(2, 21_000_000_000, "speaker"), 20_000_000_000)
            assertThat(h.snapshot().clock.outputFramesPerSecond).isNull()
            h.observe(PcmClockObservation.Sample(3, 31_000_000_000, "speaker"), 30_000_000_000)
            assertThat(h.snapshot().clock.reason).isNull()
        } finally {
            h.close()
        }
    }

    /** Native gates only schedule actual production writes; they compute no diagnostic values. */
    private class Call(val pcm: ByteArray, val offset: Int, val length: Int) {
        val ready = CountDownLatch(1)
        var result = length
        fun finish(value: Int) { result = value; ready.countDown() }
    }

    /** One fake physical output, retaining completion until the test releases a native gate. */
    private class ScriptOutput : PcmOutput {
        val calls = LinkedBlockingQueue<Call>()
        val allCalls = java.util.concurrent.CopyOnWriteArrayList<Call>()
        val closed = CountDownLatch(1)
        val observations = AtomicInteger()
        val callsAfterClose = AtomicInteger()
        val failObservation = AtomicBoolean()
        val observation = AtomicReference<PcmClockObservation>(PcmClockObservation.Unavailable(AudioObservationReason.UNSUPPORTED))
        val observationGate = AtomicReference<Pair<CountDownLatch, CountDownLatch>?>(null)
        override fun start() = true
        override fun write(pcm: ByteArray, offset: Int, length: Int): Int {
            check(closed.count != 0L)
            val call = Call(pcm, offset, length)
            allCalls.add(call)
            calls.add(call)
            check(call.ready.await(2, TimeUnit.SECONDS)) { "Fixture write gate timed out" }
            return call.result
        }
        override fun observeClock(): PcmClockObservation {
            if (closed.count == 0L) callsAfterClose.incrementAndGet()
            check(closed.count != 0L)
            observations.incrementAndGet()
            observationGate.getAndSet(null)?.let { (entered, resume) ->
                entered.countDown()
                check(resume.await(2, TimeUnit.SECONDS)) { "Fixture clock gate timed out" }
            }
            if (failObservation.get()) error("fixture observation failure")
            return observation.get()
        }
        override fun close() { closed.countDown() }
        fun take(): Call = requireNotNull(calls.poll(2, TimeUnit.SECONDS)) { "Production did not call write" }
        fun releaseAll() { allCalls.forEach { it.ready.countDown() } }
    }

    /** Runs real start/submit/play and always verifies confirmed physical retirement. */
    private class Harness(
        initialPcm: ByteArray,
        initialNanos: Long = 0,
        initialPts: Long? = null,
        initialSource: String? = null,
    ) {
        val now = AtomicLong(initialNanos)
        val output = ScriptOutput()
        val player = LpcmAudioPlayer(nowNanos = now::get, waitForRetry = {}, createOutput = { output })
        var pending: Call
        init {
            player.start()
            player.submit(initialPcm, initialPts, source = initialSource)
            pending = output.take()
        }
        fun snapshot(): AudioDiagnosticSnapshot = requireNotNull(player.snapshot())
        fun advance(time: Long, written: Int, enqueue: Boolean = true, next: ByteArray = ByteArray(4), pts: Long? = null, source: String? = null) {
            if (enqueue) player.submit(next, pts, source = source)
            now.set(time)
            pending.finish(written)
            pending = output.take()
        }
        fun observe(sample: PcmClockObservation, time: Long) {
            output.observation.set(sample)
            advance(time, pending.length)
        }
        fun close() {
            player.stop()
            output.releaseAll()
            assertThat(output.closed.await(2, TimeUnit.SECONDS)).isTrue()
            assertThat(output.callsAfterClose.get()).isEqualTo(0)
        }
    }
}
