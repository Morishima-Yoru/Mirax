package me.trinitrix.mirax

import android.content.Context
import android.util.Log
import androidx.annotation.VisibleForTesting
import me.trinitrix.mirax.broadcast.AutoStopDefaults
import me.trinitrix.mirax.session.ControlPanelEntry
import me.trinitrix.mirax.session.LanguagePreference
import me.trinitrix.mirax.session.PictureScale
import me.trinitrix.mirax.session.SessionSettings
import me.trinitrix.mirax.session.StandardVideoModes
import me.trinitrix.mirax.session.VideoMode

/**
 * Persists session settings across process death. Defaults match a fresh install.
 */
object SessionPreferences {
    private const val PREFS = "mirax_session"
    private const val KEY_ADVERTISING = "advertising_enabled"
    private const val KEY_LANGUAGE = "language_preference"
    private const val KEY_DISPLAY_NAME_OVERRIDE = "display_name_override"
    private const val KEY_HAS_DISPLAY_NAME_OVERRIDE = "has_display_name_override"
    private const val KEY_PREFERRED_MODE = "preferred_mode"
    private const val KEY_CHECKED_STANDARD_MODES = "checked_standard_modes"
    private const val KEY_PROVISIONING_CONSUMED = "provisioning_consumed"
    private const val KEY_MAX_VIDEO_BITRATE_BPS = "max_video_bitrate_bps"
    private const val KEY_FLOATING_BALL_ENABLED = "floating_ball_enabled"
    private const val KEY_PICTURE_SCALE = "picture_scale"
    private const val KEY_CUSTOM_MODES = "custom_modes"
    private const val KEY_AUTO_WM_SIZE = "auto_wm_size_on_connect"
    private const val KEY_TOUCH_ENABLED = "touch_enabled"
    private const val KEY_DEBUG_MESSAGES = "show_debug_messages"
    /** Written once the user has a choice under the default-on rule. Absent means on. */
    private const val KEY_DEBUG_MESSAGES_CHOSEN = "show_debug_messages_chosen"
    private const val KEY_CAMERA_CUTOUT_AFFECTS_LAYOUT = "camera_cutout_affects_layout"
    private const val KEY_BROADCAST_AUTO_STOP_MINUTES = "broadcast_auto_stop_minutes"
    private const val KEY_CONTROL_PANEL_ENABLED = "control_panel_enabled"
    private const val KEY_CONTROL_PANEL_ENTRY = "control_panel_entry"
    private const val KEY_ORIENTATION_LOCK_ENABLED = "orientation_lock_enabled"
    private const val KEY_PREVENT_GESTURE_EXIT = "prevent_gesture_exit"
    private const val KEY_TIMESTAMPED_VSYNC_ENABLED = "timestamped_vsync_enabled"

    /** Last settings written by [saveResolutionSettings]; skips redundant startup writes. */
    @Volatile
    private var lastSavedResolutionSettings: SessionSettings? = null

    /** Clears the write cache so tests observe real persistence. */
    @VisibleForTesting
    fun resetCacheForTesting() {
        lastSavedResolutionSettings = null
    }

    fun load(context: Context): SessionSettings {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val languageRaw = try {
            prefs.getString(KEY_LANGUAGE, LanguagePreference.FOLLOW_SYSTEM.name)
        } catch (failure: ClassCastException) {
            Log.e("SessionPreferences", "Invalid language preference type", failure)
            null
        }
        val language = when (languageRaw) {
            LanguagePreference.TRADITIONAL_CHINESE.name -> LanguagePreference.TRADITIONAL_CHINESE
            LanguagePreference.ENGLISH.name -> LanguagePreference.ENGLISH
            else -> LanguagePreference.FOLLOW_SYSTEM
        }
        val override = if (prefs.getBoolean(KEY_HAS_DISPLAY_NAME_OVERRIDE, false)) {
            prefs.getString(KEY_DISPLAY_NAME_OVERRIDE, null)
        } else {
            null
        }
        val preferred = prefs.getString(KEY_PREFERRED_MODE, null)?.let { decodeMode(it) }
        val checked = prefs.getStringSet(KEY_CHECKED_STANDARD_MODES, null)
            ?.mapNotNull { decodeMode(it) }
            ?.toSet()
            ?: StandardVideoModes.DEFAULT_CHECKED
        val pictureScale = when (prefs.getString(KEY_PICTURE_SCALE, PictureScale.PROPORTIONAL.name)) {
            PictureScale.CENTER_CROP.name -> PictureScale.CENTER_CROP
            PictureScale.MATCH_EDGES.name -> PictureScale.MATCH_EDGES
            PictureScale.ACTUAL.name -> PictureScale.ACTUAL
            else -> PictureScale.PROPORTIONAL
        }
        return SessionSettings(
            advertisingEnabled = prefs.getBoolean(KEY_ADVERTISING, false),
            languagePreference = language,
            displayNameOverride = override,
            preferredMode = preferred,
            checkedStandardModes = checked,
            maxVideoBitrateBps = StandardVideoModes.clampMaxBitrateBps(
                prefs.getLong(
                    KEY_MAX_VIDEO_BITRATE_BPS,
                    StandardVideoModes.BITRATE_CAP_BPS,
                ),
            ),
            provisioningConsumed = prefs.getBoolean(KEY_PROVISIONING_CONSUMED, preferred != null),
            floatingBallEnabled = prefs.getBoolean(KEY_FLOATING_BALL_ENABLED, true),
            pictureScale = pictureScale,
            customModes = prefs.getString(KEY_CUSTOM_MODES, null)
                ?.split(',')
                ?.mapNotNull { token -> decodeMode(token) }
                ?: emptyList(),
            autoAddWmSizeOnConnect = prefs.getBoolean(KEY_AUTO_WM_SIZE, true),
            touchEnabled = prefs.getBoolean(KEY_TOUCH_ENABLED, true),
            showDebugMessages = if (prefs.contains(KEY_DEBUG_MESSAGES_CHOSEN)) {
                prefs.getBoolean(KEY_DEBUG_MESSAGES, true)
            } else {
                true
            },
            cameraCutoutAffectsLayout = prefs.getBoolean(KEY_CAMERA_CUTOUT_AFFECTS_LAYOUT, false),
            broadcastAutoStopMinutes = prefs.getInt(
                KEY_BROADCAST_AUTO_STOP_MINUTES,
                AutoStopDefaults.DEFAULT_MINUTES,
            ),
            controlPanelEnabled = prefs.getBoolean(KEY_CONTROL_PANEL_ENABLED, true),
            controlPanelEntry = when (prefs.getString(KEY_CONTROL_PANEL_ENTRY, null)) {
                ControlPanelEntry.VOLUME_KEYS.name -> ControlPanelEntry.VOLUME_KEYS
                else -> ControlPanelEntry.FLOATING_BUTTON
            },
            orientationLockEnabled = prefs.getBoolean(KEY_ORIENTATION_LOCK_ENABLED, false),
            preventGestureExit = prefs.getBoolean(KEY_PREVENT_GESTURE_EXIT, false),
            timestampedVsyncEnabled = prefs.getBoolean(KEY_TIMESTAMPED_VSYNC_ENABLED, false),
        )
    }

    fun saveAdvertising(context: Context, enabled: Boolean) {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        if (prefs.getBoolean(KEY_ADVERTISING, false) != enabled) {
            prefs.edit().putBoolean(KEY_ADVERTISING, enabled).apply()
        }
    }

    fun saveLanguagePreference(context: Context, preference: LanguagePreference) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_LANGUAGE, preference.name)
            .apply()
    }

    fun saveDisplayNameOverride(context: Context, override: String?) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .apply {
                if (override == null) {
                    putBoolean(KEY_HAS_DISPLAY_NAME_OVERRIDE, false)
                    remove(KEY_DISPLAY_NAME_OVERRIDE)
                } else {
                    putBoolean(KEY_HAS_DISPLAY_NAME_OVERRIDE, true)
                    putString(KEY_DISPLAY_NAME_OVERRIDE, override)
                }
            }
            .apply()
    }

    /**
     * Persist preferred mode, checklist, bitrate cap, provisioning flag,
     * floating-ball, picture-scale, control-panel entry, and requested gesture-exit settings.
     */
    fun saveResolutionSettings(context: Context, settings: SessionSettings) {
        if (settings == lastSavedResolutionSettings) return
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .apply {
                if (settings.preferredMode == null) {
                    remove(KEY_PREFERRED_MODE)
                } else {
                    putString(KEY_PREFERRED_MODE, encodeMode(settings.preferredMode))
                }
                putStringSet(
                    KEY_CHECKED_STANDARD_MODES,
                    settings.checkedStandardModes.map { encodeMode(it) }.toSet(),
                )
                putBoolean(KEY_PROVISIONING_CONSUMED, settings.provisioningConsumed)
                putLong(KEY_MAX_VIDEO_BITRATE_BPS, settings.maxVideoBitrateBps)
                putBoolean(KEY_FLOATING_BALL_ENABLED, settings.floatingBallEnabled)
                putString(KEY_PICTURE_SCALE, settings.pictureScale.name)
                putString(
                    KEY_CUSTOM_MODES,
                    settings.customModes.joinToString(",") { encodeMode(it) },
                )
                putBoolean(KEY_AUTO_WM_SIZE, settings.autoAddWmSizeOnConnect)
                putBoolean(KEY_TOUCH_ENABLED, settings.touchEnabled)
                putBoolean(KEY_DEBUG_MESSAGES, settings.showDebugMessages)
                putBoolean(KEY_DEBUG_MESSAGES_CHOSEN, true)
                putBoolean(KEY_CAMERA_CUTOUT_AFFECTS_LAYOUT, settings.cameraCutoutAffectsLayout)
                putInt(KEY_BROADCAST_AUTO_STOP_MINUTES, settings.broadcastAutoStopMinutes)
                putBoolean(KEY_CONTROL_PANEL_ENABLED, settings.controlPanelEnabled)
                putString(KEY_CONTROL_PANEL_ENTRY, settings.controlPanelEntry.name)
                putBoolean(KEY_ORIENTATION_LOCK_ENABLED, settings.orientationLockEnabled)
                putBoolean(KEY_PREVENT_GESTURE_EXIT, settings.preventGestureExit)
                putBoolean(KEY_TIMESTAMPED_VSYNC_ENABLED, settings.timestampedVsyncEnabled)
            }
            .apply()
        lastSavedResolutionSettings = settings
    }

    /**
     * Persist the experimental timestamped-vsync release mode.
     *
     * @param context Context providing the session preferences.
     * @param enabled Whether decoded frames release at a predicted display deadline.
     */
    fun saveTimestampedVsyncEnabled(context: Context, enabled: Boolean) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_TIMESTAMPED_VSYNC_ENABLED, enabled)
            .apply()
    }

    /** Persist whether the floating ball appears outside the projection activity. */
    fun saveFloatingBallEnabled(context: Context, enabled: Boolean) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_FLOATING_BALL_ENABLED, enabled)
            .apply()
    }

    /** Persist the selected picture scaling behavior. */
    fun savePictureScale(context: Context, scale: PictureScale) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_PICTURE_SCALE, scale.name)
            .apply()
    }

    /** Persist whether the picture control panel is available. */
    fun saveControlPanelEnabled(context: Context, enabled: Boolean) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_CONTROL_PANEL_ENABLED, enabled)
            .apply()
    }

    /** Persist how the projection control panel opens. */
    fun saveControlPanelEntry(context: Context, entry: ControlPanelEntry) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_CONTROL_PANEL_ENTRY, entry.name)
            .apply()
    }

    /** Persist whether picture orientation follows the locked direction. */
    fun saveOrientationLockEnabled(context: Context, enabled: Boolean) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_ORIENTATION_LOCK_ENABLED, enabled)
            .apply()
    }

    /**
     * Persist the requested preference, not active gesture-exit protection status.
     *
     * @param context Context providing the session preferences.
     * @param enabled Whether the user requests gesture-exit prevention.
     */
    fun savePreventGestureExit(context: Context, enabled: Boolean) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_PREVENT_GESTURE_EXIT, enabled)
            .apply()
    }

    private fun encodeMode(mode: VideoMode): String =
        "${mode.width}x${mode.height}@${mode.refreshHz}"

    private fun decodeMode(raw: String): VideoMode? {
        val match = Regex("""^(\d+)x(\d+)@(\d+)$""").matchEntire(raw) ?: return null
        val width = match.groupValues[1].toIntOrNull() ?: return null
        val height = match.groupValues[2].toIntOrNull() ?: return null
        val refresh = match.groupValues[3].toIntOrNull() ?: return null
        if (width <= 0 || height <= 0 || refresh <= 0) {
            return null
        }
        return VideoMode(width, height, refresh)
    }
}
