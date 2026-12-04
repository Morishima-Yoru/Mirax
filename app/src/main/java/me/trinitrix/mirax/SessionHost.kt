package me.trinitrix.mirax

import android.content.Context
import android.hardware.display.DisplayManager
import android.os.Handler
import android.os.Looper
import android.util.DisplayMetrics
import android.util.Log
import android.view.Display
import android.view.Surface
import java.net.InetAddress
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import me.trinitrix.mirax.host.OverlayPermission
import me.trinitrix.mirax.host.PrivilegeProbe
import me.trinitrix.mirax.host.RootHelper
import me.trinitrix.mirax.session.PictureRotationReport
import me.trinitrix.mirax.session.WmSizeReading
import me.trinitrix.mirax.session.PictureScale
import me.trinitrix.mirax.session.SessionAction
import me.trinitrix.mirax.session.SessionEffect
import me.trinitrix.mirax.session.SessionSnapshot
import me.trinitrix.mirax.session.TileState
import me.trinitrix.mirax.session.WfdOwner
import me.trinitrix.mirax.wfd.WfdDisplaySize
import me.trinitrix.mirax.wifi.WifiRadio
import me.trinitrix.mirax.wm.WmSize

/**
 * Host-side bridge that applies session actions, persists settings, keeps the
 * advertising foreground service in sync, refreshes the Quick Settings tile and
 * home-screen widget, reads `wm size` when the session allows, applies the
 * privileged WFD advertise command, runs the app-process RTSP/RTP receive path,
 * syncs the floating-ball overlay, and shows toasts.
 *
 * Product decisions stay in [me.trinitrix.mirax.session.MiraxSession]; this
 * object only performs Android side effects. The app process never calls
 * `setWfdInfo`. Views do not interpret RTSP — connection events are forwarded
 * into the session here. The home-screen widget does not require overlay
 * permission. Base `wm size` and picture rotation are forwarded as facts;
 * the session decides visible-picture axes.
 */
object SessionHost {
    private const val SOURCE_NAME_TIMEOUT_NS = 2_000_000_000L
    private val sourceNameScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val mainHandler = Handler(Looper.getMainLooper())
    /**
     * Dashboard or other UI toggled the shared advertising switch.
     */
    fun setAdvertising(context: Context, enabled: Boolean): SessionSnapshot {
        val session = MiraxApp.instance.session
        session.report(WifiRadio.report(context))
        session.handle(SessionAction.SetAdvertising(enabled))
        return commit(context)
    }

    /**
     * Quick Settings tile click. Refreshes privilege first.
     *
     * Gray tile: probe only — turn advertising on when an owner appears;
     * otherwise show the shared Shizuku-not-open toast without requesting
     * authorization. Non-gray: [SessionAction.TileTap] toggles advertising.
     */
    fun onTileClick(context: Context): SessionSnapshot {
        val session = MiraxApp.instance.session
        val wasGray = session.snapshot().tileState == TileState.GRAY
        session.report(PrivilegeProbe.probe(context))
        session.report(WifiRadio.report(context))
        if (wasGray) {
            // Probe success turns broadcast on (not a toggle), so a switch that
            // was already on while frozen is not flipped off.
            if (session.snapshot().wfdOwner != WfdOwner.NONE) {
                session.handle(SessionAction.SetAdvertising(true))
            } else {
                session.handle(SessionAction.TileTap)
            }
        } else {
            session.handle(SessionAction.TileTap)
        }
        return commit(context)
    }

    /**
     * "Use this screen" after confirming the session allows a wm size read.
     */
    fun useThisScreen(context: Context, displayId: Int): SessionSnapshot {
        val session = MiraxApp.instance.session
        session.report(me.trinitrix.mirax.session.MiraxDisplayReport(displayId))
        val snapshot = session.snapshot()
        if (!snapshot.canUseThisScreen) {
            return snapshot
        }
        val reading = WmSize.readForDisplay(displayId) ?: return snapshot
        session.report(PictureRotationReport(degrees = pictureRotationDegrees(context, displayId)))
        session.handle(SessionAction.UseThisScreen(reading))
        return commit(context)
    }

    /**
     * Persist settings, sync keep-alive / status surfaces, apply effects.
     */
    fun commit(context: Context): SessionSnapshot =
        SessionHostImplementation(MiraxApp.instance.session, AndroidSessionHostEffects(context.applicationContext)).commit()

    /**
     * Forward a connection event from the RTSP/RTP host into the session.
     * Views must not interpret RTSP themselves.
     */
    fun dispatchConnectionEvent(context: Context, action: SessionAction): SessionSnapshot =
        SessionHostImplementation(MiraxApp.instance.session, AndroidSessionHostEffects(context)).dispatchConnectionEvent(action)

    /**
     * Resolve the source's hostname off the main thread and ignore stale connection results.
     *
     * @param context application context for dispatching the name update
     * @param session session receiving the resolved name
     * @param host source IP address
     * @param generation connection generation used to reject stale lookups
     */
    internal fun resolveSourceDeviceName(
        context: Context,
        session: me.trinitrix.mirax.session.MiraxSession,
        host: String,
        generation: Long,
    ) {
        sourceNameScope.launch {
            // shortcut: timed-out platform DNS may occupy an IO worker; use cancellable DNS if timeouts recur.
            val startedAt = System.nanoTime()
            val name = try {
                InetAddress.getByName(host).hostName.takeUnless { it.equals(host, ignoreCase = true) }
            } catch (e: Exception) {
                Log.w("SessionHost", "Failed to resolve source device name for $host", e)
                null
            }
            if (System.nanoTime() - startedAt > SOURCE_NAME_TIMEOUT_NS) {
                Log.w("SessionHost", "Source device name lookup timed out for $host")
                return@launch
            }
            if (name == null) return@launch
            mainHandler.post {
                if (MiraxApp.instance.session !== session || session.sourceNameGeneration != generation) return@post
                session.handle(SessionAction.SetSourceDeviceName(name))
                commit(context)
                PictureActivity.refreshIfShowing()
            }
        }
    }

    /**
     * Freeze the M3 offer for the connection that is about to speak RTSP.
     *
     * Does not re-apply the listen beacon. The wm-size preference is for this
     * connection's capability answer only.
     */
    fun freezeConnectionOffer(context: Context, reading: WmSizeReading?): SessionSnapshot {
        val session = MiraxApp.instance.session
        session.report(PictureRotationReport(pictureRotationDegrees(context, null)))
        session.handle(SessionAction.FreezeConnectionOffer(reading))
        val snapshot = session.snapshot()
        MainActivity.refreshIfShowing()
        return snapshot
    }

    /**
     * System Back on the picture surface. Session decides toast vs end-connection.
     */
    fun onSystemBack(context: Context): SessionSnapshot {
        val session = MiraxApp.instance.session
        session.handle(SessionAction.SystemBack)
        return commit(context)
    }

    /**
     * User asked to end this connection; host shows a confirmation dialog first.
     */
    fun requestEndConnection(context: Context): SessionSnapshot {
        val session = MiraxApp.instance.session
        session.handle(SessionAction.RequestEndConnection)
        return commit(context)
    }

    /**
     * User confirmed ending this connection.
     */
    fun confirmEndConnection(context: Context): SessionSnapshot {
        val session = MiraxApp.instance.session
        session.handle(SessionAction.EndConnection)
        return commit(context)
    }

    /**
     * User dismissed the control panel (tap on scrim).
     */
    fun collapseControlPanel(context: Context): SessionSnapshot {
        val session = MiraxApp.instance.session
        session.handle(SessionAction.CollapseControlPanel)
        return commit(context)
    }

    /**
     * Persist and apply the floating-ball setting.
     */
    fun setFloatingBallEnabled(context: Context, enabled: Boolean): SessionSnapshot {
        val session = MiraxApp.instance.session
        session.handle(SessionAction.SetFloatingBallEnabled(enabled))
        SessionPreferences.saveFloatingBallEnabled(context.applicationContext, enabled)
        return commit(context)
    }

    /**
     * Persist and apply picture scale. Relayouts the picture surface when shown.
     */
    fun setPictureScale(context: Context, scale: PictureScale): SessionSnapshot {
        val session = MiraxApp.instance.session
        session.handle(SessionAction.SetPictureScale(scale))
        SessionPreferences.savePictureScale(context.applicationContext, scale)
        val snapshot = commit(context)
        PictureActivity.relayoutIfShowing()
        return snapshot
    }

    /**
     * Persist and apply orientation lock setting.
     */
    fun toggleOrientationLock(context: Context, enabled: Boolean): SessionSnapshot {
        val session = MiraxApp.instance.session
        session.handle(SessionAction.SetOrientationLock(enabled))
        SessionPreferences.saveOrientationLockEnabled(context.applicationContext, enabled)
        return commit(context)
    }

    /**
     * Dashboard reminder: ask again for overlay permission (or open settings).
     */
    fun requestOverlayPermission(context: Context): SessionSnapshot {
        val session = MiraxApp.instance.session
        session.report(OverlayPermission.report(context))
        session.handle(SessionAction.RequestOverlayPermission)
        return commit(context)
    }

    /**
     * User left projection for the phone home screen.
     */
    fun leftProjectionToHome(context: Context): SessionSnapshot {
        val session = MiraxApp.instance.session
        session.report(OverlayPermission.report(context))
        session.handle(SessionAction.LeftProjectionToHome)
        return commit(context)
    }

    /**
     * User opened Mirax's own dashboard while connected.
     */
    fun openedMiraxDashboard(context: Context): SessionSnapshot {
        val session = MiraxApp.instance.session
        session.handle(SessionAction.OpenedMiraxDashboard)
        return commit(context)
    }

    /**
     * User tapped the floating ball to return to projection.
     */
    fun floatingBallTapped(context: Context): SessionSnapshot {
        val session = MiraxApp.instance.session
        session.handle(SessionAction.FloatingBallTapped)
        return commit(context)
    }

    /**
     * Toggle the control panel from the projection activity.
     */
    fun toggleControlPanel(context: Context): SessionSnapshot {
        val session = MiraxApp.instance.session
        session.handle(SessionAction.ToggleControlPanel)
        return commit(context)
    }

    /**
     * Persist and apply the control panel enabled setting.
     */
    fun setControlPanelEnabled(context: Context, enabled: Boolean): SessionSnapshot {
        val session = MiraxApp.instance.session
        session.handle(SessionAction.SetControlPanelEnabled(enabled))
        SessionPreferences.saveControlPanelEnabled(context.applicationContext, enabled)
        return commit(context)
    }

    /**
     * Enter mock connected state for debug / E2E verification without real remote device.
     */
    fun enterMockConnected(context: Context): SessionSnapshot {
        MiraxApp.instance.session.enterMockConnected()
        return commit(context)
    }

    /**
     * Refresh privilege, overlay grant, and push status surfaces without a user action.
     */
    fun refreshPrivilegeAndSurfaces(context: Context): SessionSnapshot {
        val appContext = context.applicationContext
        // Root probe / su helper start off the main thread; re-commit if state moves.
        RootHelper.refreshAsync(appContext) {
            val session = MiraxApp.instance.session
            session.report(PrivilegeProbe.probe(appContext))
            commit(appContext)
        }
        val session = MiraxApp.instance.session
        session.report(PrivilegeProbe.probe(appContext))
        session.report(OverlayPermission.report(appContext))
        session.report(WifiRadio.report(appContext))
        return commit(appContext)
    }

    /**
     * Map [Display.getRotation] to degrees the session understands.
     *
     * Args:
     *     context: Used to resolve the display manager.
     *     displayId: Specific display, or null for the default display.
     */
    internal fun pictureRotationDegrees(context: Context, displayId: Int?): Int {
        val display = findDisplay(context, displayId) ?: return 0
        return when (display.rotation) {
            Surface.ROTATION_0 -> 0
            Surface.ROTATION_90 -> 90
            Surface.ROTATION_180 -> 180
            Surface.ROTATION_270 -> 270
            else -> 0
        }
    }

    /** Capture the projection display's paired pixel and DPI axes once for EDID and HID. */
    @Suppress("DEPRECATION")
    internal fun pictureDisplaySize(context: Context, displayId: Int): WfdDisplaySize {
        val display = PictureActivity.current()?.window?.decorView?.display
            ?: findDisplay(context, displayId)
            ?: return WfdDisplaySize.UNKNOWN
        // Real metrics pair pixels and physical DPI in the display's current orientation.
        val metrics = DisplayMetrics()
        display.getRealMetrics(metrics)
        return WfdDisplaySize.fromPixels(metrics.widthPixels, metrics.heightPixels, metrics.xdpi, metrics.ydpi)
    }

    private fun findDisplay(context: Context, displayId: Int?): Display? =
        context.getSystemService(DisplayManager::class.java)?.getDisplay(displayId ?: Display.DEFAULT_DISPLAY)
}

/**
 * Shared dispatch and commit sequence, with only native operations replaceable.
 *
 * @param session real product session receiving actions and native facts
 * @param native native operations performed in the original host order
 */
internal class SessionHostImplementation(
    private val session: me.trinitrix.mirax.session.MiraxSession,
    private val native: SessionHostEffects,
) {
    /** @return the post-action snapshot after synchronization and refresh */
    fun dispatchConnectionEvent(action: SessionAction): SessionSnapshot {
        session.handle(action)
        val snapshot = if (action is SessionAction.AppendConnectionLog) {
            val local = session.snapshot()
            if (local.effects.isEmpty()) local else commit()
        } else {
            commit()
        }
        native.refresh()
        if (action is SessionAction.BeginConnectionRun && action.remoteHost.isNotBlank()) {
            native.resolveSourceDeviceName(session, action.remoteHost, session.sourceNameGeneration)
        }
        return snapshot
    }

    /** @return the final snapshot after the original complete synchronization */
    fun commit(): SessionSnapshot {
        native.syncOwner(session.snapshot().wfdOwner)
        maybeApplyProvisioningWmSize()
        val snapshot = session.snapshot()
        native.saveAdvertising(snapshot.advertisingEnabled)
        native.saveResolutionSettings(session.exportSettings())
        native.syncWifi(snapshot.advertisingEnabled)
        native.syncAutoStop(snapshot)
        native.syncKeepAlive(snapshot)
        native.updateWidget(snapshot)
        native.requestTileListening()
        native.syncFloatingBall(snapshot)
        applyEffects(snapshot)
        // Apply one-shot effects before the owner receives the advertise command.
        val afterEffects = session.snapshot()
        native.syncOwner(afterEffects.wfdOwner)
        val advertiseOk = native.syncAdvertise(afterEffects.wfdAdvertise)
        if (afterEffects.wfdAdvertise != null && !advertiseOk) {
            session.handle(SessionAction.BeaconFailed)
            applyEffects(session.snapshot())
        }
        native.syncReceiver(afterEffects.wfdAdvertise, afterEffects.preferredMode)
        return session.snapshot()
    }

    /** Feed provisioning facts only when the real session permits the pending read. */
    private fun maybeApplyProvisioningWmSize() {
        val snapshot = session.snapshot()
        if (SessionEffect.ReadPlainWmSizeForProvisioning !in snapshot.effects) {
            return
        }
        if (!snapshot.canReadWmSize) {
            return
        }
        val reading = native.readPlainWmSize() ?: return
        session.report(PictureRotationReport(degrees = native.pictureRotationDegrees()))
        session.handle(SessionAction.ApplyProvisioningWmSize(reading))
    }

    /** Apply one-shot effects in host order, then acknowledge them in the real session. */
    private fun applyEffects(snapshot: SessionSnapshot) {
        var consumed = false
        if (SessionEffect.ShowShizukuNotOpenToast in snapshot.effects) {
            native.showShizukuNotOpenToast()
            consumed = true
        }
        if (SessionEffect.ShowAdvertiseFailedToast in snapshot.effects) {
            native.showAdvertiseFailedToast()
            consumed = true
        }
        if (SessionEffect.ConfirmEndConnection in snapshot.effects) {
            native.confirmEndConnection()
            consumed = true
        }
        if (SessionEffect.DropActiveConnection in snapshot.effects) {
            native.dropActiveConnection()
            consumed = true
        }
        if (SessionEffect.RequestOverlayPermission in snapshot.effects) {
            native.requestOverlayPermission()
            consumed = true
        }
        if (SessionEffect.OpenOverlaySettings in snapshot.effects) {
            native.openOverlaySettings()
            consumed = true
        }
        if (SessionEffect.BringProjectionToFront in snapshot.effects) {
            native.bringProjectionToFront()
            consumed = true
        }
        if (SessionEffect.PromptEnableWifi in snapshot.effects) {
            native.promptEnableWifi()
            consumed = true
        }
        if (consumed) {
            session.handle(SessionAction.AcknowledgeEffects)
        }
    }
}
