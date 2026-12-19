package me.trinitrix.mirax.wfd

import com.google.common.truth.Truth.assertThat
import java.io.ByteArrayOutputStream
import java.io.IOException
import me.trinitrix.mirax.session.VideoMode
import me.trinitrix.mirax.wfd.rtsp.RtspSinkSession
import me.trinitrix.mirax.wfd.rtsp.WfdCapabilityTable
import org.junit.Assert.assertThrows
import org.junit.Test

/** Verifies which source selections and responses can be attributed to one flushed exchange. */
class RtspExchangeTest {
    private val mode = VideoMode(1600, 1000, 60)
    private val session = RtspSinkSession(WfdCapabilityTable(setOf(mode), mode, "Mirax"))

    /** A later control-only request does not select the previous format again. */
    @Test
    fun repeatedSelectionAndControlOnlyRequests_haveDistinctObservations() {
        val format = "microsoft_custom_video_formats: 0640 03E8 003C"
        val selections = mutableListOf<VideoMode?>()
        val bodies = listOf(format, "wfd_uibc_setting: enable", format, "microsoft_custom_video_formats: none")
        bodies.forEachIndexed { index, body ->
            val output = ByteArrayOutputStream()
            val request = "SET_PARAMETER * RTSP/1.0\r\nCSeq: ${index + 1}\r\nContent-Length: ${body.length}\r\n\r\n$body"
            val replies = mutableListOf<String>()
            val outcome = session.replyAndFlush(request, output, null) { replies += it }
            assertThat(replies.single()).isEqualTo(output.toString(Charsets.US_ASCII.name()))
            assertThat(replies.single()).contains("CSeq: ${index + 1}\r\n")
            selections += outcome?.acceptedMode
            assertThat(session.snapshot.selectedMode).isEqualTo(mode)
        }
        assertThat(selections).containsExactly(mode, null, mode, null).inOrder()
    }

    /** A diagnostic for an attempted offer must not swallow the socket error. */
    @Test
    fun failedFlush_propagatesTheOriginalSocketError() {
        val failure = IOException("flush failed")
        val output = object : ByteArrayOutputStream() {
            override fun flush() = throw failure
        }
        val thrown = assertThrows(IOException::class.java) {
            session.replyAndFlush(
                "GET_PARAMETER * RTSP/1.0\r\nCSeq: 2\r\nContent-Length: 19\r\n\r\nwfd_video_formats\r\n",
                output,
                trace = null,
                noteReply = {},
            )
        }
        assertThat(thrown).isSameInstanceAs(failure)
        assertThat(output.toString(Charsets.US_ASCII.name())).contains("wfd_video_formats:")
    }
}
