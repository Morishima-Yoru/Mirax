package me.trinitrix.mirax.ui.home

import android.os.Bundle
import android.view.View
import android.widget.EditText
import me.trinitrix.mirax.session.SessionSnapshot

/**
 * Router for the dashboard settings destinations.
 *
 * Owns the shared [SettingsStyle] kit and one module per settings page family;
 * navigation routes page signature/build/update/inline-commit and drawer chrome
 * through this seam without knowing page internals.
 */
internal class SettingsPagesHost(private val activity: MainActivity) {
    internal val style = SettingsStyle(activity)
    internal val language = LanguageSettingsPage(activity, style)
    internal val modes = ModesSettingsPage(activity, style)
    private val broadcast = BroadcastSettingsPage(activity, style)
    private val app = AppSettingsPage(activity, style)
    private val picture = PictureSettingsPage(activity, style)
    private val custom = CustomSettingsPage(activity, style)
    private val control = ControlSettingsPage(activity, style)
    private val about = AboutSettingsPage(activity, style)
    private val drawer = SettingsDrawer(activity, style)
    private val pages: Map<Page, SettingsPage> = mapOf(
        Page.BROADCAST to broadcast,
        Page.APP to app,
        Page.APPEARANCE to app,
        Page.LANGUAGE to language,
        Page.PICTURE to picture,
        Page.CUSTOM to custom,
        Page.MODES to modes,
        Page.RATES to modes,
        Page.CONTROL to control,
        Page.ABOUT to about,
    )

    /** @return Registered page module for [target], or null for standby/history destinations. */
    internal fun pageFor(target: Page): SettingsPage? = pages[target]

    /** @return Focus tag for returning focus to [target], when its module defines one. */
    internal fun returnFocusTag(target: Page): String? = pages[target]?.returnFocusTag()

    /** @return Redirect destination for a stale transient selection on [target], or null. */
    internal fun redirectTarget(target: Page, snapshot: SessionSnapshot): Page? =
        pages[target]?.redirectTarget(target, snapshot)

    /** @return Cache key for the settings page [target]. */
    internal fun signature(target: Page, snapshot: SessionSnapshot): String =
        pages[target]?.signature(target, snapshot) ?: target.name

    /**
     * Mounts the settings destination and wraps it in the shared page scroller.
     *
     * @return The tagged scroll root, or null when [target] is not a settings page.
     */
    internal fun buildPage(target: Page, snapshot: SessionSnapshot): View? {
        val page = pages[target] ?: return null
        return style.scroll(page.build(target, snapshot), page.centerContent).apply { tag = target }
    }

    /**
     * Refreshes committed values in place while user callbacks ignore programmatic changes.
     *
     * @param root Existing page root.
     * @param target Destination displayed by [root].
     * @param snapshot Confirmed values to show without invoking user actions.
     */
    internal fun updatePage(root: View, target: Page, snapshot: SessionSnapshot) {
        val page = pages[target] ?: return
        style.updatingControls = true
        try {
            page.update(root, target, snapshot)
        } finally {
            style.updatingControls = false
        }
    }

    /** Routes an inline-editing handoff to the page module owning [focused], if any. */
    internal fun commitInlineEdit(focused: EditText): Boolean =
        pages.values.any { it.commitInlineEdit(focused) }

    /** Forwards transient page state saving to every registered module. */
    internal fun saveState(outState: Bundle) {
        pages.values.forEach { it.saveState(outState) }
    }

    /** Forwards transient page state restoration to every registered module. */
    internal fun restoreState(savedInstanceState: Bundle?) {
        pages.values.forEach { it.restoreState(savedInstanceState) }
    }

    /** Refreshes the drawer menu chrome without replacing focused cards. */
    internal fun renderDrawer(snapshot: SessionSnapshot) = drawer.render(snapshot)

    internal fun bindLanguagePreference() = language.bindPreference()

    internal fun unbindLanguagePreference() = language.unbindPreference()
}
