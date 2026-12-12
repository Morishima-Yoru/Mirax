package me.trinitrix.mirax.wfd.rtsp

import com.google.common.truth.Truth.assertThat
import com.google.common.truth.Truth.assertWithMessage
import java.io.IOException
import java.nio.ByteBuffer
import me.trinitrix.mirax.synthetic.SyntheticRtp
import org.junit.Test

private const val RTP_HEADER_BYTES = 12
private const val TS_PACKET_BYTES = 188
private const val FIRST_VIDEO_TS = RTP_HEADER_BYTES + 2 * TS_PACKET_BYTES

/** Verifies AVC observation through the synthetic RTP packetizer and demux. */
class AvcPesTest {
    private val fragmentedAccessUnit = byteArrayOf(0, 0, 0, 1, 0x65) + ByteArray(2_000) { 0x55 }
    private val shortAccessUnit = fragmentedAccessUnit.copyOf(6)

    /** The observer sees the same complete access unit that reaches the video queue. */
    @Test
    fun completeAvcAcrossDatagrams_preservesPollOutputAndReportsEpochOnce() {
        val accessUnit = fragmentedAccessUnit
        val packets = SyntheticRtp().frame(accessUnit)
        assertThat(packets.size).isGreaterThan(1)

        val observations = mutableListOf<Pair<Int, ByteArray>>()
        val demux = MpegTsDepacketizer { epoch, unit -> observations += epoch to unit }
        for (packet in packets.dropLast(1)) {
            demux.pushRtp(packet, packet.size, 1)
        }
        assertThat(observations).isEmpty()
        assertThat(demux.poll()).isNull()

        val last = packets.last()
        demux.pushRtp(last, last.size, 1)
        val observationsAtCompletion = observations.toList()

        assertThat(demux.poll()).isEqualTo(accessUnit)
        assertThat(demux.poll()).isNull()
        assertThat(observationsAtCompletion).hasSize(1)
        val (epoch, observedUnit) = observationsAtCompletion.single()
        assertThat(epoch).isEqualTo(1)
        assertThat(observedUnit).isEqualTo(accessUnit)
    }

    /** Resume in the same epoch without accepting a replay, a new SSRC, or stale maps. */
    @Test
    fun unattributableInterval_recoversOnFreshProgramTables() {
        val source = SyntheticRtp()
        val first = source.frame(shortAccessUnit).single()
        val skipped = source.frame(shortAccessUnit).single()
        val clean = source.frame(shortAccessUnit).single()
        val prefix = listOf(first to 1, skipped to 0)
        assertDelivery(prefix + (clean to 1), 0, 2)

        val foreign = clean.copyOf().apply { this[11] = 2 }
        assertDelivery(prefix + listOf(first to 1, foreign to 1, clean to 1), 0, 4)

        val mapless = clean.copyOf(RTP_HEADER_BYTES) + clean.copyOfRange(FIRST_VIDEO_TS, clean.size)
        val next = source.frame(shortAccessUnit).single()
        assertDelivery(prefix + listOf(mapless to 1, next to 1), 0, 3)
    }

    /** Keep video TS bytes intact so only RTP attribution or an epoch change rejects the sample. */
    @Test
    fun rtpDiscontinuityOrEpochChange_doesNotObserveOpenPes() {
        // Change the second RTP sequence from 1 to 2 or 0, or its SSRC from 1 to 2.
        for ((offset, value) in listOf(3 to 2, 3 to 0, 11 to 2)) {
            val packets = SyntheticRtp().frame(fragmentedAccessUnit)
            packets.last()[offset] = value.toByte()
            assertDelivery(packets.map { it to 1 })
        }
        val packets = SyntheticRtp().frame(fragmentedAccessUnit)
        assertDelivery(packets.mapIndexed { index, packet -> packet to if (index == 0) 1 else 2 })
    }

    /** Neither a continuity mismatch nor TEI on the continuation earns a sample. */
    @Test
    fun videoTsError_doesNotObserveOpenPes() {
        for ((offset, mask) in listOf(3 to 1, 1 to 0x80)) {
            val packets = SyntheticRtp().frame(fragmentedAccessUnit)
            val last = packets.last()
            val headerByte = RTP_HEADER_BYTES + offset
            last[headerByte] = (last[headerByte].toInt() xor mask).toByte()
            assertDelivery(packets.map { it to 1 })
        }
    }

    /** A CRC-valid HEVC mapping still reaches the video queue but is not AVC. */
    @Test
    fun hevcPmt_doesNotObserveAvc() {
        assertDelivery(listOf(hevcMappedFrame(SyntheticRtp()) to 1))
    }

    /** The PAT pointer gap may carry stuffing but not an unexplained section fragment. */
    @Test
    fun patPointerGap_requiresStuffing() = assertPsiPointerFraming(RTP_HEADER_BYTES)

    /** The PMT pointer gap may carry stuffing but not an unexplained section fragment. */
    @Test
    fun pmtPointerGap_requiresStuffing() = assertPsiPointerFraming(RTP_HEADER_BYTES + TS_PACKET_BYTES)

    /** A later PES start flushes legacy output without crediting the earlier PES. */
    @Test
    fun prematureOrZeroLengthPes_onlyObservesTheNextCompletePes() {
        for (zeroLength in listOf(false, true)) {
            val source = SyntheticRtp()
            val packet = source.frame(shortAccessUnit).single()
            val pes = FIRST_VIDEO_TS + 5 + (packet[FIRST_VIDEO_TS + 4].toInt() and 0xFF)
            val header = ByteBuffer.wrap(packet)
            val length = if (zeroLength) 0 else header.getShort(pes + 4).toInt() + 1
            header.putShort(pes + 4, length.toShort())
            assertDelivery(listOf(packet to 1, source.frame(shortAccessUnit).single() to 1), 1)
        }
    }

    /** An unexpected callback exception disables only the observer. */
    @Test
    fun observerFailure_stillDeliversVideo() {
        val source = SyntheticRtp()
        var attempted = 0
        val demux = MpegTsDepacketizer { _, _ ->
            attempted++
            throw IOException("Observer test failure")
        }
        repeat(2) {
            val packet = source.frame(shortAccessUnit).single()
            demux.pushRtp(packet, packet.size, 1)
            assertThat(demux.poll()).isEqualTo(shortAccessUnit)
            assertThat(demux.poll()).isNull()
        }
        assertThat(attempted).isEqualTo(1)
    }

    private fun assertPsiPointerFraming(tableOffset: Int) {
        val source = SyntheticRtp()
        val hevc = hevcMappedFrame(source)
        val corrupt = source.frame(shortAccessUnit).single()
        val stuffed = source.frame(shortAccessUnit).single()
        val pointer = tableOffset + 4
        val section = pointer + 1
        val gap = 3
        for (packet in listOf(corrupt, stuffed)) {
            // Move the section and its CRC intact into the existing TS stuffing.
            packet.copyInto(packet, section + gap, section, tableOffset + TS_PACKET_BYTES - gap)
            packet[pointer] = gap.toByte()
            packet.fill(0xFF.toByte(), section, section + gap)
        }
        corrupt[section + 1] = 0
        assertDelivery(listOf(hevc to 1, corrupt to 1, stuffed to 1), 2)
    }

    private fun hevcMappedFrame(source: SyntheticRtp): ByteArray {
        val packet = source.frame(shortAccessUnit).single()
        val pmt = RTP_HEADER_BYTES + TS_PACKET_BYTES + 5
        packet[pmt + 12] = 0x24
        // MPEG-2 CRC-32 of SyntheticRtp's PMT section with stream type 0x24.
        ByteBuffer.wrap(packet).putInt(pmt + 17, 0x75791EAA)
        return packet
    }

    /** Checks every queued access unit against the two-argument path. */
    private fun assertDelivery(inputs: List<Pair<ByteArray, Int>>, vararg observedAfter: Int) {
        val epochs = mutableListOf<Int>()
        val demux = MpegTsDepacketizer { epoch, _ -> epochs += epoch }
        val legacy = MpegTsDepacketizer()
        for ((index, input) in inputs.withIndex()) {
            val (packet, epoch) = input
            legacy.pushRtp(packet, packet.size)
            demux.pushRtp(packet, packet.size, epoch)
            while (true) {
                val expected = legacy.poll()
                assertThat(demux.poll()).isEqualTo(expected)
                if (expected == null) break
            }
            assertWithMessage("Observer epochs after RTP packet %s", index).that(epochs)
                .containsExactlyElementsIn(if (index in observedAfter) listOf(epoch) else emptyList())
            epochs.clear()
        }
    }
}
