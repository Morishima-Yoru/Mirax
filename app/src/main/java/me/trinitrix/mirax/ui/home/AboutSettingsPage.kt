package me.trinitrix.mirax.ui.home

import android.view.Gravity
import android.view.View
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import me.trinitrix.mirax.R
import me.trinitrix.mirax.session.SessionSnapshot

/** About page: app mark, name, version and description. */
internal class AboutSettingsPage(
    private val activity: MainActivity,
    private val style: SettingsStyle,
) : SettingsPage, SettingsStyleApi by style {
    override val centerContent: Boolean get() = true

    override fun signature(page: Page, snapshot: SessionSnapshot): String = versionName()

    override fun build(page: Page, snapshot: SessionSnapshot): LinearLayout {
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
}
