package me.trinitrix.mirax.ui.home

import android.content.res.ColorStateList
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.LayerDrawable
import android.graphics.drawable.StateListDrawable
import android.text.Layout
import android.util.TypedValue
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.ViewOutlineProvider
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.constraintlayout.widget.ConstraintLayout
import androidx.core.view.doOnPreDraw
import com.google.android.material.button.MaterialButton
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.materialswitch.MaterialSwitch
import me.trinitrix.mirax.MiraxApp
import me.trinitrix.mirax.R
import me.trinitrix.mirax.SessionHost
import me.trinitrix.mirax.gesture.PictureGestureProtection
import me.trinitrix.mirax.session.LanguagePreference
import me.trinitrix.mirax.session.SessionSnapshot
import me.trinitrix.mirax.session.SettingsIntent

/** Distinguishes child panes, choice overlays, and immediate actions. */
internal enum class SettingLinkKind { PANE, CHOOSER, ACTION }

/**
 * Style and widget seam for the dashboard hosts.
 *
 * Every page module and sibling host (standby, history) uses one shared set of
 * primitives: spacing/type, surfaces and ripples, fields and validation,
 * titles/hints/sections, row links/switches/buttons, and dialog focus handoff.
 * Page ownership stays in the page modules; this seam only knows chrome.
 */
internal interface SettingsStyleApi {
    fun dp(value: Int): Int
    fun weight(value: Int): Typeface
    fun versionName(): String
    fun rounded(fill: Int, radiusDp: Int, stroke: Int = 0, strokeDp: Int = 1): GradientDrawable
    fun clipRipple(view: View)
    fun fieldLine(focused: Boolean, invalid: Boolean = false): LayerDrawable
    fun contentColumn(root: View): LinearLayout
    fun enclosingScroll(view: View): ScrollView?
    fun updateSwitch(root: View, tag: String, checked: Boolean)
    fun scroll(content: LinearLayout, centerContent: Boolean = false): ScrollView
    fun column(): LinearLayout
    fun phaseTitle(text: String): TextView
    fun pageTitle(text: String): TextView
    fun hint(text: String): TextView
    fun section(text: String): TextView
    fun frameLabel(text: String, topDp: Int = 0): TextView
    fun kicker(text: String, topDp: Int = 36): TextView
    fun valueText(text: String): TextView
    fun logText(text: String): TextView
    fun jump(label: String, detail: String, topDp: Int = 12, onClick: () -> Unit): LinearLayout
    fun broadcastButton(label: String, enabled: Boolean, advertising: Boolean, onClick: () -> Unit): MaterialButton
    fun styleBroadcast(button: MaterialButton, advertising: Boolean)
    fun linkButton(label: String, onClick: () -> Unit): TextView
    fun switchRow(label: String, checked: Boolean, onChange: (Boolean) -> Unit): MaterialSwitch
    fun choiceStack(tag: String): LinearLayout
    fun numberField(label: String): EditText
    fun labeledField(label: String, field: EditText): LinearLayout
    fun weightedField(endGap: Boolean): LinearLayout.LayoutParams
    fun handshakeScroller(): ScrollView
    fun fitHandshake(logScroll: ScrollView)
    fun framed(): LinearLayout
    fun historyCount(snapshot: SessionSnapshot): String
    fun languageLabel(preference: LanguagePreference): String
    fun settingsInfoButton(title: String, message: String, focusTag: String): Button
    fun settingsRowBackground(current: Boolean = false): StateListDrawable
    fun focusBackground(fill: Int, radiusDp: Int): StateListDrawable
    fun adaptiveRow(inlineWidth: () -> Int, onStack: (Boolean) -> Unit): LinearLayout
    fun labelWithInfo(label: TextView, messageRes: Int, focusTag: String): ConstraintLayout
    fun settingsSwitch(titleRes: Int, focusTag: String, checked: Boolean, action: (Boolean) -> SettingsIntent): MaterialSwitch
    fun styleSettingsSwitch(switch: MaterialSwitch, focusTag: String): MaterialSwitch
    fun applyResolutionSetting(intent: SettingsIntent)
    fun styleChoiceChip(view: TextView)
    fun drawerLabel(): TextView
    fun showFrom(builder: MaterialAlertDialogBuilder, anchor: View)
}

/** @return Unwrapped text width in pixels, excluding padding. */
internal fun TextView.textWidth(value: CharSequence = text): Int =
    kotlin.math.ceil(Layout.getDesiredWidth(value, paint)).toInt()

/** Shared dashboard/settings style and widget kit; owns no page content. */
internal class SettingsStyle(private val activity: MainActivity) : SettingsStyleApi {
    /** True while navigation binds committed values, so user callbacks ignore programmatic changes. */
    internal var updatingControls: Boolean = false

    override fun dp(value: Int): Int = (value * activity.resources.displayMetrics.density).toInt()

    override fun weight(value: Int): Typeface = Typeface.create(Typeface.DEFAULT, value, false)

    override fun versionName(): String {
        return activity.packageManager.getPackageInfo(activity.packageName, 0).versionName ?: "0.0.13"
    }

    override fun rounded(fill: Int, radiusDp: Int, stroke: Int, strokeDp: Int): GradientDrawable {
        return GradientDrawable().apply {
            cornerRadius = dp(radiusDp).toFloat()
            setColor(activity.getColor(fill))
            if (stroke != 0) {
                setStroke(dp(strokeDp).coerceAtLeast(1), activity.getColor(stroke))
            }
        }
    }

    override fun clipRipple(view: View) {
        view.outlineProvider = ViewOutlineProvider.BACKGROUND
        view.clipToOutline = true
        val typed = TypedValue()
        if (activity.theme.resolveAttribute(android.R.attr.selectableItemBackground, typed, true)) {
            view.foreground = activity.getDrawable(typed.resourceId)
        }
    }

    /**
     * @param focused Whether the underline shows the focus color and thicker stroke.
     * @param invalid Whether validation failure overrides the focus treatment with the error color.
     * @return A bottom-aligned underline drawable.
     */
    override fun fieldLine(focused: Boolean, invalid: Boolean): LayerDrawable {
        val line = GradientDrawable().apply {
            setColor(activity.getColor(when {
                invalid -> R.color.mirax_bad
                focused -> R.color.mirax_accent
                else -> R.color.mirax_field_line
            }))
        }
        return LayerDrawable(arrayOf(line)).apply {
            setLayerHeight(0, dp(if (focused || invalid) 2 else 1).coerceAtLeast(1))
            setLayerGravity(0, Gravity.BOTTOM)
        }
    }

    override fun contentColumn(root: View): LinearLayout {
        var current: View = if (root is ScrollView) root.getChildAt(0) else root
        if (current is FrameLayout && current.childCount > 0) {
            current = current.getChildAt(0)
        }
        return current as LinearLayout
    }

    override fun enclosingScroll(view: View): ScrollView? {
        var cursor: View? = view
        while (cursor != null) {
            if (cursor is ScrollView) {
                return cursor
            }
            cursor = cursor.parent as? View
        }
        return null
    }

    override fun updateSwitch(root: View, tag: String, checked: Boolean) {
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

    override fun scroll(content: LinearLayout, centerContent: Boolean): ScrollView {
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

    override fun column(): LinearLayout {
        return LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(28), 0, dp(28), dp(56))
        }
    }

    override fun phaseTitle(text: String): TextView {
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

    override fun pageTitle(text: String): TextView {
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

    override fun hint(text: String): TextView {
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

    override fun section(text: String): TextView {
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
    override fun drawerLabel(): TextView = TextView(activity).apply {
        isAccessibilityHeading = true
        typeface = weight(700)
        layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
    }

    override fun frameLabel(text: String, topDp: Int): TextView {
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

    override fun kicker(text: String, topDp: Int): TextView {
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

    override fun valueText(text: String): TextView {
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

    override fun logText(text: String): TextView {
        return TextView(activity).apply {
            this.text = text
            typeface = Typeface.MONOSPACE
            textSize = 12f
            setTextColor(activity.getColor(R.color.mirax_log))
            setLineSpacing(0f, 1.5f)
            setTextIsSelectable(true)
        }
    }

    override fun jump(label: String, detail: String, topDp: Int, onClick: () -> Unit): LinearLayout {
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
                    textSize = 12f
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

    override fun broadcastButton(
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

    override fun styleBroadcast(button: MaterialButton, advertising: Boolean) {
        val fill = activity.getColor(if (advertising) R.color.mirax_stop else R.color.mirax_accent)
        val ink = activity.getColor(if (advertising) R.color.mirax_on_surface else R.color.mirax_on_accent)
        button.backgroundTintList = ColorStateList.valueOf(fill)
        button.setTextColor(ink)
    }

    override fun linkButton(label: String, onClick: () -> Unit): TextView {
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

    override fun switchRow(label: String, checked: Boolean, onChange: (Boolean) -> Unit): MaterialSwitch {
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
                if (updatingControls) {
                    return@setOnCheckedChangeListener
                }
                onChange(isChecked)
            }
        }
    }

    override fun choiceStack(tag: String): LinearLayout {
        return LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            this.tag = tag
        }
    }

    override fun numberField(label: String): EditText {
        return EditText(activity).apply {
            contentDescription = label
            inputType = android.text.InputType.TYPE_CLASS_NUMBER
            textSize = 18f
            setTextColor(activity.getColor(R.color.mirax_on_surface))
            setHintTextColor(activity.getColor(R.color.mirax_muted))
            setPadding(dp(12), dp(14), dp(12), dp(14))
            background = rounded(R.color.mirax_chip, 12, R.color.mirax_stroke, 1)
            setOnFocusChangeListener { field, _ -> restyleField(field as EditText) }
        }
    }

    /** @return Whether this editor currently shows a validation failure. */
    private fun EditText.isFieldInvalid(): Boolean = getTag(R.id.field_invalid) == true

    /**
     * Redraws an editor border from its focus and validation state without touching its text.
     *
     * @param field Editor to restyle.
     */
    internal fun restyleField(field: EditText) {
        val invalid = field.isFieldInvalid()
        field.background = if (field.tag == "name" || field.tag == "max-bitrate") {
            fieldLine(field.hasFocus(), invalid)
        } else {
            rounded(
                R.color.mirax_chip,
                12,
                when {
                    invalid -> R.color.mirax_bad
                    field.hasFocus() -> R.color.mirax_accent
                    else -> R.color.mirax_stroke
                },
                if (invalid || field.hasFocus()) 2 else 1,
            )
        }
    }

    /**
     * @param field Editor to mark.
     * @param invalid Whether the draft currently fails validation.
     */
    internal fun markFieldInvalid(field: EditText, invalid: Boolean) {
        field.setTag(R.id.field_invalid, invalid)
        restyleField(field)
    }

    override fun labeledField(label: String, field: EditText): LinearLayout {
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

    override fun weightedField(endGap: Boolean): LinearLayout.LayoutParams {
        return LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
            if (endGap) {
                marginEnd = dp(10)
            }
        }
    }

    override fun handshakeScroller(): ScrollView {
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

    override fun fitHandshake(logScroll: ScrollView) {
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

    override fun framed(): LinearLayout {
        return LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            background = rounded(R.color.mirax_frame, 16, R.color.mirax_stroke, 1)
            setPadding(dp(16), dp(18), dp(16), dp(16))
        }
    }

    override fun historyCount(snapshot: SessionSnapshot): String {
        val count = snapshot.connectionRuns.size
        return activity.resources.getQuantityString(R.plurals.history_count, count, count)
    }

    override fun languageLabel(preference: LanguagePreference): String {
        return when (preference) {
            LanguagePreference.FOLLOW_SYSTEM -> activity.getString(R.string.language_follow_system)
            LanguagePreference.TRADITIONAL_CHINESE -> activity.getString(R.string.language_traditional_chinese)
            LanguagePreference.ENGLISH -> activity.getString(R.string.language_english)
        }
    }

    /**
     * @param title Localized heading used to name the help control and dialog.
     * @param message Dialog body.
     * @param focusTag Stable tag for restoring focus after dismissal.
     * @return A help button that opens a dialog without shifting the page layout.
     */
    override fun settingsInfoButton(title: String, message: String, focusTag: String): Button = Button(activity).apply {
        tag = focusTag
        text = "ⓘ"
        setTextSize(TypedValue.COMPLEX_UNIT_DIP, 20f)
        setTextColor(activity.getColor(R.color.mirax_link))
        contentDescription = activity.getString(R.string.settings_info, title)
        gravity = Gravity.CENTER
        minWidth = dp(48)
        minHeight = dp(48)
        stateListAnimator = null
        background = rounded(android.R.color.transparent, 8)
        setPadding(dp(8), dp(8), dp(8), dp(8))
        outlineProvider = null
        clipToOutline = false
        val ripple = TypedValue()
        if (activity.theme.resolveAttribute(android.R.attr.selectableItemBackground, ripple, true)) {
            foreground = activity.getDrawable(ripple.resourceId)
        }
        setOnClickListener { anchor ->
            MaterialAlertDialogBuilder(activity).apply {
                setTitle(title)
                setMessage(message)
                setPositiveButton(R.string.sidebar_close, null)
            }.let { showFrom(it, anchor) }
        }
    }

    /**
     * Finishes inline editing before showing the dialog and restores focus on dismissal.
     *
     * @param builder Dialog to show.
     * @param anchor Control that opened the dialog.
     */
    override fun showFrom(builder: MaterialAlertDialogBuilder, anchor: View) {
        val scrollY = enclosingScroll(anchor)?.scrollY ?: 0
        if (activity.currentFocus is EditText) {
            if (!activity.navigation.finishEditingBeforeNavigation()) return
            activity.navigation.render(MiraxApp.instance.session.snapshot())
        }
        builder.create().apply {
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

    override fun adaptiveRow(inlineWidth: () -> Int, onStack: (Boolean) -> Unit): LinearLayout =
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
     * A settings link that stacks its labels at narrow widths.
     *
     * @param titleRes Localized row title.
     * @param focusTag Stable tag for restoring focus.
     * @param initialDetail Initial summary, or empty if absent.
     * @param kind Determines whether to use a pane card or a flat control.
     * @param onClick Action receiving the clicked row as its anchor.
     */
    internal inner class SettingLink(
        titleRes: Int,
        focusTag: String,
        initialDetail: String,
        kind: SettingLinkKind = SettingLinkKind.PANE,
        onClick: (View) -> Unit,
    ) : LinearLayout(activity) {
        private val title = TextView(activity).apply {
            setText(titleRes)
            textSize = 17f
            if (kind == SettingLinkKind.PANE) typeface = weight(650)
            setTextColor(activity.getColor(R.color.mirax_on_surface))
        }
        private val detail = TextView(activity).apply {
            textSize = 12f
            gravity = Gravity.END
            setTextColor(activity.getColor(R.color.mirax_hint))
        }

        init {
            tag = focusTag
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(72)
            val pane = kind == SettingLinkKind.PANE
            layoutParams = LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
                topMargin = if (pane) dp(12) else 0
            }
            background = if (pane) focusBackground(R.color.mirax_chip, 16) else settingsRowBackground()
            val inset = if (pane) dp(18) else dp(4)
            setPaddingRelative(inset + dp(2), dp(16), dp(18), dp(16))
            isFocusable = true
            setOnClickListener { onClick(it) }
            clipRipple(this)

            val titleParams = LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f)
            val detailParams = LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply { marginStart = dp(16) }
            addView(adaptiveRow({ title.textWidth() + if (detail.visibility == View.VISIBLE) detail.textWidth() + dp(16) else 0 }) { stacked ->
                titleParams.width = if (stacked) LayoutParams.MATCH_PARENT else 0
                titleParams.weight = if (stacked) 0f else 1f
                detailParams.marginStart = if (stacked) 0 else dp(16)
                detail.gravity = if (stacked) Gravity.START else Gravity.END
            }.apply {
                gravity = Gravity.CENTER_VERTICAL
                importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
                addView(title, titleParams)
                addView(detail, detailParams)
            }, LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))
            if (kind == SettingLinkKind.CHOOSER) {
                addView(ImageView(activity).apply {
                    setImageResource(R.drawable.ic_nav_back)
                    rotation = 180f
                    imageTintList = ColorStateList.valueOf(activity.getColor(R.color.mirax_hint))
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

    /**
     * @param titleRes Localized switch label.
     * @param focusTag Stable tag for restoring focus.
     * @param checked Initial committed value.
     * @param action Translates a user toggle into its session action.
     * @return A styled settings switch that persists user changes.
     */
    override fun settingsSwitch(
        titleRes: Int,
        focusTag: String,
        checked: Boolean,
        action: (Boolean) -> SettingsIntent,
    ): MaterialSwitch = styleSettingsSwitch(
        switchRow(activity.getString(titleRes), checked) { applyResolutionSetting(action(it)) },
        focusTag,
    )

    /**
     * @param switch Switch to style for settings rows.
     * @param focusTag Stable tag for restoring focus.
     * @return The same switch styled to wrap its label without truncation.
     */
    override fun styleSettingsSwitch(switch: MaterialSwitch, focusTag: String): MaterialSwitch = switch.apply {
        tag = focusTag
        setSingleLine(false)
        ellipsize = null
        gravity = Gravity.START or Gravity.CENTER_VERTICAL
        setPaddingRelative(dp(6), paddingTop, dp(6), paddingBottom)
        background = settingsRowBackground()
        clipRipple(this)
    }

    /** @param intent Settings intent to apply, persist and render through the host commit path. */
    override fun applyResolutionSetting(intent: SettingsIntent) {
        activity.navigation.render(SessionHost.applySettings(activity, intent))
    }

    /**
     * @param label Setting label allowed to wrap before the help button shrinks.
     * @param messageRes Localized help body.
     * @param focusTag Stable tag for the help button.
     * @return A title and help button that stay adjacent without truncating the title.
     */
    override fun labelWithInfo(label: TextView, messageRes: Int, focusTag: String): ConstraintLayout {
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
     * @param current Whether the row represents the active selection.
     * @return A fresh settings row background with a keyboard focus outline.
     */
    override fun settingsRowBackground(current: Boolean): StateListDrawable =
        focusBackground(if (current) R.color.mirax_chip_on else android.R.color.transparent, 8)

    /**
     * @param fill Surface color resource.
     * @param radiusDp Native corner radius in dp.
     * @return A rounded surface with a keyboard focus outline.
     */
    override fun focusBackground(fill: Int, radiusDp: Int): StateListDrawable = StateListDrawable().apply {
        addState(intArrayOf(android.R.attr.state_focused), rounded(fill, radiusDp, R.color.mirax_link, 2))
        addState(intArrayOf(), rounded(fill, radiusDp))
    }

    /** Applies the original chip palette using the control's native checked state. */
    override fun styleChoiceChip(view: TextView) {
        val checked = intArrayOf(android.R.attr.state_checked)
        val normal = intArrayOf()
        view.background = StateListDrawable().apply {
            addState(checked, focusBackground(R.color.mirax_chip_on, 14))
            addState(normal, focusBackground(R.color.mirax_chip, 14))
        }
        view.setTextColor(ColorStateList(arrayOf(checked, normal), intArrayOf(
            activity.getColor(R.color.mirax_chip_text),
            activity.getColor(R.color.mirax_on_surface),
        )))
        view.textSize = 16f
        view.minHeight = dp(52)
        view.gravity = Gravity.START or Gravity.CENTER_VERTICAL
        view.setSingleLine(false)
        view.ellipsize = null
        view.setPaddingRelative(dp(16) + dp(2), dp(12), dp(16), dp(12))
        clipRipple(view)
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
