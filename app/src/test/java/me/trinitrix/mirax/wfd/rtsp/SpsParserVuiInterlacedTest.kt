package me.trinitrix.mirax.wfd.rtsp

import com.google.common.truth.Truth.assertThat
import me.trinitrix.mirax.wfd.AvcTestBytes
import org.junit.Test

/**
 * A.3.1 DPB bound for interlaced streams.
 *
 * FrameHeightInMbs = PicHeightInMapUnits * (2 - frame_mbs_only_flag), so an
 * interlaced SPS at level 1.0 with 12x9 map units has
 * MaxDpbFrames = Min(396 / (12 * 18), 16) = 1 instead of 3.
 */
class SpsParserVuiInterlacedTest {

    private fun sps(maxNumRefFrames: Int, maxDecFrameBuffering: Int, frameMbsOnly: Boolean): ByteArray =
        AvcTestBytes.body(
            AvcTestBytes.spsWithVui(
                maxNumRefFrames = maxNumRefFrames,
                frameMbsOnly = frameMbsOnly,
            ) {
                u(1, 0) // aspect_ratio_info_present_flag
                u(1, 0) // overscan_info_present_flag
                u(1, 0) // video_signal_type_present_flag
                u(1, 0) // chroma_loc_info_present_flag
                u(1, 0) // timing_info_present_flag
                u(1, 0) // nal_hrd_parameters_present_flag
                u(1, 0) // vcl_hrd_parameters_present_flag
                u(1, 0) // pic_struct_present_flag
                u(1, 1) // bitstream_restriction_flag
                u(1, 1) // motion_vectors_over_pic_boundaries_flag
                ue(0) // max_bytes_per_pic_denom
                ue(0) // max_bits_per_mb_denom
                ue(0) // log2_max_mv_length_horizontal
                ue(0) // log2_max_mv_length_vertical
                ue(0) // max_num_reorder_frames
                ue(maxDecFrameBuffering.toLong())
            },
        )

    @Test
    fun interlaced_doublesFrameHeight_soTwoRefFramesAreRejected() {
        assertThat(SpsParser.parseSps(sps(1, 1, true), 0, sps(1, 1, true).size)).isNotNull()
        assertThat(SpsParser.parseSps(sps(2, 2, true), 0, sps(2, 2, true).size)).isNotNull()
        assertThat(SpsParser.parseSps(sps(2, 2, false), 0, sps(2, 2, false).size)).isNull()
    }

    @Test
    fun interlaced_oneRefFrameAccepted() {
        val nal = sps(1, 1, false)
        assertThat(SpsParser.parseSps(nal, 0, nal.size)).isNotNull()
    }
}
