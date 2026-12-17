package me.trinitrix.mirax.synthetic

import java.nio.ByteBuffer
import me.trinitrix.mirax.wfd.rtsp.MpegTsDepacketizer

/** Muxes one 15 Hz AVC access unit at a time into loopback-sized RTP/MP2T datagrams. */
internal class SyntheticRtp {
    private var sequence = 0
    private var timestamp = 0L
    private var tableContinuity = 0
    private var videoContinuity = 0

    /** @return RTP PT33 packets for [accessUnit], including the program tables. */
    fun frame(accessUnit: ByteArray): List<ByteArray> {
        val pts = timestamp
        timestamp += 90_000 / FRAME_RATE
        require(accessUnit.size in 1..0xFFFF - 8)
        val pes = ByteBuffer.allocate(14 + accessUnit.size)
            .putInt(0x000001E0).putShort((8 + accessUnit.size).toShort())
            .put(0x80.toByte()).put(0x80.toByte()).put(5)
            .put((0x21 or (((pts shr 30).toInt() and 7) shl 1)).toByte())
            .put((pts shr 22).toByte()).put(((pts shr 14).toInt() or 1).toByte())
            .put((pts shr 7).toByte()).put(((pts shl 1).toInt() or 1).toByte())
            .put(accessUnit).array()
        val transport = buildList {
            add(MpegTsDepacketizer.tsPacket(0, true, tableContinuity, PAT))
            add(MpegTsDepacketizer.tsPacket(0x100, true, tableContinuity++, PMT))
            for (offset in pes.indices step TS_PAYLOAD) {
                val packet = MpegTsDepacketizer.tsPacket(0x101, offset == 0, videoContinuity++, EMPTY)
                val length = minOf(TS_PAYLOAD, pes.size - offset)
                val start = TS_SIZE - length
                if (length < TS_PAYLOAD) {
                    packet[3] = (packet[3].toInt() or 0x20).toByte()
                    packet[4] = (start - 5).toByte()
                    if (start > 5) packet[5] = 0
                }
                pes.copyInto(packet, start, offset, offset + length)
                add(packet)
            }
        }
        return transport.chunked(7).map { packets ->
            val payload = ByteArray(packets.size * TS_SIZE)
            packets.forEachIndexed { index, packet -> packet.copyInto(payload, index * TS_SIZE) }
            MpegTsDepacketizer.rtpWrap(payload).also { packet ->
                ByteBuffer.wrap(packet).putShort(2, sequence++.toShort()).putInt(4, pts.toInt()).putInt(8, SSRC)
            }
        }
    }

    companion object {
        const val FRAME_RATE = 15
        const val SSRC = 1
        private const val TS_SIZE = 188
        private const val TS_PAYLOAD = TS_SIZE - 4
        private val EMPTY = byteArrayOf()

        // PSI pointer, section, and MPEG-2 CRC for program 1 (PMT 0x100, AVC 0x101).
        private val PAT = byteArrayOf(
            0, 0, 0xB0.toByte(), 0x0D, 0, 1, 0xC1.toByte(), 0, 0, 0, 1, 0xE1.toByte(), 0,
            0xE8.toByte(), 0xF9.toByte(), 0x5E, 0x7D,
        )
        private val PMT = byteArrayOf(
            0, 2, 0xB0.toByte(), 0x12, 0, 1, 0xC1.toByte(), 0, 0, 0xE1.toByte(), 1, 0xF0.toByte(), 0,
            0x1B, 0xE1.toByte(), 1, 0xF0.toByte(), 0, 0x4F, 0xC4.toByte(), 0x3D, 0x1B,
        )
    }
}
