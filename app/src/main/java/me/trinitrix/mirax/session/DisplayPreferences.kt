package me.trinitrix.mirax.session

/**
 * Encapsulates UI display preferences: picture scale, floating ball,
 * touch enable, debug messages, auto-stop timer, control panel, orientation lock,
 * and the prevent-gesture-exit request.
 */
internal class DisplayPreferences(
    initialFloatingBallEnabled: Boolean = true,
    initialPictureScale: PictureScale = PictureScale.PROPORTIONAL,
    initialTouchEnabled: Boolean = true,
    initialShowDebugMessages: Boolean = true,
    initialCameraCutoutAffectsLayout: Boolean = false,
    initialBroadcastAutoStopMinutes: Int = 5,
    initialShowDebugOverlay: Boolean = false,
    initialControlPanelEnabled: Boolean = true,
    initialControlPanelEntry: ControlPanelEntry = ControlPanelEntry.FLOATING_BUTTON,
    initialOrientationLockEnabled: Boolean = false,
    initialPreventGestureExit: Boolean = false,
    initialTimestampedVsyncEnabled: Boolean = false,
) {

    var floatingBallEnabled: Boolean = initialFloatingBallEnabled
        private set

    var pictureScale: PictureScale = initialPictureScale
        private set

    var touchEnabled: Boolean = initialTouchEnabled
        private set

    var showDebugMessages: Boolean = initialShowDebugMessages
        private set

    var cameraCutoutAffectsLayout: Boolean = initialCameraCutoutAffectsLayout
        private set

    var broadcastAutoStopMinutes: Int = clampAutoStopMinutes(initialBroadcastAutoStopMinutes)
        private set

    var showDebugOverlay: Boolean = initialShowDebugOverlay
        private set

    var controlPanelEnabled: Boolean = initialControlPanelEnabled
        private set

    var controlPanelEntry: ControlPanelEntry = initialControlPanelEntry
        private set

    var orientationLockEnabled: Boolean = initialOrientationLockEnabled
        private set

    /** User request only. On is not proof that protection is active. */
    var preventGestureExit: Boolean = initialPreventGestureExit
        private set

    /** Experimental timestamped-vsync release; off preserves immediate presentation. */
    var timestampedVsyncEnabled: Boolean = initialTimestampedVsyncEnabled
        private set

    fun setFloatingBallEnabled(enabled: Boolean) {
        floatingBallEnabled = enabled
    }

    fun setPictureScale(scale: PictureScale) {
        pictureScale = scale
    }

    fun setTouchEnabled(enabled: Boolean) {
        touchEnabled = enabled
    }

    fun setShowDebugMessages(enabled: Boolean) {
        showDebugMessages = enabled
    }

    fun setShowDebugOverlay(enabled: Boolean) {
        showDebugOverlay = enabled
    }

    fun setCameraCutoutAffectsLayout(enabled: Boolean) {
        cameraCutoutAffectsLayout = enabled
    }

    fun setBroadcastAutoStopMinutes(minutes: Int) {
        broadcastAutoStopMinutes = clampAutoStopMinutes(minutes)
    }

    /** Record whether the picture control panel is available. */
    fun setControlPanelEnabled(enabled: Boolean) {
        controlPanelEnabled = enabled
    }

    /** Record how the projection control panel opens. */
    fun setControlPanelEntry(entry: ControlPanelEntry) {
        controlPanelEntry = entry
    }

    /** Record whether projection orientation is locked. */
    fun setOrientationLockEnabled(enabled: Boolean) {
        orientationLockEnabled = enabled
    }

    /** Record the prevent-gesture-exit request without activating protection. */
    fun setPreventGestureExit(enabled: Boolean) {
        preventGestureExit = enabled
    }

    /** Record the experimental timestamped-vsync release preference. */
    fun setTimestampedVsyncEnabled(enabled: Boolean) {
        timestampedVsyncEnabled = enabled
    }

    companion object {
        const val AUTO_STOP_DISABLED_MINUTES = 0
        const val AUTO_STOP_MAX_MINUTES = 180
        /** Minimum positive countdown; fallback for invalid negative input. */
        const val AUTO_STOP_INVALID_FALLBACK_MINUTES = 1

        /**
         * Shared auto-stop range policy: exact 0 is deliberate Off, 1-180
         * count down, over 180 clamps to 180, negative is invalid and falls
         * back to 1 so it can never silence into Off.
         */
        fun clampAutoStopMinutes(minutes: Int): Int = when {
            minutes < AUTO_STOP_DISABLED_MINUTES -> AUTO_STOP_INVALID_FALLBACK_MINUTES
            minutes > AUTO_STOP_MAX_MINUTES -> AUTO_STOP_MAX_MINUTES
            else -> minutes
        }
    }
}
