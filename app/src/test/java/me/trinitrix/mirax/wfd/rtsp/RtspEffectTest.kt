package me.trinitrix.mirax.wfd.rtsp

import com.google.common.truth.Truth.assertThat
import me.trinitrix.mirax.session.VideoMode
import me.trinitrix.mirax.wfd.PlaybackLatencyRole
import me.trinitrix.mirax.wfd.UibcPackets
import org.junit.Test

/** Verifies ordered effects produced by sink RTSP transitions. */
class RtspEffectTest {
    private val mode = VideoMode(1600, 1000, 60)

    private fun newSession(now: () -> Long = { 0L }): RtspSinkSession =
        RtspSinkSession(WfdCapabilityTable(setOf(mode), mode, "Mirax", touchEnabled = true), clockMs = now)

    private fun request(method: String, cseq: Int, body: String = ""): String {
        val content = if (body.isEmpty()) {
            ""
        } else {
            "Content-Type: text/parameters\r\n" +
                "Content-Length: ${body.toByteArray(Charsets.US_ASCII).size}\r\n"
        }
        return "$method rtsp://localhost/wfd1.0 RTSP/1.0\r\nCSeq: $cseq\r\n$content\r\n$body"
    }

    private fun reply(request: String, headers: String = ""): String {
        val cseq = request.lineSequence().single { it.startsWith("CSeq: ") }
        return "RTSP/1.0 200 OK\r\n$cseq\r\n$headers\r\n"
    }

    @Test
    fun parameterTransition_emitsOrderedEffectsAndAcceptedMode() {
        val session = newSession()
        val body = "wfd_uibc_capability: input_category_list=HIDC; hidc_cap_list=SingleTouch/USB; port=50010\r\n" +
            "wfd_uibc_setting: enable\r\n" +
            "microsoft_latency_management_capability: high\r\n" +
            "microsoft_audio_mute: mute\r\n" +
            "microsoft_custom_video_formats: 0640 03E8 003C\r\n"
        val outcome = session.handle(request("SET_PARAMETER", 4, body))

        assertThat(outcome).containsExactly("RTSP/1.0 200 OK\r\nCSeq: 4\r\n\r\n")
        assertThat(outcome.acceptedMode).isEqualTo(mode)
        assertThat(outcome.effects).containsExactly(
            RtspEffect.AudioMuteChanged(true),
            RtspEffect.ModeSelected(mode),
            RtspEffect.LatencyRoleChanged(PlaybackLatencyRole.HIGH),
            RtspEffect.UibcChanged(RtspUibcState(50010, UibcPackets.HID_SINGLE_TOUCH, emptySet(), true)),
        ).inOrder()

        val repeated = session.handle(
            request("SET_PARAMETER", 5, "microsoft_custom_video_formats: 0640 03E8 003C\r\n"),
        )
        assertThat(repeated.acceptedMode).isEqualTo(mode)
        assertThat(repeated.effects).isEmpty()
    }

    @Test
    fun playAndPause_emitLifecycleEffectsWithNegotiatedPorts() {
        val session = newSession()
        val options = session.handle(request("OPTIONS", 1)).last()
        session.handle(reply(options))

        val setup = session.handle(
            request(
                "SET_PARAMETER",
                48,
                "microsoft_custom_video_formats: 0640 03E8 003C\r\n" +
                    "wfd_presentation_URL: rtsp://source.invalid/wfd1.0/streamid=0 none\r\n" +
                    "wfd_client_rtp_ports: RTP/AVP/UDP;unicast 19001 0 mode=play\r\n" +
                    "wfd_trigger_method: SETUP\r\n",
            ),
        ).last()
        assertThat(setup).startsWith("SETUP rtsp://source.invalid/wfd1.0/streamid=0 RTSP/1.0\r\n")
        val play = session.handle(
            reply(
                setup,
                "Session: mirax-session;timeout=30\r\n" +
                    "Transport: RTP/AVP/UDP;unicast;client_port=19001-19002;server_port=5000-5001\r\n",
            ),
        ).single()
        assertThat(play).startsWith("PLAY ")

        val started = session.handle(reply(play))
        assertThat(started.single()).endsWith("wfd_idr_request\r\n")
        assertThat(started.effects).containsExactly(
            RtspEffect.PlaybackStarted(mode, 19001, 19002, 5001, PlaybackLatencyRole.NORMAL),
        )
        assertThat(session.handle(reply(started.single())).effects).isEmpty()

        val pause = session.handle(
            request("SET_PARAMETER", 60, "wfd_trigger_method: PAUSE\r\n"),
        ).last()
        assertThat(pause).startsWith("PAUSE ")
        val paused = session.handle(reply(pause))
        assertThat(paused.effects).containsExactly(RtspEffect.PlaybackPaused)
    }

    @Test
    fun exchangeTimeoutTick_carriesTimeoutFailureEffect() {
        var now = 0L
        val session = newSession { now }
        session.handle(request("OPTIONS", 1))
        now = 5_000L

        val outcome = session.tick()

        assertThat(outcome.replies).isEmpty()
        assertThat(outcome.effects).containsExactly(
            RtspEffect.SessionEnded(RtspEndReason.ERROR, RtspFailure.Timeout("OPTIONS", 1)),
        )
    }

    @Test
    fun boundModeDecision_reportsOnlyRealModeChanges() {
        val alternate = VideoMode(1600, 1000, 30)
        val session = RtspSinkSession(WfdCapabilityTable(setOf(mode, alternate), mode, "Mirax"), clockMs = { 0L })
        val options = session.handle(request("OPTIONS", 1)).last()
        session.handle(reply(options))
        val setup = session.handle(
            request(
                "SET_PARAMETER",
                48,
                "wfd_presentation_URL: rtsp://source.invalid/wfd1.0/streamid=0 none\r\n" +
                    "wfd_trigger_method: SETUP\r\n",
            ),
        ).last()
        val play = session.handle(reply(setup, "Session: s;timeout=30\r\n")).single()
        val started = session.handle(reply(play))
        session.handle(reply(started.single()))

        val accepted = session.acceptsAvcPictureMode(alternate)

        assertThat(accepted.accepted).isTrue()
        assertThat(accepted.effect).isEqualTo(RtspEffect.ModeSelected(alternate))
        val unchanged = session.acceptsAvcPictureMode(alternate)
        assertThat(unchanged.accepted).isTrue()
        assertThat(unchanged.effect).isNull()
    }
}
