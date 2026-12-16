package me.trinitrix.mirax.wfd.rtsp

import java.net.InetAddress

/**
 * Orders and paces one PLAY on its receive thread; callbacks must not reenter the reader.
 *
 * @param onArrival Borrows the datagram before reorder for the per-PLAY RTCP reporter.
 * @param latestFeedback Reads that reporter's latest committed interval.
 * @param videoRefreshHz Negotiated fallback cadence.
 * @param activeVideoRefreshHz Reads the admitted refresh after each video delivery; null or nonpositive uses the fallback.
 */
internal class WfdRtpReader(
    private val onArrival: (ByteArray, Int, InetAddress, Long) -> Unit = { _, _, _, _ -> },
    private val onVideo: (MpegTsDepacketizer.Sample) -> Unit,
    private val onAudio: (MpegTsDepacketizer.Sample) -> Unit,
    private val onEvent: (Event) -> Unit = {},
    private val latestFeedback: () -> RtcpReporter.Feedback? = { null },
    videoRefreshHz: Int = 30,
    activeVideoRefreshHz: () -> Int? = { null },
) {
    /** Damage events identify the lanes invalidated by corruption or PID retirement. Gaps and replacements affect both. */
    enum class Event { RTP_GAP, MEDIA_DAMAGE, VIDEO_DAMAGE, AUDIO_DAMAGE, SOURCE_CHANGED, VIDEO_EVICTED, AUDIO_EVICTED }

    private data class Source(val address: InetAddress, val ssrc: Int)
    private class Held(val bytes: ByteArray, val header: WfdRtpHeader, val arrivalNanos: Long)
    private class Ready(val sample: MpegTsDepacketizer.Sample, val completedAtNanos: Long)

    /** One stream's cadence is independent of the shared buffering depth. */
    private class Lane(
        private val limit: Int,
        private val emit: (MpegTsDepacketizer.Sample) -> Unit,
        private val periodNanos: (MpegTsDepacketizer.Sample) -> Long,
    ) {
        private val queue = ArrayDeque<Ready>()
        private var nextCadenceNanos = Long.MIN_VALUE

        fun enqueue(sample: MpegTsDepacketizer.Sample, completedAtNanos: Long): Boolean {
            val evicted = queue.size == limit
            if (evicted) queue.removeFirst()
            queue.addLast(Ready(sample, completedAtNanos))
            return evicted
        }

        fun deadline(depthNanos: Long): Long? = queue.firstOrNull()?.let {
            maxOf(it.completedAtNanos + depthNanos, nextCadenceNanos)
        }

        fun emitIfDue(nowNanos: Long, depthNanos: Long) {
            val due = deadline(depthNanos) ?: return
            if (nowNanos < due) return
            val sample = queue.removeFirst().sample
            emit(sample)
            val period = periodNanos(sample)
            // Keep the cadence phase after a rounded wake, but never replay missed slots.
            nextCadenceNanos = if (due + period > nowNanos) due + period else nowNanos + period
        }

        fun clear() {
            queue.clear()
            nextCadenceNanos = Long.MIN_VALUE
        }
    }

    private var source: Source? = null
    private val retired = mutableSetOf<Source>()
    private val held = mutableMapOf<Int, Held>()
    private var nextSequence = -1
    private val video = Lane(24, onVideo) {
        val refreshHz = activeVideoRefreshHz()?.takeIf { it > 0 } ?: videoRefreshHz.coerceAtLeast(1)
        (NANOS_PER_SECOND / refreshHz).coerceAtLeast(1L)
    }
    private val audio = Lane(12, onAudio) { it.bytes.size * NANOS_PER_SECOND / (4 * 48_000) }
    private val notifiedDamage = mutableSetOf<Event>()
    private val delivery = object : MpegTsDepacketizer.Delivery {
        override fun onSample(sample: MpegTsDepacketizer.Sample, isAudio: Boolean, completedAtNanos: Long) {
            val lane = if (isAudio) audio else video
            if (lane.enqueue(sample, completedAtNanos)) {
                onEvent(if (isAudio) Event.AUDIO_EVICTED else Event.VIDEO_EVICTED)
            }
        }

        override fun onDamage(damage: MpegTsDepacketizer.Damage) {
            val event = when (damage) {
                MpegTsDepacketizer.Damage.VIDEO -> Event.VIDEO_DAMAGE
                MpegTsDepacketizer.Damage.AUDIO -> Event.AUDIO_DAMAGE
                MpegTsDepacketizer.Damage.BOTH -> Event.MEDIA_DAMAGE
            }
            clearMedia(videoAffected = event != Event.AUDIO_DAMAGE, audioAffected = event != Event.VIDEO_DAMAGE)
            if (notifiedDamage.add(event)) onEvent(event)
        }
    }
    private var demux = MpegTsDepacketizer(delivery)
    private var depthNanos = 0L
    private var reportOrdinal = 0L
    private var cleanReports = 0

    /** Supplies one datagram with its monotonic receive time. */
    fun receive(packet: ByteArray, length: Int, from: InetAddress, arrivalNanos: Long) {
        val header = parseWfdRtpHeader(packet, length)
        if (header == null) {
            onIdle(arrivalNanos)
            return
        }
        val previous = source
        val changed = previous?.address != from || previous.ssrc != header.ssrc
        if (changed) {
            val candidate = Source(from, header.ssrc)
            // After the cap, keep the current source rather than forgetting any retired identity.
            if (candidate in retired || retired.size >= MAX_RETIRED_SOURCES ||
                !MpegTsDepacketizer.hasTsFraming(packet, header)
            ) {
                onIdle(arrivalNanos)
                return
            }
            source = candidate
            if (previous != null) {
                retired += previous
                held.clear()
                nextSequence = -1
                demux = MpegTsDepacketizer(delivery)
                depthNanos = 0
                reportOrdinal = 0
                clearMedia()
            }
        }
        onArrival(packet, length, from, arrivalNanos)
        if (changed && previous != null) onEvent(Event.SOURCE_CHANGED)
        expireGaps(arrivalNanos)
        if (nextSequence < 0) nextSequence = header.sequence
        val forward = distance(header.sequence)
        if (forward == 0) {
            accept(packet, header, arrivalNanos, arrivalNanos)
            drainHeld(arrivalNanos)
        } else if (forward < 0x8000) {
            held.getOrPut(header.sequence) { Held(packet.copyOf(length), header, arrivalNanos) }
            expireGaps(arrivalNanos)
        }
        emitReady(arrivalNanos)
    }

    /** Advances delivery when no packet arrives, e.g. on socket read timeout. */
    fun onIdle(nowNanos: Long) {
        expireGaps(nowNanos)
        emitReady(nowNanos)
    }

    /** @return The next monotonic wake deadline, or null when nothing is waiting. */
    fun nextDeadlineNanos(): Long? = listOfNotNull(
        gapDeadlineNanos(), video.deadline(depthNanos), audio.deadline(depthNanos),
    ).minOrNull()

    private fun gapDeadlineNanos(): Long? = held.values.minOfOrNull { it.arrivalNanos + REORDER_WAIT_NS }

    private fun distance(sequence: Int): Int = (sequence - nextSequence) and 0xffff

    private fun expireGaps(nowNanos: Long) {
        while (true) {
            val deadline = gapDeadlineNanos() ?: return
            if (nowNanos < deadline && held.size < REORDER_LIMIT && held.keys.none { distance(it) >= REORDER_LIMIT }) {
                return
            }
            nextSequence = held.keys.minBy(::distance)
            demux.discardIncomplete()
            clearMedia()
            onEvent(Event.RTP_GAP)
            drainHeld(nowNanos)
        }
    }

    private fun clearMedia(videoAffected: Boolean = true, audioAffected: Boolean = true) {
        cleanReports = 0
        if (videoAffected) video.clear()
        if (audioAffected) audio.clear()
    }

    private fun drainHeld(nowNanos: Long) {
        while (true) {
            val waiting = held.remove(nextSequence) ?: return
            accept(waiting.bytes, waiting.header, waiting.arrivalNanos, nowNanos)
        }
    }

    private fun accept(packet: ByteArray, header: WfdRtpHeader, arrivalNanos: Long, nowNanos: Long) {
        nextSequence = (header.sequence + 1) and 0xffff
        notifiedDamage.clear()
        demux.pushRtp(packet, header, arrivalNanos, nowNanos)
    }

    private fun emitReady(nowNanos: Long) {
        updateDepth(nowNanos)
        video.emitIfDue(nowNanos, depthNanos)
        audio.emitIfDue(nowNanos, depthNanos)
    }

    private fun updateDepth(nowNanos: Long) {
        val feedback = latestFeedback() ?: return
        // The per-PLAY reporter follows the same admitted sources, starting at epoch 1.
        if (source == null || feedback.sourceEpoch != retired.size.toLong() + 1 || feedback.reportOrdinal <= reportOrdinal) {
            return
        }
        val age = nowNanos - feedback.snapshotTimeNanos
        if (age < 0) return
        if (feedback.reportOrdinal != reportOrdinal + 1) cleanReports = 0
        reportOrdinal = feedback.reportOrdinal
        when {
            !feedback.hasCompleteInterval || age > MAX_FEEDBACK_AGE_NS -> cleanReports = 0
            feedback.fractionLost >= 13 || feedback.jitter90kHz >= 1800u -> {
                depthNanos = (depthNanos + DEPTH_STEP_NS).coerceAtMost(MAX_DEPTH_NS)
                cleanReports = 0
            }
            feedback.fractionLost <= 2 && feedback.jitter90kHz <= 720u -> {
                if (++cleanReports == 3) {
                    depthNanos = (depthNanos - DEPTH_STEP_NS).coerceAtLeast(0)
                    cleanReports = 0
                }
            }
            else -> cleanReports = 0
        }
    }

    private companion object {
        const val NANOS_PER_SECOND = 1_000_000_000L
        const val REORDER_WAIT_NS = 20_000_000L
        const val REORDER_LIMIT = 32
        const val MAX_RETIRED_SOURCES = 32
        const val DEPTH_STEP_NS = 20_000_000L
        const val MAX_DEPTH_NS = 80_000_000L
        const val MAX_FEEDBACK_AGE_NS = 1_000_000_000L
    }
}
