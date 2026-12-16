package me.trinitrix.mirax.session

import android.util.Log

/**
 * Tracks the ephemeral state of an in-progress or active P2P/RTSP connection attempt.
 * Destroyed and recreated when a connection ends or is reset.
 * Deep module: exposes a small interface (ConnectionPhase) over a complex lifecycle implementation.
 */
internal class ActiveConnectionState {
    private companion object {
        private const val TAG = "ActiveConnectionState"
    }

    private var _phase: ConnectionPhase = ConnectionPhase.NONE
    val phase: ConnectionPhase
        get() = _phase

    val isConnected: Boolean
        get() = _phase == ConnectionPhase.PLAYING

    /** Whether the latest requested foreground presentation has been acknowledged. */
    var picturePresented: Boolean = false
        private set

    /** Require fresh presentation confirmation for an explicit return to the connected picture. */
    fun requestProjectionPresentation() {
        picturePresented = false
        awayOnHomeScreen = false
    }

    /** Confirm that the connected picture reached the foreground, not merely that launch was requested. */
    fun onProjectionPresented() {
        if (isConnected) {
            picturePresented = true
            awayOnHomeScreen = false
        }
    }

    private var _selectedMode: VideoMode? = null
    val selectedMode: VideoMode?
        get() = _selectedMode

    private var connectionAdvertisedModesInternal: Set<VideoMode>? = null
    val connectionAdvertisedModes: Set<VideoMode>?
        get() = connectionAdvertisedModesInternal

    val frozenOffer: FrozenAvcOffer?
        get() = connectionAdvertisedModesInternal as? FrozenAvcOffer

    val connectionPreferredMode: VideoMode?
        get() = frozenOffer?.preferredMode

    var awayOnHomeScreen: Boolean = false
        private set

    val awayOnHomeScreenState: Boolean
        get() = awayOnHomeScreen

    fun setAwayOnHomeScreen(value: Boolean) {
        awayOnHomeScreen = value
    }

    var controlPanelExpanded: Boolean = false
        private set

    val controlPanelExpandedState: Boolean
        get() = controlPanelExpanded

    /** Set panel visibility. */
    fun setControlPanelExpanded(value: Boolean) {
        controlPanelExpanded = value
    }

    fun onPrePlayProgress(advertisedModes: Set<VideoMode>) {
        if (_phase == ConnectionPhase.NONE) {
            _phase = ConnectionPhase.NEGOTIATING
            freezeConnectionAdvertisedModes(advertisedModes)
        }
    }

    fun freezeConnectionAdvertisedModes(advertisedModes: Set<VideoMode>) {
        if (connectionAdvertisedModesInternal == null) {
            connectionAdvertisedModesInternal = advertisedModes
        }
    }

    /** Freezes the wire offer once per run. A preferred hint is not a source selection. */
    fun freezeOffer(offeredModes: Set<VideoMode>, preferredMode: VideoMode?, touchEnabled: Boolean) {
        if (frozenOffer != null || _phase == ConnectionPhase.PLAYING || _phase == ConnectionPhase.ENDED) return
        _phase = ConnectionPhase.OFFER_FROZEN
        connectionAdvertisedModesInternal = FrozenAvcOffer.prepare(offeredModes, preferredMode, touchEnabled)
        _selectedMode = null
    }

    fun onPlayStarted() {
        if (_phase == ConnectionPhase.OFFER_FROZEN || _phase == ConnectionPhase.NEGOTIATING || _phase == ConnectionPhase.NONE) {
            _phase = ConnectionPhase.PLAYING
            awayOnHomeScreen = false
        } else {
            Log.w(TAG, "onPlayStarted called in invalid phase $_phase, ending connection")
            _phase = ConnectionPhase.ENDED
        }
    }

    fun onConnectionEnded() {
        _phase = ConnectionPhase.ENDED
        picturePresented = false
        controlPanelExpanded = false
        awayOnHomeScreen = false
        _selectedMode = null
        connectionAdvertisedModesInternal = null
    }

    /** Requires frozen membership for RTSP runs, preserving direct legacy input without an M3 offer. */
    fun onSourceSelectedMode(mode: VideoMode, fallbackModes: Set<VideoMode>) {
        val offer = frozenOffer
        if (offer == null) {
            connectionAdvertisedModesInternal = (connectionAdvertisedModesInternal ?: fallbackModes) + mode
        } else if (mode !in offer) {
            Log.w(TAG, "Ignoring selection outside the frozen offer: ${mode.format()}")
            return
        }
        _selectedMode = mode
    }

    fun enterPlay(): Boolean {
        awayOnHomeScreen = false
        return true
    }

    /** Enter a connected session for debug verification with [mode]. */
    fun enterMockConnected(mode: VideoMode = VideoMode(1920, 1080, 60)) {
        _phase = ConnectionPhase.PLAYING
        picturePresented = false
        _selectedMode = mode
        connectionAdvertisedModesInternal = setOf(mode)
        awayOnHomeScreen = false
        controlPanelExpanded = false
    }

    /** Close an expanded control panel without affecting the connection. */
    fun onSystemBack() {
        if (isConnected) {
            controlPanelExpanded = false
        }
    }
}
