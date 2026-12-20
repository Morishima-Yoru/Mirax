package me.trinitrix.mirax.ui.home

import android.text.InputType
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.inputmethod.EditorInfo
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.widget.doAfterTextChanged
import me.trinitrix.mirax.MiraxApp
import me.trinitrix.mirax.R
import me.trinitrix.mirax.SessionHost
import me.trinitrix.mirax.session.BroadcastNameRules
import me.trinitrix.mirax.session.SessionSettingsSchema
import me.trinitrix.mirax.session.SessionSnapshot
import me.trinitrix.mirax.session.SettingsIntent

/** Broadcast page: sanitized name editor with inline commit and the auto-stop stepper. */
internal class BroadcastSettingsPage(
    private val activity: MainActivity,
    private val style: SettingsStyle,
) : SettingsPage, SettingsStyleApi by style {
    /** Guards the name field's focus-loss listener while navigation commits its draft. */
    private var committingName = false

    override fun signature(page: Page, snapshot: SessionSnapshot): String = Page.BROADCAST.name

    override fun commitInlineEdit(focused: EditText): Boolean {
        if (focused.tag != "name") return false
        committingName = true
        try {
            persistBroadcastName(focused)
        } finally {
            committingName = false
        }
        return true
    }

    /**
     * @param snapshot Initial broadcast name and idle timeout.
     * @return The broadcast page with sanitized name entry.
     */
    override fun build(page: Page, snapshot: SessionSnapshot): LinearLayout = column().apply {
        addView(pageTitle(activity.getString(R.string.nav_broadcast)).apply { isAccessibilityHeading = true })
        val label = activity.getString(R.string.section_broadcast_name)
        addView(section(label).apply { importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO })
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
                    if (hasFocus()) announceForAccessibility(activity.getString(R.string.broadcast_name_cleaned))
                }
            }
            setOnFocusChangeListener { _, hasFocus ->
                background = fieldLine(hasFocus)
                if (!hasFocus && !committingName) {
                    activity.navigation.render(persistBroadcastName(this))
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
        addView(frameLabel(activity.getString(R.string.broadcast_auto_stop), topDp = 28))
        addView(autoStopRow(snapshot.broadcastAutoStopMinutes))
    }

    /**
     * Refreshes committed values without overwriting a name draft or interrupting the stepper.
     *
     * @param root Existing broadcast page.
     * @param snapshot Latest broadcast settings.
     */
    override fun update(root: View, page: Page, snapshot: SessionSnapshot) {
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
     * Persist the broadcast name and push it to the WFD owner when advertising.
     *
     * Must go through [SessionHost.commit] so [WfdOwnerBridge.sync] re-applies
     * [SessionSnapshot.wfdAdvertise] (including a
     * rename while already broadcasting). Updating the session alone leaves
     * the beacon on the old Wi-Fi Direct name until a later commit.
     */
    internal fun persistBroadcastName(field: EditText): SessionSnapshot {
        val session = MiraxApp.instance.session
        session.handle(SettingsIntent.SetDisplayNameOverride(field.text?.toString().orEmpty()))
        return SessionHost.commit(activity)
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
            background = style.focusBackground(R.color.mirax_chip, 16)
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
            SessionSettingsSchema.AUTO_STOP_DISABLED_MINUTES,
            SessionSettingsSchema.AUTO_STOP_MAX_MINUTES,
        )
        if (next == current) return false
        activity.navigation.render(
            SessionHost.applySettings(activity, SettingsIntent.SetBroadcastAutoStopMinutes(next)),
        )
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
}
