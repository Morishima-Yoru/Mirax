package me.trinitrix.mirax.ui.home

import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.Path
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.LayerDrawable
import android.graphics.drawable.ShapeDrawable
import android.graphics.drawable.StateListDrawable
import android.graphics.drawable.shapes.PathShape
import android.text.InputType
import android.text.Layout
import android.util.Log
import android.util.TypedValue
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.ViewOutlineProvider
import android.view.inputmethod.EditorInfo
import android.widget.AbsListView
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.widget.ListPopupWindow
import androidx.constraintlayout.helper.widget.Flow
import androidx.constraintlayout.widget.ConstraintLayout
import androidx.core.view.doOnPreDraw
import androidx.core.widget.doAfterTextChanged
import androidx.lifecycle.lifecycleScope
import com.google.android.material.button.MaterialButton
import com.google.android.material.checkbox.MaterialCheckBox
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.materialswitch.MaterialSwitch
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import me.trinitrix.mirax.MiraxApp
import me.trinitrix.mirax.R
import me.trinitrix.mirax.SessionHost
import me.trinitrix.mirax.SessionPreferences
import me.trinitrix.mirax.data.standby.theme.StandbyLanguage
import me.trinitrix.mirax.gesture.PictureGestureProtection
import me.trinitrix.mirax.session.BroadcastNameRules
import me.trinitrix.mirax.session.ControlPanelEntry
import me.trinitrix.mirax.session.DisplayPreferences
import me.trinitrix.mirax.session.LanguagePreference
import me.trinitrix.mirax.session.PictureScale
import me.trinitrix.mirax.session.PreferredModeCorrection
import me.trinitrix.mirax.session.SessionAction
import me.trinitrix.mirax.session.SessionSnapshot
import me.trinitrix.mirax.session.StandardModeGroups
import me.trinitrix.mirax.session.StandardModeRow
import me.trinitrix.mirax.session.StandardVideoModes
import me.trinitrix.mirax.session.VideoMode
import me.trinitrix.mirax.ui.projection.PictureActivity
import me.trinitrix.mirax.ui.standby.settings.LanguagePersistenceException
import me.trinitrix.mirax.ui.standby.settings.StandbySettingsPanelModel
import me.trinitrix.mirax.ui.standby.settings.StandbySettingsPanelView
import me.trinitrix.mirax.ui.standby.settings.StandbySettingsSubmission

/** Dashboard page identity shared by the home hosts. */
internal typealias Page = me.trinitrix.mirax.session.StandbyDestination

/** Settings pages, drawer menu renderer and shared dashboard form/widget builders. */
internal class SettingsPagesHost(private val activity: MainActivity) {
    internal fun dp(value: Int): Int = (value * activity.resources.displayMetrics.density).toInt()

    internal fun weight(value: Int): Typeface = Typeface.create(Typeface.DEFAULT, value, false)

    internal fun versionName(): String {
        return activity.packageManager.getPackageInfo(activity.packageName, 0).versionName ?: "0.1.0"
    }

    internal fun rounded(fill: Int, radiusDp: Int, stroke: Int = 0, strokeDp: Int = 1): GradientDrawable {
        return GradientDrawable().apply {
            cornerRadius = dp(radiusDp).toFloat()
            setColor(activity.getColor(fill))
            if (stroke != 0) {
                setStroke(dp(strokeDp).coerceAtLeast(1), activity.getColor(stroke))
            }
        }
    }

    internal fun clipRipple(view: View) {
        view.outlineProvider = ViewOutlineProvider.BACKGROUND
        view.clipToOutline = true
        val typed = TypedValue()
        if (activity.theme.resolveAttribute(android.R.attr.selectableItemBackground, typed, true)) {
            view.foreground = activity.getDrawable(typed.resourceId)
        }
    }

    internal fun fieldLine(focused: Boolean): LayerDrawable {
        val line = GradientDrawable().apply {
            setColor(activity.getColor(if (focused) R.color.mirax_accent else R.color.mirax_field_line))
        }
        return LayerDrawable(arrayOf(line)).apply {
            setLayerHeight(0, dp(if (focused) 2 else 1).coerceAtLeast(1))
            setLayerGravity(0, Gravity.BOTTOM)
        }
    }
    internal fun contentColumn(root: View): LinearLayout {
        var current: View = if (root is ScrollView) root.getChildAt(0) else root
        if (current is FrameLayout && current.childCount > 0) {
            current = current.getChildAt(0)
        }
        return current as LinearLayout
    }

    internal fun enclosingScroll(view: View): ScrollView? {
        var cursor: View? = view
        while (cursor != null) {
            if (cursor is ScrollView) {
                return cursor
            }
            cursor = cursor.parent as? View
        }
        return null
    }

    internal fun updateSwitch(root: View, tag: String, checked: Boolean) {
        val column = if (root is LinearLayout && root.findViewWithTag<View>(tag) != null) {
            root
        } else {
            contentColumn(root)
        }
        val switch = column.findViewWithTag<MaterialSwitch>(tag) ?: return
        if (switch.isChecked != checked) {
            switch.isChecked = checked
        }
    }

    internal fun scroll(content: LinearLayout, centerContent: Boolean = false): ScrollView {
        val host = FrameLayout(activity)
        host.addView(
            content,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
            ).apply {
                // Other pages keep left alignment; About centers its capped column.
                if (centerContent) gravity = Gravity.CENTER_HORIZONTAL
            },
        )
        val maxWidth = dp(480)
        host.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
            val available = host.width
            if (available <= 0) {
                return@addOnLayoutChangeListener
            }
            val target = minOf(available, maxWidth)
            val params = content.layoutParams
            if (params.width != target) {
                params.width = target
                content.layoutParams = params
            }
        }
        return ScrollView(activity).apply {
            isFillViewport = true
            addView(
                host,
                ViewGroup.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ),
            )
        }
    }

    internal fun column(): LinearLayout {
        return LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(28), 0, dp(28), dp(56))
        }
    }

    internal fun phaseTitle(text: String): TextView {
        return TextView(activity).apply {
            this.text = text
            textSize = 40f
            typeface = weight(560)
            letterSpacing = -0.03f
            setTextColor(activity.getColor(R.color.mirax_on_surface))
            setLineSpacing(0f, 1.15f)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply {
                topMargin = dp(20)
                bottomMargin = dp(12)
            }
        }
    }

    internal fun pageTitle(text: String): TextView {
        return TextView(activity).apply {
            this.text = text
            textSize = 26f
            typeface = weight(650)
            letterSpacing = -0.02f
            setTextColor(activity.getColor(R.color.mirax_on_surface))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply {
                topMargin = dp(4)
                bottomMargin = dp(28)
            }
        }
    }

    internal fun hint(text: String): TextView {
        return TextView(activity).apply {
            this.text = text
            textSize = 16f
            setTextColor(activity.getColor(R.color.mirax_hint))
            setLineSpacing(0f, 1.45f)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            )
        }
    }

    internal fun section(text: String): TextView {
        return TextView(activity).apply {
            this.text = text
            textSize = 13f
            typeface = weight(700)
            letterSpacing = 0.04f
            setTextColor(activity.getColor(R.color.mirax_muted))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply {
                topMargin = dp(40)
                bottomMargin = dp(14)
            }
        }
    }

    /** @return A noninteractive drawer section heading. */
    private fun drawerLabel(): TextView = TextView(activity).apply {
        isAccessibilityHeading = true
        typeface = weight(700)
        layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
    }

    internal fun frameLabel(text: String, topDp: Int = 0): TextView {
        return TextView(activity).apply {
            this.text = text
            textSize = 13f
            typeface = weight(700)
            letterSpacing = 0.04f
            setTextColor(activity.getColor(R.color.mirax_muted))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply {
                topMargin = dp(topDp)
                bottomMargin = dp(14)
            }
        }
    }
    internal fun kicker(text: String, topDp: Int = 36): TextView {
        return TextView(activity).apply {
            this.text = text
            textSize = 13f
            setTextColor(activity.getColor(R.color.mirax_muted))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(topDp) }
        }
    }

    internal fun valueText(text: String): TextView {
        return TextView(activity).apply {
            this.text = text
            textSize = 22f
            setTextColor(activity.getColor(R.color.mirax_on_surface))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(6) }
        }
    }

    internal fun logText(text: String): TextView {
        return TextView(activity).apply {
            this.text = text
            typeface = android.graphics.Typeface.MONOSPACE
            textSize = 12f
            setTextColor(activity.getColor(R.color.mirax_log))
            setLineSpacing(0f, 1.5f)
            setTextIsSelectable(true)
        }
    }

    internal fun jump(label: String, detail: String, topDp: Int = 12, onClick: () -> Unit): LinearLayout {
        return LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(72)
            setPadding(dp(18), dp(16), dp(18), dp(16))
            background = rounded(R.color.mirax_chip, 16)
            isClickable = true
            isFocusable = true
            contentDescription = if (detail.isEmpty()) label else "$label, $detail"
            setOnClickListener { onClick() }
            clipRipple(this)
            addView(TextView(context).apply {
                text = label
                textSize = 17f
                typeface = weight(650)
                setTextColor(activity.getColor(R.color.mirax_on_surface))
                maxLines = 2
            }, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            if (detail.isNotEmpty()) {
                addView(TextView(context).apply {
                    text = detail
                    textSize = 14f
                    setTextColor(activity.getColor(R.color.mirax_hint))
                    gravity = Gravity.END
                    maxLines = 2
                }, LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ).apply { marginStart = dp(16) })
            }
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(topDp) }
        }
    }

    internal fun broadcastButton(
        label: String,
        enabled: Boolean,
        advertising: Boolean,
        onClick: () -> Unit,
    ): MaterialButton {
        return MaterialButton(activity).apply {
            text = label
            textSize = 16f
            typeface = weight(700)
            isAllCaps = false
            cornerRadius = dp(14)
            insetTop = 0
            insetBottom = 0
            minHeight = dp(56)
            minimumHeight = dp(56)
            stateListAnimator = null
            elevation = 0f
            isEnabled = enabled
            styleBroadcast(this, advertising)
            setOnClickListener { onClick() }
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                dp(56),
            ).apply { topMargin = dp(32) }
        }
    }

    internal fun styleBroadcast(button: MaterialButton, advertising: Boolean) {
        val fill = activity.getColor(if (advertising) R.color.mirax_stop else R.color.mirax_accent)
        val ink = activity.getColor(if (advertising) R.color.mirax_on_surface else R.color.mirax_on_accent)
        button.backgroundTintList = ColorStateList.valueOf(fill)
        button.setTextColor(ink)
    }

    internal fun linkButton(label: String, onClick: () -> Unit): TextView {
        return TextView(activity).apply {
            text = label
            textSize = 16f
            typeface = weight(700)
            setTextColor(activity.getColor(R.color.mirax_link))
            minHeight = dp(48)
            gravity = Gravity.CENTER_VERTICAL
            isClickable = true
            isFocusable = true
            setOnClickListener { onClick() }
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(16) }
        }
    }

    internal fun switchRow(label: String, checked: Boolean, onChange: (Boolean) -> Unit): MaterialSwitch {
        return MaterialSwitch(activity).apply {
            text = label
            isChecked = checked
            textSize = 17f
            minHeight = dp(72)
            setTextColor(activity.getColor(R.color.mirax_on_surface))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            )
            setOnCheckedChangeListener { _, isChecked ->
                if (activity.navigation.updatingControls) {
                    return@setOnCheckedChangeListener
                }
                onChange(isChecked)
            }
        }
    }

    internal fun choiceStack(tag: String): LinearLayout {
        return LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            this.tag = tag
        }
    }

    internal fun numberField(label: String): android.widget.EditText {
        return android.widget.EditText(activity).apply {
            contentDescription = label
            inputType = android.text.InputType.TYPE_CLASS_NUMBER
            textSize = 18f
            setTextColor(activity.getColor(R.color.mirax_on_surface))
            setHintTextColor(activity.getColor(R.color.mirax_muted))
            setPadding(dp(12), dp(14), dp(12), dp(14))
            background = rounded(R.color.mirax_chip, 12, R.color.mirax_stroke, 1)
            setOnFocusChangeListener { field, hasFocus ->
                field.background = rounded(
                    R.color.mirax_chip,
                    12,
                    if (hasFocus) R.color.mirax_accent else R.color.mirax_stroke,
                    if (hasFocus) 2 else 1,
                )
            }
        }
    }

    internal fun labeledField(label: String, field: android.widget.EditText): LinearLayout {
        return LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            addView(TextView(context).apply {
                text = label
                textSize = 13f
                typeface = weight(700)
                setTextColor(activity.getColor(R.color.mirax_muted))
            })
            addView(field, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(6) })
        }
    }

    internal fun weightedField(endGap: Boolean): LinearLayout.LayoutParams {
        return LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
            if (endGap) {
                marginEnd = dp(10)
            }
        }
    }

    internal fun handshakeScroller(): ScrollView {
        val log = logText("")
        log.tag = "log"
        val frame = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            background = rounded(R.color.mirax_frame, 16, R.color.mirax_stroke, 1)
            setPadding(dp(16), dp(18), dp(16), dp(16))
            addView(frameLabel(activity.getString(R.string.handshake_label)))
            addView(log)
        }
        return ScrollView(activity).apply {
            tag = "handshake"
            isFillViewport = true
            isNestedScrollingEnabled = true
            visibility = View.GONE
            addView(
                frame,
                ViewGroup.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ),
            )
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                dp(160),
            ).apply { topMargin = dp(28) }
        }
    }

    internal fun fitHandshake(logScroll: ScrollView) {
        val outer = enclosingScroll(logScroll) ?: return
        val outerAt = IntArray(2)
        val logAt = IntArray(2)
        outer.getLocationOnScreen(outerAt)
        logScroll.getLocationOnScreen(logAt)
        val columnPad = (logScroll.parent as? View)?.paddingBottom ?: 0
        val available = outer.height - (logAt[1] - outerAt[1]) - columnPad
        val target = available.coerceAtLeast(dp(96))
        val params = logScroll.layoutParams ?: return
        if (params.height != target) {
            params.height = target
            logScroll.layoutParams = params
        }
    }

    internal fun framed(): LinearLayout {
        return LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            background = rounded(R.color.mirax_frame, 16, R.color.mirax_stroke, 1)
            setPadding(dp(16), dp(18), dp(16), dp(16))
        }
    }

    internal fun customSummary(snapshot: SessionSnapshot): String {
        val modes = snapshot.customModes
        if (modes.isEmpty()) {
            return activity.getString(R.string.custom_empty)
        }
        if (modes.size == 1) {
            return modes[0].format()
        }
        return activity.getString(R.string.custom_summary_many, modes.size, modes[0].format())
    }

    internal fun modesSummary(snapshot: SessionSnapshot): String {
        val checked = snapshot.standardModes.count { it.checked } + snapshot.microsoftModes.count { it.checked }
        return activity.getString(R.string.modes_checked_count, checked)
    }

    internal fun historyCount(snapshot: SessionSnapshot): String {
        val count = snapshot.connectionRuns.size
        return activity.resources.getQuantityString(R.plurals.history_count, count, count)
    }

    internal fun languageLabel(preference: LanguagePreference): String {
        return when (preference) {
            LanguagePreference.FOLLOW_SYSTEM -> activity.getString(R.string.language_follow_system)
            LanguagePreference.TRADITIONAL_CHINESE -> activity.getString(R.string.language_traditional_chinese)
            LanguagePreference.ENGLISH -> activity.getString(R.string.language_english)
        }
    }

    internal fun scaleLabel(scale: PictureScale): String {
        return when (scale) {
            PictureScale.PROPORTIONAL -> activity.getString(R.string.scale_proportional)
            PictureScale.CENTER_CROP -> activity.getString(R.string.scale_center_crop)
            PictureScale.MATCH_EDGES -> activity.getString(R.string.scale_match_edges)
            PictureScale.ACTUAL -> activity.getString(R.string.scale_actual)
        }
    }

    internal fun ballOn(snapshot: SessionSnapshot): Boolean {
        return snapshot.floatingBallEnabled && !snapshot.showOverlayPermissionReminder
    }

    internal fun persist(session: me.trinitrix.mirax.session.MiraxSession) {
        me.trinitrix.mirax.SessionPreferences.saveResolutionSettings(activity, session.exportSettings())
    }

    /**
     * @param snapshot Initial broadcast name and idle timeout.
     * @return The broadcast page with inline name validation.
     */
    internal fun buildBroadcast(snapshot: SessionSnapshot): LinearLayout = column().apply {
        addView(pageTitle(activity.getString(R.string.nav_broadcast)).apply { isAccessibilityHeading = true })
        val label = activity.getString(R.string.section_broadcast_name)
        val feedback = validationLabel()
        addView(frameLabel(label).apply { importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO })
        addView(EditText(activity).apply {
            tag = "name"
            contentDescription = label
            setTextColor(activity.getColor(R.color.mirax_on_surface))
            setHintTextColor(activity.getColor(R.color.mirax_muted))
            textSize = 20f
            background = fieldLine(false)
            setPadding(0, dp(16), 0, dp(16))
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            imeOptions = EditorInfo.IME_ACTION_DONE
            bindBroadcastName(this, snapshot)
            doAfterTextChanged { value ->
                val raw = value?.toString().orEmpty()
                val cleaned = BroadcastNameRules.sanitize(raw)
                if (cleaned != raw) {
                    val caret = selectionStart.takeIf { it >= 0 } ?: raw.length
                    val offset = BroadcastNameRules.sanitize(raw.take(caret)).length
                    setText(cleaned)
                    setSelection(offset.coerceAtMost(cleaned.length))
                    if (hasFocus()) {
                        feedback.showValidation(activity.getString(R.string.broadcast_name_cleaned), invalid = true)
                    }
                } else if (hasFocus()) {
                    feedback.showValidation(null)
                }
            }
            setOnFocusChangeListener { _, hasFocus ->
                background = fieldLine(hasFocus)
                if (!hasFocus) {
                    feedback.showValidation(null)
                    if (!activity.navigation.suppressBroadcastNameCommit) {
                        activity.navigation.render(persistBroadcastName(this))
                    }
                }
            }
            setOnEditorActionListener { view, actionId, _ ->
                if (actionId != EditorInfo.IME_ACTION_DONE) return@setOnEditorActionListener false
                if (activity.currentFocus === view && activity.navigation.finishEditingBeforeNavigation()) {
                    activity.navigation.render(MiraxApp.instance.session.snapshot())
                }
                true
            }
        })
        addView(feedback)
        addView(frameLabel(activity.getString(R.string.broadcast_auto_stop), topDp = 28))
        addSettingsRow(autoStopRow(snapshot.broadcastAutoStopMinutes))
    }

    /**
     * Refreshes committed values without overwriting a name draft or interrupting the stepper.
     *
     * @param root Existing broadcast page.
     * @param snapshot Latest broadcast settings.
     */
    internal fun updateBroadcast(root: View, snapshot: SessionSnapshot) {
        val column = contentColumn(root)
        column.findViewWithTag<EditText>("name")?.takeUnless { it.hasFocus() }?.let { bindBroadcastName(it, snapshot) }
        column.findViewWithTag<TextView>("auto-stop")?.let { bindAutoStopValue(it, snapshot.broadcastAutoStopMinutes) }
    }

    /**
     * Shows an inherited name as a hint, not as a stored override.
     *
     * @param field Name editor with no pending draft to preserve.
     * @param snapshot Current name and inheritance state.
     */
    private fun bindBroadcastName(field: EditText, snapshot: SessionSnapshot) {
        val inherited = snapshot.displayNameFollowsDevice
        val hint = if (inherited) snapshot.displayNameFieldHint else activity.getString(R.string.section_broadcast_name)
        if (field.hint != hint) field.hint = hint
        val name = if (inherited) "" else snapshot.displayNameOverride.orEmpty()
        if (field.text?.toString() != name) field.setText(name)
    }

    /**
     * @param snapshot Initial language preference shown in the summary.
     * @return The application page with appearance and language links.
     */
    internal fun buildApp(snapshot: SessionSnapshot): LinearLayout = column().apply {
        addView(pageTitle(activity.getString(R.string.nav_app)).apply { isAccessibilityHeading = true })
        addSettingsRow(SettingLink(R.string.nav_appearance, "link-APPEARANCE", "") {
            activity.navigation.openPage(Page.APPEARANCE)
        })
        addSettingsRow(SettingLink(R.string.settings_language_title, "link-LANGUAGE", languageLabel(snapshot.languagePreference)) {
            activity.navigation.openPage(Page.LANGUAGE)
        })
    }

    /**
     * Refreshes the language summary without replacing the link.
     *
     * @param root Existing application page.
     * @param snapshot Latest language preference.
     */
    internal fun updateApp(root: View, snapshot: SessionSnapshot) {
        contentColumn(root).findViewWithTag<SettingLink>("link-LANGUAGE")?.updateDetail(languageLabel(snapshot.languagePreference))
    }

    /** @return Appearance controls backed by the existing media and theme owners. */
    internal fun buildAppearance(): LinearLayout = column().apply {
        addView(pageTitle(activity.getString(R.string.nav_appearance)).apply { isAccessibilityHeading = true })
        val editable = activity.activityStarted && activity.standby.mediaLease != null &&
            !activity.standby.mediaStaging && activity.standby.mediaEdit == null
        addSettingsRow(SettingLink(R.string.standby_media_import_title, "standby-media-import", "") {
            activity.standby.launchMediaPicker()
        }.apply { isEnabled = editable })
        addView(hint(activity.getString(R.string.standby_media_importing)).apply {
            tag = "standby-media-importing"
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
            visibility = if (activity.standby.mediaStaging) View.VISIBLE else View.GONE
        })
        addSettingsRow(SettingLink(R.string.standby_media_restore_title, "standby-media-restore", "", chevronRotation = null) {
            activity.standby.mediaLease?.let { MiraxApp.instance.standbyMediaOwner.clearCustomBackground(it) }
        }.apply { isEnabled = editable && MiraxApp.instance.standbyMediaOwner.hasCommittedCustomBackground })
        addView(StandbySettingsPanelView(activity).apply {
            tag = "standby-theme-settings"
            visibility = View.GONE
            showThemesOnly()
            onError = {
                Toast.makeText(activity, R.string.standby_settings_theme_save_failed, Toast.LENGTH_LONG).show()
            }
            addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
                override fun onViewAttachedToWindow(view: View) {
                    activity.standby.bindThemePanel(this@apply)
                }

                override fun onViewDetachedFromWindow(view: View) {
                    if (activity.standby.boundThemePanel === this@apply) activity.standby.boundThemePanel = null
                }
            })
        }, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
            topMargin = dp(16)
        })
    }

    private fun onFloatingBall(enabled: Boolean) {
        if (!enabled) {
            val session = MiraxApp.instance.session
            session.handle(SessionAction.SetFloatingBallEnabled(false))
            SessionPreferences.saveFloatingBallEnabled(activity, false)
            activity.navigation.render(session.snapshot())
            return
        }
        val session = MiraxApp.instance.session
        if (!session.snapshot().showOverlayPermissionReminder) {
            session.handle(SessionAction.SetFloatingBallEnabled(true))
            SessionPreferences.saveFloatingBallEnabled(activity, true)
            activity.navigation.render(session.snapshot())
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
     * Persist the broadcast name and push it to the WFD owner when advertising.
     *
     * Must go through [SessionHost.commit] so [WfdOwnerBridge.sync] re-applies
     * [SessionSnapshot.wfdAdvertise] (including a
     * rename while already broadcasting). Updating the session alone leaves
     * the beacon on the old Wi-Fi Direct name until a later commit.
     */
    internal fun persistBroadcastName(field: EditText): SessionSnapshot {
        val session = MiraxApp.instance.session
        session.handle(SessionAction.SetDisplayNameOverride(field.text?.toString().orEmpty()))
        SessionPreferences.saveDisplayNameOverride(
            activity,
            session.snapshot().displayNameOverride,
        )
        return SessionHost.commit(activity)
    }

    internal var languageChoiceGroup: LinearLayout? = null
    internal var languageReady = false
    private var languageInputEnabled = true
    private var languageBindingRevision = 0L
    private var languageRestoreJob: Job? = null
    private val languageSubmission = StandbySettingsSubmission(
        dispatcher = Dispatchers.Main,
        render = ::renderLanguageChoice,
        setInputEnabled = ::setLanguageInputEnabled,
        logFailure = { Log.e("MainActivity", "Cannot persist language preference", it) },
    )

    internal fun bindLanguagePreference() {
        languageReady = false
        val revision = ++languageBindingRevision
        languageSubmission.bind(
            scope = activity.lifecycleScope,
            onStateChanged = { model ->
                val session = MiraxApp.instance.session
                session.handle(SessionAction.SetLanguagePreference(model.language.toSessionPreference()))
                val current = session.snapshot()
                if (activity.appliedAppLanguage == current.appLanguage) activity.navigation.render(current)
            },
            onLocaleChange = {
                activity.applyResolvedLanguage(MiraxApp.instance.session.snapshot().appLanguage)
            },
            onError = { failure ->
                if (failure !is LanguagePersistenceException || failure.uncertain) {
                    languageReady = false
                    renderLanguageChoice(languageSubmission.confirmed)
                }
                Toast.makeText(activity, R.string.standby_settings_language_failed, Toast.LENGTH_SHORT).show()
            },
        )
        languageRestoreJob = activity.lifecycleScope.launch {
            try {
                val choice = MiraxApp.instance.standbyLanguageGateway.currentChoice()
                coroutineContext.ensureActive()
                if (revision != languageBindingRevision || !activity.activityStarted || !activity.isCurrentInstance()) return@launch
                languageReady = true
                languageSubmission.updateConfirmed(languageSubmission.confirmed.withLanguage(choice))
                val session = MiraxApp.instance.session
                val preference = choice.toSessionPreference()
                if (session.snapshot().languagePreference != preference) {
                    session.handle(SessionAction.SetLanguagePreference(preference))
                }
                val current = session.snapshot()
                if (activity.appliedAppLanguage == current.appLanguage) {
                    activity.navigation.render(current)
                } else {
                    activity.applyResolvedLanguage(current.appLanguage)
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                Log.e("MainActivity", "Cannot restore language preference", failure)
                if (revision == languageBindingRevision && activity.activityStarted && activity.isCurrentInstance()) {
                    languageReady = false
                    renderLanguageChoice(languageSubmission.confirmed)
                    Toast.makeText(activity, R.string.standby_settings_language_failed, Toast.LENGTH_SHORT).show()
                }
            }
        }
    }

    internal fun unbindLanguagePreference() {
        languageBindingRevision++
        languageRestoreJob?.cancel()
        languageRestoreJob = null
        languageSubmission.unbind()
        languageReady = false
    }

    private fun setLanguageInputEnabled(enabled: Boolean) {
        languageInputEnabled = enabled
        renderLanguageChoice(languageSubmission.confirmed)
    }

    /** @param model Confirmed language model from the persistence flow. */
    private fun renderLanguageChoice(model: StandbySettingsPanelModel) {
        val group = languageChoiceGroup ?: return
        bindLanguageRows(group, model.language.toSessionPreference())
    }

    /**
     * Rebinds native radio state without invoking the language write path.
     *
     * @param group Existing language options.
     * @param selected Confirmed language preference.
     */
    private fun bindLanguageRows(group: LinearLayout, selected: LanguagePreference) {
        for (index in 0 until group.childCount) {
            val option = group.getChildAt(index) as? RadioButton ?: continue
            option.isEnabled = languageReady && languageInputEnabled
            val checked = languageReady && option.tag == selected.name
            if (option.isChecked != checked) option.isChecked = checked
        }
    }

    private fun StandbyLanguage?.toSessionPreference(): LanguagePreference = when (this) {
        StandbyLanguage.TRADITIONAL_CHINESE -> LanguagePreference.TRADITIONAL_CHINESE
        StandbyLanguage.ENGLISH -> LanguagePreference.ENGLISH
        null -> LanguagePreference.FOLLOW_SYSTEM
    }

    /**
     * @param snapshot Initial language preference.
     * @return The language choices wired to persistence and locale handoff.
     */
    internal fun buildLanguage(snapshot: SessionSnapshot): LinearLayout = column().apply {
        addView(pageTitle(activity.getString(R.string.settings_language_title)).apply { isAccessibilityHeading = true })
        val group = RadioGroup(activity).apply {
            tag = "language"
            orientation = LinearLayout.VERTICAL
        }
        for (preference in LanguagePreference.entries) {
            group.addSettingsRow(RadioButton(activity).apply {
                tag = preference.name
                text = languageLabel(preference)
                textSize = 16f
                setTextColor(activity.getColor(R.color.mirax_on_surface))
                setSingleLine(false)
                ellipsize = null
                minHeight = dp(56)
                isFocusable = true
                background = settingsRowBackground()
                setPaddingRelative(dp(8), dp(10), dp(8), dp(10))
                layoutParams = RadioGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
                clipRipple(this)
                setOnClickListener {
                    if (activity.navigation.updatingControls || !languageReady ||
                        preference == MiraxApp.instance.session.snapshot().languagePreference
                    ) return@setOnClickListener
                    val choice = when (preference) {
                        LanguagePreference.FOLLOW_SYSTEM -> null
                        LanguagePreference.TRADITIONAL_CHINESE -> StandbyLanguage.TRADITIONAL_CHINESE
                        LanguagePreference.ENGLISH -> StandbyLanguage.ENGLISH
                    }
                    languageSubmission.submit(
                        languageSubmission.confirmed.withLanguage(choice),
                        changesLocale = true,
                    ) {
                        MiraxApp.instance.standbyLanguageGateway.selectLanguage(choice)
                    }
                }
            })
        }
        languageChoiceGroup = group
        bindLanguageRows(group, snapshot.languagePreference)
        addView(group)
    }

    /**
     * Rebinds the confirmed selection without replacing the focused choice.
     *
     * @param root Existing language page.
     * @param snapshot Latest language preference.
     */
    internal fun updateLanguage(root: View, snapshot: SessionSnapshot) {
        contentColumn(root).findViewWithTag<LinearLayout>("language")?.let { bindLanguageRows(it, snapshot.languagePreference) }
    }

    /**
     * @param snapshot Initial picture settings and mode selections.
     * @return The resolution and bitrate group followed by display and touch controls.
     */
    internal fun buildPicture(snapshot: SessionSnapshot): LinearLayout = column().apply {
        addView(pageTitle(activity.getString(R.string.nav_picture)).apply { isAccessibilityHeading = true })
        addView(frameLabel(activity.getString(R.string.picture_resolution_bitrate)).apply {
            isAccessibilityHeading = true
        })
        addSettingsRow(SettingLink(R.string.standard_modes_label, "link-MODES", modesSummary(snapshot)) {
            activity.navigation.openPage(Page.MODES)
        })
        addSettingsRow(SettingLink(R.string.custom_resolution, "link-CUSTOM", customSummary(snapshot)) {
            activity.navigation.openPage(Page.CUSTOM)
        })
        addSettingsRow(maxBitrateRow(snapshot.maxVideoBitrateBps))
        addView(frameLabel(activity.getString(R.string.picture_display_touch), topDp = 28).apply {
            isAccessibilityHeading = true
        })
        addSettingsRow(SettingLink(R.string.settings_scale_title, "link-scale", scaleLabel(snapshot.pictureScale), onClick = ::showScaleDialog))
        addSettingsRow(settingsSwitch(R.string.section_touch, "touch", snapshot.touchEnabled) {
            SessionAction.SetTouchEnabled(it)
        })
        addSettingsRow(settingsSwitch(R.string.control_panel_lock_orientation, "orientation-lock", snapshot.orientationLockEnabled) {
            SessionAction.SetOrientationLock(it)
        })
    }

    /**
     * Refreshes committed values without replacing controls or an active bitrate draft.
     *
     * @param root Existing picture page.
     * @param snapshot Latest picture settings.
     */
    internal fun updatePicture(root: View, snapshot: SessionSnapshot) {
        val column = contentColumn(root)
        column.findViewWithTag<SettingLink>("link-MODES")?.updateDetail(modesSummary(snapshot))
        column.findViewWithTag<SettingLink>("link-CUSTOM")?.updateDetail(customSummary(snapshot))
        column.findViewWithTag<SettingLink>("link-scale")?.updateDetail(scaleLabel(snapshot.pictureScale))
        updateSwitch(column, "touch", snapshot.touchEnabled)
        updateSwitch(column, "orientation-lock", snapshot.orientationLockEnabled)
        val field = column.findViewWithTag<EditText>("max-bitrate") ?: return
        val value = StandardVideoModes.maxBitrateKbps(snapshot.maxVideoBitrateBps).toString()
        if (!field.hasFocus() && field.text?.toString() != value) field.setText(value)
    }

    /**
     * A continuous link that stacks its labels at narrow widths.
     *
     * @param titleRes Localized row title.
     * @param focusTag Stable tag for restoring focus.
     * @param initialDetail Initial summary, or empty if absent.
     * @param chevronRotation Indicator rotation in degrees, or null to omit it.
     * @param onClick Action receiving the clicked row as its anchor.
     */
    private inner class SettingLink(
        titleRes: Int,
        focusTag: String,
        initialDetail: String,
        chevronRotation: Float? = 180f,
        onClick: (View) -> Unit,
    ) : LinearLayout(activity) {
        private val title = TextView(activity).apply {
            setText(titleRes)
            textSize = 17f
            typeface = weight(650)
            setTextColor(activity.getColor(R.color.mirax_on_surface))
        }
        private val detail = TextView(activity).apply {
            textSize = 14f
            setTextColor(activity.getColor(R.color.mirax_hint))
        }

        init {
            tag = focusTag
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(72)
            background = settingsRowBackground()
            setPaddingRelative(dp(18), dp(16), dp(18), dp(16))
            isFocusable = true
            setOnClickListener { onClick(it) }
            clipRipple(this)

            val titleParams = LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f)
            val detailParams = LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply { marginStart = dp(16) }
            addView(adaptiveRow({ title.textWidth() + if (detail.visibility == View.VISIBLE) detail.textWidth() + dp(16) else 0 }) { stacked ->
                titleParams.width = if (stacked) LayoutParams.MATCH_PARENT else 0
                titleParams.weight = if (stacked) 0f else 1f
                detailParams.marginStart = if (stacked) 0 else dp(16)
            }.apply {
                gravity = Gravity.CENTER_VERTICAL
                importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
                addView(title, titleParams)
                addView(detail, detailParams)
            }, LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))
            if (chevronRotation != null) {
                addView(ImageView(activity).apply {
                    setImageDrawable(activity.getDrawable(R.drawable.ic_nav_back)?.mutate()?.apply {
                        isAutoMirrored = chevronRotation == 180f
                    })
                    imageTintList = ColorStateList.valueOf(activity.getColor(R.color.mirax_hint))
                    rotation = chevronRotation
                    importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
                }, LayoutParams(dp(24), dp(24)).apply { marginStart = dp(8) })
            }
            updateDetail(initialDetail)
        }

        /** @return Button semantics for this composite row. */
        override fun getAccessibilityClassName(): CharSequence = Button::class.java.name

        /** @param enabled Whether the row is interactive; disabled rows are dimmed. */
        override fun setEnabled(enabled: Boolean) {
            super.setEnabled(enabled)
            alpha = if (enabled) 1f else 0.55f
        }

        /** @param value New visible and spoken summary, or empty to hide it. */
        fun updateDetail(value: String) {
            val description = if (value.isEmpty()) title.text else "${title.text}, $value"
            if (contentDescription == description && detail.text == value) return
            detail.text = value
            detail.visibility = if (value.isEmpty()) View.GONE else View.VISIBLE
            contentDescription = description
            requestLayout()
        }
    }

    /** @param row Settings control to append before its decorative divider. */
    private fun LinearLayout.addSettingsRow(row: View) {
        addView(row)
        addView(settingsDivider())
    }

    /**
     * @param titleRes Localized switch label.
     * @param focusTag Stable tag for restoring focus.
     * @param checked Initial committed value.
     * @param action Translates a user toggle into its session action.
     * @return A styled settings switch that persists user changes.
     */
    private fun settingsSwitch(
        titleRes: Int,
        focusTag: String,
        checked: Boolean,
        action: (Boolean) -> SessionAction,
    ): MaterialSwitch = switchRow(activity.getString(titleRes), checked) { applyResolutionSetting(action(it)) }
        .styleSettingsSwitch(focusTag)

    /**
     * @param focusTag Stable tag for restoring focus.
     * @return The same switch styled to wrap its label without truncation.
     */
    private fun MaterialSwitch.styleSettingsSwitch(focusTag: String): MaterialSwitch = apply {
        tag = focusTag
        setSingleLine(false)
        ellipsize = null
        gravity = Gravity.START or Gravity.CENTER_VERTICAL
        switchPadding = dp(12)
        background = settingsRowBackground()
        setPaddingRelative(dp(18), dp(12), dp(18), dp(12))
        clipRipple(this)
    }

    /** @param action Settings action to apply, persist and render in that order. */
    private fun applyResolutionSetting(action: SessionAction) {
        val session = MiraxApp.instance.session
        session.handle(action)
        persist(session)
        activity.navigation.render(session.snapshot())
    }

    /**
     * @param inlineWidth Required horizontal width in pixels at the current text size.
     * @param onStack Updates the existing children's layout parameters on orientation changes.
     * @return A row that stacks without replacing children or losing their edit state.
     */
    private fun adaptiveRow(inlineWidth: () -> Int, onStack: (Boolean) -> Unit): LinearLayout =
        object : LinearLayout(activity) {
            /**
             * @param widthMeasureSpec Parent width constraint used to choose orientation.
             * @param heightMeasureSpec Parent height constraint passed through unchanged.
             */
            override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
                val available = MeasureSpec.getSize(widthMeasureSpec) - paddingLeft - paddingRight
                val stacked = MeasureSpec.getMode(widthMeasureSpec) != MeasureSpec.UNSPECIFIED && available < inlineWidth()
                val target = if (stacked) VERTICAL else HORIZONTAL
                if (orientation != target) {
                    orientation = target
                    onStack(stacked)
                }
                super.onMeasure(widthMeasureSpec, heightMeasureSpec)
            }
        }

    /**
     * @param value Text to measure, defaulting to the current label.
     * @return Unwrapped text width in pixels, excluding padding.
     */
    private fun TextView.textWidth(value: CharSequence = text): Int = kotlin.math.ceil(Layout.getDesiredWidth(value, paint)).toInt()

    /**
     * @param bps Initial bitrate limit in bits per second.
     * @return The bitrate editor, unit, and inline validation label.
     */
    private fun maxBitrateRow(bps: Long): LinearLayout {
        val feedback = validationLabel().apply { tag = "max-bitrate-feedback" }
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
            doAfterTextChanged { feedback.showValidation(null) }
            setOnFocusChangeListener { _, hasFocus ->
                background = fieldLine(hasFocus)
                if (!hasFocus && !activity.navigation.suppressMaxBitrateCommit) {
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
            addView(TextView(context).apply {
                text = label
                textSize = 17f
                setTextColor(activity.getColor(R.color.mirax_on_surface))
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            })
            addView(adaptiveRow({ field.textWidth("00000") + unit.textWidth() + dp(12) }) { stacked ->
                fieldParams.width = if (stacked) LinearLayout.LayoutParams.MATCH_PARENT else 0
                fieldParams.weight = if (stacked) 0f else 1f
                unitParams.marginStart = if (stacked) 0 else dp(12)
            }.apply {
                gravity = Gravity.CENTER_VERTICAL
                addView(field, fieldParams)
                addView(unit, unitParams)
            })
            addView(feedback)
        }
    }

    /** @return A hidden inline label that announces validation changes. */
    private fun validationLabel(): TextView = hint("").apply {
        visibility = View.GONE
        accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        (layoutParams as LinearLayout.LayoutParams).topMargin = dp(6)
    }

    /**
     * @param message Feedback to show, or null to clear it without leaving a gap.
     * @param invalid Whether to use the error color instead of the adjustment color.
     */
    private fun TextView.showValidation(message: String?, invalid: Boolean = false) {
        setTextColor(activity.getColor(if (invalid) R.color.mirax_bad else R.color.mirax_hint))
        visibility = if (message == null) View.GONE else View.VISIBLE
        text = message.orEmpty()
    }

    /**
     * Commits a valid bitrate or restores the previous value with validation feedback.
     *
     * @param field Bitrate editor holding the draft in kbps.
     * @return The committed snapshot, or the unchanged snapshot on invalid input.
     */
    internal fun persistMaxBitrate(field: EditText): SessionSnapshot {
        val kbps = field.text?.toString()?.trim()?.toIntOrNull()
        val session = MiraxApp.instance.session
        if (kbps != null) session.handle(SessionAction.SetMaxVideoBitrateBps(StandardVideoModes.maxBitrateBpsFromKbps(kbps)))
        val snapshot = session.snapshot()
        val applied = StandardVideoModes.maxBitrateKbps(snapshot.maxVideoBitrateBps)
        val shown = applied.toString()
        if (field.text?.toString() != shown) {
            field.setText(shown)
            field.setSelection(shown.length)
        }
        field.rootView.findViewWithTag<TextView>("max-bitrate-feedback")?.showValidation(
            when {
                kbps == null -> activity.getString(R.string.max_video_bitrate_invalid)
                kbps != applied -> activity.getString(R.string.max_video_bitrate_adjusted, applied)
                else -> null
            },
            invalid = kbps == null,
        )
        return if (kbps == null) snapshot else SessionHost.commit(activity)
    }

    /** @param anchor Scale row to refocus after applying or cancelling the choice. */
    private fun showScaleDialog(anchor: View) {
        val choices = PictureScale.entries
        val session = MiraxApp.instance.session
        MaterialAlertDialogBuilder(activity).apply {
            setTitle(R.string.settings_scale_title)
            setSingleChoiceItems(choices.map(::scaleLabel).toTypedArray(), session.snapshot().pictureScale.ordinal) { dialog, index ->
                val scale = choices[index]
                if (scale != session.snapshot().pictureScale) {
                    activity.navigation.render(SessionHost.setPictureScale(activity, scale))
                }
                dialog.dismiss()
            }
            setNegativeButton(android.R.string.cancel, null)
        }.showFrom(anchor)
    }

    /**
     * @param title Localized heading used to name the help control and dialog.
     * @param message Dialog body.
     * @param focusTag Stable tag for restoring focus after dismissal.
     * @return A help button that opens a dialog without shifting the page layout.
     */
    internal fun settingsInfoButton(title: String, message: String, focusTag: String): Button = Button(activity).apply {
        tag = focusTag
        text = "ⓘ"
        setTextSize(TypedValue.COMPLEX_UNIT_DIP, 20f)
        setTextColor(activity.getColor(R.color.mirax_link))
        contentDescription = activity.getString(R.string.settings_info, title)
        gravity = Gravity.CENTER
        minWidth = dp(48)
        minHeight = dp(48)
        stateListAnimator = null
        background = settingsRowBackground()
        setPadding(0, 0, 0, 0)
        clipRipple(this)
        setOnClickListener { anchor ->
            MaterialAlertDialogBuilder(activity).apply {
                setTitle(title)
                setMessage(message)
                setPositiveButton(R.string.sidebar_close, null)
            }.showFrom(anchor)
        }
    }

    /**
     * Finishes inline editing before showing the dialog and restores focus on dismissal.
     *
     * @param anchor Control that opened the dialog.
     */
    private fun MaterialAlertDialogBuilder.showFrom(anchor: View) {
        val scrollY = enclosingScroll(anchor)?.scrollY ?: 0
        if (activity.currentFocus is EditText) {
            if (!activity.navigation.finishEditingBeforeNavigation()) return
            activity.navigation.render(MiraxApp.instance.session.snapshot())
        }
        create().apply {
            setOnKeyListener { dialog, key, event ->
                if (key != KeyEvent.KEYCODE_ESCAPE) return@setOnKeyListener false
                if (event.action == KeyEvent.ACTION_UP) dialog.cancel()
                true
            }
            setOnDismissListener { restoreSettingFocus(anchor, scrollY) }
            show()
        }
    }

    /**
     * Restores the control after layout, even if a pane rebuild replaced its view.
     *
     * @param anchor Original control whose stable tag identifies its replacement.
     * @param scrollY Pane scroll position before opening the overlay, in pixels.
     */
    private fun restoreSettingFocus(anchor: View, scrollY: Int) {
        val target = anchor.takeIf { it.isAttachedToWindow }
            ?: (anchor.tag as? String)?.let { activity.binding.root.findViewWithTag<View>(it) }
        target?.doOnPreDraw { view ->
            if (!view.isShown || activity.navigation.drawerOpen || activity.standby.mediaEditor != null) return@doOnPreDraw
            view.isFocusableInTouchMode = true
            view.requestFocus()
            enclosingScroll(view)?.scrollTo(0, scrollY)
        }
    }

    private var customDragFrom: Int? = null
    internal var modesRatio: String = "16:9"
    internal var modesSize: Pair<Int, Int>? = null

    /**
     * @param snapshot Initial custom modes and current-screen preference.
     * @return The custom resolution form and editable offer order.
     */
    internal fun buildCustom(snapshot: SessionSnapshot): LinearLayout = column().apply {
        addView(customHeading())
        addSettingsRow(settingsSwitch(R.string.auto_wm_size, "auto-wm", snapshot.autoAddWmSizeOnConnect) {
            SessionAction.SetAutoAddWmSizeOnConnect(it)
        })
        val feedback = validationLabel()
        val labels = listOf(R.string.custom_width, R.string.custom_height, R.string.custom_refresh).map(activity::getString)
        val inputs = listOf("w", "h", "hz").zip(labels).map { (focusTag, label) ->
            numberField(label).apply {
                tag = focusTag
                doAfterTextChanged { feedback.showValidation(null) }
            }
        }
        addView(customFields(labels, inputs), LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT,
        ).apply { topMargin = dp(16) })
        addView(feedback)
        addView(linkButton(activity.getString(R.string.custom_add)) { addCustomFrom(inputs, feedback) }.apply {
            tag = "custom-add"
            minWidth = dp(48)
            setPaddingRelative(dp(12), 0, dp(12), 0)
            background = settingsRowBackground()
            clipRipple(this)
            (layoutParams as LinearLayout.LayoutParams).gravity = Gravity.END
        })
        addView(section(activity.getString(R.string.custom_order)).apply {
            tag = "custom-order"
            isAccessibilityHeading = true
        })
        addView(choiceStack("custom-list"))
        addView(hint(activity.getString(R.string.custom_list_empty)).apply { tag = "custom-empty-label" })
        updateCustomList(this, snapshot)
    }

    /** @return The custom resolution heading with its adjacent help button. */
    private fun customHeading(): View = labelWithInfo(
        pageTitle(activity.getString(R.string.custom_resolution)).apply { isAccessibilityHeading = true },
        R.string.custom_help,
        "custom-help",
    ).apply {
        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            .apply { bottomMargin = dp(12) }
    }

    /**
     * @param label Setting label allowed to wrap before the help button shrinks.
     * @param messageRes Localized help body.
     * @param focusTag Stable tag for the help button.
     * @return A title and help button that stay adjacent without truncating the title.
     */
    private fun labelWithInfo(label: TextView, messageRes: Int, focusTag: String): ConstraintLayout {
        label.id = View.generateViewId()
        val info = settingsInfoButton(label.text.toString(), activity.getString(messageRes), focusTag).apply {
            id = View.generateViewId()
        }
        return ConstraintLayout(activity).apply {
            addView(label, ConstraintLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                startToStart = ConstraintLayout.LayoutParams.PARENT_ID
                endToStart = info.id
                topToTop = ConstraintLayout.LayoutParams.PARENT_ID
                bottomToBottom = ConstraintLayout.LayoutParams.PARENT_ID
                constrainedWidth = true
                horizontalChainStyle = ConstraintLayout.LayoutParams.CHAIN_PACKED
                horizontalBias = 0f
            })
            addView(info, ConstraintLayout.LayoutParams(dp(48), dp(48)).apply {
                startToEnd = label.id
                endToEnd = ConstraintLayout.LayoutParams.PARENT_ID
                topToTop = ConstraintLayout.LayoutParams.PARENT_ID
                bottomToBottom = ConstraintLayout.LayoutParams.PARENT_ID
            })
        }
    }

    /**
     * @param labels Localized labels in width, height, refresh order.
     * @param inputs Corresponding numeric editors.
     * @return Equal-width columns that stack before labels or digits lose space.
     */
    private fun customFields(labels: List<String>, inputs: List<EditText>): LinearLayout {
        val fields = labels.zip(inputs).map { (label, input) -> labeledField(label, input) }
        val minWidth = fields.zip(inputs).maxOf { (field, input) ->
            val label = field.getChildAt(0) as TextView
            maxOf(label.textWidth(), input.textWidth("00000") + input.paddingStart + input.paddingEnd)
        }
        return adaptiveRow({ minWidth * fields.size + dp(10) * (fields.size - 1) }) { stacked ->
            fields.forEachIndexed { index, field ->
                val params = field.layoutParams as LinearLayout.LayoutParams
                params.width = if (stacked) LinearLayout.LayoutParams.MATCH_PARENT else 0
                params.weight = if (stacked) 0f else 1f
                params.marginEnd = if (stacked || index == fields.lastIndex) 0 else dp(10)
                params.topMargin = if (stacked && index != 0) dp(12) else 0
            }
        }.apply {
            fields.forEachIndexed { index, field -> addView(field, weightedField(endGap = index != fields.lastIndex)) }
        }
    }

    /**
     * Validates and corrects the mode before submitting it; rejected drafts stay intact.
     *
     * @param inputs Editors in width, height, refresh order.
     * @param feedback Inline label for rejection or adjustment feedback.
     */
    private fun addCustomFrom(inputs: List<EditText>, feedback: TextView) {
        val (width, height, refresh) = inputs.map { it.text?.toString()?.trim()?.toIntOrNull()?.takeIf { value -> value > 0 } }
        val invalid = activity.getString(R.string.custom_invalid)
        if (width == null || height == null || refresh == null) {
            feedback.showValidation(invalid, invalid = true)
            inputs[if (width == null) 0 else if (height == null) 1 else 2].requestFocus()
            return
        }
        val corrected = PreferredModeCorrection.correct(width, height, refresh)
        val session = MiraxApp.instance.session
        if (corrected == null || corrected in session.snapshot().customModes) {
            val message = if (corrected == null) invalid else activity.getString(R.string.custom_duplicate)
            feedback.showValidation(message, invalid = true)
            return
        }
        session.handle(SessionAction.AddCustomMode(width, height, refresh))
        val snapshot = session.snapshot()
        if (corrected !in snapshot.customModes) {
            feedback.showValidation(invalid, invalid = true)
            return
        }
        persist(session)
        inputs.forEach { it.setText("") }
        if (corrected != VideoMode(width, height, refresh)) {
            feedback.showValidation(activity.getString(R.string.custom_adjusted, corrected.format()))
        }
        activity.navigation.render(snapshot)
        inputs.first().requestFocus()
    }

    /**
     * Reuses rows by mode identity so unchanged controls keep focus.
     *
     * @param root Existing custom resolution page.
     * @param snapshot Latest offer order and current-screen preference.
     */
    internal fun updateCustomList(root: View, snapshot: SessionSnapshot) {
        val column = contentColumn(root)
        val list = column.findViewWithTag<LinearLayout>("custom-list") ?: return
        val modes = snapshot.customModes
        column.findViewWithTag<View>("custom-empty-label")?.visibility = if (modes.isEmpty()) View.VISIBLE else View.GONE
        val previous = (0 until list.childCount).map { list.getChildAt(it) as CustomModeRow }
        val focused = list.findFocus()
        if (previous.map { it.mode } != modes) {
            customDragFrom = null
            list.requestDisallowInterceptTouchEvent(false)
            paintCustomDrag(list, null)
            val rowsByMode = previous.associateBy { it.mode }
            previous.filter { it.mode !in modes }.forEach { list.removeView(it) }
            modes.forEachIndexed { index, mode ->
                val row = rowsByMode[mode] ?: CustomModeRow(list, mode)
                val current = list.indexOfChild(row)
                if (current != index) {
                    if (current >= 0) list.removeViewAt(current)
                    list.addView(row, index)
                }
            }
        }
        modes.indices.forEach { index ->
            (list.getChildAt(index) as CustomModeRow).updatePosition(index, modes.lastIndex, !snapshot.autoAddWmSizeOnConnect)
        }
        focused?.takeIf { it.isAttachedToWindow && it.isEnabled && !it.isFocused }?.requestFocus()
    }

    /**
     * A movable row with touch drag and explicit keyboard actions.
     *
     * @param list Container holding the current offer order.
     * @param mode Stable resolution and refresh identity, independent of position.
     */
    private inner class CustomModeRow(private val list: LinearLayout, val mode: VideoMode) : LinearLayout(activity) {
        private val name = TextView(activity).apply {
            textSize = 16f
            setTextColor(activity.getColor(R.color.mirax_on_surface))
        }
        private val preferred = hint(activity.getString(R.string.custom_preferred)).apply { visibility = View.GONE }
        private val up = orderControl(R.drawable.ic_nav_back, R.string.custom_up, "up", 90f)
        private val down = orderControl(R.drawable.ic_nav_back, R.string.custom_down, "down", -90f)
        private val remove = orderControl(R.drawable.ic_nav_close, R.string.custom_remove, "remove")

        init {
            orientation = VERTICAL
            minimumHeight = dp(52)
            val handle = orderControl(R.drawable.ic_nav_menu, R.string.custom_drag_handle).apply {
                isFocusable = false
                importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
            }
            attachCustomDrag(handle, list, this)
            val label = LinearLayout(activity).apply {
                gravity = Gravity.CENTER_VERTICAL
                addView(handle)
                addView(LinearLayout(activity).apply {
                    orientation = VERTICAL
                    addView(name)
                    addView(preferred)
                }, LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))
            }
            val controls = adaptiveRow({ 3 * dp(48) }) { }.apply {
                gravity = Gravity.END
                addView(up)
                addView(down)
                addView(remove)
            }
            val labelParams = LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f)
            val actionsParams = LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply {
                gravity = Gravity.END or Gravity.CENTER_VERTICAL
            }
            addView(adaptiveRow({ 4 * dp(48) + maxOf(name.textWidth(), if (preferred.visibility == View.VISIBLE) preferred.textWidth() else 0) }) { stacked ->
                labelParams.width = if (stacked) LayoutParams.MATCH_PARENT else 0
                labelParams.weight = if (stacked) 0f else 1f
            }.apply {
                gravity = Gravity.CENTER_VERTICAL
                addView(label, labelParams)
                addView(controls, actionsParams)
            })
            addView(settingsDivider())
            up.setOnClickListener { move(-1, up, down) }
            down.setOnClickListener { move(1, down, up) }
            remove.setOnClickListener {
                val index = list.indexOfChild(this)
                if (index < 0) return@setOnClickListener
                val hadFocus = remove.isFocused
                applyResolutionSetting(SessionAction.RemoveCustomMode(mode))
                if (hadFocus) {
                    val neighbor = list.getChildAt(minOf(index, list.childCount - 1)) as? CustomModeRow
                    val target = neighbor?.remove ?: list.rootView.findViewWithTag<View>("custom-add")
                    target?.requestFocus()
                }
            }
        }

        /**
         * @param index Zero-based position in the offer order.
         * @param lastIndex Last position, used to disable downward movement at the end.
         * @param preferFirst Whether the first row is marked as preferred.
         */
        fun updatePosition(index: Int, lastIndex: Int, preferFirst: Boolean) {
            val label = "${index + 1}. ${mode.format()}"
            val preferredVisibility = if (index == 0 && preferFirst) View.VISIBLE else View.GONE
            if (name.text != label || preferred.visibility != preferredVisibility) {
                name.text = label
                preferred.visibility = preferredVisibility
                requestLayout()
            }
            up.isEnabled = index > 0
            down.isEnabled = index < lastIndex
            up.alpha = if (up.isEnabled) 1f else 0.38f
            down.alpha = if (down.isEnabled) 1f else 0.38f
        }

        /**
         * @param delta Offset from the row's current index.
         * @param control Activating control whose focus is preserved when possible.
         * @param alternate Focus fallback when the move reaches an endpoint.
         */
        private fun move(delta: Int, control: View, alternate: View) {
            val index = list.indexOfChild(this)
            if (index < 0 || index + delta !in 0 until list.childCount) return
            val hadFocus = control.isFocused
            applyResolutionSetting(SessionAction.MoveCustomMode(index, index + delta))
            if (hadFocus) (control.takeIf { it.isEnabled } ?: alternate).requestFocus()
        }

        /**
         * @param icon Drawable for the control.
         * @param labelRes Localized action name for accessibility.
         * @param actionId Stable focus suffix, or null for the touch-only drag handle.
         * @param angle Icon rotation in degrees.
         * @return The control, keyed by mode rather than list position.
         */
        private fun orderControl(icon: Int, labelRes: Int, actionId: String? = null, angle: Float = 0f): ImageButton = ImageButton(activity).apply {
            tag = actionId?.let { "custom-mode-${mode.format()}-$it" }
            setImageDrawable(activity.getDrawable(icon)?.mutate()?.apply { isAutoMirrored = false })
            imageTintList = ColorStateList.valueOf(activity.getColor(R.color.mirax_link))
            rotation = angle
            scaleType = ImageView.ScaleType.CENTER_INSIDE
            contentDescription = "${activity.getString(labelRes)}, ${mode.format()}"
            isFocusable = true
            background = settingsRowBackground()
            setPadding(dp(12), dp(12), dp(12), dp(12))
            clipRipple(this)
            layoutParams = LayoutParams(dp(48), dp(48))
        }
    }

    /**
     * Commits reorder only on release over a valid row; cancellation clears the preview.
     *
     * @param handle Touch-only drag control.
     * @param list Container used to resolve the drop target.
     * @param row Row whose current index is captured on press.
     */
    private fun attachCustomDrag(handle: View, list: LinearLayout, row: CustomModeRow) {
        handle.setOnTouchListener { view, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    val index = list.indexOfChild(row)
                    if (index < 0) return@setOnTouchListener false
                    customDragFrom = index
                    view.parent?.requestDisallowInterceptTouchEvent(true)
                    paintCustomDrag(list, index)
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    if (customDragFrom != null) paintCustomDrag(list, rowIndexAt(list, event.rawY))
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    val from = customDragFrom
                    val over = if (event.actionMasked == MotionEvent.ACTION_UP) rowIndexAt(list, event.rawY) else null
                    customDragFrom = null
                    view.parent?.requestDisallowInterceptTouchEvent(false)
                    paintCustomDrag(list, null)
                    if (from != null && over != null && from != over) {
                        applyResolutionSetting(SessionAction.MoveCustomMode(from, over))
                    }
                    true
                }
                else -> false
            }
        }
    }

    /**
     * @param list Ordered custom rows to decorate.
     * @param over Current drop target index, or null outside the list.
     */
    private fun paintCustomDrag(list: LinearLayout, over: Int?) {
        for (childIndex in 0 until list.childCount) {
            list.getChildAt(childIndex).background = when (childIndex) {
                customDragFrom -> rounded(R.color.mirax_chip_on, 8)
                over -> rounded(android.R.color.transparent, 8, R.color.mirax_accent, 2)
                else -> null
            }
        }
    }

    /**
     * @param list Rows to hit-test during dragging.
     * @param rawY Touch position in screen pixels.
     * @return Index under the touch position, or null outside the rows.
     */
    private fun rowIndexAt(list: LinearLayout, rawY: Float): Int? {
        for (childIndex in 0 until list.childCount) {
            val child = list.getChildAt(childIndex)
            val location = IntArray(2)
            child.getLocationOnScreen(location)
            if (rawY >= location[1] && rawY < location[1] + child.height) {
                return childIndex
            }
        }
        return null
    }

    /**
     * @param snapshot Filtered standard modes, including any hidden selection count.
     * @return Sizes for the current ratio, each linked to its available rates.
     */
    internal fun buildModes(snapshot: SessionSnapshot): LinearLayout {
        val groups = modeGroups(snapshot)
        val group = groups.firstOrNull { it.label == modesRatio } ?: groups.firstOrNull()
        val column = column().apply { tag = "modes" }
        column.addView(pageTitle(activity.getString(R.string.standard_modes_label)).apply {
            isAccessibilityHeading = true
        })
        if (group != null) {
            column.addView(ratioTabs(groups, group.label))
        }
        column.addView(frameLabel(modesSummary(snapshot), topDp = 16).apply {
            isAccessibilityHeading = true
        })
        val hidden = snapshot.hiddenCheckedModeCount
        if (hidden > 0) {
            column.addView(hint(activity.getString(R.string.modes_hidden_count, hidden)).apply {
                (layoutParams as LinearLayout.LayoutParams).bottomMargin = dp(12)
            })
        }
        if (group != null) {
            for ((size, rows) in group.rows.groupBy { it.mode.width to it.mode.height }) {
                val current = activity.navigation.page == Page.RATES && modesSize == size
                column.addView(modeSizeRow(size, rows, current) {
                    modesRatio = group.label
                    modesSize = size
                    activity.navigation.openPage(Page.RATES)
                })
                column.addView(settingsDivider())
            }
        }
        return column
    }

    /**
     * @param snapshot Modes available under the current bitrate cap.
     * @return Whether the stored size still has a visible rate in the selected ratio.
     */
    internal fun hasSelectedSize(snapshot: SessionSnapshot): Boolean = selectedRates(snapshot).isNotEmpty()

    /**
     * @param snapshot Available modes and their committed check state.
     * @return The selected size's rate checklist, or an empty column for a stale selection.
     */
    internal fun buildRates(snapshot: SessionSnapshot): LinearLayout {
        val column = column()
        val (width, height) = modesSize ?: return column
        val rows = selectedRates(snapshot)
        if (rows.isEmpty()) return column
        column.addView(pageTitle("${width}×${height}").apply { isAccessibilityHeading = true })
        column.addView(frameLabel(activity.getString(R.string.modes_refresh_title)).apply {
            isAccessibilityHeading = true
        })
        if (rows.size > 1) {
            val state = when (rows.count { it.checked }) {
                0 -> MaterialCheckBox.STATE_UNCHECKED
                rows.size -> MaterialCheckBox.STATE_CHECKED
                else -> MaterialCheckBox.STATE_INDETERMINATE
            }
            column.addRateRow(activity.getString(R.string.modes_all_refresh_rates), "rate-all", state) {
                SessionAction.SetStandardModesChecked(rows.map { row -> row.mode }, it)
            }
        }
        for (row in rows) {
            val state = if (row.checked) MaterialCheckBox.STATE_CHECKED else MaterialCheckBox.STATE_UNCHECKED
            column.addRateRow("${row.mode.refreshHz} Hz", "rate-${row.mode.format()}", state) {
                SessionAction.SetStandardModeChecked(row.mode, it)
            }
        }
        return column
    }

    /**
     * @param snapshot Currently available standard and Microsoft modes.
     * @return Standard ratio groups with the Microsoft 3:2 group appended when available.
     */
    private fun modeGroups(snapshot: SessionSnapshot): List<StandardModeGroups.Group> {
        val standard = StandardModeGroups.groups(snapshot.standardModes)
        val microsoft = snapshot.microsoftModes.sortedWith(
            compareByDescending<StandardModeRow> { it.mode.width }.thenByDescending { it.mode.refreshHz },
        )
        return if (microsoft.isEmpty()) standard else standard + StandardModeGroups.Group("3:2", microsoft)
    }

    /**
     * @param snapshot Currently available modes.
     * @return Visible rates matching both the stored size and ratio, or an empty list.
     */
    private fun selectedRates(snapshot: SessionSnapshot): List<StandardModeRow> {
        val (width, height) = modesSize ?: return emptyList()
        return modeGroups(snapshot).firstOrNull { it.label == modesRatio }?.rows.orEmpty()
            .filter { it.mode.width == width && it.mode.height == height }
    }

    /**
     * @param groups Available ratio groups in display order.
     * @param selectedRatio Ratio currently shown in the size list.
     * @return Wrapping radio tabs that clear the stored size when switching ratios.
     */
    private fun ratioTabs(groups: List<StandardModeGroups.Group>, selectedRatio: String): ConstraintLayout {
        val tabs = ConstraintLayout(activity).apply { tag = "mode-tabs" }
        val ids = groups.map { group ->
            val label = group.label
            val selected = label == selectedRatio
            val tab = RadioButton(activity).apply {
                id = View.generateViewId()
                tag = "ratio-$label"
                text = label
                textSize = 15f
                typeface = weight(if (selected) 700 else 500)
                setTextColor(activity.getColor(if (selected) R.color.mirax_on_surface else R.color.mirax_hint))
                gravity = Gravity.CENTER
                setButtonDrawable(null)
                isChecked = selected
                isFocusable = true
                minWidth = dp(48)
                minHeight = dp(48)
                background = LayerDrawable(arrayOf<android.graphics.drawable.Drawable>(
                    settingsRowBackground(selected), fieldLine(selected),
                ))
                setPaddingRelative(dp(8), dp(8), dp(8), dp(8))
                clipRipple(this)
                setOnClickListener {
                    if (modesRatio != label) {
                        modesRatio = label
                        modesSize = null
                        activity.navigation.openPage(Page.MODES)
                    }
                }
            }
            tabs.addView(tab, ConstraintLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            tab.id
        }
        tabs.addView(Flow(activity).apply {
            referencedIds = ids.toIntArray()
            setWrapMode(Flow.WRAP_CHAIN)
            setHorizontalStyle(ConstraintLayout.LayoutParams.CHAIN_PACKED)
            setHorizontalBias(0f)
            setHorizontalGap(dp(4))
            setVerticalGap(dp(4))
        }, ConstraintLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            startToStart = ConstraintLayout.LayoutParams.PARENT_ID
            endToEnd = ConstraintLayout.LayoutParams.PARENT_ID
            topToTop = ConstraintLayout.LayoutParams.PARENT_ID
        })
        return tabs
    }

    /**
     * @param size Resolution width and height.
     * @return The same focus tag for this size across view creation and locales.
     */
    internal fun modeSizeTag(size: Pair<Int, Int>): String = "mode-size-${size.first}x${size.second}"

    /**
     * @param size Resolution width and height.
     * @param rows Rates used to calculate the visible selected count.
     * @param current Whether the row's rates are open.
     * @param onClick Opens the rate checklist.
     * @return A focusable size row with its stable focus tag.
     */
    private fun modeSizeRow(
        size: Pair<Int, Int>,
        rows: List<StandardModeRow>,
        current: Boolean,
        onClick: () -> Unit,
    ): LinearLayout {
        val label = "${size.first}×${size.second}"
        val count = activity.getString(R.string.modes_rate_count, rows.count { it.checked }, rows.size)
        return object : LinearLayout(activity) {
            override fun getAccessibilityClassName(): CharSequence = android.widget.Button::class.java.name
        }.apply {
            tag = modeSizeTag(size)
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(64)
            isFocusable = true
            isSelected = current
            contentDescription = "$label, $count"
            background = settingsRowBackground(current)
            setPaddingRelative(dp(8), dp(10), dp(8), dp(10))
            clipRipple(this)
            setOnClickListener { onClick() }
            addView(LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
                addView(TextView(context).apply {
                    text = label
                    textSize = 16f
                    typeface = weight(650)
                    setTextColor(activity.getColor(R.color.mirax_on_surface))
                })
                addView(TextView(context).apply {
                    text = count
                    textSize = 16f
                    setTextColor(activity.getColor(R.color.mirax_hint))
                })
            }, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            addView(ImageView(context).apply {
                setImageResource(R.drawable.ic_nav_back)
                imageTintList = ColorStateList.valueOf(activity.getColor(R.color.mirax_hint))
                rotation = 180f
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            }, LinearLayout.LayoutParams(dp(24), dp(24)).apply { marginStart = dp(8) })
        }
    }

    /**
     * @param label Visible and spoken label for the rate or batch action.
     * @param focusTag Stable tag for restoring focus after a checklist refresh.
     * @param state Initial Material checkbox state, including mixed for a batch.
     * @param action Translates the new checked value into its session action.
     */
    private fun LinearLayout.addRateRow(
        label: String,
        focusTag: String,
        state: Int,
        action: (Boolean) -> SessionAction,
    ) {
        addView(MaterialCheckBox(activity).apply {
            tag = focusTag
            text = label
            textSize = 16f
            setTextColor(activity.getColor(R.color.mirax_on_surface))
            checkedState = state
            isFocusable = true
            gravity = Gravity.START or Gravity.CENTER_VERTICAL
            minHeight = dp(56)
            background = settingsRowBackground()
            setPaddingRelative(dp(8), dp(12), dp(8), dp(12))
            clipRipple(this)
            setOnClickListener { applyResolutionSetting(action(isChecked)) }
        })
        addView(settingsDivider())
    }

    /**
     * @param current Whether the row represents the active selection.
     * @return A fresh settings row background with a keyboard focus outline.
     */
    internal fun settingsRowBackground(current: Boolean = false): StateListDrawable {
        val fill = if (current) R.color.mirax_chip_on else android.R.color.transparent
        return StateListDrawable().apply {
            addState(intArrayOf(android.R.attr.state_focused), rounded(fill, 8, R.color.mirax_link, 2))
            addState(intArrayOf(), rounded(fill, 8))
        }
    }

    /** @return A decorative divider excluded from accessibility traversal. */
    private fun settingsDivider(): View = View(activity).apply {
        setBackgroundColor(activity.getColor(R.color.mirax_stroke))
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(1))
    }

    /**
     * @param snapshot Initial shortcut, protection, overlay, and cutout settings.
     * @return The controls page without changing permission or projection ownership.
     */
    internal fun buildControl(snapshot: SessionSnapshot): LinearLayout = column().apply {
        addView(pageTitle(activity.getString(R.string.nav_control)).apply { isAccessibilityHeading = true })
        addSettingsRow(SettingLink(
            R.string.control_panel_entry_title,
            "control-panel-entry",
            controlPanelEntryLabel(snapshot.controlPanelEntry),
            chevronRotation = -90f,
            onClick = ::showControlPanelEntries,
        ))
        addSettingsRow(gestureExitRow(snapshot))
        addSettingsRow(switchRow(activity.getString(R.string.show_floating_ball), ballOn(snapshot), ::onFloatingBall)
            .styleSettingsSwitch("ball"))
        addSettingsRow(switchRow(activity.getString(R.string.camera_cutout_affects_layout), snapshot.cameraCutoutAffectsLayout) {
            applyResolutionSetting(SessionAction.SetCameraCutoutAffectsLayout(it))
            activity.navigation.refreshDashboardInsets()
        }.styleSettingsSwitch("cutout"))
    }

    /**
     * Rebinds the controls without submitting an action or requesting permission.
     *
     * @param root Existing controls page.
     * @param snapshot Latest committed control settings.
     */
    internal fun updateControl(root: View, snapshot: SessionSnapshot) {
        val column = contentColumn(root)
        column.findViewWithTag<SettingLink>("control-panel-entry")?.updateDetail(controlPanelEntryLabel(snapshot.controlPanelEntry))
        updateSwitch(column, "prevent-gesture-exit", snapshot.preventGestureExit)
        updateSwitch(column, "ball", ballOn(snapshot))
        updateSwitch(column, "cutout", snapshot.cameraCutoutAffectsLayout)
        column.findViewWithTag<TextView>("prevent-gesture-exit-status")?.let { bindProtectionStatus(it, snapshot) }
    }

    /**
     * @param entry Shortcut option to describe.
     * @return The same localized label used in the row and its popup.
     */
    private fun controlPanelEntryLabel(entry: ControlPanelEntry): String = activity.getString(when (entry) {
        ControlPanelEntry.FLOATING_BUTTON -> R.string.control_panel_entry_button
        ControlPanelEntry.VOLUME_KEYS -> R.string.control_panel_entry_volume
    })

    /**
     * Opens a native choice list; marking the current option does not commit it.
     *
     * @param anchor Shortcut row used for placement and focus restoration.
     */
    private fun showControlPanelEntries(anchor: View) {
        val entries = ControlPanelEntry.entries
        val session = MiraxApp.instance.session
        val selected = session.snapshot().controlPanelEntry.ordinal
        val scrollY = enclosingScroll(anchor)?.scrollY ?: 0
        val adapter = object : ArrayAdapter<String>(
            activity, android.R.layout.simple_list_item_single_choice, entries.map(::controlPanelEntryLabel),
        ) {
            /**
             * @param position Choice to bind.
             * @param convertView Recycled option row, if available.
             * @param parent Native popup list.
             * @return A native option that grows with wrapped text instead of using the theme's fixed height.
             */
            override fun getView(position: Int, convertView: View?, parent: ViewGroup): View =
                (super.getView(position, convertView, parent) as TextView).apply {
                    setSingleLine(false)
                    ellipsize = null
                    minHeight = dp(48)
                    layoutParams = AbsListView.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                    )
                }
        }
        val popup = ListPopupWindow(activity).apply {
            anchorView = anchor
            width = anchor.width
            isModal = true
            setAdapter(adapter)
            setOnDismissListener { restoreSettingFocus(anchor, scrollY) }
            setOnItemClickListener { _, _, position, _ ->
                val choice = entries[position]
                dismiss()
                if (choice != session.snapshot().controlPanelEntry) {
                    activity.navigation.render(SessionHost.setControlPanelEntry(activity, choice))
                }
            }
        }
        popup.show()
        popup.listView?.apply {
            choiceMode = ListView.CHOICE_MODE_SINGLE
            setItemChecked(selected, true)
            setOnKeyListener { _, key, event ->
                if (key != KeyEvent.KEYCODE_ESCAPE) return@setOnKeyListener false
                if (event.action == KeyEvent.ACTION_UP) popup.dismiss()
                true
            }
        }
        popup.setSelection(selected)
    }

    /**
     * @param snapshot Initial protection preference and fallback state.
     * @return The toggle with exit instructions and a separate runtime status.
     */
    private fun gestureExitRow(snapshot: SessionSnapshot): LinearLayout {
        val title = activity.getString(R.string.prevent_gesture_exit)
        val label = TextView(activity).apply {
            text = title
            textSize = 17f
            setTextColor(activity.getColor(R.color.mirax_on_surface))
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        val toggle = switchRow("", snapshot.preventGestureExit) {
            activity.navigation.render(SessionHost.setPreventGestureExit(activity, it))
        }.styleSettingsSwitch("prevent-gesture-exit").apply {
            contentDescription = title
            minimumWidth = dp(48)
            setPadding(0, 0, 0, 0)
        }
        return LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPaddingRelative(dp(18), 0, dp(18), 0)
            addView(LinearLayout(activity).apply {
                gravity = Gravity.CENTER_VERTICAL
                addView(labelWithInfo(label, R.string.prevent_gesture_exit_hint, "gesture-help"),
                    LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
                addView(toggle, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT))
            })
            addView(hint("").apply {
                tag = "prevent-gesture-exit-status"
                accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
                setPadding(0, 0, 0, dp(12))
                bindProtectionStatus(this, snapshot)
            })
        }
    }

    /**
     * @param minutes Initial timeout, with zero representing Off.
     * @return The timeout value flanked by repeatable step controls.
     */
    private fun autoStopRow(minutes: Int): LinearLayout {
        return LinearLayout(activity).apply {
            tag = "auto-stop-row"
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            val minus = stepButton("−", "auto-stop-decrease", R.string.broadcast_auto_stop_decrease) { changeAutoStopMinutes(-1) }
            addView(minus)
            setStepperRepeat(minus, -1)
            addView(TextView(context).apply {
                tag = "auto-stop"
                bindAutoStopValue(this, minutes)
                textSize = 18f
                gravity = Gravity.CENTER
                setTextColor(activity.getColor(R.color.mirax_on_surface))
                isFocusable = true
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            })
            val plus = stepButton("+", "auto-stop-increase", R.string.broadcast_auto_stop_increase) { changeAutoStopMinutes(1) }
            addView(plus)
            setStepperRepeat(plus, 1)
        }
    }

    /**
     * @param label Visible plus or minus glyph.
     * @param focusTag Stable tag for restoring focus.
     * @param labelRes Localized action name for accessibility.
     * @param onClick Single-step action used by touch and keyboard activation.
     * @return A step button that grows vertically with its text.
     */
    private fun stepButton(label: String, focusTag: String, labelRes: Int, onClick: () -> Unit): TextView {
        return Button(activity).apply {
            tag = focusTag
            text = label
            contentDescription = activity.getString(labelRes)
            textSize = 22f
            gravity = Gravity.CENTER
            setTextColor(activity.getColor(R.color.mirax_on_surface))
            stateListAnimator = null
            background = StateListDrawable().apply {
                addState(intArrayOf(android.R.attr.state_focused), rounded(R.color.mirax_chip, 16, R.color.mirax_link, 2))
                addState(intArrayOf(), rounded(R.color.mirax_chip, 16))
            }
            setPadding(0, 0, 0, 0)
            isFocusable = true
            minHeight = dp(48)
            minWidth = dp(48)
            setOnClickListener { onClick() }
            clipRipple(this)
            layoutParams = LinearLayout.LayoutParams(dp(56), LinearLayout.LayoutParams.WRAP_CONTENT)
        }
    }

    private fun changeAutoStopMinutes(delta: Int): Boolean {
        val session = MiraxApp.instance.session
        val current = session.snapshot().broadcastAutoStopMinutes
        val next = (current + delta).coerceIn(
            DisplayPreferences.AUTO_STOP_DISABLED_MINUTES,
            DisplayPreferences.AUTO_STOP_MAX_MINUTES,
        )
        if (next == current) return false
        session.handle(SessionAction.SetBroadcastAutoStopMinutes(next))
        activity.navigation.render(SessionHost.commit(activity))
        return true
    }

    private fun formatAutoStop(minutes: Int): String {
        return if (minutes <= 0) {
            activity.getString(R.string.broadcast_auto_stop_off)
        } else {
            activity.getString(R.string.broadcast_auto_stop_value, minutes)
        }
    }

    /**
     * @param label Existing stepper value to update visually and for accessibility.
     * @param minutes Committed timeout, with zero representing Off.
     */
    private fun bindAutoStopValue(label: TextView, minutes: Int) {
        val value = formatAutoStop(minutes)
        if (label.text == value) return
        label.text = value
        label.contentDescription = "${activity.getString(R.string.broadcast_auto_stop)}, $value"
    }

    private fun setStepperRepeat(button: TextView, delta: Int) {
        // Sticky cancel: leaving bounds ends this press; re-enter then UP never clicks.
        var invalidated = false
        var holdFired = false
        val holdRunnable = object : Runnable {
            override fun run() {
                if (!button.isAttachedToWindow || !button.isPressed || invalidated) return
                holdFired = true
                // Bound reached: stop repeat, no trailing increment.
                if (!changeAutoStopMinutes(delta)) {
                    invalidated = true
                    button.isPressed = false
                    button.removeCallbacks(this)
                    return
                }
                val pause = (ViewConfiguration.getLongPressTimeout() / 3).toLong().coerceIn(40L, 150L)
                button.postDelayed(this, pause)
            }
        }
        // Touch path handles repeat; native click still serves keyboard/TalkBack.
        button.setOnTouchListener { touchView, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    invalidated = false
                    holdFired = false
                    touchView.parent?.requestDisallowInterceptTouchEvent(true)
                    button.isPressed = true
                    button.removeCallbacks(holdRunnable)
                    button.postDelayed(holdRunnable, ViewConfiguration.getLongPressTimeout().toLong())
                }
                MotionEvent.ACTION_MOVE -> {
                    val w = button.width.toFloat()
                    val h = button.height.toFloat()
                    if (invalidated || event.x !in 0f..w || event.y !in 0f..h) {
                        invalidated = true
                        button.isPressed = false
                        button.removeCallbacks(holdRunnable)
                    }
                }
                MotionEvent.ACTION_UP -> {
                    touchView.parent?.requestDisallowInterceptTouchEvent(false)
                    val fired = holdFired
                    val wasInvalid = invalidated
                    invalidated = true
                    button.isPressed = false
                    button.removeCallbacks(holdRunnable)
                    // Hold already stepped; tap steps exactly once; stale UP never clicks.
                    if (!wasInvalid && !fired) touchView.performClick()
                }
                MotionEvent.ACTION_CANCEL -> {
                    touchView.parent?.requestDisallowInterceptTouchEvent(false)
                    invalidated = true
                    button.isPressed = false
                    button.removeCallbacks(holdRunnable)
                }
            }
            true
        }
        button.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(v: View) = Unit
            override fun onViewDetachedFromWindow(v: View) {
                v.removeCallbacks(holdRunnable)
            }
        })
    }

    internal fun buildAbout(): LinearLayout {
        val column = column().apply { gravity = Gravity.CENTER_HORIZONTAL }
        column.addView(ImageView(activity).apply {
            setImageResource(R.drawable.ic_mirax_mark)
            scaleType = ImageView.ScaleType.FIT_CENTER
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            isFocusable = false
        }, LinearLayout.LayoutParams(dp(84), dp(84)).apply { topMargin = dp(26) })
        column.addView(TextView(activity).apply {
            text = activity.getString(R.string.app_name)
            textSize = 26f
            typeface = weight(650)
            setTextColor(activity.getColor(R.color.mirax_on_surface))
            gravity = Gravity.CENTER
            isAccessibilityHeading = true
        })
        column.addView(TextView(activity).apply {
            text = versionName()
            textSize = 13f
            setTextColor(activity.getColor(R.color.mirax_muted))
            gravity = Gravity.CENTER
            setPadding(0, dp(6), 0, 0)
        })
        column.addView(View(activity).apply {
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            isFocusable = false
            setBackgroundColor(activity.getColor(R.color.mirax_accent))
        }, LinearLayout.LayoutParams(dp(44), dp(2)).apply { topMargin = dp(20) })
        column.addView(hint(activity.getString(R.string.about_body)).apply {
            gravity = Gravity.CENTER
            (layoutParams as LinearLayout.LayoutParams).topMargin = dp(12)
        })
        return column
    }

    /**
     * @param target Destination, or null for a section heading.
     * @param title Localized primary label.
     * @param detail Optional summary below the title.
     * @param selected Whether this is the active destination or its containing section.
     */
    private data class DrawerItem(
        val target: Page?,
        val title: String,
        val detail: String = "",
        val selected: Boolean = false,
    )

    /**
     * Inputs shared by change detection and in-place drawer binding.
     *
     * @param items Resolved headings and destinations in display order.
     * @param configuration Copied configuration, not live resources.
     * @param density Current display density.
     * @param direction Drawer layout direction.
     * @param palette Resolved colors used by headings and cards.
     * @param rippleStyle Resolved attributes affecting interaction feedback.
     */
    private data class DrawerSignature(
        val items: List<DrawerItem>,
        val configuration: Configuration,
        val density: Float,
        val direction: Int,
        val palette: List<Int>,
        val rippleStyle: List<DrawerStyleValue>,
    )

    /**
     * Captures a theme attribute without comparing mutable theme or drawable identities.
     *
     * @param resolved Whether the theme supplied a value.
     * @param type Resolved [TypedValue.type].
     * @param resourceId Resolved resource ID, or zero for a literal.
     * @param data Raw resolved value.
     */
    private data class DrawerStyleValue(val resolved: Boolean, val type: Int, val resourceId: Int, val data: Int)

    /**
     * @param snapshot Current receiver status and persisted settings used by drawer summaries.
     * @return The complete drawer content and style inputs for this render.
     */
    private fun drawerSignature(snapshot: SessionSnapshot): DrawerSignature {
        fun card(page: Page, titleRes: Int, detail: String = "") =
            DrawerItem(page, activity.getString(titleRes), detail, menuSelected(page))
        fun heading(titleRes: Int) = DrawerItem(null, activity.getString(titleRes))
        return DrawerSignature(
            items = listOf(
                card(Page.STANDBY, R.string.nav_standby, activity.standby.standbyStatusText(snapshot)),
                card(Page.HISTORY, R.string.history_title, historyCount(snapshot)),
                heading(R.string.nav_settings),
                card(Page.BROADCAST, R.string.nav_broadcast, snapshot.effectiveBroadcastName),
                card(Page.PICTURE, R.string.nav_picture),
                card(Page.CONTROL, R.string.nav_control),
                card(Page.APP, R.string.nav_app),
                heading(R.string.nav_about_group),
                card(Page.ABOUT, R.string.nav_about, versionName()),
            ),
            configuration = Configuration(activity.resources.configuration),
            density = activity.resources.displayMetrics.density,
            direction = activity.binding.drawerBody.layoutDirection,
            palette = listOf(
                R.color.mirax_chip_on, R.color.mirax_chip, R.color.mirax_on_surface, R.color.mirax_hint,
                R.color.mirax_muted, R.color.mirax_link, R.color.mirax_accent,
            ).map(activity::getColor),
            rippleStyle = listOf(android.R.attr.selectableItemBackground,
                android.R.attr.colorControlHighlight, androidx.appcompat.R.attr.colorControlHighlight).map { attribute ->
                val value = TypedValue()
                val resolved = activity.theme.resolveAttribute(attribute, value, true)
                DrawerStyleValue(resolved, value.type, value.resourceId, value.data)
            },
        )
    }

    /**
     * Refreshes the drawer without replacing focused cards.
     *
     * @param snapshot Current session state for localized summaries.
     */
    internal fun renderDrawer(snapshot: SessionSnapshot) {
        val drawer = activity.binding.drawerBody
        val signature = drawerSignature(snapshot)
        val previous = drawer.getTag(R.id.page_signature) as? DrawerSignature
        if (previous == signature) return
        val restyle = previous?.copy(items = signature.items) != signature
        signature.items.forEachIndexed { index, item ->
            if (index == drawer.childCount) {
                drawer.addView(item.target?.let { DrawerCard(it, if (index == 0) 0 else 4) } ?: drawerLabel())
            }
            when (val view = drawer.getChildAt(index)) {
                is DrawerCard -> view.bind(item, restyle)
                is TextView -> {
                    if (view.text != item.title) view.text = item.title
                    if (restyle) {
                        view.textSize = 13f
                        view.setTextColor(activity.getColor(R.color.mirax_muted))
                        view.setPaddingRelative(dp(8), 0, dp(8), 0)
                        (view.layoutParams as LinearLayout.LayoutParams).topMargin = dp(10)
                        view.requestLayout()
                    }
                }
            }
        }
        drawer.setTag(R.id.page_signature, signature)
    }

    /**
     * @param target Drawer destination to evaluate.
     * @return Whether the active route belongs to this destination. Standby matches only itself.
     */
    private fun menuSelected(target: Page): Boolean {
        if (target == Page.STANDBY) return activity.navigation.page == target
        var cursor: Page? = activity.navigation.page
        while (cursor != null) {
            if (cursor == target) return true
            cursor = activity.navigation.parentOf(cursor)
        }
        return false
    }

    /**
     * Retains the same focus and accessibility target when its summary changes.
     *
     * @param target Destination opened by this card.
     * @param topDp Gap above the card in dp.
     */
    private inner class DrawerCard(target: Page, private val topDp: Int) : LinearLayout(activity) {
        private val title = TextView(activity).apply {
            typeface = weight(650)
            importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        private val detail = TextView(activity).apply {
            importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        }

        init {
            orientation = VERTICAL
            gravity = Gravity.CENTER_VERTICAL
            isFocusable = true
            tag = "drawer-${target.name}"
            setOnClickListener {
                if (target == Page.STANDBY) activity.navigation.openHome(target) else activity.navigation.openPage(target)
            }
            layoutParams = LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT)
            addView(title)
            addView(detail)
        }

        /** @return Button semantics for the whole drawer card. */
        override fun getAccessibilityClassName(): CharSequence = Button::class.java.name

        /**
         * @param item Localized content and active-route state for this destination.
         * @param restyle Whether the resolved configuration or theme inputs changed.
         */
        fun bind(item: DrawerItem, restyle: Boolean) {
            if (title.text != item.title) title.text = item.title
            if (detail.text != item.detail) detail.text = item.detail
            detail.visibility = if (item.detail.isEmpty()) View.GONE else View.VISIBLE
            val description = if (item.detail.isEmpty()) item.title else "${item.title}, ${item.detail}"
            if (contentDescription != description) contentDescription = description
            if (restyle || isSelected != item.selected) {
                isSelected = item.selected
                title.setCompoundDrawablesRelative(null, null, if (item.selected) currentMark() else null, null)
                val fill = if (item.selected) R.color.mirax_chip_on else R.color.mirax_chip
                background = StateListDrawable().apply {
                    addState(intArrayOf(android.R.attr.state_focused), rounded(fill, 16, R.color.mirax_link, 2))
                    addState(intArrayOf(), rounded(fill, 16, if (item.selected) R.color.mirax_accent else 0))
                }
                clipRipple(this)
            }
            if (restyle) {
                minimumHeight = dp(48)
                setPaddingRelative(dp(16), dp(6), dp(16), dp(6))
                (layoutParams as LayoutParams).topMargin = dp(topDp)
                title.textSize = 18f
                title.setTextColor(activity.getColor(R.color.mirax_on_surface))
                title.compoundDrawablePadding = dp(6)
                detail.textSize = 14f
                detail.setTextColor(activity.getColor(R.color.mirax_hint))
                requestLayout()
            }
        }

        /** @return A decorative check mark that leaves the localized title text unchanged. */
        private fun currentMark(): ShapeDrawable {
            val path = Path().apply {
                moveTo(3f, 12f)
                lineTo(4.5f, 10.5f)
                lineTo(9f, 15f)
                lineTo(19.5f, 4.5f)
                lineTo(21f, 6f)
                lineTo(9f, 18f)
                close()
            }
            return ShapeDrawable(PathShape(path, 24f, 24f)).apply {
                paint.color = activity.getColor(R.color.mirax_link)
                paint.isAntiAlias = true
                setBounds(0, 0, dp(18), dp(18))
            }
        }
    }

    /**
     * @param snapshot Preference used when no projection host can report runtime state.
     * @return Actual runtime protection state, or Off or Paused when not projecting.
     */
    private fun currentGestureProtectionState(snapshot: SessionSnapshot): PictureGestureProtection.ProductState {
        return PictureActivity.current()?.gestureProtectionState()
            ?: if (snapshot.preventGestureExit) {
                PictureGestureProtection.ProductState.Paused(
                    PictureGestureProtection.PausedReason.NotProjecting,
                )
            } else {
                PictureGestureProtection.ProductState.Off
            }
    }

    /**
     * @param view Runtime status label, hidden when protection is Off.
     * @param snapshot Current protection preference used as a fallback.
     */
    private fun bindProtectionStatus(view: TextView, snapshot: SessionSnapshot) {
        val state = currentGestureProtectionState(snapshot)
        val status = if (state is PictureGestureProtection.ProductState.Off) "" else activity.getString(protectionStatusStringRes(state))
        view.visibility = if (status.isEmpty()) View.GONE else View.VISIBLE
        if (view.text != status) view.text = status
    }
}

/** @return Localized string resource for the current gesture protection status. */
internal fun protectionStatusStringRes(state: PictureGestureProtection.ProductState): Int =
    when (state) {
        PictureGestureProtection.ProductState.Off -> R.string.prevent_gesture_exit_hint
        PictureGestureProtection.ProductState.Starting -> R.string.status_prevent_gesture_exit_starting
        PictureGestureProtection.ProductState.Active -> R.string.status_prevent_gesture_exit_active
        is PictureGestureProtection.ProductState.Paused ->
            when (state.reason) {
                PictureGestureProtection.PausedReason.NotProjecting -> R.string.status_prevent_gesture_exit_not_projecting
                PictureGestureProtection.PausedReason.Panel -> R.string.status_prevent_gesture_exit_panel
                PictureGestureProtection.PausedReason.Confirm -> R.string.status_prevent_gesture_exit_confirm
                PictureGestureProtection.PausedReason.Keyguard -> R.string.status_prevent_gesture_exit_keyguard
                PictureGestureProtection.PausedReason.NotResumed -> R.string.status_prevent_gesture_exit_not_resumed
                PictureGestureProtection.PausedReason.NotFocused -> R.string.status_prevent_gesture_exit_not_focused
                PictureGestureProtection.PausedReason.ReleasePending -> R.string.status_prevent_gesture_exit_release_pending
            }
        is PictureGestureProtection.ProductState.Unavailable ->
            when (state.reason) {
                PictureGestureProtection.UnavailableReason.PermissionRequired -> R.string.status_prevent_gesture_exit_permission_required
                PictureGestureProtection.UnavailableReason.UnsupportedSdk -> R.string.status_prevent_gesture_exit_unsupported_sdk
                PictureGestureProtection.UnavailableReason.ContractUnsupported -> R.string.status_prevent_gesture_exit_contract_unsupported
                PictureGestureProtection.UnavailableReason.ManagerUnavailable -> R.string.status_prevent_gesture_exit_manager_unavailable
                PictureGestureProtection.UnavailableReason.WrongShizukuUid -> R.string.status_prevent_gesture_exit_wrong_uid
                PictureGestureProtection.UnavailableReason.RootFailed -> R.string.status_prevent_gesture_exit_root_failed
                PictureGestureProtection.UnavailableReason.BindingLost -> R.string.status_prevent_gesture_exit_binding_lost
                PictureGestureProtection.UnavailableReason.CleanupFailed -> R.string.status_prevent_gesture_exit_cleanup_failed
                PictureGestureProtection.UnavailableReason.EntryUnreachable -> R.string.status_prevent_gesture_exit_entry_unreachable
                PictureGestureProtection.UnavailableReason.HostUnsupported,
                PictureGestureProtection.UnavailableReason.Other -> R.string.status_prevent_gesture_exit_unavailable
            }
    }
