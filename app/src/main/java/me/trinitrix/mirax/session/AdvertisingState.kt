package me.trinitrix.mirax.session

/**
 * Encapsulates WFD listen-beacon lifecycle for the advertising preference
 * owned by [SessionSettingsModule]. Exposes a small interface over phase
 * progression while forwarding enabled-state changes to the settings module.
 */
internal class AdvertisingState(
    private val advertisingEnabled: () -> Boolean,
    private val setAdvertisingEnabled: (Boolean) -> Unit,
) {
    private var _phase: AdvertisingPhase = if (advertisingEnabled()) AdvertisingPhase.ADVERTISING else AdvertisingPhase.IDLE
    val phase: AdvertisingPhase
        get() = _phase

    val advertisingEnabledState: Boolean
        get() = advertisingEnabled()

    private var beaconListening: Boolean = false
        private set

    fun setAdvertising(enabled: Boolean, owner: WfdOwner, wifiEnabled: Boolean): SetAdvertisingResult {
        if (enabled && owner == WfdOwner.NONE) {
            return SetAdvertisingResult.NoOwner
        }
        if (enabled && !wifiEnabled) {
            return SetAdvertisingResult.WifiDisabled
        }
        setAdvertisingEnabled(enabled)
        if (!enabled) {
            _phase = AdvertisingPhase.IDLE
            beaconListening = false
        } else {
            _phase = AdvertisingPhase.ADVERTISING
            beaconListening = false
        }
        return SetAdvertisingResult.Applied(turnedOff = !enabled)
    }

    /** Clears cached readiness on Wi-Fi loss without changing advertising intent. */
    fun onWifiDisabled() {
        beaconListening = false
        if (_phase == AdvertisingPhase.BEACON_LISTENING) {
            _phase = AdvertisingPhase.ADVERTISING
        }
    }

    fun onBeaconListening(owner: WfdOwner) {
        if (!advertisingEnabled() || owner == WfdOwner.NONE) {
            return
        }
        beaconListening = true
        _phase = AdvertisingPhase.BEACON_LISTENING
    }

    fun onBeaconFailed(): Boolean {
        if (!advertisingEnabled()) {
            beaconListening = false
            return false
        }
        setAdvertisingEnabled(false)
        beaconListening = false
        _phase = AdvertisingPhase.DENIED
        return true
    }

    fun onOwnerNone() {
        beaconListening = false
        if (_phase != AdvertisingPhase.IDLE) {
            _phase = AdvertisingPhase.IDLE
        }
    }

    /** Invalidates old-owner readiness without changing advertising intent. */
    fun onOwnerAvailable() {
        if (!advertisingEnabled()) return
        beaconListening = false
        _phase = AdvertisingPhase.ADVERTISING
    }

    fun isDeniedByPrivilege(): Boolean {
        return _phase == AdvertisingPhase.DENIED
    }

    sealed interface SetAdvertisingResult {
        data object NoOwner : SetAdvertisingResult
        data object WifiDisabled : SetAdvertisingResult
        data class Applied(val turnedOff: Boolean) : SetAdvertisingResult
    }
}
