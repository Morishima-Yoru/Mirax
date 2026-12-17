package me.trinitrix.mirax.wfd.rtsp

import com.google.common.truth.Truth.assertThat
import org.junit.Test

/** SPS VUI timing metadata used for bound-picture runtime mode changes. */
class SpsParserTest {
    private class Bits {
        val out = java.io.ByteArrayOutputStream()
        private var cur = 0
        private var n = 0

        fun u(count: Int, value: Long): Bits {
            for (i in count - 1 downTo 0) {
                cur = (cur shl 1) or ((value ushr i) and 1L).toInt()
                if (++n == 8) {
                    out.write(cur)
                    cur = 0
                    n = 0
                }
            }
            return this
        }

        fun ue(value: Long): Bits {
            val code = value + 1
            val len = 64 - java.lang.Long.numberOfLeadingZeros(code)
            u(len - 1, 0)
            u(len, code)
            return this
        }

        fun annexB(): ByteArray {
            u(1, 1)
            while (n != 0) u(1, 0)
            val rbsp = out.toByteArray()
            val escaped = java.io.ByteArrayOutputStream()
            var zeros = 0
            for (b in rbsp) {
                val v = b.toInt() and 0xff
                if (zeros >= 2 && v <= 3) {
                    escaped.write(3)
                    zeros = 0
                }
                escaped.write(v)
                zeros = if (v == 0) zeros + 1 else 0
            }
            return byteArrayOf(0, 0, 0, 1) + escaped.toByteArray()
        }
    }

    private fun sps(
        numUnitsInTick: Long,
        timeScale: Long,
        fixedFrameRate: Boolean = true,
        picStructPresent: Boolean = false,
        frameMbsOnly: Boolean = true,
        timingPresent: Boolean = true,
        completeVuiBody: Boolean = true,
    ): ByteArray = Bits().apply {
        u(8, 0x67)
        u(8, 66)
        u(8, 0)
        u(8, 31)
        ue(0)
        ue(0)
        ue(0)
        ue(0)
        ue(1)
        u(1, 0)
        ue(11)
        ue(8)
        u(1, if (frameMbsOnly) 1 else 0)
        if (!frameMbsOnly) u(1, 0)
        u(1, 1)
        u(1, 0)
        u(1, 1)
        u(1, 0) // aspect
        u(1, 0) // overscan
        u(1, 0) // video signal
        u(1, 0) // chroma loc
        u(1, if (timingPresent) 1 else 0)
        if (timingPresent && completeVuiBody) {
            u(32, numUnitsInTick)
            u(32, timeScale)
            u(1, if (fixedFrameRate) 1 else 0)
            u(1, 0) // nal hrd
            u(1, 0) // vcl hrd
            u(1, if (picStructPresent) 1 else 0)
            u(1, 0) // bitstream restriction
        }
    }.annexB()

    @Test
    fun exactIntegerTimingReportsVerifiedFpsAndMetadata() {
        val size = SpsParser.parseAnnexB(sps(1000, 60_000)) ?: error("missing")
        assertThat(size.width).isEqualTo(192)
        assertThat(size.height).isEqualTo(144)
        assertThat(size.profileIdc).isEqualTo(66)
        assertThat(size.levelIdc).isEqualTo(31)
        assertThat(size.vuiNumUnitsInTick).isEqualTo(1000L)
        assertThat(size.vuiTimeScale).isEqualTo(60_000L)
        assertThat(size.vuiFixedFrameRate).isTrue()
        assertThat(SpsParser.verifiedVuiFrameRate(size)).isEqualTo(30)
    }

    @Test
    fun ntscExactNominalRatioVerifiesAndFractionalTimingIsPresentButUnverifiable() {
        val ntsc = SpsParser.parseAnnexB(sps(1001, 60_000)) ?: error("missing")
        assertThat(SpsParser.verifiedVuiFrameRate(ntsc)).isEqualTo(30)
        val fractional = SpsParser.parseAnnexB(sps(5, 604)) ?: error("missing")
        assertThat(fractional.vuiNumUnitsInTick).isEqualTo(5L)
        assertThat(fractional.vuiTimeScale).isEqualTo(604L)
        assertThat(SpsParser.verifiedVuiFrameRate(fractional)).isEqualTo(0)
    }

    @Test
    fun picStructAndAbsentAndNonFixedTimingReportZero() {
        val picStruct = SpsParser.parseAnnexB(sps(1000, 60_000, picStructPresent = true)) ?: error("missing")
        assertThat(picStruct.vuiNumUnitsInTick).isEqualTo(0L)
        assertThat(SpsParser.verifiedVuiFrameRate(picStruct)).isEqualTo(0)
        val absent = SpsParser.parseAnnexB(sps(1000, 60_000, timingPresent = false)) ?: error("missing")
        assertThat(absent.vuiNumUnitsInTick).isEqualTo(0L)
        assertThat(SpsParser.verifiedVuiFrameRate(absent)).isEqualTo(0)
        val nonFixed = SpsParser.parseAnnexB(sps(1000, 60_000, fixedFrameRate = false)) ?: error("missing")
        assertThat(nonFixed.vuiFixedFrameRate).isFalse()
        assertThat(SpsParser.verifiedVuiFrameRate(nonFixed)).isEqualTo(0)
        val interlaced = SpsParser.parseAnnexB(sps(1000, 60_000, frameMbsOnly = false)) ?: error("missing")
        assertThat(SpsParser.verifiedVuiFrameRate(interlaced)).isEqualTo(0)
    }

    @Test
    fun truncatedDeclaredVuiKeepsSizeButFailsStrictBindingParse() {
        val truncated = sps(1000, 60_000, completeVuiBody = false)
        val start = truncated.indexOfFirst { (it.toInt() and 0xff) == 0x67 }
        val len = truncated.size - start
        val size = SpsParser.parseNal(truncated, start, len) ?: error("size lookup must tolerate truncated VUI")
        assertThat(size.width).isEqualTo(192)
        assertThat(size.height).isEqualTo(144)
        assertThat(size.vuiNumUnitsInTick).isEqualTo(0L)
        assertThat(SpsParser.parseNalStrict(truncated, start, len)).isNull()
    }
}
