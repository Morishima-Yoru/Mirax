package me.trinitrix.mirax.ui.home

import android.graphics.drawable.LayerDrawable
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.TextView
import androidx.constraintlayout.helper.widget.Flow
import androidx.constraintlayout.widget.ConstraintLayout
import com.google.android.material.checkbox.MaterialCheckBox
import me.trinitrix.mirax.MiraxApp
import me.trinitrix.mirax.R
import me.trinitrix.mirax.session.SessionSnapshot
import me.trinitrix.mirax.session.SettingsIntent
import me.trinitrix.mirax.session.StandardModeGroups
import me.trinitrix.mirax.session.StandardModeRow

/** Standard modes and rates pages: ratio tabs, size rows and the selected size's rate checklist. */
internal class ModesSettingsPage(
    private val activity: MainActivity,
    private val style: SettingsStyle,
) : SettingsPage, SettingsStyleApi by style {
    internal var modesRatio: String = "16:9"
    internal var modesSize: Pair<Int, Int>? = null

    override fun signature(page: Page, snapshot: SessionSnapshot): String {
        val size = modesSize.takeIf { page == Page.RATES }
        return "$modesRatio|$size|${snapshot.hiddenCheckedModeCount}|" +
            (snapshot.standardModes + snapshot.microsoftModes)
                .joinToString { "${it.mode.format()}=${it.checked}" }
    }

    override fun build(page: Page, snapshot: SessionSnapshot): LinearLayout =
        if (page == Page.RATES) buildRates(snapshot) else buildModes(snapshot)

    override fun redirectTarget(page: Page, snapshot: SessionSnapshot): Page? =
        if (page == Page.RATES && modesSize != null && !hasSelectedSize(snapshot)) Page.MODES else null

    override fun returnFocusTag(): String? = modesSize?.let(::modeSizeTag)

    override fun saveState(outState: Bundle) {
        outState.putString("modesRatio", modesRatio)
        modesSize?.let { (width, height) ->
            outState.putInt("modeWidth", width)
            outState.putInt("modeHeight", height)
        }
    }

    override fun restoreState(savedInstanceState: Bundle?) {
        savedInstanceState?.getString("modesRatio")?.let { modesRatio = it }
        if (savedInstanceState?.containsKey("modeWidth") == true) {
            modesSize = savedInstanceState.getInt("modeWidth") to savedInstanceState.getInt("modeHeight")
        }
    }

    /**
     * @param snapshot Filtered standard modes, including any hidden selection count.
     * @return Sizes for the current ratio, each linked to its available rates.
     */
    private fun buildModes(snapshot: SessionSnapshot): LinearLayout {
        val groups = modeGroups(snapshot)
        val group = groups.firstOrNull { it.label == modesRatio } ?: groups.firstOrNull()
        val column = column().apply { tag = "modes" }
        column.addView(pageTitle(activity.getString(R.string.standard_modes_label)).apply {
            isAccessibilityHeading = true
        })
        val frame = framed()
        if (group != null) {
            frame.addView(ratioTabs(groups, group.label), LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = dp(16) })
        }
        val hidden = snapshot.hiddenCheckedModeCount
        if (hidden > 0) {
            frame.addView(hint(activity.getString(R.string.modes_hidden_count, hidden)).apply {
                (layoutParams as LinearLayout.LayoutParams).bottomMargin = dp(12)
            })
        }
        if (group != null) {
            group.rows.groupBy { it.mode.width to it.mode.height }.entries.forEachIndexed { index, (size, rows) ->
                val current = activity.navigation.page == Page.RATES && modesSize == size
                val row = modeSizeRow(size, rows, current) {
                    modesRatio = group.label
                    modesSize = size
                    activity.navigation.openPage(Page.RATES)
                }
                frame.addView(row, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
                    .apply { topMargin = if (index == 0) 0 else dp(8) })
            }
        }
        column.addView(frame)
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
    private fun buildRates(snapshot: SessionSnapshot): LinearLayout {
        val column = column()
        val (width, height) = modesSize ?: return column
        val rows = selectedRates(snapshot)
        if (rows.isEmpty()) return column
        column.addView(pageTitle("${width}×${height}").apply { isAccessibilityHeading = true })
        val frame = framed()
        frame.addView(frameLabel(activity.getString(R.string.modes_refresh_title)).apply {
            isAccessibilityHeading = true
        })
        if (rows.size > 1) {
            val state = when (rows.count { it.checked }) {
                0 -> MaterialCheckBox.STATE_UNCHECKED
                rows.size -> MaterialCheckBox.STATE_CHECKED
                else -> MaterialCheckBox.STATE_INDETERMINATE
            }
            frame.addRateRow(activity.getString(R.string.modes_all_refresh_rates), "rate-all", state) {
                SettingsIntent.SetStandardModesChecked(rows.map { row -> row.mode }, it)
            }
        }
        for (row in rows) {
            val state = if (row.checked) MaterialCheckBox.STATE_CHECKED else MaterialCheckBox.STATE_UNCHECKED
            frame.addRateRow("${row.mode.refreshHz} Hz", "rate-${row.mode.format()}", state) {
                SettingsIntent.SetStandardModeChecked(row.mode, it)
            }
        }
        column.addView(frame)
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
                background = if (selected) {
                    LayerDrawable(arrayOf<android.graphics.drawable.Drawable>(settingsRowBackground(), fieldLine(true)))
                } else {
                    settingsRowBackground()
                }
                setPaddingRelative(dp(6), dp(8), dp(6), dp(8))
                clipRipple(this)
                setOnClickListener {
                    if (modesRatio != label) {
                        modesRatio = label
                        modesSize = null
                        if (activity.navigation.page == Page.RATES) {
                            activity.navigation.render(MiraxApp.instance.session.snapshot())
                        } else {
                            activity.navigation.openPage(Page.MODES)
                        }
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
        val checked = rows.count { it.checked }
        val spokenCount = activity.getString(R.string.modes_rate_count, checked, rows.size)
        val title = TextView(activity).apply {
            text = label
            textSize = 16f
            typeface = weight(650)
            setTextColor(activity.getColor(R.color.mirax_on_surface))
        }
        val fraction = TextView(activity).apply {
            setText(activity.getString(R.string.modes_rate_fraction, checked, rows.size))
            textSize = 16f
            gravity = Gravity.END
            setTextColor(activity.getColor(R.color.mirax_hint))
        }
        val titleParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        val fractionParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            .apply { marginStart = dp(16) }
        return object : LinearLayout(activity) {
            override fun getAccessibilityClassName(): CharSequence = Button::class.java.name
        }.apply {
            tag = modeSizeTag(size)
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(64)
            isFocusable = true
            isSelected = current
            contentDescription = "$label, $spokenCount"
            background = focusBackground(if (checked > 0 || current) R.color.mirax_chip_on else R.color.mirax_chip, 14)
            setPaddingRelative(dp(16), dp(12), dp(16), dp(12))
            clipRipple(this)
            setOnClickListener { onClick() }
            addView(adaptiveRow({ title.textWidth() + fraction.textWidth() + dp(16) }) { stacked ->
                titleParams.width = if (stacked) ViewGroup.LayoutParams.MATCH_PARENT else 0
                titleParams.weight = if (stacked) 0f else 1f
                fractionParams.width = if (stacked) ViewGroup.LayoutParams.MATCH_PARENT else ViewGroup.LayoutParams.WRAP_CONTENT
                fractionParams.marginStart = if (stacked) 0 else dp(16)
                fractionParams.topMargin = if (stacked) dp(4) else 0
            }.apply {
                gravity = Gravity.CENTER_VERTICAL
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
                addView(title, titleParams)
                addView(fraction, fractionParams)
            }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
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
        action: (Boolean) -> SettingsIntent,
    ) {
        val gap = if (childCount > 1) dp(8) else 0
        addView(MaterialCheckBox(activity).apply {
            tag = focusTag
            text = label
            checkedState = state
            styleChoiceChip(this)
            isFocusable = true
            setOnClickListener { applyResolutionSetting(action(isChecked)) }
        }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            .apply { topMargin = gap })
    }
}
