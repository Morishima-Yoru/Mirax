package me.trinitrix.mirax

import android.content.Context
import android.content.Intent
import android.widget.Toast
import me.trinitrix.mirax.broadcast.BroadcastAutoStop
import me.trinitrix.mirax.broadcast.EndConnectionConfirm
import me.trinitrix.mirax.host.OverlayPermission
import me.trinitrix.mirax.session.MiraxSession
import me.trinitrix.mirax.session.SessionSettings
import me.trinitrix.mirax.session.SessionSnapshot
import me.trinitrix.mirax.session.VideoMode
import me.trinitrix.mirax.session.WfdAdvertiseCommand
import me.trinitrix.mirax.session.WfdOwner
import me.trinitrix.mirax.session.WmSizeReading
import me.trinitrix.mirax.tile.BroadcastTileService
import me.trinitrix.mirax.wfd.SinkConnectionController
import me.trinitrix.mirax.wfd.WfdOwnerBridge
import me.trinitrix.mirax.widget.BroadcastStatusWidget
import me.trinitrix.mirax.wifi.WifiRadio
import me.trinitrix.mirax.wm.WmSize

/** Native operations only; session transitions and effect acknowledgement stay in the host. */
internal interface SessionHostEffects {
    /** Synchronize the privileged owner. */
    fun syncOwner(owner: WfdOwner)
    /** Persist the advertising preference. */
    fun saveAdvertising(enabled: Boolean)
    /** Persist resolution settings. */
    fun saveResolutionSettings(settings: SessionSettings)
    /** Synchronize the Wi-Fi radio request. */
    fun syncWifi(enabled: Boolean)
    /** Synchronize the advertising deadline. */
    fun syncAutoStop(snapshot: SessionSnapshot)
    /** Synchronize the advertising foreground service. */
    fun syncKeepAlive(snapshot: SessionSnapshot)
    /** Update home-screen widgets. */
    fun updateWidget(snapshot: SessionSnapshot)
    /** Request Quick Settings tile listening. */
    fun requestTileListening()
    /** Synchronize the floating-ball service. */
    fun syncFloatingBall(snapshot: SessionSnapshot)
    /** @return whether the advertise request was handed to a ready owner */
    fun syncAdvertise(command: WfdAdvertiseCommand?): Boolean
    /** Synchronize the receiver with the captured advertise command and explicit preferred mode. */
    fun syncReceiver(command: WfdAdvertiseCommand?, preferredMode: VideoMode?)
    /** Refresh the visible dashboard. */
    fun refresh()
    /** Resolve a name for the post-refresh connection generation. */
    fun resolveSourceDeviceName(session: MiraxSession, host: String, generation: Long)
    /** @return the plain wm-size reading, or null when unavailable */
    fun readPlainWmSize(): WmSizeReading?
    /** @return the current default-display rotation in degrees */
    fun pictureRotationDegrees(): Int
    /** Show the existing short privilege toast. */
    fun showShizukuNotOpenToast()
    /** Show the existing long advertise-failure toast. */
    fun showAdvertiseFailedToast()
    /** Show the existing confirmation dialog and retain its original callback. */
    fun confirmEndConnection()
    /** Drop the active receiver connection. */
    fun dropActiveConnection()
    /** Request overlay permission. */
    fun requestOverlayPermission()
    /** Open overlay settings. */
    fun openOverlaySettings()
    /** Bring the projection activity to the front. */
    fun bringProjectionToFront()
    /** Prompt for Wi-Fi. */
    fun promptEnableWifi()
}

/**
 * Direct Android delegation for the shared host sequence.
 *
 * @param context original host context; application context is resolved only on use
 */
internal class AndroidSessionHostEffects(private val context: Context) : SessionHostEffects {
    private val appContext: Context get() = context.applicationContext

    override fun syncOwner(owner: WfdOwner) = WfdOwnerBridge.syncOwner(appContext, owner)
    override fun saveAdvertising(enabled: Boolean) = SessionPreferences.saveAdvertising(appContext, enabled)
    override fun saveResolutionSettings(settings: SessionSettings) =
        SessionPreferences.saveResolutionSettings(appContext, settings)
    override fun syncWifi(enabled: Boolean) = WifiRadio.sync(appContext, enabled)
    override fun syncAutoStop(snapshot: SessionSnapshot) = BroadcastAutoStop.sync(snapshot)
    override fun syncKeepAlive(snapshot: SessionSnapshot) = AdvertisingKeepAliveService.sync(appContext, snapshot)
    override fun updateWidget(snapshot: SessionSnapshot) = BroadcastStatusWidget.updateAll(appContext, snapshot)
    override fun requestTileListening() = BroadcastTileService.requestListening(appContext)
    override fun syncFloatingBall(snapshot: SessionSnapshot) = FloatingBallService.sync(appContext, snapshot)
    override fun syncAdvertise(command: WfdAdvertiseCommand?): Boolean = WfdOwnerBridge.sync(appContext, command)
    override fun syncReceiver(command: WfdAdvertiseCommand?, preferredMode: VideoMode?) =
        SinkConnectionController.sync(appContext, command, preferredMode)
    override fun refresh() = MainActivity.refreshIfShowing()
    override fun resolveSourceDeviceName(session: MiraxSession, host: String, generation: Long) =
        SessionHost.resolveSourceDeviceName(appContext, session, host, generation)
    override fun readPlainWmSize(): WmSizeReading? = WmSize.readPlain()
    override fun pictureRotationDegrees(): Int = SessionHost.pictureRotationDegrees(appContext, null)

    override fun showShizukuNotOpenToast() {
        Toast.makeText(appContext, appContext.getString(R.string.shizuku_not_open), Toast.LENGTH_SHORT).show()
    }

    override fun showAdvertiseFailedToast() {
        Toast.makeText(appContext, appContext.getString(R.string.advertise_failed_toast), Toast.LENGTH_LONG).show()
    }

    override fun confirmEndConnection() {
        EndConnectionConfirm.show(appContext) { SessionHost.confirmEndConnection(appContext) }
    }

    override fun dropActiveConnection() = SinkConnectionController.dropActiveConnection()
    override fun requestOverlayPermission() = OverlayPermission.request(appContext)
    override fun openOverlaySettings() = OverlayPermission.openSettings(appContext)

    override fun bringProjectionToFront() {
        appContext.startActivity(
            Intent(appContext, PictureActivity::class.java).addFlags(
                Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT,
            ),
        )
    }

    override fun promptEnableWifi() = WifiRadio.prompt(appContext)
}
