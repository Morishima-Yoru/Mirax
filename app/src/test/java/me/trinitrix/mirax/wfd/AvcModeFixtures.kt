package me.trinitrix.mirax.wfd

import java.io.ByteArrayOutputStream

/** Minimal Annex B syntax fixtures for decoder mode-binding tests (not decodable video). */
internal object AvcModeFixtures {
    private class Bits {
        private val out = ByteArrayOutputStream()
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
            val escaped = ByteArrayOutputStream()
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

    fun sps(
        id: Int,
        widthMbs: Int,
        heightMbs: Int,
        numUnitsInTick: Long = 0,
        timeScale: Long = 0,
        fixedFrameRate: Boolean = true,
        picStructPresent: Boolean = false,
        levelIdc: Int = 31,
    ): ByteArray = Bits().apply {
        u(8, 0x67)
        u(8, 66)
        u(8, 0)
        u(8, levelIdc.toLong())
        ue(id.toLong())
        ue(0)
        ue(0)
        ue(0)
        ue(1)
        u(1, 0)
        ue((widthMbs - 1).toLong())
        ue((heightMbs - 1).toLong())
        u(1, 1)
        u(1, 1)
        u(1, 0)
        val timed = numUnitsInTick > 0 && timeScale > 0
        u(1, if (timed) 1 else 0)
        if (timed) {
            u(1, 0)
            u(1, 0)
            u(1, 0)
            u(1, 0)
            u(1, 1)
            u(32, numUnitsInTick)
            u(32, timeScale)
            u(1, if (fixedFrameRate) 1 else 0)
            u(1, 0)
            u(1, 0)
            u(1, if (picStructPresent) 1 else 0)
            u(1, 0)
        }
    }.annexB()

    fun pps(ppsId: Int, spsId: Int): ByteArray = Bits().apply {
        u(8, 0x68)
        ue(ppsId.toLong())
        ue(spsId.toLong())
        u(2, 0)
        ue(0)
        ue(0)
        ue(0)
        u(1, 0)
        u(2, 0)
        ue(0)
        ue(0)
        ue(0)
        u(3, 0)
    }.annexB()

    fun slice(ppsId: Int, idr: Boolean): ByteArray = Bits().apply {
        u(8, if (idr) 0x65 else 0x41)
        ue(0)
        ue(if (idr) 2 else 0)
        ue(ppsId.toLong())
        u(4, 0)
        if (idr) ue(0)
    }.annexB()
}
