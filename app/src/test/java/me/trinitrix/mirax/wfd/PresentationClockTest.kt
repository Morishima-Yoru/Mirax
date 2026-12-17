package me.trinitrix.mirax.wfd

import com.google.common.truth.Truth.assertThat
import org.junit.Test

class PresentationClockTest {
    @Test
    fun relativePtsIsProjectedAndGrowingDriftTakesOneBoundedStepThenRewarms() {
        val h = ClockFixture()
        h.video(9_000, 1_102_000_000)
        h.observe(0, 1_000_000_000)
        assertThat(h.clock.snapshot().measurement?.offsetNanos).isEqualTo(2_000_000L)
        assertThat(h.correction()).isEqualTo(0)

        h.video(99_000, 2_107_000_000)
        h.observe(48_000, 2_000_000_000)
        val match = h.clock.snapshot().measurement
        assertThat(match?.offsetNanos).isEqualTo(7_000_000L)
        assertThat(match?.driftPpm).isEqualTo(5_000.0)
        assertThat(h.correction()).isEqualTo(240)
        assertThat(h.correction()).isEqualTo(0)

        // Rewarm: the correction invalidates prior drift; the next comparison has no drift yet.
        h.clock.audioWritten(h.ticket, 720_000, 48_000, 480, 0)
        h.video(99_900, 3_110_000_000)
        h.observe(48_480, 3_000_000_000)
        assertThat(h.clock.snapshot().measurement?.offsetNanos).isEqualTo(10_000_000L)
        assertThat(h.clock.snapshot().measurement?.driftPpm).isNull()
        assertThat(h.correction()).isEqualTo(0)
    }

    @Test
    fun trimLeavesOneFrameAndExpiryOnlyRefuses() {
        val h = ClockFixture()
        h.video(0, 1_000_000_000)
        h.observe(0, 1_000_000_000)
        assertThat(h.clock.snapshot().measurement?.offsetNanos).isEqualTo(0L)
        assertThat(h.correction()).isEqualTo(0)
        h.video(90_000, 1_950_000_000)
        h.observe(48_000, 2_000_000_000)
        val match = h.clock.snapshot().measurement
        assertThat(match?.offsetNanos).isEqualTo(-50_000_000L)
        assertThat(match?.driftPpm).isEqualTo(-50_000.0)
        h.now = 2_000_000_000L
        assertThat(h.correction(blockFrames = 100)).isEqualTo(-99)
        assertThat(h.clock.snapshot().droppedAudioFrames).isEqualTo(0L)
        assertThat(h.correction(blockFrames = 480)).isEqualTo(0)

        val expired = ClockFixture().apply { match() }
        expired.now = 2_251_000_000L
        assertThat(expired.correction()).isEqualTo(0)
    }

    @Test
    fun tooFarApartMediaReceiverOrObservationWindowsNeverMatchOrCorrect() {
        for ((pts, time) in listOf(90_000L to 2_251_000_000L, 112_501L to 2_040_000_000L)) {
            val h = ClockFixture()
            h.video(0, 1_030_000_000)
            h.observe(0, 1_000_000_000)
            h.video(pts, time)
            h.observe(48_000, 2_000_000_000)
            assertThat(h.clock.snapshot().reason).isEqualTo(AudioObservationReason.OUTSIDE_AV_WINDOW)
            assertThat(h.clock.snapshot().measurement).isNull()
            assertThat(h.correction()).isEqualTo(0)
        }
        // Observation-to-timestamp delta itself must stay inside ±250 ms.
        val h = ClockFixture()
        h.video(0, 1_000_000_000)
        h.clock.audioObserved(
            AudioClockDiagnostic(
                reason = null, observedAtNanos = 1_000_000_000, estimatedPresentedOrCommittedFrames = 0,
                outputFramesPerSecond = 48_000.0, timestampNanos = 1_250_000_001,
            ),
            PcmClockObservation.Sample(0, 1_250_000_001, "speaker"),
        )
        assertThat(h.clock.snapshot().reason).isEqualTo(AudioObservationReason.OUTSIDE_AV_WINDOW)
    }

    @Test
    fun missingDiscontinuityWrapResetAndReplacementDiscardPendingBeforeTake() {
        fun check(reason: AudioObservationReason, invalidate: (ClockFixture) -> Unit) {
            val h = ClockFixture().apply { match() }
            assertThat(h.clock.snapshot().measurement?.driftPpm).isNotNull()
            invalidate(h)
            val state = h.clock.snapshot()
            assertThat(state.measurement).isNull()
            assertThat(state.reason).isEqualTo(reason)
            assertThat(h.correction()).isEqualTo(0)
        }
        check(AudioObservationReason.SOURCE_PTS_MISSING) { it.clock.submitAudio(null, 480) }
        check(AudioObservationReason.SOURCE_PTS_MISSING) { it.clock.submitVideo(null) }
        check(AudioObservationReason.SOURCE_DISCONTINUITY) { it.clock.submitVideo(100) }
        check(AudioObservationReason.BACKWARD_TIME) { it.video(90_001, 2_000_000_000) }
        check(AudioObservationReason.RESET) { it.observe(48_001, 2_050_000_000, reset = true) }
        check(AudioObservationReason.RESET_OR_WRAP_AMBIGUOUS) { it.observe(1, 2_050_000_000, wrapCount = 1) }
        check(AudioObservationReason.RESET_OR_WRAP_AMBIGUOUS) {
            it.clock.submitAudio(((1L shl 33) - 1) * 8, 480)
        }
        check(AudioObservationReason.ROUTE_CHANGED) {
            it.clock.audioObserved(
                AudioClockDiagnostic(
                    reason = AudioObservationReason.ROUTE_CHANGED,
                    route = "headphones",
                    observedAtNanos = 2_000_000_000,
                    estimatedPresentedOrCommittedFrames = 48_000,
                    outputFramesPerSecond = 48_000.0,
                    timestampNanos = 2_000_000_000,
                    positionReason = AudioObservationReason.ROUTE_CHANGED,
                ),
                PcmClockObservation.Sample(48_000, 2_000_000_000, "headphones"),
            )
        }
        check(AudioObservationReason.SOURCE_CHANGED) { it.clock.reset(AudioObservationReason.SOURCE_CHANGED) }
        check(AudioObservationReason.RESET) { it.clock.audioStopped() }
        check(AudioObservationReason.RESET) { it.clock.reset(AudioObservationReason.RESET) }
    }

    @Test
    fun onlyReleasedCurrentEpochVideoCallbacksCount() {
        val h = ClockFixture()
        val markers = VideoPlayoutMarkers(h.clock)
        markers.queued(123, h.clock.submitVideo((1L shl 33) - 1))
        markers.released(123, true)
        markers.queued(124, h.clock.submitVideo(0))
        assertThat(h.clock.snapshot().lastReset).isEqualTo(AudioObservationReason.RESET_OR_WRAP_AMBIGUOUS)
        val epoch = h.clock.submitAudio(0, 480)
        h.clock.audioWritten(epoch, 0, 0, 480, 0)
        h.observe(0, 1_000_000_000)
        markers.rendered(123, 1_000_000_000)
        markers.rendered(124, 1_000_000_000)
        assertThat(h.clock.snapshot().measurement).isNull()

        markers.released(124, true)
        markers.rendered(124, 1_000_000_000)
        assertThat(h.clock.snapshot().measurement?.offsetNanos).isEqualTo(0L)
        // One render callback consumes the released identity and cannot repeat.
        markers.rendered(124, 1_000_000_000)
        assertThat(h.clock.snapshot().measurement?.offsetNanos).isEqualTo(0L)

        // An A→B→A style reset invalidates an old released marker.
        val stale = h.clock.submitVideo(1)
        markers.queued(200, stale)
        markers.released(200, true)
        h.clock.reset(AudioObservationReason.RESET)
        h.clock.reset(AudioObservationReason.RESET)
        markers.rendered(200, 1_000_000_000)
        assertThat(h.clock.snapshot().measurement).isNull()
    }

    private class ClockFixture {
        var now = 0L
        val clock = PresentationClock { now }
        val ticket = clock.submitAudio(0, 48_000)

        init {
            clock.audioWritten(ticket, 0, 0, 48_000, 0)
        }

        fun video(pts90k: Long, arrived: Long) {
            now = arrived
            clock.videoRendered(requireNotNull(clock.submitVideo(pts90k)), arrived)
        }

        fun observe(frame: Long, at: Long, reset: Boolean = false, wrapCount: Long? = null) {
            clock.audioObserved(
                AudioClockDiagnostic(
                    reason = null, observedAtNanos = at, estimatedPresentedOrCommittedFrames = frame,
                    outputFramesPerSecond = 48_000.0, timestampNanos = at,
                ),
                PcmClockObservation.Sample(frame, at, "speaker", reset = reset, wrapCount = wrapCount),
            )
        }

        fun match() {
            video(0, 1_030_000_000)
            observe(0, 1_000_000_000)
            video(90_000, 2_040_000_000)
            observe(48_000, 2_000_000_000)
        }

        fun correction(blockFrames: Int = 480): Int =
            clock.takeAudioCorrection(ticket, 720_000, blockFrames)
    }
}
