package me.trinitrix.mirax.session

import android.util.Log
import me.trinitrix.mirax.broadcast.AutoStopDefaults

/**
 * Single owner of the persisted `mirax_session` schema, defaults, validation,
 * change calculation and commit. Callers send [SettingsIntent] values and read
 * the immutable [SessionSettings] projection; persistence lives behind
 * [SettingsPersistence].
 */
internal class SessionSettingsModule internal constructor(
    initialSettings: SessionSettings,
    private val debugMessagesChosen: Boolean = false,
) {
    private var settings: SessionSettings = normalize(initialSettings)
    private var committed: Map<String, SettingsValue?> = SessionSettingsSchema.encode(settings, debugMessagesChosen)
    private var debugMessagesChosenState: Boolean = debugMessagesChosen

    fun projection(): SessionSettings = settings

    fun advertisementModes(): Set<VideoMode> = CapsAndProvisioning.resolveNextAdvertisementModes(settings)

    /**
     * Applies one settings intent.
     *
     * @return true when the intent was accepted; [SettingsIntent.ApplyProvisioningWmSize]
     * reports whether it applied a preferred mode for this read.
     */
    fun handle(intent: SettingsIntent): Boolean {
        val before = settings
        settings = when (intent) {
            is SettingsIntent.SetAdvertisingEnabled -> settings.copy(advertisingEnabled = intent.enabled)
            is SettingsIntent.SetLanguagePreference -> settings.copy(languagePreference = intent.preference)
            is SettingsIntent.SetDisplayNameOverride -> settings.copy(
                displayNameOverride = normalizeOverride(intent.value),
            )
            SettingsIntent.PreferredModeFieldEdited -> CapsAndProvisioning.consumeProvisioning(settings)
            is SettingsIntent.CommitPreferredModeText -> CapsAndProvisioning.commitPreferredModeText(settings, intent.text)
            is SettingsIntent.SetStandardModeChecked ->
                CapsAndProvisioning.setStandardModeChecked(settings, intent.mode, intent.checked)
            is SettingsIntent.SetStandardModesChecked ->
                CapsAndProvisioning.setStandardModesChecked(settings, intent.modes, intent.checked)
            is SettingsIntent.UseThisScreen -> CapsAndProvisioning.useThisScreen(
                settings,
                intent.reading,
                intent.pictureRotationDegrees,
            )
            is SettingsIntent.ApplyProvisioningWmSize -> {
                val (next, applied) = CapsAndProvisioning.applyProvisioningWmSize(
                    settings,
                    intent.reading,
                    intent.pictureRotationDegrees,
                )
                settings = next
                return applied
            }
            is SettingsIntent.SetMaxVideoBitrateBps ->
                CapsAndProvisioning.setMaxVideoBitrateBps(settings, intent.bps)
            is SettingsIntent.AddCustomMode ->
                CapsAndProvisioning.addCustomMode(settings, intent.width, intent.height, intent.refreshHz)
            is SettingsIntent.RemoveCustomMode -> CapsAndProvisioning.removeCustomMode(settings, intent.mode)
            is SettingsIntent.MoveCustomMode -> CapsAndProvisioning.moveCustomMode(settings, intent.from, intent.to)
            is SettingsIntent.SetAutoAddWmSizeOnConnect ->
                settings.copy(autoAddWmSizeOnConnect = intent.enabled)
            is SettingsIntent.SetFloatingBallEnabled -> settings.copy(floatingBallEnabled = intent.enabled)
            is SettingsIntent.SetPictureScale -> settings.copy(pictureScale = intent.scale)
            is SettingsIntent.SetTouchEnabled -> settings.copy(touchEnabled = intent.enabled)
            is SettingsIntent.SetShowDebugMessages -> {
                debugMessagesChosenState = true
                settings.copy(showDebugMessages = intent.enabled)
            }
            is SettingsIntent.SetShowDebugOverlay -> settings.copy(showDebugOverlay = intent.enabled)
            is SettingsIntent.SetCameraCutoutAffectsLayout ->
                settings.copy(cameraCutoutAffectsLayout = intent.enabled)
            is SettingsIntent.SetBroadcastAutoStopMinutes -> settings.copy(
                broadcastAutoStopMinutes = SessionSettingsSchema.clampAutoStopMinutes(intent.minutes),
            )
            is SettingsIntent.SetControlPanelEnabled -> settings.copy(controlPanelEnabled = intent.enabled)
            is SettingsIntent.SetControlPanelEntry -> settings.copy(controlPanelEntry = intent.entry)
            is SettingsIntent.SetOrientationLockEnabled -> settings.copy(orientationLockEnabled = intent.enabled)
            is SettingsIntent.SetPreventGestureExit -> settings.copy(preventGestureExit = intent.enabled)
            is SettingsIntent.SetTimestampedVsyncEnabled ->
                settings.copy(timestampedVsyncEnabled = intent.enabled)
        }
        return settings != before || intent is SettingsIntent.SetShowDebugMessages
    }

    /**
     * Persists only keys whose encoded value changed since the last commit.
     * Runtime-only fields and the separately committed language key are excluded.
     */
    fun commit(persistence: SettingsPersistence) {
        val encoded = SessionSettingsSchema.encode(settings, debugMessagesChosenState)
        val changes = LinkedHashMap<String, SettingsValue?>()
        for (key in committed.keys + encoded.keys) {
            val old = committed[key]
            val current = encoded[key]
            if (old != current) changes[key] = current
        }
        if (changes.isEmpty()) return
        persistence.applyChanges(changes)
        committed = encoded
    }

    companion object {
        fun load(persistence: SettingsPersistence): SessionSettingsModule {
            val raw = persistence.readAll()
            val decoded = SessionSettingsSchema.decode(raw)
            return SessionSettingsModule(decoded.settings, decoded.debugMessagesChosen)
        }

        private fun normalize(settings: SessionSettings): SessionSettings {
            val override = normalizeOverride(settings.displayNameOverride)
            return settings.copy(
                languagePreference = settings.languagePreference,
                displayNameOverride = override,
                checkedStandardModes = settings.checkedStandardModes.toSet(),
                maxVideoBitrateBps = StandardVideoModes.clampMaxBitrateBps(settings.maxVideoBitrateBps),
                provisioningConsumed = settings.provisioningConsumed || settings.preferredMode != null,
                customModes = CapsAndProvisioning.distinctModes(
                    if (settings.customModes.isNotEmpty()) settings.customModes else listOfNotNull(settings.preferredMode),
                ),
                broadcastAutoStopMinutes = SessionSettingsSchema.clampAutoStopMinutes(settings.broadcastAutoStopMinutes),
            )
        }

        private fun normalizeOverride(value: String?): String? {
            if (value == null) return null
            val sanitized = BroadcastNameRules.sanitize(value).trim()
            return sanitized.ifEmpty { null }
        }
    }
}

/** Schema keys, codecs, defaults and shared range rules for `mirax_session`. */
internal object SessionSettingsSchema {
    const val PREFS_NAME = "mirax_session"
    const val KEY_ADVERTISING = "advertising_enabled"
    const val KEY_LANGUAGE = "language_preference"
    const val KEY_DISPLAY_NAME_OVERRIDE = "display_name_override"
    const val KEY_HAS_DISPLAY_NAME_OVERRIDE = "has_display_name_override"
    const val KEY_PREFERRED_MODE = "preferred_mode"
    const val KEY_CHECKED_STANDARD_MODES = "checked_standard_modes"
    const val KEY_PROVISIONING_CONSUMED = "provisioning_consumed"
    const val KEY_MAX_VIDEO_BITRATE_BPS = "max_video_bitrate_bps"
    const val KEY_FLOATING_BALL_ENABLED = "floating_ball_enabled"
    const val KEY_PICTURE_SCALE = "picture_scale"
    const val KEY_CUSTOM_MODES = "custom_modes"
    const val KEY_AUTO_WM_SIZE = "auto_wm_size_on_connect"
    const val KEY_TOUCH_ENABLED = "touch_enabled"
    const val KEY_DEBUG_MESSAGES = "show_debug_messages"
    const val KEY_DEBUG_MESSAGES_CHOSEN = "show_debug_messages_chosen"
    const val KEY_CAMERA_CUTOUT_AFFECTS_LAYOUT = "camera_cutout_affects_layout"
    const val KEY_BROADCAST_AUTO_STOP_MINUTES = "broadcast_auto_stop_minutes"
    const val KEY_CONTROL_PANEL_ENABLED = "control_panel_enabled"
    const val KEY_CONTROL_PANEL_ENTRY = "control_panel_entry"
    const val KEY_ORIENTATION_LOCK_ENABLED = "orientation_lock_enabled"
    const val KEY_PREVENT_GESTURE_EXIT = "prevent_gesture_exit"
    const val KEY_TIMESTAMPED_VSYNC_ENABLED = "timestamped_vsync_enabled"

    const val AUTO_STOP_DISABLED_MINUTES = 0
    const val AUTO_STOP_MAX_MINUTES = 180
    const val AUTO_STOP_INVALID_FALLBACK_MINUTES = 1

    private const val TAG = "SessionPreferences"

    data class Decoded(
        val settings: SessionSettings,
        val debugMessagesChosen: Boolean,
    )

    fun clampAutoStopMinutes(minutes: Int): Int = when {
        minutes < AUTO_STOP_DISABLED_MINUTES -> AUTO_STOP_INVALID_FALLBACK_MINUTES
        minutes > AUTO_STOP_MAX_MINUTES -> AUTO_STOP_MAX_MINUTES
        else -> minutes
    }

    fun decodeLanguage(raw: String?): LanguagePreference = when (raw) {
        LanguagePreference.TRADITIONAL_CHINESE.name -> LanguagePreference.TRADITIONAL_CHINESE
        LanguagePreference.ENGLISH.name -> LanguagePreference.ENGLISH
        else -> LanguagePreference.FOLLOW_SYSTEM
    }

    fun decode(raw: Map<String, SettingsValue>): Decoded {
        val languageRaw = when (val value = raw[KEY_LANGUAGE]) {
            null -> null
            is SettingsValue.Str -> value.value
            else -> {
                Log.e(TAG, "Invalid language preference type", ClassCastException("Invalid language type"))
                null
            }
        }
        val override = if (raw.bool(KEY_HAS_DISPLAY_NAME_OVERRIDE, false)) {
            raw[KEY_DISPLAY_NAME_OVERRIDE].asString()
        } else {
            null
        }
        val preferred = raw[KEY_PREFERRED_MODE].asString()?.let(::decodeMode)
        val checked = (raw[KEY_CHECKED_STANDARD_MODES] as? SettingsValue.StringSet)
            ?.value
            ?.mapNotNull(::decodeMode)
            ?.toSet()
            ?: StandardVideoModes.DEFAULT_CHECKED
        val pictureScale = when (raw[KEY_PICTURE_SCALE].asString()) {
            PictureScale.CENTER_CROP.name -> PictureScale.CENTER_CROP
            PictureScale.MATCH_EDGES.name -> PictureScale.MATCH_EDGES
            PictureScale.ACTUAL.name -> PictureScale.ACTUAL
            else -> PictureScale.PROPORTIONAL
        }
        val debugMessagesChosen = raw.containsKey(KEY_DEBUG_MESSAGES_CHOSEN)
        val settings = SessionSettings(
            advertisingEnabled = raw.bool(KEY_ADVERTISING, false),
            languagePreference = decodeLanguage(languageRaw),
            displayNameOverride = override,
            preferredMode = preferred,
            checkedStandardModes = checked,
            maxVideoBitrateBps = StandardVideoModes.clampMaxBitrateBps(
                (raw[KEY_MAX_VIDEO_BITRATE_BPS] as? SettingsValue.LongValue)?.value
                    ?: StandardVideoModes.BITRATE_CAP_BPS,
            ),
            provisioningConsumed = raw.bool(KEY_PROVISIONING_CONSUMED, preferred != null),
            floatingBallEnabled = raw.bool(KEY_FLOATING_BALL_ENABLED, true),
            pictureScale = pictureScale,
            customModes = raw[KEY_CUSTOM_MODES].asString()
                ?.split(',')
                ?.mapNotNull(::decodeMode)
                ?: emptyList(),
            autoAddWmSizeOnConnect = raw.bool(KEY_AUTO_WM_SIZE, true),
            touchEnabled = raw.bool(KEY_TOUCH_ENABLED, true),
            showDebugMessages = if (debugMessagesChosen) raw.bool(KEY_DEBUG_MESSAGES, true) else true,
            cameraCutoutAffectsLayout = raw.bool(KEY_CAMERA_CUTOUT_AFFECTS_LAYOUT, false),
            broadcastAutoStopMinutes = raw.integer(
                KEY_BROADCAST_AUTO_STOP_MINUTES,
                AutoStopDefaults.DEFAULT_MINUTES,
            ),
            controlPanelEnabled = raw.bool(KEY_CONTROL_PANEL_ENABLED, true),
            controlPanelEntry = when (raw[KEY_CONTROL_PANEL_ENTRY].asString()) {
                ControlPanelEntry.VOLUME_KEYS.name -> ControlPanelEntry.VOLUME_KEYS
                else -> ControlPanelEntry.FLOATING_BUTTON
            },
            orientationLockEnabled = raw.bool(KEY_ORIENTATION_LOCK_ENABLED, false),
            preventGestureExit = raw.bool(KEY_PREVENT_GESTURE_EXIT, false),
            timestampedVsyncEnabled = raw.bool(KEY_TIMESTAMPED_VSYNC_ENABLED, false),
            // Runtime-only session flag; never loaded or saved.
            showDebugOverlay = false,
        )
        return Decoded(settings, debugMessagesChosen)
    }

    fun encode(settings: SessionSettings, debugMessagesChosen: Boolean): Map<String, SettingsValue> {
        val values = LinkedHashMap<String, SettingsValue>()
        values[KEY_ADVERTISING] = SettingsValue.Bool(settings.advertisingEnabled)
        // Display-name ownership is encoded as two keys to preserve legacy semantics.
        if (settings.displayNameOverride == null) {
            values[KEY_HAS_DISPLAY_NAME_OVERRIDE] = SettingsValue.Bool(false)
        } else {
            values[KEY_HAS_DISPLAY_NAME_OVERRIDE] = SettingsValue.Bool(true)
            values[KEY_DISPLAY_NAME_OVERRIDE] = SettingsValue.Str(settings.displayNameOverride)
        }
        settings.preferredMode?.let { values[KEY_PREFERRED_MODE] = SettingsValue.Str(encodeMode(it)) }
        values[KEY_CHECKED_STANDARD_MODES] = SettingsValue.StringSet(
            settings.checkedStandardModes.map(::encodeMode).toSet(),
        )
        values[KEY_PROVISIONING_CONSUMED] = SettingsValue.Bool(settings.provisioningConsumed)
        values[KEY_MAX_VIDEO_BITRATE_BPS] = SettingsValue.LongValue(settings.maxVideoBitrateBps)
        values[KEY_FLOATING_BALL_ENABLED] = SettingsValue.Bool(settings.floatingBallEnabled)
        values[KEY_PICTURE_SCALE] = SettingsValue.Str(settings.pictureScale.name)
        values[KEY_CUSTOM_MODES] = SettingsValue.Str(settings.customModes.joinToString(",") { encodeMode(it) })
        values[KEY_AUTO_WM_SIZE] = SettingsValue.Bool(settings.autoAddWmSizeOnConnect)
        values[KEY_TOUCH_ENABLED] = SettingsValue.Bool(settings.touchEnabled)
        values[KEY_DEBUG_MESSAGES] = SettingsValue.Bool(settings.showDebugMessages)
        if (debugMessagesChosen) {
            values[KEY_DEBUG_MESSAGES_CHOSEN] = SettingsValue.Bool(true)
        }
        values[KEY_CAMERA_CUTOUT_AFFECTS_LAYOUT] = SettingsValue.Bool(settings.cameraCutoutAffectsLayout)
        values[KEY_BROADCAST_AUTO_STOP_MINUTES] = SettingsValue.Integer(settings.broadcastAutoStopMinutes)
        values[KEY_CONTROL_PANEL_ENABLED] = SettingsValue.Bool(settings.controlPanelEnabled)
        values[KEY_CONTROL_PANEL_ENTRY] = SettingsValue.Str(settings.controlPanelEntry.name)
        values[KEY_ORIENTATION_LOCK_ENABLED] = SettingsValue.Bool(settings.orientationLockEnabled)
        values[KEY_PREVENT_GESTURE_EXIT] = SettingsValue.Bool(settings.preventGestureExit)
        values[KEY_TIMESTAMPED_VSYNC_ENABLED] = SettingsValue.Bool(settings.timestampedVsyncEnabled)
        return values
    }

    private fun SettingsValue?.asString(): String? = (this as? SettingsValue.Str)?.value

    private fun Map<String, SettingsValue>.bool(key: String, default: Boolean): Boolean =
        (this[key] as? SettingsValue.Bool)?.value ?: default

    private fun Map<String, SettingsValue>.integer(key: String, default: Int): Int =
        (this[key] as? SettingsValue.Integer)?.value ?: default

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
