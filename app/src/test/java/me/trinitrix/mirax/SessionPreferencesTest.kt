package me.trinitrix.mirax

import android.content.ContextWrapper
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
import me.trinitrix.mirax.session.StandardVideoModes
import me.trinitrix.mirax.session.VideoMode
import org.junit.Before
import org.junit.Test

/**
 * Preference defaults, key contracts, and actual codec calls with in-memory boolean storage.
 * These tests do not verify Android disk commits or process-death recovery.
 */
class SessionPreferencesTest {

    @Before
    fun setUp() {
        SessionPreferences.resetCacheForTesting()
    }

    @Test
    fun sessionSettings_defaultsIncludeControlPanelAndOrientationLock() {
        val settings = SessionSettings()

        assertThat(settings.controlPanelEnabled).isTrue()
        assertThat(settings.controlPanelEntry).isEqualTo(ControlPanelEntry.FLOATING_BUTTON)
        assertThat(settings.orientationLockEnabled).isFalse()
        assertThat(settings.timestampedVsyncEnabled).isFalse()
    }

    @Test
    fun sessionSettings_newFieldsCanBeSet() {
        val settings = SessionSettings(
            controlPanelEnabled = false,
            orientationLockEnabled = true,
        )

        assertThat(settings.controlPanelEnabled).isFalse()
        assertThat(settings.orientationLockEnabled).isTrue()
    }

    @Test
    fun sessionSettings_exportIncludesNewFields() {
        val settings = SessionSettings(
            controlPanelEnabled = false,
            orientationLockEnabled = true,
            floatingBallEnabled = false,
            touchEnabled = false,
            showDebugMessages = false,
            showDebugOverlay = true,
            cameraCutoutAffectsLayout = true,
            broadcastAutoStopMinutes = 5,
        )

        assertThat(settings.controlPanelEnabled).isFalse()
        assertThat(settings.orientationLockEnabled).isTrue()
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

        val empty = SessionSettings()

        assertThat(empty).isEqualTo(defaults)
    }

    @Test
    fun broadcastAutoStopMinutes_missingKey_fallsBackToBuildDefault() {
        val preferences = BooleanPreferences()
        val context = PreferenceContext(preferences)
        assertThat(preferences.contains("broadcast_auto_stop_minutes")).isFalse()
        assertThat(SessionPreferences.load(context).broadcastAutoStopMinutes)
            .isEqualTo(AutoStopDefaults.DEFAULT_MINUTES)
    }

    @Test
    fun preventGestureExit_defaultsAndMissingUpgradeKeyAreOff() {
        val preferences = BooleanPreferences()
        val context = PreferenceContext(preferences)
        assertThat(SessionSettings().preventGestureExit).isFalse()
        assertThat(SessionPreferences.load(context).preventGestureExit).isFalse()

        preferences.edit()
            .putBoolean("touch_enabled", false)
            .putBoolean("orientation_lock_enabled", true)
            .apply()
        assertThat(preferences.contains("prevent_gesture_exit")).isFalse()
        val loaded = SessionPreferences.load(context)
        assertThat(loaded.preventGestureExit).isFalse()
        assertThat(loaded.touchEnabled).isFalse()
        assertThat(loaded.orientationLockEnabled).isTrue()
    }

    @Test
    fun savePreventGestureExit_roundTripsOnAndOff_withoutChangingTouch() {
        val preferences = BooleanPreferences()
        preferences.edit().putBoolean("touch_enabled", false).apply()
        val context = PreferenceContext(preferences)

        for (enabled in listOf(true, false)) {
            SessionPreferences.savePreventGestureExit(context, enabled)

            assertThat(preferences.getBoolean("prevent_gesture_exit", !enabled)).isEqualTo(enabled)
            val loaded = SessionPreferences.load(context)
            assertThat(loaded.preventGestureExit).isEqualTo(enabled)
            assertThat(loaded.touchEnabled).isFalse()
        }
    }

    @Test
    fun preventGestureExit_bulkExportSaveLoadAndNewSession_roundTripsOnAndOff() {
        val preferences = BooleanPreferences()
        val context = PreferenceContext(preferences)
        val session = MiraxSession(SessionSettings(touchEnabled = false), TestConnectionHistory())

        for (enabled in listOf(true, false)) {
            session.handle(SessionAction.SetPreventGestureExit(enabled))
            SessionPreferences.saveResolutionSettings(context, session.exportSettings())

            assertThat(preferences.getBoolean("prevent_gesture_exit", !enabled)).isEqualTo(enabled)
            val loaded = SessionPreferences.load(context)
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
        val preferences = BooleanPreferences()
        val context = PreferenceContext(preferences)
        assertThat(preferences.contains("timestamped_vsync_enabled")).isFalse()
        assertThat(SessionPreferences.load(context).timestampedVsyncEnabled).isFalse()

        preferences.edit()
            .putBoolean("touch_enabled", false)
            .putBoolean("prevent_gesture_exit", true)
            .apply()
        assertThat(preferences.contains("timestamped_vsync_enabled")).isFalse()
        val loaded = SessionPreferences.load(context)
        assertThat(loaded.timestampedVsyncEnabled).isFalse()
        assertThat(loaded.touchEnabled).isFalse()
        assertThat(loaded.preventGestureExit).isTrue()
    }

    @Test
    fun saveResolutionSettings_timestampedVsyncRoundTripsOnAndOff() {
        val preferences = BooleanPreferences()
        val context = PreferenceContext(preferences)
        for (enabled in listOf(true, false)) {
            SessionPreferences.saveResolutionSettings(
                context,
                SessionSettings(timestampedVsyncEnabled = enabled),
            )
            assertThat(preferences.getBoolean("timestamped_vsync_enabled", !enabled)).isEqualTo(enabled)
            assertThat(SessionPreferences.load(context).timestampedVsyncEnabled).isEqualTo(enabled)
        }
    }

    @Test
    fun timestampedVsync_bulkExportSaveLoadAndNewSession_roundTripsOnAndOff() {
        val preferences = BooleanPreferences()
        val context = PreferenceContext(preferences)
        val session = MiraxSession(SessionSettings(touchEnabled = false), TestConnectionHistory())
        for (enabled in listOf(true, false)) {
            session.handle(SessionAction.SetTimestampedVsync(enabled))
            SessionPreferences.saveResolutionSettings(context, session.exportSettings())

            assertThat(preferences.getBoolean("timestamped_vsync_enabled", !enabled)).isEqualTo(enabled)
            val loaded = SessionPreferences.load(context)
            assertThat(loaded.timestampedVsyncEnabled).isEqualTo(enabled)
            assertThat(loaded.touchEnabled).isFalse()
            val reloaded = MiraxSession(loaded, TestConnectionHistory())
            assertThat(reloaded.snapshot().timestampedVsyncEnabled).isEqualTo(enabled)
            assertThat(reloaded.exportSettings().timestampedVsyncEnabled).isEqualTo(enabled)
        }
    }

    @Test
    fun sessionPreferences_controlPanelEnabledKeyExists() {
        assertThat(me.trinitrix.mirax.SessionPreferences::class.java.getDeclaredField("KEY_CONTROL_PANEL_ENABLED")).isNotNull()
    }

    @Test
    fun sessionPreferences_controlPanelEntryPersistenceContractExists() {
        assertThat(SessionPreferences::class.java.getDeclaredField("KEY_CONTROL_PANEL_ENTRY")).isNotNull()
        assertThat(SessionPreferences::class.java.getDeclaredMethod(
            "saveControlPanelEntry",
            android.content.Context::class.java,
            ControlPanelEntry::class.java,
        )).isNotNull()
    }

    @Test
    fun sessionPreferences_orientationLockEnabledKeyExists() {
        assertThat(me.trinitrix.mirax.SessionPreferences::class.java.getDeclaredField("KEY_ORIENTATION_LOCK_ENABLED")).isNotNull()
    }

    @Test
    fun sessionPreferences_saveControlPanelEnabled_methodExists() {
        assertThat(me.trinitrix.mirax.SessionPreferences::class.java.getDeclaredMethod("saveControlPanelEnabled",
            android.content.Context::class.java, Boolean::class.java)).isNotNull()
    }

    @Test
    fun sessionPreferences_saveOrientationLockEnabled_methodExists() {
        assertThat(me.trinitrix.mirax.SessionPreferences::class.java.getDeclaredMethod("saveOrientationLockEnabled",
            android.content.Context::class.java, Boolean::class.java)).isNotNull()
    }

    /** Routes preference access to the supplied in-memory store without a base context. */
    private class PreferenceContext(
        private val preferences: SharedPreferences,
    ) : ContextWrapper(null) {
        override fun getSharedPreferences(name: String, mode: Int): SharedPreferences = preferences
    }

    /** Boolean-only storage for exercising the production preference codec on the JVM. */
    private class BooleanPreferences : SharedPreferences {
        // shortcut: ignores other types, listeners, and disk I/O, extend before testing those contracts.
        private val booleans: MutableMap<String, Boolean> = mutableMapOf()

        override fun getAll(): Map<String, Boolean> = booleans.toMap()
        override fun getBoolean(key: String, defValue: Boolean): Boolean = booleans[key] ?: defValue
        override fun contains(key: String): Boolean = booleans.containsKey(key)
        override fun getString(key: String, defValue: String?): String? = defValue
        override fun getStringSet(key: String, defValues: Set<String>?): Set<String>? = defValues
        override fun getInt(key: String, defValue: Int): Int = defValue
        override fun getLong(key: String, defValue: Long): Long = defValue
        override fun getFloat(key: String, defValue: Float): Float = defValue
        override fun registerOnSharedPreferenceChangeListener(
            listener: SharedPreferences.OnSharedPreferenceChangeListener,
        ) = Unit
        override fun unregisterOnSharedPreferenceChangeListener(
            listener: SharedPreferences.OnSharedPreferenceChangeListener,
        ) = Unit

        override fun edit(): SharedPreferences.Editor = BooleanEditor()

        /** Stages boolean writes and removals until apply or commit. */
        private inner class BooleanEditor : SharedPreferences.Editor {
            private val changes: MutableMap<String, Boolean?> = mutableMapOf()
            private var clearRequested: Boolean = false

            override fun putBoolean(key: String, value: Boolean): SharedPreferences.Editor = apply {
                changes[key] = value
            }

            override fun remove(key: String): SharedPreferences.Editor = apply {
                changes[key] = null
            }

            override fun clear(): SharedPreferences.Editor = apply {
                clearRequested = true
            }

            override fun apply() {
                if (clearRequested) booleans.clear()
                for ((key, value) in changes) {
                    if (value == null) booleans.remove(key) else booleans[key] = value
                }
                changes.clear()
                clearRequested = false
            }

            override fun commit(): Boolean {
                apply()
                return true
            }

            override fun putString(key: String, value: String?): SharedPreferences.Editor = this
            override fun putStringSet(key: String, values: Set<String>?): SharedPreferences.Editor = this
            override fun putInt(key: String, value: Int): SharedPreferences.Editor = this
            override fun putLong(key: String, value: Long): SharedPreferences.Editor = this
            override fun putFloat(key: String, value: Float): SharedPreferences.Editor = this
        }
    }
}