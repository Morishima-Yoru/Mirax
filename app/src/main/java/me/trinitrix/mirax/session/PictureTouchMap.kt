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

    /** Committed placement in stage coordinates; [serial] advances on every applied layout. */
    data class AppliedFrame internal constructor(
        val mode: VideoMode,
        val scale: PictureScale,
        val left: Int,
        val top: Int,
        val width: Int,
        val height: Int,
        val clipLeft: Int,
        val clipTop: Int,
        val clipRight: Int,
        val clipBottom: Int,
        internal val serial: Long,
    ) {
        /** Map a local surface sample onto picture pixels through the full applied rectangle. */
        fun pixelAt(localX: Float, localY: Float): Pair<Int, Int>? {
            val x = clampedPixel(localX, width, mode.width) ?: return null
            val y = clampedPixel(localY, height, mode.height) ?: return null
            return x to y
        }

        /** Map a picture point onto stage coordinates through this applied rectangle. */
        fun stageCoord(pictureX: Int, pictureY: Int): Pair<Float, Float> =
            left + (pictureX.toFloat() / mode.width) * width to
                top + (pictureY.toFloat() / mode.height) * height

        /** @return whether a local sample falls in the visible intersection of the applied rect and clip. */
        fun isVisibleLocal(localX: Float, localY: Float): Boolean {
            val stageX = left + localX
            val stageY = top + localY
            return stageX >= clipLeft && stageX < clipRight && stageY >= clipTop && stageY < clipBottom
        }
    }

    /** Fences input between frame publication and the matching measured layout commit. */
    internal class AppliedFrameState {
        private data class Pending(
            val mode: VideoMode,
            val scale: PictureScale,
            val left: Int,
            val top: Int,
            val width: Int,
            val height: Int,
            val clipLeft: Int,
            val clipTop: Int,
            val clipRight: Int,
            val clipBottom: Int,
        )

        private var pending: Pending? = null
        private var committed: Pending? = null
        private var applied: AppliedFrame? = null
        private var nextSerial: Long = 1L
        private var geometryGeneration: Long = 0L

        /** @return serial that advances only when a new frame is measured and applied. */
        fun appliedGeneration(): Long = geometryGeneration

        /**
         * Publish the placement requested by the current session snapshot.
         *
         * @return true when a new layout generation must complete
         */
        fun publish(
            mode: VideoMode,
            scale: PictureScale,
            left: Int,
            top: Int,
            width: Int,
            height: Int,
            clipLeft: Int,
            clipTop: Int,
            clipRight: Int,
            clipBottom: Int,
        ): Boolean {
            if (width <= 0 || height <= 0) {
                clear()
                return false
            }
            val next = Pending(mode, scale, left, top, width, height, clipLeft, clipTop, clipRight, clipBottom)
            if (next == pending) return applied == null
            pending = next
            committed = null
            applied = null
            return true
        }

        /** Clear readiness when no picture frame can be laid out. */
        fun clear() {
            pending = null
            committed = null
            applied = null
        }

        /**
         * Commit the pending frame after the measured layout and clip match its expectations.
         *
         * @return true when this call committed the applied frame
         */
        fun layoutApplied(
            left: Int,
            top: Int,
            width: Int,
            height: Int,
            clipLeft: Int,
            clipTop: Int,
            clipRight: Int,
            clipBottom: Int,
        ): Boolean {
            val target = pending ?: return false
            val matched = target.left == left && target.top == top && target.width == width &&
                target.height == height && target.clipLeft == clipLeft && target.clipTop == clipTop &&
                target.clipRight == clipRight && target.clipBottom == clipBottom &&
                clipLeft < clipRight && clipTop < clipBottom
            if (!matched) {
                applied = null
                committed = null
                return false
            }
            if (committed == target && applied != null) return false
            val serial = nextSerial++
            geometryGeneration++
            applied = AppliedFrame(
                target.mode, target.scale, target.left, target.top, target.width, target.height,
                target.clipLeft, target.clipTop, target.clipRight, target.clipBottom, serial,
            )
            committed = target
            return true
        }

        /** @return the committed frame only when it still matches the session's mode and scale. */
        fun admit(mode: VideoMode?, scale: PictureScale): AppliedFrame? =
            applied?.takeIf { it.mode == mode && it.scale == scale }
    }
}
