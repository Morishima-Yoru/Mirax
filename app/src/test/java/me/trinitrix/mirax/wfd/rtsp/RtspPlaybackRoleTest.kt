package me.trinitrix.mirax.wfd.rtsp

import com.google.common.truth.Truth.assertThat
import me.trinitrix.mirax.session.VideoMode
import org.junit.Test

/** Negotiated playback roles through real RTSP messages and requests. */
class RtspPlaybackRoleTest {
    @Test
    fun m3AdvertisesNormalWithOrWithoutTouch() {
        for (touchEnabled in listOf(false, true)) {
            val session = newSession(touchEnabled)
            val answer = session.handle(
                "GET_PARAMETER rtsp://source.invalid/wfd1.0 RTSP/1.0\r\nCSeq: 30\r\n\r\n" +
                    "microsoft_latency_management_capability\r\n",
            ).single()
            assertThat(answer).contains("microsoft_latency_management_capability: normal\r\n")
        }
    }

    @Test
    fun sourceSelectionOnlyAppliesRecognizedRoles() {
        val session = newSession()
        session.handle(setParameter(31, "microsoft_latency_management_capability: HiGh\r\n"))
        assertThat(session.snapshot.latencyMode).isEqualTo("high")

        session.handle(setParameter(32, "microsoft_latency_management_capability: high, low\r\n"))
        assertThat(session.snapshot.latencyMode).isEqualTo("high")

        startPlaying(session)
        session.handle(setParameter(33, "microsoft_latency_management_capability: LoW\r\n"))
        assertThat(session.snapshot.latencyMode).isEqualTo("low")
        session.handle(setParameter(34, "microsoft_latency_management_capability: supported\r\n"))
        assertThat(session.snapshot.latencyMode).isEqualTo("low")
        session.handle(setParameter(35, "microsoft_latency_management_capability: nOrMaL\r\n"))
        assertThat(session.snapshot.latencyMode).isEqualTo("normal")
        assertThat(newSession().snapshot.latencyMode).isEqualTo("normal")
    }

    @Test
    fun localRoleNeedsTimelyMatchingStrictSuccess() {
        var nowMs = 0L
        val session = newSession(clockMs = { nowMs })
        startPlaying(session)
        assertThat(session.requestLatencyMode("normal low")).isEmpty()
        val low = session.requestLatencyMode("lOw")
        assertThat(low).endsWith("microsoft_latency_management_capability: low\r\n")
        assertThat(session.snapshot.latencyMode).isEqualTo("normal")
        assertThat(session.requestIdr()).isEmpty()

        session.handle("RTSP/1.0 200 OK\r\nCSeq: 99\r\n\r\n")
        session.handle(reply(low, "+200 Invalid"))
        session.handle(setParameter(33, "microsoft_latency_management_capability: bogus\r\n"))
        assertThat(session.snapshot.latencyMode).isEqualTo("normal")

        nowMs = 4_999L
        session.handle(reply(low))
        assertThat(session.snapshot.latencyMode).isEqualTo("low")

        val high = session.requestLatencyMode("high")
        assertThat(high).isNotEmpty()
        nowMs = 9_999L
        session.handle(reply(high))
        assertThat(session.snapshot.latencyMode).isEqualTo("low")
    }

    @Test
    fun newerSourceRoleWinsOverInFlightProposal() {
        val session = newSession()
        session.handle(setParameter(31, "microsoft_latency_management_capability: High\r\n"))
        startPlaying(session)
        val low = session.requestLatencyMode("low")
        session.handle(setParameter(32, "microsoft_latency_management_capability: High\r\n"))
        session.handle(reply(low))

        assertThat(session.snapshot.latencyMode).isEqualTo("high")
    }

    @Test
    fun rejectedRoleKeepsPlayingAndReleasesDeferredPause() {
        val session = newSession()
        startPlaying(session)
        val proposal = session.requestLatencyMode("low")
        assertThat(session.handle(setParameter(32, "wfd_trigger_method: PAUSE\r\n")))
            .containsExactly(
                "RTSP/1.0 200 OK\r\nCSeq: 32\r\nSession: mirax-session\r\n\r\n",
            )

        val released = session.handle(reply(proposal, "406 Not Acceptable"))
        assertThat(released).hasSize(1)
        assertThat(released.single()).startsWith("PAUSE ")
        assertThat(session.snapshot.state).isEqualTo("PLAYING")
        assertThat(session.snapshot.latencyMode).isEqualTo("normal")
        assertThat(session.snapshot.terminalFailure).isNull()
    }

    private fun startPlaying(session: RtspSinkSession) {
        val setup = session.handle(setParameter(40, "wfd_trigger_method: SETUP\r\n")).last()
        val play = session.handle(reply(setup, headers = "Session: mirax-session\r\n")).single()
        val refresh = session.handle(reply(play)).single()
        session.handle(reply(refresh))
    }

    private fun setParameter(cseq: Int, body: String): String =
        "SET_PARAMETER rtsp://source.invalid/wfd1.0 RTSP/1.0\r\nCSeq: $cseq\r\n\r\n$body"

    private fun reply(request: String, status: String = "200 OK", headers: String = ""): String {
        val cseq = request.lineSequence().single { it.startsWith("CSeq: ") }
        return "RTSP/1.0 $status\r\n$cseq\r\n$headers\r\n"
    }

    private fun newSession(touchEnabled: Boolean = false, clockMs: () -> Long = { 0L }): RtspSinkSession {
        val mode = VideoMode(1280, 720, 60)
        return RtspSinkSession(WfdCapabilityTable(setOf(mode), mode, "Mirax", touchEnabled), clockMs = clockMs)
    }
}
