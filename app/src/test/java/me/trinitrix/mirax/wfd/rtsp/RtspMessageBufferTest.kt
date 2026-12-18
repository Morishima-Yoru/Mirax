package me.trinitrix.mirax.wfd.rtsp

import com.google.common.truth.Truth.assertThat
import java.nio.charset.StandardCharsets
import org.junit.Test

/** Bounded RTSP control framing through the public buffer seam. */
class RtspMessageBufferTest {
    @Test
    fun oversizedHeaderFailsInsteadOfGrowingWithoutBound() {
        val buffer = RtspMessageBuffer()
        val bytes = ByteArray(RtspMessageBuffer.MAX_HEADER_BYTES + 1) { 'A'.code.toByte() }

        assertThat(buffer.append(bytes, bytes.size)).isTrue()
        assertThat(buffer.next()).isNull()
        assertThat(buffer.failed).isTrue()
        assertThat(buffer.append(bytes, 1)).isFalse()
    }

    @Test
    fun invalidOrOversizedContentLengthFailsTheBuffer() {
        for (length in listOf("-1", "abc", (RtspMessageBuffer.MAX_BODY + 1).toString())) {
            val buffer = RtspMessageBuffer()
            val message = "SET_PARAMETER * RTSP/1.0\r\nCSeq: 1\r\nContent-Length: $length\r\n\r\n"
            val bytes = message.toByteArray(StandardCharsets.US_ASCII)

            assertThat(buffer.append(bytes, bytes.size)).isTrue()
            assertThat(buffer.next()).isNull()
            assertThat(buffer.failed).isTrue()
        }
    }

    @Test
    fun pipelinedMessagesPastPendingBoundFailTheBuffer() {
        val buffer = RtspMessageBuffer()
        val chunk = ByteArray(RtspMessageBuffer.MAX_PENDING_BYTES + 1) { 0x20 }

        assertThat(buffer.append(chunk, chunk.size)).isFalse()
        assertThat(buffer.failed).isTrue()
        assertThat(buffer.next()).isNull()
    }

    @Test
    fun validContentLengthRoundTripsAfterPartialReads() {
        val buffer = RtspMessageBuffer()
        val body = "wfd_video_formats\r\n"
        val message = "GET_PARAMETER * RTSP/1.0\r\nCSeq: 2\r\nContent-Length: ${body.length}\r\n\r\n$body"
        val bytes = message.toByteArray(StandardCharsets.US_ASCII)

        assertThat(buffer.append(bytes, bytes.size - 3)).isTrue()
        assertThat(buffer.next()).isNull()
        assertThat(buffer.failed).isFalse()
        assertThat(buffer.append(bytes.copyOfRange(bytes.size - 3, bytes.size), 3)).isTrue()
        assertThat(buffer.next()).isEqualTo(message)
        assertThat(buffer.failed).isFalse()
    }
}
