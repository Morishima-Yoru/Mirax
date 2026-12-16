package me.trinitrix.mirax.ui.projection

import android.content.pm.ApplicationInfo
import android.content.res.Configuration
import android.os.Bundle
import android.view.KeyEvent
import android.view.MotionEvent
import android.widget.FrameLayout
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import com.google.android.material.button.MaterialButton
import me.trinitrix.mirax.MiraxApp
import me.trinitrix.mirax.ProjectionControlButton
import me.trinitrix.mirax.SessionHost
import me.trinitrix.mirax.gesture.PictureGestureProtection
import me.trinitrix.mirax.session.PictureRotationReport
import me.trinitrix.mirax.session.ScreenPhase
import me.trinitrix.mirax.session.SessionAction
import me.trinitrix.mirax.session.SessionSnapshot
import me.trinitrix.mirax.ui.home.MainActivity
import me.trinitrix.mirax.wfd.UibcTouchChannel
import java.lang.ref.WeakReference

/** Fullscreen Miracast host coordinating the projection views and gesture protection lifecycle. */
class PictureActivity : AppCompatActivity() {
    private val isDebuggable: Boolean
        get() = (applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0

    internal lateinit var gestureProtection: PictureGestureProtection
        private set
    private val ctrlEnterPress = CtrlEnterPress()
    private val viewport = ProjectionViewportController(
        activity = this,
        onGeometryChanged = ::onPictureGeometryChanged,
        onCutoutPaddingChanged = { inputRouter.endPictureContacts() },
        onPictureLaidOut = { inputRouter.layoutCursor() },
    )
    private val inputRouter: ProjectionInputRouter = ProjectionInputRouter(
        activity = this,
        isProtectionWaiting = { controlPanel.isProtectionWaiting },
        isPanelVisible = { controlPanel.isPanelVisible == true },
        controlButton = { controlPanel.controlButtonOrNull },
        debugOverlay = { debugOverlay.viewOrNull },
        onVolumeEntryChanged = ::syncProtectionHost,
        appliedFrame = { mode, scale -> viewport.appliedFrame(mode, scale) },
    )
    private val controlPanel = ProjectionControlPanelHost(
        activity = this,
        viewport = viewport,
        inputRouter = inputRouter,
        protection = ::protectionOrNull,
        isCurrentHost = { current() === this },
        applySession = ::applySession,
        syncProtectionHost = ::syncProtectionHost,
    )
    private val debugOverlay = ProjectionDebugOverlayController(this, viewport, inputRouter)

    internal val isPanelOpenPending: Boolean get() = controlPanel.isPanelOpenPending
    internal val isConfirmDialogPending: Boolean get() = controlPanel.isConfirmDialogPending
    internal val controlPanelRoot: FrameLayout get() = controlPanel.controlPanelRoot
    internal val endConnectionDialog: AlertDialog? get() = controlPanel.endConnectionDialog
    internal val controlButton: ProjectionControlButton get() = controlPanel.controlButton
    internal val controlPanelEndButton: MaterialButton get() = controlPanel.controlPanelEndButton
    internal val isProtectionWaiting: Boolean get() = controlPanel.isProtectionWaiting

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        takeProjectionHost()
        viewport.createViews(inputRouter::bindPictureTouch)
        inputRouter.attachCursor(viewport.stage)
        viewport.stage.isClickable = true
        controlPanel.attach()
        setContentView(viewport.stage)
        debugOverlay.attach(controlPanel.phoneControls)
        controlPanel.bringControlsToFront()

        viewport.observeLayout(
            onStageLayoutChanged = {
                syncProtectionHost()
                viewport.layoutPicture()
                updateGestureExclusion()
            },
            onHostAttached = ::syncProtectionHost,
            onHostDetached = { protectionOrNull()?.onHostDetached() },
        )
        inputRouter.startCursorUpdates()

        onBackPressedDispatcher.addCallback(
            this,
            object : OnBackPressedCallback(true) {
                override fun handleOnBackPressed() = controlPanel.onSystemBack()
            },
        )

        val mockSession = intent.getBooleanExtra("mirax_mock_session", false) && isDebuggable
        if (mockSession) {
            SessionHost.enterMockConnected(this)
            MiraxApp.instance.session.handle(SessionAction.ToggleControlPanel)
            SessionHost.commit(this)
        }
        gestureProtection = PictureGestureProtection(applicationContext, this)
        observeInputIdentity()
        syncSystemBars()
        applySession(currentSnapshot())
        if (!mockSession) {
            debugOverlay.startUpdates()
        }
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        syncProtectionHost()
        if (hasFocus) {
            syncSystemBars()
        }
        updateGestureExclusion()
    }

    /** Keeps the PGE press paired even if opening controls changes the focused child. */
    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.keyCode == KeyEvent.KEYCODE_ENTER) {
            val handled = when (event.action) {
                KeyEvent.ACTION_DOWN -> ctrlEnterPress.onDown(
                    event.deviceId, event.downTime, event.repeatCount != 0,
                    productState = {
                        if (event.isCtrlPressed) protectionOrNull()?.currentProductState()
                            ?: PictureGestureProtection.ProductState.Off
                        else PictureGestureProtection.ProductState.Off
                    },
                    open = controlPanel::openControlPanel,
                )
                KeyEvent.ACTION_UP -> ctrlEnterPress.onUp(event.deviceId, event.downTime)
                else -> false
            }
            if (handled) return true
        }
        if (inputRouter.forwardHardwareKey(event)) return true
        return super.dispatchKeyEvent(event)
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean =
        controlPanel.onVolumeKeyDown(keyCode, event) || super.onKeyDown(keyCode, event)

    override fun onKeyLongPress(keyCode: Int, event: KeyEvent): Boolean =
        controlPanel.onVolumeKeyLongPress(keyCode) || super.onKeyLongPress(keyCode, event)

    override fun onKeyUp(keyCode: Int, event: KeyEvent): Boolean =
        controlPanel.onVolumeKeyUp(keyCode, event) || super.onKeyUp(keyCode, event)

    override fun onResume() {
        super.onResume()
        takeProjectionHost()
        inputRouter.observeInputDevices()
        syncSystemBars()
        // Projection is foreground again: hide the ball without ending the connection.
        viewport.updateLockedDirectionOnResume(currentSnapshot().orientationLockEnabled)
        val snapshot = SessionHost.projectionPresented(this)
        protectionOrNull()?.onResumed(snapshot)
        applySession(snapshot)
        debugOverlay.startUpdates()
    }

    override fun onUserLeaveHint() {
        super.onUserLeaveHint()
        // Home / Recents leave. Opening Mirax's own dashboard is reported from MainActivity.
        if (!isChangingConfigurations && !MainActivity.isShowing()) {
            SessionHost.leftProjectionToHome(this)
        }
    }

    /** End remote contacts before the picture leaves its resumed lifecycle. */
    override fun onPause() {
        protectionOrNull()?.onPaused()
        inputRouter.stopObservingInputDevices()
        endProtectedContacts()
        super.onPause()
    }

    override fun onStop() {
        viewport.cancelPendingLayout()
        protectionOrNull()?.onPaused()
        inputRouter.cancelPictureGesture()
        viewport.clearGestureExclusion()
        super.onStop()
        debugOverlay.stopUpdates()
        if (isChangingConfigurations || isFinishing) {
            return
        }
        // Fallback when onUserLeaveHint did not run (some OEM home gestures).
        if (!MainActivity.isShowing()) {
            val snap = currentSnapshot()
            if (snap.phase == ScreenPhase.CONNECTED && !snap.showFloatingBall) {
                SessionHost.leftProjectionToHome(this)
            }
        }
    }

    /** Re-samples host eligibility when the window leaves or enters multi-window. */
    override fun onMultiWindowModeChanged(isInMultiWindowMode: Boolean, newConfig: Configuration) {
        super.onMultiWindowModeChanged(isInMultiWindowMode, newConfig)
        syncProtectionHost()
    }

    /** Re-samples host eligibility when the window leaves or enters picture-in-picture. */
    override fun onPictureInPictureModeChanged(
        isInPictureInPictureMode: Boolean,
        newConfig: Configuration,
    ) {
        super.onPictureInPictureModeChanged(isInPictureInPictureMode, newConfig)
        syncProtectionHost()
    }

    /** Rebuild the projection layout and controls after device rotation. */
    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        syncProtectionHost()
        viewport.updateUnlockedDirection(newConfig, currentSnapshot().orientationLockEnabled)
        syncSystemBars()
        MiraxApp.instance.session.report(
            PictureRotationReport(SessionHost.pictureRotationDegrees(this, displayId = null)),
        )
        onPictureGeometryChanged()
        controlPanel.rebuild()
        applySession(currentSnapshot())
    }

    override fun onDestroy() {
        viewport.cancelPendingLayout()
        controlPanel.clearPendingRequests()
        protectionOrNull()?.close()
        endProtectedContacts()
        debugOverlay.clearPositionCallback()
        controlPanel.clearPositionCallback()
        debugOverlay.stopUpdates()
        controlPanel.dismissDialog()
        if (showing?.get() === this) {
            showing = null
        }
        inputRouter.stopCursorUpdates()
        viewport.clearDecoder()
        super.onDestroy()
    }

    private fun applySession(snapshot: SessionSnapshot) {
        // Same presentation decision drives cover visibility and input admission.
        controlPanel.updateProtectionWaiting(snapshot)
        inputRouter.updateInputAdmission(snapshot)
        if (!snapshot.showPicture) {
            protectionOrNull()?.sync(snapshot)
            finish()
            return
        }
        controlPanel.render(snapshot)
        viewport.requestInsets()
        viewport.layoutPicture()
        debugOverlay.render(snapshot)
        protectionOrNull()?.sync(snapshot)
    }

    private fun protectionOrNull(): PictureGestureProtection? =
        if (::gestureProtection.isInitialized) gestureProtection else null

    private fun takeProjectionHost() {
        val previous = current()
        if (previous === this) return
        showing = WeakReference(this)
        previous?.releaseGestureProtectionForCover()
    }

    private fun syncProtectionHost() {
        protectionOrNull()?.sync(currentSnapshot())
    }

    private fun onPictureGeometryChanged() {
        endProtectedContacts()
        protectionOrNull()?.onGeometryChanged()
    }

    private fun syncSystemBars() {
        viewport.syncSystemBars(protectionOrNull()?.currentProductState() == PictureGestureProtection.ProductState.Active)
    }

    private fun updateGestureExclusion() {
        viewport.updateGestureExclusion(controlPanel.isPanelVisible, isProtectionWaiting)
    }

    internal fun gestureProtectionState(): PictureGestureProtection.ProductState =
        protectionOrNull()?.currentProductState() ?: PictureGestureProtection.ProductState.Paused(
            PictureGestureProtection.PausedReason.NotResumed,
        )

    internal fun releaseGestureProtectionForCover() {
        protectionOrNull()?.onCovered()
    }

    /** Refreshes only the waiting cover, input admission and immersive window state. */
    internal fun notifyProtectionStatusChanged() {
        if (current() !== this || isFinishing || isDestroyed || !viewport.isViewReady) return
        controlPanel.updateProtectionWaiting(currentSnapshot())
        updateGestureExclusion()
        syncSystemBars()
    }

    /** Predecessor retirement keeps its existing full re-render; status changes stay targeted. */
    internal fun onProtectionPredecessorRetired() {
        if (current() === this && !isFinishing && !isDestroyed) applySession(currentSnapshot())
    }

    internal fun openControlPanelFromProtection() {
        controlPanel.openControlPanel()
    }

    internal fun currentSnapshot(): SessionSnapshot = MiraxApp.instance.session.snapshot()

    internal fun isConfirmDialogShowing(): Boolean = controlPanel.isConfirmDialogShowing()

    internal fun endProtectedContacts() = inputRouter.endProtectedContacts()

    internal fun hasProtectionFullscreenHost(): Boolean = viewport.hasProtectionFullscreenHost()

    internal fun isProtectionEntryReachable(): Boolean = controlPanel.isProtectionEntryReachable()

    internal fun observeInputIdentity(): UibcTouchChannel.InputIdentity = inputRouter.observeInputIdentity()

    internal fun dispatchProtectedTouch(event: MotionEvent, pictureGeneration: Long?) =
        inputRouter.dispatchProtectedTouch(event, pictureGeneration)

    internal fun dispatchProtectedHover(event: MotionEvent, generation: Long) =
        inputRouter.dispatchProtectedHover(event, generation)

    fun showEndConnectionConfirm(onConfirmed: () -> Unit) = controlPanel.showEndConnectionConfirm(onConfirmed)

    /** Owns only Enter presses accepted by the PGE shortcut, independently of further modifiers or settings. */
    internal class CtrlEnterPress {
        private val ownedDownTimes = mutableMapOf<Int, Long>()

        /** @return Whether this down/repeat belongs to the shortcut rather than ordinary key dispatch. */
        fun onDown(
            deviceId: Int,
            downTime: Long,
            isRepeat: Boolean,
            productState: () -> PictureGestureProtection.ProductState,
            open: () -> Boolean,
        ): Boolean {
            if (ownedDownTimes[deviceId] == downTime) return true
            if (isRepeat) return false
            ownedDownTimes.remove(deviceId)
            if (productState() != PictureGestureProtection.ProductState.Active || !open()) return false
            ownedDownTimes[deviceId] = downTime
            return true
        }

        /** @return Whether this release matches a down consumed by this Activity. */
        fun onUp(deviceId: Int, downTime: Long): Boolean = ownedDownTimes.remove(deviceId, downTime)
    }

    companion object {
        @Volatile
        private var showing: WeakReference<PictureActivity>? = null

        fun current(): PictureActivity? = showing?.get()

        fun finishIfShowing() {
            showing?.get()?.finish()
            showing = null
        }

        /** Re-apply placement after the session picture scale changes. */
        fun relayoutIfShowing() {
            showing?.get()?.runOnUiThread {
                showing?.get()?.viewport?.layoutPicture()
            }
        }

        /** Re-apply the latest session snapshot to the live picture surface. */
        fun refreshIfShowing() {
            showing?.get()?.runOnUiThread {
                showing?.get()?.applySession(MiraxApp.instance.session.snapshot())
            }
        }
    }
}
