package me.trinitrix.mirax.wfd.rtsp

import java.io.ByteArrayOutputStream
import java.nio.charset.StandardCharsets

/**
 * Bounded accumulator for the RTSP control connection. Complete messages are
 * the header block plus a `Content-Length` body; partial reads stay buffered.
 *
 * Invalid framing or a message beyond the configured bounds sets [failed] and
 * discards buffered bytes. The owner must close the connection once failed.
 */
class RtspMessageBuffer {
    private val pending = ByteArrayOutputStream()

    /** True after the peer sent invalid framing or exceeded a buffer bound. */
    var failed: Boolean = false
        private set

    /**
     * Append [length] bytes from [data].
     *
     * @param data Source byte array.
     * @param length Number of bytes from the start of [data] to append.
     * @return false when the buffer already failed or this append exceeded its bound.
     */
    fun append(data: ByteArray, length: Int): Boolean {
        if (failed) return false
        if (length < 0) {
            fail()
            return false
        }
        if (length == 0) return true
        if (length > MAX_PENDING_BYTES - pending.size()) {
            fail()
            return false
        }
        pending.write(data, 0, length)
        return true
    }

    /**
     * Take the next complete message.
     *
     * @return Complete message, or null when more bytes are needed or [failed].
     */
    fun next(): String? {
        if (failed) return null
        val data = pending.toByteArray()
        val headerEnd = indexOfBlankLine(data)
        if (headerEnd < 0) {
            if (data.size > MAX_HEADER_BYTES) fail()
            return null
        }
        if (headerEnd > MAX_HEADER_BYTES) {
            fail()
            return null
        }
        val header = String(data, 0, headerEnd, StandardCharsets.US_ASCII)
        val bodyLength = contentLength(header) ?: run {
            fail()
            return null
        }
        val bodyStart = headerEnd + 4
        val total = bodyStart + bodyLength
        if (total > MAX_PENDING_BYTES) {
            fail()
            return null
        }
        if (data.size < total) {
            return null
        }
        pending.reset()
        pending.write(data, total, data.size - total)
        return String(data, 0, total, StandardCharsets.US_ASCII)
    }

    /** @return declared body bytes, or null for non-numeric, negative or oversized values. */
    private fun contentLength(header: String): Int? {
        for (line in header.split("\r\n")) {
            val colon = line.indexOf(':')
            if (colon > 0 && line.substring(0, colon).trim().equals("Content-Length", ignoreCase = true)) {
                val value = line.substring(colon + 1).trim().toIntOrNull() ?: return null
                return value.takeIf { it in 0..MAX_BODY }
            }
        }
        return 0
    }

    private fun fail() {
        failed = true
        pending.reset()
    }

    private fun indexOfBlankLine(data: ByteArray): Int {
        for (i in 0..data.size - 4) {
            if (data[i] == CR && data[i + 1] == LF && data[i + 2] == CR && data[i + 3] == LF) {
                return i
            }
        }
        return -1
    }

    companion object {
        const val MAX_HEADER_BYTES = 64 * 1024
        const val MAX_BODY = 1024 * 1024
        const val MAX_PENDING_BYTES = MAX_HEADER_BYTES + MAX_BODY + 64 * 1024
        private const val CR: Byte = '\r'.code.toByte()
        private const val LF: Byte = '\n'.code.toByte()
    }
}
