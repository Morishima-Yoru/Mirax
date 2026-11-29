package me.trinitrix.mirax.wfd.rtsp

import com.google.common.truth.Truth.assertThat
import me.trinitrix.mirax.wfd.AvcTestBytes
import org.junit.Test

/**
 * N10 boundary fixtures for SPS VUI/HRD/POC and DPB limits.
 *
 * Expected values come from the freely available ITU-T Rec. H.264 text:
 * - E.2.1: chroma_sample_loc_type_* 0..5, num_units_in_tick/time_scale > 0,
 *   max_bytes_per_pic_denom/max_bits_per_mb_denom/log2_max_mv_length_* 0..16,
 *   max_num_reorder_frames 0..max_dec_frame_buffering,
 *   max_dec_frame_buffering >= max_num_ref_frames,
 *   low_delay_hrd_flag shall be 0 when fixed_frame_rate_flag is 1.
 * - E.2.2: bit_rate_value_minus1/cpb_size_value_minus1 0..2^32-2 with strict
 *   increase and non-increase over SchedSelIdx; cpb_cnt_minus1 0..31 and 0 when
 *   low_delay_hrd_flag is 1.
 * - 7.4.2.1.1: max_num_ref_frames 0..MaxDpbFrames, POC offsets -2^31+1..2^31-1.
 * - 7.4.1: nal_ref_idc shall not be 0 for SPS/PPS NAL units.
 * - A.3.1: MaxDpbFrames = Min(MaxDpbMbs / (PicWidthInMbs * FrameHeightInMbs), 16).
 *
 * Fixtures are syntax-level only: nothing here proves decodability.
 */
class SpsParserVuiTest {

    /** Default geometry: 12x9 macroblocks (192x144) at level 1.0, MaxDpbFrames = 3. */
    private fun sps(
        vui: Vui = Vui(),
        maxNumRefFrames: Int = 1,
        picOrderCntType: Int = 0,
        offsetForNonRefPic: Long = 0L,
        refFrameOffsets: List<Long> = emptyList(),
        constraintFlags: Int = 0,
    ): ByteArray = AvcTestBytes.spsWithVui(
        maxNumRefFrames = maxNumRefFrames,
        picOrderCntType = picOrderCntType,
        offsetForNonRefPic = offsetForNonRefPic,
        refFrameOffsets = refFrameOffsets,
        constraintFlags = constraintFlags,
    ) { writeVui(vui) }

    private fun parse(annexB: ByteArray): SpsParser.SpsInfo? =
        SpsParser.parseSps(annexB, 4, annexB.size - 4)

    private fun parsePps(annexB: ByteArray): SpsParser.PpsInfo? =
        SpsParser.parsePps(annexB, 4, annexB.size - 4)

    // --- E.2.1 chroma_sample_loc_type_* (range 0..5) ---

    @Test
    fun chromaSampleLocType_zeroToFiveAccepted() {
        assertThat(parse(sps(Vui(chromaTop = 5, chromaBottom = 0)))).isNotNull()
        assertThat(parse(sps(Vui(chromaTop = 0, chromaBottom = 5)))).isNotNull()
    }

    @Test
    fun chromaSampleLocType_sixRejected() {
        assertThat(parse(sps(Vui(chromaTop = 6)))).isNull()
        assertThat(parse(sps(Vui(chromaTop = 0, chromaBottom = 6)))).isNull()
    }

    // --- E.2.1 num_units_in_tick / time_scale (u(32), both greater than 0) ---

    @Test
    fun numUnitsInTick_zeroRejected() {
        assertThat(parse(sps(Vui(numUnitsInTick = 0L, timeScale = 1L)))).isNull()
    }

    @Test
    fun timeScale_zeroRejected() {
        assertThat(parse(sps(Vui(numUnitsInTick = 1L, timeScale = 0L)))).isNull()
    }

    @Test
    fun timingInfo_maxUint32Accepted() {
        val max = 0xFFFF_FFFFL
        assertThat(parse(sps(Vui(numUnitsInTick = max, timeScale = max)))).isNotNull()
    }

    // --- E.2.2 HRD parameters ---

    @Test
    fun hrdBitRate_minus1MaxAccepted() {
        val max = 0xFFFF_FFFEL
        assertThat(parse(sps(Vui(hrd = listOf(max to max))))).isNotNull()
    }

    @Test
    fun hrdBitRate_orderRejected() {
        // bit_rate_value_minus1 shall increase for SchedSelIdx > 0.
        assertThat(parse(sps(Vui(hrd = listOf(7L to 9L, 7L to 9L))))).isNull()
    }

    @Test
    fun hrdCpbSize_orderRejected() {
        // cpb_size_value_minus1 shall not increase for SchedSelIdx > 0.
        assertThat(parse(sps(Vui(hrd = listOf(0L to 5L, 1L to 6L))))).isNull()
    }

    // --- E.2.1 bitstream restriction ranges ---

    @Test
    fun maxBytesPerPicDenom_seventeenRejected() {
        assertThat(parse(sps(Vui(restriction = true, maxBytesPerPicDenom = 17)))).isNull()
    }

    @Test
    fun maxBitsPerMbDenom_seventeenRejected() {
        assertThat(parse(sps(Vui(restriction = true, maxBitsPerMbDenom = 17)))).isNull()
    }

    @Test
    fun log2MaxMvLength_seventeenRejected() {
        assertThat(parse(sps(Vui(restriction = true, log2MaxMvHorizontal = 17)))).isNull()
        assertThat(parse(sps(Vui(restriction = true, log2MaxMvVertical = 17)))).isNull()
    }

    @Test
    fun bitstreamRestriction_sixteenAccepted() {
        val vui = Vui(
            restriction = true,
            maxBytesPerPicDenom = 16,
            maxBitsPerMbDenom = 16,
            log2MaxMvHorizontal = 16,
            log2MaxMvVertical = 16,
            maxNumReorderFrames = 0,
            maxDecFrameBuffering = 1,
        )
        assertThat(parse(sps(vui))).isNotNull()
    }

    // --- E.2.1 reorder/buffering relations and A.3.1 MaxDpbFrames ---

    @Test
    fun maxNumReorderFrames_aboveBufferingRejected() {
        val vui = Vui(restriction = true, maxNumReorderFrames = 2, maxDecFrameBuffering = 1)
        assertThat(parse(sps(vui, maxNumRefFrames = 0))).isNull()
    }

    @Test
    fun maxDecFrameBuffering_belowMaxNumRefFramesRejected() {
        val vui = Vui(restriction = true, maxNumReorderFrames = 0, maxDecFrameBuffering = 1)
        assertThat(parse(sps(vui, maxNumRefFrames = 2))).isNull()
    }

    @Test
    fun maxDecFrameBuffering_aboveMaxDpbFramesRejected() {
        // Level 1.0 gives MaxDpbMbs = 396; 396 / (12 * 9) = 3.
        val vui = Vui(restriction = true, maxNumReorderFrames = 0, maxDecFrameBuffering = 4)
        assertThat(parse(sps(vui))).isNull()
    }

    @Test
    fun maxNumRefFrames_aboveMaxDpbFramesRejected() {
        assertThat(parse(sps(maxNumRefFrames = 4))).isNull()
    }

    @Test
    fun maxNumRefFrames_atMaxDpbFramesAccepted() {
        val vui = Vui(restriction = true, maxNumReorderFrames = 3, maxDecFrameBuffering = 3)
        assertThat(parse(sps(vui, maxNumRefFrames = 3))).isNotNull()
    }

    // --- 7.4.2.1.1 picture order count offsets (-2^31+1 .. 2^31-1) ---

    @Test
    fun pocOffset_maxAccepted() {
        val s = sps(picOrderCntType = 1, offsetForNonRefPic = 2_147_483_647L)
        assertThat(parse(s)).isNotNull()
    }

    @Test
    fun pocOffset_minAccepted() {
        val s = sps(picOrderCntType = 1, offsetForNonRefPic = -2_147_483_647L)
        assertThat(parse(s)).isNotNull()
    }

    @Test
    fun pocRefFrameOffset_maxAccepted() {
        val s = sps(picOrderCntType = 1, refFrameOffsets = listOf(2_147_483_647L))
        assertThat(parse(s)).isNotNull()
    }

    @Test
    fun pocOffsetOutOfRange_rejected() {
        val s = sps(picOrderCntType = 1, offsetForNonRefPic = 2_147_483_648L)
        assertThat(parse(s)).isNull()
    }

    @Test
    fun pocCycleAbove255_rejected() {
        val s = sps(picOrderCntType = 1, refFrameOffsets = List(256) { 0L })
        assertThat(parse(s)).isNull()
    }

    // --- E.2.1 low_delay_hrd_flag cross-field constraints ---

    @Test
    fun lowDelayHrd_withFixedFrameRateRejected() {
        val vui = Vui(
            numUnitsInTick = 1L,
            timeScale = 60L,
            fixedFrameRate = true,
            hrd = listOf(0L to 0L),
            lowDelay = true,
        )
        assertThat(parse(sps(vui))).isNull()
    }

    @Test
    fun lowDelayHrd_withCpbCntNonZeroRejected() {
        val vui = Vui(hrd = listOf(0L to 0L, 1L to 0L), lowDelay = true)
        assertThat(parse(sps(vui))).isNull()
    }

    @Test
    fun lowDelayHrd_withSingleCpbAccepted() {
        val vui = Vui(hrd = listOf(0L to 0L), lowDelay = true)
        assertThat(parse(sps(vui))).isNotNull()
    }

    // --- 7.4.1 nal_ref_idc and reserved_zero_2bits ---

    @Test
    fun spsNalRefIdcZero_rejected() {
        val nal = sps()
        nal[4] = 0x07 // nal_ref_idc = 0, nal_unit_type = 7
        assertThat(parse(nal)).isNull()
    }

    @Test
    fun ppsNalRefIdcZero_rejected() {
        val nal = AvcTestBytes.pps(0, 0)
        nal[4] = 0x08 // nal_ref_idc = 0, nal_unit_type = 8
        assertThat(parsePps(nal)).isNull()
    }

    @Test
    fun reservedZero2bits_ignored() {
        // 7.4.2.1.1: "Decoders shall ignore the value of reserved_zero_2bits."
        assertThat(parse(sps(constraintFlags = 0x03))).isNotNull()
    }

    @Test
    fun aspectRatioExtendedSar_zeroAccepted() {
        // E.2.1: sar_width and sar_height may be 0; the ratio is then unspecified.
        val vui = Vui(aspectRatioIdc = 255, sarWidth = 0, sarHeight = 0)
        assertThat(parse(sps(vui))).isNotNull()
    }

    /** VUI field set; a `null` optional value omits the corresponding flag. */
    private data class Vui(
        val aspectRatioIdc: Int? = null,
        val sarWidth: Int = 0,
        val sarHeight: Int = 0,
        val chromaTop: Int? = null,
        val chromaBottom: Int = 0,
        val numUnitsInTick: Long? = null,
        val timeScale: Long = 1L,
        val fixedFrameRate: Boolean = false,
        val hrd: List<Pair<Long, Long>>? = null,
        val lowDelay: Boolean = false,
        val restriction: Boolean = false,
        val maxBytesPerPicDenom: Int = 2,
        val maxBitsPerMbDenom: Int = 1,
        val log2MaxMvHorizontal: Int = 16,
        val log2MaxMvVertical: Int = 16,
        val maxNumReorderFrames: Int = 0,
        val maxDecFrameBuffering: Int = 1,
    )

    private fun AvcTestBytes.BitWriter.writeVui(vui: Vui) {
        if (vui.aspectRatioIdc != null) {
            u(1, 1) // aspect_ratio_info_present_flag
            u(8, vui.aspectRatioIdc.toLong())
            if (vui.aspectRatioIdc == 255) {
                u(16, vui.sarWidth.toLong())
                u(16, vui.sarHeight.toLong())
            }
        } else {
            u(1, 0) // aspect_ratio_info_present_flag
        }
        u(1, 0) // overscan_info_present_flag
        u(1, 0) // video_signal_type_present_flag
        if (vui.chromaTop != null) {
            u(1, 1) // chroma_loc_info_present_flag
            ue(vui.chromaTop.toLong())
            ue(vui.chromaBottom.toLong())
        } else {
            u(1, 0) // chroma_loc_info_present_flag
        }
        if (vui.numUnitsInTick != null) {
            u(1, 1) // timing_info_present_flag
            u(32, vui.numUnitsInTick)
            u(32, vui.timeScale)
            u(1, if (vui.fixedFrameRate) 1 else 0)
        } else {
            u(1, 0) // timing_info_present_flag
        }
        val hrd = vui.hrd
        if (hrd != null) {
            u(1, 1) // nal_hrd_parameters_present_flag
            ue((hrd.size - 1).toLong()) // cpb_cnt_minus1
            u(4, 0) // bit_rate_scale
            u(4, 0) // cpb_size_scale
            for ((bitRate, cpbSize) in hrd) {
                ue(bitRate)
                ue(cpbSize)
                u(1, 0) // cbr_flag
            }
            repeat(4) { u(5, 0) } // initial_cpb_removal/cpb_removal/dpb_output/time_offset lengths
            u(1, 0) // vcl_hrd_parameters_present_flag
            u(1, if (vui.lowDelay) 1 else 0) // low_delay_hrd_flag
        } else {
            u(1, 0) // nal_hrd_parameters_present_flag
            u(1, 0) // vcl_hrd_parameters_present_flag
        }
        u(1, 0) // pic_struct_present_flag
        if (vui.restriction) {
            u(1, 1) // bitstream_restriction_flag
            u(1, 1) // motion_vectors_over_pic_boundaries_flag
            ue(vui.maxBytesPerPicDenom.toLong())
            ue(vui.maxBitsPerMbDenom.toLong())
            ue(vui.log2MaxMvHorizontal.toLong())
            ue(vui.log2MaxMvVertical.toLong())
            ue(vui.maxNumReorderFrames.toLong())
            ue(vui.maxDecFrameBuffering.toLong())
        } else {
            u(1, 0) // bitstream_restriction_flag
        }
    }
}
