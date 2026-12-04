package me.trinitrix.mirax.wfd

import kotlin.math.roundToInt

/** Physical dimensions captured for one connection, or zero on both axes when unknown. */
data class WfdDisplaySize private constructor(val widthMm: Int, val heightMm: Int) {
    /** Align the measured panel axes to the target picture orientation. */
    fun forPicture(width: Int, height: Int): WfdDisplaySize =
        if ((width > height && widthMm < heightMm) || (width < height && widthMm > heightMm)) {
            WfdDisplaySize(heightMm, widthMm)
        } else {
            this
        }

    companion object {
        val UNKNOWN = WfdDisplaySize(0, 0)

        /** Convert paired pixel and physical DPI axes from the same display metrics snapshot. */
        fun fromPixels(width: Int, height: Int, xdpi: Float, ydpi: Float): WfdDisplaySize {
            val widthMm = toMillimeters(width, xdpi) ?: return UNKNOWN
            val heightMm = toMillimeters(height, ydpi) ?: return UNKNOWN
            return WfdDisplaySize(widthMm, heightMm)
        }

        private fun toMillimeters(pixels: Int, dpi: Float): Int? {
            if (pixels <= 0 || !dpi.isFinite() || dpi <= 0f) return null
            // The EDID base block must fit each axis in one byte of centimeters.
            val mm = pixels * 25.4 / dpi
            return mm.roundToInt().takeIf { it in 1..2550 }
        }
    }
}
