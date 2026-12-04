package me.trinitrix.mirax

import android.util.Log
import android.content.Context
import android.content.Intent
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Color
import android.content.pm.ActivityInfo
import android.content.pm.ApplicationInfo
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import com.google.android.material.button.MaterialButton
import com.google.android.material.materialswitch.MaterialSwitch
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import android.graphics.Rect
import android.graphics.RectF
import me.trinitrix.mirax.session.PicturePlacement
import me.trinitrix.mirax.session.PictureContactState
import me.trinitrix.mirax.session.PictureMouseState
import me.trinitrix.mirax.session.PictureRotationReport
import me.trinitrix.mirax.session.pictureKeyboardUsage
import me.trinitrix.mirax.session.PictureScale
import me.trinitrix.mirax.session.PictureTouchMap
import me.trinitrix.mirax.session.H264Level51
import me.trinitrix.mirax.session.ScreenPhase
import me.trinitrix.mirax.session.SessionAction
import me.trinitrix.mirax.session.SessionSnapshot
import me.trinitrix.mirax.session.VideoMode
import me.trinitrix.mirax.wfd.CursorShape
import me.trinitrix.mirax.wfd.DebugOverlayView
import me.trinitrix.mirax.wfd.MicrosoftCursorChannel
import me.trinitrix.mirax.wfd.MicrosoftCursorPackets
import me.trinitrix.mirax.wfd.SinkConnectionController
import me.trinitrix.mirax.wfd.UibcContact
import me.trinitrix.mirax.wfd.UibcPackets
import me.trinitrix.mirax.wfd.UibcPenContact
import me.trinitrix.mirax.wfd.UibcTouchChannel
import me.trinitrix.mirax.wfd.rtsp.WfdCapabilityTable
import java.lang.ref.WeakReference

/**
 * Fullscreen Miracast picture. Placement follows the session [me.trinitrix.mirax.session.PictureScale]
 * via [PicturePlacement]; views only render. Contacts on the picture are general
 * touch or S Pen when that switch is on. They do not open settings.
 *
 * System Back and the control panel are decided by [me.trinitrix.mirax.session.MiraxSession];
 * this activity only renders [SessionSnapshot] outputs and forwards actions.
 */
class PictureActivity : AppCompatActivity(), SurfaceHolder.Callback {
    private val isDebuggable: Boolean
        get() = (applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0

    private lateinit var stage: FrameLayout
    private lateinit var surfaceView: SurfaceView
    private lateinit var cursorLayer: FrameLayout
    private lateinit var cursorView: ImageView
    private var endConnectionDialog: AlertDialog? = null
    private lateinit var controlPanelRoot: FrameLayout
    private lateinit var controlPanelCardFrame: View
    private var controlPanelIsLandscape: Boolean? = null
    private lateinit var controlPanelCardScrollView: ScrollView
    private lateinit var controlPanelCard: LinearLayout
    private lateinit var controlPanelPrimaryPage: LinearLayout
    private lateinit var controlPanelSettingsPage: LinearLayout
    private var showingSettingsPage = false
    private lateinit var controlPanelSourceName: TextView
    private lateinit var controlPanelResolutionValue: TextView
    private lateinit var controlPanelRefreshValue: TextView
    private lateinit var controlPanelOrientationSubtitle: TextView
    private lateinit var controlPanelRotateButton: MaterialButton
    private lateinit var controlPanelOrientationLockSwitch: MaterialSwitch
    private lateinit var controlPanelDebugOverlaySwitch: MaterialSwitch
    private lateinit var controlPanelTouchEnabledSwitch: MaterialSwitch
    private lateinit var controlPanelCameraCutoutSwitch: MaterialSwitch
    private lateinit var controlPanelEndButton: MaterialButton
    private val scaleButtons = mutableMapOf<PictureScale, MaterialButton>()
    private var lockedDirectionIsLandscape: Boolean = true
    /** Decoder buffer size for [SurfaceHolder.setFixedSize]; may be padded. */
    private var bufferW: Int = 0
    private var bufferH: Int = 0
    private var currentFixedW: Int = 0
    private var currentFixedH: Int = 0
    private var pictureInputGeneration = UibcTouchChannel.inputGeneration()
    private val pictureContacts = PictureContactState(UibcPackets.MAX_CONTACTS, pictureInputGeneration)
    private var lastPictureFrame: PictureTouchMap.AppliedFrame? = null
    private val lastPictureViewport = Rect()
    private val pictureInputFrames = PictureTouchMap.AppliedFrameState()
    private val visiblePictureBounds = Rect()
    private var lastInputAllowed = false
    private val pictureMouse = PictureMouseState()
    private var desktopInputGeneration: Long? = null
    private var projectionResumed = false
    private var prewarmId: String? = null
    private var hasDecoderSurface = false

    private var cursorPictureX = 0
    private var cursorPictureY = 0
    private var cursorShape: CursorShape<Bitmap>? = null
    private var cursorX: PicturePlacement.CursorAxis.Transform? = null
    private var cursorY: PicturePlacement.CursorAxis.Transform? = null
    private var maskedFallbackEpoch = -1L
    private lateinit var debugOverlay: DebugOverlayView
    private val debugOverlayHandler = Handler(Looper.getMainLooper())
    private val debugOverlayRunnable = Runnable { updateDebugOverlayPeriodic() }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (intent.hasExtra(EXTRA_PREWARM_ID)) {
            val id = intent.getStringExtra(EXTRA_PREWARM_ID)
            val bound = id != null && current() == null &&
                SinkConnectionController.bindPicturePrewarm(id, Runnable { onPrewarmExpired() })
            if (!bound) {
                finish()
                return
            }
            prewarmId = id
        }
        current()?.endDesktopInput()
        showing = WeakReference(this)
        lockedDirectionIsLandscape = resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
        WindowCompat.setDecorFitsSystemWindows(window, false)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        stage = FrameLayout(this).apply {
            setBackgroundColor(Color.BLACK)
            clipChildren = true
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
            )
        }
        surfaceView = SurfaceView(this).apply {
            id = R.id.picture_surface
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
                Gravity.TOP or Gravity.LEFT,
            )
            isClickable = true
            setOnTouchListener { _, event ->
                if (isMouseEvent(event)) forwardPictureMouse(event) else {
                    forwardPictureTouch(event)
                    true
                }
            }
            setOnHoverListener { _, event ->
                if (isMouseEvent(event)) forwardPictureMouse(event) else {
                    forwardPictureHover(event)
                    true
                }
            }
            setOnGenericMotionListener { _, event -> isMouseEvent(event) && forwardPictureMouse(event) }
            addOnLayoutChangeListener { _, left, top, right, bottom, _, _, _, _ ->
                pictureInputFrames.layoutApplied(width = right - left, height = bottom - top)
                updateCursorGeometry()
            }
        }
        stage.addView(surfaceView)
        cursorView = ImageView(this).apply {
            visibility = View.INVISIBLE
            isClickable = false
            isFocusable = false
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            scaleType = ImageView.ScaleType.FIT_XY
            layoutParams = FrameLayout.LayoutParams(0, 0, Gravity.TOP or Gravity.LEFT)
        }
        cursorLayer = FrameLayout(this).apply {
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
            addView(cursorView)
        }
        stage.addView(
            cursorLayer,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
                Gravity.TOP or Gravity.LEFT,
            ),
        )
        stage.setOnClickListener {
            if (MiraxApp.instance.session.snapshot().showPicture) {
                applySession(SessionHost.toggleControlPanel(this@PictureActivity))
            }
        }
        stage.setOnLongClickListener { true }

        controlPanelRoot = FrameLayout(this).apply {
            visibility = View.GONE
        }
        stage.addView(
            controlPanelRoot,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
            ),
        )
        setContentView(stage)

        debugOverlay = DebugOverlayView(this, null).apply {
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.TOP or Gravity.END,
            ).apply {
                rightMargin = MiraxUi.dp(this@PictureActivity, 16)
                topMargin = MiraxUi.dp(this@PictureActivity, 16)
            }
            visibility = View.GONE
        }
        stage.addView(debugOverlay)
        debugOverlay.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> endCoveredContacts() }
        debugOverlay.onPositionChanged = { endCoveredContacts() }
        stage.bringChildToFront(controlPanelRoot)

        surfaceView.holder.addCallback(this)
        stage.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> layoutPicture() }
        ViewCompat.setOnApplyWindowInsetsListener(stage) { view, insets ->
            applyProjectionCutoutInsets(view, insets)
            insets
        }

        SinkConnectionController.decoder.onFormat = { w, h, fps ->
            runOnUiThread {
                val decoder = SinkConnectionController.decoder
                if (w != decoder.inputWidth || h != decoder.inputHeight) return@runOnUiThread
                val session = MiraxApp.instance.session
                val snapshot = session.snapshot()
                if (!snapshot.showPicture) return@runOnUiThread
                val refreshHz = if (fps > 0) fps else snapshot.selectedMode?.refreshHz ?: 60
                val mode = VideoMode(w, h, refreshHz)
                if (snapshot.connectionOfferModes != null && mode !in snapshot.connectionOfferModes) {
                    Log.w("PictureActivity", "decoder format ${mode.format()} not in advertised set, ignoring")
                    return@runOnUiThread
                }
                if (!H264Level51.fits(mode)) {
                    Log.w("PictureActivity", "decoder format ${mode.format()} exceeds Level 5.1, ignoring")
                    return@runOnUiThread
                }
                session.handle(SessionAction.SourceSelectedMode(mode))
                val after = session.snapshot()
                if (after.selectedMode != mode) {
                    Log.w("PictureActivity", "decoder format ${mode.format()} rejected by session, ignoring")
                    return@runOnUiThread
                }
                if (after.touchEnabled) UibcTouchChannel.setPictureSize(w, h)
                bufferW = w
                bufferH = h
                layoutPicture()
            }
        }
        if (WfdCapabilityTable.ADVERTISE_HARDWARE_CURSOR) {
            MicrosoftCursorChannel.onPosition = { epoch, x, y ->
                if (cursorShape?.epoch == epoch) {
                    cursorPictureX = x
                    cursorPictureY = y
                    translateCursor()
                }
            }
            MicrosoftCursorChannel.onBitmap = ::applyCursorBitmap
        }

        installImmersiveBackBridge()
        onBackPressedDispatcher.addCallback(
            this,
            object : OnBackPressedCallback(true) {
                override fun handleOnBackPressed() {
                    if (!MiraxApp.instance.session.snapshot().showPicture) return
                    if (showingSettingsPage) {
                        showSettingsPage(false)
                    } else {
                        applySession(SessionHost.onSystemBack(this@PictureActivity))
                    }
                }
            },
        )

        val mockSession = intent.getBooleanExtra("mirax_mock_session", false) && isDebuggable
        if (mockSession) {
            SessionHost.enterMockConnected(this)
            MiraxApp.instance.session.handle(SessionAction.ToggleControlPanel)
            SessionHost.commit(this)
        }
        hideSystemBars()
        applySession(MiraxApp.instance.session.snapshot())
        if (!mockSession) {
            startDebugOverlayUpdates()
        }
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) {
            hideSystemBars()
        } else {
            endDesktopInput()
            finishPrewarmBeforePlay()
        }
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.isFromSource(InputDevice.SOURCE_KEYBOARD) &&
            (event.action == KeyEvent.ACTION_DOWN || event.action == KeyEvent.ACTION_UP)
        ) {
            val usage = pictureKeyboardUsage(event.keyCode)
            val generation = usage?.let { admitDesktopInput(UibcPackets.HID_KEYBOARD) }
            if (usage != null && generation != null) {
                val down = event.action == KeyEvent.ACTION_DOWN
                // The source repeats held keys; repeats cannot start a new press after a reset.
                if ((down && event.repeatCount > 0) || UibcTouchChannel.submitKey(usage, down, generation)) return true
            }
        }
        return super.dispatchKeyEvent(event)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        if (intent.hasExtra(EXTRA_PREWARM_ID)) return
        setIntent(intent)
        if (prewarmId == null && MiraxApp.instance.session.snapshot().showPicture) {
            applySession(MiraxApp.instance.session.snapshot())
        }
    }

    override fun onResume() {
        super.onResume()
        projectionResumed = true
        hideSystemBars()
        // Projection is foreground again — hide the ball without ending the connection.
        val session = MiraxApp.instance.session
        if (session.snapshot().orientationLockEnabled && requestedOrientation == ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED) {
            lockedDirectionIsLandscape = resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
        }
        if (session.snapshot().showFloatingBall) {
            applySession(SessionHost.openedMiraxDashboard(this))
        } else {
            applySession(session.snapshot())
        }
        startDebugOverlayUpdates()
    }

    override fun onUserLeaveHint() {
        super.onUserLeaveHint()
        if (finishPrewarmBeforePlay()) return
        // Home / Recents leave. Opening Mirax's own dashboard is reported from MainActivity.
        if (!isChangingConfigurations && !MainActivity.isShowing()) {
            SessionHost.leftProjectionToHome(this)
        }
    }

    override fun onPause() {
        projectionResumed = false
        endDesktopInput()
        super.onPause()
    }

    override fun onStop() {
        endPictureInput()
        pictureContacts.cancelAll()
        super.onStop()
        stopDebugOverlayUpdates()
        if (finishPrewarmBeforePlay()) return
        if (isChangingConfigurations) {
            return
        }
        // Fallback when onUserLeaveHint did not run (some OEM home gestures).
        if (!MainActivity.isShowing()) {
            val snap = MiraxApp.instance.session.snapshot()
            if (snap.phase == ScreenPhase.CONNECTED && !snap.showFloatingBall) {
                SessionHost.leftProjectionToHome(this)
            }
        }
    }

    /** Apply the new projection constraints without replacing the control panel root. */
    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        if (!MiraxApp.instance.session.snapshot().orientationLockEnabled) {
            lockedDirectionIsLandscape = newConfig.orientation == Configuration.ORIENTATION_LANDSCAPE
        }
        hideSystemBars()
        MiraxApp.instance.session.report(
            PictureRotationReport(SessionHost.pictureRotationDegrees(this, displayId = null)),
        )
        applySession(MiraxApp.instance.session.snapshot())
    }

    override fun onDestroy() {
        endPictureInput()
        if (::debugOverlay.isInitialized) debugOverlay.onPositionChanged = null
        stopDebugOverlayUpdates()
        endConnectionDialog?.dismiss()
        endConnectionDialog = null
        prewarmId?.let { SinkConnectionController.releasePicturePrewarm(it) }
        if (current() === this) {
            hasDecoderSurface = false
            SinkConnectionController.decoder.attachSurface(null)
            SinkConnectionController.decoder.onFormat = null
            if (WfdCapabilityTable.ADVERTISE_HARDWARE_CURSOR) {
                MicrosoftCursorChannel.onPosition = null
                MicrosoftCursorChannel.onBitmap = null
            }
            showing = null
        }
        super.onDestroy()
    }

    override fun surfaceCreated(holder: SurfaceHolder) {
        if (!ownsPictureWindow()) return
        hasDecoderSurface = true
        SinkConnectionController.decoder.attachSurface(holder.surface)
    }

    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
        if (!ownsPictureWindow()) return
        hasDecoderSurface = true
        SinkConnectionController.decoder.attachSurface(holder.surface)
        layoutPicture()
    }

    override fun surfaceDestroyed(holder: SurfaceHolder) {
        endPictureInput()
        hasDecoderSurface = false
        if (current() === this) SinkConnectionController.decoder.attachSurface(null)
    }

    private fun ownsPictureWindow(): Boolean = current() === this && !isFinishing &&
        (prewarmId?.let(SinkConnectionController::isPicturePrewarmLive) ?: true)

    private fun detachDecoderSurfaceIfExpired() {
        val id = prewarmId ?: return
        if (SinkConnectionController.isPicturePrewarmLive(id)) return
        hasDecoderSurface = false
        if (current() === this) SinkConnectionController.decoder.attachSurface(null)
    }

    private fun onPrewarmExpired() {
        if (current() !== this) return
        detachDecoderSurfaceIfExpired()
        if (prewarmId != null && !isFinishing && !isDestroyed) finish()
    }

    private fun canUsePictureWindow(): Boolean {
        detachDecoderSurfaceIfExpired()
        if (ownsPictureWindow()) return true
        if (current() === this) finishPrewarm()
        return false
    }

    private fun finishPrewarmBeforePlay(): Boolean {
        val id = prewarmId ?: return false
        if (!SinkConnectionController.markPicturePrewarmLeaving(id)) return false
        detachDecoderSurfaceIfExpired()
        if (!isFinishing && !isDestroyed) finish()
        return true
    }

    private fun finishPrewarm() {
        prewarmId?.let { SinkConnectionController.closePicturePrewarm(it) }
    }

    /** Ends this regular projection window, not a separately owned prewarm window. */
    internal fun finishPlayback() {
        detachDecoderSurfaceIfExpired()
        if (prewarmId == null && current() === this && !isFinishing) finish()
    }

    /** Prevents the normal PLAY intent from reusing a retired window. */
    internal fun finishExpiredPrewarm() {
        detachDecoderSurfaceIfExpired()
        if (prewarmId != null) canUsePictureWindow()
    }

    private fun applySession(snapshot: SessionSnapshot) {
        if (prewarmId != null) detachDecoderSurfaceIfExpired()
        val inputAllowed = canForwardPictureInput(snapshot)
        if (!inputAllowed) {
            endPictureContacts()
        }
        if (!snapshot.touchEnabled || !snapshot.showPicture || snapshot.pictureGeometryMode == null || snapshot.controlPanelExpanded) {
            endDesktopInput()
        }
        lastInputAllowed = inputAllowed
        if (!snapshot.showPicture && prewarmId == null) {
            finish()
            return
        }
        if (snapshot.showPicture) {
            renderControlPanel(snapshot)
        } else {
            applyOrientationLock(snapshot.orientationLockEnabled)
        }
        ViewCompat.requestApplyInsets(stage)
        layoutPicture()

        val showDebugOverlay = snapshot.showPicture && snapshot.showDebugOverlay
        debugOverlay.visibility = if (showDebugOverlay) View.VISIBLE else View.GONE
        if (showDebugOverlay) {
            endCoveredContacts()
            startDebugOverlayUpdates()
            updateDebugOverlay(snapshot)
        } else {
            stopDebugOverlayUpdates()
        }
    }

    /**
     * Applies orientation lock to the activity based on the user preference.
     * When enabled, locks the screen to the selected orientation (landscape or portrait).
     * When disabled, allows the screen to rotate freely following device sensor.
     */
    private fun applyOrientationLock(orientationLockEnabled: Boolean) {
        if (orientationLockEnabled) {
            requestedOrientation = if (lockedDirectionIsLandscape) {
                ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
            } else {
                ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT
            }
        } else {
            requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
        }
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
        endPictureInput()
        view.setPadding(padding.left, padding.top, padding.right, padding.bottom)
        view.post { layoutPicture() }
    }

    /**
     * Builds the appropriate contents inside the existing panel root.
     * @param isLandscape Whether to use the two-column arrangement.
     */
    private fun buildControlPanel(isLandscape: Boolean) {
        fun dp(value: Int): Int = MiraxUi.dp(this, value)

        val scrim = View(this).apply {
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
            )
            setBackgroundColor(MiraxUi.scrimColor(this@PictureActivity))
            isClickable = true
            setOnClickListener {
                applySession(SessionHost.collapseControlPanel(this@PictureActivity))
            }
        }

        controlPanelCardScrollView = ScrollView(this).apply {
            isFillViewport = true
            overScrollMode = View.OVER_SCROLL_IF_CONTENT_SCROLLS
            if (!isLandscape) {
                background = MiraxUi.rounded(this@PictureActivity, R.color.mirax_surface, 16, R.color.mirax_stroke, 1)
            }
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.CENTER,
            ).apply {
                val margin = dp(16)
                leftMargin = margin
                rightMargin = margin
                topMargin = margin
                bottomMargin = margin
            }
        }

        controlPanelCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), if (isLandscape) 0 else dp(18), dp(20), dp(20))
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
            )
        }

        val topRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = dp(14) }
        }

        val titleContainer = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        val dotView = View(this).apply {
            layoutParams = LinearLayout.LayoutParams(dp(8), dp(8)).apply {
                rightMargin = dp(8)
            }
            background = MiraxUi.rounded(this@PictureActivity, R.color.mirax_accent, 4)
        }
        val titleText = TextView(this).apply {
            text = getString(R.string.control_panel_casting_status)
            textSize = 17f
            typeface = MiraxUi.weight(700)
            setTextColor(getColor(R.color.mirax_on_surface))
        }
        titleContainer.addView(dotView)
        titleContainer.addView(titleText)
        topRow.addView(titleContainer)

        val closeButton = MaterialButton(this, null, com.google.android.material.R.attr.borderlessButtonStyle).apply {
            text = "✕"
            contentDescription = getString(R.string.control_panel_close)
            textSize = 15f
            minWidth = dp(48)
            minHeight = dp(48)
            setPadding(0, 0, 0, 0)
            setTextColor(getColor(R.color.mirax_muted))
            layoutParams = LinearLayout.LayoutParams(dp(48), dp(48))
            setOnClickListener {
                applySession(SessionHost.collapseControlPanel(this@PictureActivity))
            }
        }
        topRow.addView(closeButton)
        if (!isLandscape) {
            controlPanelCard.addView(topRow)
        }

        // Columns layout: Summary (left) + Controls (right) in landscape
        val columnsLayout = LinearLayout(this).apply {
            orientation = if (isLandscape) LinearLayout.HORIZONTAL else LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            )
        }

        // Left: Summary column
        val summaryColumn = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            if (isLandscape) {
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                    rightMargin = dp(16)
                }
            } else {
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ).apply { bottomMargin = dp(14) }
            }
        }

        val statsBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = MiraxUi.rounded(this@PictureActivity, R.color.mirax_chip, 14)
            setPadding(dp(14), dp(14), dp(14), dp(14))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            )
        }
        statsBox.addView(frameLabel(getString(R.string.control_panel_source_device)))
        controlPanelSourceName = valueText()
        statsBox.addView(controlPanelSourceName)

        statsBox.addView(frameLabel(getString(R.string.display_card_resolution_label), topPadDp = 12))
        controlPanelResolutionValue = valueText()
        statsBox.addView(controlPanelResolutionValue)

        statsBox.addView(frameLabel(getString(R.string.control_panel_refresh_rate), topPadDp = 12))
        controlPanelRefreshValue = valueText()
        statsBox.addView(controlPanelRefreshValue)

        summaryColumn.addView(statsBox)
        columnsLayout.addView(summaryColumn)

        val midDivider = View(this).apply {
            setBackgroundColor(getColor(R.color.mirax_stroke))
            if (isLandscape) {
                layoutParams = LinearLayout.LayoutParams(dp(1), LinearLayout.LayoutParams.MATCH_PARENT).apply {
                    rightMargin = dp(16)
                }
            } else {
                layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(1)).apply {
                    bottomMargin = dp(14)
                }
            }
        }
        columnsLayout.addView(midDivider)

        val controlsColumn = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            if (isLandscape) {
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1.35f)
            } else {
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                )
            }
        }

        val scaleHeader = TextView(this).apply {
            text = getString(R.string.control_panel_scale_title)
            textSize = 12f
            typeface = MiraxUi.weight(600)
            setTextColor(getColor(R.color.mirax_muted))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = dp(8) }
        }
        controlsColumn.addView(scaleHeader)

        val scaleGrid = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = dp(10) }
        }
        val scaleList = listOf(
            getString(R.string.control_panel_scale_fit) to PictureScale.PROPORTIONAL,
            getString(R.string.control_panel_scale_crop) to PictureScale.CENTER_CROP,
            getString(R.string.control_panel_scale_stretch) to PictureScale.MATCH_EDGES,
            getString(R.string.control_panel_scale_original) to PictureScale.ACTUAL,
        )
        val scaleRows = scaleList.chunked(2)
        scaleButtons.clear()
        for ((rowIndex, rowPairs) in scaleRows.withIndex()) {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ).apply {
                    if (rowIndex > 0) topMargin = dp(6)
                }
            }
            for ((colIndex, pair) in rowPairs.withIndex()) {
                val (label, scale) = pair
                val btn = MaterialButton(this, null, com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
                    text = label
                    textSize = 13f
                    cornerRadius = dp(12)
                    minHeight = dp(40)
                    insetTop = 0
                    insetBottom = 0
                    layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                        if (colIndex < rowPairs.lastIndex) rightMargin = dp(6)
                    }
                    setOnClickListener {
                        applySession(SessionHost.setPictureScale(this@PictureActivity, scale))
                    }
                }
                scaleButtons[scale] = btn
                row.addView(btn)
            }
            scaleGrid.addView(row)
        }
        controlsColumn.addView(scaleGrid)

        controlsColumn.addView(View(this).apply {
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(1)).apply {
                topMargin = dp(6)
                bottomMargin = dp(6)
            }
            setBackgroundColor(getColor(R.color.mirax_stroke))
        })

        val orientationRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply {
                topMargin = dp(4)
                bottomMargin = dp(4)
            }
        }
        val orientationTextContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        val orientationTitle = TextView(this).apply {
            text = getString(R.string.control_panel_lock_orientation)
            textSize = 15f
            setTextColor(getColor(R.color.mirax_on_surface))
        }
        controlPanelOrientationSubtitle = TextView(this).apply {
            textSize = 11f
            setTextColor(getColor(R.color.mirax_muted))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(2) }
        }
        orientationTextContainer.addView(orientationTitle)
        orientationTextContainer.addView(controlPanelOrientationSubtitle)
        orientationRow.addView(orientationTextContainer)

        val orientationActions = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        controlPanelRotateButton = MaterialButton(this, null, com.google.android.material.R.attr.borderlessButtonStyle).apply {
            text = "↻"
            contentDescription = getString(R.string.control_panel_rotate)
            textSize = 18f
            minWidth = dp(48)
            minHeight = dp(48)
            setPadding(0, 0, 0, 0)
            setTextColor(getColor(R.color.mirax_accent))
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(dp(48), dp(48)).apply {
                rightMargin = dp(6)
            }
            setOnClickListener {
                lockedDirectionIsLandscape = !lockedDirectionIsLandscape
                applyOrientationLock(true)
                renderControlPanel(MiraxApp.instance.session.snapshot())
            }
        }
        orientationActions.addView(controlPanelRotateButton)

        controlPanelOrientationLockSwitch = MaterialSwitch(this).apply {
            contentDescription = getString(R.string.control_panel_lock_orientation)
            setOnCheckedChangeListener { _, isChecked ->
                if (isChecked) {
                    lockedDirectionIsLandscape = resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
                }
                applyOrientationLock(isChecked)
                val snapshot = SessionHost.toggleOrientationLock(this@PictureActivity, isChecked)
                applySession(snapshot)
            }
        }
        orientationActions.addView(controlPanelOrientationLockSwitch)
        orientationRow.addView(orientationActions)
        val primarySettings = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        primarySettings.addView(orientationRow)
        primarySettings.addView(MaterialButton(this, null, com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
            text = getString(R.string.control_panel_other_settings)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            )
            setOnClickListener { showSettingsPage(true) }
        })
        val settingsPage = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        settingsPage.addView(MaterialButton(this, null, com.google.android.material.R.attr.borderlessButtonStyle).apply {
            text = "← ${getString(R.string.nav_back)}"
            contentDescription = getString(R.string.nav_back)
            minHeight = dp(48)
            setOnClickListener { showSettingsPage(false) }
        })
        settingsPage.addView(frameLabel(getString(R.string.control_panel_other_settings)))

        settingsPage.addView(createSwitchRow(getString(R.string.control_panel_debug_overlay)) { switch ->
            controlPanelDebugOverlaySwitch = switch
            switch.setOnCheckedChangeListener { _, isChecked ->
                val session = MiraxApp.instance.session
                session.handle(SessionAction.SetShowDebugOverlay(isChecked))
                val snapshot = SessionHost.commit(this@PictureActivity)
                applySession(snapshot)
            }
        })

        settingsPage.addView(createSwitchRow(getString(R.string.control_panel_touch_input)) { switch ->
            controlPanelTouchEnabledSwitch = switch
            switch.setOnCheckedChangeListener { _, isChecked ->
                val session = MiraxApp.instance.session
                session.handle(SessionAction.SetTouchEnabled(isChecked))
                val snapshot = SessionHost.commit(this@PictureActivity)
                applySession(snapshot)
            }
        })

        settingsPage.addView(createSwitchRow(getString(R.string.control_panel_avoid_cutout)) { switch ->
            controlPanelCameraCutoutSwitch = switch
            switch.setOnCheckedChangeListener { _, isChecked ->
                val session = MiraxApp.instance.session
                session.handle(SessionAction.SetCameraCutoutAffectsLayout(isChecked))
                val snapshot = SessionHost.commit(this@PictureActivity)
                applySession(snapshot)
            }
        })

        controlsColumn.addView(primarySettings)
        if (!isLandscape) {
            columnsLayout.addView(controlsColumn)
        }
        val pages = FrameLayout(this).apply {
            layoutParams = if (isLandscape) {
                LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1.35f)
            } else {
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                )
            }
        }
        controlPanelPrimaryPage = if (isLandscape) controlsColumn else columnsLayout
        pages.addView(
            controlPanelPrimaryPage,
            FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT),
        )
        pages.addView(
            settingsPage,
            FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT),
        )
        if (isLandscape) {
            columnsLayout.addView(pages)
            controlPanelCard.addView(columnsLayout)
        } else {
            controlPanelCard.addView(pages)
        }
        controlPanelSettingsPage = settingsPage
        showSettingsPage(showingSettingsPage)

        controlPanelEndButton = MiraxUi.stopActionButton(this, getString(R.string.end_connection_confirm_action)) {
            applySession(SessionHost.requestEndConnection(this@PictureActivity))
        }
        if (!isLandscape) {
            controlPanelCard.addView(View(this).apply {
                layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(1)).apply {
                    topMargin = dp(14)
                    bottomMargin = dp(14)
                }
                setBackgroundColor(getColor(R.color.mirax_stroke))
            })

            val bottomRow = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.END
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                )
            }
            bottomRow.addView(controlPanelEndButton)
            controlPanelCard.addView(bottomRow)
        }

        controlPanelCardScrollView.addView(controlPanelCard)
        controlPanelRoot.addView(scrim)
        controlPanelCardFrame = if (isLandscape) {
            // Use the landscape width for actions; only the settings need to scroll.
            val cardContainer = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = controlPanelCardScrollView.layoutParams
                background = MiraxUi.rounded(this@PictureActivity, R.color.mirax_surface, 16, R.color.mirax_stroke, 1)
                clipToOutline = true
            }
            controlPanelEndButton.layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, dp(56),
            ).apply { marginEnd = dp(12) }
            topRow.addView(controlPanelEndButton, 1)
            topRow.setPadding(dp(20), dp(18), dp(20), 0)
            cardContainer.addView(topRow)
            controlPanelCardScrollView.layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f,
            )
            cardContainer.addView(controlPanelCardScrollView)
            cardContainer
        } else {
            controlPanelCardScrollView
        }
        controlPanelRoot.addView(controlPanelCardFrame)
        controlPanelIsLandscape = isLandscape
    }

    /** Updates existing card constraints only when the padded viewport changes their effective size. */
    private fun resizeControlPanel() {
        val isLandscape = controlPanelIsLandscape ?: return
        val metrics = resources.displayMetrics
        val width = stage.width.takeIf { it > 0 } ?: metrics.widthPixels
        val height = stage.height.takeIf { it > 0 } ?: metrics.heightPixels
        val panelWidth = width - stage.paddingLeft - stage.paddingRight
        val panelHeight = height - stage.paddingTop - stage.paddingBottom
        val cardWidth = if (isLandscape) {
            minOf(MiraxUi.dp(this, 640), panelWidth * 4 / 5)
        } else {
            minOf(MiraxUi.dp(this, 360), panelWidth - MiraxUi.dp(this, 32))
        }.coerceAtLeast(1)
        val cardHeight = if (isLandscape) {
            minOf(MiraxUi.dp(this, 400), panelHeight * 3 / 4).coerceAtLeast(1)
        } else {
            FrameLayout.LayoutParams.WRAP_CONTENT
        }
        val params = controlPanelCardFrame.layoutParams
        if (params.width != cardWidth || params.height != cardHeight) {
            params.width = cardWidth
            params.height = cardHeight
            controlPanelCardFrame.layoutParams = params
        }
    }

    /**
     * Create a labeled switch row in the control panel.
     *
     * @param label visible switch label
     * @param onInit configures the switch before the row is returned
     * @return the switch and label container
     */
    private fun createSwitchRow(label: String, onInit: (MaterialSwitch) -> Unit): LinearLayout {
        fun dp(v: Int): Int = MiraxUi.dp(this, v)
        return LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply {
                topMargin = dp(4)
                bottomMargin = dp(4)
            }
            addView(TextView(this@PictureActivity).apply {
                text = label
                textSize = 15f
                setTextColor(getColor(R.color.mirax_on_surface))
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            })
            val switch = MaterialSwitch(this@PictureActivity)
            switch.contentDescription = label
            onInit(switch)
            addView(switch)
        }
    }

    private fun frameLabel(text: String, topPadDp: Int = 0): TextView {
        val topPad = MiraxUi.dp(this, topPadDp)
        return TextView(this).apply {
            this.text = text
            textSize = 13f
            typeface = MiraxUi.weight(700)
            letterSpacing = 0.04f
            setTextColor(getColor(R.color.mirax_muted))
            setPadding(0, topPad, 0, 0)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = MiraxUi.dp(this@PictureActivity, 6) }
        }
    }

    private fun valueText(): TextView {
        return TextView(this).apply {
            textSize = 17f
            typeface = MiraxUi.weight(650)
            setTextColor(getColor(R.color.mirax_on_surface))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            )
        }
    }

    fun showEndConnectionConfirm(onConfirmed: () -> Unit) {
        if (isFinishing) {
            return
        }
        if (endConnectionDialog?.isShowing == true) {
            return
        }
        endPictureInput()
        endConnectionDialog = MaterialAlertDialogBuilder(this)
            .setMessage(R.string.end_connection_confirm_message)
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton(R.string.end_connection_confirm_action) { _, _ ->
                onConfirmed()
            }
            .create()
        endConnectionDialog?.show()
    }

    /** Render control visibility and switch values from [snapshot]. */
    private fun renderControlPanel(snapshot: SessionSnapshot) {
        applyOrientationLock(snapshot.orientationLockEnabled)
        if (!snapshot.controlPanelExpanded) {
            if (controlPanelRoot.childCount > 0) {
                showSettingsPage(false)
            }
            controlPanelRoot.visibility = View.GONE
            return
        }
        if (controlPanelRoot.visibility != View.VISIBLE) {
            endPictureContacts()
        }
        val isLandscape = resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
        if (controlPanelIsLandscape != isLandscape) {
            controlPanelRoot.removeAllViews()
            buildControlPanel(isLandscape)
            resizeControlPanel()
        }
        val sourceName = snapshot.sourceDeviceName ?: getString(R.string.control_panel_unknown_source)
        controlPanelSourceName.text = sourceName
        controlPanelResolutionValue.text = snapshot.handleResolutionText
        val refresh = snapshot.handleRefreshRateHz
        controlPanelRefreshValue.text = if (refresh != null) {
            getString(R.string.handle_refresh_value, refresh)
        } else {
            ""
        }
        for ((scale, button) in scaleButtons) {
            val active = scale == snapshot.pictureScale
            val bg = if (active) R.color.mirax_accent else android.R.color.transparent
            val fg = if (active) R.color.mirax_on_accent else R.color.mirax_on_surface
            button.backgroundTintList = ColorStateList.valueOf(getColor(bg))
            button.setTextColor(getColor(fg))
        }
        if (::controlPanelOrientationSubtitle.isInitialized) {
            val isLandscape = if (snapshot.orientationLockEnabled) {
                lockedDirectionIsLandscape
            } else {
                resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
            }
            val direction = if (isLandscape) {
                getString(R.string.control_panel_landscape)
            } else {
                getString(R.string.control_panel_portrait)
            }
            controlPanelOrientationSubtitle.text = getString(
                if (snapshot.orientationLockEnabled) R.string.control_panel_orientation_locked
                else R.string.control_panel_orientation_following,
                direction,
            )
        }
        if (::controlPanelRotateButton.isInitialized) {
            controlPanelRotateButton.visibility =
                if (snapshot.orientationLockEnabled) View.VISIBLE else View.GONE
        }
        if (::controlPanelOrientationLockSwitch.isInitialized && controlPanelOrientationLockSwitch.isChecked != snapshot.orientationLockEnabled) {
            controlPanelOrientationLockSwitch.isChecked = snapshot.orientationLockEnabled
        }
        if (::controlPanelDebugOverlaySwitch.isInitialized && controlPanelDebugOverlaySwitch.isChecked != snapshot.showDebugOverlay) {
            controlPanelDebugOverlaySwitch.isChecked = snapshot.showDebugOverlay
        }
        if (::controlPanelTouchEnabledSwitch.isInitialized && controlPanelTouchEnabledSwitch.isChecked != snapshot.touchEnabled) {
            controlPanelTouchEnabledSwitch.isChecked = snapshot.touchEnabled
        }
        if (::controlPanelCameraCutoutSwitch.isInitialized && controlPanelCameraCutoutSwitch.isChecked != snapshot.cameraCutoutAffectsLayout) {
            controlPanelCameraCutoutSwitch.isChecked = snapshot.cameraCutoutAffectsLayout
        }
        controlPanelRoot.visibility = if (snapshot.controlPanelExpanded) View.VISIBLE else View.GONE
    }

    /** Switch the right-hand pane in landscape, or the whole body in portrait. */
    private fun showSettingsPage(show: Boolean) {
        controlPanelCardScrollView.scrollTo(0, 0)
        showingSettingsPage = show
        controlPanelPrimaryPage.visibility = if (show) View.INVISIBLE else View.VISIBLE
        controlPanelSettingsPage.visibility = if (show) View.VISIBLE else View.INVISIBLE
    }

    private fun layoutPicture() {
        resizeControlPanel()
        val snapshot = MiraxApp.instance.session.snapshot()
        val picture = snapshot.pictureGeometryMode
        val panelWidth = stage.width - stage.paddingLeft - stage.paddingRight
        val panelHeight = stage.height - stage.paddingTop - stage.paddingBottom
        if (picture == null || picture.width <= 0 || picture.height <= 0 || panelWidth <= 0 || panelHeight <= 0) {
            endPictureInput()
            lastPictureFrame = null
            pictureInputFrames.clear()
            updateCursorGeometry()
            return
        }
        val pictureW = picture.width
        val pictureH = picture.height
        val viewport = visiblePictureBounds
        viewport.set(
            stage.paddingLeft,
            stage.paddingTop,
            stage.paddingLeft + panelWidth,
            stage.paddingTop + panelHeight,
        )
        val rect = PicturePlacement.place(
            pictureWidth = pictureW,
            pictureHeight = pictureH,
            panelWidth = panelWidth,
            panelHeight = panelHeight,
            scale = snapshot.pictureScale,
        )
        val targetW = maxOf(1, rect.width)
        val targetH = maxOf(1, rect.height)
        val frame = PictureTouchMap.AppliedFrame(
            mode = picture,
            left = rect.left,
            top = rect.top,
            width = targetW,
            height = targetH,
        )
        if (lastPictureFrame != null && (lastPictureFrame != frame || lastPictureViewport != viewport)) {
            endPictureInput()
        }
        lastPictureFrame = frame
        lastPictureViewport.set(viewport)
        val newLayout = pictureInputFrames.publish(frame)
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
                Gravity.TOP or Gravity.LEFT,
            )
            params.leftMargin = rect.left
            params.topMargin = rect.top
            surfaceView.layoutParams = params
        } else if (newLayout) {
            // Same-size placement changes still need a real layout callback before input resumes.
            surfaceView.requestLayout()
            // Same-size refresh-only needs immediate commit, view size unchanged so safe.
            pictureInputFrames.layoutApplied(targetW, targetH)
        }
        val fixedW = if (bufferW > 0) bufferW else pictureW
        val fixedH = if (bufferH > 0) bufferH else pictureH
        if (fixedW != currentFixedW || fixedH != currentFixedH) {
            currentFixedW = fixedW
            currentFixedH = fixedH
            surfaceView.holder.setFixedSize(fixedW, fixedH)
        }
        updateCursorGeometry()
    }

    /** Release every input device before a picture lifecycle or geometry change. */
    private fun endPictureInput() {
        endPictureContacts()
        endDesktopInput()
    }

    /** Release locally owned pointers without interrupting keyboard and mouse. */
    private fun endPictureContacts() {
        if (pictureContacts.hasContacts() || pictureContacts.hasPenHover()) {
            UibcTouchChannel.liftAll(pictureInputGeneration)
        }
        pictureContacts.endAll()
    }

    /**
     * A completed Android gesture may restart after a phone-only input transition.
     *
     * @param event final Android event for the gesture or one lifted pointer
     */
    private fun finishPictureGesture(event: MotionEvent) {
        if (event.actionMasked == MotionEvent.ACTION_CANCEL) {
            pictureContacts.cancelAll()
        } else if (event.actionMasked == MotionEvent.ACTION_UP) {
            pictureContacts.finishGesture()
        } else if (event.actionMasked == MotionEvent.ACTION_POINTER_UP) {
            val pointerId = event.getPointerId(event.actionIndex)
            pictureContacts.touchUp(pointerId)
            pictureContacts.penUp(pointerId)
        }
    }

    /** @return the transport generation used to admit and forward this motion sample. */
    private fun observePictureInputGeneration(): Long {
        val generation = UibcTouchChannel.inputGeneration()
        pictureContacts.observeInputGeneration(generation)
        pictureInputGeneration = generation
        return generation
    }

    /**
     * Only an available HIDC socket can own new Android picture contacts.
     *
     * @param snapshot current session preferences and negotiated picture mode
     * @return true when new input can reach the current UIBC channel
     */
    private fun canForwardPictureInput(snapshot: SessionSnapshot): Boolean =
        snapshot.touchEnabled && snapshot.showPicture && snapshot.pictureGeometryMode != null &&
            UibcTouchChannel.canForwardInput()

    /** @return the current input generation only for a focused, applied picture and a negotiated device. */
    private fun admitDesktopInput(hidType: Int): Long? {
        val snapshot = MiraxApp.instance.session.snapshot()
        if (!projectionResumed || !hasWindowFocus() || !ownsPictureWindow() || !hasDecoderSurface ||
            !surfaceView.isShown || controlPanelRoot.visibility == View.VISIBLE || snapshot.controlPanelExpanded ||
            !snapshot.showPicture || !snapshot.touchEnabled || pictureInputFrames.admit(snapshot.pictureGeometryMode) == null
        ) {
            endDesktopInput()
            return null
        }
        val generation = UibcTouchChannel.inputGeneration()
        if (desktopInputGeneration != generation) {
            pictureMouse.reset()
            desktopInputGeneration = generation
        }
        return generation.takeIf { UibcTouchChannel.canForwardInput(hidType) }
    }

    /** Clear relative state and release desktop input owned by this projection window. */
    private fun endDesktopInput(mouseOnly: Boolean = false) {
        pictureMouse.reset()
        if (current() === this) desktopInputGeneration?.let { UibcTouchChannel.releaseDesktopInput(it, mouseOnly) }
        if (!mouseOnly) desktopInputGeneration = null
    }

    /** @return movable phone control bounds in picture-view coordinates, if visible. */
    private fun debugControlBounds(): RectF? {
        if (!::debugOverlay.isInitialized || !debugOverlay.isShown || debugOverlay.width <= 0) {
            return null
        }
        val left = debugOverlay.x - surfaceView.x
        val top = debugOverlay.y - surfaceView.y
        return RectF(left, top, left + debugOverlay.width, top + debugOverlay.height)
    }

    /** Only contacts underneath the moved phone control lose Windows ownership. */
    private fun endCoveredContacts() {
        val bounds = debugControlBounds() ?: return
        if (pictureMouse.isCovered(bounds::contains)) endDesktopInput(mouseOnly = true)
        val ended = pictureContacts.endCovered { x, y -> bounds.contains(x, y) }
        if (ended.touchSlots.isNotEmpty() || ended.pen) {
            UibcTouchChannel.releaseCovered(ended.touchSlots, ended.pen, pictureInputGeneration)
        }
    }

    /**
     * A contact outside the visible viewport or under a phone control is not on the picture.
     *
     * @param x local X in picture-view coordinates
     * @param y local Y in picture-view coordinates
     * @return true only for an uncovered, visible picture sample
     */
    private fun isInsideVisiblePicture(x: Float, y: Float): Boolean {
        if (controlPanelRoot.visibility == View.VISIBLE || !surfaceView.getLocalVisibleRect(visiblePictureBounds)) {
            return false
        }
        if (x < visiblePictureBounds.left || x >= visiblePictureBounds.right ||
            y < visiblePictureBounds.top || y >= visiblePictureBounds.bottom
        ) {
            return false
        }
        return debugControlBounds()?.contains(x, y) != true
    }

    /**
     * Composes a PNG or the copy-only masked fallback on the picture-clipped layer.
     * @param shape Same-epoch image and position, or null to hide the cursor.
     */
    private fun applyCursorBitmap(shape: CursorShape<Bitmap>?) {
        cursorShape = shape
        if (shape == null) {
            cursorView.setImageDrawable(null)
            cursorView.translationX = 0f
            cursorView.translationY = 0f
        } else {
            cursorPictureX = shape.position.x
            cursorPictureY = shape.position.y
            if (shape.imageType == MicrosoftCursorPackets.IMAGE_MASKED_COLOR_PNG && maskedFallbackEpoch != shape.epoch) {
                maskedFallbackEpoch = shape.epoch
                Log.w("PictureActivity", "Masked cursor: copy pixels only; SurfaceView XOR unavailable")
            }
            cursorView.setImageBitmap(shape.image)
        }
        updateCursorGeometry()
    }

    /** Rebuilds the transform and clip only when the applied geometry or shape changes. */
    private fun updateCursorGeometry() {
        val shape = cursorShape
        val frame = pictureInputFrames.admit(lastPictureFrame?.mode)
        if (shape == null || frame == null) {
            cursorX = null
            cursorY = null
            cursorView.visibility = View.INVISIBLE
            return
        }
        val x = PicturePlacement.CursorAxis(
            surfaceView.left, stage.paddingLeft, frame.width, frame.mode.width, shape.image.width, shape.hotspotX,
        )
        val y = PicturePlacement.CursorAxis(
            surfaceView.top, stage.paddingTop, frame.height, frame.mode.height, shape.image.height, shape.hotspotY,
        )
        if (cursorX?.axis != x || cursorY?.axis != y) {
            val horizontal = PicturePlacement.CursorAxis.Transform(x)
            val vertical = PicturePlacement.CursorAxis.Transform(y)
            cursorX = horizontal
            cursorY = vertical
            cursorLayer.clipBounds = Rect(
                horizontal.origin, vertical.origin, horizontal.origin + frame.width, vertical.origin + frame.height,
            )
            val params = cursorView.layoutParams
            if (params.width != horizontal.size || params.height != vertical.size) {
                params.width = horizontal.size
                params.height = vertical.size
                cursorView.layoutParams = params
            }
        }
        translateCursor()
        cursorView.visibility = View.VISIBLE
    }

    /** Applies motion without touching layout, clipping, or the current image. */
    private fun translateCursor() {
        val x = cursorX ?: return
        val y = cursorY ?: return
        cursorView.translationX = x.translation(cursorPictureX)
        cursorView.translationY = y.translation(cursorPictureY)
    }

    /** Forward mouse events separately so clicks never allocate finger or pen slots. */
    private fun forwardPictureMouse(event: MotionEvent): Boolean {
        val generation = admitDesktopInput(UibcPackets.HID_MOUSE) ?: return false
        val action = event.actionMasked
        val x = event.x
        val y = event.y
        if (action == MotionEvent.ACTION_HOVER_EXIT || action == MotionEvent.ACTION_CANCEL ||
            !x.isFinite() || !y.isFinite() || !isInsideVisiblePicture(x, y)
        ) {
            endDesktopInput(mouseOnly = true)
            return true
        }
        val held = when (action) {
            MotionEvent.ACTION_UP -> 0
            MotionEvent.ACTION_BUTTON_RELEASE -> event.buttonState and event.actionButton.inv()
            else -> event.buttonState
        } and UibcPackets.MOUSE_BUTTON_MASK
        val pressed = when (action) {
            MotionEvent.ACTION_DOWN -> held
            MotionEvent.ACTION_BUTTON_PRESS -> held and event.actionButton
            MotionEvent.ACTION_UP, MotionEvent.ACTION_BUTTON_RELEASE, MotionEvent.ACTION_MOVE,
            MotionEvent.ACTION_HOVER_ENTER, MotionEvent.ACTION_HOVER_MOVE, MotionEvent.ACTION_SCROLL,
            -> 0
            else -> return false
        }
        val wheel = if (action == MotionEvent.ACTION_SCROLL) event.getAxisValue(MotionEvent.AXIS_VSCROLL) else 0f
        val pan = if (action == MotionEvent.ACTION_SCROLL) event.getAxisValue(MotionEvent.AXIS_HSCROLL) else 0f
        return UibcTouchChannel.submitMouse(
            pictureMouse.sample(x, y, held, pressed, if (wheel.isFinite()) wheel else 0f, if (pan.isFinite()) pan else 0f),
            generation,
        )
    }

    private fun isMouseEvent(event: MotionEvent): Boolean = event.pointerCount == 1 && isMouse(event, 0)

    private fun isMouse(event: MotionEvent, index: Int): Boolean = event.getToolType(index) == MotionEvent.TOOL_TYPE_MOUSE

    private fun forwardPictureHover(event: MotionEvent) {
        val inputGeneration = observePictureInputGeneration()
        val snapshot = MiraxApp.instance.session.snapshot()
        val frame = pictureInputFrames.admit(snapshot.pictureGeometryMode)
        val frameGeneration = pictureInputFrames.appliedGeneration()
        val inputAllowed = canForwardPictureInput(snapshot)
        if (!lastInputAllowed && inputAllowed) {
            endPictureContacts()
        }
        lastInputAllowed = inputAllowed
        if (!inputAllowed || frame == null || controlPanelRoot.visibility == View.VISIBLE) {
            endPictureContacts()
            return
        }
        val index = event.actionIndex
        if (!isStylus(event, index)) {
            return
        }
        val isEraser = event.getToolType(index) == MotionEvent.TOOL_TYPE_ERASER
        val barrel = (event.buttonState and MotionEvent.BUTTON_STYLUS_PRIMARY) != 0 ||
            (event.buttonState and MotionEvent.BUTTON_SECONDARY) != 0
        Log.v("PictureHover", "hover: action=${event.actionMasked} barrel=$barrel eraser=$isEraser")
        when (event.actionMasked) {
            MotionEvent.ACTION_HOVER_ENTER, MotionEvent.ACTION_HOVER_MOVE -> {
                val pixel = pictureInputFrames.pixelFor(frameGeneration, event.getX(index), event.getY(index)) ?: return
                val x = pixel.first
                val y = pixel.second
                if (!pictureContacts.penHover(
                        isInsideVisiblePicture(event.getX(index), event.getY(index)),
                        event.getX(index), event.getY(index),
                        entering = event.actionMasked == MotionEvent.ACTION_HOVER_ENTER,
                    )) {
                    releaseOutsideContacts(inputGeneration)
                    return
                }
                UibcTouchChannel.submitPen(
                    UibcPenContact(
                        x = x,
                        y = y,
                        tip = false,
                        inRange = true,
                        barrel = barrel,
                        eraser = isEraser,
                        pressure = 0,
                    ),
                    inputGeneration,
                )
            }
            MotionEvent.ACTION_HOVER_EXIT -> {
                val wasHovering = pictureContacts.penHoverExit()
                if (!wasHovering) {
                    return
                }
                val pixel = pictureInputFrames.pixelFor(frameGeneration, event.getX(index), event.getY(index)) ?: return
                val x = pixel.first
                val y = pixel.second
                UibcTouchChannel.submitPen(
                    UibcPenContact(
                        x = x,
                        y = y,
                        tip = false,
                        inRange = false,
                        barrel = false,
                        eraser = false,
                        pressure = 0,
                    ),
                    inputGeneration,
                )
            }
        }
    }

    private fun forwardPictureTouch(event: MotionEvent) {
        val inputGeneration = observePictureInputGeneration()
        val snapshot = MiraxApp.instance.session.snapshot()
        val frame = pictureInputFrames.admit(snapshot.pictureGeometryMode)
        val frameGeneration = pictureInputFrames.appliedGeneration()
        val inputAllowed = canForwardPictureInput(snapshot)
        if (!lastInputAllowed && inputAllowed) {
            endPictureContacts()
        }
        lastInputAllowed = inputAllowed
        Log.d("MiraxTouch", "forwardPictureTouch: action=${event.actionMasked} inputAllowed=$inputAllowed mode=${snapshot.pictureGeometryMode}")
        if (!inputAllowed || frame == null || controlPanelRoot.visibility == View.VISIBLE) {
            endPictureContacts()
            finishPictureGesture(event)
            return
        }

        if (event.actionMasked == MotionEvent.ACTION_CANCEL) {
            endPictureContacts()
            pictureContacts.cancelAll()
            return
        }

        var hasStylus = false
        for (index in 0 until event.pointerCount) {
            if (isStylus(event, index)) {
                hasStylus = true
                val pointerId = event.getPointerId(index)
                val isTarget = event.actionIndex == index
                val insidePicture = isInsideVisiblePicture(event.getX(index), event.getY(index))
                val pixel = pictureInputFrames.pixelFor(frameGeneration, event.getX(index), event.getY(index))
                val x = pixel?.first
                val y = pixel?.second
                if (x != null && y != null) {
                    if (isTarget && (event.actionMasked == MotionEvent.ACTION_DOWN ||
                            event.actionMasked == MotionEvent.ACTION_POINTER_DOWN)) {
                        pictureContacts.penDown(pointerId, insidePicture)
                    }
                    if (pictureContacts.penMove(pointerId, insidePicture, event.getX(index), event.getY(index))) {
                        forwardStylusTouch(event, index, x, y, inputGeneration)
                    }
                }
                if (isTarget && (event.actionMasked == MotionEvent.ACTION_UP ||
                        event.actionMasked == MotionEvent.ACTION_POINTER_UP)) {
                    pictureContacts.penUp(pointerId)
                }
            }
        }
        if (hasStylus && event.pointerCount == 1) {
            releaseOutsideContacts(inputGeneration)
            finishPictureGesture(event)
            return
        }

        Log.v("PictureTouch", "touch: action=${event.actionMasked} count=${event.pointerCount}")
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_POINTER_DOWN -> {
                val index = event.actionIndex
                if (!isStylus(event, index) && !isMouse(event, index)) {
                    val downPixel = pictureInputFrames.pixelFor(frameGeneration, event.getX(index), event.getY(index))
                    if (downPixel != null) {
                        pictureContacts.touchDown(
                            event.getPointerId(index), isInsideVisiblePicture(event.getX(index), event.getY(index)),
                            UibcTouchChannel.touchSlotLimit(),
                        )
                    }
                }
                submitContacts(event, frameGeneration, inputGeneration, liftingPointerId = null)
            }
            MotionEvent.ACTION_MOVE -> submitContacts(event, frameGeneration, inputGeneration, liftingPointerId = null)
            MotionEvent.ACTION_UP, MotionEvent.ACTION_POINTER_UP -> {
                val pointerId = event.getPointerId(event.actionIndex)
                submitContacts(event, frameGeneration, inputGeneration, liftingPointerId = pointerId)
                pictureContacts.touchUp(pointerId)
                finishPictureGesture(event)
            }
        }
    }

    private fun forwardStylusTouch(
        event: MotionEvent,
        index: Int,
        x: Int,
        y: Int,
        inputGeneration: Long,
    ) {
        val tool = event.getToolType(index)
        val isEraser = tool == MotionEvent.TOOL_TYPE_ERASER
        val barrel = (event.buttonState and MotionEvent.BUTTON_STYLUS_PRIMARY) != 0 ||
            (event.buttonState and MotionEvent.BUTTON_SECONDARY) != 0

        if (event.actionMasked == MotionEvent.ACTION_CANCEL) {
            UibcTouchChannel.submitPen(
                UibcPenContact(
                    x = 0,
                    y = 0,
                    tip = false,
                    inRange = false,
                    barrel = false,
                    eraser = false,
                    pressure = 0,
                ),
                inputGeneration,
            )
            return
        }

        val isTarget = event.actionIndex == index
        val isUp = event.actionMasked == MotionEvent.ACTION_UP ||
            (event.actionMasked == MotionEvent.ACTION_POINTER_UP && isTarget)

        if (isUp) {
            UibcTouchChannel.submitPen(
                UibcPenContact(
                    x = x,
                    y = y,
                    tip = false,
                    inRange = true,
                    barrel = barrel,
                    eraser = isEraser,
                    pressure = 0,
                ),
                inputGeneration,
            )
        } else {
            // Down or Move
            val raw = event.getPressure(index)
            val pressure = (raw * UibcPackets.MAX_PEN_PRESSURE).toInt().coerceIn(1, UibcPackets.MAX_PEN_PRESSURE)
            UibcTouchChannel.submitPen(
                UibcPenContact(
                    x = x,
                    y = y,
                    tip = true,
                    inRange = true,
                    barrel = barrel,
                    eraser = isEraser,
                    pressure = pressure,
                ),
                inputGeneration,
            )
        }
    }

    private fun submitContacts(event: MotionEvent, frameGeneration: Long, inputGeneration: Long, liftingPointerId: Int?) {
        val contacts = ArrayList<UibcContact>()
        for (index in 0 until event.pointerCount) {
            if (isStylus(event, index) || isMouse(event, index)) {
                continue
            }
            val pointerId = event.getPointerId(index)
            val pixel = pictureInputFrames.pixelFor(frameGeneration, event.getX(index), event.getY(index)) ?: continue
            val x = pixel.first
            val y = pixel.second
            val insidePicture = isInsideVisiblePicture(event.getX(index), event.getY(index))
            val slot = pictureContacts.touchMove(pointerId, insidePicture, event.getX(index), event.getY(index))
                ?: continue
            contacts.add(
                UibcContact(
                    id = slot,
                    x = x,
                    y = y,
                    tip = pointerId != liftingPointerId,
                ),
            )
        }
        releaseOutsideContacts(inputGeneration)
        UibcTouchChannel.submit(contacts, inputGeneration)
    }

    /** Send terminal reports before the next active frame drops the ended slots. */
    private fun releaseOutsideContacts(inputGeneration: Long) {
        val ended = pictureContacts.takeOutsideReleases()
        if (ended.touchSlots.isNotEmpty() || ended.pen) {
            UibcTouchChannel.releaseCovered(ended.touchSlots, ended.pen, inputGeneration)
        }
    }

    private fun isStylus(event: MotionEvent, index: Int): Boolean {
        val tool = event.getToolType(index)
        return tool == MotionEvent.TOOL_TYPE_STYLUS || tool == MotionEvent.TOOL_TYPE_ERASER
    }

    private fun installImmersiveBackBridge() {
        ViewCompat.setOnApplyWindowInsetsListener(window.decorView) { _, insets ->
            val barsVisible = insets.isVisible(
                WindowInsetsCompat.Type.statusBars() or WindowInsetsCompat.Type.navigationBars(),
            )
            if (barsVisible) {
                window.decorView.post { hideSystemBars() }
            }
            insets
        }
    }

    private fun hideSystemBars() {
        window.attributes = window.attributes.apply {
            layoutInDisplayCutoutMode =
                WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
        }
        val controller = WindowInsetsControllerCompat(window, window.decorView)
        controller.systemBarsBehavior =
            WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        controller.hide(WindowInsetsCompat.Type.statusBars() or WindowInsetsCompat.Type.navigationBars())
        if (::stage.isInitialized) {
            ViewCompat.requestApplyInsets(stage)
        }
    }

    private fun updateDebugOverlay(snapshot: SessionSnapshot) {
        // Show or hide the overlay view based on the session setting.
        debugOverlay.visibility = if (snapshot.showDebugOverlay) View.VISIBLE else View.GONE
        if (snapshot.showDebugOverlay) {
            endCoveredContacts()
        }

        val decoder = SinkConnectionController.decoder
        val outW = if (bufferW > 0) bufferW else decoder.inputWidth
        val outH = if (bufferH > 0) bufferH else decoder.inputHeight
        val stats = decoder.getDebugStats(outputWidth = outW, outputHeight = outH)
        debugOverlay.updateDecoderStats(stats, SinkConnectionController.playbackDebugStats())

        val frameTree = listOf(
            DebugOverlayView.FrameNode("Decoder", outW, outH, listOf(
                DebugOverlayView.FrameNode("Input", decoder.inputWidth, decoder.inputHeight),
                DebugOverlayView.FrameNode("Surface", surfaceView.width, surfaceView.height),
                DebugOverlayView.FrameNode("Panel", stage.width, stage.height),
            )),
        )
        debugOverlay.updateFrameTree(frameTree)
        debugOverlay.updateLayout(stage.width, stage.height, snapshot.pictureScale.name)

        // Crop rect from admitted applied frame only; null clears stale.
        val frame = pictureInputFrames.admit(snapshot.pictureGeometryMode)
        if (frame != null) {
            debugOverlay.updateCrop(PicturePlacement.Rect(frame.left, frame.top, frame.width, frame.height))
        } else {
            debugOverlay.updateCrop(null)
        }
    }

    private fun updateDebugOverlayPeriodic() {
        val snapshot = MiraxApp.instance.session.snapshot()
        if (snapshot.showDebugOverlay && snapshot.showPicture) {
            updateDebugOverlay(snapshot)
            // Schedule next update
            debugOverlayHandler.postDelayed(debugOverlayRunnable, 500)
        }
    }

    private fun startDebugOverlayUpdates() {
        debugOverlayHandler.removeCallbacks(debugOverlayRunnable)
        debugOverlayHandler.post(debugOverlayRunnable)
    }

    private fun stopDebugOverlayUpdates() {
        debugOverlayHandler.removeCallbacks(debugOverlayRunnable)
    }

    companion object {
        internal const val EXTRA_PREWARM_ID = "me.trinitrix.mirax.extra.PICTURE_PREWARM_ID"

        @Volatile
        private var showing: WeakReference<PictureActivity>? = null

        fun current(): PictureActivity? = showing?.get()

        /**
         * Shows an owner-admitted thermal warning on the main thread.
         * @param context Application context so a minimized projection is also notified.
         * @param critical Whether the PLAY owner will end the connection.
         */
        internal fun notifyPlaybackThermal(context: Context, critical: Boolean) {
            val message = if (critical) R.string.picture_thermal_critical else R.string.picture_thermal_severe
            Toast.makeText(context, message, Toast.LENGTH_LONG).show()
        }

        fun finishIfShowing() {
            current()?.finish()
        }

        /** Re-apply placement after the session picture scale changes. */
        fun relayoutIfShowing() {
            val activity = current() ?: return
            activity.runOnUiThread {
                if (activity.canUsePictureWindow()) activity.layoutPicture()
            }
        }

        /** Refresh the panel after an asynchronous source-name lookup. */
        fun refreshIfShowing() {
            val activity = current() ?: return
            activity.runOnUiThread {
                activity.applySession(MiraxApp.instance.session.snapshot())
            }
        }
    }
}
