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

private typealias AttributionBreak = (packets: List<ByteArray>, witness: ByteArray) -> Unit
private typealias PesHeaderMutation = (packet: ByteArray, pesOffset: Int) -> Unit

/** Verifies AVC observation through the synthetic RTP packetizer and demux. */
class AvcPesTest {
    private val fragmentedAccessUnit = byteArrayOf(0, 0, 0, 1, 0x65) + ByteArray(2_000) { 0x55 }
    private val shortAccessUnit = fragmentedAccessUnit.copyOf(6)
    private val largeAccessUnit by lazy { paddedIdr(65_536) }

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
            val pes = firstVideoPayloadOffset(packet)
            val header = ByteBuffer.wrap(packet)
            val length = if (zeroLength) 0 else header.getShort(pes + 4).toInt() + 1
            header.putShort(pes + 4, length.toShort())
            assertDelivery(listOf(packet to 1, source.frame(shortAccessUnit).single() to 1), 1)
        }
    }

    /** A literal zero length needs a valid next video header, not an inferred frame size. */
    @Test
    fun largeUnboundedPes_reportsFixedTimingOnceAtTheNextVideoStart() {
        val source = SyntheticRtp()
        val unit = largeAccessUnit
        val packets = source.literalZeroFrame(unit)
        val observed = mutableListOf<ByteArray>()
        val demux = MpegTsDepacketizer { _, bytes -> observed += bytes }
        val playback = MpegTsDepacketizer(null as MpegTsDepacketizer.AvcObserver?)
        for (packet in packets) {
            playback.pushRtp(packet, packet.size)
            demux.pushRtp(packet, packet.size, 1)
            assertThat(playback.poll()).isNull()
            assertThat(demux.poll()).isNull()
            assertThat(observed).isEmpty()
        }
        val boundary = source.frame(fragmentedAccessUnit).first()
        playback.pushRtp(boundary, boundary.size)
        demux.pushRtp(boundary, boundary.size, 1)
        assertThat(playback.poll()).isEqualTo(unit)
        assertThat(demux.poll()).isEqualTo(unit)
        assertThat(playback.poll()).isNull()
        assertThat(demux.poll()).isNull()
        assertThat(observed).hasSize(1)
        assertThat(observed.single()).isEqualTo(unit)
        assertThat(AvcSample.parse(observed.single())?.nominalHz).isEqualTo(60)
    }

    /** Consecutive zero-length headers close earlier units without relaxing either size limit. */
    @Test
    fun literalZeroPes_observesOnlyWithinInclusiveBounds() {
        val source = SyntheticRtp()
        val below = paddedIdr(65_535)
        val max = paddedIdr(262_144)
        val above = paddedIdr(262_145)
        val belowPackets = source.literalZeroFrame(below)
        val maxPackets = source.literalZeroFrame(max)
        val abovePackets = source.literalZeroFrame(above)
        val packets = belowPackets + maxPackets + abovePackets + source.frame(fragmentedAccessUnit)
        val maxEnd = belowPackets.size + maxPackets.size
        assertDelivery(
            packets.map { it to 1 }, maxEnd, packets.lastIndex,
            flushedAt = mapOf(belowPackets.size to below, maxEnd to max, maxEnd + abovePackets.size to above),
        )
        assertThat(AvcSample.parse(max)?.nominalHz).isEqualTo(60)
        assertThat(AvcSample.parse(above)).isNull()
    }

    /** Playback still flushes even when one of the PES headers cannot establish attribution. */
    @Test
    fun largeUnboundedPes_rejectsInvalidStartOrWitness() {
        for (atStart in listOf(true, false)) {
            for ((offset, value) in listOf(6 to 0, 7 to 0x40, 9 to 0x20)) {
                assertRejectedHeader(atStart) { packet, pes -> packet[pes + offset] = value.toByte() }
            }
            assertRejectedHeader(atStart) { packet, pes -> ByteBuffer.wrap(packet).putShort(pes + 4, 7) }
        }
        for ((offset, value) in listOf(2 to 0, 3 to 0xe1, 8 to 0xff)) {
            assertRejectedHeader { packet, pes -> packet[pes + offset] = value.toByte() }
        }
        assertRejectedHeader { packet, pes ->
            val tail = FIRST_VIDEO_TS + TS_PACKET_BYTES - 8
            packet.copyInto(packet, tail, pes, pes + 8)
            packet.fill(0xff.toByte(), FIRST_VIDEO_TS + 6, tail)
            packet[FIRST_VIDEO_TS + 3] = (packet[FIRST_VIDEO_TS + 3].toInt() or 0x20).toByte()
            packet[FIRST_VIDEO_TS + 4] = (tail - FIRST_VIDEO_TS - 5).toByte()
            packet[FIRST_VIDEO_TS + 5] = 0
        }
    }

    /** A positive length with room for only one data byte cannot cover this TS payload. */
    @Test
    fun largeUnboundedPes_rejectsWitnessWithImpossibleDeclaredLength() {
        assertRejectedHeader { packet, pes -> ByteBuffer.wrap(packet).putShort(pes + 4, 9) }
    }

    /** Only actual stuffing counts toward the literal-zero opener's header limit. */
    @Test
    fun largeUnboundedPes_limitsOpenerHeaderStuffing() {
        assertPesHeaderStuffing(32, inOpener = true)
        assertPesHeaderStuffing(33, inOpener = true)
    }

    /** At the limit both units are observed in order; over it only the bounded unit is observed. */
    @Test
    fun largeUnboundedPes_limitsWitnessHeaderStuffing() {
        assertPesHeaderStuffing(32, inOpener = false)
        assertPesHeaderStuffing(33, inOpener = false)
    }

    /** Fresh tables recover bounded observation, not attribution of the previously open unit. */
    @Test
    fun largeUnboundedPes_requiresUninterruptedAttribution() {
        /**
         * Checks that only the bounded witness is observed after losing attribution.
         *
         * @param epoch observer epoch of the witness packet
         * @param interrupt mutation of the transport or program mapping before recovery
         */
        fun assertBoundedRecovery(epoch: Int = 1, interrupt: AttributionBreak = { _, _ -> }) {
            val source = SyntheticRtp()
            val packets = source.literalZeroFrame(largeAccessUnit)
            val witness = source.frame(shortAccessUnit).single()
            interrupt(packets, witness)
            assertDelivery(
                packets.map { it to 1 } + (witness to epoch),
                flushedAt = mapOf(packets.size to largeAccessUnit),
                observedPayloadsAt = mapOf(packets.size to listOf(shortAccessUnit)),
            )
        }
        for ((offset, mask) in listOf(3 to 3, 11 to 3, RTP_HEADER_BYTES + 3 to 1, RTP_HEADER_BYTES + 1 to 0x80)) {
            assertBoundedRecovery { packets, _ -> packets[1][offset] = (packets[1][offset].toInt() xor mask).toByte() }
        }
        assertBoundedRecovery { packets, _ -> markHevcPmt(packets.last { it[RTP_HEADER_BYTES + 2] == 0.toByte() }) }
        assertBoundedRecovery { _, witness ->
            val pmt = RTP_HEADER_BYTES + TS_PACKET_BYTES + 5
            witness[pmt + 9] = 2
            witness[pmt + 14] = 2
            // MPEG-2 CRC-32 of the PMT with the PCR and AVC PID changed to 0x102.
            ByteBuffer.wrap(witness).putInt(pmt + 17, 0xa14fadcc.toInt())
            witness[FIRST_VIDEO_TS + 2] = 2
        }
        assertBoundedRecovery(epoch = 2)
    }

    /** An exception at the boundary disables only the observer, not either unit's delivery. */
    @Test
    fun observerFailure_stillDeliversVideo() {
        val source = SyntheticRtp()
        val packets = source.literalZeroFrame(largeAccessUnit)
        val boundaries = List(2) { source.frame(shortAccessUnit).single() }
        assertDelivery(
            (packets + boundaries).map { it to 1 }, packets.size,
            flushedAt = mapOf(packets.size to largeAccessUnit),
        ) { unit ->
            assertThat(unit).isEqualTo(largeAccessUnit)
            throw IOException("Observer test failure")
        }
    }

    /**
     * Exercises the stuffing limit without changing the PTS or either media payload.
     *
     * @param stuffingBytes 0xff bytes to place after the PTS in the PES header
     * @param inOpener true to pad the literal-zero opener; false to pad the bounded witness
     */
    private fun assertPesHeaderStuffing(stuffingBytes: Int, inOpener: Boolean) {
        val source = SyntheticRtp()
        val stuffing = ByteArray(stuffingBytes) { 0xff.toByte() }
        val packets = source.literalZeroFrame(if (inOpener) stuffing + largeAccessUnit else largeAccessUnit)
        val witness = source.frame(if (inOpener) shortAccessUnit else stuffing + shortAccessUnit).single()
        val stuffed = if (inOpener) packets.first() else witness
        val headerLengthOffset = firstVideoPayloadOffset(stuffed) + 8
        // Include the leading 0xff bytes in the header, not the media payload.
        stuffed[headerLengthOffset] = (stuffed[headerLengthOffset].toInt() + stuffingBytes).toByte()
        val expected = if (stuffingBytes == 32) listOf(largeAccessUnit, shortAccessUnit) else listOf(shortAccessUnit)
        assertDelivery(
            (packets + witness).map { it to 1 },
            flushedAt = mapOf(packets.size to largeAccessUnit),
            observedPayloadsAt = mapOf(packets.size to expected),
        )
    }

    /**
     * Checks that mutating a header prevents observation but still flushes the prior payload.
     *
     * @param atStart true to mutate the opener; false to mutate the witness
     * @param mutate edit of the packet at its PES header offset
     */
    private fun assertRejectedHeader(atStart: Boolean = false, mutate: PesHeaderMutation) {
        val source = SyntheticRtp()
        val packets = source.literalZeroFrame(largeAccessUnit)
        val witness = source.frame(fragmentedAccessUnit).first()
        val target = if (atStart) packets.first() else witness
        mutate(target, firstVideoPayloadOffset(target))
        assertDelivery((packets + witness).map { it to 1 }, flushedAt = mapOf(packets.size to largeAccessUnit))
    }

    /**
     * Pads the fixed-timing fixture with an Annex B filler NAL.
     *
     * @param size target access-unit size in bytes
     * @return padded AVC access unit
     */
    private fun paddedIdr(size: Int): ByteArray {
        val idr = checkNotNull(javaClass.getResourceAsStream("/avc-fixed-60.h264")).use { it.readBytes() }
        return idr + byteArrayOf(0, 0, 1, 12) + ByteArray(size - idr.size - 5) { 0xff.toByte() } + 0x80.toByte()
    }

    /**
     * Keeps the mux's counters, replacing each continuation header with the filler it displaced.
     *
     * @param unit padded AVC access unit
     * @return RTP datagrams for one literal-zero PES
     */
    private fun SyntheticRtp.literalZeroFrame(unit: ByteArray): List<ByteArray> = buildList {
        val chunks = (unit.size - 1) / 32_768 + 1
        for (chunk in 0 until chunks) {
            val start = chunk * unit.size / chunks
            val end = (chunk + 1) * unit.size / chunks
            val headerBytes = if (chunk == 0) 0 else 14
            val packets = frame(unit.copyOfRange(start + headerBytes, end))
            val first = packets.first()
            val pes = firstVideoPayloadOffset(first)
            if (chunk == 0) {
                ByteBuffer.wrap(first).putShort(pes + 4, 0)
            } else {
                first[FIRST_VIDEO_TS + 1] = (first[FIRST_VIDEO_TS + 1].toInt() and 0xbf).toByte()
                first.fill(0xff.toByte(), pes, pes + headerBytes)
            }
            addAll(packets)
        }
    }

    /**
     * Locates the synthetic frame's first video TS payload after any adaptation field.
     * @param packet first RTP datagram of a synthetic frame
     * @return payload byte offset in [packet]
     */
    private fun firstVideoPayloadOffset(packet: ByteArray): Int {
        val start = FIRST_VIDEO_TS + 4
        return if ((packet[FIRST_VIDEO_TS + 3].toInt() and 0x20) != 0) {
            start + 1 + (packet[start].toInt() and 0xff)
        } else {
            start
        }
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

    /**
     * Builds a short frame advertised as HEVC.
     * @param source muxer whose counters are carried forward
     * @return RTP datagram with a CRC-valid HEVC PMT
     */
    private fun hevcMappedFrame(source: SyntheticRtp): ByteArray =
        source.frame(shortAccessUnit).single().also(::markHevcPmt)

    /**
     * Marks the synthetic datagram's video stream as HEVC and updates the PMT CRC.
     * @param packet first RTP datagram of a synthetic frame, edited in place
     */
    private fun markHevcPmt(packet: ByteArray) {
        val pmt = RTP_HEADER_BYTES + TS_PACKET_BYTES + 5
        packet[pmt + 12] = 0x24
        // MPEG-2 CRC-32 of SyntheticRtp's PMT section with stream type 0x24.
        ByteBuffer.wrap(packet).putInt(pmt + 17, 0x75791EAA)
    }

    /**
     * Compares playback with and without the observer and checks observations after each datagram.
     *
     * @param inputs RTP datagrams paired with their observer epochs
     * @param observedAfter indices expecting one observation when no payloads are specified
     * @param flushedAt expected first playback payload at selected datagram indices
     * @param observedPayloadsAt ordered observer payloads at selected datagram indices
     * @param onObservation callback hook for injecting observer failure
     */
    private fun assertDelivery(
        inputs: List<Pair<ByteArray, Int>>,
        vararg observedAfter: Int,
        flushedAt: Map<Int, ByteArray> = emptyMap(),
        observedPayloadsAt: Map<Int, List<ByteArray>> = emptyMap(),
        onObservation: (ByteArray) -> Unit = {},
    ) {
        val observations = mutableListOf<Pair<Int, ByteArray>>()
        val demux = MpegTsDepacketizer { epoch, unit ->
            observations += epoch to unit
            onObservation(unit)
        }
        val legacy = MpegTsDepacketizer(null as MpegTsDepacketizer.AvcObserver?)
        for ((index, input) in inputs.withIndex()) {
            val (packet, epoch) = input
            legacy.pushRtp(packet, packet.size)
            demux.pushRtp(packet, packet.size, epoch)
            flushedAt[index]?.let { unit ->
                assertThat(legacy.poll()).isEqualTo(unit)
                assertThat(demux.poll()).isEqualTo(unit)
            }
            while (true) {
                val expected = legacy.poll()
                assertThat(demux.poll()).isEqualTo(expected)
                if (expected == null) break
            }
            val expectedPayloads = observedPayloadsAt[index]
            val expectedCount = expectedPayloads?.size ?: if (index in observedAfter) 1 else 0
            assertWithMessage("Observer epochs after RTP packet %s", index).that(observations.map { it.first })
                .containsExactlyElementsIn(List(expectedCount) { epoch }).inOrder()
            expectedPayloads?.forEachIndexed { sample, payload ->
                assertWithMessage("Observer payload %s after RTP packet %s", sample, index)
                    .that(observations[sample].second).isEqualTo(payload)
            }
            observations.clear()
        }
    }
}
