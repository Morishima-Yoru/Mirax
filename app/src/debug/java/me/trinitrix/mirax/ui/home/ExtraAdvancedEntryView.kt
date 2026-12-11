package me.trinitrix.mirax.ui.home

import android.app.Activity
import android.view.View
import android.widget.LinearLayout
import com.google.android.material.button.MaterialButton
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import me.trinitrix.mirax.MiraxApp
import me.trinitrix.mirax.R
import me.trinitrix.mirax.mock.MockProjection
import me.trinitrix.mirax.session.SessionSnapshot

/**
 * Debug Advanced-page entry for replayable mock projection UI scenarios.
 *
 * Shadows the release placeholder with the same fully qualified name. The
 * button follows the shared [MockProjection.canStart] admission rule and
 * offers the built-in scenarios through the debug receiver.
 */
internal object ExtraAdvancedEntryView {
    /**
     * Build the scenario picker entry.
     *
     * @param activity host used for the button and dialog.
     * @param snapshot current session state for the initial enabled state.
     * @return the mock entry button, enabled only when admission passes.
     */
    fun build(activity: Activity, snapshot: SessionSnapshot): View =
        MaterialButton(
            activity,
            null,
            com.google.android.material.R.attr.materialButtonOutlinedStyle,
        ).apply {
            id = R.id.mock_projection_debug
            setText(R.string.mock_projection_debug)
            isAllCaps = false
            cornerRadius = dp(activity, 14)
            minHeight = dp(activity, 48)
            isEnabled = MockProjection.canStart(activity, snapshot)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(activity, 12) }
            setOnClickListener { showScenarioPicker(activity) }
        }

    /**
     * Refresh the entry enabled state from the latest snapshot.
     *
     * @param root Advanced page root holding the entry button.
     * @param snapshot current session state.
     */
    fun update(root: View, snapshot: SessionSnapshot) {
        val activity = root.context as? Activity ?: return
        root.findViewById<MaterialButton>(R.id.mock_projection_debug)?.isEnabled =
            MockProjection.canStart(activity, snapshot)
    }

    private fun showScenarioPicker(activity: Activity) {
        val scenarios = MockProjection.builtinScenarios()
        val labels = scenarios.map(::scenarioLabel).toTypedArray()
        MaterialAlertDialogBuilder(activity)
            .setTitle(R.string.mock_projection_debug)
            .setItems(labels) { _, which ->
                val live = MiraxApp.instance.session.snapshot()
                if (MockProjection.canStart(activity, live)) {
                    activity.sendBroadcast(MockProjection.launchIntent(activity, scenarios[which]))
                }
            }
            .show()
    }

    private fun scenarioLabel(scenario: MockProjection.Scenario): String {
        val name = scenario.name ?: "Unknown source"
        val mode = scenario.mode
        val panel = if (scenario.panelExpanded) "panel open" else "panel closed"
        return "$name, ${mode.width}×${mode.height}@${mode.refreshHz}, $panel"
    }

    private fun dp(activity: Activity, value: Int): Int =
        (value * activity.resources.displayMetrics.density).toInt()
}
