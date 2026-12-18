package me.trinitrix.mirax.wfd.rtsp

import com.google.common.truth.Truth.assertThat
import me.trinitrix.mirax.session.VideoMode
import me.trinitrix.mirax.wfd.UibcPackets
import org.junit.Test

/** RTSP slot ownership observed through messages, requests, and an injected clock. */
class RtspTransactionTest {
    @Test
    fun sourceKeepAliveTimeoutExpiresPlayingSessionAtNegotiatedOrDefaultLimit() {
        for ((headers, timeoutMs) in listOf(
            "Session: mirax-session;timeout=10\r\n" to 10_000L,
            "Session: mirax-session\r\n" to 60_000L,
        )) {
            var now = 0L
            val session = newSession { now }
            val play = startPlay(session, setupHeaders = headers)
            val startupIdr = session.handle(reply(play)).single()
            session.handle(reply(startupIdr))
            assertThat(session.state).isEqualTo("PLAYING")

            now = timeoutMs - 1
            assertThat(session.tick()).isEmpty()
            assertThat(session.state).isEqualTo("PLAYING")
            val keepAlive = session.handle(
                "GET_PARAMETER rtsp://localhost/wfd1.0 RTSP/1.0\r\n" +
                    "CSeq: 80\r\nSession: mirax-session\r\n\r\n",
            ).single()
            assertThat(keepAlive).contains("Session: mirax-session\r\n")

            now = timeoutMs * 2 - 2
            assertThat(session.tick()).isEmpty()
            assertThat(session.state).isEqualTo("PLAYING")
            now = timeoutMs * 2 - 1
            assertThat(session.tick()).isEmpty()
            assertThat(session.state).isEqualTo("ERROR")
            assertThat(session.terminalFailure).isNull()
        }

        var now = 0L
        val session = newSession { now }
        val play = startPlay(session)
        val startupIdr = session.handle(reply(play)).single()
        session.handle(reply(startupIdr))
        now = 29_999L
        assertThat(session.handle("GET_PARAMETER rtsp://localhost/wfd1.0 RTSP/1.0\r\nCSeq: 81\r\n\r\n"))
            .hasSize(1)
        assertThat(session.state).isEqualTo("PLAYING")
        now = 59_999L
        assertThat(session.handle("GET_PARAMETER rtsp://localhost/wfd1.0 RTSP/1.0\r\nCSeq: 82\r\n\r\n"))
            .isEmpty()
        assertThat(session.state).isEqualTo("ERROR")
    }

    @Test
    fun malformedCseqUnknownMethodAndInvalidM4AreRejected() {
        val session = newSession()
        val initial = session.handle("OPTIONS * RTSP/1.0\r\n\r\n").single()
        assertThat(initial).startsWith("RTSP/1.0 400 Bad Request\r\n\r\n")
        assertThat(session.state).isEqualTo("INIT")

        val unknown = session.handle("ANNOUNCE * RTSP/1.0\r\nCSeq: 5\r\n\r\n").single()
        assertThat(unknown).startsWith("RTSP/1.0 501 Not Implemented\r\nCSeq: 5\r\n")
        val lowercase = session.handle("options * RTSP/1.0\r\nCSeq: 6\r\n\r\n").single()
        assertThat(lowercase).startsWith("RTSP/1.0 501 Not Implemented\r\nCSeq: 6\r\n")
        assertThat(session.state).isEqualTo("INIT")

        val invalidVideo = session.handle(
            "SET_PARAMETER rtsp://localhost/wfd1.0 RTSP/1.0\r\nCSeq: 7\r\n\r\n" +
                "wfd_video_formats: 00 00 02 40 00000100 00000000 00000000 00 0000 0000 00 none none\r\n" +
                "wfd_presentation_URL: rtsp://source.invalid/wfd1.0/streamid=0 none\r\n" +
                "wfd_trigger_method: SETUP\r\n",
        ).single()
        assertThat(invalidVideo).startsWith("RTSP/1.0 451 Parameter Not Understood\r\nCSeq: 7\r\n")
        assertThat(session.selectedMode).isNull()
        assertThat(session.state).isEqualTo("INIT")

        val invalidTrigger = session.handle(trigger("REBOOT", 8)).single()
        assertThat(invalidTrigger).startsWith("RTSP/1.0 451 Parameter Not Understood\r\nCSeq: 8\r\n")
        assertThat(session.state).isEqualTo("INIT")
    }

    @Test
    fun negotiatedSessionIsEchoedOnSinkRequestsAndResponses() {
        val session = newSession()
        val play = startPlay(session)
        val startupIdr = session.handle(reply(play)).single()
        assertThat(startupIdr).startsWith("SET_PARAMETER ")
        assertThat(startupIdr).contains("Session: mirax-session\r\n")
        assertThat(startupIdr).endsWith("wfd_idr_request\r\n")
        assertThat(session.handle(reply(startupIdr))).isEmpty()

        val refresh = session.requestIdr()
        assertThat(refresh).contains("Session: mirax-session\r\n")
        assertThat(session.handle(reply(refresh))).isEmpty()
        val m15 = session.requestUibcEnable()
        assertThat(m15).contains("Session: mirax-session\r\n")
        assertThat(m15).endsWith("wfd_uibc_setting: enable\r\n")
        assertThat(session.handle(reply(m15))).isEmpty()

        val keepAlive = session.handle(
            "GET_PARAMETER rtsp://localhost/wfd1.0 RTSP/1.0\r\n" +
                "CSeq: 80\r\nSession: mirax-session\r\n\r\n" +
                "wfd_video_formats\r\n",
        ).single()
        assertThat(keepAlive).contains("CSeq: 80\r\n")
        assertThat(keepAlive).contains("Session: mirax-session\r\n")
    }

    @Test
    fun peerOptionsDoesNotReplacePendingOptions() {
        val session = newSession()
        val initial = session.handle(options(31))
        assertThat(initial).hasSize(2)
        assertThat(initial[0]).contains("CSeq: 31\r\n")
        assertThat(initial[1]).startsWith("OPTIONS * RTSP/1.0\r\n")

        val duplicate = session.handle(options(47))
        assertThat(duplicate).hasSize(1)
        assertThat(duplicate.single()).startsWith("RTSP/1.0 200 OK\r\nCSeq: 47\r\n")
        assertThat(session.handle(reply(initial[1]))).isEmpty()
        assertThat(session.state).isEqualTo("READY")
    }

    @Test
    fun busyOptionsRetainsOnlyFirstDeferredTrigger() {
        val session = newSession()
        val options = session.handle(options(31)).last()

        assertThat(session.handle(trigger("SETUP", 48))).containsExactly(ack(48))
        assertThat(session.handle(trigger("TEARDOWN", 49))).containsExactly(ack(49))

        val setup = session.handle(reply(options)).single()
        assertThat(setup).startsWith("SETUP rtsp://localhost/wfd1.0/streamid=0 RTSP/1.0\r\n")
        val play = session.handle(reply(setup, headers = "Session: mirax-session;timeout=30\r\n")).single()
        assertThat(play).startsWith("PLAY ")
        val startupIdr = session.handle(reply(play)).single()
        assertThat(startupIdr).endsWith("wfd_idr_request\r\n")
        assertThat(session.handle(reply(startupIdr))).isEmpty()
        assertThat(session.state).isEqualTo("PLAYING")
    }

    @Test
    fun pauseWaitsThroughStartupIdrForTimelyMatchingSuccess() {
        var now = 0L
        val session = newSession { now }
        val play = startPlay(session)
        assertThat(session.handle(trigger("PAUSE", 51)))
            .containsExactly(ack(51, "mirax-session"))

        val startupIdr = session.handle(reply(play)).single()
        assertThat(startupIdr).endsWith("wfd_idr_request\r\n")
        assertThat(session.requestIdr()).isEmpty()
        assertThat(session.requestUibcEnable()).isEmpty()

        val pause = session.handle(reply(startupIdr)).single()
        assertThat(pause).startsWith("PAUSE rtsp://source.invalid/wfd1.0/streamid=0 RTSP/1.0\r\n")
        assertThat(pause).contains("Session: mirax-session\r\n")
        assertThat(session.state).isEqualTo("PLAYING")
        assertThat(session.handle(ack(51))).isEmpty()
        assertThat(session.state).isEqualTo("PLAYING")

        now = 4_999L
        assertThat(session.handle(reply(pause))).isEmpty()
        assertThat(session.state).isEqualTo("PAUSED")
        assertThat(session.terminalFailure).isNull()
    }

    @Test
    fun rejectedM15ReleasesDeferredPauseWithoutEnablingTouch() {
        val session = newSession()
        val startupIdr = session.handle(reply(startPlay(session))).single()
        session.handle(reply(startupIdr))
        val refresh = session.requestIdr()
        assertThat(refresh).endsWith("wfd_idr_request\r\n")
        assertThat(session.requestUibcEnable()).isEmpty()
        assertThat(session.handle(reply(refresh))).isEmpty()

        val enable = session.requestUibcEnable()
        assertThat(enable).endsWith("wfd_uibc_setting: enable\r\n")
        assertThat(session.requestIdr()).isEmpty()
        assertThat(session.handle(trigger("PAUSE", 51)))
            .containsExactly(ack(51, "mirax-session"))

        val released = session.handle(reply(enable, "403 Forbidden"))
        assertThat(released).hasSize(1)
        val pause = released.single()
        assertThat(pause).startsWith("PAUSE ")
        assertThat(pause).contains("CSeq: 7\r\n")
        assertThat(session.state).isEqualTo("PLAYING")
        assertThat(session.uibcEnabled).isFalse()
        assertThat(session.terminalFailure).isNull()

        assertThat(session.handle(reply(pause, "455 Method Not Valid in This State"))).isEmpty()
        assertThat(session.state).isEqualTo("ERROR")
        assertThat(session.terminalFailure).isEqualTo(RtspFailure.Rejected("PAUSE", 7, 455))
    }

    @Test
    fun sourceTeardownAcknowledgesAndCancelsEvenAtDeadline() {
        var now = 0L
        val session = newSession { now }
        val startupIdr = session.handle(reply(startPlay(session))).single()
        session.handle(reply(startupIdr))
        val enable = session.requestUibcEnable()
        assertThat(enable).isNotEmpty()
        assertThat(session.handle(trigger("PAUSE", 51)))
            .containsExactly(ack(51, "mirax-session"))

        now = 5_000L
        val teardown = "TEARDOWN rtsp://source.invalid/wfd1.0/streamid=0 RTSP/1.0\r\n" +
            "CSeq: 52\r\nSession: mirax-session\r\n\r\n"
        assertThat(session.handle(teardown)).containsExactly(ack(52, "mirax-session"))
        assertThat(session.checkExchangeTimeout()).isFalse()
        assertThat(session.handle(reply(enable))).isEmpty()
        assertThat(session.handle(trigger("PLAY", 53))).isEmpty()
        assertThat(session.state).isEqualTo("TEARDOWN")
        assertThat(session.uibcEnabled).isFalse()
        assertThat(session.terminalFailure).isNull()
    }

    @Test
    fun unmatchedTrafficCannotExtendDeadlineOrReviveSession() {
        var now = 0L
        val session = newSession { now }
        val options = session.handle(options(31)).last()
        assertThat(session.handle(trigger("SETUP", 48))).containsExactly(ack(48))

        for (elapsed in listOf(1_000L, 2_000L, 3_000L, 4_000L, 4_999L)) {
            now = elapsed
            assertThat(session.handle(ack(51))).isEmpty()
            assertThat(session.state).isEqualTo("WAIT_M2")
            assertThat(session.terminalFailure).isNull()
        }

        now = 5_000L
        assertThat(session.handle(ack(51))).isEmpty()
        assertThat(session.state).isEqualTo("ERROR")
        assertThat(session.terminalFailure).isEqualTo(RtspFailure.Timeout("OPTIONS", 1))
        assertThat(session.handle(reply(options))).isEmpty()
        assertThat(session.handle(trigger("SETUP", 49))).isEmpty()
        assertThat(session.state).isEqualTo("ERROR")
        assertThat(session.terminalFailure).isEqualTo(RtspFailure.Timeout("OPTIONS", 1))
        assertThat(session.checkExchangeTimeout()).isFalse()
    }

    @Test
    fun emptyFramedMessageStillChecksDeadline() {
        var now = 0L
        val session = newSession { now }
        session.handle(options(31))

        now = 4_999L
        assertThat(session.handle("\r\n\r\n")).isEmpty()
        assertThat(session.state).isEqualTo("WAIT_M2")

        now = 5_000L
        assertThat(session.handle("\r\n\r\n")).isEmpty()
        assertThat(session.state).isEqualTo("ERROR")
        assertThat(session.terminalFailure).isEqualTo(RtspFailure.Timeout("OPTIONS", 1))
    }

    @Test
    fun localTeardownWritesOnceOnlyWhenPlayingAndIdle() {
        var now = 0L
        val session = newSession { now }
        assertThat(session.requestLocalTeardown()).isEmpty()
        val startupIdr = session.handle(reply(startPlay(session))).single()
        assertThat(session.requestLocalTeardown()).isEmpty()
        session.handle(reply(startupIdr))

        val teardown = session.requestLocalTeardown()
        assertThat(teardown).isEqualTo(
            "TEARDOWN rtsp://source.invalid/wfd1.0/streamid=0 RTSP/1.0\r\n" +
                "CSeq: 5\r\nSession: mirax-session\r\n\r\n",
        )
        assertThat(session.requestLocalTeardown()).isEmpty()
        assertThat(session.state).isEqualTo("TEARDOWN")
        now = 5_000L
        assertThat(session.checkExchangeTimeout()).isFalse()
        assertThat(session.handle(reply(teardown))).isEmpty()
        assertThat(session.terminalFailure).isNull()

        val noSessionId = newSession()
        val options = noSessionId.handle(options(31)).last()
        noSessionId.handle(reply(options))
        val setup = noSessionId.handle(trigger("SETUP", 48)).last()
        assertThat(noSessionId.handle(reply(setup, headers = ""))).isEmpty()
        assertThat(noSessionId.state).isEqualTo("ERROR")
        assertThat(noSessionId.requestLocalTeardown()).isEmpty()
    }

    @Test
    fun initialOptionsPokeOwnsSlotAndSharesPeerOptionsHandshake() {
        val session = newSession()
        val poke = session.requestOptionsPoke()
        assertThat(poke).isEqualTo("OPTIONS * RTSP/1.0\r\nCSeq: 1\r\nRequire: org.wfa.wfd1.0\r\n\r\n")
        assertThat(session.state).isEqualTo("WAIT_M2")
        assertThat(session.requestOptionsPoke()).isEmpty()

        val peerReply = session.handle(options(31)).single()
        assertThat(peerReply).startsWith("RTSP/1.0 200 OK\r\nCSeq: 31\r\n")
        assertThat(session.handle(trigger("SETUP", 48))).containsExactly(ack(48))
        assertThat(session.handle(ack(31))).isEmpty()
        assertThat(session.state).isEqualTo("WAIT_M2")

        val setup = session.handle(reply(poke)).single()
        assertThat(setup).startsWith("SETUP rtsp://localhost/wfd1.0/streamid=0 RTSP/1.0\r\nCSeq: 2\r\n")
        assertThat(session.requestOptionsPoke()).isEmpty()
    }

    @Test
    fun uibcCapabilityFreezesUsbDevicesAndReplacesEndpoint() {
        val session = newSession()
        val play = startPlay(
            session,
            uibcCapability = "wfd_uibc_capability: input_category_list=HIDC; " +
                "hidc_cap_list=MultiTouch/USB, Keyboard/USB, Mouse/USB; port=50010\r\n",
        )
        assertThat(session.uibcPort).isEqualTo(50010)
        assertThat(session.uibcHidType).isEqualTo(3)
        assertThat(session.uibcDesktopHidTypes)
            .containsExactly(UibcPackets.HID_KEYBOARD, UibcPackets.HID_MOUSE)
        assertThat(session.uibcEnabled).isFalse()
        assertThat(session.handle(reply(play)).single()).endsWith("wfd_idr_request\r\n")

        session.handle(
            "SET_PARAMETER rtsp://localhost/wfd1.0 RTSP/1.0\r\nCSeq: 60\r\n\r\n" +
                "wfd_uibc_capability: input_category_list=HIDC; " +
                "hidc_cap_list=SingleTouch/USB, MultiTouch/USB; port=50011\r\n",
        )
        assertThat(session.uibcPort).isEqualTo(50011)
        assertThat(session.uibcHidType).isEqualTo(2)
        assertThat(session.uibcDesktopHidTypes).isEmpty()

        session.handle(
            "SET_PARAMETER rtsp://localhost/wfd1.0 RTSP/1.0\r\nCSeq: 61\r\n\r\n" +
                "wfd_uibc_capability: none\r\n",
        )
        assertThat(session.uibcPort).isEqualTo(-1)
        assertThat(session.uibcHidType).isNull()
        assertThat(session.uibcDesktopHidTypes).isEmpty()
    }

    @Test
    fun sourceDisableAndStaleM15CannotEnableReplacedOrWithdrawnEndpoint() {
        val session = newSession()
        val play = startPlay(
            session,
            uibcCapability = "wfd_uibc_capability: input_category_list=HIDC; " +
                "hidc_cap_list=MultiTouch/USB, Keyboard/USB; port=50010\r\n",
        )
        val startupIdr = session.handle(reply(play)).single()
        session.handle(reply(startupIdr))
        val enable = session.requestUibcEnable()
        assertThat(enable).endsWith("wfd_uibc_setting: enable\r\n")

        session.handle(
            "SET_PARAMETER rtsp://localhost/wfd1.0 RTSP/1.0\r\nCSeq: 77\r\n\r\n" +
                "wfd_uibc_capability: input_category_list=HIDC; hidc_cap_list=MultiTouch/USB; port=50011\r\n",
        )
        assertThat(session.uibcPort).isEqualTo(50011)
        assertThat(session.handle(reply(enable))).isEmpty()
        assertThat(session.uibcEnabled).isFalse()

        val next = session.requestUibcEnable()
        assertThat(next).isNotEmpty()
        session.handle(
            "SET_PARAMETER rtsp://localhost/wfd1.0 RTSP/1.0\r\nCSeq: 78\r\n\r\n" +
                "wfd_uibc_capability: none\r\n",
        )
        assertThat(session.handle(reply(next))).isEmpty()
        assertThat(session.uibcEnabled).isFalse()
        assertThat(session.uibcPort).isEqualTo(-1)
    }

    @Test
    fun sourceUiSettingWinsWithoutEnablingUnrequestedM15() {
        val session = newSession()
        val play = startPlay(session)
        val startupIdr = session.handle(reply(play)).single()
        session.handle(reply(startupIdr))

        session.handle(
            "SET_PARAMETER rtsp://localhost/wfd1.0 RTSP/1.0\r\nCSeq: 70\r\n\r\n" +
                "wfd_uibc_setting: enable\r\n",
        )
        assertThat(session.uibcEnabled).isTrue()
        assertThat(session.requestUibcEnable()).isEmpty()

        session.handle(
            "SET_PARAMETER rtsp://localhost/wfd1.0 RTSP/1.0\r\nCSeq: 71\r\n\r\n" +
                "wfd_uibc_setting: disable\r\n",
        )
        assertThat(session.uibcEnabled).isFalse()
        assertThat(session.requestUibcEnable()).isEmpty()
        assertThat(session.uibcPort).isEqualTo(50010)
    }

    @Test
    fun runtimePictureModeRequiresPlayingFrozenOfferAndRuntimeLimits() {
        val session = newSession()
        assertThat(session.acceptsAvcPictureMode(VideoMode(1280, 720, 30))).isFalse()
        val play = startPlay(session)
        val startupIdr = session.handle(reply(play)).single()
        session.handle(reply(startupIdr))
        assertThat(session.state).isEqualTo("PLAYING")
        assertThat(session.acceptsAvcPictureMode(VideoMode(1280, 720, 30))).isTrue()
        assertThat(session.acceptsAvcPictureMode(VideoMode(1280, 720, 60))).isTrue()
        assertThat(session.acceptsAvcPictureMode(VideoMode(1280, 720, 61))).isFalse()
        assertThat(session.acceptsAvcPictureMode(VideoMode(1920, 1080, 60))).isFalse()
    }

    @Test
    fun runtimeM4VideoSelectionIsResolvedAndConsumedByBoundMode() {
        val session = RtspSinkSession(
            WfdCapabilityTable(setOf(VideoMode(1280, 720, 60), VideoMode(2560, 1600, 60)), null, "Mirax"),
        )
        val options = session.handle("OPTIONS * RTSP/1.0\r\nCSeq: 1\r\n\r\n").last()
        session.handle(reply(options))
        val setup = session.handle(
            "SET_PARAMETER rtsp://localhost/wfd1.0 RTSP/1.0\r\nCSeq: 2\r\n\r\n" +
                "wfd_trigger_method: SETUP\r\n",
        ).last()
        val play = session.handle(reply(setup, headers = "Session: s;timeout=30\r\n")).single()
        val startupIdr = session.handle(reply(play)).single()
        session.handle(reply(startupIdr))
        assertThat(session.state).isEqualTo("PLAYING")

        session.handle(
            "SET_PARAMETER rtsp://localhost/wfd1.0 RTSP/1.0\r\nCSeq: 3\r\n\r\n" +
                "wfd2_video_formats: 00 01 04 0040 000000000000 000200000000 000000000000 00 0000 0000 00 00\r\n",
        )
        val selected = VideoMode(2560, 1600, 60)
        assertThat(session.runtimeSelectedModeFor(2560, 1600)).isEqualTo(selected)
        assertThat(session.runtimeSelectedModeFor(1280, 720)).isNull()
        assertThat(session.acceptsAvcPictureMode(selected)).isTrue()
        assertThat(session.selectedMode).isEqualTo(selected)
        assertThat(session.runtimeSelectedModeFor(2560, 1600)).isNull()
    }

    @Test
    fun audioMuteFollowsSourceSettingAndIgnoresCapabilityTokens() {
        val session = newSession()
        session.handle(
            "SET_PARAMETER rtsp://localhost/wfd1.0 RTSP/1.0\r\nCSeq: 70\r\n\r\n" +
                "microsoft_audio_mute: supported\r\n",
        )
        assertThat(session.audioMuted).isFalse()
        session.handle(
            "SET_PARAMETER rtsp://localhost/wfd1.0 RTSP/1.0\r\nCSeq: 71\r\n\r\n" +
                "microsoft_audio_mute: mute\r\n",
        )
        assertThat(session.audioMuted).isTrue()
        session.handle(
            "SET_PARAMETER rtsp://localhost/wfd1.0 RTSP/1.0\r\nCSeq: 72\r\n\r\n" +
                "microsoft_audio_mute: unmute\r\n",
        )
        assertThat(session.audioMuted).isFalse()
    }

    private fun startPlay(
        session: RtspSinkSession,
        setupHeaders: String = "Session: mirax-session;timeout=30\r\n",
        uibcCapability: String =
            "wfd_uibc_capability: input_category_list=HIDC; hidc_cap_list=MultiTouch/USB; port=50010\r\n",
    ): String {
        val options = session.handle(options(31)).last()
        session.handle(reply(options))
        val setup = session.handle(
            trigger(
                "SETUP",
                48,
                "wfd_presentation_URL: rtsp://source.invalid/wfd1.0/streamid=0 none\r\n" + uibcCapability,
            ),
        ).last()
        return session.handle(reply(setup, headers = setupHeaders)).single()
    }

    private fun newSession(clockMs: () -> Long = { 0L }): RtspSinkSession {
        val mode = VideoMode(1280, 720, 60)
        return RtspSinkSession(
            WfdCapabilityTable(setOf(mode), mode, "Mirax", touchEnabled = true),
            clockMs = clockMs,
        )
    }

    private fun options(cseq: Int): String = "OPTIONS * RTSP/1.0\r\nCSeq: $cseq\r\n\r\n"

    private fun ack(cseq: Int, session: String? = null): String =
        "RTSP/1.0 200 OK\r\nCSeq: $cseq\r\n" +
            (session?.let { "Session: $it\r\n" } ?: "") + "\r\n"

    private fun trigger(method: String, cseq: Int, parameters: String = ""): String =
        "SET_PARAMETER rtsp://localhost/wfd1.0 RTSP/1.0\r\nCSeq: $cseq\r\n\r\n" +
            parameters + "wfd_trigger_method: $method\r\n"

    private fun reply(request: String, status: String = "200 OK", headers: String = ""): String {
        val cseqHeader = request.lineSequence().single { it.startsWith("CSeq: ") }
        return "RTSP/1.0 $status\r\n$cseqHeader\r\n$headers\r\n"
    }
}
