package me.trinitrix.mirax.wfd

import java.io.ByteArrayOutputStream

/**
 * Synthesises minimal Annex B NAL units for parser and store boundary tests.
 *
 * These are syntax-level fixtures only: they are not decodable video and carry no
 * playback evidence.
 */
internal object AvcTestBytes {

    private val START_CODE = byteArrayOf(0, 0, 0, 1)

    /** MSB-first bit writer whose output ends with `rbsp_trailing_bits()`. */
    class BitWriter(initialBytes: Int = 64) {
        private var bytes = ByteArray(initialBytes)
        private var bitCount = 0

        private fun putBit(one: Boolean) {
            val index = bitCount ushr 3
            if (index >= bytes.size) {
                bytes = bytes.copyOf(maxOf(index + 1, bytes.size * 2))
            }
            if (one) {
                bytes[index] = (bytes[index].toInt() or (0x80 ushr (bitCount and 7))).toByte()
            }
            bitCount++
        }

        fun u(count: Int, value: Long): BitWriter {
            for (i in count - 1 downTo 0) {
                putBit(((value ushr i) and 1L) != 0L)
            }
            return this
        }

        fun ue(value: Long): BitWriter {
            val code = value + 1L
            val len = 64 - java.lang.Long.numberOfLeadingZeros(code)
            u(len - 1, 0L)
            u(len, code)
            return this
        }

        fun se(value: Int): BitWriter = seLong(value.toLong())

        /** Signed Exp-Golomb for values outside Int range, e.g. POC offsets. */
        fun seLong(value: Long): BitWriter = ue(if (value > 0) value * 2L - 1L else -value * 2L)

        fun constantBits(count: Long, one: Boolean): BitWriter {
            var left = count
            while (left > 0) {
                putBit(one)
                left--
            }
            return this
        }

        fun toRbspBytes(): ByteArray {
            putBit(true)
            while (bitCount % 8 != 0) {
                putBit(false)
            }
            return bytes.copyOf(bitCount / 8)
        }
    }

    /** Wraps one RBSP payload (first byte is the NAL header) in a start code, inserting EPBs. */
    private fun annexB(writer: BitWriter): ByteArray {
        val rbsp = writer.toRbspBytes()
        val out = ByteArrayOutputStream(rbsp.size + 8)
        out.write(START_CODE)
        var zeros = 0
        for (b in rbsp) {
            val value = b.toInt() and 0xFF
            if (zeros >= 2 && value <= 3) {
                out.write(3)
                zeros = 0
            }
            out.write(value)
            zeros = if (value == 0) zeros + 1 else 0
        }
        return out.toByteArray()
    }

    /** Baseline SPS for [id] sized [widthMbs] by [heightMbs] macroblocks, no VUI. */
    fun sps(
        id: Int,
        widthMbs: Int = 1,
        heightMbs: Int = 1,
        maxNumRefFrames: Int = 1,
        levelIdc: Int = 10,
    ): ByteArray = annexB(
        BitWriter().apply {
            u(8, 0x67)
            u(8, 66) // profile_idc baseline
            u(8, 0) // constraint flags
            u(8, levelIdc.toLong())
            ue(id.toLong())
            ue(0) // log2_max_frame_num_minus4
            ue(0) // pic_order_cnt_type
            ue(0) // log2_max_pic_order_cnt_lsb_minus4
            ue(maxNumRefFrames.toLong())
            u(1, 0) // gaps_in_frame_num_value_allowed_flag
            ue((widthMbs - 1).toLong())
            ue((heightMbs - 1).toLong())
            u(1, 1) // frame_mbs_only_flag
            u(1, 1) // direct_8x8_inference_flag
            u(1, 0) // frame_cropping_flag
            u(1, 0) // vui_parameters_present_flag
        },
    )

    /**
     * SPS with VUI, sized 12x9 macroblocks (192x144) at level 1.0.
     *
     * Level 1.0 gives MaxDpbMbs 396, so a progressive stream has
     * MaxDpbFrames = Min(396 / 108, 16) = 3, and an interlaced one
     * (FrameHeightInMbs = 18) has Min(396 / 216, 16) = 1.
     * [writeVui] emits the whole VUI body; the caller owns every VUI field.
     */
    fun spsWithVui(
        maxNumRefFrames: Int = 1,
        picOrderCntType: Int = 0,
        offsetForNonRefPic: Long = 0L,
        refFrameOffsets: List<Long> = emptyList(),
        constraintFlags: Int = 0,
        frameMbsOnly: Boolean = true,
        writeVui: BitWriter.() -> Unit,
    ): ByteArray = annexB(
        BitWriter(128).apply {
            u(8, 0x67)
            u(8, 66) // profile_idc baseline
            u(8, constraintFlags.toLong())
            u(8, 10) // level_idc 1.0
            ue(0) // sps_id
            ue(0) // log2_max_frame_num_minus4
            ue(picOrderCntType.toLong())
            when (picOrderCntType) {
                0 -> ue(0) // log2_max_pic_order_cnt_lsb_minus4
                1 -> {
                    u(1, 0) // delta_pic_order_always_zero_flag
                    seLong(offsetForNonRefPic)
                    seLong(0L) // offset_for_top_to_bottom_field
                    ue(refFrameOffsets.size.toLong())
                    for (offset in refFrameOffsets) {
                        seLong(offset)
                    }
                }
                else -> Unit
            }
            ue(maxNumRefFrames.toLong())
            u(1, 0) // gaps_in_frame_num_value_allowed_flag
            ue(11) // pic_width_in_mbs_minus1
            ue(8) // pic_height_in_map_units_minus1
            u(1, if (frameMbsOnly) 1 else 0) // frame_mbs_only_flag
            if (!frameMbsOnly) {
                u(1, 0) // mb_adaptive_frame_field_flag
            }
            u(1, 1) // direct_8x8_inference_flag
            u(1, 0) // frame_cropping_flag
            u(1, 1) // vui_parameters_present_flag
            writeVui()
        },
    )

    /** PPS for [ppsId] referencing [spsId]; [fmoMapUnits] >= 0 uses FMO map type 6. */
    fun pps(ppsId: Int, spsId: Int, fmoMapUnits: Int = -1): ByteArray = annexB(
        BitWriter().apply {
            u(8, 0x68)
            ue(ppsId.toLong())
            ue(spsId.toLong())
            u(1, 0) // entropy_coding_mode_flag
            u(1, 0) // bottom_field_pic_order_in_frame_present_flag
            if (fmoMapUnits < 0) {
                ue(0) // num_slice_groups_minus1
            } else {
                ue(1) // num_slice_groups_minus1 = 1 (two groups)
                ue(6) // slice_group_map_type = 6
                ue((fmoMapUnits - 1).toLong())
                // Group id 1 of 2: one bit per map unit, all ones, so no EPB inflates the NAL.
                constantBits(fmoMapUnits.toLong(), true)
            }
            ue(0) // num_ref_idx_l0_default_active_minus1
            ue(0) // num_ref_idx_l1_default_active_minus1
            u(1, 0) // weighted_pred_flag
            u(2, 0) // weighted_bipred_idc
            se(0) // pic_init_qp_minus26
            se(0) // pic_init_qs_minus26
            se(0) // chroma_qp_index_offset
            u(1, 0) // deblocking_filter_control_present_flag
            u(1, 0) // constrained_intra_pred_flag
            u(1, 0) // redundant_pic_cnt_present_flag
        },
    )

    /**
     * PPS with explicit values for the fields bounded by Section 7.4.2.2.
     *
     * A null [secondChromaQpIndexOffset] leaves the optional tail absent.
     */
    fun ppsWith(
        ppsId: Int = 0,
        spsId: Int = 0,
        numRefIdxL0Minus1: Long = 0L,
        numRefIdxL1Minus1: Long = 0L,
        picInitQpMinus26: Long = 0L,
        picInitQsMinus26: Long = 0L,
        chromaQpIndexOffset: Long = 0L,
        secondChromaQpIndexOffset: Long? = null,
    ): ByteArray = annexB(
        BitWriter().apply {
            u(8, 0x68)
            ue(ppsId.toLong())
            ue(spsId.toLong())
            u(1, 0) // entropy_coding_mode_flag
            u(1, 0) // bottom_field_pic_order_in_frame_present_flag
            ue(0) // num_slice_groups_minus1
            ue(numRefIdxL0Minus1)
            ue(numRefIdxL1Minus1)
            u(1, 0) // weighted_pred_flag
            u(2, 0) // weighted_bipred_idc
            seLong(picInitQpMinus26)
            seLong(picInitQsMinus26)
            seLong(chromaQpIndexOffset)
            u(1, 0) // deblocking_filter_control_present_flag
            u(1, 0) // constrained_intra_pred_flag
            u(1, 0) // redundant_pic_cnt_present_flag
            if (secondChromaQpIndexOffset != null) {
                u(1, 0) // transform_8x8_mode_flag
                u(1, 0) // pic_scaling_matrix_present_flag
                seLong(secondChromaQpIndexOffset)
            }
        },
    )

    /** High-profile SPS at [bitDepthMinus8] bit depth, 1x1 macroblocks, no VUI. */
    fun highSpsWithBitDepth(bitDepthMinus8: Int, id: Int = 0): ByteArray = annexB(
        BitWriter().apply {
            u(8, 0x67)
            u(8, 100) // profile_idc high
            u(8, 0)
            u(8, 10) // level_idc
            ue(id.toLong())
            ue(1) // chroma_format_idc 4:2:0
            ue(bitDepthMinus8.toLong())
            ue(0) // bit_depth_chroma_minus8
            u(1, 0) // qpprime_y_zero_transform_bypass_flag
            u(1, 0) // seq_scaling_matrix_present_flag
            ue(0) // log2_max_frame_num_minus4
            ue(2) // pic_order_cnt_type
            ue(1) // max_num_ref_frames
            u(1, 0) // gaps_in_frame_num_value_allowed_flag
            ue(0) // pic_width_in_mbs_minus1
            ue(0) // pic_height_in_map_units_minus1
            u(1, 1) // frame_mbs_only_flag
            u(1, 1) // direct_8x8_inference_flag
            u(1, 0) // frame_cropping_flag
            u(1, 0) // vui_parameters_present_flag
        },
    )

    /** Annex B slice NAL referencing [ppsId]. */
    fun slice(ppsId: Int, nalType: Int = 1): ByteArray = annexB(
        BitWriter(16).apply {
            u(8, nalType.toLong())
            ue(0) // first_mb_in_slice
            ue(7) // slice_type = I
            ue(ppsId.toLong())
        },
    )

    /**
     * Slice NAL whose byte 61..63 is a legal `00 00 03` EPB completed at byte 64.
     *
     * The three header fields fit well before the EPB, so only the inspection
     * window can be at fault when this is rejected.
     */
    fun sliceWithPrefixEpbTail(ppsId: Int): ByteArray {
        val head = BitWriter(16).apply {
            u(8, 0x41)
            ue(0)
            ue(7)
            ue(ppsId.toLong())
        }.toRbspBytes()
        require(head.size <= 61) { "slice head overflow: ${head.size}" }
        val nal = ByteArray(80)
        System.arraycopy(head, 0, nal, 0, head.size)
        nal[61] = 0
        nal[62] = 0
        nal[63] = 3
        nal[64] = 1
        return nal
    }

    /** High-profile SPS whose first scaling list starts with [deltaScale]. */
    fun highSpsWithScalingDelta(deltaScale: Int): ByteArray = annexB(
        BitWriter().apply {
            u(8, 0x67)
            u(8, 100) // profile_idc high
            u(8, 0)
            u(8, 20)
            ue(0) // sps_id
            ue(1) // chroma_format_idc 4:2:0
            ue(0) // bit_depth_luma_minus8
            ue(0) // bit_depth_chroma_minus8
            u(1, 0) // qpprime_y_zero_transform_bypass_flag
            u(1, 1) // seq_scaling_matrix_present_flag
            for (i in 0 until 8) {
                u(1, if (i == 0) 1 else 0)
                if (i == 0) {
                    for (j in 0 until 16) {
                        se(if (j == 0) deltaScale else 0)
                    }
                }
            }
            ue(0) // log2_max_frame_num_minus4
            ue(2) // pic_order_cnt_type
            ue(1) // max_num_ref_frames
            u(1, 0) // gaps_in_frame_num_value_allowed_flag
            ue(0) // pic_width_in_mbs_minus1
            ue(0) // pic_height_in_map_units_minus1
            u(1, 1) // frame_mbs_only_flag
            u(1, 1) // direct_8x8_inference_flag
            u(1, 0) // frame_cropping_flag
            u(1, 0) // vui_parameters_present_flag
        },
    )

    /** Strips the 4-byte start code; store APIs take the NAL body only. */
    fun body(nal: ByteArray): ByteArray = if (hasStartCode(nal)) {
        nal.copyOfRange(4, nal.size)
    } else {
        nal
    }

    private fun hasStartCode(nal: ByteArray): Boolean =
        nal.size >= 5 && nal[0].toInt() == 0 && nal[1].toInt() == 0 &&
            nal[2].toInt() == 0 && nal[3].toInt() == 1

    /** Prefixes a raw NAL body with the 4-byte Annex B start code. */
    fun wrap(nal: ByteArray): ByteArray =
        if (hasStartCode(nal)) nal else START_CODE + nal

    /** Concatenates NAL units into one Annex B access unit. */
    fun au(vararg nals: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        for (nal in nals) {
            out.write(nal)
        }
        return out.toByteArray()
    }
}
