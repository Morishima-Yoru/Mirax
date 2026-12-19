package me.trinitrix.mirax.session

/**
 * Focused settings intent understood by the settings module. UI and session
 * callers mutate settings only by sending these intents; projections are read
 * through [SessionSettings].
 */
sealed interface SettingsIntent {
    data class SetAdvertisingEnabled(val enabled: Boolean) : SettingsIntent
    data class SetLanguagePreference(val preference: LanguagePreference) : SettingsIntent
    data class SetDisplayNameOverride(val value: String?) : SettingsIntent
    data object PreferredModeFieldEdited : SettingsIntent
    data class CommitPreferredModeText(val text: String) : SettingsIntent
    data class SetStandardModeChecked(val mode: VideoMode, val checked: Boolean) : SettingsIntent
    data class SetStandardModesChecked(
        val modes: Collection<VideoMode>,
        val checked: Boolean,
    ) : SettingsIntent
    data class UseThisScreen(
        val reading: WmSizeReading,
        val pictureRotationDegrees: Int,
    ) : SettingsIntent
    data class ApplyProvisioningWmSize(
        val reading: WmSizeReading,
        val pictureRotationDegrees: Int,
    ) : SettingsIntent
    data class SetMaxVideoBitrateBps(val bps: Long) : SettingsIntent
    data class AddCustomMode(val width: Int, val height: Int, val refreshHz: Int) : SettingsIntent
    data class RemoveCustomMode(val mode: VideoMode) : SettingsIntent
    data class MoveCustomMode(val from: Int, val to: Int) : SettingsIntent
    data class SetAutoAddWmSizeOnConnect(val enabled: Boolean) : SettingsIntent
    data class SetFloatingBallEnabled(val enabled: Boolean) : SettingsIntent
    data class SetPictureScale(val scale: PictureScale) : SettingsIntent
    data class SetTouchEnabled(val enabled: Boolean) : SettingsIntent
    data class SetShowDebugMessages(val enabled: Boolean) : SettingsIntent
    data class SetShowDebugOverlay(val enabled: Boolean) : SettingsIntent
    data class SetCameraCutoutAffectsLayout(val enabled: Boolean) : SettingsIntent
    data class SetBroadcastAutoStopMinutes(val minutes: Int) : SettingsIntent
    data class SetControlPanelEnabled(val enabled: Boolean) : SettingsIntent
    data class SetControlPanelEntry(val entry: ControlPanelEntry) : SettingsIntent
    data class SetOrientationLockEnabled(val enabled: Boolean) : SettingsIntent
    data class SetPreventGestureExit(val enabled: Boolean) : SettingsIntent
    data class SetTimestampedVsyncEnabled(val enabled: Boolean) : SettingsIntent
}
