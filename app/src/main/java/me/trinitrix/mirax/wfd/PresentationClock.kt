package me.trinitrix.mirax.wfd

import kotlin.math.abs

/** One PLAY clock, matching real PES PTS on receiver MONOTONIC time after playout. */
internal class PresentationClock(val nowNanos: () -> Long = System::nanoTime) {
    data class VideoMarker(val pts90k: Long, val epoch: Long)

    /** Positive offset means audio leads video. Neither marker measures physical presentation. */
    data class Measurement(
        val audioTimestampNanos: Long,
        val audioMediaTicks8: Long,
        val videoCallbackArrivalNanos: Long,
        val videoPts90k: Long,
        val offsetNanos: Long,
        val driftPpm: Double?,
    )

    data class Snapshot(
        val measurement: Measurement?,
        val reason: AudioObservationReason?,
        val lastReset: AudioObservationReason?,
        val droppedAudioFrames: Long,
        val filledAudioFrames: Long,
    )

    private data class Point(val ticks8: Long, val nanos: Long)
    private data class AudioPoint(val point: Point, val framesPerSecond: Double)
    private data class AudioSpan(val firstFrame: Long, val firstTicks8: Long, var endFrame: Long) {
        fun ticksAt(frame: Long): Long = firstTicks8 + (frame - firstFrame) * PCM_FRAME_TICKS8
    }

    private var epoch = 0L
    private var lastVideoPts: Long? = null
    private var nextAudioTicks8: Long? = null
    private var span: AudioSpan? = null
    private var video: Point? = null
    private var audio: AudioPoint? = null
    private var nativePosition: PcmClockObservation.Sample? = null
    private var ambiguousPosition = false
    private var previous: Measurement? = null
    private var pending: Measurement? = null
    private var state = Snapshot(null, AudioObservationReason.NO_AV_MARKER, null, 0, 0)

    /** Retires PES and callback associations from the old playout epoch. */
    @Synchronized fun reset(reason: AudioObservationReason) {
        epoch++
        lastVideoPts = null
        nextAudioTicks8 = null
        span = null
        state = state.copy(lastReset = reason)
        clearWindow(reason)
    }

    /** Retires the physical output's accepted-position relation. */
    @Synchronized fun audioStopped() {
        nativePosition = null
        ambiguousPosition = false
        reset(AudioObservationReason.RESET)
    }

    /** Identifies a queued picture by its source PTS, before assigning any codec ID. */
    @Synchronized fun submitVideo(pts90k: Long?): VideoMarker? {
        if (pts90k == null || pts90k !in 0 until PTS_LIMIT) {
            reset(AudioObservationReason.SOURCE_PTS_MISSING)
            return null
        }
        lastVideoPts?.let { last ->
            if (pts90k < last || pts90k - last > 2 * 90_000L) reset(ptsDiscontinuity((pts90k - last) * 8))
        }
        lastVideoPts = pts90k
        return VideoMarker(pts90k, epoch)
    }

    /** @param arrivedNanos Local callback arrival, never the platform callback's time argument. */
    @Synchronized fun videoRendered(marker: VideoMarker, arrivedNanos: Long) {
        if (marker.epoch != epoch) return
        val point = Point(marker.pts90k * 8, arrivedNanos)
        video?.let { last ->
            if (point.nanos - last.nanos < 0 || point.ticks8 < last.ticks8) {
                reset(
                    if (point.ticks8 < last.ticks8) ptsDiscontinuity(point.ticks8 - last.ticks8)
                    else AudioObservationReason.BACKWARD_TIME,
                )
                return
            }
            if (point.ticks8 == last.ticks8) return
        }
        video = point
        matchMarkers()
    }

    /** @return Epoch ticket for contiguous source PCM, or null when PTS cannot be used. */
    @Synchronized fun submitAudio(ticks8: Long?, frames: Int): Long? {
        if (ticks8 == null) {
            reset(AudioObservationReason.SOURCE_PTS_MISSING)
            return null
        }
        val end = ticks8 + frames * PCM_FRAME_TICKS8
        if (ticks8 < 0 || end >= PTS_LIMIT * 8) {
            reset(AudioObservationReason.RESET_OR_WRAP_AMBIGUOUS)
            return null
        }
        nextAudioTicks8?.let { if (it != ticks8) reset(ptsDiscontinuity(ticks8 - it)) }
        nextAudioTicks8 = end
        return epoch
    }

    /** @return A signed frame step (fill or trim), usable once on a fresh pair and contiguous PCM. */
    @Synchronized fun takeAudioCorrection(ticket: Long?, ticks8: Long?, blockFrames: Int): Int {
        val match = pending ?: return 0
        val accepted = span ?: return 0
        if (ticket != epoch || ticks8 != accepted.ticksAt(accepted.endFrame)) return 0
        val now = nowNanos()
        if (now - match.audioTimestampNanos !in 0..WINDOW_NANOS ||
            now - match.videoCallbackArrivalNanos !in 0..WINDOW_NANOS
        ) return 0
        val frames = if (match.offsetNanos > 0) STEP_FRAMES
        else -minOf(STEP_FRAMES, (blockFrames - 1).coerceAtLeast(0))
        if (frames != 0) {
            pending = null
            previous = null // A measured change must not include our own trim or fill.
            span = null
        }
        return frames
    }

    /** Maps only accepted PCM, with silence excluded from the source span. */
    @Synchronized fun audioWritten(ticket: Long?, ticks8: Long?, frame: Long, count: Int, step: Int) {
        if (step > 0) state = state.copy(filledAudioFrames = state.filledAudioFrames + step)
        if (step < 0) state = state.copy(droppedAudioFrames = state.droppedAudioFrames - step)
        if (ticket != epoch || ticks8 == null || count == 0) return
        val last = span
        if (last != null && last.endFrame == frame && last.ticksAt(frame) == ticks8) {
            last.endFrame += count
        } else {
            if (last != null) clearWindow(AudioObservationReason.SOURCE_DISCONTINUITY)
            span = AudioSpan(frame, ticks8, frame + count)
        }
    }

    /** Reuses the writer's native validation; never projects across an unknown position origin. */
    @Synchronized fun audioObserved(clock: AudioClockDiagnostic, observation: PcmClockObservation) {
        val sample = observation as? PcmClockObservation.Sample
        val last = nativePosition
        if (sample != null) nativePosition = sample
        if (sample?.wrapCount != null && clock.positionReason == null) ambiguousPosition = false
        if (sample != null && last != null && sample.wrapCount == null && sample.framePosition32 < last.framePosition32) {
            ambiguousPosition = true
        }
        val crossedWrap = sample?.wrapCount != null && last?.wrapCount != sample.wrapCount && last != null
        val accepted = span
        val position = clock.estimatedPresentedOrCommittedFrames
        val nanos = clock.timestampNanos
        val observedAt = clock.observedAtNanos
        val rate = clock.outputFramesPerSecond
        val unavailable = when {
            sample?.reset == true -> AudioObservationReason.RESET
            crossedWrap || ambiguousPosition -> AudioObservationReason.RESET_OR_WRAP_AMBIGUOUS
            clock.positionReason != null -> clock.positionReason
            accepted == null -> AudioObservationReason.NO_AV_MARKER
            position == null || position !in accepted.firstFrame..accepted.endFrame -> AudioObservationReason.POSITION_NOT_COMPARABLE
            nanos == null || observedAt == null || observedAt - nanos !in -WINDOW_NANOS..WINDOW_NANOS -> AudioObservationReason.OUTSIDE_AV_WINDOW
            rate == null || rate !in 47_040.0..48_960.0 -> AudioObservationReason.UNSTABLE
            else -> null
        }
        if (unavailable != null) {
            if (unavailable == AudioObservationReason.RESET || unavailable == AudioObservationReason.RESET_OR_WRAP_AMBIGUOUS) {
                state = state.copy(lastReset = unavailable)
            }
            clearWindow(unavailable)
            return
        }
        if (accepted == null || position == null || nanos == null || rate == null) return
        audio = AudioPoint(Point(accepted.ticksAt(position), nanos), rate)
        if (!matchMarkers()) {
            pending = null
            state = state.copy(
                measurement = null,
                reason = if (video == null) AudioObservationReason.NO_AV_MARKER else AudioObservationReason.OUTSIDE_AV_WINDOW,
            )
        }
    }
    /** @return Cached comparison and actual corrective frames, with no native calls. */
    @Synchronized fun snapshot(): Snapshot = state

    private fun matchMarkers(): Boolean {
        val a = audio ?: return false
        val v = video ?: return false
        val receiverDelta = v.nanos - a.point.nanos
        val sourceDelta = v.ticks8 - a.point.ticks8
        if (receiverDelta !in -WINDOW_NANOS..WINDOW_NANOS || sourceDelta !in -WINDOW_TICKS8..WINDOW_TICKS8) return false
        val audioAtVideoPts = (sourceDelta * 1_000_000_000.0 / (a.framesPerSecond * PCM_FRAME_TICKS8)).toLong()
        val offset = receiverDelta - audioAtVideoPts
        val before = previous
        val elapsed = before?.let { a.point.nanos - it.audioTimestampNanos }
        val drift = if (before != null && elapsed != null && elapsed in 1_000_000_000L..30_000_000_000L) {
            (offset - before.offsetNanos) * 1_000_000.0 / elapsed
        } else null
        val match = Measurement(a.point.nanos, a.point.ticks8, v.nanos, v.ticks8 / 8, offset, drift)
        audio = null // Do not count multiple callbacks against one AudioTrack observation.
        previous = match
        pending = match.takeIf {
            drift != null && (abs(offset) >= OFFSET_THRESHOLD_NANOS ||
                (abs(offset) >= STEP_NANOS && abs(drift) >= DRIFT_THRESHOLD_PPM && offset * drift > 0))
        }
        state = state.copy(measurement = match, reason = if (drift == null) AudioObservationReason.WARMUP else null)
        return true
    }

    private fun clearWindow(reason: AudioObservationReason) {
        audio = null
        video = null
        previous = null
        pending = null
        state = state.copy(measurement = null, reason = reason)
    }

    private fun ptsDiscontinuity(deltaTicks8: Long): AudioObservationReason =
        if (abs(deltaTicks8) > PTS_LIMIT * 4) AudioObservationReason.RESET_OR_WRAP_AMBIGUOUS
        else AudioObservationReason.SOURCE_DISCONTINUITY

    companion object {
        private const val PTS_LIMIT = 1L shl 33
        const val PCM_FRAME_TICKS8 = 15L // 90 kHz / 48 kHz = 15/8.
        private const val WINDOW_NANOS = 250_000_000L
        private const val WINDOW_TICKS8 = 180_000L
        private const val OFFSET_THRESHOLD_NANOS = 20_000_000L
        private const val DRIFT_THRESHOLD_PPM = 1_000.0
        private const val STEP_NANOS = 5_000_000L
        private const val STEP_FRAMES = 240
    }
}

/** Bounded codec-local identity lookup; only released pictures can reach the clock. */
internal class VideoPlayoutMarkers(private val clock: PresentationClock) {
    private data class Entry(val marker: PresentationClock.VideoMarker, var released: Boolean = false)
    private val entries = LinkedHashMap<Long, Entry>()

    /** Drops all pending codec-local identities on codec or Surface replacement. */
    @Synchronized fun reset() {
        entries.clear()
    }

    @Synchronized fun queued(id: Long, marker: PresentationClock.VideoMarker?) {
        if (marker == null) return
        entries[id] = Entry(marker)
        if (entries.size > MAX_TRACKED_CODEC_IDS) entries.remove(entries.keys.first())
    }

    @Synchronized fun released(id: Long, render: Boolean) {
        if (render) entries[id]?.released = true else entries.remove(id)
    }

    fun rendered(id: Long, arrivedNanos: Long) {
        val marker = synchronized(this) { entries[id]?.takeIf { it.released }?.let { entries.remove(id)?.marker } }
        if (marker != null) clock.videoRendered(marker, arrivedNanos)
    }

    private companion object {
        const val MAX_TRACKED_CODEC_IDS = 128
    }
}
