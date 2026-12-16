package me.trinitrix.mirax.session

import kotlin.math.roundToInt

/**
 * Map a contact inside the picture view onto negotiated picture pixels.
 *
 * Coordinates outside the view are not part of the picture.
 */
object PictureTouchMap {
    /**
     * Returns the picture pixel, or null when [local] is outside the view.
     */
    fun pixel(local: Float, viewSpan: Int, pictureSpan: Int): Int? {
        if (viewSpan <= 0 || pictureSpan <= 0) {
            return null
        }
        if (local < 0f || local > viewSpan.toFloat()) {
            return null
        }
        val scaled = (local / viewSpan.toFloat()) * pictureSpan.toFloat()
        return scaled.roundToInt().coerceIn(0, pictureSpan)
    }

    /**
     * Returns the picture pixel clamped to the range [0, pictureSpan].
     *
     * Coordinates beyond the view span are clamped rather than dropped,
     * ensuring active drags and edge lifts are reliably delivered.
     */
    fun clampedPixel(local: Float, viewSpan: Int, pictureSpan: Int): Int? {
        if (viewSpan <= 0 || pictureSpan <= 0) {
            return null
        }
        val clamped = local.coerceIn(0f, viewSpan.toFloat())
        val scaled = (clamped / viewSpan.toFloat()) * pictureSpan.toFloat()
        return scaled.roundToInt().coerceIn(0, pictureSpan)
    }

    /**
     * Map a panel sample onto unpadded picture pixels through the applied rectangle.
     *
     * The hit test uses the intersection of the applied rectangle with the
     * panel clip, but the mapping runs through the full applied rectangle so
     * cropped axes keep their unpadded picture meaning.
     */
    fun panelToPicture(
        panelX: Float,
        panelY: Float,
        applied: PicturePlacement.Rect,
        panelWidth: Int,
        panelHeight: Int,
        pictureWidth: Int,
        pictureHeight: Int,
    ): Pair<Int, Int>? {
        if (applied.width <= 0 || applied.height <= 0 || pictureWidth <= 0 || pictureHeight <= 0 ||
            panelWidth <= 0 || panelHeight <= 0
        ) {
            return null
        }
        val left = maxOf(applied.left, 0)
        val top = maxOf(applied.top, 0)
        val right = minOf(applied.left + applied.width, panelWidth)
        val bottom = minOf(applied.top + applied.height, panelHeight)
        if (left >= right || top >= bottom) {
            return null
        }
        if (panelX < left || panelX >= right || panelY < top || panelY >= bottom) {
            return null
        }
        return mapThroughRect(panelX, panelY, applied, pictureWidth, pictureHeight)
    }

    /**
     * Map a panel sample onto picture pixels through the accepted applied rectangle.
     *
     * @param applied placement accepted by the measured layout and cutout clip
     */
    fun appliedPixel(
        panelX: Float,
        panelY: Float,
        applied: PicturePlacement.Rect,
        pictureWidth: Int,
        pictureHeight: Int,
    ): Pair<Int, Int>? {
        if (applied.width <= 0 || applied.height <= 0 || pictureWidth <= 0 || pictureHeight <= 0) {
            return null
        }
        if (panelX < applied.left || panelX >= applied.left + applied.width ||
            panelY < applied.top || panelY >= applied.top + applied.height
        ) {
            return null
        }
        return mapThroughRect(panelX, panelY, applied, pictureWidth, pictureHeight)
    }

    /**
     * Map a picture point back onto panel coordinates through the applied rectangle.
     */
    fun panelCoord(
        pictureX: Int,
        pictureY: Int,
        applied: PicturePlacement.Rect,
        pictureWidth: Int,
        pictureHeight: Int,
    ): Pair<Float, Float> {
        if (applied.width <= 0 || applied.height <= 0 || pictureWidth <= 0 || pictureHeight <= 0) {
            return applied.left.toFloat() to applied.top.toFloat()
        }
        return applied.left + (pictureX.toFloat() / pictureWidth) * applied.width to
            applied.top + (pictureY.toFloat() / pictureHeight) * applied.height
    }

    private fun mapThroughRect(
        panelX: Float,
        panelY: Float,
        applied: PicturePlacement.Rect,
        pictureWidth: Int,
        pictureHeight: Int,
    ): Pair<Int, Int> {
        val x = (((panelX - applied.left) / applied.width) * pictureWidth).toInt().coerceIn(0, pictureWidth - 1)
        val y = (((panelY - applied.top) / applied.height) * pictureHeight).toInt().coerceIn(0, pictureHeight - 1)
        return x to y
    }

    /**
     * Map a picture pixel back onto the view coordinate span.
     */
    fun viewCoord(picturePixel: Int, viewSpan: Int, pictureSpan: Int): Float {
        if (viewSpan <= 0 || pictureSpan <= 0) {
            return 0f
        }
        return (picturePixel.toFloat() / pictureSpan.toFloat()) * viewSpan.toFloat()
    }
}
