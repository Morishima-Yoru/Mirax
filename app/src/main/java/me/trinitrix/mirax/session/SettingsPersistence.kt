package me.trinitrix.mirax.session

/** Raw typed preference value exchanged across the settings persistence seam. */
internal sealed interface SettingsValue {
    data class Bool(val value: Boolean) : SettingsValue
    data class Str(val value: String) : SettingsValue
    data class Integer(val value: Int) : SettingsValue
    data class LongValue(val value: Long) : SettingsValue
    data class StringSet(val value: Set<String>) : SettingsValue
}

/**
 * Raw key-value seam behind the settings module. Adapters own storage I/O only;
 * schema, defaults, validation and change calculation live in the module.
 */
internal interface SettingsPersistence {
    fun readAll(): Map<String, SettingsValue>
    fun readValue(key: String): SettingsValue?
    fun applyChanges(changes: Map<String, SettingsValue?>)
    fun commitChanges(changes: Map<String, SettingsValue?>): Boolean
}
