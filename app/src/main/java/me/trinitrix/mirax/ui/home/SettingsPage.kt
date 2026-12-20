package me.trinitrix.mirax.ui.home

import android.os.Bundle
import android.view.View
import android.widget.EditText
import android.widget.LinearLayout
import me.trinitrix.mirax.session.SessionSnapshot

/** Dashboard page identity shared by the home hosts. */
internal typealias Page = me.trinitrix.mirax.session.StandbyDestination

/** One settings destination: builds its page, refreshes values in place and owns its inline edits. */
internal interface SettingsPage {
    /** Whether the content column is centered when narrower than the style cap. */
    val centerContent: Boolean get() = false

    /**
     * @param page Destination being shown (a module may own more than one page).
     * @param snapshot Published session values.
     * @return Cache key for content that cannot be refreshed in place.
     */
    fun signature(page: Page, snapshot: SessionSnapshot): String = page.name

    /** Mounts a fresh page for [page]. */
    fun build(page: Page, snapshot: SessionSnapshot): LinearLayout

    /** Refreshes committed values without replacing controls that hold focus or drafts. */
    fun update(root: View, page: Page, snapshot: SessionSnapshot) = Unit

    /** Commits inline editing owned by this page; true when [focused] belonged here. */
    fun commitInlineEdit(focused: EditText): Boolean = false

    /** @return Focus tag to restore when returning to this page, or null for its link tag. */
    fun returnFocusTag(): String? = null

    /** @return Destination to redirect to when this page's transient selection is stale. */
    fun redirectTarget(page: Page, snapshot: SessionSnapshot): Page? = null

    /** Saves page-local transient UI state that is not part of settings persistence. */
    fun saveState(outState: Bundle) = Unit

    /** Restores page-local transient UI state. */
    fun restoreState(savedInstanceState: Bundle?) = Unit
}
