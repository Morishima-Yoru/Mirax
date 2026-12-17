package me.trinitrix.mirax.session

import com.google.common.truth.Truth.assertThat
import org.junit.Test

class AppliedViewportTest {
    private val mode = VideoMode(1812, 2176, 60)
    private val other = VideoMode(1920, 1080, 60)

    @Test
    fun waitingFrameIsNotAdmittedUntilMeasuredLayoutAndClipMatch() {
        val state = PictureTouchMap.AppliedFrameState()
        val rect = PicturePlacement.place(1812, 2176, 2176, 1812, PictureScale.ACTUAL)
        assertThat(
            state.publish(mode, PictureScale.ACTUAL, 182, -182, rect.width, rect.height, 182, 0, 1994, 1812),
        ).isTrue()
        assertThat(state.admit(mode, PictureScale.ACTUAL)).isNull()
        assertThat(
            state.layoutApplied(182, -182, rect.width, rect.height, 182, 0, 1994, 1812),
        ).isTrue()
        val applied = state.admit(mode, PictureScale.ACTUAL)
        assertThat(applied).isNotNull()
        assertThat(applied?.pixelAt(0f, 182f)).isEqualTo(0 to 182)
        assertThat(applied?.isVisibleLocal(0f, 0f)).isFalse()
        assertThat(applied?.isVisibleLocal(0f, 182f)).isTrue()
        assertThat(applied?.stageCoord(0, 182)?.first?.toInt()).isEqualTo(182)
    }

    @Test
    fun sameSizeInsetMismatchParksInput() {
        val state = PictureTouchMap.AppliedFrameState()
        state.publish(mode, PictureScale.ACTUAL, 182, -182, 1812, 2176, 182, 0, 1994, 1812)
        assertThat(state.layoutApplied(182, -182, 1812, 2176, 182, 0, 1994, 1812)).isTrue()
        val first = state.admit(mode, PictureScale.ACTUAL)
        state.publish(mode, PictureScale.ACTUAL, 182, -182, 1812, 2176, 190, 0, 1994, 1812)
        assertThat(state.layoutApplied(182, -182, 1812, 2176, 182, 0, 1994, 1812)).isFalse()
        assertThat(state.admit(mode, PictureScale.ACTUAL)).isNull()
        assertThat(state.admit(other, PictureScale.ACTUAL)).isNull()
        assertThat(first).isNotNull()
    }

    @Test
    fun republishedSameGeometryRejectsStaleGeneration() {
        val state = PictureTouchMap.AppliedFrameState()
        state.publish(mode, PictureScale.ACTUAL, 182, -182, 1812, 2176, 182, 0, 1994, 1812)
        state.layoutApplied(182, -182, 1812, 2176, 182, 0, 1994, 1812)
        val first = state.admit(mode, PictureScale.ACTUAL)
        val firstGeneration = state.appliedGeneration()

        state.publish(mode, PictureScale.PROPORTIONAL, 0, 0, 1000, 1200, 0, 0, 1000, 1200)
        state.layoutApplied(0, 0, 1000, 1200, 0, 0, 1000, 1200)
        val second = state.admit(mode, PictureScale.PROPORTIONAL)
        assertThat(second).isNotNull()

        state.publish(mode, PictureScale.ACTUAL, 182, -182, 1812, 2176, 182, 0, 1994, 1812)
        state.layoutApplied(182, -182, 1812, 2176, 182, 0, 1994, 1812)
        val third = state.admit(mode, PictureScale.ACTUAL)
        assertThat(third).isNotEqualTo(first)
        assertThat(third?.serial).isNotEqualTo(first?.serial)
        assertThat(state.appliedGeneration()).isGreaterThan(firstGeneration)

        state.clear()
        assertThat(state.admit(mode, PictureScale.ACTUAL)).isNull()
        assertThat(state.admit(mode, PictureScale.PROPORTIONAL)).isNull()
    }

    @Test
    fun repeatedCommitOfSameLayoutDoesNotAdvanceGeneration() {
        val state = PictureTouchMap.AppliedFrameState()
        state.publish(mode, PictureScale.ACTUAL, 182, -182, 1812, 2176, 182, 0, 1994, 1812)
        assertThat(state.layoutApplied(182, -182, 1812, 2176, 182, 0, 1994, 1812)).isTrue()
        val generation = state.appliedGeneration()
        assertThat(state.layoutApplied(182, -182, 1812, 2176, 182, 0, 1994, 1812)).isFalse()
        assertThat(state.appliedGeneration()).isEqualTo(generation)
        assertThat(state.publish(mode, PictureScale.ACTUAL, 182, -182, 1812, 2176, 182, 0, 1994, 1812))
            .isFalse()
    }
}
