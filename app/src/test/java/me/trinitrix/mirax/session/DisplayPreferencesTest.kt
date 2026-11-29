package me.trinitrix.mirax.session

import com.google.common.truth.Truth.assertThat
import org.junit.Test

/**
 * Direct ownership of the prevent-gesture-exit request on [DisplayPreferences].
 * Disk load stays in SessionPreferencesTest.
 */
class DisplayPreferencesTest {

    @Test
    fun preventGestureExit_defaultsOff_andKeepsInitialValue() {
        assertThat(DisplayPreferences().preventGestureExit).isFalse()
        assertThat(DisplayPreferences().touchEnabled).isTrue()
        assertThat(
            DisplayPreferences(initialPreventGestureExit = true).preventGestureExit,
        ).isTrue()
    }

    @Test
    fun preventGestureExit_changeStaysIndependentOfTouch() {
        val preferences = DisplayPreferences(
            initialTouchEnabled = false,
            initialPreventGestureExit = false,
        )

        preferences.setPreventGestureExit(true)
        assertThat(preferences.preventGestureExit).isTrue()
        assertThat(preferences.touchEnabled).isFalse()

        preferences.setTouchEnabled(true)
        assertThat(preferences.preventGestureExit).isTrue()
        assertThat(preferences.touchEnabled).isTrue()

        preferences.setPreventGestureExit(false)
        assertThat(preferences.preventGestureExit).isFalse()
        assertThat(preferences.touchEnabled).isTrue()
    }
}
