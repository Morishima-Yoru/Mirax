package me.trinitrix.mirax.ui.home

import android.content.Context
import android.view.View
import android.widget.TextView
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.espresso.Espresso.onView
import androidx.test.espresso.action.ViewActions.click
import androidx.test.espresso.assertion.ViewAssertions.doesNotExist
import androidx.test.espresso.assertion.ViewAssertions.matches
import androidx.test.espresso.matcher.RootMatchers.isDialog
import androidx.test.espresso.matcher.ViewMatchers.isChecked
import androidx.test.espresso.matcher.ViewMatchers.withId
import androidx.test.espresso.matcher.ViewMatchers.withText
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.google.common.truth.Truth.assertThat
import me.trinitrix.mirax.MiraxApp
import me.trinitrix.mirax.R
import me.trinitrix.mirax.SessionHost
import me.trinitrix.mirax.TestSettingsProbe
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
            assertThat(TestSettingsProbe.persisted(app).controlPanelEntry).isEqualTo(ControlPanelEntry.FLOATING_BUTTON)
            prefs.edit().remove("control_panel_entry").commit()
            assertThat(TestSettingsProbe.persisted(app).controlPanelEntry).isEqualTo(ControlPanelEntry.FLOATING_BUTTON)
        } finally {
            prefs.edit().apply {
                if (original == null) remove("control_panel_entry") else putString("control_panel_entry", original)
            }.commit()
        }
    }

    /** Verifies the preselected shortcut survives cancellation and either choice persists. */
    @Test
    fun controlEntrySelection_persistsBothOptions() {
        val app = ApplicationProvider.getApplicationContext<MiraxApp>()
        val original = TestSettingsProbe.persisted(app).controlPanelEntry
        val scenario = ActivityScenario.launch(MainActivity::class.java)
        try {
            scenario.onActivity { activity ->
                activity.findViewById<View>(R.id.menuButton).performClick()
                val matches = ArrayList<View>()
                val label = activity.getString(R.string.nav_control)
                activity.window.decorView.findViewsWithText(matches, label, View.FIND_VIEWS_WITH_CONTENT_DESCRIPTION)
                matches.single { it.contentDescription.toString() == label && it.isClickable }.performClick()
            }

            /**
             * Opens the shortcut dialog from its settings row.
             * @param option Entry to locate in the dialog.
             * @return The localized option label.
             */
            fun openDialog(option: ControlPanelEntry): String {
                val optionRes = when (option) {
                    ControlPanelEntry.FLOATING_BUTTON -> R.string.control_panel_entry_button
                    ControlPanelEntry.VOLUME_KEYS -> R.string.control_panel_entry_volume
                }
                lateinit var label: String
                scenario.onActivity { activity ->
                    label = activity.getString(optionRes)
                    assertThat(entryTrigger(activity).performClick()).isTrue()
                }
                return label
            }

            /**
             * Verifies the live selection, saved preference, and visible summary agree.
             * @param expected Expected shortcut entry.
             * @param label Localized label of that entry.
             */
            fun assertSelection(expected: ControlPanelEntry, label: String) {
                assertThat(app.session.snapshot().controlPanelEntry).isEqualTo(expected)
                assertThat(TestSettingsProbe.persisted(app).controlPanelEntry).isEqualTo(expected)
                scenario.onActivity { activity ->
                    val trigger = entryTrigger(activity)
                    assertThat(
                        (trigger as? TextView)?.text?.contains(label) == true ||
                            trigger.contentDescription?.contains(label) == true,
                    ).isTrue()
                }
            }

            val originalLabel = openDialog(original)
            onView(withText(originalLabel)).inRoot(isDialog()).check(matches(isChecked()))
            val cancel = withId(android.R.id.button2)
            onView(cancel).inRoot(isDialog()).perform(click())
            onView(cancel).check(doesNotExist())
            assertSelection(original, originalLabel)

            for (option in ControlPanelEntry.entries.filterNot { it == original } + original) {
                val label = openDialog(option)
                onView(withText(label)).inRoot(isDialog()).perform(click())
                assertSelection(option, label)
            }
        } finally {
            scenario.close()
            androidx.test.platform.app.InstrumentationRegistry.getInstrumentation().runOnMainSync {
                SessionHost.setControlPanelEntry(app, original)
            }
        }
    }

    /** @param activity Control page host. @return The row that opens the shortcut dialog. */
    private fun entryTrigger(activity: MainActivity): View =
        checkNotNull(activity.window.decorView.findViewWithTag<View>("control-panel-entry"))
}
