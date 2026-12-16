package me.trinitrix.mirax.ui.home

import android.content.Context
import android.view.View
import android.widget.TextView
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.espresso.Espresso.onView
import androidx.test.espresso.action.ViewActions.click
import androidx.test.espresso.matcher.RootMatchers.isPlatformPopup
import androidx.test.espresso.matcher.ViewMatchers.withText
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.google.common.truth.Truth.assertThat
import me.trinitrix.mirax.MiraxApp
import me.trinitrix.mirax.R
import me.trinitrix.mirax.SessionHost
import me.trinitrix.mirax.SessionPreferences
import me.trinitrix.mirax.session.ControlPanelEntry
import org.junit.Test
import org.junit.runner.RunWith

/** Verifies the Control shortcut without depending on unrelated system permission dialogs. */
@RunWith(AndroidJUnit4::class)
class AdvancedEntrySelectionTest {
    /** Missing or unknown persisted choices do not strand the user without an entry. */
    @Test
    fun invalidOrMissingEntry_defaultsToControlButton() {
        val app = ApplicationProvider.getApplicationContext<MiraxApp>()
        val prefs = app.getSharedPreferences("mirax_session", Context.MODE_PRIVATE)
        val original = prefs.getString("control_panel_entry", null)
        try {
            prefs.edit().putString("control_panel_entry", "UNRECOGNIZED").commit()
            assertThat(SessionPreferences.load(app).controlPanelEntry).isEqualTo(ControlPanelEntry.FLOATING_BUTTON)
            prefs.edit().remove("control_panel_entry").commit()
            assertThat(SessionPreferences.load(app).controlPanelEntry).isEqualTo(ControlPanelEntry.FLOATING_BUTTON)
        } finally {
            prefs.edit().apply {
                if (original == null) remove("control_panel_entry") else putString("control_panel_entry", original)
            }.commit()
        }
    }

    /** Choosing either popup option updates the trigger and persists the selection. */
    @Test
    fun controlEntrySelection_persistsBothOptions() {
        val app = ApplicationProvider.getApplicationContext<MiraxApp>()
        val original = SessionPreferences.load(app).controlPanelEntry
        val scenario = ActivityScenario.launch(MainActivity::class.java)
        try {
            scenario.onActivity { activity ->
                activity.findViewById<View>(R.id.menuButton).performClick()
                val matches = ArrayList<View>()
                val label = activity.getString(R.string.nav_control)
                activity.window.decorView.findViewsWithText(matches, label, View.FIND_VIEWS_WITH_CONTENT_DESCRIPTION)
                matches.single { it.contentDescription.toString() == label && it.isClickable }.performClick()
            }

            /** Selects the popup option labeled by [optionRes] and checks its summary and persisted [expected] entry. */
            fun select(optionRes: Int, expected: ControlPanelEntry) {
                lateinit var label: String
                scenario.onActivity { activity ->
                    label = activity.getString(optionRes)
                    assertThat(entryTrigger(activity).performClick()).isTrue()
                }
                onView(withText(label)).inRoot(isPlatformPopup()).perform(click())
                assertThat(SessionPreferences.load(app).controlPanelEntry).isEqualTo(expected)
                scenario.onActivity { activity ->
                    val trigger = entryTrigger(activity)
                    assertThat(
                        (trigger as? TextView)?.text?.contains(label) == true ||
                            trigger.contentDescription?.contains(label) == true,
                    ).isTrue()
                }
            }

            select(R.string.control_panel_entry_volume, ControlPanelEntry.VOLUME_KEYS)
            select(R.string.control_panel_entry_button, ControlPanelEntry.FLOATING_BUTTON)
        } finally {
            scenario.close()
            androidx.test.platform.app.InstrumentationRegistry.getInstrumentation().runOnMainSync {
                SessionHost.setControlPanelEntry(app, original)
            }
        }
    }

    /** @param activity Control page host. @return The current dropdown trigger. */
    private fun entryTrigger(activity: MainActivity): View =
        checkNotNull(activity.window.decorView.findViewWithTag<View>("control-panel-entry"))
}
