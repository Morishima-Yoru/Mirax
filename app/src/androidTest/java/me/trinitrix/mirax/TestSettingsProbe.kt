package me.trinitrix.mirax

import android.content.Context
import me.trinitrix.mirax.session.SessionSettings
import me.trinitrix.mirax.session.SessionSettingsModule
import me.trinitrix.mirax.session.SettingsIntent

/** Android-test access to the single settings seam; never writes preferences directly. */
internal object TestSettingsProbe {
    fun persisted(context: Context): SessionSettings =
        SessionSettingsModule.load(SessionPreferences(context)).projection()

    fun applyAndCommit(context: Context, intent: SettingsIntent) {
        val session = MiraxApp.instance.session
        session.handle(intent)
        session.commitSettings(SessionPreferences(context))
    }
}
