package me.trinitrix.mirax.ui.home

import android.app.Activity
import android.view.View
import android.widget.Space
import me.trinitrix.mirax.session.SessionSnapshot

/**
 * Release placeholder for the build-type Advanced-page extra entry.
 *
 * The debug source set provides the real entry with the same fully qualified
 * name; each build type compiles exactly one of the two, so the release APK
 * has no extra control, label or navigation.
 */
internal object ExtraAdvancedEntryView {
    /**
     * Build the release placeholder.
     *
     * @param activity host used to create the view.
     * @param snapshot current session state, unused in release.
     * @return An empty placeholder with no extra control.
     */
    fun build(activity: Activity, snapshot: SessionSnapshot): View = Space(activity)

    /**
     * Release has no entry state to refresh.
     *
     * @param root Advanced page root, unused in release.
     * @param snapshot current session state, unused in release.
     */
    fun update(root: View, snapshot: SessionSnapshot) = Unit
}
