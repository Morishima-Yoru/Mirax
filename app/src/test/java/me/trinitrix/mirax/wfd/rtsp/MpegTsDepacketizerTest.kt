package me.trinitrix.mirax.wfd.rtsp

import me.trinitrix.mirax.wfd.PlaybackTelemetry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class MpegTsDepacketizerTest {
    @Test
    fun nextStartDoesNotDeliverATruncatedFinitePes() {
        val demux = MpegTsDepacketizer()
        val truncated = RtpVectors.pes(ByteArray(359) { 0x11 })
        val clean = byteArrayOf(0x65, 0x22)

        demux.push(RtpVectors.tables())
        demux.push(RtpVectors.ts(0x101, true, 0, truncated.copyOf(184)), marker = true)
        demux.push(RtpVectors.ts(0x101, true, 1, RtpVectors.pes(clean)))

        assertEquals(listOf(clean.toList()), demux.video())
    }

    @Test
    fun onlyContinuityProvenPicturesAreDeliveredOnce() {
        val failures = mutableListOf<String>()
        fun stream() = MpegTsDepacketizer().apply { push(RtpVectors.tables()) }
        fun MpegTsDepacketizer.expect(stage: String, vararg pictures: ByteArray) {
            if (pictures.any { !it.contentEquals(poll()) } || poll() != null) failures += stage
        }
        val picture = ByteArray(359) { (it * 11).toByte() }
        val finite = RtpVectors.pes(picture)
        val first = RtpVectors.ts(0x101, true, 15, finite.copyOf(184))
        val last = RtpVectors.ts(0x101, false, 0, finite.copyOfRange(184, 368))
        for (marker in listOf(false, true)) {
            val demux = stream()
            demux.push(first, marker = true)
            demux.expect("early M")
            demux.push(last, marker)
            demux.expect("exact length with M=$marker", picture)
        }
        stream().apply {
            val short = byteArrayOf(0x65, 0x33)
            val zeroLength = RtpVectors.ts(0x101, true, 0, RtpVectors.pes(short, unbounded = true))
            push(zeroLength, marker = true)
            push(zeroLength, marker = true)
            push(RtpVectors.lpcm(), marker = true)
            expect("zero-length, duplicate and audio-only M")
            if (pollAudio()?.size != 320) failures += "independent LPCM completion"
            val next = RtpVectors.ts(0x101, true, 1, RtpVectors.pes(short))
            push(next + next, marker = true)
            expect("same-PID boundary and duplicate finite PUSI", short, short)
        }
        for ((damage, packet) in listOf(
            "CC gap" to last.copyOf().apply { this[3] = 0x12 },
            "TEI" to last.copyOf().apply { this[1] = (this[1].toInt() or 0x80).toByte() },
            "discontinuity" to RtpVectors.ts(0x101, false, 0, byteArrayOf(2), flags = 0x80),
            "bad sync" to last.copyOf().apply { this[0] = 0 },
        )) {
            stream().apply {
                push(first)
                push(packet, marker = true)
                expect(damage)
            }
        }
        stream().apply {
            val short = byteArrayOf(0x65)
            push(RtpVectors.ts(0x101, true, 0, RtpVectors.pes(short, unbounded = true)))
            push(RtpVectors.ts(0x101, true, 1, short), marker = true)
            push(RtpVectors.ts(0x101, true, 2, RtpVectors.pes(short)))
            expect("malformed start is not a zero-length boundary", short)
        }
        stream().apply {
            val short = byteArrayOf(0x65)
            push(RtpVectors.ts(0x101, true, 0, RtpVectors.pes(short, unbounded = true)))
            val fragment = ByteArray(184)
            repeat(5700) { push(RtpVectors.ts(0x101, false, it + 1, fragment)) }
            push(RtpVectors.ts(0x101, true, 5701, RtpVectors.pes(short)))
            expect("over-cap zero-length PES is discarded", short)
        }
        assertEquals(emptyList<String>(), failures)
    }

    @Test
    fun invalidDatagramOrProgramMapCannotRouteMedia() {
        val leaks = mutableListOf<String>()
        for ((stage, pmt) in listOf(
            "wrong program" to RtpVectors.pmt(program = 2),
            "truncated PMT" to RtpVectors.pmt().apply { this[size - 24] = 30 },
            "descriptor overrun" to RtpVectors.pmt().apply { this[size - 5] = 1 },
            "HEVC is not AVC" to RtpVectors.pmt().apply { this[size - 14] = 0x24 },
        )) {
            val demux = MpegTsDepacketizer()
            demux.push(RtpVectors.pat() + pmt + RtpVectors.picture(0, 1))
            if (demux.poll() != null) leaks += stage
        }
        val networkPat = MpegTsDepacketizer()
        networkPat.push(RtpVectors.pat(networkEntry = true) + RtpVectors.pmt() + RtpVectors.picture(0, 1))
        if (!byteArrayOf(0x65, 1).contentEquals(networkPat.poll())) leaks += "network entry before program"

        val demux = MpegTsDepacketizer()
        demux.push(RtpVectors.tables())
        val frame = RtpVectors.picture(0, 1)
        val rtp = RtpVectors.rtp(1, frame, marker = true)
        val extension = rtp.copyOf(12) + ByteArray(4) + byteArrayOf(0, 0, 0, 1, 1, 2, 3, 4)
        val padded = (extension + frame + byteArrayOf(0, 2)).apply { this[0] = 0xb1.toByte() }
        for ((stage, packet) in listOf(
            "PT other than 33" to rtp.copyOf().apply { this[1] = 96.toByte() },
            "unaligned TS" to (rtp + byteArrayOf(0)),
            "zero padding count" to (extension + frame).apply {
                this[0] = 0xb1.toByte()
                this[lastIndex] = 0
            },
        )) {
            demux.pushRtp(packet, packet.size)
            if (demux.poll() != null) leaks += stage
        }
        try {
            demux.pushRtp(rtp, rtp.size + 188)
            if (demux.poll() != null) leaks += "oversize length delivered media"
        } catch (_: IndexOutOfBoundsException) {
            leaks += "oversize length threw"
        }
        demux.pushRtp(padded, padded.size)
        if (!byteArrayOf(0x65, 1).contentEquals(demux.poll())) leaks += "CSRC, extension and padding"
        demux.push(RtpVectors.pmt(videoPid = 0x103, audio = false, cc = 1))
        demux.push(RtpVectors.picture(1, 2) + RtpVectors.lpcm())
        if (demux.poll() != null || demux.pollAudio() != null) leaks += "retired PID"
        demux.push(RtpVectors.picture(0, 3, pid = 0x103))
        if (!byteArrayOf(0x65, 3).contentEquals(demux.poll())) leaks += "replacement PID"
        assertEquals(emptyList<String>(), leaks)
    }

    @Test
    fun lengthContradictionsCannotProveAZeroLengthBoundary() {
        val failures = mutableListOf<String>()
        val short = byteArrayOf(0x65, 3)
        val brokenHeaders = listOf(
            "missing adaptation PCR" to RtpVectors.ts(0x101, true, 1, RtpVectors.pes(ByteArray(173)), flags = 0x10),
            "adaptation private data overrun" to RtpVectors.ts(0x101, true, 1, RtpVectors.pes(short), flags = 2),
            "missing PES ESCR" to RtpVectors.ts(0x101, true, 1, RtpVectors.pes(short).apply { this[7] = 0x20 }),
            "broken PTS marker" to RtpVectors.ts(0x101, true, 1,
                RtpVectors.pes(short, pts = byteArrayOf(0x21, 0, 0, 0, 1))),
        )
        for ((stage, broken) in brokenHeaders) {
            val demux = MpegTsDepacketizer()
            demux.push(RtpVectors.tables() + RtpVectors.ts(0x101, true, 0, RtpVectors.pes(short, unbounded = true)))
            demux.push(broken, marker = true)
            if (demux.video().isNotEmpty()) failures += stage
            demux.push(RtpVectors.picture(2, 3))
            if (demux.video() != listOf(short.toList())) failures += "$stage prevented recovery"
        }
        assertEquals(emptyList<String>(), failures)
    }

    @Test
    fun unboundedVideoPesCompletionIsCountedInTelemetry() {
        val telemetry = PlaybackTelemetry()
        val samples = mutableListOf<List<Byte>>()
        val reader = WfdRtpReader(
            onVideo = { samples.add(it.bytes.toList()) },
            onAudio = {},
            telemetry = telemetry,
        )
        val source = java.net.InetAddress.getByAddress(byteArrayOf(10, 0, 0, 1))
        fun receive(sequence: Int, payload: ByteArray, atMs: Long, marker: Boolean = false) {
            val packet = RtpVectors.rtp(sequence, payload, marker)
            reader.receive(packet, packet.size, source, atMs * 1_000_000L)
        }
        val short = byteArrayOf(0x65, 7)
        receive(
            1,
            RtpVectors.tables() + RtpVectors.ts(0x101, true, 0, RtpVectors.pes(short, unbounded = true)),
            0,
            marker = true,
        )
        assertTrue(telemetry.unboundedVideoPes == 0L)
        receive(2, RtpVectors.picture(1, 8), 30)
        reader.onIdle(200 * 1_000_000L)
        assertEquals(listOf(short.toList(), byteArrayOf(0x65, 8).toList()), samples)
        assertEquals(1L, telemetry.unboundedVideoPes)
        assertTrue(telemetry.maxPesCompletionMs >= 30L)
        assertEquals(0L, telemetry.playoutDepthMs)
    }

    private fun MpegTsDepacketizer.push(payload: ByteArray, marker: Boolean = false) {
        val packet = RtpVectors.rtp(1, payload, marker)
        pushRtp(packet, packet.size)
    }

    private fun MpegTsDepacketizer.video(): List<List<Byte>> =
        generateSequence { poll()?.toList() }.toList()
}

/** MP2T vectors with exact TS payload lengths; no local clock or network I/O. */
internal object RtpVectors {
    fun rtp(
        sequence: Int,
        payload: ByteArray,
        marker: Boolean = false,
        timestamp: Int = 0,
        ssrc: Int = 1,
    ): ByteArray = byteArrayOf(
        0x80.toByte(), (if (marker) 0xa1 else 33).toByte(),
        (sequence ushr 8).toByte(), sequence.toByte(),
        (timestamp ushr 24).toByte(), (timestamp ushr 16).toByte(),
        (timestamp ushr 8).toByte(), timestamp.toByte(),
        (ssrc ushr 24).toByte(), (ssrc ushr 16).toByte(), (ssrc ushr 8).toByte(), ssrc.toByte(),
    ) + payload

    fun ts(pid: Int, start: Boolean, cc: Int, bytes: ByteArray, flags: Int = 0): ByteArray {
        require(bytes.size in 1..184 && (flags == 0 || bytes.size <= 182))
        return ByteArray(188) { 0xff.toByte() }.apply {
            this[0] = 0x47
            this[1] = ((if (start) 0x40 else 0) or (pid ushr 8)).toByte()
            this[2] = pid.toByte()
            this[3] = ((if (bytes.size == 184) 0x10 else 0x30) or (cc and 15)).toByte()
            if (bytes.size != 184) {
                this[4] = (183 - bytes.size).toByte()
                if (bytes.size <= 182) this[5] = flags.toByte()
            }
            bytes.copyInto(this, size - bytes.size)
        }
    }

    fun tables(): ByteArray = pat() + pmt()

    fun pat(networkEntry: Boolean = false, pmtPid: Int = 0x100): ByteArray {
        val network = if (networkEntry) byteArrayOf(0, 0, 0xe0.toByte(), 0x10) else byteArrayOf()
        return ts(0, true, 0, byteArrayOf(
            0, 0x00, 0xb0.toByte(), (13 + network.size).toByte(), 0, 1, 0xc1.toByte(), 0, 0,
        ) + network + byteArrayOf(0, 1, (0xe0 or (pmtPid ushr 8)).toByte(), pmtPid.toByte(), 0, 0, 0, 0))
    }

    fun pmt(
        program: Int = 1,
        videoPid: Int = 0x101,
        audio: Boolean = true,
        cc: Int = 0,
        pmtPid: Int = 0x100,
    ): ByteArray {
        val lpcm = if (audio) byteArrayOf(0x83.toByte(), 0xe1.toByte(), 2, 0xf0.toByte(), 0) else byteArrayOf()
        return ts(pmtPid, true, cc, byteArrayOf(
            0, 0x02, 0xb0.toByte(), (18 + lpcm.size).toByte(), 0, program.toByte(), 0xc1.toByte(), 0, 0,
            0xe1.toByte(), videoPid.toByte(), 0xf0.toByte(), 0,
            0x1b, 0xe1.toByte(), videoPid.toByte(), 0xf0.toByte(), 0,
        ) + lpcm + ByteArray(4))
    }

    fun picture(cc: Int, value: Int, pid: Int = 0x101): ByteArray =
        ts(pid, true, cc, pes(byteArrayOf(0x65, value.toByte())))

    fun lpcm(
        firstCc: Int = 0,
        pts: ByteArray = byteArrayOf(),
        blocks: Int = 1,
        fill: Int? = null,
    ): ByteArray {
        val wire = byteArrayOf(0xa0.toByte(), blocks.toByte(), 0, 0x11) + ByteArray(320 * blocks) {
            (fill ?: it).toByte()
        }
        val pes = pes(wire, pts = pts).apply { this[3] = 0xbd.toByte() }
        return java.io.ByteArrayOutputStream().apply {
            for (start in pes.indices step 184) {
                write(ts(0x102, start == 0, firstCc + start / 184, pes.copyOfRange(start, minOf(start + 184, pes.size))))
            }
        }.toByteArray()
    }

    fun pes(bytes: ByteArray, unbounded: Boolean = false, pts: ByteArray = byteArrayOf()): ByteArray {
        val length = if (unbounded) 0 else 3 + pts.size + bytes.size
        return byteArrayOf(
            0, 0, 1, 0xe0.toByte(), (length ushr 8).toByte(), length.toByte(),
            0x80.toByte(), if (pts.isEmpty()) 0 else 0x80.toByte(), pts.size.toByte(),
        ) + pts + bytes
    }
}
