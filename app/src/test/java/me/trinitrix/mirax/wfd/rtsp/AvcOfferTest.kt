package me.trinitrix.mirax.wfd.rtsp

import com.google.common.truth.Truth.assertThat
import com.google.common.truth.Truth.assertWithMessage
import me.trinitrix.mirax.session.VideoMode
import org.junit.Test

/** Verifies the frozen AVC offer through the RTSP M3 and M4 exchange. */
class AvcOfferTest {
    @Test
    fun m3Explicit60LeadsBothLiteralListAndEdid() {
        val preferred = VideoMode(2176, 1812, 60)
        val alternate = VideoMode(2176, 1812, 30)
        val session = RtspSinkSession(
            WfdCapabilityTable(linkedSetOf(alternate, preferred), preferred, "Mirax", touchEnabled = true),
        )

        val reply = session.handle(request("GET_PARAMETER", "microsoft_custom_video_formats\r\nwfd_display_edid\r\n"))
            .single()

        assertThat(reply).contains("microsoft_custom_video_formats: 0880 0714 003C, 0880 0714 001E\r\n")
        val edid = reply.lineSequence().first { it.startsWith("wfd_display_edid:") }
            .substringAfter("0001 ").trim().chunked(2).map { it.toInt(16) }
        assertThat(edid[54] or (edid[55] shl 8)).isEqualTo(26126)
    }

    @Test
    fun m3InteractiveRepliesWithAvcOnlyWfd2AndBoundedBitrate() {
        val modes = setOf(VideoMode(1920, 1080, 60), VideoMode(800, 600, 60), VideoMode(640, 360, 30))
        val query = request("GET_PARAMETER", "wfd2_video_formats\r\nmicrosoft_format_change_capability\r\n")
        for ((configured, advertised) in listOf(
            5_000_000L to 12_000_000L, 32_000_000L to 32_000_000L,
            40_000_000L to 40_000_000L, 50_000_000L to 40_000_000L,
        )) {
            val session = RtspSinkSession(
                WfdCapabilityTable(modes, null, "Mirax", touchEnabled = true, maxBitrateBps = configured),
            )
            val reply = session.handle(query).single()

            // CEA and VESA include the 30 Hz counterparts in bits 7 and 0 respectively.
            assertThat(reply).contains(
                "wfd2_video_formats: 00 01 04 0040 000000000180 000000000003 000000000040 00 0000 0000 00, " +
                    "01 01 0040 000000000180 000000000003 000000000040 00 0000 0000 00 00\r\n",
            )
            assertThat(reply).contains("microsoft_max_bitrate: $advertised\r\n")
            assertThat(reply).contains("microsoft_format_change_capability: supported\r\n")
        }
    }

    @Test
    fun m4ValidatesOfferedGeometryAndAvcPerRequest() {
        val customMode = VideoMode(2176, 1812, 60)
        val microsoftMode = VideoMode(2160, 1440, 60)
        val standardMode = VideoMode(1920, 1080, 60)
        val modes = setOf(customMode, microsoftMode, standardMode)
        val custom = "microsoft_custom_video_formats: 0880 0714 003C"
        val microsoft = "microsoft_video_formats: 000000000010"
        val classic = "wfd_video_formats: 00 00 02 40 00000100 00000000 00000000 00 0000 0000 00 none none"
        val wfdx = "wfdx_video_formats: 0000 00 0003 0040 0000000100 0000000000 00000000 00 0000 0000 00 0000 0000"
        val avc = "wfd2_video_formats: 00 01 04 0040 000000000100 000000000000 000000000000 00 0000 0000 00 00"
        val zero = avc.replace("000000000100", "000000000000")
        val unofferedCustom = "microsoft_custom_video_formats: 0880 0714 001E"
        val unofferedMicrosoft = "microsoft_video_formats: 000000000008"
        val unofferedClassic = classic.replace("00000100", "00000040")
        val cases = listOf(
            listOf(unofferedCustom, microsoft, classic) to microsoftMode,
            listOf("$custom trailing", microsoft) to microsoftMode,
            listOf(custom, microsoft, classic) to customMode,
            listOf(unofferedMicrosoft, wfdx) to standardMode,
            listOf(unofferedCustom) to null,
            listOf("microsoft_custom_video_formats: 0780 0438 003C") to null,
            listOf(unofferedClassic) to null,
            listOf(avc, classic, wfdx) to standardMode,
            listOf(zero, custom) to customMode,
            listOf(zero.replace("01 04", "01 01"), microsoft) to microsoftMode,
            listOf(avc, custom) to null,
            listOf(avc, unofferedClassic) to null,
            listOf(zero, classic) to null,
            listOf(zero, unofferedMicrosoft) to null,
            listOf(avc.replace("01 04", "02 01"), classic) to null,
            listOf(avc.replace("0040", "0041"), classic) to null,
            listOf(avc.replace("000000000100", "00000100"), classic) to null,
            listOf(avc.replace("000000000100", "000000010100"), classic) to null,
            listOf(avc.replace("000000000100", "000000000140"), classic) to null,
            listOf(avc.replace("000000000100", "000000000040")) to null,
        )
        for ((fields, expected) in cases) {
            for (ordered in listOf(fields, fields.reversed()).distinct()) {
                val session = RtspSinkSession(WfdCapabilityTable(modes, customMode, "Mirax"))
                val body = ordered.joinToString("\r\n", postfix = "\r\n")
                val replies = session.handle(request("SET_PARAMETER", body))

                if (expected == null) {
                    assertThat(replies.single()).startsWith("RTSP/1.0 451 Parameter Not Understood\r\n")
                } else {
                    assertThat(replies.single()).startsWith("RTSP/1.0 200 OK\r\n")
                }
                assertWithMessage("M4 for %s", ordered).that(session.snapshot.selectedMode).isEqualTo(expected)
                assertThat(session.snapshot.formatChosen).isEqualTo(expected != null)
            }
        }
    }

    @Test
    fun confirmedPlayKeepsItsModeWhenRtspAnnouncesAnOfferedAlternate() {
        val startup = VideoMode(2176, 1812, 60)
        val alternate = VideoMode(2176, 1812, 30)
        val session = RtspSinkSession(WfdCapabilityTable(setOf(startup, alternate), startup, "Mirax"), clockMs = { 0L })
        val setup = session.handle(request(
            "SET_PARAMETER",
            "microsoft_custom_video_formats: 0880 0714 003C\r\n" +
                "wfd_presentation_URL: rtsp://localhost/wfd1.0/streamid=0 none\r\n" +
                "wfd_client_rtp_ports: RTP/AVP/UDP;unicast 19100 0 mode=play\r\n" +
                "wfd_trigger_method: SETUP\r\n",
        )).last()
        assertThat(setup).startsWith("SETUP rtsp://localhost/wfd1.0/streamid=0 RTSP/1.0\r\n")
        assertThat(setup).contains("client_port=19100-19101\r\n")
        val play = session.handle("RTSP/1.0 200 OK\r\nCSeq: 1\r\nSession: 7\r\n\r\n").single()
        assertThat(play).startsWith("PLAY ")
        val idr = session.handle("RTSP/1.0 200 OK\r\nCSeq: 2\r\n\r\n").single()
        assertThat(idr).contains("wfd_idr_request\r\n")

        val advisory = "microsoft_custom_video_formats: 0880 0714 001E\r\n"
        val ack = session.handle(request("SET_PARAMETER", advisory + "wfd_uibc_setting: enable\r\n", 3)).single()
        assertThat(ack).startsWith("RTSP/1.0 200 OK\r\n")
        assertThat(session.snapshot.selectedMode).isEqualTo(startup)
        assertThat(session.snapshot.state).isEqualTo("PLAYING")
        assertThat(session.snapshot.uibcEnabled).isTrue()
        assertThat(session.requestIdr()).isEmpty()

        session.handle("RTSP/1.0 200 OK\r\nCSeq: 3\r\n\r\n")
        val pause = session.handle(request("SET_PARAMETER", "wfd_trigger_method: PAUSE\r\n", 4)).last()
        assertThat(pause).startsWith("PAUSE ")
        session.handle("RTSP/1.0 200 OK\r\nCSeq: 4\r\n\r\n")
        session.handle(request("SET_PARAMETER", advisory, 5))
        assertThat(session.snapshot.selectedMode).isEqualTo(startup)
        assertThat(session.snapshot.state).isEqualTo("PAUSED")
    }

    private fun request(method: String, body: String, cseq: Int = 2): String =
        "$method rtsp://localhost/wfd1.0 RTSP/1.0\r\nCSeq: $cseq\r\n\r\n$body"
}
