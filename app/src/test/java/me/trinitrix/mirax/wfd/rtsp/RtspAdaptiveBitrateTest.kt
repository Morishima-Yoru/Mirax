package me.trinitrix.mirax.wfd.rtsp

import com.google.common.truth.Truth.assertThat
import me.trinitrix.mirax.session.VideoMode
import org.junit.Test

/** Adaptive bitrate intent as observed by the RTSP pump and the source. */
class RtspAdaptiveBitrateTest {
    @Test
    fun decreaseRequiresExplicitPrePlayQueryAndNegotiatedRtcp() {
        val unsolicited = Peer()
        assertThat(unsolicited.query("wfd_video_formats")).contains("microsoft_max_bitrate: 20000000\r\n")
        unsolicited.startPlaying()
        assertThat(unsolicited.offer(1)).isFalse()
        unsolicited.query()
        assertThat(unsolicited.offer(2)).isFalse()
        assertThat(unsolicited.writes).isEmpty()

        for (serverPorts in listOf(null, "5000", "0-5001", "5000-5000", "5000-5001junk")) {
            val peer = Peer()
            peer.query()
            peer.startPlaying(serverPorts = serverPorts)
            assertThat(peer.offer(1)).isFalse()
            assertThat(peer.writes).isEmpty()
        }
        val noSession = Peer()
        noSession.query()
        noSession.startPlaying(sessionHeader = "")
        assertThat(noSession.session.snapshot.state).isEqualTo("ERROR")
        assertThat(noSession.offer(1)).isFalse()
        assertThat(noSession.writes).isEmpty()

        val peer = Peer()
        assertThat(peer.query()).contains("microsoft_max_bitrate: 20000000\r\n")
        assertThat(peer.offer(1)).isFalse()
        assertThat(peer.writes).isEmpty()
        peer.startPlaying()
        assertThat(peer.offer(2)).isTrue()
        val decrease = peer.writes.single()
        assertThat(decrease).startsWith("SET_PARAMETER rtsp://source.invalid/wfd1.0/streamid=0 RTSP/1.0\r\n")
        assertThat(decrease).contains("Session: mirax-session\r\n")
        assertThat(decrease).endsWith("\r\n\r\nmicrosoft_max_bitrate: 16000000\r\n")
        assertThat(peer.session.requestIdr()).isEmpty()
        peer.reply(decrease)
        assertThat(peer.session.requestIdr()).endsWith("\r\n\r\nwfd_idr_request\r\n")
    }

    @Test
    fun busyOrUnflushedDecreaseCanRetryOnlyFromNewFeedback() {
        val peer = Peer()
        peer.query()
        peer.startPlaying()

        val m13 = peer.session.requestIdr()
        assertThat(peer.offer(1)).isFalse()
        assertThat(peer.writes).isEmpty()
        peer.reply(m13)
        assertThat(peer.offer(1)).isFalse()
        assertThat(peer.writes).isEmpty()

        val m15 = peer.session.requestUibcEnable()
        assertThat(m15).endsWith("wfd_uibc_setting: enable\r\n")
        assertThat(peer.offer(2)).isFalse()
        peer.reply(m15)
        assertThat(peer.offer(2)).isFalse()
        assertThat(peer.writes).isEmpty()

        assertThat(peer.offer(3, flushed = false)).isFalse()
        assertThat(peer.writes.single()).endsWith("microsoft_max_bitrate: 16000000\r\n")
        val nextM13 = peer.session.requestIdr()
        assertThat(nextM13).endsWith("wfd_idr_request\r\n")
        peer.reply(nextM13)
        assertThat(peer.offer(3)).isFalse()
        assertThat(peer.writes).hasSize(1)

        assertThat(peer.offer(4)).isTrue()
        assertThat(peer.writes.last()).endsWith("microsoft_max_bitrate: 16000000\r\n")
    }

    @Test
    fun poorFeedbackDecreasesAtMostOncePerTwoSecondsAndStopsAtItsFloor() {
        for (touchEnabled in listOf(true, false)) {
            val peer = Peer(touchEnabled, if (touchEnabled) 18_000_000L else 6_000_000L)
            peer.query()
            peer.startPlaying()
            assertThat(peer.offer(1, fractionLost = 12, jitter = 1_799u)).isFalse()
            assertThat(peer.writes).isEmpty()

            assertThat(peer.offer(2, fractionLost = 13, jitter = 0u)).isTrue()
            val firstStep = if (touchEnabled) "14000000" else "2000000"
            assertThat(peer.writes.single()).endsWith("microsoft_max_bitrate: $firstStep\r\n")
            peer.reply(peer.writes.single())

            peer.nowMs = 1_999L
            assertThat(peer.offer(3)).isFalse()
            assertThat(peer.writes).hasSize(1)
            peer.nowMs = 2_000L
            assertThat(peer.offer(4)).isTrue()
            val floor = if (touchEnabled) "12000000" else "1000000"
            assertThat(peer.writes.last()).endsWith("microsoft_max_bitrate: $floor\r\n")
            peer.reply(peer.writes.last())

            peer.nowMs = 4_000L
            assertThat(peer.offer(5)).isFalse()
            assertThat(peer.writes).hasSize(2)
        }
    }

    @Test
    fun jitterOnlyFeedbackNeverLowersCapWhileLossRecordsTargetAndReason() {
        val telemetry = me.trinitrix.mirax.wfd.PlaybackTelemetry()
        val peer = Peer(telemetry = telemetry)
        peer.query()
        peer.startPlaying()
        assertThat(peer.offer(1, fractionLost = 0, jitter = 1_800u)).isFalse()
        assertThat(peer.writes).isEmpty()
        assertThat(telemetry.bitrateCapTargetBps).isEqualTo(0L)
        assertThat(telemetry.bitrateCapReason).isEqualTo("none")

        assertThat(peer.offer(2, fractionLost = 13, jitter = 0u)).isTrue()
        assertThat(peer.writes.single()).endsWith("microsoft_max_bitrate: 16000000\r\n")
        assertThat(telemetry.bitrateCapTargetBps).isEqualTo(16_000_000L)
        assertThat(telemetry.bitrateCapReason).isEqualTo("poor_loss")
        peer.reply(peer.writes.single())

        peer.nowMs = 2_000L
        assertThat(peer.offer(3, fractionLost = 0, jitter = 1_800u)).isFalse()
        assertThat(peer.writes).hasSize(1)
        assertThat(telemetry.bitrateCapTargetBps).isEqualTo(16_000_000L)
        assertThat(telemetry.bitrateCapReason).isEqualTo("poor_loss")
    }

    @Test
    fun recoveryNeedsSixFreshConsecutiveCleanIntervalsAndCannotExceedM3() {
        val peer = Peer(ceiling = 14_500_000L)
        peer.query()
        peer.startPlaying()
        assertThat(peer.offer(1)).isTrue()
        peer.reply(peer.writes.single())

        fun clean(
            ordinal: Long,
            epoch: Long = 1L,
            loss: Int = 2,
            jitter: UInt = 720u,
            ageMs: Long = 0L,
            complete: Boolean = true,
        ) {
            peer.nowMs += 500L
            assertThat(peer.offer(ordinal, loss, jitter, epoch = epoch, ageMs = ageMs, complete = complete)).isFalse()
        }

        peer.nowMs = 2_000L
        for (ordinal in 2L..6L) clean(ordinal)
        clean(7, loss = 3)
        for (ordinal in 8L..12L) clean(ordinal)
        clean(13, jitter = 721u)
        for (ordinal in 14L..18L) clean(ordinal)
        peer.nowMs += 1_000L
        clean(19, ageMs = 1_001L)
        for (ordinal in 20L..24L) clean(ordinal)
        clean(25, complete = false)
        for (ordinal in 26L..30L) clean(ordinal)
        for (ordinal in 31L..35L) clean(ordinal, epoch = 2)
        clean(35, epoch = 2)
        clean(34, epoch = 2)
        clean(36)
        clean(36, epoch = 2, ageMs = -1L)
        assertThat(peer.writes).hasSize(1)

        clean(36, epoch = 2, ageMs = 1_000L)
        assertThat(peer.writes).hasSize(2)
        assertThat(peer.writes.last()).endsWith("microsoft_max_bitrate: 13000000\r\n")
        peer.reply(peer.writes.last())
        for (ordinal in 37L..42L) clean(ordinal, epoch = 2)
        assertThat(peer.writes.last()).endsWith("microsoft_max_bitrate: 14000000\r\n")
        peer.reply(peer.writes.last())
        for (ordinal in 43L..48L) clean(ordinal, epoch = 2)
        assertThat(peer.writes.last()).endsWith("microsoft_max_bitrate: 14500000\r\n")
        peer.reply(peer.writes.last())
        for (ordinal in 49L..54L) clean(ordinal, epoch = 2)
        assertThat(peer.writes).hasSize(4)
        assertThat(peer.query()).contains("microsoft_max_bitrate: 14500000\r\n")
    }

    @Test
    fun bitrateRejectionDisablesOnlyBitrateAndReleasesDeferredPause() {
        val peer = Peer()
        peer.query()
        peer.startPlaying()
        assertThat(peer.offer(1)).isTrue()
        val decrease = peer.writes.single()
        assertThat(peer.trigger("PAUSE")).containsExactly(
            "RTSP/1.0 200 OK\r\nCSeq: 32\r\nSession: mirax-session\r\n\r\n",
        )

        val released = peer.reply(decrease, "451 Parameter Not Understood")
        assertThat(released).hasSize(1)
        val pause = released.single()
        assertThat(pause).startsWith("PAUSE ")
        assertThat(peer.session.snapshot.state).isEqualTo("PLAYING")
        assertThat(peer.session.snapshot.terminalFailure).isNull()

        peer.reply(pause)
        val play = peer.trigger("PLAY").last()
        peer.reply(peer.reply(play).single())
        val role = peer.session.requestLatencyMode("low")
        assertThat(role).endsWith("microsoft_latency_management_capability: low\r\n")
        peer.reply(role)
        peer.nowMs = 2_000L
        assertThat(peer.offer(2)).isFalse()
        assertThat(peer.writes).hasSize(1)
    }

    @Test
    fun bitrateDeadlineReleasesDeferredPauseOnIdleAndUnrelatedTraffic() {
        val unrelated = "RTSP/1.0 200 OK\r\nCSeq: 90\r\n\r\n"
        for (idle in listOf(true, false)) {
            val peer = Peer()
            peer.query()
            peer.startPlaying()
            assertThat(peer.offer(1)).isTrue()
            val decrease = peer.writes.single()
            assertThat(peer.trigger("PAUSE")).containsExactly(
                "RTSP/1.0 200 OK\r\nCSeq: 32\r\nSession: mirax-session\r\n\r\n",
            )

            for (time in listOf(100L, 300L, 499L)) {
                peer.nowMs = time
                assertThat(if (idle) peer.session.tick() else peer.session.handle(unrelated)).isEmpty()
            }
            peer.nowMs = 500L
            val released = if (idle) peer.session.tick() else peer.session.handle(unrelated)
            assertThat(released).hasSize(1)
            val pause = released.single()
            assertThat(pause).startsWith("PAUSE ")
            assertThat(peer.session.snapshot.state).isEqualTo("PLAYING")
            assertThat(peer.session.snapshot.terminalFailure).isNull()
            assertThat(peer.reply(decrease)).isEmpty()
            assertThat(peer.session.tick()).isEmpty()

            peer.reply(pause)
            peer.reply(peer.reply(peer.trigger("PLAY").last()).single())
            peer.nowMs = 2_000L
            assertThat(peer.offer(2)).isFalse()
            assertThat(peer.writes).hasSize(1)
        }
    }

    @Test
    fun rejectedRequestsAfterBitrateDeadlineDoNotReleaseDeferredPause() {
        val peer = Peer()
        peer.query()
        peer.startPlaying()
        assertThat(peer.offer(1)).isTrue()
        assertThat(peer.trigger("PAUSE")).hasSize(1)
        peer.nowMs = 500L

        assertThat(peer.session.handle("OPTIONS * RTSP/1.0\r\n\r\n").single())
            .contains("400 Bad Request")
        assertThat(
            peer.session.handle(
                "SET_PARAMETER rtsp://source.invalid/wfd1.0 RTSP/1.0\r\nCSeq: 71\r\n\r\n" +
                    "microsoft_custom_video_formats: none\r\n",
            ).single(),
        ).contains("451 Parameter Not Understood")
        assertThat(peer.session.handle("ANNOUNCE * RTSP/1.0\r\nCSeq: 72\r\n\r\n").single())
            .contains("501 Not Implemented")

        val released = peer.session.tick()
        assertThat(released).hasSize(1)
        assertThat(released.single()).startsWith("PAUSE ")
        assertThat(peer.session.snapshot.state).isEqualTo("PLAYING")
    }

    @Test
    fun missingCseqResponseAfterBitrateDeadlineCancelsDeferredTrigger() {
        val peer = Peer()
        peer.query()
        peer.startPlaying()
        assertThat(peer.offer(1)).isTrue()
        assertThat(peer.trigger("PAUSE")).hasSize(1)
        peer.nowMs = 500L

        assertThat(peer.session.handle("RTSP/1.0 200 OK\r\n\r\n")).isEmpty()
        assertThat(peer.session.snapshot.state).isEqualTo("ERROR")
        assertThat(peer.session.tick()).isEmpty()
        assertThat(peer.session.snapshot.state).isEqualTo("ERROR")
    }

    private class Peer(
        touchEnabled: Boolean = true,
        ceiling: Long = 20_000_000L,
        telemetry: me.trinitrix.mirax.wfd.PlaybackTelemetry? = null,
    ) {
        var nowMs = 0L
        val writes = mutableListOf<String>()
        val session = VideoMode(1920, 1080, 60).let { mode ->
            RtspSinkSession(
                WfdCapabilityTable(setOf(mode), mode, "Mirax", touchEnabled, maxBitrateBps = ceiling),
                clockMs = { nowMs },
                telemetry = telemetry,
            )
        }

        fun query(field: String = "microsoft_max_bitrate"): String =
            session.handle(message("GET_PARAMETER", 30, "$field\r\n")).single()

        fun startPlaying(serverPorts: String? = "5000-5001", sessionHeader: String = "Session: mirax-session\r\n") {
            val setup = session.handle(message(
                "SET_PARAMETER", 31,
                "wfd_video_formats: 00 00 02 40 00000100 00000000 00000000 00 0000 0000 00 none none\r\n" +
                    "wfd_presentation_URL: rtsp://source.invalid/wfd1.0/streamid=0 none\r\n" +
                    "wfd_uibc_capability: input_category_list=HIDC; hidc_cap_list=MultiTouch/USB; port=50010\r\n" +
                    "wfd_trigger_method: SETUP\r\n",
            )).last()
            val transport = "Transport: RTP/AVP/UDP;unicast" +
                (serverPorts?.let { ";server_port=$it" } ?: "") + "\r\n"
            val playReplies = reply(setup, headers = sessionHeader + transport)
            if (playReplies.isEmpty()) return
            val play = playReplies.single()
            val startupIdr = reply(play).single()
            reply(startupIdr)
        }

        fun offer(
            ordinal: Long,
            fractionLost: Int = 13,
            jitter: UInt = 0u,
            flushed: Boolean = true,
            epoch: Long = 1L,
            ageMs: Long = 0L,
            complete: Boolean = true,
        ): Boolean = session.offerFeedback(
            RtcpReporter.Feedback(epoch, ordinal, (nowMs - ageMs) * 1_000_000L, complete, jitter, fractionLost),
            nowMs * 1_000_000L,
        ) { wire ->
            writes.add(wire)
            flushed
        }

        fun trigger(method: String): List<String> =
            session.handle(message("SET_PARAMETER", 32, "wfd_trigger_method: $method\r\n"))

        fun reply(request: String, status: String = "200 OK", headers: String = ""): List<String> {
            val cseq = request.lineSequence().single { it.startsWith("CSeq: ") }
            return session.handle("RTSP/1.0 $status\r\n$cseq\r\n$headers\r\n")
        }

        private fun message(method: String, cseq: Int, body: String): String =
            "$method rtsp://source.invalid/wfd1.0 RTSP/1.0\r\nCSeq: $cseq\r\n\r\n$body"
    }
}
