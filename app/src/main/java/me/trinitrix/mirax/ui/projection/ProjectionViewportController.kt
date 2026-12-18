package me.trinitrix.mirax.ui.projection

import android.app.Activity
import android.content.pm.ActivityInfo
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.Rect
import android.os.Looper
import android.util.Log
import android.view.Display
import android.view.Gravity
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import me.trinitrix.mirax.MiraxApp
import me.trinitrix.mirax.SessionHost
import me.trinitrix.mirax.session.PicturePlacement
import me.trinitrix.mirax.session.SessionAction
import me.trinitrix.mirax.session.PictureScale
import me.trinitrix.mirax.session.PictureTouchMap
import me.trinitrix.mirax.session.VideoMode
import me.trinitrix.mirax.wfd.SinkConnectionController

/**
 * Whether the measured host bounds and mode match the full default-display root.
 *
 * Public MAIN metadata is a gate, not proof of when the OS commits a windowing transition.
 *
 * @param displayId Display id of the attached host decor.
 * @param currentWidth Bounded current window width, not a display-wide estimate.
 * @param maximumWidth Maximum bounded window width available on that display.
 */
internal fun isFullscreenHost(
    attached: Boolean,
    displayId: Int,
    inMultiWindowMode: Boolean,
    inPictureInPictureMode: Boolean,
    currentWidth: Int,
    currentHeight: Int,
    maximumWidth: Int,
    maximumHeight: Int,
): Boolean {
    if (!attached) return false
    if (displayId != Display.DEFAULT_DISPLAY) return false
    if (inMultiWindowMode || inPictureInPictureMode) return false
    if (currentWidth <= 0 || currentHeight <= 0) return false
    if (maximumWidth <= 0 || maximumHeight <= 0) return false
    return currentWidth == maximumWidth && currentHeight == maximumHeight
}

/** Owns the video surface, picture placement and fullscreen projection window. */
internal class ProjectionViewportController(
    private val activity: Activity,
    private val onGeometryChanged: () -> Unit,
    private val onCutoutPaddingChanged: () -> Unit,
    private val onPictureLaidOut: () -> Unit,
) : SurfaceHolder.Callback {
    lateinit var stage: FrameLayout
        private set
    lateinit var surfaceView: SurfaceView
        private set
    val isViewReady: Boolean get() = ::stage.isInitialized

    var lockedDirectionIsLandscape: Boolean = true
        private set
    /** Decoder buffer size for [SurfaceHolder.setFixedSize]; may be padded. */
    var bufferW: Int = 0
        private set
    var bufferH: Int = 0
        private set
    private var currentFixedW: Int = 0
    private var currentFixedH: Int = 0
    private var lastPictureFrame: PictureFrame? = null
    private val appliedFrames = PictureTouchMap.AppliedFrameState()
    private var formatRevision: Long = 0L
    private val pictureLayoutRunnable = Runnable { layoutPicture() }

    /** Pixel and visible-viewport geometry for the current picture. */
    private data class PictureFrame(
        val pictureWidth: Int,
        val pictureHeight: Int,
        val left: Int,
        val top: Int,
        val width: Int,
        val height: Int,
        val visibleLeft: Int,
        val visibleTop: Int,
        val visibleRight: Int,
        val visibleBottom: Int,
    )

    /** Initializes the window and its backmost picture layer before other layers are attached. */
    fun createViews(bindPictureTouch: (SurfaceView) -> Unit) {
        lockedDirectionIsLandscape = activity.resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
        WindowCompat.setDecorFitsSystemWindows(activity.window, false)
        activity.window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        stage = FrameLayout(activity).apply {
            setBackgroundColor(Color.BLACK)
            clipChildren = true
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
            )
        }
        surfaceView = SurfaceView(activity).apply {
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
                Gravity.TOP or Gravity.START,
            )
            isClickable = true
            bindPictureTouch(this)
        }
        stage.addView(surfaceView)
    }

    /** Installs layout, attachment and decoder callbacks after the layers are mounted. */
    fun observeLayout(
        onStageLayoutChanged: () -> Unit,
        onHostAttached: () -> Unit,
        onHostDetached: () -> Unit,
    ) {
        surfaceView.holder.addCallback(this)
        surfaceView.addOnLayoutChangeListener { _, l, t, r, b, oldL, oldT, oldR, oldB ->
            commitAppliedFrame()
            if (l != oldL || t != oldT || r != oldR || b != oldB) {
                onGeometryChanged()
            }
        }
        stage.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> onStageLayoutChanged() }
        stage.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(view: View) = onHostAttached()
            override fun onViewDetachedFromWindow(view: View) = onHostDetached()
        })
        ViewCompat.setOnApplyWindowInsetsListener(stage) { view, insets ->
            applyProjectionCutoutInsets(view, insets)
            insets
        }
        SinkConnectionController.decoder.onFormat = { w, h, fps ->
            val revision = ++formatRevision
            activity.runOnUiThread {
                if (revision != formatRevision) return@runOnUiThread
                bufferW = w
                bufferH = h
                val applied = VideoMode(w, h, if (fps > 0) fps else 60)
                if (MiraxApp.instance.session.snapshot().selectedMode != applied) {
                    SessionHost.dispatchConnectionEvent(activity, SessionAction.SourceSelectedMode(applied))
                    PictureActivity.refreshIfShowing()
                }
                layoutPicture()
            }
        }
    }

    override fun surfaceCreated(holder: SurfaceHolder) {
        SinkConnectionController.decoder.attachSurface(holder.surface)
    }

    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
        SinkConnectionController.decoder.attachSurface(holder.surface)
        layoutPicture()
    }

    override fun surfaceDestroyed(holder: SurfaceHolder) {
        appliedFrames.clear()
        onGeometryChanged()
        SinkConnectionController.decoder.attachSurface(null)
    }

    /** Releases the decoder surface and the host's format listener. */
    fun clearDecoder() {
        formatRevision++
        appliedFrames.clear()
        SinkConnectionController.decoder.attachSurface(null)
        SinkConnectionController.decoder.onFormat = null
    }

    /** Samples device orientation when the resumed locked picture has no requested orientation yet. */
    fun updateLockedDirectionOnResume(orientationLockEnabled: Boolean) {
        if (orientationLockEnabled && activity.requestedOrientation == ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED) {
            lockedDirectionIsLandscape = activity.resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
        }
    }

    /** Tracks orientation changes while the screen follows the device. */
    fun updateUnlockedDirection(newConfig: Configuration, orientationLockEnabled: Boolean) {
        if (!orientationLockEnabled) {
            lockedDirectionIsLandscape = newConfig.orientation == Configuration.ORIENTATION_LANDSCAPE
        }
    }

    /** Captures the current direction when the user enables the lock. */
    fun changeOrientationLock(enabled: Boolean) {
        if (enabled) {
            lockedDirectionIsLandscape = activity.resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
        }
        applyOrientationLock(enabled)
    }

    /** Switches between sensor landscape and sensor portrait while locked. */
    fun rotateLockedDirection() {
        lockedDirectionIsLandscape = !lockedDirectionIsLandscape
        applyOrientationLock(true)
    }

    /** Applies the saved lock or restores free sensor rotation. */
    fun applyOrientationLock(orientationLockEnabled: Boolean) {
        activity.requestedOrientation = if (orientationLockEnabled) {
            if (lockedDirectionIsLandscape) ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
            else ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT
        } else {
            ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
        }
    }

    /** Requests the configured projection cutout insets again. */
    fun requestInsets() {
        ViewCompat.requestApplyInsets(stage)
    }

    private fun applyProjectionCutoutInsets(view: View, insets: WindowInsetsCompat) {
        val avoidCutout = MiraxApp.instance.session.snapshot().cameraCutoutAffectsLayout
        val padding = if (avoidCutout) {
            val cutout = insets.getInsets(WindowInsetsCompat.Type.displayCutout())
            Rect(cutout.left, cutout.top, cutout.right, cutout.bottom)
        } else {
            Rect()
        }
        if (view.paddingLeft == padding.left && view.paddingTop == padding.top &&
            view.paddingRight == padding.right && view.paddingBottom == padding.bottom
        ) {
            return
        }
        onCutoutPaddingChanged()
        view.setPadding(padding.left, padding.top, padding.right, padding.bottom)
        view.post { layoutPicture() }
    }

    /** Re-applies surface placement and fixed buffer size from the current session. */
    fun layoutPicture() {
        if (stage.isInLayout) {
            // Apply child parameters after the parent traversal so measured bounds can catch up.
            cancelPendingLayout()
            stage.post(pictureLayoutRunnable)
            return
        }
        if (stage.width <= 0 || stage.height <= 0) {
            clearPictureFrame()
            return
        }
        val snapshot = MiraxApp.instance.session.snapshot()
        val picture = snapshot.selectedMode ?: run {
            clearPictureFrame()
            return
        }
        val pictureW = picture.width
        val pictureH = picture.height
        if (pictureW <= 0 || pictureH <= 0) {
            clearPictureFrame()
            return
        }
        val rect = placePicture(pictureW, pictureH, snapshot.pictureScale)
        val targetW = maxOf(1, rect.width)
        val targetH = maxOf(1, rect.height)
        val clipLeft = stage.paddingLeft
        val clipTop = stage.paddingTop
        val clipRight = stage.width - stage.paddingRight
        val clipBottom = stage.height - stage.paddingBottom
        appliedFrames.publish(
            mode = picture,
            scale = snapshot.pictureScale,
            left = clipLeft + rect.left,
            top = clipTop + rect.top,
            width = targetW,
            height = targetH,
            clipLeft = clipLeft,
            clipTop = clipTop,
            clipRight = clipRight,
            clipBottom = clipBottom,
        )
        val frame = PictureFrame(
            pictureWidth = pictureW,
            pictureHeight = pictureH,
            left = rect.left,
            top = rect.top,
            width = targetW,
            height = targetH,
            visibleLeft = stage.paddingLeft,
            visibleTop = stage.paddingTop,
            visibleRight = stage.width - stage.paddingRight,
            visibleBottom = stage.height - stage.paddingBottom,
        )
        if (lastPictureFrame != frame) {
            onGeometryChanged()
        }
        lastPictureFrame = frame
        val currentParams = surfaceView.layoutParams as? FrameLayout.LayoutParams
        if (currentParams == null ||
            currentParams.width != targetW ||
            currentParams.height != targetH ||
            currentParams.leftMargin != rect.left ||
            currentParams.topMargin != rect.top
        ) {
            val params = FrameLayout.LayoutParams(
                targetW,
                targetH,
                Gravity.TOP or Gravity.START,
            )
            params.leftMargin = rect.left
            params.topMargin = rect.top
            surfaceView.layoutParams = params
        }
        val fixedW = if (bufferW > 0) bufferW else pictureW
        val fixedH = if (bufferH > 0) bufferH else pictureH
        if (fixedW != currentFixedW || fixedH != currentFixedH) {
            currentFixedW = fixedW
            currentFixedH = fixedH
            surfaceView.holder.setFixedSize(fixedW, fixedH)
        }
        surfaceView.post { commitAppliedFrame() }
        onPictureLaidOut()
    }

    /** Commits the pending placement only after the actual view bounds and cutout clip match. */
    private fun commitAppliedFrame() {
        if (!::stage.isInitialized || !::surfaceView.isInitialized) return
        if (stage.width <= 0 || stage.height <= 0 || surfaceView.width <= 0 || surfaceView.height <= 0) {
            appliedFrames.clear()
            return
        }
        appliedFrames.layoutApplied(
            surfaceView.left,
            surfaceView.top,
            surfaceView.width,
            surfaceView.height,
            stage.paddingLeft,
            stage.paddingTop,
            stage.width - stage.paddingRight,
            stage.height - stage.paddingBottom,
        )
    }

    /** @return Committed placement for the current mode and scale, or null until measured. */
    fun appliedFrame(mode: VideoMode?, scale: PictureScale): PictureTouchMap.AppliedFrame? =
        appliedFrames.admit(mode, scale)

    /** @return Picture placement in the available stage, excluding its cutout padding. */
    fun placePicture(pictureW: Int, pictureH: Int, scale: PictureScale): PicturePlacement.Rect =
        PicturePlacement.place(
            pictureWidth = pictureW,
            pictureHeight = pictureH,
            panelWidth = stage.width - stage.paddingLeft - stage.paddingRight,
            panelHeight = stage.height - stage.paddingTop - stage.paddingBottom,
            scale = scale,
        )

    private fun clearPictureFrame() {
        appliedFrames.clear()
        if (lastPictureFrame != null) {
            onGeometryChanged()
        }
        lastPictureFrame = null
    }

    /** Removes the deferred placement pass without affecting inset callbacks. */
    fun cancelPendingLayout() {
        stage.removeCallbacks(pictureLayoutRunnable)
    }

    /** @return Measured fullscreen scope of the attached stage/decor; no receiver focus inference. */
    fun hasProtectionFullscreenHost(): Boolean {
        check(Looper.myLooper() === Looper.getMainLooper()) { "Host scope must be sampled on MAIN" }
        if (!::stage.isInitialized || !stage.isAttachedToWindow || !stage.isShown) return false
        val decor = activity.window.peekDecorView() ?: return false
        val display = decor.display ?: return false
        if (!display.isValid || stage.display?.displayId != display.displayId || stage.rootView !== decor) return false
        return try {
            val metrics = activity.windowManager.currentWindowMetrics.bounds
            val maximum = activity.windowManager.maximumWindowMetrics.bounds
            val origin = IntArray(2)
            decor.getLocationOnScreen(origin)
            isFullscreenHost(
                attached = decor.isAttachedToWindow,
                displayId = display.displayId,
                inMultiWindowMode = activity.isInMultiWindowMode,
                inPictureInPictureMode = activity.isInPictureInPictureMode,
                currentWidth = decor.width,
                currentHeight = decor.height,
                maximumWidth = maximum.width(),
                maximumHeight = maximum.height(),
            ) && metrics == maximum && origin[0] == maximum.left && origin[1] == maximum.top
        } catch (error: RuntimeException) {
            Log.w("PictureActivity", "Projection window metrics unavailable", error)
            false
        }
    }

    /** Requests Back-gesture ownership only for the focused, unobstructed picture. */
    fun updateGestureExclusion(panelVisible: Boolean?, protectionWaiting: Boolean) {
        if (!::stage.isInitialized || panelVisible == null) return
        val pictureActive = activity.hasWindowFocus() && MiraxApp.instance.session.snapshot().showPicture &&
            !panelVisible && !protectionWaiting
        // Sticky immersive hides navigation; mandatory Home/Recents gestures remain system-owned.
        stage.systemGestureExclusionRects = if (pictureActive && stage.width > 0 && stage.height > 0) {
            listOf(Rect(0, 0, stage.width, stage.height))
        } else {
            emptyList()
        }
    }

    /** Releases the Activity's gesture exclusion when stopped. */
    fun clearGestureExclusion() {
        stage.systemGestureExclusionRects = emptyList()
    }

    /** Shows real bars while PGE is Active so edge swipes never request transient bars. */
    fun syncSystemBars(protectionActive: Boolean) {
        if (protectionActive) {
            showSystemBarsForProtection()
        } else {
            hideSystemBars()
        }
    }

    private fun hideSystemBars() {
        val window = activity.window
        window.attributes = window.attributes.apply {
            layoutInDisplayCutoutMode =
                WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
        }
        val controller = WindowInsetsControllerCompat(window, window.decorView)
        controller.systemBarsBehavior =
            WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        controller.hide(WindowInsetsCompat.Type.statusBars() or WindowInsetsCompat.Type.navigationBars())
        if (::stage.isInitialized) {
            requestInsets()
        }
    }

    /** Transparent real bars keep fullscreen layout without transient-bar gesture bypass. */
    private fun showSystemBarsForProtection() {
        val window = activity.window
        window.clearFlags(WindowManager.LayoutParams.FLAG_FULLSCREEN)
        window.statusBarColor = Color.TRANSPARENT
        window.navigationBarColor = Color.TRANSPARENT
        window.isStatusBarContrastEnforced = false
        window.isNavigationBarContrastEnforced = false
        window.attributes = window.attributes.apply {
            layoutInDisplayCutoutMode =
                WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
        }
        val controller = WindowInsetsControllerCompat(window, window.decorView)
        controller.systemBarsBehavior =
            WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        controller.show(WindowInsetsCompat.Type.statusBars() or WindowInsetsCompat.Type.navigationBars())
        if (::stage.isInitialized) {
            requestInsets()
        }
    }
}
