package me.trinitrix.mirax.wfd.rtsp

import com.google.common.truth.Truth.assertThat
import org.junit.Test

/** SPS profile/level retention on the existing parser, plus truncation bounds. */
class SpsParserTest {
    // Baseline 66, level 40, 1920x1088 minus bottom crop 8 -> 1920x1080.
    private val sps = byteArrayOf(
        0, 0, 0, 1, 0x67, 0x42, 0x00, 0x28,
        0xF4.toByte(), 0x03, 0xC0.toByte(), 0x11, 0x3F, 0x2A,
    )

    @Test
    fun validSps_keepsSizeAndRetainsProfileLevel() {
        val size = SpsParser.parseAnnexB(sps)
        assertThat(size).isNotNull()
        assertThat(size!!.width).isEqualTo(1920)
        assertThat(size.height).isEqualTo(1080)
        assertThat(size.profileIdc).isEqualTo(66)
        assertThat(size.levelIdc).isEqualTo(40)
    }

    @Test
    fun truncatedSps_returnsNull() {
        assertThat(SpsParser.parseAnnexB(sps.copyOf(9))).isNull()
        assertThat(SpsParser.parseAnnexB(null)).isNull()
    }
}
