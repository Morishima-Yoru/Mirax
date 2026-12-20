package me.trinitrix.mirax.ui.home

import android.content.res.Configuration
import android.graphics.Path
import android.graphics.drawable.ShapeDrawable
import android.graphics.drawable.shapes.PathShape
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import me.trinitrix.mirax.R
import me.trinitrix.mirax.session.SessionSnapshot

/** Drawer menu: section headings, destination cards and in-place refresh without losing focus. */
internal class SettingsDrawer(
    private val activity: MainActivity,
    private val style: SettingsStyle,
) : SettingsStyleApi by style {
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
                R.color.mirax_muted, R.color.mirax_link,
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
    internal fun render(snapshot: SessionSnapshot) {
        val drawer = activity.binding.drawerBody
        val signature = drawerSignature(snapshot)
        val previous = drawer.getTag(R.id.page_signature) as? DrawerSignature
        if (previous == signature) return
        val restyle = previous?.copy(items = signature.items) != signature
        signature.items.forEachIndexed { index, item ->
            if (index == drawer.childCount) {
                drawer.addView(item.target?.let { DrawerCard(it, if (index == 0) 0 else 12) } ?: drawerLabel())
            }
            when (val view = drawer.getChildAt(index)) {
                is DrawerCard -> view.bind(item, restyle)
                is TextView -> {
                    if (view.text != item.title) view.text = item.title
                    if (restyle) {
                        view.textSize = 13f
                        view.setTextColor(activity.getColor(R.color.mirax_muted))
                        view.setPaddingRelative(dp(8), 0, dp(8), 0)
                        (view.layoutParams as LinearLayout.LayoutParams).topMargin = dp(18)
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
                background = focusBackground(fill, 16)
                clipRipple(this)
            }
            if (restyle) {
                minimumHeight = dp(48)
                setPaddingRelative(dp(18), dp(20), dp(18), dp(20))
                (layoutParams as LayoutParams).topMargin = dp(topDp)
                title.textSize = 18f
                title.setTextColor(activity.getColor(R.color.mirax_on_surface))
                title.compoundDrawablePadding = dp(6)
                detail.textSize = 12f
                detail.setTextColor(activity.getColor(R.color.mirax_hint))
                detail.setLineSpacing(0f, 1.4f)
                detail.setPadding(0, dp(6), 0, 0)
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
}
