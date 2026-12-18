package me.trinitrix.mirax.wfd.rtsp

import java.net.InetAddress
import org.junit.Assert.assertEquals
import org.junit.Test

class WfdRtpReaderTest {
    @Test
    fun wrappedGapPreservesRawArrivalAndNativeSampleIdentity() {
        val picture = ByteArray(270) { (it * 7).toByte() }
        val pts = byteArrayOf(0x2f, 0xff.toByte(), 0xff.toByte(), 0xff.toByte(), 0xfd.toByte())
        val pes = RtpVectors.pes(picture, pts = pts)
        val trace = mutableListOf<String>()
        fun record(kind: String, sample: MpegTsDepacketizer.Sample, expected: ByteArray) {
            val data = if (sample.bytes.contentEquals(expected)) "intact" else "unexpected bytes"
            trace += "$kind $data ${sample.pts90kHz} ${sample.rtpSequence} " +
                "${sample.rtpTimestamp.toUInt().toString(16)} ${sample.ssrc} ${sample.arrivalNanos} ${sample.marker}"
        }
        val reader = WfdRtpReader(
            onArrival = { packet, _, _, now ->
                val sequence = (packet[2].toInt() and 0xff) * 256 + (packet[3].toInt() and 0xff)
                trace += "raw $sequence $now"
            },
            onVideo = { record("video", it, if (it.rtpSequence == 2) byteArrayOf(0x65, 9) else picture) },
            onAudio = { record("audio", it, ByteArray(320) { i -> (i xor 1).toByte() }) },
        )
        fun receive(sequence: Int, payload: ByteArray, ms: Long, marker: Boolean = false, stamp: Int = 0): ByteArray {
            val packet = RtpVectors.rtp(sequence, payload, marker, stamp, ssrc = 7)
            reader.receive(packet, packet.size, SOURCE_A, ms * NS_PER_MS)
            return packet
        }

        receive(65535, RtpVectors.tables(), 0)
        val tail = RtpVectors.ts(0x101, false, 0, pes.copyOfRange(184, pes.size))
        val audio = RtpVectors.lpcm(pts = byteArrayOf(0x21, 0, 1, 0, 1))
        receive(1, tail + audio, 1, marker = true, stamp = 0x284).fill(0)
        receive(1, RtpVectors.picture(0, 3), 2)
        val head = RtpVectors.ts(0x101, true, 15, pes.copyOf(184))
        receive(0, head, 20, stamp = 0xffffff00.toInt())
        receive(0, head, 21, marker = true)
        receive(2, RtpVectors.picture(1, 9), 60)

        assertEquals(listOf(
            "raw 65535 0", "raw 1 1000000", "raw 1 2000000", "raw 0 20000000",
            "video intact 8589934590 0 ffffff00 7 20000000 true",
            "audio intact 0 1 284 7 1000000 true",
            "raw 0 21000000", "raw 2 60000000", "video intact null 2 0 7 60000000 false",
        ), trace)
    }

    @Test
    fun confirmedGapExpiresOnIdleOrSpanWithoutTreatingSilenceAsLoss() {
        val trace = mutableListOf<String>()
        fun stream() = WfdRtpReader(
            onArrival = { _, _, _, time -> trace += "raw $time" },
            onVideo = { trace += "video ${it.bytes.size} ${it.bytes.last()}" },
            onAudio = {},
            onEvent = { trace += it.name },
        )
        fun WfdRtpReader.receive(sequence: Int, payload: ByteArray, atMs: Long) {
            val packet = RtpVectors.rtp(sequence, payload)
            receive(packet, packet.size, SOURCE_A, atMs * NS_PER_MS)
        }
        val partial = RtpVectors.pes(ByteArray(359) { 2 })
        val head = RtpVectors.ts(0x101, true, 15, partial.copyOf(184))
        val tail = RtpVectors.ts(0x101, false, 0, partial.copyOfRange(184, 368))
        stream().apply {
            receive(65535, RtpVectors.tables() + head, 0)
            receive(1, tail + RtpVectors.picture(1, 7), 1)
            trace += "deadline ${nextDeadlineNanos()}"
            onIdle(20 * NS_PER_MS)
            trace += "before expiry"
            onIdle(21 * NS_PER_MS)
            onIdle(100 * NS_PER_MS)
            trace += "idle ${nextDeadlineNanos()}"
            receive(0, tail, 101)
            val corrupt = RtpVectors.picture(2, 9).apply { this[1] = 0xc1.toByte() }
            receive(2, corrupt, 102)
        }
        stream().apply {
            receive(0, RtpVectors.tables(), 0)
            val padding = RtpVectors.ts(0x1fff, false, 0, byteArrayOf(0))
            receive(32, padding, 1)
            trace += "before span"
            receive(33, RtpVectors.picture(0, 8), 2)
        }
        assertEquals(listOf(
            "raw 0", "raw 1000000", "deadline 21000000", "before expiry", "RTP_GAP", "video 2 7",
            "idle null", "raw 101000000", "raw 102000000", "VIDEO_DAMAGE",
            "raw 0", "raw 1000000", "before span", "raw 2000000", "RTP_GAP", "video 2 8",
        ), trace)
    }

    @Test
    fun replacementFencesBothRetiredAddressesAndRetiredSsrcsBeforeArrivalReporting() {
        val trace = mutableListOf<String>()
        val reader = WfdRtpReader(
            onArrival = { packet, _, from, _ -> trace += "raw ${from.address.last()}/${packet[11]}" },
            onVideo = { trace += "video ${it.bytes.last()}" },
            onAudio = { trace += "audio" },
            onEvent = { trace += it.name },
        )
        fun receive(from: InetAddress, ssrc: Int, seq: Int, ts: ByteArray, ms: Long) {
            val packet = RtpVectors.rtp(seq, ts, ssrc = ssrc)
            reader.receive(packet, packet.size, from, ms * NS_PER_MS)
        }
        val zeroLength = RtpVectors.ts(0x101, true, 0, RtpVectors.pes(byteArrayOf(4), unbounded = true))
        receive(SOURCE_A, 1, 8, RtpVectors.tables() + zeroLength, 0)
        receive(SOURCE_A, 1, 10, RtpVectors.picture(1, 4), 1)
        receive(SOURCE_B, 1, 100, RtpVectors.picture(1, 5), 2)
        receive(SOURCE_A, 1, 9, RtpVectors.tables() + RtpVectors.picture(1, 4), 3)
        receive(SOURCE_B, 1, 101, RtpVectors.pmt() + RtpVectors.picture(2, 5), 4)
        receive(SOURCE_B, 1, 102, RtpVectors.tables() + RtpVectors.picture(0, 6), 5)
        receive(SOURCE_B, 2, 0, RtpVectors.pmt() + RtpVectors.picture(1, 5), 6)
        receive(SOURCE_B, 1, 103, RtpVectors.tables() + RtpVectors.picture(1, 4), 7)
        receive(SOURCE_B, 2, 1, RtpVectors.tables() + RtpVectors.picture(0, 7), 8)
        reader.onIdle(100 * NS_PER_MS)

        assertEquals(listOf(
            "raw 1/1", "raw 1/1", "raw 2/1", "SOURCE_CHANGED", "raw 2/1", "raw 2/1", "video 6",
            "raw 2/2", "SOURCE_CHANGED", "raw 2/2", "video 7",
        ), trace)
    }

    @Test
    fun onlyFramedCandidatesCanReplaceTheSourceAndRetirementNeverEvictsAnIdentity() {
        val arrivals = mutableListOf<Int>()
        val pictures = mutableListOf<Int>()
        val reader = WfdRtpReader(
            onArrival = { bytes, _, _, _ -> arrivals += bytes[11].toInt() and 0xff },
            onVideo = { pictures += it.bytes.last().toInt() },
            onAudio = {},
        )
        var now = 0L
        fun receive(ssrc: Int, sequence: Int, ts: ByteArray, address: InetAddress = SOURCE_A) {
            val packet = RtpVectors.rtp(sequence, ts, ssrc = ssrc)
            reader.receive(packet, packet.size, address, now)
            now += 40 * NS_PER_MS
        }
        receive(80, 0, byteArrayOf(0x47))
        receive(1, 0, RtpVectors.tables() + RtpVectors.picture(0, 1))
        receive(81, 0, RtpVectors.tables() + byteArrayOf(0), SOURCE_B)
        receive(82, 0, RtpVectors.tables().apply { this[188] = 0 })
        receive(1, 1, RtpVectors.picture(1, 2))
        for (ssrc in 2..33) receive(ssrc, 0, RtpVectors.tables() + RtpVectors.picture(0, ssrc + 1))
        for (ssrc in listOf(34, 35, 1, 17, 32)) {
            receive(ssrc, 0, RtpVectors.tables() + RtpVectors.picture(0, 100))
        }
        receive(33, 1, RtpVectors.picture(1, 35))

        assertEquals((listOf(1, 1) + (2..33) + 33) to (1..35).toList(), arrivals to pictures)
    }

    @Test
    fun damageInvalidatesOnlyTheAffectedQueuedStreams() {
        fun deliverAfter(fault: ByteArray): List<String> {
            val trace = mutableListOf<String>()
            val reader = WfdRtpReader(
                latestFeedback = { RtcpReporter.Feedback(1, 1, 0, true, 0u, 13) },
                onVideo = { trace += "video ${it.bytes.last()}" },
                onAudio = { trace += "audio ${it.bytes.first()}" },
                onEvent = { trace += it.name },
            )
            val queued = RtpVectors.rtp(0, RtpVectors.tables() + RtpVectors.picture(0, 7) + RtpVectors.lpcm(fill = 4))
            reader.receive(queued, queued.size, SOURCE_A, 0)
            val damaged = RtpVectors.rtp(1, fault)
            reader.receive(damaged, damaged.size, SOURCE_A, NS_PER_MS)
            reader.onIdle(20 * NS_PER_MS)
            return trace
        }
        val audioGap = RtpVectors.ts(0x102, false, 3, byteArrayOf(0))
        val brokenLpcm = RtpVectors.lpcm(firstCc = 2).apply { this[13] = 0 } // LPCM substream ID.
        val videoTei = RtpVectors.picture(1, 9).apply { this[1] = 0xc1.toByte() }
        val badSync = RtpVectors.picture(1, 9).apply { this[0] = 0 }

        assertEquals(listOf(
            listOf("AUDIO_DAMAGE", "video 7"),
            listOf("AUDIO_DAMAGE", "video 7"),
            listOf("VIDEO_DAMAGE", "audio 4"),
            listOf("AUDIO_DAMAGE", "VIDEO_DAMAGE"),
            listOf("MEDIA_DAMAGE"),
        ), listOf(audioGap, brokenLpcm, videoTei, audioGap + videoTei, badSync).map(::deliverAfter))
    }

    @Test
    fun pidMapChangesRetireQueuedMediaWithoutDisturbingUnchangedPids() {
        fun deliverAfter(update: ByteArray): List<String> {
            val trace = mutableListOf<String>()
            val reader = WfdRtpReader(
                latestFeedback = { RtcpReporter.Feedback(1, 1, 0, true, 0u, 13) },
                onVideo = { trace += "video ${it.bytes.last()}" },
                onAudio = { trace += "audio ${it.bytes.first()}" },
                onEvent = { trace += it.name },
            )
            val queued = RtpVectors.rtp(0, RtpVectors.tables() + RtpVectors.picture(0, 1) + RtpVectors.lpcm(fill = 4))
            reader.receive(queued, queued.size, SOURCE_A, 0)
            val changed = RtpVectors.rtp(1, update)
            reader.receive(changed, changed.size, SOURCE_A, 2 * NS_PER_MS)
            reader.onIdle(20 * NS_PER_MS)
            reader.onIdle(22 * NS_PER_MS)
            reader.onIdle(100 * NS_PER_MS)
            return trace
        }
        val newVideoPid = RtpVectors.pmt(videoPid = 0x103, cc = 1) + RtpVectors.picture(0, 9, pid = 0x103)
        val newProgramMap = RtpVectors.pat(pmtPid = 0x110) + RtpVectors.pmt(videoPid = 0x103, pmtPid = 0x110) +
            RtpVectors.picture(0, 9, pid = 0x103) + RtpVectors.lpcm(fill = 5)

        assertEquals(listOf(
            listOf("video 1", "audio 4"),
            listOf("VIDEO_DAMAGE", "audio 4", "video 9"),
            listOf("MEDIA_DAMAGE", "video 9", "audio 5"),
        ), listOf(RtpVectors.pmt(cc = 1), newVideoPid, newProgramMap).map(::deliverAfter))
    }

    @Test
    fun onlyFreshDistinctCommittedIntervalsMoveBothStreamsTogether() {
        val failures = mutableListOf<String>()
        val output = mutableListOf<String>()
        var feedback: RtcpReporter.Feedback? = null
        val reader = WfdRtpReader(
            latestFeedback = { feedback },
            onVideo = { output += "video ${it.rtpSequence}" },
            onAudio = { output += "audio ${it.rtpSequence}" },
        )
        var seq = 0
        var nowMs = 0L
        fun receive(ts: ByteArray, from: InetAddress = SOURCE_A) {
            val packet = RtpVectors.rtp(seq++, ts)
            reader.receive(packet, packet.size, from, nowMs * NS_PER_MS)
        }
        fun probe(label: String, depthMs: Long, ts: ByteArray, from: InetAddress = SOURCE_A) {
            output.clear()
            val due = (nowMs + depthMs) * NS_PER_MS
            val sequence = seq
            receive(ts, from)
            if (depthMs > 0) {
                if (reader.nextDeadlineNanos() != due) failures += "$label: deadline ${reader.nextDeadlineNanos()}"
                reader.onIdle(due - 1)
                if (output.isNotEmpty()) failures += "$label: released early"
                reader.onIdle(due)
            }
            if (output != listOf("video $sequence", "audio $sequence")) failures += "$label: $output"
        }
        fun report(
            ordinal: Long,
            delay: Long,
            loss: Int = 2,
            jitter: UInt = 720u,
            age: Long = 0,
            complete: Boolean = true,
        ) {
            nowMs += 150
            if (feedback?.reportOrdinal != ordinal) {
                feedback = RtcpReporter.Feedback(1, ordinal, (nowMs - age) * NS_PER_MS, complete, jitter, loss)
            }
            probe("report $ordinal", delay, RtpVectors.picture(seq - 1, seq) + RtpVectors.lpcm((seq - 1) * 2))
        }
        receive(RtpVectors.tables())
        report(1, 0, loss = 13, complete = false)
        report(2, 20, loss = 13)
        report(2, 20, loss = 13)
        report(3, 40, jitter = 1800u)
        report(4, 60, loss = 13, age = 1000)
        report(5, 80, loss = 13)
        report(6, 80, loss = 13)
        report(7, 80)
        report(8, 80)
        report(9, 60)
        report(10, 60)
        report(11, 60)
        report(13, 60)
        report(14, 60)
        report(15, 40)
        report(16, 40, loss = 13, age = 1001)
        report(17, 40, loss = 13, age = -200)
        nowMs += 150
        receive(RtpVectors.picture(seq - 1, seq)) // Still held at the old depth.
        nowMs += 1
        feedback = RtcpReporter.Feedback(1, 18, nowMs * NS_PER_MS, true, 1800u, 13)
        probe(
            "replacement ignores retired feedback and queued output", 0,
            RtpVectors.tables() + RtpVectors.picture(0, 8) + RtpVectors.lpcm(), SOURCE_B,
        )
        reader.onIdle((nowMs + 100) * NS_PER_MS)
        if (output.size != 2) failures += "retired output escaped"

        assertEquals(emptyList<String>(), failures)
    }

    @Test
    fun burstEvictsTheOldestSamplesAndWakesEachStreamAtItsCadence() {
        val failures = mutableListOf<String>()
        val video = mutableListOf<Pair<Long, Int>>()
        val audio = mutableListOf<Pair<Long, Int>>()
        val evictions = mutableListOf<String>()
        var now = 0L
        val reader = WfdRtpReader(
            videoRefreshHz = 25,
            latestFeedback = { RtcpReporter.Feedback(1, 1, 0, true, 0u, 13) },
            onVideo = { video += now to it.bytes.last().toInt() },
            onAudio = { audio += now to it.bytes.first().toInt() },
            onEvent = { evictions += it.name },
        )
        val burst = java.io.ByteArrayOutputStream().apply {
            write(RtpVectors.tables())
            repeat(26) { write(RtpVectors.picture(it, it)) }
            var cc = 0
            repeat(14) { index ->
                val ts = RtpVectors.lpcm(cc, blocks = if (index == 2) 3 else 6, fill = index)
                cc += ts.size / 188
                write(ts)
            }
        }.toByteArray()
        val packet = RtpVectors.rtp(0, burst)
        reader.receive(packet, packet.size, SOURCE_A, now)
        fun idle(ms: Long) {
            now = ms * NS_PER_MS
            reader.onIdle(now)
        }
        if (evictions != listOf("VIDEO_EVICTED", "VIDEO_EVICTED", "AUDIO_EVICTED", "AUDIO_EVICTED")) {
            failures += "evictions $evictions"
        }
        if (reader.nextDeadlineNanos() != 20 * NS_PER_MS) failures += "first deadline"
        idle(19)
        if (video.isNotEmpty() || audio.isNotEmpty()) failures += "startup depth bypassed"
        idle(20)
        if (reader.nextDeadlineNanos() != 25 * NS_PER_MS) failures += "5 ms LPCM duration"
        idle(25)
        if (reader.nextDeadlineNanos() != 35 * NS_PER_MS) failures += "10 ms LPCM duration"
        idle(35)
        idle(60)
        idle(60)
        if (video != listOf(20L * NS_PER_MS to 2, 60L * NS_PER_MS to 3) ||
            audio != listOf(20L * NS_PER_MS to 2, 25L * NS_PER_MS to 3, 35L * NS_PER_MS to 4, 60L * NS_PER_MS to 5)
        ) failures += "cadence or catch-up burst: video=$video audio=$audio"
        repeat(40) {
            val deadline = reader.nextDeadlineNanos() ?: return@repeat
            now = deadline
            reader.onIdle(now)
        }
        if (video.map { it.second } != (2..25).toList()) failures += "video eviction order"
        if (audio.map { it.second } != (2..13).toList()) failures += "audio eviction order"
        if (reader.nextDeadlineNanos() != null) failures += "deadline after all delivery"

        assertEquals(emptyList<String>(), failures)
    }

    @Test
    fun roundedIdleWakeDoesNotAccumulateCadenceDrift() {
        val deadlines = mutableListOf<Long?>()
        val reader = WfdRtpReader(videoRefreshHz = 60, onVideo = {}, onAudio = {})
        val burst = RtpVectors.tables() + RtpVectors.picture(0, 0) + RtpVectors.picture(1, 1) +
            RtpVectors.picture(2, 2) + RtpVectors.picture(3, 3)
        val packet = RtpVectors.rtp(0, burst)
        reader.receive(packet, packet.size, SOURCE_A, 0)
        deadlines += reader.nextDeadlineNanos()
        reader.onIdle(17 * NS_PER_MS)
        deadlines += reader.nextDeadlineNanos()
        reader.onIdle(34 * NS_PER_MS)
        deadlines += reader.nextDeadlineNanos()
        reader.onIdle(50 * NS_PER_MS)
        deadlines += reader.nextDeadlineNanos()

        assertEquals(listOf(16_666_666L, 33_333_332L, 49_999_998L, null), deadlines)
    }

    @Test
    fun refreshAdmittedByVideoDeliverySetsTheNextDeadline() {
        var activeHz: Int? = null
        val pictures = mutableListOf<Int>()
        val deadlines = mutableListOf<Long?>()
        val reader = WfdRtpReader(
            videoRefreshHz = 25,
            activeVideoRefreshHz = { activeHz },
            onVideo = {
                val value = it.bytes.last().toInt()
                pictures += value
                if (value == 1) activeHz = 50
                if (value == 4) activeHz = 0
            },
            onAudio = {},
        )
        val burst = java.io.ByteArrayOutputStream().apply {
            write(RtpVectors.tables())
            repeat(6) { write(RtpVectors.picture(it, it)) }
        }.toByteArray()
        val packet = RtpVectors.rtp(0, burst)
        reader.receive(packet, packet.size, SOURCE_A, 0)
        deadlines += reader.nextDeadlineNanos()
        for (wakeMs in listOf(41, 61, 81, 100, 140)) {
            reader.onIdle(wakeMs * NS_PER_MS)
            deadlines += reader.nextDeadlineNanos()
        }

        assertEquals(
            listOf(40_000_000L, 60_000_000L, 80_000_000L, 100_000_000L, 140_000_000L, null) to (0..5).toList(),
            deadlines to pictures,
        )
    }

    private companion object {
        const val NS_PER_MS = 1_000_000L
        val SOURCE_A: InetAddress = InetAddress.getByAddress(byteArrayOf(192.toByte(), 0, 2, 1))
        val SOURCE_B: InetAddress = InetAddress.getByAddress(byteArrayOf(192.toByte(), 0, 2, 2))
    }
}
