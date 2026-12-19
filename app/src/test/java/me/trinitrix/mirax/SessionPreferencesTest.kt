package me.trinitrix.mirax

import android.content.SharedPreferences
import com.google.common.truth.Truth.assertThat
import me.trinitrix.mirax.broadcast.AutoStopDefaults
import me.trinitrix.mirax.data.history.TestConnectionHistory
import me.trinitrix.mirax.session.ControlPanelEntry
import me.trinitrix.mirax.session.LanguagePreference
import me.trinitrix.mirax.session.MiraxSession
import me.trinitrix.mirax.session.PictureScale
import me.trinitrix.mirax.session.SessionAction
import me.trinitrix.mirax.session.SessionSettings
import me.trinitrix.mirax.session.SessionSettingsModule
import me.trinitrix.mirax.session.SessionSettingsSchema
import me.trinitrix.mirax.session.SettingsIntent
import me.trinitrix.mirax.session.SettingsPersistence
import me.trinitrix.mirax.session.SettingsValue
import me.trinitrix.mirax.session.StandardVideoModes
import org.junit.Test

/**
 * Preference defaults, legacy key round-trips and changed-key commits through
 * the settings module seam and its SharedPreferences adapter.
 */
class SessionPreferencesTest {

    @Test
    fun sessionSettings_defaultsIncludeControlPanelAndOrientationLock() {
        val settings = SessionSettings()

        assertThat(settings.controlPanelEnabled).isTrue()
        assertThat(settings.controlPanelEntry).isEqualTo(ControlPanelEntry.FLOATING_BUTTON)
        assertThat(settings.orientationLockEnabled).isFalse()
        assertThat(settings.timestampedVsyncEnabled).isFalse()
    }

    @Test
    fun sessionSettings_defaultsMatchFreshInstall() {
        val defaults = SessionSettings(
            advertisingEnabled = false,
            languagePreference = LanguagePreference.FOLLOW_SYSTEM,
            displayNameOverride = null,
            preferredMode = null,
            checkedStandardModes = StandardVideoModes.DEFAULT_CHECKED,
            maxVideoBitrateBps = StandardVideoModes.BITRATE_CAP_BPS,
            provisioningConsumed = false,
            floatingBallEnabled = true,
            pictureScale = PictureScale.PROPORTIONAL,
            customModes = emptyList(),
            autoAddWmSizeOnConnect = true,
            touchEnabled = true,
            showDebugMessages = true,
            showDebugOverlay = false,
            cameraCutoutAffectsLayout = false,
            broadcastAutoStopMinutes = 5,
            controlPanelEnabled = true,
            controlPanelEntry = ControlPanelEntry.FLOATING_BUTTON,
            orientationLockEnabled = false,
        )

        assertThat(SessionSettings()).isEqualTo(defaults)
    }

    @Test
    fun broadcastAutoStopMinutes_missingKey_fallsBackToBuildDefault() {
        val persistence = MemoryPersistence()
        assertThat(persistence.values.containsKey(SessionSettingsSchema.KEY_BROADCAST_AUTO_STOP_MINUTES)).isFalse()
        assertThat(SessionSettingsModule.load(persistence).projection().broadcastAutoStopMinutes)
            .isEqualTo(AutoStopDefaults.DEFAULT_MINUTES)
    }

    @Test
    fun preventGestureExit_defaultsAndMissingUpgradeKeyAreOff() {
        val persistence = MemoryPersistence(
            mapOf(
                SessionSettingsSchema.KEY_TOUCH_ENABLED to SettingsValue.Bool(false),
                SessionSettingsSchema.KEY_ORIENTATION_LOCK_ENABLED to SettingsValue.Bool(true),
            ),
        )
        assertThat(SessionSettings().preventGestureExit).isFalse()
        assertThat(persistence.values.containsKey(SessionSettingsSchema.KEY_PREVENT_GESTURE_EXIT)).isFalse()
        val loaded = SessionSettingsModule.load(persistence).projection()
        assertThat(loaded.preventGestureExit).isFalse()
        assertThat(loaded.touchEnabled).isFalse()
        assertThat(loaded.orientationLockEnabled).isTrue()
    }

    @Test
    fun preventGestureExit_roundTripsOnAndOff_withoutChangingTouch() {
        val persistence = MemoryPersistence(
            mapOf(SessionSettingsSchema.KEY_TOUCH_ENABLED to SettingsValue.Bool(false)),
        )
        val module = SessionSettingsModule.load(persistence)

        for (enabled in listOf(true, false)) {
            module.handle(SettingsIntent.SetPreventGestureExit(enabled))
            module.commit(persistence)

            assertThat(
                (persistence.values[SessionSettingsSchema.KEY_PREVENT_GESTURE_EXIT] as SettingsValue.Bool).value,
            ).isEqualTo(enabled)
            val loaded = SessionSettingsModule.load(persistence).projection()
            assertThat(loaded.preventGestureExit).isEqualTo(enabled)
            assertThat(loaded.touchEnabled).isFalse()
        }
    }

    @Test
    fun preventGestureExit_bulkExportSaveLoadAndNewSession_roundTripsOnAndOff() {
        val persistence = MemoryPersistence(
            mapOf(SessionSettingsSchema.KEY_TOUCH_ENABLED to SettingsValue.Bool(false)),
        )
        val session = MiraxSession(SessionSettingsModule.load(persistence).projection(), TestConnectionHistory())

        for (enabled in listOf(true, false)) {
            session.handle(SessionAction.SetPreventGestureExit(enabled))
            session.commitSettings(persistence)

            assertThat(
                (persistence.values[SessionSettingsSchema.KEY_PREVENT_GESTURE_EXIT] as SettingsValue.Bool).value,
            ).isEqualTo(enabled)
            val loaded = SessionSettingsModule.load(persistence).projection()
            assertThat(loaded.preventGestureExit).isEqualTo(enabled)
            assertThat(loaded.touchEnabled).isFalse()
            val reloaded = MiraxSession(loaded, TestConnectionHistory())
            assertThat(reloaded.snapshot().preventGestureExit).isEqualTo(enabled)
            assertThat(reloaded.exportSettings().preventGestureExit).isEqualTo(enabled)
            assertThat(reloaded.snapshot().touchEnabled).isFalse()
        }
    }

    @Test
    fun timestampedVsync_defaultsAndMissingUpgradeKeyAreOff() {
        val persistence = MemoryPersistence(
            mapOf(
                SessionSettingsSchema.KEY_TOUCH_ENABLED to SettingsValue.Bool(false),
                SessionSettingsSchema.KEY_PREVENT_GESTURE_EXIT to SettingsValue.Bool(true),
            ),
        )
        assertThat(persistence.values.containsKey(SessionSettingsSchema.KEY_TIMESTAMPED_VSYNC_ENABLED)).isFalse()
        val loaded = SessionSettingsModule.load(persistence).projection()
        assertThat(loaded.timestampedVsyncEnabled).isFalse()
        assertThat(loaded.touchEnabled).isFalse()
        assertThat(loaded.preventGestureExit).isTrue()
    }

    @Test
    fun timestampedVsync_roundTripsOnAndOff() {
        val persistence = MemoryPersistence()
        val module = SessionSettingsModule.load(persistence)
        for (enabled in listOf(true, false)) {
            module.handle(SettingsIntent.SetTimestampedVsyncEnabled(enabled))
            module.commit(persistence)
            assertThat(
                (persistence.values[SessionSettingsSchema.KEY_TIMESTAMPED_VSYNC_ENABLED] as SettingsValue.Bool).value,
            ).isEqualTo(enabled)
            assertThat(SessionSettingsModule.load(persistence).projection().timestampedVsyncEnabled).isEqualTo(enabled)
        }
    }

    @Test
    fun commit_writesOnlyChangedKeysAndSkipsNoOp() {
        val persistence = MemoryPersistence()
        val module = SessionSettingsModule.load(persistence)

        module.commit(persistence)
        assertThat(persistence.applied).isEmpty()

        module.handle(SettingsIntent.SetTouchEnabled(false))
        module.commit(persistence)
        assertThat(persistence.applied).containsExactly(
            mapOf(SessionSettingsSchema.KEY_TOUCH_ENABLED to SettingsValue.Bool(false)),
        )

        module.handle(SettingsIntent.SetControlPanelEnabled(false))
        module.commit(persistence)
        assertThat(persistence.applied.last()).containsExactly(
            SessionSettingsSchema.KEY_CONTROL_PANEL_ENABLED,
            SettingsValue.Bool(false),
        )
    }

    @Test
    fun showDebugMessagesChoice_writesChosenKeyOnFirstChange() {
        val persistence = MemoryPersistence()
        val module = SessionSettingsModule.load(persistence)

        module.handle(SettingsIntent.SetShowDebugMessages(false))
        module.commit(persistence)
        assertThat(persistence.applied.single()).containsExactly(
            SessionSettingsSchema.KEY_DEBUG_MESSAGES,
            SettingsValue.Bool(false),
            SessionSettingsSchema.KEY_DEBUG_MESSAGES_CHOSEN,
            SettingsValue.Bool(true),
        )
        assertThat(SessionSettingsModule.load(persistence).projection().showDebugMessages).isFalse()

        module.handle(SettingsIntent.SetShowDebugMessages(true))
        module.commit(persistence)
        assertThat(persistence.applied.last()).containsExactly(
            SessionSettingsSchema.KEY_DEBUG_MESSAGES,
            SettingsValue.Bool(true),
        )
    }

    @Test
    fun displayNameOverride_sanitizesAndClearsLegacyPair() {
        val persistence = MemoryPersistence()
        val module = SessionSettingsModule.load(persistence)

        module.handle(SettingsIntent.SetDisplayNameOverride("  My/Phone "))
        module.commit(persistence)
        assertThat((persistence.values[SessionSettingsSchema.KEY_DISPLAY_NAME_OVERRIDE] as SettingsValue.Str).value)
            .isEqualTo("MyPhone")
        assertThat((persistence.values[SessionSettingsSchema.KEY_HAS_DISPLAY_NAME_OVERRIDE] as SettingsValue.Bool).value)
            .isTrue()

        module.handle(SettingsIntent.SetDisplayNameOverride(null))
        module.commit(persistence)
        assertThat(persistence.values.containsKey(SessionSettingsSchema.KEY_DISPLAY_NAME_OVERRIDE)).isFalse()
        assertThat((persistence.values[SessionSettingsSchema.KEY_HAS_DISPLAY_NAME_OVERRIDE] as SettingsValue.Bool).value)
            .isFalse()
    }

    @Test
    fun showDebugOverlay_isRuntimeOnlyAndNotPersisted() {
        val persistence = MemoryPersistence()
        val module = SessionSettingsModule.load(persistence)

        module.handle(SettingsIntent.SetShowDebugOverlay(true))
        assertThat(module.projection().showDebugOverlay).isTrue()
        module.commit(persistence)
        assertThat(persistence.applied).isEmpty()
        assertThat(SessionSettingsModule.load(persistence).projection().showDebugOverlay).isFalse()
    }

    @Test
    fun autoStopMinutes_andBitrateClampThroughSchema() {
        val module = SessionSettingsModule(SessionSettings())
        module.handle(SettingsIntent.SetBroadcastAutoStopMinutes(-3))
        assertThat(module.projection().broadcastAutoStopMinutes).isEqualTo(1)
        module.handle(SettingsIntent.SetBroadcastAutoStopMinutes(200))
        assertThat(module.projection().broadcastAutoStopMinutes).isEqualTo(180)
        module.handle(SettingsIntent.SetMaxVideoBitrateBps(Long.MAX_VALUE))
        assertThat(module.projection().maxVideoBitrateBps).isEqualTo(StandardVideoModes.BITRATE_CAP_BPS)
    }

    @Test
    fun adapter_readsAndWritesTypedValuesAndRemovesNull() {
        val shared = FakeSharedPreferences()
        val adapter = SessionPreferences(shared)

        assertThat(adapter.commitLanguageRaw("ENGLISH")).isTrue()
        assertThat(adapter.readLanguageRaw()).isEqualTo("ENGLISH")

        adapter.applyChanges(
            mapOf(
                SessionSettingsSchema.KEY_TOUCH_ENABLED to SettingsValue.Bool(false),
                SessionSettingsSchema.KEY_PICTURE_SCALE to SettingsValue.Str(PictureScale.ACTUAL.name),
                SessionSettingsSchema.KEY_MAX_VIDEO_BITRATE_BPS to SettingsValue.LongValue(12_000_000L),
                SessionSettingsSchema.KEY_BROADCAST_AUTO_STOP_MINUTES to SettingsValue.Integer(9),
                SessionSettingsSchema.KEY_CHECKED_STANDARD_MODES to SettingsValue.StringSet(setOf("1280x720@60")),
            ),
        )
        assertThat(adapter.readAll()[SessionSettingsSchema.KEY_TOUCH_ENABLED]).isEqualTo(SettingsValue.Bool(false))
        assertThat(adapter.readAll()[SessionSettingsSchema.KEY_PICTURE_SCALE])
            .isEqualTo(SettingsValue.Str(PictureScale.ACTUAL.name))
        assertThat(adapter.readAll()[SessionSettingsSchema.KEY_MAX_VIDEO_BITRATE_BPS])
            .isEqualTo(SettingsValue.LongValue(12_000_000L))
        assertThat(adapter.readAll()[SessionSettingsSchema.KEY_CHECKED_STANDARD_MODES])
            .isEqualTo(SettingsValue.StringSet(setOf("1280x720@60")))

        adapter.commitChanges(mapOf(SessionSettingsSchema.KEY_TOUCH_ENABLED to null))
        assertThat(adapter.readValue(SessionSettingsSchema.KEY_TOUCH_ENABLED)).isNull()
        assertThat(adapter.readAll()).doesNotContainKey(SessionSettingsSchema.KEY_TOUCH_ENABLED)
    }

    @Test
    fun adapter_moduleRoundTripUsesLegacyKeys() {
        val shared = FakeSharedPreferences()
        val adapter = SessionPreferences(shared)
        val module = SessionSettingsModule.load(adapter)
        module.handle(SettingsIntent.SetTouchEnabled(false))
        module.handle(SettingsIntent.SetPictureScale(PictureScale.MATCH_EDGES))
        module.handle(SettingsIntent.SetFloatingBallEnabled(false))
        module.commit(adapter)

        val reloaded = SessionSettingsModule.load(SessionPreferences(shared)).projection()
        assertThat(reloaded.touchEnabled).isFalse()
        assertThat(reloaded.pictureScale).isEqualTo(PictureScale.MATCH_EDGES)
        assertThat(reloaded.floatingBallEnabled).isFalse()
        assertThat(shared.map[SessionSettingsSchema.KEY_TOUCH_ENABLED]).isEqualTo(false)
        assertThat(shared.map[SessionSettingsSchema.KEY_PICTURE_SCALE]).isEqualTo(PictureScale.MATCH_EDGES.name)
    }

    /** In-memory raw seam recording applied and synced change batches. */
    private class MemoryPersistence(
        initial: Map<String, SettingsValue> = emptyMap(),
    ) : SettingsPersistence {
        val values: MutableMap<String, SettingsValue> = LinkedHashMap(initial)
        val applied: MutableList<Map<String, SettingsValue?>> = mutableListOf()
        val committed: MutableList<Map<String, SettingsValue?>> = mutableListOf()

        override fun readAll(): Map<String, SettingsValue> = values.toMap()
        override fun readValue(key: String): SettingsValue? = values[key]

        override fun applyChanges(changes: Map<String, SettingsValue?>) {
            applied += changes
            write(changes)
        }

        override fun commitChanges(changes: Map<String, SettingsValue?>): Boolean {
            committed += changes
            write(changes)
            return true
        }

        private fun write(changes: Map<String, SettingsValue?>) {
            for ((key, value) in changes) {
                if (value == null) values.remove(key) else values[key] = value
            }
        }
    }

    /** Minimal typed SharedPreferences double for adapter codec tests. */
    private class FakeSharedPreferences : SharedPreferences {
        val map: MutableMap<String, Any> = LinkedHashMap()

        override fun getAll(): Map<String, *> = map.toMap()
        override fun getString(key: String, defValue: String?): String? = map[key] as? String ?: defValue
        override fun getStringSet(key: String, defValues: Set<String>?): Set<String>? =
            map[key]?.let { (it as Set<*>).filterIsInstance<String>().toSet() } ?: defValues
        override fun getInt(key: String, defValue: Int): Int = map[key] as? Int ?: defValue
        override fun getLong(key: String, defValue: Long): Long = map[key] as? Long ?: defValue
        override fun getFloat(key: String, defValue: Float): Float = map[key] as? Float ?: defValue
        override fun getBoolean(key: String, defValue: Boolean): Boolean = map[key] as? Boolean ?: defValue
        override fun contains(key: String): Boolean = map.containsKey(key)
        override fun edit(): SharedPreferences.Editor = object : SharedPreferences.Editor {
            private val pending = LinkedHashMap<String, Any?>()
            private val removals = HashSet<String>()
            private var clear = false

            override fun putString(key: String, value: String?): SharedPreferences.Editor = apply {
                if (value == null) removals += key else pending[key] = value
            }
            override fun putStringSet(key: String, values: Set<String>?): SharedPreferences.Editor = apply {
                if (values == null) removals += key else pending[key] = values.toSet()
            }
            override fun putInt(key: String, value: Int): SharedPreferences.Editor = apply { pending[key] = value }
            override fun putLong(key: String, value: Long): SharedPreferences.Editor = apply { pending[key] = value }
            override fun putFloat(key: String, value: Float): SharedPreferences.Editor = apply { pending[key] = value }
            override fun putBoolean(key: String, value: Boolean): SharedPreferences.Editor = apply { pending[key] = value }
            override fun remove(key: String): SharedPreferences.Editor = apply { removals += key }
            override fun clear(): SharedPreferences.Editor = apply { clear = true }
            override fun commit(): Boolean {
                apply()
                return true
            }
            override fun apply() {
                if (clear) map.clear()
                removals.forEach { map.remove(it) }
                pending.forEach { (key, value) -> if (value != null) map[key] = value }
            }
        }
        override fun registerOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener) = Unit
        override fun unregisterOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener) = Unit
    }
}
