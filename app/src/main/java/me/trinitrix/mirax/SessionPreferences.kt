package me.trinitrix.mirax

import android.content.Context
import android.content.SharedPreferences
import me.trinitrix.mirax.session.SessionSettingsSchema
import me.trinitrix.mirax.session.SettingsPersistence
import me.trinitrix.mirax.session.SettingsValue

/**
 * SharedPreferences adapter behind the settings module seam. It owns raw
 * `mirax_session` storage only; schema, defaults and validation live in
 * [me.trinitrix.mirax.session.SessionSettingsModule].
 */
internal class SessionPreferences internal constructor(
    private val preferences: SharedPreferences,
) : SettingsPersistence {

    constructor(context: Context) : this(
        context.applicationContext.getSharedPreferences(
            SessionSettingsSchema.PREFS_NAME,
            Context.MODE_PRIVATE,
        ),
    )

    override fun readAll(): Map<String, SettingsValue> =
        preferences.all.mapNotNull { (key, value) -> toValue(value)?.let { key to it } }.toMap()

    override fun readValue(key: String): SettingsValue? {
        if (!preferences.contains(key)) return null
        return toValue(preferences.all[key])
    }

    override fun applyChanges(changes: Map<String, SettingsValue?>) {
        val editor = editorFor(changes)
        editor.apply()
    }

    override fun commitChanges(changes: Map<String, SettingsValue?>): Boolean =
        editorFor(changes).commit()

    internal fun readLanguageRaw(): String? = when (val value = readValue(SessionSettingsSchema.KEY_LANGUAGE)) {
        null -> null
        is SettingsValue.Str -> value.value
        else -> throw ClassCastException("language_preference is not a String")
    }

    internal fun commitLanguageRaw(raw: String?): Boolean = commitChanges(
        mapOf(SessionSettingsSchema.KEY_LANGUAGE to raw?.let(SettingsValue::Str)),
    )

    private fun editorFor(changes: Map<String, SettingsValue?>): SharedPreferences.Editor {
        val editor = preferences.edit()
        for ((key, value) in changes) {
            when (value) {
                null -> editor.remove(key)
                is SettingsValue.Bool -> editor.putBoolean(key, value.value)
                is SettingsValue.Str -> editor.putString(key, value.value)
                is SettingsValue.Integer -> editor.putInt(key, value.value)
                is SettingsValue.LongValue -> editor.putLong(key, value.value)
                is SettingsValue.StringSet -> editor.putStringSet(key, value.value)
            }
        }
        return editor
    }

    private fun toValue(value: Any?): SettingsValue? = when (value) {
        is Boolean -> SettingsValue.Bool(value)
        is String -> SettingsValue.Str(value)
        is Int -> SettingsValue.Integer(value)
        is Long -> SettingsValue.LongValue(value)
        is Set<*> -> SettingsValue.StringSet(value.filterIsInstance<String>().toSet())
        else -> null
    }
}
