package me.trinitrix.mirax.ui.home

import android.view.View
import android.widget.LinearLayout
import android.widget.Toast
import me.trinitrix.mirax.MiraxApp
import me.trinitrix.mirax.R
import me.trinitrix.mirax.session.SessionSnapshot
import me.trinitrix.mirax.ui.standby.settings.StandbySettingsPanelView

/** App page: links to appearance and language, plus the appearance media/theme controls. */
internal class AppSettingsPage(
    private val activity: MainActivity,
    private val style: SettingsStyle,
) : SettingsPage, SettingsStyleApi by style {
    override fun signature(page: Page, snapshot: SessionSnapshot): String = page.name

    /**
     * @param page APP for the links page or APPEARANCE for its controls.
     * @param snapshot Initial language preference.
     * @return The requested application-family page.
     */
    override fun build(page: Page, snapshot: SessionSnapshot): LinearLayout =
        if (page == Page.APPEARANCE) buildAppearance() else buildApp(snapshot)

    private fun buildApp(snapshot: SessionSnapshot): LinearLayout = column().apply {
        addView(pageTitle(activity.getString(R.string.nav_app)).apply { isAccessibilityHeading = true })
        addView(style.SettingLink(R.string.nav_appearance, "link-APPEARANCE", "") {
            activity.navigation.openPage(Page.APPEARANCE)
        })
        addView(style.SettingLink(R.string.settings_language_title, "link-LANGUAGE", languageLabel(snapshot.languagePreference)) {
            activity.navigation.openPage(Page.LANGUAGE)
        })
    }

    /**
     * Refreshes the language summary without replacing the link.
     *
     * @param root Existing application page.
     * @param snapshot Latest language preference.
     */
    override fun update(root: View, page: Page, snapshot: SessionSnapshot) {
        if (page != Page.APP) return
        contentColumn(root).findViewWithTag<SettingsStyle.SettingLink>("link-LANGUAGE")
            ?.updateDetail(languageLabel(snapshot.languagePreference))
    }

    /** @return Appearance controls backed by the existing media and theme owners. */
    internal fun buildAppearance(): LinearLayout = column().apply {
        addView(pageTitle(activity.getString(R.string.nav_appearance)).apply { isAccessibilityHeading = true })
        val editable = activity.activityStarted && activity.standby.mediaLease != null &&
            !activity.standby.mediaStaging && activity.standby.mediaEdit == null
        addView(style.SettingLink(R.string.standby_media_import_title, "standby-media-import", "", kind = SettingLinkKind.CHOOSER) {
            activity.standby.launchMediaPicker()
        }.apply { isEnabled = editable })
        addView(hint(activity.getString(R.string.standby_media_importing)).apply {
            tag = "standby-media-importing"
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
            visibility = if (activity.standby.mediaStaging) View.VISIBLE else View.GONE
        })
        addView(style.SettingLink(R.string.standby_media_restore_title, "standby-media-restore", "", kind = SettingLinkKind.ACTION) {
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
}
