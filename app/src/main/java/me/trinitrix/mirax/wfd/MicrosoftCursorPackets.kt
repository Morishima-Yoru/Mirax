package me.trinitrix.mirax.wfd

import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Parses the existing RTP-prefixed, bare and position-only compatibility payloads. */
object MicrosoftCursorPackets {
    const val RTP_HEADER_BYTES: Int = 12
    const val MSG_POSITION: Int = 0x01
    const val MSG_SHAPE_START: Int = 0x02
    const val MSG_SHAPE_CONTINUE: Int = 0x03
    const val IMAGE_DISABLED: Int = 0x01
    const val IMAGE_MASKED_COLOR_PNG: Int = 0x02
    const val IMAGE_COLOR_PNG: Int = 0x03
    internal const val MAX_IMAGE_BYTES = 65_536
    private val emptyImageChunk = byteArrayOf()

    /** A validated wire message; coordinates retain their signed 16-bit meaning. */
    sealed class Message {
        data class Position(val x: Int, val y: Int) : Message()
        data class ShapeStart(
            val totalImageBytes: Int,
            val imageId: Int,
            val x: Int,
            val y: Int,
            val imageType: Int,
            val hotspotX: Int,
            val hotspotY: Int,
            val imageChunk: ByteArray,
        ) : Message()
        data class ShapeContinue(
            val totalImageBytes: Int,
            val imageId: Int,
            val payloadOffset: Int,
            val imageChunk: ByteArray,
        ) : Message()
    }

    /**
     * Rejects malformed input before reading or copying its declared payload.
     * @param packet Full datagram backing array.
     * @param length Valid bytes, bounded by the actual array.
     * @return Validated message, or null without throwing for malformed lengths.
     */
    fun parse(packet: ByteArray, length: Int): Message? {
        if (length < 0 || length > packet.size) return null
        parseAt(packet, length, RTP_HEADER_BYTES)?.let { return it }
        parseAt(packet, length, 0)?.let { return it }
        // A recognized broken shape must not turn into a heuristic position.
        if (isShapeAt(packet, length, RTP_HEADER_BYTES) || isShapeAt(packet, length, 0)) return null
        return parseWin11Heuristic(packet, length)
    }

    private fun isShapeAt(packet: ByteArray, length: Int, offset: Int): Boolean =
        offset < length && (packet[offset].toInt() and 0xFF) in MSG_SHAPE_START..MSG_SHAPE_CONTINUE

    private fun parseWin11Heuristic(packet: ByteArray, length: Int): Message? {
        if (length != 60 && length != 48) return null
        val candidates = intArrayOf(12, 16, 20, 8, 4)
        for (off in candidates) {
            if (off + 8 > length) continue
            for (order in arrayOf(ByteOrder.LITTLE_ENDIAN, ByteOrder.BIG_ENDIAN)) {
                val x = ByteBuffer.wrap(packet, off, 4).order(order).int
                val y = ByteBuffer.wrap(packet, off + 4, 4).order(order).int
                if (x in 0..8192 && y in 0..8192) return Message.Position(x, y)
                val xs = ByteBuffer.wrap(packet, off, 2).order(order).short.toInt() and 0xFFFF
                val ys = ByteBuffer.wrap(packet, off + 2, 2).order(order).short.toInt() and 0xFFFF
                if (xs in 0..8192 && ys in 0..8192) return Message.Position(xs, ys)
            }
        }
        return null
    }

    private fun parseAt(packet: ByteArray, length: Int, offset: Int): Message? {
        if (offset > length || length - offset < 3) return null
        val body = ByteBuffer.wrap(packet, offset, length - offset).order(ByteOrder.BIG_ENDIAN)
        val type = body.get().toInt() and 0xFF
        if (type !in MSG_POSITION..MSG_SHAPE_CONTINUE) return null
        val size = body.short.toInt() and 0xFFFF
        if (size != length - offset) return null
        return when (type) {
            MSG_POSITION -> {
                if (body.remaining() != 4) return null
                Message.Position(body.short.toInt(), body.short.toInt())
            }
            MSG_SHAPE_START -> {
                if (body.remaining() < 15) return null
                val total = body.int
                val id = body.short.toInt() and 0xFFFF
                val x = body.short.toInt()
                val y = body.short.toInt()
                val imageType = body.get().toInt() and 0xFF
                val hx = body.short.toInt() and 0xFFFF
                val hy = body.short.toInt() and 0xFFFF
                if (imageType == IMAGE_DISABLED) {
                    if (total !in 0..MAX_IMAGE_BYTES) return null
                    return Message.ShapeStart(total, id, x, y, imageType, hx, hy, emptyImageChunk)
                }
                if (imageType != IMAGE_COLOR_PNG && imageType != IMAGE_MASKED_COLOR_PNG) return null
                if (total !in 1..MAX_IMAGE_BYTES || body.remaining() !in 1..total) return null
                val chunk = ByteArray(body.remaining())
                body.get(chunk)
                Message.ShapeStart(total, id, x, y, imageType, hx, hy, chunk)
            }
            MSG_SHAPE_CONTINUE -> {
                if (body.remaining() < 10) return null
                val total = body.int
                val id = body.short.toInt() and 0xFFFF
                val chunkOffset = body.int
                // Negative signed values represent unsupported unsigned high bits.
                if (total !in 1..MAX_IMAGE_BYTES || chunkOffset < 0 || chunkOffset > total) return null
                if (body.remaining() !in 1..(total - chunkOffset)) return null
                val chunk = ByteArray(body.remaining())
                body.get(chunk)
                Message.ShapeContinue(total, id, chunkOffset, chunk)
            }
            else -> null
        }
    }
}
