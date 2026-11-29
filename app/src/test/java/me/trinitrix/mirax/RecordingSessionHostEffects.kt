package me.trinitrix.mirax

import me.trinitrix.mirax.session.MiraxSession
import me.trinitrix.mirax.session.SessionSettings
import me.trinitrix.mirax.session.SessionSnapshot
import me.trinitrix.mirax.session.VideoMode
import me.trinitrix.mirax.session.WfdAdvertiseCommand
import me.trinitrix.mirax.session.WfdOwner
import me.trinitrix.mirax.session.WmSizeReading

/** Individual invocations at the actual host's native boundary. */
internal enum class HostCall {
    OWNER, SAVE_ADVERTISING, SAVE_RESOLUTION, WIFI, AUTO_STOP, KEEP_ALIVE, WIDGET, TILE,
    FLOATING_BALL, ADVERTISE, RECEIVER, REFRESH, RESOLVER, READ_WM_SIZE, ROTATION,
    SHIZUKU_TOAST, ADVERTISE_TOAST, CONFIRM_END, DROP, REQUEST_OVERLAY, OPEN_OVERLAY,
    BRING_PROJECTION, PROMPT_WIFI,
}

/**
 * Records only native invocations; never commits, handles actions, or acknowledges effects.
 *
 * @param session real session whose public refresh output is observed
 */
internal class RecordingSessionHostEffects(private val session: MiraxSession) : SessionHostEffects {
    val calls = mutableListOf<HostCall>()
    val savedAdvertising = mutableListOf<Boolean>()
    val savedSettings = mutableListOf<SessionSettings>()
    val advertised = mutableListOf<WfdAdvertiseCommand?>()
    val received = mutableListOf<WfdAdvertiseCommand?>()
    val receivedPreferred = mutableListOf<VideoMode?>()
    val owners = mutableListOf<WfdOwner>()
    val refreshSnapshots = mutableListOf<SessionSnapshot>()
    val resolved = mutableListOf<Pair<String, Long>>()
    var wmSize: WmSizeReading? = null
    var rotation: Int = 0
    var advertiseOk: Boolean = true
    var onRefresh: (() -> Unit)? = null

    override fun syncOwner(owner: WfdOwner) {
        calls.add(HostCall.OWNER)
        owners.add(owner)
    }

    override fun saveAdvertising(enabled: Boolean) {
        calls.add(HostCall.SAVE_ADVERTISING)
        savedAdvertising.add(enabled)
    }

    override fun saveResolutionSettings(settings: SessionSettings) {
        calls.add(HostCall.SAVE_RESOLUTION)
        savedSettings.add(settings)
    }

    override fun syncWifi(enabled: Boolean) { calls.add(HostCall.WIFI) }
    override fun syncAutoStop(snapshot: SessionSnapshot) { calls.add(HostCall.AUTO_STOP) }
    override fun syncKeepAlive(snapshot: SessionSnapshot) { calls.add(HostCall.KEEP_ALIVE) }
    override fun updateWidget(snapshot: SessionSnapshot) { calls.add(HostCall.WIDGET) }
    override fun requestTileListening() { calls.add(HostCall.TILE) }
    override fun syncFloatingBall(snapshot: SessionSnapshot) { calls.add(HostCall.FLOATING_BALL) }

    override fun syncAdvertise(command: WfdAdvertiseCommand?): Boolean {
        calls.add(HostCall.ADVERTISE)
        advertised.add(command)
        return advertiseOk
    }

    override fun syncReceiver(command: WfdAdvertiseCommand?, preferredMode: VideoMode?) {
        calls.add(HostCall.RECEIVER)
        received.add(command)
        receivedPreferred.add(preferredMode)
    }

    override fun refresh() {
        calls.add(HostCall.REFRESH)
        refreshSnapshots.add(session.snapshot())
        onRefresh?.invoke()
    }

    override fun resolveSourceDeviceName(session: MiraxSession, host: String, generation: Long) {
        calls.add(HostCall.RESOLVER)
        resolved.add(host to generation)
    }

    override fun readPlainWmSize(): WmSizeReading? {
        calls.add(HostCall.READ_WM_SIZE)
        return wmSize
    }

    override fun pictureRotationDegrees(): Int {
        calls.add(HostCall.ROTATION)
        return rotation
    }

    override fun showShizukuNotOpenToast() { calls.add(HostCall.SHIZUKU_TOAST) }
    override fun showAdvertiseFailedToast() { calls.add(HostCall.ADVERTISE_TOAST) }
    override fun confirmEndConnection() { calls.add(HostCall.CONFIRM_END) }
    override fun dropActiveConnection() { calls.add(HostCall.DROP) }
    override fun requestOverlayPermission() { calls.add(HostCall.REQUEST_OVERLAY) }
    override fun openOverlaySettings() { calls.add(HostCall.OPEN_OVERLAY) }
    override fun bringProjectionToFront() { calls.add(HostCall.BRING_PROJECTION) }
    override fun promptEnableWifi() { calls.add(HostCall.PROMPT_WIFI) }
}
