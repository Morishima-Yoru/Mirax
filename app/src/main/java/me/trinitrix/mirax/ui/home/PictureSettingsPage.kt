package me.trinitrix.mirax.ui.home

import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.widget.doAfterTextChanged
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import me.trinitrix.mirax.MiraxApp
import me.trinitrix.mirax.R
import me.trinitrix.mirax.SessionHost
import me.trinitrix.mirax.session.PictureScale
import me.trinitrix.mirax.session.SessionSnapshot
import me.trinitrix.mirax.session.SettingsIntent
import me.trinitrix.mirax.session.StandardVideoModes

/** Picture page: resolution links, inline bitrate editor, scale chooser and display switches. */
internal class PictureSettingsPage(
    private val activity: MainActivity,
    private val style: SettingsStyle,
) : SettingsPage, SettingsStyleApi by style {
    /** Guards the bitrate field's focus-loss listener while navigation commits its draft. */
    private var committingBitrate = false

    override fun signature(page: Page, snapshot: SessionSnapshot): String = Page.PICTURE.name

    override fun commitInlineEdit(focused: EditText): Boolean {
        if (focused.tag != "max-bitrate") return false
        committingBitrate = true
        try {
            persistMaxBitrate(focused)
        } finally {
            committingBitrate = false
        }
        return true
    }

    /**
     * @param snapshot Initial picture settings and mode selections.
     * @return The resolution and bitrate group followed by display, touch and experimental vsync controls.
     */
    override fun build(page: Page, snapshot: SessionSnapshot): LinearLayout = column().apply {
        addView(pageTitle(activity.getString(R.string.nav_picture)).apply { isAccessibilityHeading = true })
        addView(frameLabel(activity.getString(R.string.picture_resolution_bitrate)).apply {
            isAccessibilityHeading = true
        })
        addView(style.SettingLink(R.string.standard_modes_label, "link-MODES", modesSummary(snapshot)) {
            activity.navigation.openPage(Page.MODES)
        })
        addView(style.SettingLink(R.string.custom_resolution, "link-CUSTOM", customSummary(snapshot)) {
            activity.navigation.openPage(Page.CUSTOM)
        })
        addView(maxBitrateRow(snapshot.maxVideoBitrateBps))
        addView(frameLabel(activity.getString(R.string.picture_display_touch), topDp = 28).apply {
            isAccessibilityHeading = true
        })
        addView(style.SettingLink(
            R.string.settings_scale_title,
            "link-scale",
            scaleLabel(snapshot.pictureScale),
            kind = SettingLinkKind.CHOOSER,
            onClick = ::showScaleDialog,
        ))
        addView(settingsSwitch(R.string.section_touch, "touch", snapshot.touchEnabled) {
            SettingsIntent.SetTouchEnabled(it)
        })
        addView(settingsSwitch(R.string.control_panel_lock_orientation, "orientation-lock", snapshot.orientationLockEnabled) {
            SettingsIntent.SetOrientationLockEnabled(it)
        })
        addView(settingsSwitch(
            R.string.settings_timestamped_vsync,
            "timestamped-vsync",
            snapshot.timestampedVsyncEnabled,
        ) {
            SettingsIntent.SetTimestampedVsyncEnabled(it)
        })
    }

    /**
     * Refreshes committed values without replacing controls or an active bitrate draft.
     *
     * @param root Existing picture page.
     * @param snapshot Latest picture settings.
     */
    override fun update(root: View, page: Page, snapshot: SessionSnapshot) {
        val column = contentColumn(root)
        column.findViewWithTag<SettingsStyle.SettingLink>("link-MODES")?.updateDetail(modesSummary(snapshot))
        column.findViewWithTag<SettingsStyle.SettingLink>("link-CUSTOM")?.updateDetail(customSummary(snapshot))
        column.findViewWithTag<SettingsStyle.SettingLink>("link-scale")?.updateDetail(scaleLabel(snapshot.pictureScale))
        updateSwitch(column, "touch", snapshot.touchEnabled)
        updateSwitch(column, "orientation-lock", snapshot.orientationLockEnabled)
        updateSwitch(column, "timestamped-vsync", snapshot.timestampedVsyncEnabled)
        val field = column.findViewWithTag<EditText>("max-bitrate") ?: return
        if (field.hasFocus() || field.getTag(R.id.field_invalid) == true) return
        val value = StandardVideoModes.maxBitrateKbps(snapshot.maxVideoBitrateBps).toString()
        if (field.text?.toString() != value) field.setText(value)
    }

    internal fun customSummary(snapshot: SessionSnapshot): String {
        val modes = snapshot.customModes
        if (modes.isEmpty()) {
            return activity.getString(R.string.custom_empty)
        }
        if (modes.size == 1) {
            return modes[0].format()
        }
        return activity.getString(R.string.custom_summary_many, modes[0].format(), modes.size - 1)
    }

    internal fun modesSummary(snapshot: SessionSnapshot): String {
        val checked = snapshot.standardModes.count { it.checked } + snapshot.microsoftModes.count { it.checked }
        return activity.getString(R.string.modes_checked_count, checked)
    }

    private fun scaleLabel(scale: PictureScale): String {
        return when (scale) {
            PictureScale.PROPORTIONAL -> activity.getString(R.string.scale_proportional)
            PictureScale.CENTER_CROP -> activity.getString(R.string.scale_center_crop)
            PictureScale.MATCH_EDGES -> activity.getString(R.string.scale_match_edges)
            PictureScale.ACTUAL -> activity.getString(R.string.scale_actual)
        }
    }

    /**
     * @param bps Initial bitrate limit in bits per second.
     * @return The bitrate editor, unit, and validation border state.
     */
    private fun maxBitrateRow(bps: Long): LinearLayout {
        val label = activity.getString(R.string.max_video_bitrate)
        val field = EditText(activity).apply {
            tag = "max-bitrate"
            setText(StandardVideoModes.maxBitrateKbps(bps).toString())
            setTextColor(activity.getColor(R.color.mirax_on_surface))
            textSize = 20f
            background = fieldLine(false)
            setPadding(0, dp(16), 0, dp(16))
            inputType = InputType.TYPE_CLASS_NUMBER
            imeOptions = EditorInfo.IME_ACTION_DONE
            contentDescription = label
            doAfterTextChanged { style.markFieldInvalid(this, false) }
            setOnFocusChangeListener { view, hasFocus ->
                style.restyleField(view as EditText)
                if (!hasFocus && !committingBitrate) {
                    activity.navigation.render(persistMaxBitrate(this))
                }
            }
            setOnEditorActionListener { view, actionId, _ ->
                if (actionId != EditorInfo.IME_ACTION_DONE) return@setOnEditorActionListener false
                if (activity.currentFocus === view && activity.navigation.finishEditingBeforeNavigation()) {
                    activity.navigation.render(MiraxApp.instance.session.snapshot())
                }
                true
            }
        }
        val unit = TextView(activity).apply {
            setText(R.string.max_video_bitrate_unit)
            textSize = 16f
            setTextColor(activity.getColor(R.color.mirax_muted))
        }
        val fieldParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        val unitParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT)
            .apply { marginStart = dp(12) }
        return LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPaddingRelative(0, dp(16), 0, dp(12))
            addView(frameLabel(label).apply { importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO })
            addView(adaptiveRow({ field.textWidth("00000") + unit.textWidth() + dp(12) }) { stacked ->
                fieldParams.width = if (stacked) LinearLayout.LayoutParams.MATCH_PARENT else 0
                fieldParams.weight = if (stacked) 0f else 1f
                unitParams.marginStart = if (stacked) 0 else dp(12)
            }.apply {
                gravity = Gravity.CENTER_VERTICAL
                addView(field, fieldParams)
                addView(unit, unitParams)
            })
        }
    }

    /**
     * Commits a valid bitrate; an invalid draft stays marked for correction.
     *
     * @param field Bitrate editor holding the draft in kbps.
     * @return The committed snapshot, or the unchanged snapshot on invalid input.
     */
    internal fun persistMaxBitrate(field: EditText): SessionSnapshot {
        val kbps = field.text?.toString()?.trim()?.toIntOrNull()
        val session = MiraxApp.instance.session
        if (kbps == null) {
            style.markFieldInvalid(field, true)
            field.announceForAccessibility(activity.getString(R.string.max_video_bitrate_invalid))
            return session.snapshot()
        }
        style.markFieldInvalid(field, false)
        val snapshot = SessionHost.applySettings(
            activity,
            SettingsIntent.SetMaxVideoBitrateBps(StandardVideoModes.maxBitrateBpsFromKbps(kbps)),
        )
        val applied = StandardVideoModes.maxBitrateKbps(snapshot.maxVideoBitrateBps)
        val shown = applied.toString()
        if (field.text?.toString() != shown) {
            field.setText(shown)
            field.setSelection(shown.length)
        }
        if (kbps != applied) {
            field.announceForAccessibility(activity.getString(R.string.max_video_bitrate_adjusted, applied))
        }
        return snapshot
    }

    /** @param anchor Scale row to refocus after applying or cancelling the choice. */
    private fun showScaleDialog(anchor: View) {
        val choices = PictureScale.entries
        val session = MiraxApp.instance.session
        val builder = MaterialAlertDialogBuilder(activity).apply {
            setTitle(R.string.settings_scale_title)
            setSingleChoiceItems(choices.map(::scaleLabel).toTypedArray(), session.snapshot().pictureScale.ordinal) { dialog, index ->
                val scale = choices[index]
                if (scale != session.snapshot().pictureScale) {
                    activity.navigation.render(SessionHost.setPictureScale(activity, scale))
                }
                dialog.dismiss()
            }
            setNegativeButton(android.R.string.cancel, null)
        }
        style.showFrom(builder, anchor)
    }
}
