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
     * Map a picture pixel back onto the view coordinate span.
     */
    fun viewCoord(picturePixel: Int, viewSpan: Int, pictureSpan: Int): Float {
        if (viewSpan <= 0 || pictureSpan <= 0) {
            return 0f
        }
        return (picturePixel.toFloat() / pictureSpan.toFloat()) * viewSpan.toFloat()
    }

    /** Requested placement identity and mode; spans map input only after layout commits. */
    internal data class AppliedFrame(
        val mode: VideoMode,
        val left: Int,
        val top: Int,
        val width: Int,
        val height: Int,
    ) {
        /** Map a local X through this applied frame, or reject an invalid span. */
        fun pixelX(local: Float): Int? = clampedPixel(local, width, mode.width)

        /** Map a local Y through this applied frame, or reject an invalid span. */
        fun pixelY(local: Float): Int? = clampedPixel(local, height, mode.height)
    }

    /** Fence input between frame publication and the matching View layout. */
    internal class AppliedFrameState {
        private var pending: AppliedFrame? = null
        private var applied: AppliedFrame? = null
        private var geometryGeneration: Long = 0L

        /** @return layout generation that advances only when a new frame is applied. */
        fun appliedGeneration(): Long = geometryGeneration

        /**
         * Publish the frame requested by the current session snapshot.
         *
         * @return true when a new layout generation must complete
         */
        fun publish(frame: AppliedFrame): Boolean {
            if (pending == frame) {
                return false
            }
            pending = frame
            applied = null
            return true
        }

        /** Clear readiness when no picture frame can be laid out. */
        fun clear() {
            pending = null
            applied = null
        }

        /**
         * Commit the pending frame after Android lays out the matching actual size.
         *
         * Position is not compared because `Gravity.START` resolves physically under RTL.
         * Clipping remains the live input hit test's responsibility.
         *
         * @param width actual View width
         * @param height actual View height
         */
        fun layoutApplied(width: Int, height: Int) {
            val frame = pending ?: return
            val matched = frame.width == width && frame.height == height
            applied = if (matched) frame else null
            if (matched) {
                geometryGeneration++
            }
        }

        /** @return the applied frame only when it still matches the current mode. */
        fun admit(mode: VideoMode?): AppliedFrame? = applied?.takeIf { it.mode == mode }

        /**
         * Map a local point only when [generation] is the current applied layout.
         *
         * shortcut: no prod caller until #72 wires, remove if unused.
         *
         * @return picture pixels, or null when the layout is stale or unapplied
         */
        fun pixelFor(generation: Long, localX: Float, localY: Float): Pair<Int, Int>? {
            val frame = applied ?: return null
            if (generation != geometryGeneration) {
                return null
            }
            val x = frame.pixelX(localX) ?: return null
            val y = frame.pixelY(localY) ?: return null
            return x to y
        }
    }
}
