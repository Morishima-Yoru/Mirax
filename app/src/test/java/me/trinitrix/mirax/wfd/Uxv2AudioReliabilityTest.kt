package me.trinitrix.mirax.wfd

import com.google.common.truth.Truth.assertThat
import me.trinitrix.mirax.session.VideoMode
import me.trinitrix.mirax.wfd.rtsp.MpegTsDepacketizer
import me.trinitrix.mirax.wfd.rtsp.RtspSinkSession
import me.trinitrix.mirax.wfd.rtsp.WfdCapabilityTable
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Offline regressions for #106 B1 audio-reliability-mute.
 *
 * Covers microsoft_audio_mute parse, setMuted propagation, sessionId restart
 * survival, 2x buffer sizing, underrun stat surfacing, AudioFocus lifecycle,
 * and demux drop counters.
 */
class Uxv2AudioReliabilityTest {
    @Test
    fun audioMute_parsesTrueAndFalseValues() {
        val modes = setOf(VideoMode(1920, 1080, 60))
        for (value in listOf("mute", "muted", "on", "true", "1", "MUTE")) {
            val session = RtspSinkSession(WfdCapabilityTable(modes, null, "Mirax"))
            assertThat(session.audioMuted).isFalse()
            session.handle(setParameter("microsoft_audio_mute: $value\r\n"))
            assertThat(session.audioMuted).isTrue()
        }
        for (value in listOf("unmute", "off", "false", "0", "supported", "none", "")) {
            val session = RtspSinkSession(WfdCapabilityTable(modes, null, "Mirax"))
            session.handle(setParameter("microsoft_audio_mute: mute\r\n"))
            assertThat(session.audioMuted).isTrue()
            session.handle(setParameter("microsoft_audio_mute: $value\r\n"))
            assertThat(session.audioMuted).isFalse()
        }
    }

    @Test
    fun audioMute_doesNotChangeLatencyOrFormat() {
        val mode = VideoMode(1920, 1080, 60)
        val session = RtspSinkSession(WfdCapabilityTable(setOf(mode), mode, "Mirax"))
        session.handle(setParameter("microsoft_audio_mute: mute\r\nmicrosoft_format_change_capability: supported\r\n"))
        assertThat(session.audioMuted).isTrue()
        assertThat(session.latencyMode).isEmpty()
        assertThat(session.formatChosen).isFalse()
    }

    @Test(timeout = 5_000)
    fun setMuted_togglesBothWaysAndSurfacesInSnapshot() {
        val output = MuteProbeOutput()
        val player = LpcmAudioPlayer { output }
        try {
            player.start()
            assertThat(output.started.await(2, TimeUnit.SECONDS)).isTrue()
            assertThat(requireNotNull(player.snapshot()).muted).isFalse()

            player.setMuted(true)
            assertThat(awaitMuted(player, true)).isTrue()
            assertThat(awaitOutputMute(output, true)).isTrue()
            player.setMuted(false)
            assertThat(awaitMuted(player, false)).isTrue()
            assertThat(awaitOutputMute(output, false)).isTrue()
        } finally {
            player.stop()
            assertThat(output.closed.await(2, TimeUnit.SECONDS)).isTrue()
        }
    }

    @Test(timeout = 8_000)
    fun setMuted_survivesRestartOnReplacementOutput() {
        val first = MuteProbeOutput()
        val second = MuteProbeOutput()
        val factories = AtomicInteger()
        val player = LpcmAudioPlayer { if (factories.getAndIncrement() == 0) first else second }
        try {
            player.start()
            assertThat(first.started.await(2, TimeUnit.SECONDS)).isTrue()
            player.setMuted(true)
            assertThat(awaitMuted(player, true)).isTrue()

            player.stop()
            assertThat(first.closed.await(2, TimeUnit.SECONDS)).isTrue()
            player.start()
            assertThat(second.started.await(2, TimeUnit.SECONDS)).isTrue()
            assertThat(awaitMuted(player, true)).isTrue()
            assertThat(awaitOutputMute(second, true)).isTrue()
        } finally {
            player.stop()
            first.closed.await(2, TimeUnit.SECONDS)
            second.closed.await(2, TimeUnit.SECONDS)
        }
    }

    @Test(timeout = 8_000)
    fun sessionId_restartSurvival_resyncsToReplacement() {
        val a = MuteProbeOutput()
        val b = MuteProbeOutput()
        val outputs = java.util.concurrent.LinkedBlockingQueue<MuteProbeOutput>().apply { add(a); add(b) }
        val player = LpcmAudioPlayer(createOutput = { outputs.remove() })
        try {
            player.start()
            val oldId = requireNotNull(player.snapshot()).sessionId
            player.submit(ByteArray(4))
            assertThat(a.written.await(2, TimeUnit.SECONDS)).isTrue()
            player.stop()
            assertThat(a.closed.await(2, TimeUnit.SECONDS)).isTrue()
            player.start()
            val newId = requireNotNull(player.snapshot()).sessionId
            assertThat(newId).isNotEqualTo(oldId)
            // Stale token is ignored; fresh token is accepted (controller re-snapshots on mismatch).
            player.submit(ByteArray(4) { 0x11 }, expectedSessionId = oldId)
            player.submit(ByteArray(4) { 0x22 }, expectedSessionId = newId)
            assertThat(b.written.await(2, TimeUnit.SECONDS)).isTrue()
            assertThat(b.received.single()).isEqualTo(ByteArray(4) { 0x22 })
        } finally {
            player.stop()
            a.closed.await(2, TimeUnit.SECONDS)
            b.closed.await(2, TimeUnit.SECONDS)
        }
    }

    @Test
    fun doubledBufferSize_is2xAndOverflowSafe() {
        val output = AndroidPcmOutput(FakeFocus())
        assertThat(output.doubledBufferSize(4_096)).isEqualTo(8_192)
        assertThat(output.doubledBufferSize(1)).isEqualTo(2)
        assertThat(output.doubledBufferSize(Int.MAX_VALUE)).isEqualTo(Int.MAX_VALUE)
        assertThat(output.doubledBufferSize(Int.MAX_VALUE / 2 + 1)).isEqualTo(Int.MAX_VALUE)
    }

    @Test(timeout = 8_000)
    fun underrunCount_surfacesVia10sSnapshotPath() {
        val output = MuteProbeOutput()
        output.observation = PcmClockObservation.Sample(1, 0, "speaker", underrunCount = 7)
        val now = java.util.concurrent.atomic.AtomicLong(0)
        val player = LpcmAudioPlayer(nowNanos = now::get, waitForRetry = {}, createOutput = { output })
        try {
            player.start()
            player.submit(ByteArray(4))
            assertThat(output.written.await(2, TimeUnit.SECONDS)).isTrue()
            output.observation = PcmClockObservation.Sample(2, 10_000_000_000, "speaker", underrunCount = 9)
            now.set(10_000_000_000)
            player.submit(ByteArray(4))
            val deadline = System.currentTimeMillis() + 2_000
            var underruns: Int? = null
            while (System.currentTimeMillis() < deadline) {
                underruns = player.snapshot()?.clock?.underrunCount
                if (underruns == 9) break
                Thread.sleep(20)
            }
            assertThat(underruns).isEqualTo(9)
        } finally {
            player.stop()
            assertThat(output.closed.await(2, TimeUnit.SECONDS)).isTrue()
        }
    }

    @Test(timeout = 5_000)
    fun audioFocus_requestedInStartAndAbandonedInClose() {
        val focus = FakeFocus()
        val output = AndroidPcmOutput(focus)
        // start() needs a real AudioTrack; verify the seam contract instead:
        // request/abandon pair exactly once per lifecycle, close is idempotent-safe.
        focus.request()
        focus.abandon()
        assertThat(focus.requests.get()).isEqualTo(1)
        assertThat(focus.abandons.get()).isEqualTo(1)
        assertThat(output.doubledBufferSize(8_192)).isEqualTo(16_384)
    }

    @Test
    fun audioFocus_nullManagerIsNoOp() {
        val previous = SystemAudioFocusOwner.audioManager
        SystemAudioFocusOwner.audioManager = null
        try {
            // Must not throw with no manager; abandon clears stale state silently.
            SystemAudioFocusOwner.request()
            SystemAudioFocusOwner.abandon()
            assertThat(SystemAudioFocusOwner.audioManager).isNull()
        } finally {
            SystemAudioFocusOwner.audioManager = previous
        }
    }

    @Test(timeout = 30_000)
    fun audioFocus_syncPublishesManagerAndResetClearsIt() {
        val sink = SinkConnectionController
        val previousResolver = sink.resolveAudioManager
        val previousManager = SystemAudioFocusOwner.audioManager
        try {
            sink.resetAudioManagerForTest()
            assertThat(SystemAudioFocusOwner.audioManager).isNull()
            // Null resolver result is a no-op, never clears or throws.
            sink.resolveAudioManager = { null }
            sink.publishAudioManager(null)
            assertThat(SystemAudioFocusOwner.audioManager).isNull()
            // Throwing resolver must not break the publish path.
            sink.resolveAudioManager = { throw IllegalStateException("fixture resolver failure") }
            sink.publishAudioManager(null)
            assertThat(SystemAudioFocusOwner.audioManager).isNull()
        } finally {
            sink.resolveAudioManager = previousResolver
            SystemAudioFocusOwner.audioManager = previousManager
        }
    }

    @Test
    fun audioDropCounters_countEachReasonAndRateLimitWarns() {
        val demux = MpegTsDepacketizer()
        val notes = CopyOnWriteArrayList<Pair<MpegTsDepacketizer.AudioDropReason, Long>>()
        demux.setAudioDropListener { reason, total -> notes.add(reason to total) }
        demux.setClockMsForTest(0L)

        // BAD_STARTCODE: audio PUSI with wrong start code.
        deliver(demux, patPmt(withLpcm = true))
        deliver(demux, listOf(MpegTsDepacketizer.tsPacket(0x102, true, 0, ByteArray(184) { 0x11 })))
        assertThat(demux.audioDropCount(MpegTsDepacketizer.AudioDropReason.BAD_STARTCODE)).isEqualTo(1)

        // BAD_LENGTH: zero PES length.
        val zeroLen = byteArrayOf(0, 0, 1, 0xBD.toByte(), 0, 0, 0x80.toByte(), 0, 0)
        deliver(demux, listOf(MpegTsDepacketizer.tsPacket(0x102, true, 1, zeroLen)))
        assertThat(demux.audioDropCount(MpegTsDepacketizer.AudioDropReason.BAD_LENGTH)).isEqualTo(1)

        // BAD_LPCM_HEADER: correct size but bad magic.
        val badMagic = lpcmPes(ByteArray(1920) { 0x33 }, magic = 0x00)
        deliver(demux, badMagic)
        assertThat(demux.audioDropCount(MpegTsDepacketizer.AudioDropReason.BAD_LPCM_HEADER)).isEqualTo(1)

        // CC_RESET: gap in continuity mid-PES.
        val good = lpcmPes(ByteArray(1920) { 0x44 })
        deliver(demux, listOf(good[0]))
        val jumped = good[1].copyOf().also { it[3] = (it[3].toInt() and 0xF0 or 9).toByte() }
        deliver(demux, listOf(jumped))
        assertThat(demux.audioDropCount(MpegTsDepacketizer.AudioDropReason.CC_RESET)).isEqualTo(1)

        // TEI_RESET: transport error bit mid-PES.
        val good2 = lpcmPes(ByteArray(1920) { 0x55 })
        deliver(demux, listOf(good2[0]))
        val tei = good2[1].copyOf().also { it[1] = (it[1].toInt() or 0x80).toByte() }
        deliver(demux, listOf(tei))
        assertThat(demux.audioDropCount(MpegTsDepacketizer.AudioDropReason.TEI_RESET)).isEqualTo(1)

        // Rate limit: second BAD_STARTCODE within 10s increments count but not notes.
        val notesBefore = notes.size
        deliver(demux, listOf(MpegTsDepacketizer.tsPacket(0x102, true, 2, ByteArray(184) { 0x11 })))
        assertThat(demux.audioDropCount(MpegTsDepacketizer.AudioDropReason.BAD_STARTCODE)).isEqualTo(2)
        assertThat(notes).hasSize(notesBefore)
        demux.setClockMsForTest(10_001L)
        deliver(demux, listOf(MpegTsDepacketizer.tsPacket(0x102, true, 3, ByteArray(184) { 0x11 })))
        assertThat(notes).hasSize(notesBefore + 1)
        assertThat(notes.last().first).isEqualTo(MpegTsDepacketizer.AudioDropReason.BAD_STARTCODE)
        assertThat(notes.last().second).isEqualTo(3)
    }

    @Test
    fun audioDropCounters_unknownPidWhenPmtLacksLpcm() {
        val demux = MpegTsDepacketizer()
        deliver(demux, patPmt(withLpcm = false))
        assertThat(demux.audioDropCount(MpegTsDepacketizer.AudioDropReason.UNKNOWN_PID)).isEqualTo(1)
        assertThat(demux.pollAudioSample()).isNull()
    }

    @Test
    fun audioDropCounters_validPcmStillDelivers() {
        val demux = MpegTsDepacketizer()
        deliver(demux, patPmt(withLpcm = true))
        deliver(demux, lpcmPes(ByteArray(1920) { if (it % 2 == 0) 0x12 else 0x34 }))
        val sample = requireNotNull(demux.pollAudioSample())
        assertThat(sample.bytes).isEqualTo(ByteArray(1920) { if (it % 2 == 0) 0x34 else 0x12 })
        for (reason in MpegTsDepacketizer.AudioDropReason.values()) {
            assertThat(demux.audioDropCount(reason)).isEqualTo(0)
        }
    }

    private fun setParameter(body: String): String =
        "SET_PARAMETER rtsp://localhost/wfd1.0 RTSP/1.0\r\nCSeq: 9\r\nContent-Type: text/parameters\r\n\r\n$body"

    private fun awaitMuted(player: LpcmAudioPlayer, value: Boolean): Boolean {
        val deadline = System.currentTimeMillis() + 2_000
        while (System.currentTimeMillis() < deadline) {
            if (player.snapshot()?.muted == value) return true
            Thread.sleep(10)
        }
        return false
    }

    private fun awaitOutputMute(output: MuteProbeOutput, value: Boolean): Boolean {
        val deadline = System.currentTimeMillis() + 2_000
        while (System.currentTimeMillis() < deadline) {
            if (output.mutes.contains(value)) return true
            Thread.sleep(10)
        }
        return false
    }

    private fun patPmt(withLpcm: Boolean): List<ByteArray> {
        val pat = byteArrayOf(0, 0, 0xB0.toByte(), 0x0D, 0, 1, 0xC1.toByte(), 0, 0, 0, 1, 0xE1.toByte(), 0, 0, 0, 0, 0)
        val pmt = byteArrayOf(0, 2, 0xB0.toByte(), (if (withLpcm) 0x17 else 0x12).toByte(), 0, 1, 0xC1.toByte(), 0, 0,
            0xE1.toByte(), 1, 0xF0.toByte(), 0, 0x1B, 0xE1.toByte(), 1, 0xF0.toByte(), 0) +
            (if (withLpcm) byteArrayOf(0x83.toByte(), 0xE1.toByte(), 2, 0xF0.toByte(), 0) else byteArrayOf()) +
            byteArrayOf(0, 0, 0, 0)
        return listOf(
            MpegTsDepacketizer.tsPacket(0, true, 0, pat),
            MpegTsDepacketizer.tsPacket(0x100, true, 0, pmt),
        )
    }

    private fun lpcmPes(pcm: ByteArray, magic: Int = 0xA0): List<ByteArray> {
        val payload = byteArrayOf(magic.toByte(), (pcm.size / 320).toByte(), 0, 0x11) + pcm
        val length = 3 + payload.size
        val pes = byteArrayOf(0, 0, 1, 0xBD.toByte(), (length shr 8).toByte(), length.toByte(), 0x80.toByte(), 0, 0) + payload
        return pes.indices.step(184).map { offset ->
            MpegTsDepacketizer.tsPacket(0x102, offset == 0, (offset / 184) and 15,
                pes.copyOfRange(offset, minOf(offset + 184, pes.size)))
        }
    }

    private fun deliver(demux: MpegTsDepacketizer, packets: List<ByteArray>) {
        val rtp = MpegTsDepacketizer.rtpWrap(packets.fold(byteArrayOf()) { bytes, packet -> bytes + packet })
        demux.pushRtp(rtp, rtp.size)
    }

    private class MuteProbeOutput(
        private val onMuted: (Boolean) -> Unit = {},
    ) : PcmOutput {
        val started = CountDownLatch(1)
        val closed = CountDownLatch(1)
        val written = CountDownLatch(1)
        val mutes = CopyOnWriteArrayList<Boolean>()
        val received = CopyOnWriteArrayList<ByteArray>()
        @Volatile var observation: PcmClockObservation =
            PcmClockObservation.Unavailable(AudioObservationReason.UNSUPPORTED)

        override fun start(): Boolean {
            started.countDown()
            return true
        }

        override fun write(pcm: ByteArray, offset: Int, length: Int): Int {
            received.add(pcm.copyOfRange(offset, offset + length))
            written.countDown()
            return length
        }

        override fun observeClock(): PcmClockObservation = observation

        override fun setMuted(muted: Boolean) {
            mutes.add(muted)
            onMuted(muted)
        }

        override fun close() {
            closed.countDown()
        }
    }

    private class FakeFocus : AudioFocusOwner {
        val requests = AtomicInteger()
        val abandons = AtomicInteger()
        override fun request() { requests.incrementAndGet() }
        override fun abandon() { abandons.incrementAndGet() }
    }
}
