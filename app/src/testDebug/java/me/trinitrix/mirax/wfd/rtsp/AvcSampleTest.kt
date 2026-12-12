package me.trinitrix.mirax.wfd.rtsp

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Checks attribution and timing against the independent fixed-timing AVC fixture. */
class AvcSampleTest {
    @Test
    fun parseFixed60Idr_reportsCroppedDimensionsAndVui() {
        val sample = checkNotNull(AvcSample.parse(fixed60AccessUnit())) { "Expected a sample for the fixed 60 Hz IDR" }
        assertEquals(64, sample.width)
        assertEquals(46, sample.height)
        assertEquals(0, sample.spsId)
        assertEquals(0, sample.ppsId)
        assertTrue(sample.progressive)
        assertEquals(1L, sample.numUnitsInTick)
        assertEquals(120L, sample.timeScale)
        assertEquals(true, sample.fixedFrameRate)
        assertEquals(false, sample.picStructPresent)
        assertEquals(60, sample.nominalHz)
    }

    @Test
    fun parseAmbiguousTiming_keepsRawValuesWithoutNominalRate() {
        val (sps, pps, idr) = fixtureNals()
        // avc-fixed-60.log:57-72 counts RBSP bits. One escape byte precedes RBSP byte 18.
        val variants = listOf(
            0x03 to Triple(120L, false, false), // fixed_frame_rate_flag cleared
            0x27 to Triple(120L, true, true), // pic_struct_present_flag set
            0x63 to Triple(121L, true, false), // 121 / (2 * 1) is not integral
        )
        for ((value, timing) in variants) {
            val sample = checkNotNull(AvcSample.parse(sps.withNalByte(19, 0x23, value) + pps + idr)) {
                "Missing sample for timing byte $value"
            }
            assertEquals(timing, Triple(sample.timeScale, sample.fixedFrameRate, sample.picStructPresent))
            assertEquals(1L, sample.numUnitsInTick)
            assertNull("nominal rate for timing byte $value", sample.nominalHz)
        }
    }

    @Test
    fun parseUnsignedTiming_preservesHighBits() {
        val (sps, pps, idr) = fixtureNals()
        // RBSP bits 82 and 114 are the high bits; both patches preserve the escape framing.
        val highScale = checkNotNull(AvcSample.parse(sps.withNalByte(15, 0x40, 0x60) + pps + idr))
        assertEquals(0x8000_0078L, highScale.timeScale)
        assertEquals(0x4000_003c, highScale.nominalHz)

        val highTick = checkNotNull(AvcSample.parse(sps.withNalByte(10, 0x40, 0x60) + pps + idr))
        assertEquals(0x8000_0001L, highTick.numUnitsInTick)
        assertNull(highTick.nominalHz)
    }

    @Test
    fun parseUnusableParameterSets_rejectsAttribution() {
        val (sps, pps, idr) = fixtureNals()
        val truncatedPps = pps.copyOf(pps.nalHeaderOffset() + 2) // Both IDs remain readable.
        for ((reason, bytes) in listOf(
            "missing SPS" to (pps + idr),
            "missing PPS" to (sps + idr),
            "PPS references absent SPS 1" to (sps + repackedPps(0xaa) + idr),
            "duplicate SPS" to (sps + sps + pps + idr),
            "duplicate PPS" to (sps + pps + pps + idr),
            "PPS arrives after IDR" to (sps + idr + pps),
            "active PPS repeats after IDR" to (sps + pps + idr + pps),
            "truncated PPS with both IDs" to (sps + truncatedPps + idr),
        )) {
            assertNull(reason, AvcSample.parse(bytes))
        }
    }

    @Test
    fun parseInvalidFirstVcl_doesNotTryLaterIdr() {
        val (sps, pps, idr) = fixtureNals()
        // avc-fixed-60.log:109-117 gives the NAL header and ue(v) slice prefix.
        for ((reason, first) in listOf(
            "non-IDR" to idr.withNalByte(0, 0x65, 0x61),
            "forbidden_zero_bit set" to idr.withNalByte(0, 0x65, 0xe5),
            "first_mb_in_slice=1" to idr.withNalByte(1, 0x88, 0x42).withNalByte(2, 0x84, 0x21),
            "absent PPS 1" to idr.withNalByte(2, 0x84, 0x41),
            "slice prefix ends before PPS ID" to idr.copyOf(idr.nalHeaderOffset() + 2),
        )) {
            assertNull(reason, AvcSample.parse(sps + pps + first + idr))
        }
    }

    @Test
    fun parseTruncatedIdr_rejectsMissingSliceQpDelta() {
        val (sps, pps, idr) = fixtureNals()
        // avc-fixed-60.log:118-124: six POC bits and two flags leave only 00 for slice_qp_delta.
        val truncated = idr.copyOf(idr.nalHeaderOffset() + 4).withNalByte(3, 0x00, 0x20)
        assertNull(AvcSample.parse(sps + pps + truncated))
    }

    @Test
    fun parsePpsQpBelowSpsBitDepthRange_rejectsAttribution() {
        val (sps, _, idr) = fixtureNals()
        // avc-fixed-60.log:80-102 with pic_init_qp_minus26 repacked as se(-27).
        val underflow = byteArrayOf(0, 0, 0, 1, 0x68, 0xeb.toByte(), 0xe0.toByte(), 0x6f, 0x2c, 0x8b.toByte())
        val minimum = underflow.withNalByte(3, 0x6f, 0x6b) // se(-26), the minimum for the 8-bit SPS.
        val plusOne = idr.withNalByte(3, 0x00, 0x01) // Slice QP itself is in range in both cases.
        assertEquals(60, AvcSample.parse(sps + minimum + plusOne)?.nominalHz)
        assertNull(AvcSample.parse(sps + underflow + plusOne))
    }

    @Test
    fun parseContradictoryContinuation_rejectsAttribution() {
        val (sps, pps, idr) = fixtureNals()
        // A noninitial slice in the supported ordered picture cannot switch from PPS 0 to PPS 1.
        val continuation = idr.withNalByte(1, 0x88, 0x42)
            .withNalByte(2, 0x84, 0x10)
            .withNalByte(3, 0x00, 0x40)
        assertNull(AvcSample.parse(sps + pps + repackedPps(0x5a) + idr + continuation))
    }

    @Test
    fun parseMatchingContinuation_preservesFirstIdrSample() {
        val (sps, pps, idr) = fixtureNals()
        // Repack the prefix with first_mb_in_slice=1, preserving PPS 0 and idr_pic_id=0.
        val continuation = idr.withNalByte(1, 0x88, 0x42).withNalByte(2, 0x84, 0x21)
        val first = checkNotNull(AvcSample.parse(sps + pps + idr))
        assertEquals(first, AvcSample.parse(sps + pps + idr + continuation))
    }

    @Test
    fun sizeApis_keepCropWithoutReadingVui() {
        val (sps, pps, idr) = fixtureNals()
        // At bit 68, omit VUI and write a new stop bit; the crop ends at bit 67.
        val truncatedVui = sps.copyOf(sps.nalHeaderOffset() + 9)
        val withoutVui = truncatedVui.withNalByte(8, 0xac, 0xa4)
        for (annexB in listOf(sps, withoutVui, truncatedVui)) {
            val offset = annexB.nalHeaderOffset()
            for (size in listOf(SpsParser.parseAnnexB(annexB), SpsParser.parseNal(annexB, offset, annexB.size - offset))) {
                val crop = checkNotNull(size)
                assertEquals(64, crop.width)
                assertEquals(46, crop.height)
            }
        }
        assertNull("debug observation requires complete declared VUI", AvcSample.parse(truncatedVui + pps + idr))
    }

    private fun fixed60AccessUnit(): ByteArray = checkNotNull(javaClass.getResourceAsStream("/avc-fixed-60.h264")) {
        "Missing avc-fixed-60.h264 test resource"
    }.use { it.readBytes() }

    private fun fixtureNals(): Triple<ByteArray, ByteArray, ByteArray> {
        val bytes = fixed60AccessUnit()
        val pps = nalStart(bytes, 0x68)
        val idr = nalStart(bytes, 0x65)
        return Triple(bytes.copyOfRange(0, pps), bytes.copyOfRange(pps, idr), bytes.copyOfRange(idr, bytes.size))
    }

    private fun nalStart(bytes: ByteArray, header: Byte): Int {
        val suffix = (0 until bytes.size - 3).first {
            bytes[it] == 0.toByte() && bytes[it + 1] == 0.toByte() && bytes[it + 2] == 1.toByte() &&
                bytes[it + 3] == header
        }
        return if (suffix > 0 && bytes[suffix - 1] == 0.toByte()) suffix - 1 else suffix
    }

    private fun ByteArray.nalHeaderOffset(): Int = indexOf(1.toByte()) + 1

    private fun ByteArray.withNalByte(offset: Int, expected: Int, replacement: Int): ByteArray = copyOf().apply {
        val index = nalHeaderOffset() + offset
        assertEquals("fixture NAL byte $offset", expected, this[index].toInt() and 0xff)
        this[index] = replacement.toByte()
    }

    /** avc-fixed-60.log:80-102 with either PPS or SPS ID expanded from ue(0) to ue(1). */
    private fun repackedPps(firstBodyByte: Int): ByteArray = byteArrayOf(
        0, 0, 0, 1, 0x68, firstBodyByte.toByte(), 0xf8.toByte(), 0xf2.toByte(), 0xc8.toByte(), 0xb0.toByte(),
    )
}
