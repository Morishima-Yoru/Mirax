package me.trinitrix.mirax.ui.home

import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.LayerDrawable
import android.graphics.drawable.StateListDrawable
import android.text.Editable
import android.text.InputType
import android.text.Layout
import android.text.TextWatcher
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
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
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
import me.trinitrix.mirax.session.ScreenPhase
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

    internal fun drawerLabel(text: String): TextView {
        return TextView(activity).apply {
            this.text = text
            textSize = 13f
            typeface = weight(700)
            setTextColor(activity.getColor(R.color.mirax_muted))
            setPadding(dp(8), 0, dp(8), 0)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(18) }
        }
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

    internal fun choiceChip(
        label: String,
        value: String,
        selected: Boolean,
        onClick: () -> Unit,
    ): TextView {
        return TextView(activity).apply {
            text = label
            tag = value
            textSize = 16f
            minHeight = dp(52)
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(16), dp(12), dp(16), dp(12))
            isClickable = true
            isFocusable = true
            styleChip(this, selected)
            setOnClickListener { onClick() }
            clipRipple(this)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = dp(8) }
        }
    }

    internal fun restyleChoices(root: View, groupTag: String, selected: String) {
        val group = contentColumn(root).findViewWithTag<LinearLayout>(groupTag) ?: return
        for (index in 0 until group.childCount) {
            val chip = group.getChildAt(index) as? TextView ?: continue
            styleChip(chip, chip.tag == selected)
        }
    }

    internal fun styleChip(view: TextView, selected: Boolean) {
        view.setTextColor(activity.getColor(if (selected) R.color.mirax_chip_text else R.color.mirax_on_surface))
        view.background = rounded(if (selected) R.color.mirax_chip_on else R.color.mirax_chip, 14)
        view.isSelected = selected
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

    internal fun disclaimer(title: String, bodyText: String): LinearLayout {
        return LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            background = rounded(R.color.mirax_frame, 14, R.color.mirax_stroke, 1)
            setPadding(dp(18), dp(16), dp(18), dp(16))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(32) }
            addView(TextView(context).apply {
                text = title
                textSize = 13f
                typeface = weight(700)
                letterSpacing = 0.04f
                setTextColor(activity.getColor(R.color.mirax_muted))
            })
            addView(TextView(context).apply {
                text = bodyText
                textSize = 14f
                setTextColor(activity.getColor(R.color.mirax_hint))
                setLineSpacing(0f, 1.55f)
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ).apply { topMargin = dp(8) }
            })
        }
    }

    internal fun pictureDetail(snapshot: SessionSnapshot): String {
        val labels = snapshot.customModes.map { it.format() } +
            snapshot.microsoftModes.filter { it.checked }.map { it.mode.format() } +
            snapshot.standardModes.filter { it.checked }.map { it.mode.format() }
        val first = labels.firstOrNull() ?: activity.getString(R.string.custom_empty)
        val others = (labels.size - 1).coerceAtLeast(0)
        val scale = scaleLabel(snapshot.pictureScale)
        if (others == 0) {
            return "$scale · $first"
        }
        return activity.getString(R.string.picture_menu_detail, scale, first, others)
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

    internal fun buildGeneral(snapshot: SessionSnapshot): LinearLayout {
        val column = column()
        column.addView(pageTitle(activity.getString(R.string.nav_general)))
        column.addView(section(activity.getString(R.string.section_broadcast_name)))
        val name = EditText(activity).apply {
            tag = "name"
            setTextColor(activity.getColor(R.color.mirax_on_surface))
            setHintTextColor(activity.getColor(R.color.mirax_muted))
            textSize = 20f
            background = fieldLine(false)
            setPadding(0, dp(16), 0, dp(16))
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            imeOptions = EditorInfo.IME_ACTION_DONE
            hint = if (snapshot.displayNameFollowsDevice) {
                snapshot.displayNameFieldHint
            } else {
                activity.getString(R.string.section_broadcast_name)
            }
            setText(if (snapshot.displayNameFollowsDevice) "" else snapshot.displayNameOverride.orEmpty())
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
                override fun afterTextChanged(s: Editable?) {
                    val cleaned = BroadcastNameRules.sanitize(s?.toString().orEmpty())
                    if (cleaned != s?.toString()) {
                        setText(cleaned)
                        setSelection(cleaned.length)
                    }
                }
            })
            setOnFocusChangeListener { _, hasFocus ->
                background = fieldLine(hasFocus)
                if (!hasFocus && !activity.navigation.suppressBroadcastNameCommit) {
                    commitBroadcastName(this)
                }
            }
            setOnEditorActionListener { view, actionId, _ ->
                if (actionId == EditorInfo.IME_ACTION_DONE) {
                    if (activity.currentFocus === view && activity.navigation.finishEditingBeforeNavigation()) {
                        activity.navigation.render(MiraxApp.instance.session.snapshot())
                    }
                    true
                } else {
                    false
                }
            }
        }
        column.addView(name, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT,
        ))
        column.addView(section(activity.getString(R.string.section_leave_projection)))
        column.addView(switchRow(activity.getString(R.string.show_floating_ball), ballOn(snapshot)) { enabled ->
            onFloatingBall(enabled)
        }.apply { tag = "ball" })
        column.addView(jump(
            activity.getString(R.string.settings_language_title),
            languageLabel(snapshot.languagePreference),
            topDp = 36,
        ) {
            activity.navigation.openPage(Page.LANGUAGE)
        })
        val themes = StandbySettingsPanelView(activity).apply {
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
        }
        column.addView(themes, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT,
        ))
        column.addView(jump(activity.getString(R.string.standby_media_import_title), "") {
            activity.standby.launchMediaPicker()
        }.apply {
            tag = "standby-media-import"
            isEnabled = !activity.standby.mediaStaging && activity.standby.mediaEdit == null && activity.standby.mediaLease != null
        })
        column.addView(hint(activity.getString(R.string.standby_media_importing)).apply {
            tag = "standby-media-importing"
            visibility = if (activity.standby.mediaStaging) View.VISIBLE else View.GONE
        })
        column.addView(jump(activity.getString(R.string.standby_media_restore_title), "") {
            activity.standby.mediaLease?.let { MiraxApp.instance.standbyMediaOwner.clearCustomBackground(it) }
        }.apply {
            tag = "standby-media-restore"
            isEnabled = activity.standby.mediaLease != null &&
                MiraxApp.instance.standbyMediaOwner.hasCommittedCustomBackground &&
                !activity.standby.mediaStaging && activity.standby.mediaEdit == null
        })
        return column
    }

    internal fun updateGeneral(root: View, snapshot: SessionSnapshot) {
        val column = contentColumn(root)
        val name = column.findViewWithTag<EditText>("name")
        if (name != null && !name.hasFocus()) {
            name.hint = if (snapshot.displayNameFollowsDevice) {
                snapshot.displayNameFieldHint
            } else {
                activity.getString(R.string.section_broadcast_name)
            }
            val text = if (snapshot.displayNameFollowsDevice) "" else snapshot.displayNameOverride.orEmpty()
            if (name.text?.toString() != text) {
                name.setText(text)
            }
        }
        updateSwitch(column, "ball", ballOn(snapshot))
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

    private fun commitBroadcastName(field: EditText) {
        activity.navigation.render(persistBroadcastName(field))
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

    private fun renderLanguageChoice(model: StandbySettingsPanelModel) {
        val group = languageChoiceGroup ?: return
        val selected = if (languageReady) model.language.toSessionPreference().name else null
        for (index in 0 until group.childCount) {
            val chip = group.getChildAt(index) as? TextView ?: continue
            chip.isEnabled = languageReady && languageInputEnabled
            styleChip(chip, chip.tag == selected)
        }
    }

    private fun StandbyLanguage?.toSessionPreference(): LanguagePreference = when (this) {
        StandbyLanguage.TRADITIONAL_CHINESE -> LanguagePreference.TRADITIONAL_CHINESE
        StandbyLanguage.ENGLISH -> LanguagePreference.ENGLISH
        null -> LanguagePreference.FOLLOW_SYSTEM
    }

    internal fun buildLanguage(snapshot: SessionSnapshot): LinearLayout {
        val column = column()
        column.addView(pageTitle(activity.getString(R.string.settings_language_title)))
        val group = choiceStack("language")
        val options = listOf(
            LanguagePreference.FOLLOW_SYSTEM to activity.getString(R.string.language_follow_system),
            LanguagePreference.TRADITIONAL_CHINESE to activity.getString(R.string.language_traditional_chinese),
            LanguagePreference.ENGLISH to activity.getString(R.string.language_english),
        )
        for ((preference, label) in options) {
            group.addView(choiceChip(label, preference.name, preference == snapshot.languagePreference) {
                if (activity.navigation.updatingControls || !languageReady ||
                    preference == MiraxApp.instance.session.snapshot().languagePreference
                ) {
                    return@choiceChip
                }
                val choice = when (preference) {
                    LanguagePreference.TRADITIONAL_CHINESE -> StandbyLanguage.TRADITIONAL_CHINESE
                    LanguagePreference.ENGLISH -> StandbyLanguage.ENGLISH
                    LanguagePreference.FOLLOW_SYSTEM -> null
                }
                languageSubmission.submit(
                    languageSubmission.confirmed.withLanguage(choice),
                    changesLocale = true,
                ) {
                    MiraxApp.instance.standbyLanguageGateway.selectLanguage(choice)
                }
            })
        }
        languageChoiceGroup = group
        renderLanguageChoice(languageSubmission.confirmed)
        column.addView(group)
        return column
    }

    internal fun updateLanguage(root: View, snapshot: SessionSnapshot) {
        restyleChoices(root, "language", if (languageReady) snapshot.languagePreference.name else "")
    }

    /** Builds the two Picture groups from the current settings snapshot. */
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
        addSettingsRow(SettingLink(R.string.settings_scale_title, "link-scale", scaleLabel(snapshot.pictureScale), ::showScaleDialog))
        addSettingsRow(settingsSwitch(R.string.section_touch, "touch", snapshot.touchEnabled) {
            SessionAction.SetTouchEnabled(it)
        })
        addSettingsRow(settingsSwitch(R.string.control_panel_lock_orientation, "orientation-lock", snapshot.orientationLockEnabled) {
            SessionAction.SetOrientationLock(it)
        })
    }

    /** Refreshes committed values without replacing controls or an active bitrate draft. */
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

    /** A continuous link with the legacy jump's touch target and inset. */
    private inner class SettingLink(
        titleRes: Int,
        focusTag: String,
        initialDetail: String,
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
            addView(adaptiveRow({ title.textWidth() + detail.textWidth() + dp(16) }) { stacked ->
                titleParams.width = if (stacked) LayoutParams.MATCH_PARENT else 0
                titleParams.weight = if (stacked) 0f else 1f
                detailParams.marginStart = if (stacked) 0 else dp(16)
            }.apply {
                gravity = Gravity.CENTER_VERTICAL
                importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
                addView(title, titleParams)
                addView(detail, detailParams)
            }, LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))
            addView(ImageView(activity).apply {
                setImageResource(R.drawable.ic_nav_back)
                imageTintList = ColorStateList.valueOf(activity.getColor(R.color.mirax_hint))
                rotation = 180f
                importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
            }, LayoutParams(dp(24), dp(24)).apply { marginStart = dp(8) })
            updateDetail(initialDetail)
        }

        override fun getAccessibilityClassName(): CharSequence = Button::class.java.name

        fun updateDetail(value: String) {
            if (detail.text == value) return
            detail.text = value
            contentDescription = "${title.text}, $value"
            requestLayout()
        }
    }

    private fun LinearLayout.addSettingsRow(row: View) {
        addView(row)
        addView(settingsDivider())
    }

    private fun settingsSwitch(
        titleRes: Int,
        focusTag: String,
        checked: Boolean,
        action: (Boolean) -> SessionAction,
    ): MaterialSwitch = switchRow(activity.getString(titleRes), checked) { applyResolutionSetting(action(it)) }.apply {
        tag = focusTag
        setSingleLine(false)
        ellipsize = null
        gravity = Gravity.START or Gravity.CENTER_VERTICAL
        switchPadding = dp(12)
        background = settingsRowBackground()
        setPaddingRelative(dp(18), dp(12), dp(18), dp(12))
        clipRipple(this)
    }

    private fun applyResolutionSetting(action: SessionAction) {
        val session = MiraxApp.instance.session
        session.handle(action)
        persist(session)
        activity.navigation.render(session.snapshot())
    }

    private fun adaptiveRow(inlineWidth: () -> Int, onStack: (Boolean) -> Unit): LinearLayout =
        object : LinearLayout(activity) {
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

    private fun TextView.textWidth(value: CharSequence = text): Int = kotlin.math.ceil(Layout.getDesiredWidth(value, paint)).toInt()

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
            setPaddingRelative(dp(18), dp(16), dp(18), dp(12))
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

    private fun validationLabel(): TextView = hint("").apply {
        visibility = View.GONE
        accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        (layoutParams as LinearLayout.LayoutParams).topMargin = dp(6)
    }

    private fun TextView.showValidation(message: String?, invalid: Boolean = false) {
        setTextColor(activity.getColor(if (invalid) R.color.mirax_bad else R.color.mirax_hint))
        visibility = if (message == null) View.GONE else View.VISIBLE
        text = message.orEmpty()
    }

    /** Commits a valid bitrate or keeps the previous value and explains the invalid entry. */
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

    /** Builds a labelled help control whose message does not change the page layout. */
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

    private fun MaterialAlertDialogBuilder.showFrom(anchor: View) {
        val scrollY = enclosingScroll(anchor)?.scrollY ?: 0
        val anchorTag = anchor.tag as? String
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
            setOnDismissListener {
                val target = anchor.takeIf { it.isAttachedToWindow }
                    ?: anchorTag?.let { activity.binding.root.findViewWithTag<View>(it) }
                target?.doOnPreDraw { view ->
                    if (!view.isShown) return@doOnPreDraw
                    view.isFocusableInTouchMode = true
                    view.requestFocus()
                    enclosingScroll(view)?.scrollTo(0, scrollY)
                }
            }
            show()
        }
    }

    private var customDragFrom: Int? = null
    internal var modesRatio: String = "16:9"
    internal var modesSize: Pair<Int, Int>? = null

    /** Builds the custom resolution form and ordered list without resetting the draft on refresh. */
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

    private fun customHeading(): View {
        val title = activity.getString(R.string.custom_resolution)
        val heading = pageTitle(title).apply {
            id = View.generateViewId()
            isAccessibilityHeading = true
        }
        val info = settingsInfoButton(title, activity.getString(R.string.custom_help), "custom-help").apply {
            id = View.generateViewId()
        }
        return ConstraintLayout(activity).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
                .apply { bottomMargin = dp(12) }
            addView(heading, ConstraintLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                startToStart = ConstraintLayout.LayoutParams.PARENT_ID
                endToStart = info.id
                topToTop = ConstraintLayout.LayoutParams.PARENT_ID
                bottomToBottom = ConstraintLayout.LayoutParams.PARENT_ID
                constrainedWidth = true
                horizontalChainStyle = ConstraintLayout.LayoutParams.CHAIN_PACKED
                horizontalBias = 0f
            })
            addView(info, ConstraintLayout.LayoutParams(dp(48), dp(48)).apply {
                startToEnd = heading.id
                endToEnd = ConstraintLayout.LayoutParams.PARENT_ID
                topToTop = ConstraintLayout.LayoutParams.PARENT_ID
                bottomToBottom = ConstraintLayout.LayoutParams.PARENT_ID
            })
        }
    }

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

    /** Reuses rows by mode identity and reorders only views that need to move. */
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

    /** A movable row with touch drag and explicit keyboard and accessibility actions. */
    private inner class CustomModeRow(private val list: LinearLayout, val mode: VideoMode) : LinearLayout(activity) {
        private val name = TextView(activity).apply {
            textSize = 16f
            setTextColor(activity.getColor(R.color.mirax_on_surface))
        }
        private val preferred = hint(activity.getString(R.string.custom_preferred)).apply { visibility = View.GONE }
        private val up = orderControl(R.drawable.ic_nav_back, R.string.custom_up, 90f)
        private val down = orderControl(R.drawable.ic_nav_back, R.string.custom_down, -90f)
        private val remove = orderControl(R.drawable.ic_nav_close, R.string.custom_remove)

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

        private fun move(delta: Int, control: View, alternate: View) {
            val index = list.indexOfChild(this)
            if (index < 0 || index + delta !in 0 until list.childCount) return
            val hadFocus = control.isFocused
            applyResolutionSetting(SessionAction.MoveCustomMode(index, index + delta))
            if (hadFocus) (control.takeIf { it.isEnabled } ?: alternate).requestFocus()
        }

        private fun orderControl(icon: Int, labelRes: Int, angle: Float = 0f): ImageButton = ImageButton(activity).apply {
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

    private fun paintCustomDrag(list: LinearLayout, over: Int?) {
        for (childIndex in 0 until list.childCount) {
            list.getChildAt(childIndex).background = when (childIndex) {
                customDragFrom -> rounded(R.color.mirax_chip_on, 8)
                over -> rounded(android.R.color.transparent, 8, R.color.mirax_accent, 2)
                else -> null
            }
        }
    }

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

    /** @return The standard size list for the current ratio and bitrate cap. */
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

    /** @return Whether the stored size still has a visible rate in the selected ratio. */
    internal fun hasSelectedSize(snapshot: SessionSnapshot): Boolean = selectedRates(snapshot).isNotEmpty()

    /** @return The refresh rate checklist for the selected standard size. */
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

    private fun modeGroups(snapshot: SessionSnapshot): List<StandardModeGroups.Group> {
        val standard = StandardModeGroups.groups(snapshot.standardModes)
        val microsoft = snapshot.microsoftModes.sortedWith(
            compareByDescending<StandardModeRow> { it.mode.width }.thenByDescending { it.mode.refreshHz },
        )
        return if (microsoft.isEmpty()) standard else standard + StandardModeGroups.Group("3:2", microsoft)
    }

    private fun selectedRates(snapshot: SessionSnapshot): List<StandardModeRow> {
        val (width, height) = modesSize ?: return emptyList()
        return modeGroups(snapshot).firstOrNull { it.label == modesRatio }?.rows.orEmpty()
            .filter { it.mode.width == width && it.mode.height == height }
    }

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
            tag = size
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
            setOnClickListener {
                val session = MiraxApp.instance.session
                session.handle(action(isChecked))
                persist(session)
                activity.navigation.render(session.snapshot())
            }
        })
        addView(settingsDivider())
    }

    private fun settingsRowBackground(current: Boolean = false): StateListDrawable {
        val fill = if (current) R.color.mirax_chip_on else android.R.color.transparent
        return StateListDrawable().apply {
            addState(intArrayOf(android.R.attr.state_focused), rounded(fill, 8, R.color.mirax_link, 2))
            addState(intArrayOf(), rounded(fill, 8))
        }
    }

    private fun settingsDivider(): View = View(activity).apply {
        setBackgroundColor(activity.getColor(R.color.mirax_stroke))
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(1))
    }

    private val isDebuggable: Boolean
        get() = (activity.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0

    internal fun buildAdvanced(snapshot: SessionSnapshot): LinearLayout {
        val column = column()
        column.addView(pageTitle(activity.getString(R.string.nav_advanced)))
        column.addView(section(activity.getString(R.string.control_panel_entry_title)))
        val entryChoices = choiceStack("control-panel-entry")
        val entries = listOf(
            ControlPanelEntry.FLOATING_BUTTON to activity.getString(R.string.control_panel_entry_button),
            ControlPanelEntry.VOLUME_KEYS to activity.getString(R.string.control_panel_entry_volume),
        )
        for ((entry, label) in entries) {
            entryChoices.addView(choiceChip(label, entry.name, entry == snapshot.controlPanelEntry) {
                if (activity.navigation.updatingControls || entry == MiraxApp.instance.session.snapshot().controlPanelEntry) {
                    return@choiceChip
                }
                activity.navigation.render(SessionHost.setControlPanelEntry(activity, entry))
            })
        }
        column.addView(entryChoices)
        column.addView(hint(activity.getString(R.string.control_panel_entry_setting_hint)).apply {
            (layoutParams as LinearLayout.LayoutParams).topMargin = dp(8)
        })
        column.addView(switchRow(activity.getString(R.string.debug_messages), snapshot.showDebugMessages) { enabled ->
            val session = MiraxApp.instance.session
            session.handle(SessionAction.SetShowDebugMessages(enabled))
            persist(session)
            activity.navigation.render(session.snapshot())
        }.apply {
            tag = "debug"
            (layoutParams as LinearLayout.LayoutParams).topMargin = dp(28)
        })
        val cutoutHint = hint(activity.getString(R.string.camera_cutout_affects_layout_hint)).apply {
            tag = "cutout-hint"
            visibility = View.GONE
            (layoutParams as LinearLayout.LayoutParams).topMargin = dp(8)
        }
        column.addView(LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            tag = "cutout-row"
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(8) }
            val cutoutSwitch = switchRow(
                activity.getString(R.string.camera_cutout_affects_layout),
                snapshot.cameraCutoutAffectsLayout,
            ) { enabled ->
                val session = MiraxApp.instance.session
                session.handle(SessionAction.SetCameraCutoutAffectsLayout(enabled))
                persist(session)
                activity.navigation.render(session.snapshot())
                activity.navigation.refreshDashboardInsets()
            }.apply {
                tag = "cutout"
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            }
            addView(cutoutSwitch)
            addView(infoToggle(
                "cutout-info",
                cutoutHint,
                R.string.cutout_info_label,
                R.string.cutout_info_expanded,
                R.string.cutout_info_collapsed,
            ).apply {
                (layoutParams as LinearLayout.LayoutParams).apply {
                    marginStart = dp(8)
                    gravity = Gravity.CENTER_VERTICAL
                }
            })
        })
        column.addView(cutoutHint)
        column.addView(switchRow(
            activity.getString(R.string.prevent_gesture_exit),
            snapshot.preventGestureExit,
        ) { enabled ->
            activity.navigation.render(SessionHost.setPreventGestureExit(activity, enabled))
        }.apply {
            tag = "prevent-gesture-exit"
            (layoutParams as LinearLayout.LayoutParams).topMargin = dp(28)
        })
        column.addView(hint(preventGestureExitStatusText(snapshot)).apply {
            tag = "prevent-gesture-exit-status"
            (layoutParams as LinearLayout.LayoutParams).topMargin = dp(8)
        })
        // Debug builds add their entry below the gesture-exit section through the
        // build-type view; release renders an empty placeholder instead.
        column.addView(extraAdvancedEntry(snapshot))
        val autoStopTitle = section(activity.getString(R.string.broadcast_auto_stop)).apply {
            (layoutParams as LinearLayout.LayoutParams).topMargin = dp(28)
            layoutParams.width = 0
            (layoutParams as LinearLayout.LayoutParams).weight = 1f
        }
        val autoStopHint = hint(activity.getString(R.string.broadcast_auto_stop_hint)).apply {
            tag = "auto-stop-hint"
            visibility = View.GONE
            (layoutParams as LinearLayout.LayoutParams).topMargin = dp(8)
        }
        val autoStopInfo = infoToggle(
            "auto-stop-info",
            autoStopHint,
            R.string.auto_stop_info_label,
            R.string.auto_stop_info_expanded,
            R.string.auto_stop_info_collapsed,
        )
        column.addView(LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(autoStopTitle)
            addView(autoStopInfo)
        })
        column.addView(autoStopRow(snapshot.broadcastAutoStopMinutes))
        column.addView(autoStopHint)
        return column
    }

    internal fun updateAdvanced(root: View, snapshot: SessionSnapshot) {
        updateSwitch(root, "debug", snapshot.showDebugMessages)
        updateSwitch(root, "cutout", snapshot.cameraCutoutAffectsLayout)
        updateSwitch(root, "prevent-gesture-exit", snapshot.preventGestureExit)
        contentColumn(root).findViewWithTag<TextView>("prevent-gesture-exit-status")?.text =
            preventGestureExitStatusText(snapshot)
        updateExtraAdvancedEntry(root, snapshot)
        restyleChoices(root, "control-panel-entry", snapshot.controlPanelEntry.name)
        contentColumn(root).findViewWithTag<TextView>("auto-stop")?.apply {
            text = formatAutoStop(snapshot.broadcastAutoStopMinutes)
            contentDescription = autoStopDescription(snapshot.broadcastAutoStopMinutes)
        }
    }

    /**
     * Build the Advanced-page extra entry for this build type.
     *
     * Debug renders its entry button; release renders an empty placeholder
     * with no control, label or navigation.
     *
     * @param snapshot current session state for the initial entry state.
     * @return the build-type entry view.
     */
    private fun extraAdvancedEntry(snapshot: SessionSnapshot): View =
        ExtraAdvancedEntryView.build(activity, snapshot)

    /**
     * Refresh the build-type extra entry.
     *
     * @param root Advanced page root holding the entry.
     * @param snapshot current session state.
     */
    private fun updateExtraAdvancedEntry(root: View, snapshot: SessionSnapshot) =
        ExtraAdvancedEntryView.update(root, snapshot)

    private fun autoStopRow(minutes: Int): LinearLayout {
        return LinearLayout(activity).apply {
            tag = "auto-stop-row"
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            val minus = stepButton("−", R.string.broadcast_auto_stop_decrease) { changeAutoStopMinutes(-1) }
            addView(minus)
            setStepperRepeat(minus, -1)
            addView(TextView(context).apply {
                tag = "auto-stop"
                text = formatAutoStop(minutes)
                contentDescription = autoStopDescription(minutes)
                textSize = 18f
                gravity = Gravity.CENTER
                setTextColor(activity.getColor(R.color.mirax_on_surface))
                isFocusable = true
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            })
            val plus = stepButton("+", R.string.broadcast_auto_stop_increase) { changeAutoStopMinutes(1) }
            addView(plus)
            setStepperRepeat(plus, 1)
        }
    }

    private fun stepButton(label: String, labelRes: Int, onClick: () -> Unit): TextView {
        return TextView(activity).apply {
            text = label
            contentDescription = activity.getString(labelRes)
            textSize = 22f
            gravity = Gravity.CENTER
            setTextColor(activity.getColor(R.color.mirax_on_surface))
            background = rounded(R.color.mirax_chip, 16)
            isClickable = true
            isFocusable = true
            minHeight = dp(48)
            minimumWidth = dp(48)
            setOnClickListener { onClick() }
            clipRipple(this)
            layoutParams = LinearLayout.LayoutParams(dp(56), dp(48))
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

    private fun autoStopDescription(minutes: Int): String {
        return "${formatAutoStop(minutes)}. ${activity.getString(R.string.broadcast_auto_stop_adjust_hint)}"
    }

    private fun infoToggle(
        tagValue: String,
        hintView: TextView,
        labelRes: Int,
        expandedRes: Int,
        collapsedRes: Int,
    ): TextView {
        return TextView(activity).apply {
            tag = tagValue
            text = "ⓘ"
            textSize = 20f
            gravity = Gravity.CENTER
            minHeight = dp(48)
            minimumWidth = dp(48)
            setPadding(dp(8), dp(8), dp(8), dp(8))
            setTextColor(activity.getColor(R.color.mirax_muted))
            background = rounded(R.color.mirax_chip, 16)
            isClickable = true
            isFocusable = true
            contentDescription = activity.getString(labelRes)
            setOnClickListener {
                val nowVisible = hintView.visibility != View.VISIBLE
                hintView.visibility = if (nowVisible) View.VISIBLE else View.GONE
                isSelected = nowVisible
                stateDescription = activity.getString(if (nowVisible) expandedRes else collapsedRes)
            }
            isSelected = false
            stateDescription = activity.getString(collapsedRes)
            clipRipple(this)
            layoutParams = LinearLayout.LayoutParams(dp(48), dp(48))
        }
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

    /** Exact drawer inputs; the configuration is copied rather than retained from Resources. */
    private data class DrawerSignature(
        val content: List<String>,
        val selected: List<Boolean>,
        val configuration: Configuration,
        val density: Float,
        val direction: Int,
        val palette: List<Int>,
        val rippleStyle: List<DrawerStyleValue>,
    )

    /** Resolved theme values, without Drawable or mutable Theme identity in equality. */
    private data class DrawerStyleValue(
        val resolved: Boolean,
        val valueType: Int,
        val resourceId: Int,
        val data: Int,
    )

    /**
     * @param snapshot Current session data used by the unchanged drawer builders.
     * @return Exact content, ancestor-aware selection, and resolved rendering inputs.
     */
    private fun drawerSignature(snapshot: SessionSnapshot): DrawerSignature = DrawerSignature(
        content = listOf(
            activity.getString(R.string.nav_standby), activity.standby.dashboardTitle(snapshot),
            activity.getString(R.string.nav_dashboard_legacy), activity.standby.dashboardTitle(snapshot),
            activity.getString(R.string.history_title), historyCount(snapshot),
            activity.getString(R.string.nav_settings),
            activity.getString(R.string.nav_general), snapshot.effectiveBroadcastName,
            activity.getString(R.string.nav_picture), pictureDetail(snapshot),
            activity.getString(R.string.nav_advanced), "",
            activity.getString(R.string.nav_about_group),
            activity.getString(R.string.nav_about), versionName(),
        ),
        selected = listOf(Page.STANDBY, Page.HISTORY, Page.GENERAL,
            Page.PICTURE, Page.ADVANCED, Page.ABOUT).map(::menuSelected),
        configuration = Configuration(activity.resources.configuration),
        density = activity.resources.displayMetrics.density,
        direction = activity.binding.drawerBody.layoutDirection,
        palette = listOf(R.color.mirax_chip_on, R.color.mirax_chip, R.color.mirax_on_surface,
            R.color.mirax_hint, R.color.mirax_muted).map { activity.getColor(it) },
        rippleStyle = listOf(android.R.attr.selectableItemBackground,
            android.R.attr.colorControlHighlight, androidx.appcompat.R.attr.colorControlHighlight).map { attribute ->
            val value = TypedValue()
            val resolved = activity.theme.resolveAttribute(attribute, value, true)
            DrawerStyleValue(resolved, value.type, value.resourceId, value.data)
        },
    )

    /** @param snapshot Current drawer content; changed inputs rebuild immediately, even with focus. */
    internal fun renderDrawer(snapshot: SessionSnapshot) {
        val drawer = activity.binding.drawerBody
        val signature = drawerSignature(snapshot)
        if (drawer.getTag(R.id.page_signature) == signature) return
        drawer.setTag(R.id.page_signature, null)
        drawer.removeAllViews()
        drawer.addView(menuCard(Page.STANDBY, activity.getString(R.string.nav_standby), activity.standby.dashboardTitle(snapshot), topDp = 0))
        drawer.addView(menuCard(Page.HISTORY, activity.getString(R.string.history_title), historyCount(snapshot)))
        drawer.addView(drawerLabel(activity.getString(R.string.nav_settings)))
        drawer.addView(menuCard(Page.GENERAL, activity.getString(R.string.nav_general), snapshot.effectiveBroadcastName))
        drawer.addView(menuCard(Page.PICTURE, activity.getString(R.string.nav_picture), pictureDetail(snapshot)))
        drawer.addView(menuCard(Page.ADVANCED, activity.getString(R.string.nav_advanced), ""))
        drawer.addView(drawerLabel(activity.getString(R.string.nav_about_group)))
        drawer.addView(menuCard(Page.ABOUT, activity.getString(R.string.nav_about), versionName()))
        drawer.setTag(R.id.page_signature, signature)
    }

    private fun menuSelected(target: Page): Boolean {
        if (target == Page.STANDBY || target == Page.DASHBOARD) {
            return activity.navigation.page == target
        }
        var cursor: Page? = activity.navigation.page
        while (cursor != null) {
            if (cursor == target) {
                return true
            }
            cursor = activity.navigation.parentOf(cursor)
        }
        return false
    }

    private fun menuCard(target: Page, label: String, detail: String, topDp: Int = 12): LinearLayout {
        val selected = menuSelected(target)
        val isHome = target == Page.STANDBY || target == Page.DASHBOARD
        return LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(20), dp(18), dp(20))
            background = rounded(if (selected) R.color.mirax_chip_on else R.color.mirax_chip, 16)
            isClickable = true
            isFocusable = true
            isSelected = selected
            contentDescription = if (detail.isEmpty()) label else "$label, $detail"
            setOnClickListener { if (isHome) activity.navigation.openHome(target) else activity.navigation.openPage(target) }
            clipRipple(this)
            addView(TextView(context).apply {
                text = label
                textSize = 18f
                typeface = weight(650)
                setTextColor(activity.getColor(R.color.mirax_on_surface))
            })
            if (detail.isNotEmpty()) {
                addView(TextView(context).apply {
                    text = detail
                    textSize = 14f
                    setTextColor(activity.getColor(R.color.mirax_hint))
                    setLineSpacing(0f, 1.4f)
                    setPadding(0, dp(6), 0, 0)
                })
            }
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(topDp) }
        }
    }

    /** Reads actual runtime protection state or falls back to preference state when not projecting. */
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
     * Formats localized status text for Advanced settings.
     * Preserves static explanation and appends active/paused/unavailable reason when turned on.
     */
    private fun preventGestureExitStatusText(snapshot: SessionSnapshot): String {
        val state = currentGestureProtectionState(snapshot)
        val explanation = activity.getString(R.string.prevent_gesture_exit_hint)
        if (state is PictureGestureProtection.ProductState.Off) {
            return explanation
        }
        val status = activity.getString(protectionStatusStringRes(state))
        return "$status\n\n$explanation"
    }

    /** Computes compact signature for change detection on the Advanced page. */
    internal fun preventGestureExitStatusSignature(snapshot: SessionSnapshot): String {
        return currentGestureProtectionState(snapshot).statusSignature()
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
