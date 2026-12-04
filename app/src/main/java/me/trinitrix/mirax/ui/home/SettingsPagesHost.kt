package me.trinitrix.mirax.ui.home

import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.LayerDrawable
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.util.Log
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.ViewOutlineProvider
import android.view.MotionEvent
import android.view.ViewConfiguration
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.core.view.ViewCompat
import androidx.lifecycle.lifecycleScope
import com.google.android.material.button.MaterialButton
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
import me.trinitrix.mirax.session.ScreenPhase
import me.trinitrix.mirax.session.SessionAction
import me.trinitrix.mirax.session.SessionSnapshot
import me.trinitrix.mirax.session.StandardModeGroups
import me.trinitrix.mirax.session.StandardModeRow
import me.trinitrix.mirax.session.StandardVideoModes
import me.trinitrix.mirax.host.SessionPlatformBinding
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

    internal fun buildPicture(snapshot: SessionSnapshot): LinearLayout {
        val column = column()
        column.addView(pageTitle(activity.getString(R.string.nav_picture)))
        column.addView(jump(activity.getString(R.string.custom_resolution), customSummary(snapshot), topDp = 8) {
            activity.navigation.openPage(Page.CUSTOM)
        })
        column.addView(jump(activity.getString(R.string.standard_modes_label), modesSummary(snapshot)) {
            activity.navigation.openPage(Page.MODES)
        })
        column.addView(jump(activity.getString(R.string.settings_scale_title), scaleLabel(snapshot.pictureScale)) {
            activity.navigation.openPage(Page.SCALE)
        })
        column.addView(switchRow(activity.getString(R.string.section_touch), snapshot.touchEnabled) { enabled ->
            val session = MiraxApp.instance.session
            session.handle(SessionAction.SetTouchEnabled(enabled))
            persist(session)
            activity.navigation.render(session.snapshot())
        }.apply { tag = "touch" })
        column.addView(switchRow(activity.getString(R.string.control_panel_lock_orientation), snapshot.orientationLockEnabled) { enabled ->
            val session = MiraxApp.instance.session
            session.handle(SessionAction.SetOrientationLock(enabled))
            persist(session)
            activity.navigation.render(session.snapshot())
        }.apply { tag = "orientation-lock" })
        column.addView(section(activity.getString(R.string.max_video_bitrate)).apply {
            (layoutParams as LinearLayout.LayoutParams).topMargin = dp(28)
        })
        column.addView(maxBitrateRow(snapshot.maxVideoBitrateBps))
        column.addView(hint(activity.getString(R.string.max_video_bitrate_hint)).apply {
            (layoutParams as LinearLayout.LayoutParams).topMargin = dp(8)
        })
        return column
    }

    internal fun updatePicture(root: View, snapshot: SessionSnapshot) {
        updateSwitch(root, "touch", snapshot.touchEnabled)
        updateSwitch(root, "orientation-lock", snapshot.orientationLockEnabled)
        val field = contentColumn(root).findViewWithTag<EditText>("max-bitrate") ?: return
        if (field.hasFocus()) {
            return
        }
        val text = StandardVideoModes.maxBitrateKbps(snapshot.maxVideoBitrateBps).toString()
        if (field.text?.toString() != text) {
            field.setText(text)
        }
    }

    private fun maxBitrateRow(bps: Long): LinearLayout {
        val field = EditText(activity).apply {
            tag = "max-bitrate"
            setText(StandardVideoModes.maxBitrateKbps(bps).toString())
            setTextColor(activity.getColor(R.color.mirax_on_surface))
            setHintTextColor(activity.getColor(R.color.mirax_muted))
            textSize = 20f
            background = fieldLine(false)
            setPadding(0, dp(16), 0, dp(16))
            inputType = InputType.TYPE_CLASS_NUMBER
            imeOptions = EditorInfo.IME_ACTION_DONE
            contentDescription = activity.getString(R.string.max_video_bitrate)
            setOnFocusChangeListener { _, hasFocus ->
                background = fieldLine(hasFocus)
                if (!hasFocus && !activity.navigation.suppressMaxBitrateCommit) {
                    commitMaxBitrate(this)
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
        return LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(
                field,
                LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f),
            )
            addView(TextView(context).apply {
                text = activity.getString(R.string.max_video_bitrate_unit)
                textSize = 16f
                setTextColor(activity.getColor(R.color.mirax_muted))
                setPadding(dp(12), 0, 0, 0)
            })
        }
    }

    internal fun persistMaxBitrate(field: EditText): SessionSnapshot {
        val typed = field.text?.toString()?.trim().orEmpty()
        val kbps = typed.toIntOrNull()
        val session = MiraxApp.instance.session
        val bps = if (kbps == null) {
            session.snapshot().maxVideoBitrateBps
        } else {
            StandardVideoModes.maxBitrateBpsFromKbps(kbps)
        }
        session.handle(SessionAction.SetMaxVideoBitrateBps(bps))
        val applied = session.snapshot().maxVideoBitrateBps
        val shown = StandardVideoModes.maxBitrateKbps(applied).toString()
        if (field.text?.toString() != shown) {
            field.setText(shown)
            field.setSelection(shown.length)
        }
        return SessionHost.commit(activity)
    }

    private fun commitMaxBitrate(field: EditText) {
        activity.navigation.render(persistMaxBitrate(field))
    }

    private var customDragFrom: Int? = null
    private var modesRatio: String = "16:9"
    private var modesSize: Pair<Int, Int>? = null

    private data class ModeSize(
        val width: Int,
        val height: Int,
        val rows: List<me.trinitrix.mirax.session.StandardModeRow>,
    )

    internal fun buildCustom(snapshot: SessionSnapshot): LinearLayout {
        val column = column()
        column.addView(pageTitle(activity.getString(R.string.custom_resolution)))
        column.addView(hint(activity.getString(R.string.custom_resolution_body)))
        column.addView(switchRow(activity.getString(R.string.auto_wm_size), snapshot.autoAddWmSizeOnConnect) { enabled ->
            val session = MiraxApp.instance.session
            session.handle(SessionAction.SetAutoAddWmSizeOnConnect(enabled))
            persist(session)
            activity.navigation.render(session.snapshot())
        }.apply { tag = "auto-wm" })
        column.addView(hint(activity.getString(R.string.auto_wm_size_hint)))
        column.addView(section(activity.getString(R.string.custom_new)))
        val width = numberField(activity.getString(R.string.custom_width)).apply { tag = "w" }
        val height = numberField(activity.getString(R.string.custom_height)).apply { tag = "h" }
        val refresh = numberField(activity.getString(R.string.custom_refresh)).apply { tag = "hz" }
        val fields = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            addView(labeledField(activity.getString(R.string.custom_width), width), weightedField(endGap = true))
            addView(labeledField(activity.getString(R.string.custom_height), height), weightedField(endGap = true))
            addView(labeledField(activity.getString(R.string.custom_refresh), refresh), weightedField(endGap = false))
        }
        column.addView(fields)
        column.addView(linkButton(activity.getString(R.string.custom_add)) {
            addCustomFrom(width, height, refresh)
        })
        column.addView(section(activity.getString(R.string.custom_order)).apply { tag = "custom-order" })
        column.addView(hint(activity.getString(R.string.custom_drag_hint)).apply { tag = "custom-drag-hint" })
        column.addView(LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            tag = "custom-list"
        })
        column.addView(hint(activity.getString(R.string.custom_list_empty)).apply {
            tag = "custom-empty-label"
            (layoutParams as LinearLayout.LayoutParams).topMargin = dp(24)
        })
        column.addView(disclaimer(
            activity.getString(R.string.custom_disclaimer_title),
            activity.getString(R.string.custom_disclaimer_body),
        ))
        updateCustomList(column, snapshot)
        return column
    }

    private fun addCustomFrom(width: EditText, height: EditText, refresh: EditText) {
        val w = width.text?.toString()?.trim()?.toIntOrNull()
        val h = height.text?.toString()?.trim()?.toIntOrNull()
        val hz = refresh.text?.toString()?.trim()?.toIntOrNull()
        if (w == null || h == null || hz == null || w <= 0 || h <= 0 || hz <= 0) {
            return
        }
        val session = MiraxApp.instance.session
        session.handle(SessionAction.AddCustomMode(w, h, hz))
        persist(session)
        width.setText("")
        height.setText("")
        refresh.setText("")
        activity.navigation.render(session.snapshot())
    }

    internal fun updateCustomList(root: View, snapshot: SessionSnapshot) {
        val column = contentColumn(root)
        val list = column.findViewWithTag<LinearLayout>("custom-list") ?: return
        val hasRows = snapshot.customModes.isNotEmpty()
        column.findViewWithTag<View>("custom-order")?.visibility = if (hasRows) View.VISIBLE else View.GONE
        column.findViewWithTag<View>("custom-drag-hint")?.visibility = if (hasRows) View.VISIBLE else View.GONE
        column.findViewWithTag<View>("custom-empty-label")?.visibility = if (hasRows) View.GONE else View.VISIBLE
        list.removeAllViews()
        if (!hasRows) {
            customDragFrom = null
            return
        }
        snapshot.customModes.forEachIndexed { index, mode ->
            list.addView(customModeRow(list, index, mode.format()) {
                val session = MiraxApp.instance.session
                session.handle(SessionAction.RemoveCustomMode(mode))
                persist(session)
                activity.navigation.render(session.snapshot())
            })
        }
    }

    private fun customModeRow(
        list: LinearLayout,
        index: Int,
        label: String,
        onRemove: () -> Unit,
    ): LinearLayout {
        val row = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = rounded(R.color.mirax_chip, 14)
            setPadding(dp(10), dp(10), dp(10), dp(10))
            minimumHeight = dp(52)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(10) }
        }
        val handle = ImageButton(activity).apply {
            setImageResource(R.drawable.ic_nav_menu)
            scaleType = ImageView.ScaleType.CENTER_INSIDE
            background = rounded(R.color.mirax_chip, 10)
            contentDescription = activity.getString(R.string.custom_drag_handle)
            minimumWidth = 0
            minimumHeight = 0
            setPadding(dp(12), dp(12), dp(12), dp(12))
            layoutParams = LinearLayout.LayoutParams(dp(44), dp(44))
        }
        attachCustomDrag(handle, list, index)
        row.addView(handle)
        row.addView(TextView(activity).apply {
            text = label
            textSize = 16f
            setTextColor(activity.getColor(R.color.mirax_on_surface))
            setPadding(dp(10), 0, dp(10), 0)
        }, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        row.addView(TextView(activity).apply {
            text = activity.getString(R.string.custom_remove)
            textSize = 14f
            typeface = weight(700)
            setTextColor(activity.getColor(R.color.mirax_link))
            gravity = Gravity.CENTER
            minHeight = dp(48)
            minWidth = dp(48)
            isClickable = true
            isFocusable = true
            setOnClickListener { onRemove() }
        })
        ViewCompat.addAccessibilityAction(row, activity.getString(R.string.custom_up)) { _, _ ->
            moveCustom(index, index - 1)
            true
        }
        ViewCompat.addAccessibilityAction(row, activity.getString(R.string.custom_down)) { _, _ ->
            moveCustom(index, index + 1)
            true
        }
        return row
    }

    private fun attachCustomDrag(handle: View, list: LinearLayout, index: Int) {
        handle.setOnTouchListener { view, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    customDragFrom = index
                    var parent = view.parent
                    while (parent != null) {
                        parent.requestDisallowInterceptTouchEvent(true)
                        parent = parent.parent
                    }
                    paintCustomDrag(list, index)
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val over = rowIndexAt(list, event.rawY)
                    if (over != null) {
                        paintCustomDrag(list, over)
                    }
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    val from = customDragFrom
                    val over = if (event.actionMasked == MotionEvent.ACTION_UP) {
                        rowIndexAt(list, event.rawY)
                    } else {
                        from
                    }
                    customDragFrom = null
                    if (event.actionMasked == MotionEvent.ACTION_UP && from != null && over != null && from != over) {
                        moveCustom(from, over)
                    } else {
                        paintCustomDrag(list, null)
                    }
                    true
                }
                else -> false
            }
        }
    }

    private fun paintCustomDrag(list: LinearLayout, over: Int?) {
        val from = customDragFrom
        for (childIndex in 0 until list.childCount) {
            val row = list.getChildAt(childIndex)
            val dragging = from == childIndex
            val targeted = over != null && over == childIndex && !dragging
            row.alpha = if (dragging) 0.78f else 1f
            row.background = rounded(
                if (dragging) R.color.mirax_chip_on else R.color.mirax_chip,
                14,
                if (targeted) R.color.mirax_accent else 0,
                2,
            )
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

    private fun moveCustom(from: Int, to: Int) {
        val session = MiraxApp.instance.session
        session.handle(SessionAction.MoveCustomMode(from, to))
        persist(session)
        activity.navigation.render(session.snapshot())
    }

    internal fun buildModes(snapshot: SessionSnapshot): LinearLayout {
        val column = column()
        column.addView(pageTitle(activity.getString(R.string.standard_modes_label)))
        val frame = framed().apply { tag = "modes" }
        val tabs = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            tag = "mode-tabs"
        }
        frame.addView(tabs)
        val body = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            tag = "mode-body"
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            )
        }
        val scroller = ScrollView(activity).apply {
            tag = "mode-scroll"
            isFillViewport = true
            isNestedScrollingEnabled = true
            addView(body)
        }
        frame.addView(scroller, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            0,
            1f,
        ))
        column.addView(frame, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT,
        ))
        frame.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> fitModesFrame(frame) }
        updateModes(column, snapshot)
        return column
    }

    internal fun updateModes(root: View, snapshot: SessionSnapshot) {
        val column = contentColumn(root)
        val frame = column.findViewWithTag<LinearLayout>("modes") ?: return
        val tabs = frame.findViewWithTag<LinearLayout>("mode-tabs") ?: return
        val body = frame.findViewWithTag<LinearLayout>("mode-body") ?: return
        val microsoftRows = snapshot.microsoftModes.sortedWith(
            compareByDescending<StandardModeRow> { it.mode.width }.thenByDescending { it.mode.refreshHz },
        )
        val groups = StandardModeGroups.groups(snapshot.standardModes) + listOfNotNull(
            microsoftRows.takeIf { it.isNotEmpty() }?.let { StandardModeGroups.Group("3:2", it) },
        )
        if (groups.none { it.label == modesRatio }) {
            modesRatio = groups.firstOrNull()?.label ?: "16:9"
        }
        val group = groups.firstOrNull { it.label == modesRatio }
        val sizes = group?.let { sizesOf(it.rows) }.orEmpty()
        val openSize = modesSize?.takeIf { size -> sizes.any { it.width == size.first && it.height == size.second } }
        modesSize = openSize
        tabs.removeAllViews()
        groups.forEachIndexed { index, item ->
            tabs.addView(ratioTab(item.label, item.label == modesRatio, index == groups.lastIndex) {
                if (modesRatio != item.label) {
                    modesRatio = item.label
                    modesSize = null
                    updateModes(column, snapshot)
                }
            })
        }
        body.removeAllViews()
        if (group == null) {
            return
        }
        if (group.label == "3:2") {
            body.addView(hint(activity.getString(R.string.microsoft_modes_hint)))
        }
        if (openSize == null) {
            sizes.forEachIndexed { index, size ->
                body.addView(modeSizeRow(size, index == 0) {
                    modesSize = size.width to size.height
                    updateModes(column, snapshot)
                })
            }
            return
        }
        val size = sizes.first { it.width == openSize.first && it.height == openSize.second }
        body.addView(modeDepthHeader("${size.width}×${size.height}") {
            modesSize = null
            updateModes(column, snapshot)
        })
        if (size.rows.size > 1) {
            val allChecked = size.rows.all { it.checked }
            body.addView(
                choiceChip(
                    activity.getString(R.string.modes_all_refresh_rates),
                    "all-refresh",
                    allChecked,
                ) {
                    val session = MiraxApp.instance.session
                    session.handle(
                        SessionAction.SetStandardModesChecked(
                            modes = size.rows.map { it.mode },
                            checked = !allChecked,
                        ),
                    )
                    persist(session)
                    activity.navigation.render(session.snapshot())
                },
            )
        }
        size.rows.forEachIndexed { index, row ->
            val chip = choiceChip("${row.mode.refreshHz} Hz", row.mode.format(), row.checked) {
                val session = MiraxApp.instance.session
                session.handle(SessionAction.SetStandardModeChecked(row.mode, !row.checked))
                persist(session)
                activity.navigation.render(session.snapshot())
            }
            if (index == size.rows.lastIndex) {
                (chip.layoutParams as LinearLayout.LayoutParams).bottomMargin = 0
            }
            body.addView(chip)
        }
    }

    private fun sizesOf(rows: List<me.trinitrix.mirax.session.StandardModeRow>): List<ModeSize> {
        val ordered = ArrayList<ModeSize>()
        for (row in rows) {
            val last = ordered.lastOrNull()
            if (last != null && last.width == row.mode.width && last.height == row.mode.height) {
                ordered[ordered.lastIndex] = last.copy(rows = last.rows + row)
            } else {
                ordered.add(ModeSize(row.mode.width, row.mode.height, listOf(row)))
            }
        }
        return ordered
    }

    private fun ratioTab(label: String, selected: Boolean, last: Boolean, onClick: () -> Unit): LinearLayout {
        return LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            minimumHeight = dp(44)
            isClickable = true
            isFocusable = true
            isSelected = selected
            contentDescription = label
            setOnClickListener { onClick() }
            clipRipple(this)
            addView(TextView(context).apply {
                text = label
                textSize = 15f
                gravity = Gravity.CENTER
                typeface = weight(if (selected) 700 else 500)
                setTextColor(activity.getColor(if (selected) R.color.mirax_on_surface else R.color.mirax_hint))
                setPadding(dp(4), dp(8), dp(4), dp(8))
            })
            addView(View(context).apply {
                setBackgroundColor(activity.getColor(if (selected) R.color.mirax_accent else android.R.color.transparent))
            }, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(2)))
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = if (last) 0 else dp(8)
                bottomMargin = dp(16)
            }
        }
    }

    private fun modeSizeRow(size: ModeSize, first: Boolean, onClick: () -> Unit): LinearLayout {
        val checked = size.rows.count { it.checked }
        val rates = size.rows.joinToString(" · ") { "${it.mode.refreshHz}" } + " Hz"
        return LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(56)
            setPadding(dp(16), dp(12), dp(16), dp(12))
            background = rounded(if (checked > 0) R.color.mirax_chip_on else R.color.mirax_chip, 14)
            isClickable = true
            isFocusable = true
            isSelected = checked > 0
            contentDescription = "${size.width}×${size.height}, $rates"
            setOnClickListener { onClick() }
            clipRipple(this)
            addView(TextView(context).apply {
                text = "${size.width}×${size.height}"
                textSize = 16f
                typeface = weight(650)
                setTextColor(activity.getColor(R.color.mirax_on_surface))
            }, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = if (first) 0 else dp(8) }
        }
    }

    private fun modeDepthHeader(label: String, onBack: () -> Unit): LinearLayout {
        return LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(48)
            isClickable = true
            isFocusable = true
            contentDescription = activity.getString(R.string.nav_back)
            setOnClickListener { onBack() }
            clipRipple(this)
            addView(ImageView(context).apply {
                setImageResource(R.drawable.ic_nav_back)
                scaleType = ImageView.ScaleType.CENTER_INSIDE
                layoutParams = LinearLayout.LayoutParams(dp(24), dp(24))
            })
            addView(TextView(context).apply {
                text = label
                textSize = 18f
                typeface = weight(650)
                setTextColor(activity.getColor(R.color.mirax_on_surface))
                setPadding(dp(8), 0, 0, 0)
            })
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = dp(12) }
        }
    }

    private fun fitModesFrame(frame: View) {
        val outer = enclosingScroll(frame) ?: return
        val outerAt = IntArray(2)
        val frameAt = IntArray(2)
        outer.getLocationOnScreen(outerAt)
        frame.getLocationOnScreen(frameAt)
        if (outer.height <= 0) {
            return
        }
        val columnPad = (frame.parent as? View)?.paddingBottom ?: 0
        val available = outer.height - (frameAt[1] - outerAt[1]) - columnPad
        val target = available.coerceAtLeast(dp(240))
        val params = frame.layoutParams ?: return
        if (params.height != target) {
            params.height = target
            frame.layoutParams = params
        }
    }

    internal fun buildScale(snapshot: SessionSnapshot): LinearLayout {
        val column = column()
        column.addView(pageTitle(activity.getString(R.string.settings_scale_title)))
        val group = choiceStack("scale")
        val options = listOf(
            PictureScale.PROPORTIONAL to activity.getString(R.string.scale_proportional),
            PictureScale.CENTER_CROP to activity.getString(R.string.scale_center_crop),
            PictureScale.MATCH_EDGES to activity.getString(R.string.scale_match_edges),
            PictureScale.ACTUAL to activity.getString(R.string.scale_actual),
        )
        for ((scale, label) in options) {
            group.addView(choiceChip(label, scale.name, scale == snapshot.pictureScale) {
                if (activity.navigation.updatingControls) {
                    return@choiceChip
                }
                if (scale == MiraxApp.instance.session.snapshot().pictureScale) {
                    return@choiceChip
                }
                activity.navigation.render(SessionHost.setPictureScale(activity, scale))
            })
        }
        column.addView(group)
        return column
    }

    internal fun updateScale(root: View, snapshot: SessionSnapshot) {
        restyleChoices(root, "scale", snapshot.pictureScale.name)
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
            if (enabled) {
                SessionPlatformBinding.platform.requestShizukuPermission(activity)
            }
            activity.navigation.render(SessionHost.setPreventGestureExit(activity, enabled))
        }.apply {
            tag = "prevent-gesture-exit"
            (layoutParams as LinearLayout.LayoutParams).topMargin = dp(28)
        })
        column.addView(hint(preventGestureExitStatusText(snapshot)).apply {
            tag = "prevent-gesture-exit-status"
            (layoutParams as LinearLayout.LayoutParams).topMargin = dp(8)
        })
        if (isDebuggable) {
            column.addView(MaterialButton(
                activity,
                null,
                com.google.android.material.R.attr.materialButtonOutlinedStyle,
            ).apply {
                id = R.id.mock_projection_debug
                setText(R.string.mock_projection_debug)
                isAllCaps = false
                cornerRadius = dp(14)
                minHeight = dp(48)
                isEnabled = canStartMockProjection(snapshot)
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ).apply { topMargin = dp(12) }
                setOnClickListener {
                    val live = MiraxApp.instance.session.snapshot()
                    if (canStartMockProjection(live)) {
                        activity.startActivity(
                            Intent(activity, PictureActivity::class.java)
                                .putExtra("mirax_mock_session", true),
                        )
                    }
                }
            })
        }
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
        root.findViewById<MaterialButton>(R.id.mock_projection_debug)?.isEnabled =
            canStartMockProjection(snapshot)
        restyleChoices(root, "control-panel-entry", snapshot.controlPanelEntry.name)
        contentColumn(root).findViewWithTag<TextView>("auto-stop")?.apply {
            text = formatAutoStop(snapshot.broadcastAutoStopMinutes)
            contentDescription = autoStopDescription(snapshot.broadcastAutoStopMinutes)
        }
    }

    /**
     * @param snapshot Session state from the render or a fresh click-time read.
     * @return Whether the debuggable app is idle, including without a broadcast owner.
     */
    private fun canStartMockProjection(snapshot: SessionSnapshot): Boolean =
        isDebuggable && !snapshot.advertisingEnabled && !snapshot.showPicture &&
            (snapshot.phase == ScreenPhase.READY || snapshot.phase == ScreenPhase.FROZEN)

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
