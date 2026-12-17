package me.trinitrix.mirax.wfd

import com.google.common.truth.Truth.assertThat
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder

class MicrosoftCursorPacketsTest {
    @Test
    fun parsePosition_readsSignedCoordsAfterRtpHeader() {
        val payload = ByteBuffer.allocate(12 + 7).order(ByteOrder.BIG_ENDIAN)
        // Minimal RTP header (12 zero bytes already).
        payload.position(12)
        payload.put(0x01)
        payload.putShort(0x0007)
        payload.putShort(13)
        payload.putShort(10)
        val packet = payload.array()

        val msg = MicrosoftCursorPackets.parse(packet, packet.size)
        assertThat(msg).isInstanceOf(MicrosoftCursorPackets.Message.Position::class.java)
        val pos = msg as MicrosoftCursorPackets.Message.Position
        assertThat(pos.x).isEqualTo(13)
        assertThat(pos.y).isEqualTo(10)
    }

    @Test
    fun parseShapeStart_readsHeaderAndChunk() {
        val image = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A)
        val packetMsgSize = (3 + 15 + image.size).toShort()
        val payload = ByteBuffer.allocate(12 + packetMsgSize).order(ByteOrder.BIG_ENDIAN)
        payload.position(12)
        payload.put(0x02)
        payload.putShort(packetMsgSize)
        payload.putInt(image.size)
        payload.putShort(0x1234)
        payload.putShort(12)
        payload.putShort(10)
        payload.put(0x03)
        payload.putShort(18)
        payload.putShort(15)
        payload.put(image)
        val packet = payload.array()

        val msg = MicrosoftCursorPackets.parse(packet, packet.size)
        assertThat(msg).isInstanceOf(MicrosoftCursorPackets.Message.ShapeStart::class.java)
        val shape = msg as MicrosoftCursorPackets.Message.ShapeStart
        assertThat(shape.totalImageBytes).isEqualTo(image.size)
        assertThat(shape.imageId).isEqualTo(0x1234)
        assertThat(shape.x).isEqualTo(12)
        assertThat(shape.y).isEqualTo(10)
        assertThat(shape.imageType).isEqualTo(MicrosoftCursorPackets.IMAGE_COLOR_PNG)
        assertThat(shape.hotspotX).isEqualTo(18)
        assertThat(shape.hotspotY).isEqualTo(15)
        assertThat(shape.imageChunk).isEqualTo(image)
    }

    @Test
    fun capabilityValue_advertisesPortAndMaxEdgeWithoutXor() {
        assertThat(MicrosoftCursorChannel.capabilityValue())
            .isEqualTo("none 0x0040 0x0040 4a3a")
    }

    @Test
    fun maskedFallbackCopiesOnlyZeroMaskPixels() {
        assertThat(MicrosoftCursorChannel.maskedCursorFallbackPixel(0x00123456)).isEqualTo(0xFF123456.toInt())
        assertThat(MicrosoftCursorChannel.maskedCursorFallbackPixel(0xFF123456.toInt())).isEqualTo(0)
        assertThat(MicrosoftCursorChannel.maskedCursorFallbackPixel(0x80123456.toInt())).isEqualTo(0)
    }

    @Test
    fun oversizedShapeDeclaration_rejectedWithoutThrowing() {
        for (total in listOf(65_537, Int.MAX_VALUE, Int.MIN_VALUE, -1, 0)) {
            val packet = shapeStartEnvelope().apply {
                putInt(total); putShort(1); putShort(0); putShort(0); put(3)
                putShort(0); putShort(0); put(1)
            }.array()
            assertRejected(packet)
        }
        val capped = shapeStartEnvelope().apply {
            putInt(65_536); putShort(1); putShort(0); putShort(0); put(3)
            putShort(0); putShort(0); put(1)
        }.array()
        assertThat(MicrosoftCursorPackets.parse(capped, capped.size))
            .isInstanceOf(MicrosoftCursorPackets.Message.ShapeStart::class.java)
        for (offset in listOf(-1, Int.MIN_VALUE, Int.MAX_VALUE, 9)) {
            assertRejected(shapeContinueEnvelope().apply { putInt(9); putShort(1); putInt(offset); put(1) }.array())
        }
        assertRejected(shapeContinueEnvelope(empty = true).apply { putInt(9); putShort(1); putInt(0) }.array())
    }

    @Test
    fun invalidLengthAndEnvelope_rejectedWithoutThrowing() {
        val packet = positionPacket()
        assertRejected(packet, -1)
        assertRejected(packet, packet.size + 1)
        assertRejected(packet.copyOf(packet.size + 1))
        val shortSize = packet.copyOf().also { it[14] = 6 }
        assertRejected(shortSize)
        val longSize = packet.copyOf().also { it[14] = 8 }
        assertRejected(longSize)
        for (size in 0 until packet.size) assertRejected(packet.copyOf(size))
    }

    @Test
    fun recognizedMalformedShapeIsNotRescuedByPositionHeuristic() {
        for (size in listOf(48, 60)) {
            for (offset in listOf(0, 12)) {
                val packet = ByteArray(size)
                packet[offset] = MicrosoftCursorPackets.MSG_SHAPE_START.toByte()
                assertRejected(packet)
            }
        }
    }

    @Test
    fun disabledShapeDeclaration_rejectsTrailingPayload() {
        val exact = ByteBuffer.allocate(12 + 3 + 15).order(ByteOrder.BIG_ENDIAN).apply {
            position(12); put(0x02); putShort((3 + 15).toShort())
            putInt(0); putShort(1); putShort(0); putShort(0); put(1); putShort(0); putShort(0)
        }.array()
        assertThat(MicrosoftCursorPackets.parse(exact, exact.size))
            .isInstanceOf(MicrosoftCursorPackets.Message.ShapeStart::class.java)
        val trailing = ByteBuffer.allocate(12 + 3 + 16).order(ByteOrder.BIG_ENDIAN).apply {
            position(12); put(0x02); putShort((3 + 16).toShort())
            putInt(0); putShort(1); putShort(0); putShort(0); put(1); putShort(0); putShort(0); put(0x7F)
        }.array()
        assertRejected(trailing)
    }

    @Test
    fun bareAndKnownPositionCompatibilityAreRetained() {
        val packet = positionPacket()
        val bare = MicrosoftCursorPackets.parse(packet.copyOfRange(12, packet.size), 7)
        assertThat(bare).isEqualTo(MicrosoftCursorPackets.Message.Position(-20, -10))
        for (size in listOf(48, 60)) {
            assertThat(MicrosoftCursorPackets.parse(ByteArray(size), size))
                .isEqualTo(MicrosoftCursorPackets.Message.Position(0, 0))
        }
    }

    /** Converts unexpected parser exceptions into a real assertion failure with cause. */
    private fun assertRejected(packet: ByteArray, length: Int = packet.size) {
        val result = try {
            MicrosoftCursorPackets.parse(packet, length)
        } catch (err: Exception) {
            throw AssertionError("Malformed public parser input must return null, not throw", err)
        }
        assertThat(result).isNull()
    }

    /** Builds the existing zero-RTP-header envelope without native networking. */
    private fun shapeStartEnvelope(): ByteBuffer =
        ByteBuffer.allocate(12 + 3 + 16).order(ByteOrder.BIG_ENDIAN).apply {
            position(12); put(0x02); putShort((3 + 16).toShort())
        }

    /** Builds the existing zero-RTP-header envelope without native networking. */
    private fun shapeContinueEnvelope(empty: Boolean = false): ByteBuffer =
        ByteBuffer.allocate(12 + 3 + (if (empty) 10 else 11)).order(ByteOrder.BIG_ENDIAN).apply {
            position(12); put(0x03); putShort((3 + (if (empty) 10 else 11)).toShort())
        }

    /** Signed coordinate fixture shared by framing and bare compatibility checks. */
    private fun positionPacket(): ByteArray = ByteBuffer.allocate(12 + 3 + 4).order(ByteOrder.BIG_ENDIAN).apply {
        position(12); put(0x01); putShort(7); putShort(-20); putShort(-10)
    }.array()
}
