package me.trinitrix.mirax.ui.home

import android.content.res.ColorStateList
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.widget.doAfterTextChanged
import me.trinitrix.mirax.MiraxApp
import me.trinitrix.mirax.R
import me.trinitrix.mirax.SessionHost
import me.trinitrix.mirax.session.PreferredModeCorrection
import me.trinitrix.mirax.session.SessionSnapshot
import me.trinitrix.mirax.session.SettingsIntent
import me.trinitrix.mirax.session.VideoMode

/** Custom resolution page: add form plus the reorderable offer list. */
internal class CustomSettingsPage(
    private val activity: MainActivity,
    private val style: SettingsStyle,
) : SettingsPage, SettingsStyleApi by style {
    private var customDragFrom: Int? = null

    /**
     * @param snapshot Initial custom modes and current-screen preference.
     * @return The custom resolution form and editable offer order.
     */
    override fun build(page: Page, snapshot: SessionSnapshot): LinearLayout = column().apply {
        addView(customHeading())
        addView(settingsSwitch(R.string.auto_wm_size, "auto-wm", snapshot.autoAddWmSizeOnConnect) {
            SettingsIntent.SetAutoAddWmSizeOnConnect(it)
        })
        val labels = listOf(R.string.custom_width, R.string.custom_height, R.string.custom_refresh).map(activity::getString)
        val inputs = listOf("w", "h", "hz").zip(labels).map { (focusTag, label) ->
            numberField(label).apply {
                tag = focusTag
                doAfterTextChanged { style.markFieldInvalid(this, false) }
            }
        }
        addView(customFields(labels, inputs), LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT,
        ).apply { topMargin = dp(16) })
        addView(linkButton(activity.getString(R.string.custom_add)) { addCustomFrom(inputs) }.apply {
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

    override fun update(root: View, page: Page, snapshot: SessionSnapshot) {
        updateSwitch(root, "auto-wm", snapshot.autoAddWmSizeOnConnect)
        updateCustomList(root, snapshot)
    }

    /** @return The custom resolution heading with its adjacent help button. */
    private fun customHeading(): View = labelWithInfo(
        pageTitle(activity.getString(R.string.custom_resolution)).apply { isAccessibilityHeading = true },
        R.string.custom_help,
        "custom-help",
    ).apply {
        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            topMargin = dp(4)
            bottomMargin = dp(28)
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
     * Validates and corrects the mode before submitting it; rejected drafts stay intact with a red border.
     *
     * @param inputs Editors in width, height, refresh order.
     */
    private fun addCustomFrom(inputs: List<EditText>) {
        val values = inputs.map { it.text?.toString()?.trim()?.toIntOrNull()?.takeIf { value -> value > 0 } }
        val (width, height, refresh) = values
        if (width == null || height == null || refresh == null) {
            inputs.forEachIndexed { index, field -> style.markFieldInvalid(field, values[index] == null) }
            val firstInvalid = inputs[values.indexOfFirst { it == null }]
            firstInvalid.requestFocus()
            firstInvalid.announceForAccessibility(activity.getString(R.string.custom_invalid))
            return
        }
        val corrected = PreferredModeCorrection.correct(width, height, refresh)
        val session = MiraxApp.instance.session
        if (corrected == null) {
            inputs.forEach { style.markFieldInvalid(it, true) }
            inputs.first().announceForAccessibility(activity.getString(R.string.custom_invalid))
            return
        }
        if (corrected in session.snapshot().customModes) {
            inputs.forEach { style.markFieldInvalid(it, true) }
            inputs.first().announceForAccessibility(activity.getString(R.string.custom_duplicate))
            return
        }
        val snapshot = SessionHost.applySettings(
            activity,
            SettingsIntent.AddCustomMode(width, height, refresh),
        )
        if (corrected !in snapshot.customModes) {
            inputs.forEach { style.markFieldInvalid(it, true) }
            inputs.first().announceForAccessibility(activity.getString(R.string.custom_invalid))
            return
        }
        inputs.forEach {
            style.markFieldInvalid(it, false)
            it.setText("")
        }
        if (corrected != VideoMode(width, height, refresh)) {
            inputs.first().announceForAccessibility(activity.getString(R.string.custom_adjusted, corrected.format()))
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
            background = rounded(R.color.mirax_chip, 14)
            setPadding(dp(10), dp(10), dp(10), dp(10))
            layoutParams = LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply { topMargin = dp(10) }
            val handle = orderControl(R.drawable.ic_nav_menu, R.string.custom_drag_handle).apply {
                background = rounded(R.color.mirax_chip, 10)
                imageTintList = null
                isFocusable = false
                importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
            }
            attachCustomDrag(handle, list, this)
            val label = LinearLayout(activity).apply {
                gravity = Gravity.CENTER_VERTICAL
                addView(handle)
                addView(LinearLayout(activity).apply {
                    orientation = VERTICAL
                    setPaddingRelative(dp(10), 0, dp(10), 0)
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
            addView(adaptiveRow({
                4 * dp(48) + 2 * dp(10) + maxOf(name.textWidth(), if (preferred.visibility == View.VISIBLE) preferred.textWidth() else 0)
            }) { stacked ->
                labelParams.width = if (stacked) LayoutParams.MATCH_PARENT else 0
                labelParams.weight = if (stacked) 0f else 1f
            }.apply {
                gravity = Gravity.CENTER_VERTICAL
                addView(label, labelParams)
                addView(controls, actionsParams)
            })
            up.setOnClickListener { move(-1, up, down) }
            down.setOnClickListener { move(1, down, up) }
            remove.setOnClickListener {
                val index = list.indexOfChild(this)
                if (index < 0) return@setOnClickListener
                val hadFocus = remove.isFocused
                applyResolutionSetting(SettingsIntent.RemoveCustomMode(mode))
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
            applyResolutionSetting(SettingsIntent.MoveCustomMode(index, index + delta))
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
                        applyResolutionSetting(SettingsIntent.MoveCustomMode(from, over))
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
            val row = list.getChildAt(childIndex)
            val dragging = customDragFrom == childIndex
            val targeted = over == childIndex && !dragging
            row.alpha = if (dragging) 0.78f else 1f
            row.background = rounded(
                if (dragging) R.color.mirax_chip_on else R.color.mirax_chip,
                14,
                if (targeted) R.color.mirax_accent else 0,
                2,
            )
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
}
