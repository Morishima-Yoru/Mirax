package me.trinitrix.mirax.wfd.rtsp

import com.google.common.truth.Truth.assertThat
import com.google.common.truth.Truth.assertWithMessage
import me.trinitrix.mirax.session.VideoMode
import org.junit.Test

/** Offline wire and clock regressions for PLY-014 acceptance criterion 1. */
class Ply014WireRedTest {
    /** Checks the committed state before, during, and after the PAUSE exchange. */
    @Test
    fun idlePause_commitsOnlyOnMatchingSuccess() {
        val session = playingSession { 0L }
        val pause = trigger(session, 3, "PAUSE").single { it.startsWith("PAUSE ") }
        val pauseCSeq = extractCSeq(pause)

        val beforeReply = session.state
        session.handle(ok(pauseCSeq + 1))
        val afterUnmatchedReply = session.state
        session.handle(ok(pauseCSeq))

        assertWithMessage("State before reply, after unmatched 2xx, after matching 2xx")
            .that(listOf(beforeReply, afterUnmatchedReply, session.state))
            .isEqualTo(listOf("PLAYING", "PLAYING", "PAUSED"))
    }

    /** Checks the already-sent IDR without prescribing how overlapping triggers are admitted. */
    @Test
    fun pauseDuringIdr_preservesWireOwnerAndOriginalDeadline() {
        var now = 0L
        val session = playingSession { now }
        val idr = session.requestIdr()
        assertThat(idr).startsWith("SET_PARAMETER ")
        assertThat(idr).contains("\r\n\r\nwfd_idr_request\r\n")

        now = 4_000L
        val pauseSent = trigger(session, 3, "PAUSE").any { it.startsWith("PAUSE ") }
        now = 4_999L
        val expiredEarly = session.checkExchangeTimeout()
        now = 5_000L
        val expiredOnTime = session.checkExchangeTimeout()

        assertWithMessage(
            "PAUSE request at t=4000, timeout at t=4999, timeout at t=5000 (state: %s)",
            session.state,
        ).that(listOf(pauseSent, expiredEarly, expiredOnTime))
            .isEqualTo(listOf(false, false, true))
        assertThat(session.state).isEqualTo("ERROR")
    }

    /**
     * Follow the WfdProtocolTest wire handshake, including the startup IDR reply.
     *
     * @param clockMs fixed or manually advanced time
     * @return a playing session with no outstanding request
     */
    /**
     * Pins bounded capacity and replay order: a trigger that arrives while the sink
     * owns the wire is answered inbound, is emitted only after the owning reply, and
     * never commits its state before its own matching 2xx.
     */
    @Test
    fun deferredTrigger_replaysOnlyAfterOwningReply() {
        val session = playingSession { 0L }
        val idr = session.requestIdr()
        assertThat(idr).startsWith("SET_PARAMETER")

        val whileOwned = trigger(session, 3, "PAUSE")
        assertThat(whileOwned.none { it.startsWith("PAUSE ") }).isTrue()
        assertThat(session.state).isEqualTo("PLAYING")

        val afterIdr = session.handle(ok(extractCSeq(idr)))
        val paused = afterIdr.filter { it.startsWith("PAUSE ") }
        assertThat(paused).hasSize(1)

        assertThat(session.state).isEqualTo("PLAYING")
        session.handle(ok(extractCSeq(paused.single())))
        assertThat(session.state).isEqualTo("PAUSED")
    }

    /**
     * Capacity is exactly one slot: a second conflicting trigger is refused while the
     * slot is occupied, so only the first deferred trigger can ever reach the wire.
     */
    @Test
    fun deferralSlot_refusesSecondTriggerInsteadOfQueueing() {
        val session = playingSession { 0L }
        val idr = session.requestIdr()

        assertThat(trigger(session, 3, "PAUSE").none { it.startsWith("PAUSE ") }).isTrue()
        assertThat(trigger(session, 4, "TEARDOWN").none { it.startsWith("TEARDOWN ") }).isTrue()
        assertThat(session.state).isEqualTo("PLAYING")

        val afterIdr = session.handle(ok(extractCSeq(idr)))
        assertThat(afterIdr.count { it.startsWith("PAUSE ") }).isEqualTo(1)
        assertThat(afterIdr.count { it.startsWith("TEARDOWN ") }).isEqualTo(0)
    }

    /**
     * Remediation test: a rejected M15 must release the trigger it was parking.
     *
     * Before the fix the rejected-UIBC branch returned without replaying, so the
     * deferred trigger stayed owned forever and never reached the wire.
     */
    @Test
    fun rejectedM15_replaysDeferredTrigger() {
        var now = 0L
        val session = RtspSinkSession(
            WfdCapabilityTable(setOf(VideoMode(1280, 720, 60)), VideoMode(1280, 720, 60), "Mirax", touchEnabled = true),
        ) { now }

        session.handle("OPTIONS RTSP/1.0\r\nCSeq: 1\r\nRequire: org.wfa.wfd1.0\r\n\r\n")
        session.handle(ok(1, "Public: org.wfa.wfd1.0\r\n"))

        val setup = session.handle(
            "SET_PARAMETER rtsp://localhost/wfd1.0 RTSP/1.0\r\nCSeq: 2\r\n" +
                "Content-Type: text/parameters\r\n\r\n" +
                "wfd_uibc_capability: input_category_list=HIDC; hidc_cap_list=MultiTouch/USB; port=50123\r\n" +
                "wfd_trigger_method: SETUP\r\n",
        ).last()
        val play = session.handle(ok(extractCSeq(setup), "Session: 1;timeout=30\r\n")).last()
        val idr = session.handle(ok(extractCSeq(play), "Session: 1\r\n")).last()
        session.handle(ok(extractCSeq(idr)))
        assertThat(session.state).isEqualTo("PLAYING")

        val m15 = session.requestUibcEnable()
        assertThat(m15).contains("wfd_uibc_setting: enable")
        val m15CSeq = extractCSeq(m15)

        val whileOwned = trigger(session, 5, "PAUSE")
        assertThat(whileOwned.none { it.startsWith("PAUSE ") }).isTrue()

        val afterReject = session.handle("RTSP/1.0 400 Bad Request\r\nCSeq: $m15CSeq\r\n\r\n")
        assertThat(afterReject.count { it.startsWith("PAUSE ") }).isEqualTo(1)
        assertThat(session.state).isEqualTo("PLAYING")
    }

    /**
     * Chain ownership: SETUP success auto-sends PLAY, PLAY success auto-sends
     * IDR; a PAUSE deferred behind SETUP must wait until the whole chain is
     * idle instead of overwriting the fresh PLAY exchange.
     */
    @Test
    fun setupPlayIdrChain_replaysDeferredPauseOnlyWhenWireFree() {
        var now = 0L
        val mode = VideoMode(1280, 720, 60)
        val session = RtspSinkSession(
            WfdCapabilityTable(setOf(mode), mode, "Mirax"),
            clockMs = { now },
        )
        val optionsOut = session.handle(
            "OPTIONS * RTSP/1.0\r\nCSeq: 1\r\nRequire: org.wfa.wfd1.0\r\n\r\n",
        )
        val optionsReq = optionsOut.single { it.startsWith("OPTIONS ") }
        session.handle(ok(extractCSeq(optionsReq), "Public: org.wfa.wfd1.0\r\n"))

        val setupReq = trigger(session, 2, "SETUP").single { it.startsWith("SETUP ") }
        val setupCSeq = extractCSeq(setupReq)

        val whileOwned = trigger(session, 3, "PAUSE")
        assertThat(whileOwned.none { it.startsWith("PAUSE ") }).isTrue()

        val afterSetup = session.handle(
            ok(
                setupCSeq,
                "Session: 1;timeout=30\r\n" +
                    "Transport: RTP/AVP/UDP;unicast;client_port=19000-19001;server_port=5000-5001\r\n",
            ),
        )
        assertThat(afterSetup.count { it.startsWith("PAUSE ") }).isEqualTo(0)
        assertThat(afterSetup.count { it.startsWith("PLAY ") }).isEqualTo(1)
        assertWithMessage("SETUP reply must emit ONLY PLAY, got %s", afterSetup)
            .that(afterSetup).hasSize(1)
        val playReq = afterSetup.single { it.startsWith("PLAY ") }

        val afterPlay = session.handle(ok(extractCSeq(playReq), "Session: 1\r\n"))
        assertThat(afterPlay.count { it.startsWith("PAUSE ") }).isEqualTo(0)
        assertWithMessage("PLAY reply must emit ONLY IDR, got %s", afterPlay)
            .that(afterPlay).hasSize(1)
        val idrReq = afterPlay.single { it.contains("wfd_idr_request") }

        val afterIdr = session.handle(ok(extractCSeq(idrReq)))
        assertWithMessage("IDR reply must replay exactly one PAUSE, got %s", afterIdr)
            .that(afterIdr.filter { it.startsWith("PAUSE ") }).hasSize(1)

        val pauseReq = afterIdr.single { it.startsWith("PAUSE ") }
        session.handle(ok(extractCSeq(pauseReq)))
        assertThat(session.state).isEqualTo("PAUSED")
    }

    /**
     * Later incoming OPTIONS must not retake the owned slot or reset state.
     *
     * The initial M1/M2 handshake still generates one reciprocal OPTIONS and
     * advances WAIT_M2. After that, each inbound OPTIONS echoes its own CSeq
     * and never creates an outgoing request while PAUSE owns the wire.
     */
    @Test
    fun laterOptions_doesNotStealPauseOwnership() {
        val session = playingSession { 0L }
        val pause = trigger(session, 3, "PAUSE").single { it.startsWith("PAUSE ") }
        val pauseCSeq = extractCSeq(pause)
        val optionsReply = session.handle(
            "OPTIONS * RTSP/1.0\r\nCSeq: 9\r\nRequire: org.wfa.wfd1.0\r\n\r\n",
        )
        assertThat(optionsReply).hasSize(1)
        assertThat(optionsReply.single()).contains("CSeq: 9\r\n")
        assertThat(session.state).isEqualTo("PLAYING")
        session.handle(ok(pauseCSeq))
        assertThat(session.state).isEqualTo("PAUSED")
    }

    private fun playingSession(clockMs: () -> Long): RtspSinkSession {
        val mode = VideoMode(1280, 720, 60)
        val session = RtspSinkSession(WfdCapabilityTable(setOf(mode), mode, "Mirax"), clockMs = clockMs)
        val options = session.handle(
            "OPTIONS * RTSP/1.0\r\nCSeq: 1\r\nRequire: org.wfa.wfd1.0\r\n\r\n",
        ).last()
        session.handle(ok(extractCSeq(options), "Public: org.wfa.wfd1.0\r\n"))
        val setup = trigger(session, 2, "SETUP").last()
        val play = session.handle(
            ok(
                extractCSeq(setup),
                "Session: 1;timeout=30\r\n" +
                    "Transport: RTP/AVP/UDP;unicast;client_port=19000-19001;server_port=5000-5001\r\n",
            ),
        ).single()
        val startupIdr = session.handle(ok(extractCSeq(play), "Session: 1\r\n")).single()
        assertThat(startupIdr).contains("\r\n\r\nwfd_idr_request\r\n")
        session.handle(ok(extractCSeq(startupIdr)))
        assertThat(session.state).isEqualTo("PLAYING")
        return session
    }

    /**
     * @param session session under test
     * @param cSeq source-side CSeq
     * @param method trigger value
     * @return actual wire messages emitted by the sink
     */
    private fun trigger(session: RtspSinkSession, cSeq: Int, method: String): List<String> {
        val body = "wfd_trigger_method: $method\r\n"
        return session.handle(
            "SET_PARAMETER rtsp://localhost/wfd1.0 RTSP/1.0\r\nCSeq: $cSeq\r\n" +
                "Content-Type: text/parameters\r\nContent-Length: ${body.length}\r\n\r\n$body",
        )
    }

    /**
     * @param cSeq CSeq of the request being answered
     * @param headers optional CRLF-terminated header lines
     * @return successful RTSP response
     */
    private fun ok(cSeq: Int, headers: String = ""): String =
        "RTSP/1.0 200 OK\r\nCSeq: $cSeq\r\n$headers\r\n"

    /**
     * @param message generated RTSP request
     * @return outgoing CSeq
     */
    private fun extractCSeq(message: String): Int =
        message.lineSequence().first { it.startsWith("CSeq: ") }.substringAfter(": ").toInt()
}
