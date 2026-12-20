package me.trinitrix.mirax.ui.home

import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import me.trinitrix.mirax.MiraxApp
import me.trinitrix.mirax.R
import me.trinitrix.mirax.SessionHost
import me.trinitrix.mirax.session.ControlPanelEntry
import me.trinitrix.mirax.session.SessionSnapshot
import me.trinitrix.mirax.session.SettingsIntent

/** Control page: panel entry, gesture protection, floating ball and cutout settings. */
internal class ControlSettingsPage(
    private val activity: MainActivity,
    private val style: SettingsStyle,
) : SettingsPage, SettingsStyleApi by style {
    internal fun ballOn(snapshot: SessionSnapshot): Boolean {
        return snapshot.floatingBallEnabled && !snapshot.showOverlayPermissionReminder
    }

    /**
     * @param snapshot Initial shortcut, protection, overlay, and cutout settings.
     * @return The controls page without changing permission or projection ownership.
     */
    override fun build(page: Page, snapshot: SessionSnapshot): LinearLayout = column().apply {
        addView(pageTitle(activity.getString(R.string.nav_control)).apply { isAccessibilityHeading = true })
        addView(style.SettingLink(
            R.string.control_panel_entry_title,
            "control-panel-entry",
            controlPanelEntryLabel(snapshot.controlPanelEntry),
            kind = SettingLinkKind.CHOOSER,
            onClick = ::showControlPanelDialog,
        ))
        addView(gestureExitRow(snapshot))
        addView(styleSettingsSwitch(
            switchRow(activity.getString(R.string.show_floating_ball), ballOn(snapshot), ::onFloatingBall),
            "ball",
        ))
        addView(styleSettingsSwitch(
            switchRow(activity.getString(R.string.camera_cutout_affects_layout), snapshot.cameraCutoutAffectsLayout) {
                applyResolutionSetting(SettingsIntent.SetCameraCutoutAffectsLayout(it))
                activity.navigation.refreshDashboardInsets()
            },
            "cutout",
        ))
    }

    /**
     * Rebinds the controls without submitting an action or requesting permission.
     *
     * @param root Existing controls page.
     * @param snapshot Latest committed control settings.
     */
    override fun update(root: View, page: Page, snapshot: SessionSnapshot) {
        val column = contentColumn(root)
        column.findViewWithTag<SettingsStyle.SettingLink>("control-panel-entry")?.updateDetail(controlPanelEntryLabel(snapshot.controlPanelEntry))
        updateSwitch(column, "prevent-gesture-exit", snapshot.preventGestureExit)
        updateSwitch(column, "ball", ballOn(snapshot))
        updateSwitch(column, "cutout", snapshot.cameraCutoutAffectsLayout)
    }

    private fun onFloatingBall(enabled: Boolean) {
        if (!enabled) {
            activity.navigation.render(
                SessionHost.applySettings(activity, SettingsIntent.SetFloatingBallEnabled(false)),
            )
            return
        }
        val session = MiraxApp.instance.session
        if (!session.snapshot().showOverlayPermissionReminder) {
            activity.navigation.render(
                SessionHost.applySettings(activity, SettingsIntent.SetFloatingBallEnabled(true)),
            )
            return
        }
        MaterialAlertDialogBuilder(activity)
            .setTitle(R.string.overlay_request_title)
            .setMessage(R.string.overlay_request_body)
            .setNegativeButton(R.string.overlay_deny) { _, _ ->
                activity.enableBallWhenOverlayGranted = false
                MaterialAlertDialogBuilder(activity)
                    .setTitle(R.string.overlay_denied_title)
                    .setMessage(R.string.overlay_denied_body)
                    .setPositiveButton(R.string.overlay_dismiss, null)
                    .show()
                activity.navigation.render(MiraxApp.instance.session.snapshot())
            }
            .setPositiveButton(R.string.overlay_grant) { _, _ ->
                activity.enableBallWhenOverlayGranted = true
                activity.navigation.render(SessionHost.requestOverlayPermission(activity))
            }
            .setOnCancelListener { activity.navigation.render(MiraxApp.instance.session.snapshot()) }
            .show()
    }

    /**
     * @param entry Shortcut option to describe.
     * @return The same localized label used in the row and its dialog.
     */
    private fun controlPanelEntryLabel(entry: ControlPanelEntry): String = activity.getString(when (entry) {
        ControlPanelEntry.FLOATING_BUTTON -> R.string.control_panel_entry_button
        ControlPanelEntry.VOLUME_KEYS -> R.string.control_panel_entry_volume
    })

    /** @param anchor Shortcut row to refocus after applying or cancelling the choice. */
    private fun showControlPanelDialog(anchor: View) {
        val entries = ControlPanelEntry.entries
        val session = MiraxApp.instance.session
        val builder = MaterialAlertDialogBuilder(activity).apply {
            setTitle(R.string.control_panel_entry_title)
            setSingleChoiceItems(entries.map(::controlPanelEntryLabel).toTypedArray(), session.snapshot().controlPanelEntry.ordinal) { dialog, index ->
                val choice = entries[index]
                if (choice != session.snapshot().controlPanelEntry) {
                    activity.navigation.render(SessionHost.setControlPanelEntry(activity, choice))
                }
                dialog.dismiss()
            }
            setNegativeButton(android.R.string.cancel, null)
        }
        style.showFrom(builder, anchor)
    }

    /**
     * @param snapshot Initial protection preference.
     * @return The toggle with its adjacent exit instructions button.
     */
    private fun gestureExitRow(snapshot: SessionSnapshot): LinearLayout {
        val title = activity.getString(R.string.prevent_gesture_exit)
        val label = TextView(activity).apply {
            text = title
            textSize = 17f
            setTextColor(activity.getColor(R.color.mirax_on_surface))
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        val toggle = styleSettingsSwitch(
            switchRow("", snapshot.preventGestureExit) {
                activity.navigation.render(SessionHost.setPreventGestureExit(activity, it))
            },
            "prevent-gesture-exit",
        ).apply {
            contentDescription = title
            minimumWidth = dp(48)
            setPadding(0, 0, 0, 0)
        }
        return LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(
                labelWithInfo(label, R.string.prevent_gesture_exit_hint, "gesture-help"),
                LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f),
            )
            addView(toggle, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        }
    }
}
