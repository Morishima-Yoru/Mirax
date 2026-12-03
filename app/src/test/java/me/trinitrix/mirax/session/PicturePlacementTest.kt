package me.trinitrix.mirax.session

import com.google.common.truth.Truth.assertThat
import org.junit.Test

/**
 * Behaviour tests for the picture-placement seam (issue #12).
 *
 * Seam under test: [PicturePlacement.place] — given picture size, panel size,
 * and [PictureScale], assert the placement rectangle. Uses negotiated picture
 * axes, not a decoder buffer padded to a multiple of 16.
 */
class PicturePlacementTest {

    @Test
    fun proportional_1812x2176_on_2176x1812_centered_keepsAspect_doesNotFillPanel() {
        val rect = PicturePlacement.place(
            pictureWidth = 1812,
            pictureHeight = 2176,
            panelWidth = 2176,
            panelHeight = 1812,
            scale = PictureScale.PROPORTIONAL,
        )
        assertThat(rect).isEqualTo(PicturePlacement.Rect(left = 333, top = 0, width = 1509, height = 1812))
        assertThat(rect.width).isLessThan(2176)
        assertThat(rect.height).isEqualTo(1812)
        val pictureAspect = 1812.0 / 2176.0
        assertThat(rect.width.toDouble() / rect.height.toDouble()).isWithin(0.002).of(pictureAspect)
    }

    @Test
    fun centerCrop_1812x2176_on_2176x1812_coversPanel_centerAligned() {
        val rect = PicturePlacement.place(
            pictureWidth = 1812,
            pictureHeight = 2176,
            panelWidth = 2176,
            panelHeight = 1812,
            scale = PictureScale.CENTER_CROP,
        )
        assertThat(rect).isEqualTo(PicturePlacement.Rect(left = 0, top = -400, width = 2176, height = 2613))
        assertThat(rect.width).isAtLeast(2176)
        assertThat(rect.height).isAtLeast(1812)
    }

    @Test
    fun matchEdges_equalsPanel() {
        val rect = PicturePlacement.place(
            pictureWidth = 1812,
            pictureHeight = 2176,
            panelWidth = 2176,
            panelHeight = 1812,
            scale = PictureScale.MATCH_EDGES,
        )
        assertThat(rect).isEqualTo(PicturePlacement.Rect(left = 0, top = 0, width = 2176, height = 1812))
    }

    @Test
    fun actual_centersSmallerPictureWithoutScaling() {
        val rect = PicturePlacement.place(800, 600, 1000, 800, PictureScale.ACTUAL)
        assertThat(rect).isEqualTo(PicturePlacement.Rect(left = 100, top = 100, width = 800, height = 600))
    }

    @Test
    fun actual_centersLargerPictureWithNegativeOffsets() {
        val rect = PicturePlacement.place(1920, 1200, 1000, 800, PictureScale.ACTUAL)
        assertThat(rect).isEqualTo(PicturePlacement.Rect(left = -460, top = -200, width = 1920, height = 1200))
    }

    @Test
    fun cursorCutoutPaddingIsCountedOnce_andCroppedNegativeCoordinatesAreKept() {
        val horizontal = PicturePlacement.CursorAxis.Transform(
            PicturePlacement.CursorAxis(120, 20, 800, 400, 16, 4),
        )
        assertThat(horizontal.origin).isEqualTo(100)
        assertThat(horizontal.translation(10) + 20).isEqualTo(132f)
        assertThat(horizontal.translation(-10) + 20).isEqualTo(92f)
        assertThat(horizontal.translation(10) + 20).isEqualTo(132f)
        assertThat(horizontal.size).isEqualTo(32)

        val vertical = PicturePlacement.CursorAxis.Transform(
            PicturePlacement.CursorAxis(-150, 50, 1200, 1200, 16, 5),
        )
        assertThat(vertical.origin).isEqualTo(-200)
        assertThat(vertical.translation(-7) + 50).isEqualTo(-162f)
    }

    @Test
    fun cursorShapeSwapWithSameSize_updatesHotspotWithoutChangingSize() {
        val axis = PicturePlacement.CursorAxis(18, 18, 750, 1000, 32, 2)
        val first = PicturePlacement.CursorAxis.Transform(axis)
        val replacement = PicturePlacement.CursorAxis.Transform(axis.copy(hotspot = 4))
        assertThat(first.size).isEqualTo(24)
        assertThat(replacement.size).isEqualTo(first.size)
        assertThat(first.translation(0)).isEqualTo(-1f)
        assertThat(replacement.translation(0)).isEqualTo(-3f)
    }

    @Test
    fun placement_usesPictureSize_notDecoderBufferPadding() {
        // Decoder buffer 1824×2176; negotiated picture is 1812×2176.
        val fromPicture = PicturePlacement.place(
            pictureWidth = 1812,
            pictureHeight = 2176,
            panelWidth = 2176,
            panelHeight = 1812,
            scale = PictureScale.PROPORTIONAL,
        )
        val fromPaddedBuffer = PicturePlacement.place(
            pictureWidth = 1824,
            pictureHeight = 2176,
            panelWidth = 2176,
            panelHeight = 1812,
            scale = PictureScale.PROPORTIONAL,
        )
        assertThat(fromPicture).isEqualTo(
            PicturePlacement.Rect(left = 333, top = 0, width = 1509, height = 1812),
        )
        assertThat(fromPicture).isNotEqualTo(fromPaddedBuffer)
    }

    @Test
    fun nextPlacement_usesNewlyChosenScale() {
        val rect = PicturePlacement.place(
            pictureWidth = 1812,
            pictureHeight = 2176,
            panelWidth = 2176,
            panelHeight = 1812,
            scale = PictureScale.MATCH_EDGES,
        )
        assertThat(rect).isEqualTo(PicturePlacement.Rect(left = 0, top = 0, width = 2176, height = 1812))
    }

    @Test
    fun inputFrame_rejectsSnapshotAndOldLayoutUntilNewGeometryIsApplied() {
        val frames = PictureTouchMap.AppliedFrameState()
        val oldMode = VideoMode(width = 1812, height = 2176, refreshHz = 60)
        val centered = PicturePlacement.place(
            pictureWidth = oldMode.width,
            pictureHeight = oldMode.height,
            panelWidth = 2176,
            panelHeight = 1812,
            scale = PictureScale.PROPORTIONAL,
        )
        frames.publish(
            PictureTouchMap.AppliedFrame(oldMode, centered.left, centered.top, centered.width, centered.height),
        )
        frames.layoutApplied(width = centered.width, height = centered.height)

        // A fully visible centered child has local right 1509, not stage right 2176.
        assertThat(frames.admit(oldMode)).isNotNull()

        val cropped = PicturePlacement.place(
            pictureWidth = oldMode.width,
            pictureHeight = oldMode.height,
            panelWidth = 2176,
            panelHeight = 1812,
            scale = PictureScale.CENTER_CROP,
        )
        frames.publish(
            PictureTouchMap.AppliedFrame(oldMode, cropped.left, cropped.top, cropped.width, cropped.height),
        )
        assertThat(frames.admit(oldMode)).isNull()
        frames.layoutApplied(width = cropped.width, height = cropped.height)
        assertThat(frames.admit(oldMode)).isNotNull()

        // The session can publish a new mode before layoutPicture() runs.
        val newMode = VideoMode(width = 2000, height = 2000, refreshHz = 60)
        assertThat(frames.admit(newMode)).isNull()
        assertThat(frames.publish(
            PictureTouchMap.AppliedFrame(newMode, left = 0, top = 0, width = 2000, height = 2000),
        )).isTrue()
        assertThat(frames.admit(newMode)).isNull()

        // The old actual size cannot complete the newly published frame.
        frames.layoutApplied(width = cropped.width, height = cropped.height)
        assertThat(frames.admit(newMode)).isNull()
        assertThat(frames.admit(newMode)?.pixelX(500f)).isNull()

        frames.layoutApplied(width = 2000, height = 2000)
        val applied = checkNotNull(frames.admit(newMode))
        assertThat(applied.pixelX(500f)).isEqualTo(500)
        assertThat(applied.pixelY(500f)).isEqualTo(500)
        assertThat(frames.admit(oldMode)).isNull()
    }

    @Test
    fun inputFrame_sameSizeShiftStaysPendingUntilActualLayoutCommits() {
        val frames = PictureTouchMap.AppliedFrameState()
        val mode = VideoMode(width = 2000, height = 2000, refreshHz = 60)
        frames.publish(
            PictureTouchMap.AppliedFrame(mode, left = 0, top = 0, width = 2000, height = 2000),
        )
        frames.layoutApplied(width = 2000, height = 2000)
        assertThat(frames.admit(mode)).isNotNull()

        assertThat(frames.publish(
            PictureTouchMap.AppliedFrame(mode, left = 100, top = 50, width = 2000, height = 2000),
        )).isTrue()
        assertThat(frames.admit(mode)).isNull()

        // The actual layout callback commits the shift even though the size is unchanged.
        frames.layoutApplied(width = 2000, height = 2000)
        val applied = checkNotNull(frames.admit(mode))
        assertThat(applied.pixelX(500f)).isEqualTo(500)
    }

    @Test
    fun inputFrame_refreshOnlySameSizeCommitsOnMatchingLayout() {
        val frames = PictureTouchMap.AppliedFrameState()
        val mode60 = VideoMode(width = 2176, height = 1812, refreshHz = 60)
        val mode30 = VideoMode(width = 2176, height = 1812, refreshHz = 30)
        frames.publish(
            PictureTouchMap.AppliedFrame(mode60, left = 0, top = 0, width = 2176, height = 1812),
        )
        frames.layoutApplied(width = 2176, height = 1812)
        assertThat(frames.admit(mode60)).isNotNull()

        assertThat(frames.publish(
            PictureTouchMap.AppliedFrame(mode30, left = 0, top = 0, width = 2176, height = 1812),
        )).isTrue()
        assertThat(frames.admit(mode30)).isNull()

        frames.layoutApplied(width = 2176, height = 1812)
        assertThat(frames.admit(mode30)).isNotNull()
        assertThat(frames.pixelFor(frames.appliedGeneration(), 500f, 500f)).isNotNull()
    }

    @Test
    fun inputFrame_pixelForAdmitsOnlyCurrentGenerationCoords() {
        val frames = PictureTouchMap.AppliedFrameState()
        val oldMode = VideoMode(width = 1000, height = 1000, refreshHz = 60)
        frames.publish(
            PictureTouchMap.AppliedFrame(oldMode, left = 0, top = 0, width = 1000, height = 1000),
        )
        frames.layoutApplied(width = 1000, height = 1000)
        val oldGeneration = frames.appliedGeneration()
        // Picture width 1000, local x=500 on a 1000-wide view maps to 500.
        assertThat(frames.pixelFor(oldGeneration, 500f, 500f)).isEqualTo(500 to 500)

        val newMode = VideoMode(width = 2000, height = 2000, refreshHz = 60)
        assertThat(frames.publish(
            PictureTouchMap.AppliedFrame(newMode, left = 0, top = 0, width = 2000, height = 2000),
        )).isTrue()
        // Layout pending: old generation no longer maps once the new layout applies.
        frames.layoutApplied(width = 2000, height = 2000)
        val newGeneration = frames.appliedGeneration()
        assertThat(newGeneration).isNotEqualTo(oldGeneration)
        // Same local point under the new 2000-wide span maps to 500 through the new mode.
        assertThat(frames.pixelFor(newGeneration, 500f, 500f)).isEqualTo(500 to 500)
        // Stale generation coords are dropped, not remapped through the new spans.
        assertThat(frames.pixelFor(oldGeneration, 500f, 500f)).isNull()
    }

    @Test
    fun inputFrame_mismatchedLayoutDoesNotAdvanceGeneration() {
        val frames = PictureTouchMap.AppliedFrameState()
        val mode = VideoMode(width = 2000, height = 2000, refreshHz = 60)
        frames.publish(
            PictureTouchMap.AppliedFrame(mode, left = 0, top = 0, width = 2000, height = 2000),
        )
        assertThat(frames.appliedGeneration()).isEqualTo(0L)
        assertThat(frames.pixelFor(0L, 500f, 500f)).isNull()

        // Old actual size cannot complete the new frame: generation stays 0, no mapping.
        frames.layoutApplied(width = 1000, height = 1000)
        assertThat(frames.admit(mode)).isNull()
        assertThat(frames.appliedGeneration()).isEqualTo(0L)
        assertThat(frames.pixelFor(0L, 500f, 500f)).isNull()

        frames.layoutApplied(width = 2000, height = 2000)
        assertThat(frames.appliedGeneration()).isEqualTo(1L)
        assertThat(frames.pixelFor(1L, 500f, 500f)).isEqualTo(500 to 500)
    }
}
