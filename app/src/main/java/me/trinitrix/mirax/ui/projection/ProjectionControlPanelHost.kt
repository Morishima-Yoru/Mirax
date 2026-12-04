package me.trinitrix.mirax.ui.projection

import android.app.Activity
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.Rect
import android.media.AudioManager
import android.util.Log
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import com.google.android.material.button.MaterialButton
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.materialswitch.MaterialSwitch
import me.trinitrix.mirax.MiraxApp
import me.trinitrix.mirax.MiraxUi
import me.trinitrix.mirax.ProjectionControlButton
import me.trinitrix.mirax.ProjectionControlsLayer
import me.trinitrix.mirax.R
import me.trinitrix.mirax.SessionHost
import me.trinitrix.mirax.gesture.PictureGestureProtection
import me.trinitrix.mirax.host.SessionPlatformBinding
import me.trinitrix.mirax.session.ControlPanelEntry
import me.trinitrix.mirax.session.PictureScale
import me.trinitrix.mirax.session.SessionAction
import me.trinitrix.mirax.session.SessionSnapshot

/** Owns the phone controls, protection waiting cover and confirmation route. */
internal class ProjectionControlPanelHost(
    private val activity: Activity,
    private val viewport: ProjectionViewportController,
    private val inputRouter: ProjectionInputRouter,
    private val protection: () -> PictureGestureProtection?,
    private val isCurrentHost: () -> Boolean,
    private val applySession: (SessionSnapshot) -> Unit,
    private val syncProtectionHost: () -> Unit,
) {
    lateinit var controlButton: ProjectionControlButton
        private set
    val controlButtonOrNull: ProjectionControlButton?
        get() = if (::controlButton.isInitialized) controlButton else null
    lateinit var phoneControls: ProjectionControlsLayer
        private set
    var endConnectionDialog: AlertDialog? = null
        private set
    lateinit var controlPanelRoot: FrameLayout
        private set
    val isPanelVisible: Boolean?
        get() = if (::controlPanelRoot.isInitialized) controlPanelRoot.visibility == View.VISIBLE else null
    lateinit var controlPanelEndButton: MaterialButton
        private set
    var isPanelOpenPending: Boolean = false
        private set
    var isConfirmDialogPending: Boolean = false
        private set
    var isProtectionWaiting = false
        private set

    private lateinit var protectionWaitingCover: FrameLayout
    private lateinit var controlPanelScrim: View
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
    private lateinit var controlPanelPreventGestureExitSwitch: MaterialSwitch
    private val scaleButtons = mutableMapOf<PictureScale, MaterialButton>()

    /** Mounts the waiting cover, fixed phone controls layer and full panel before setContentView. */
    fun attach() {
        val stage = viewport.stage
        // Ordinary in-Activity waiting cover: above video/cursor, below controls/panel/dialogs.
        // Decoder SurfaceView stays visible; no overlay window, no focus stealing.
        protectionWaitingCover = FrameLayout(activity).apply {
            visibility = View.GONE
            isClickable = true
            isFocusable = false
            setBackgroundColor(MiraxUi.scrimColor(activity))
            addView(TextView(activity).apply {
                text = activity.getString(R.string.protection_waiting_preparing)
                textSize = 15f
                typeface = MiraxUi.weight(700)
                setTextColor(activity.getColor(R.color.mirax_on_surface))
                gravity = Gravity.CENTER
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_YES
                layoutParams = FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.WRAP_CONTENT,
                    FrameLayout.LayoutParams.WRAP_CONTENT,
                    Gravity.CENTER,
                )
            })
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
            )
        }
        stage.addView(protectionWaitingCover)

        phoneControls = ProjectionControlsLayer(activity)
        stage.addView(phoneControls, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT,
            FrameLayout.LayoutParams.MATCH_PARENT,
        ))

        controlButton = ProjectionControlButton(activity).apply {
            layoutParams = FrameLayout.LayoutParams(
                MiraxUi.dp(activity, 48),
                MiraxUi.dp(activity, 56),
                Gravity.TOP or Gravity.START,
            ).apply {
                topMargin = MiraxUi.dp(activity, 72)
            }
            setOnClickListener {
                if (currentSnapshot().controlPanelEntry == ControlPanelEntry.FLOATING_BUTTON) {
                    openControlPanel()
                }
            }
            onPositionChanged = {
                inputRouter.endCoveredContacts()
                syncProtectionHost()
            }
        }
        controlButton.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> syncProtectionHost() }
        phoneControls.addView(controlButton)
        phoneControls.addOnLayoutChangeListener { _, left, top, right, bottom, oldLeft, oldTop, oldRight, oldBottom ->
            if (left != oldLeft || top != oldTop || right != oldRight || bottom != oldBottom) {
                controlButton.constrainToParent()
            }
        }

        buildControlPanel()
        mountPanel()
    }

    /** Restores the original stacking after the debug overlay joins the phone layer. */
    fun bringControlsToFront() {
        val stage = viewport.stage
        phoneControls.bringChildToFront(controlButton)
        stage.bringChildToFront(protectionWaitingCover)
        stage.bringChildToFront(phoneControls)
        stage.bringChildToFront(controlPanelRoot)
    }

    /** Rebuilds the orientation-dependent panel without replacing the handle or waiting cover. */
    fun rebuild() {
        val stage = viewport.stage
        stage.removeView(controlPanelRoot)
        buildControlPanel()
        if (::protectionWaitingCover.isInitialized) {
            stage.bringChildToFront(protectionWaitingCover)
        }
        if (::phoneControls.isInitialized) {
            stage.bringChildToFront(phoneControls)
        }
        mountPanel()
        stage.bringChildToFront(controlPanelRoot)
    }

    private fun mountPanel() {
        viewport.stage.addView(
            controlPanelRoot,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
            ),
        )
    }

    /** Drops both UI requests before the coordinator closes and calls their completions. */
    fun clearPendingRequests() {
        isPanelOpenPending = false
        isConfirmDialogPending = false
    }

    /** Unhooks position changes after protected contacts have been ended. */
    fun clearPositionCallback() {
        controlButton.onPositionChanged = null
    }

    /** Dismisses any confirmation dialog hosted by this Activity. */
    fun dismissDialog() {
        endConnectionDialog?.dismiss()
        endConnectionDialog = null
    }

    /** @return Whether the existing panel route accepted a single request. */
    fun openControlPanel(): Boolean {
        if (activity.isFinishing || activity.isDestroyed) return false
        val gestureProtection = protection() ?: return false
        val snapshot = currentSnapshot()
        if (!snapshot.showPicture || snapshot.controlPanelExpanded || isPanelOpenPending) return false
        inputRouter.endProtectedContacts()
        isPanelOpenPending = true
        updateProtectionWaiting(currentSnapshot())
        gestureProtection.releaseForControls { outcome ->
            isPanelOpenPending = false
            updateProtectionWaiting(currentSnapshot())
            if (outcome != PictureGestureProtection.ControlReleaseOutcome.RELEASED) {
                if (outcome == PictureGestureProtection.ControlReleaseOutcome.UNPROVEN) showProtectionCloseFailure()
                return@releaseForControls
            }
            if (activity.isFinishing || activity.isDestroyed) return@releaseForControls
            val current = currentSnapshot()
            if (current.showPicture && !current.controlPanelExpanded) {
                applySession(SessionHost.toggleControlPanel(activity))
            }
        }
        return true
    }

    /** System Back only leaves the settings subpage or collapses the panel. */
    fun onSystemBack() {
        if (showingSettingsPage) {
            showSettingsPage(false)
        } else {
            applySession(SessionHost.onSystemBack(activity))
        }
    }

    /** @return whether this key belongs to the foreground projection's panel shortcut */
    private fun isProjectionVolumeKey(keyCode: Int): Boolean =
        (keyCode == KeyEvent.KEYCODE_VOLUME_UP || keyCode == KeyEvent.KEYCODE_VOLUME_DOWN) &&
            currentSnapshot().let { it.showPicture && it.controlPanelEntry == ControlPanelEntry.VOLUME_KEYS }

    /**
     * Defer volume adjustment until release so a long press changes no volume.
     *
     * @param keyCode Android key code
     * @param event key event used by Android's long-press tracking
     * @return true for a projection volume key
     */
    fun onVolumeKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        if (!isProjectionVolumeKey(keyCode)) return false
        if (event.repeatCount == 0) event.startTracking()
        return true
    }

    /**
     * Use Android's tracked long press rather than a second gesture timer.
     *
     * @param keyCode Android key code
     * @return true when the panel shortcut consumes this press
     */
    fun onVolumeKeyLongPress(keyCode: Int): Boolean {
        if (!isProjectionVolumeKey(keyCode)) return false
        openControlPanel()
        return true
    }

    /**
     * Preserve one ordinary volume step for a short, uncanceled key press.
     *
     * @param keyCode Android key code
     * @param event release marked canceled by Android after a handled long press
     * @return true for a projection volume key
     */
    fun onVolumeKeyUp(keyCode: Int, event: KeyEvent): Boolean {
        if (!isProjectionVolumeKey(keyCode)) return false
        if (event.isTracking && !event.isCanceled) {
            val audio = activity.getSystemService(AudioManager::class.java)
            if (audio == null) {
                Log.w("PictureActivity", "Audio service unavailable for volume adjustment")
            } else {
                val direction = if (keyCode == KeyEvent.KEYCODE_VOLUME_UP) {
                    AudioManager.ADJUST_RAISE
                } else {
                    AudioManager.ADJUST_LOWER
                }
                try {
                    audio.adjustStreamVolume(AudioManager.STREAM_MUSIC, direction, AudioManager.FLAG_SHOW_UI)
                } catch (error: SecurityException) {
                    Log.w("PictureActivity", "System policy rejected volume adjustment", error)
                }
            }
        }
        return true
    }

    /** @return Source-backed reachability of the selected entry and its existing confirmation route. */
    fun isProtectionEntryReachable(): Boolean {
        if (activity.isFinishing || activity.isDestroyed) return false
        val entry = currentSnapshot().controlPanelEntry
        val confirmationBound = ::controlPanelRoot.isInitialized && controlPanelRoot.parent === viewport.stage &&
            ::controlPanelEndButton.isInitialized && controlPanelEndButton.isAttachedToWindow &&
            controlPanelEndButton.visibility == View.VISIBLE && canActivate(controlPanelEndButton)
        return isSelectedEntryOperable(
            entry = entry,
            volumeKeysSupported = entry == ControlPanelEntry.VOLUME_KEYS && inputRouter.hasVolumeKeyEntry(),
            handleUsable = entry == ControlPanelEntry.FLOATING_BUTTON && ::controlButton.isInitialized &&
                canActivate(controlButton) && isInsideUsableViewport(controlButton),
            confirmationBound = confirmationBound,
        )
    }

    private fun canActivate(view: View): Boolean = view.isEnabled && view.isClickable &&
        view.isFocusable && view.isImportantForAccessibility && view.hasOnClickListeners()

    private fun isInsideUsableViewport(view: View): Boolean {
        if (!view.isAttachedToWindow || !view.isShown || view.width <= 0 || view.height <= 0) return false
        val visible = Rect()
        val bounds = Rect()
        return view.getGlobalVisibleRect(visible) && viewport.stage.getGlobalVisibleRect(bounds) &&
            !visible.isEmpty && bounds.contains(visible)
    }

    /** Build the projection controls for the current screen orientation. */
    private fun buildControlPanel() {
        fun dp(value: Int): Int = MiraxUi.dp(activity, value)

        controlPanelRoot = FrameLayout(activity).apply {
            visibility = View.GONE
        }

        controlPanelScrim = View(activity).apply {
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
            )
            setBackgroundColor(MiraxUi.scrimColor(activity))
            isClickable = true
            setOnClickListener {
                applySession(SessionHost.collapseControlPanel(activity))
            }
        }

        val isLandscape = activity.resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
        val cardWidth = if (isLandscape) {
            minOf(dp(640), activity.resources.displayMetrics.widthPixels * 4 / 5)
        } else {
            minOf(dp(360), activity.resources.displayMetrics.widthPixels - dp(32))
        }
        val cardHeight = if (isLandscape) {
            minOf(dp(400), activity.resources.displayMetrics.heightPixels * 3 / 4)
        } else {
            FrameLayout.LayoutParams.WRAP_CONTENT
        }

        controlPanelCardScrollView = ScrollView(activity).apply {
            isFillViewport = true
            overScrollMode = View.OVER_SCROLL_IF_CONTENT_SCROLLS
            if (!isLandscape) {
                background = MiraxUi.rounded(activity, R.color.mirax_surface, 16, R.color.mirax_stroke, 1)
            }
            layoutParams = FrameLayout.LayoutParams(
                cardWidth,
                cardHeight,
                Gravity.CENTER,
            ).apply {
                val margin = dp(16)
                leftMargin = margin
                rightMargin = margin
                topMargin = margin
                bottomMargin = margin
            }
        }

        controlPanelCard = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), if (isLandscape) 0 else dp(18), dp(20), dp(20))
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
            )
        }

        val topRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = dp(14) }
        }

        val titleContainer = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        val dotView = View(activity).apply {
            layoutParams = LinearLayout.LayoutParams(dp(8), dp(8)).apply {
                rightMargin = dp(8)
            }
            background = MiraxUi.rounded(activity, R.color.mirax_accent, 4)
        }
        val titleText = TextView(activity).apply {
            text = activity.getString(R.string.control_panel_casting_status)
            textSize = 17f
            typeface = MiraxUi.weight(700)
            setTextColor(activity.getColor(R.color.mirax_on_surface))
        }
        titleContainer.addView(dotView)
        titleContainer.addView(titleText)
        topRow.addView(titleContainer)

        val closeButton = MaterialButton(activity, null, com.google.android.material.R.attr.borderlessButtonStyle).apply {
            text = "✕"
            contentDescription = activity.getString(R.string.control_panel_close)
            textSize = 15f
            minWidth = dp(48)
            minHeight = dp(48)
            setPadding(0, 0, 0, 0)
            setTextColor(activity.getColor(R.color.mirax_muted))
            layoutParams = LinearLayout.LayoutParams(dp(48), dp(48))
            setOnClickListener {
                applySession(SessionHost.collapseControlPanel(activity))
            }
        }
        topRow.addView(closeButton)
        if (!isLandscape) {
            controlPanelCard.addView(topRow)
        }

        // Columns layout: Summary (left) + Controls (right) in landscape
        val columnsLayout = LinearLayout(activity).apply {
            orientation = if (isLandscape) LinearLayout.HORIZONTAL else LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            )
        }

        // Left: Summary column
        val summaryColumn = LinearLayout(activity).apply {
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

        val statsBox = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            background = MiraxUi.rounded(activity, R.color.mirax_chip, 14)
            setPadding(dp(14), dp(14), dp(14), dp(14))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            )
        }
        statsBox.addView(frameLabel(activity.getString(R.string.control_panel_source_device)))
        controlPanelSourceName = valueText()
        statsBox.addView(controlPanelSourceName)

        statsBox.addView(frameLabel(activity.getString(R.string.display_card_resolution_label), topPadDp = 12))
        controlPanelResolutionValue = valueText()
        statsBox.addView(controlPanelResolutionValue)

        statsBox.addView(frameLabel(activity.getString(R.string.control_panel_refresh_rate), topPadDp = 12))
        controlPanelRefreshValue = valueText()
        statsBox.addView(controlPanelRefreshValue)

        summaryColumn.addView(statsBox)
        columnsLayout.addView(summaryColumn)

        val midDivider = View(activity).apply {
            setBackgroundColor(activity.getColor(R.color.mirax_stroke))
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

        val controlsColumn = LinearLayout(activity).apply {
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

        val scaleHeader = TextView(activity).apply {
            text = activity.getString(R.string.control_panel_scale_title)
            textSize = 12f
            typeface = MiraxUi.weight(600)
            setTextColor(activity.getColor(R.color.mirax_muted))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = dp(8) }
        }
        controlsColumn.addView(scaleHeader)

        val scaleGrid = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = dp(10) }
        }
        val scaleList = listOf(
            activity.getString(R.string.control_panel_scale_fit) to PictureScale.PROPORTIONAL,
            activity.getString(R.string.control_panel_scale_crop) to PictureScale.CENTER_CROP,
            activity.getString(R.string.control_panel_scale_stretch) to PictureScale.MATCH_EDGES,
            activity.getString(R.string.control_panel_scale_original) to PictureScale.ACTUAL,
        )
        val scaleRows = scaleList.chunked(2)
        scaleButtons.clear()
        for ((rowIndex, rowPairs) in scaleRows.withIndex()) {
            val row = LinearLayout(activity).apply {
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
                val btn = MaterialButton(activity, null, com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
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
                        applySession(SessionHost.setPictureScale(activity, scale))
                    }
                }
                scaleButtons[scale] = btn
                row.addView(btn)
            }
            scaleGrid.addView(row)
        }
        controlsColumn.addView(scaleGrid)

        controlsColumn.addView(View(activity).apply {
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(1)).apply {
                topMargin = dp(6)
                bottomMargin = dp(6)
            }
            setBackgroundColor(activity.getColor(R.color.mirax_stroke))
        })

        val orientationRow = LinearLayout(activity).apply {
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
        val orientationTextContainer = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        val orientationTitle = TextView(activity).apply {
            text = activity.getString(R.string.control_panel_lock_orientation)
            textSize = 15f
            setTextColor(activity.getColor(R.color.mirax_on_surface))
        }
        controlPanelOrientationSubtitle = TextView(activity).apply {
            textSize = 11f
            setTextColor(activity.getColor(R.color.mirax_muted))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(2) }
        }
        orientationTextContainer.addView(orientationTitle)
        orientationTextContainer.addView(controlPanelOrientationSubtitle)
        orientationRow.addView(orientationTextContainer)

        val orientationActions = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        controlPanelRotateButton = MaterialButton(activity, null, com.google.android.material.R.attr.borderlessButtonStyle).apply {
            text = "↻"
            contentDescription = activity.getString(R.string.control_panel_rotate)
            textSize = 18f
            minWidth = dp(48)
            minHeight = dp(48)
            setPadding(0, 0, 0, 0)
            setTextColor(activity.getColor(R.color.mirax_accent))
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(dp(48), dp(48)).apply {
                rightMargin = dp(6)
            }
            setOnClickListener {
                viewport.rotateLockedDirection()
                render(currentSnapshot())
            }
        }
        orientationActions.addView(controlPanelRotateButton)

        controlPanelOrientationLockSwitch = MaterialSwitch(activity).apply {
            contentDescription = activity.getString(R.string.control_panel_lock_orientation)
            setOnCheckedChangeListener { _, isChecked ->
                viewport.changeOrientationLock(isChecked)
                val snapshot = SessionHost.toggleOrientationLock(activity, isChecked)
                applySession(snapshot)
            }
        }
        orientationActions.addView(controlPanelOrientationLockSwitch)
        orientationRow.addView(orientationActions)
        val primarySettings = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
        }
        primarySettings.addView(orientationRow)
        primarySettings.addView(MaterialButton(activity, null, com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
            text = activity.getString(R.string.control_panel_other_settings)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            )
            setOnClickListener { showSettingsPage(true) }
        })
        val settingsPage = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
        }
        settingsPage.addView(MaterialButton(activity, null, com.google.android.material.R.attr.borderlessButtonStyle).apply {
            text = "← ${activity.getString(R.string.nav_back)}"
            contentDescription = activity.getString(R.string.nav_back)
            minHeight = dp(48)
            setOnClickListener { showSettingsPage(false) }
        })
        settingsPage.addView(frameLabel(activity.getString(R.string.control_panel_other_settings)))

        settingsPage.addView(createSwitchRow(activity.getString(R.string.control_panel_debug_overlay)) { switch ->
            controlPanelDebugOverlaySwitch = switch
            switch.setOnCheckedChangeListener { _, isChecked ->
                val session = MiraxApp.instance.session
                session.handle(SessionAction.SetShowDebugOverlay(isChecked))
                val snapshot = SessionHost.commit(activity)
                applySession(snapshot)
            }
        })

        settingsPage.addView(createSwitchRow(activity.getString(R.string.control_panel_touch_input)) { switch ->
            controlPanelTouchEnabledSwitch = switch
            switch.setOnCheckedChangeListener { _, isChecked ->
                val session = MiraxApp.instance.session
                session.handle(SessionAction.SetTouchEnabled(isChecked))
                val snapshot = SessionHost.commit(activity)
                applySession(snapshot)
            }
        })

        settingsPage.addView(createSwitchRow(activity.getString(R.string.control_panel_avoid_cutout)) { switch ->
            controlPanelCameraCutoutSwitch = switch
            switch.setOnCheckedChangeListener { _, isChecked ->
                val session = MiraxApp.instance.session
                session.handle(SessionAction.SetCameraCutoutAffectsLayout(isChecked))
                val snapshot = SessionHost.commit(activity)
                applySession(snapshot)
            }
        })

        settingsPage.addView(createSwitchRow(activity.getString(R.string.prevent_gesture_exit)) { switch ->
            controlPanelPreventGestureExitSwitch = switch
            switch.setOnCheckedChangeListener { _, isChecked ->
                if (isChecked) {
                    SessionPlatformBinding.platform.requestShizukuPermission(activity)
                }
                val snapshot = SessionHost.setPreventGestureExit(activity, isChecked)
                applySession(snapshot)
            }
        })

        controlsColumn.addView(primarySettings)
        if (!isLandscape) {
            columnsLayout.addView(controlsColumn)
        }
        val pages = FrameLayout(activity).apply {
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

        controlPanelEndButton = MiraxUi.stopActionButton(activity, activity.getString(R.string.end_connection_confirm_action)) {
            applySession(SessionHost.requestEndConnection(activity))
        }
        if (!isLandscape) {
            controlPanelCard.addView(View(activity).apply {
                layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(1)).apply {
                    topMargin = dp(14)
                    bottomMargin = dp(14)
                }
                setBackgroundColor(activity.getColor(R.color.mirax_stroke))
            })

            val bottomRow = LinearLayout(activity).apply {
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
        controlPanelRoot.addView(controlPanelScrim)
        if (isLandscape) {
            // Use the landscape width for actions; only the settings need to scroll.
            val cardContainer = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = controlPanelCardScrollView.layoutParams
                background = MiraxUi.rounded(activity, R.color.mirax_surface, 16, R.color.mirax_stroke, 1)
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
            controlPanelRoot.addView(cardContainer)
        } else {
            controlPanelRoot.addView(controlPanelCardScrollView)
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
        fun dp(v: Int): Int = MiraxUi.dp(activity, v)
        return LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply {
                topMargin = dp(4)
                bottomMargin = dp(4)
            }
            addView(TextView(activity).apply {
                text = label
                textSize = 15f
                setTextColor(activity.getColor(R.color.mirax_on_surface))
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            })
            val switch = MaterialSwitch(activity)
            switch.contentDescription = label
            onInit(switch)
            addView(switch)
        }
    }

    private fun frameLabel(text: String, topPadDp: Int = 0): TextView {
        val topPad = MiraxUi.dp(activity, topPadDp)
        return TextView(activity).apply {
            this.text = text
            textSize = 13f
            typeface = MiraxUi.weight(700)
            letterSpacing = 0.04f
            setTextColor(activity.getColor(R.color.mirax_muted))
            setPadding(0, topPad, 0, 0)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = MiraxUi.dp(activity, 6) }
        }
    }

    private fun valueText(): TextView {
        return TextView(activity).apply {
            textSize = 17f
            typeface = MiraxUi.weight(650)
            setTextColor(activity.getColor(R.color.mirax_on_surface))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            )
        }
    }

    /** @return Whether a confirmation is showing or its release proof is pending. */
    fun isConfirmDialogShowing(): Boolean = (endConnectionDialog?.isShowing == true) || isConfirmDialogPending

    /** Ends contacts and requests release proof before displaying the confirmation. */
    fun showEndConnectionConfirm(onConfirmed: () -> Unit) {
        if (activity.isFinishing || activity.isDestroyed) return
        val gestureProtection = protection() ?: return
        if (isConfirmDialogShowing()) return
        inputRouter.endProtectedContacts()
        isConfirmDialogPending = true
        updateProtectionWaiting(currentSnapshot())
        gestureProtection.releaseForControls { outcome ->
            if (outcome != PictureGestureProtection.ControlReleaseOutcome.RELEASED) {
                isConfirmDialogPending = false
                updateProtectionWaiting(currentSnapshot())
                if (outcome == PictureGestureProtection.ControlReleaseOutcome.UNPROVEN) showProtectionCloseFailure()
                return@releaseForControls
            }
            if (activity.isFinishing || activity.isDestroyed || !isConfirmDialogPending) {
                isConfirmDialogPending = false
                updateProtectionWaiting(currentSnapshot())
                return@releaseForControls
            }
            showActualEndConnectionDialog(onConfirmed, gestureProtection)
        }
    }

    /**
     * Reports that controls stayed closed because root input retirement was not proven.
     * A timeout, a guardian, or any native terminal state is never treated as that proof.
     */
    private fun showProtectionCloseFailure() {
        if (activity.isFinishing || activity.isDestroyed) return
        Toast.makeText(activity, R.string.protection_close_unproven, Toast.LENGTH_LONG).show()
    }

    private fun showActualEndConnectionDialog(onConfirmed: () -> Unit, gestureProtection: PictureGestureProtection) {
        if (activity.isFinishing || activity.isDestroyed) return
        endConnectionDialog = MaterialAlertDialogBuilder(activity)
            .setMessage(R.string.end_connection_confirm_message)
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton(R.string.end_connection_confirm_action) { _, _ ->
                if (isCurrentHost() && !activity.isFinishing && !activity.isDestroyed && gestureProtection.controlsReleased()) {
                    onConfirmed()
                }
            }
            .setOnDismissListener {
                isConfirmDialogPending = false
                endConnectionDialog = null
                updateProtectionWaiting(currentSnapshot())
                if (!activity.isFinishing && !activity.isDestroyed) {
                    syncProtectionHost()
                }
            }
            .create()
        endConnectionDialog?.show()
    }

    /** Render control visibility and switch values from [snapshot]. */
    fun render(snapshot: SessionSnapshot) {
        viewport.applyOrientationLock(snapshot.orientationLockEnabled)
        controlButton.visibility = if (snapshot.controlPanelExpanded || snapshot.controlPanelEntry != ControlPanelEntry.FLOATING_BUTTON) {
            View.GONE
        } else {
            View.VISIBLE
        }
        phoneControls.visibility = if (!snapshot.controlPanelExpanded &&
            (snapshot.controlPanelEntry == ControlPanelEntry.FLOATING_BUTTON || snapshot.showDebugOverlay)
        ) View.VISIBLE else View.GONE
        inputRouter.cancelHiddenControls()
        // Cover and panel have separate owners; waiting never holds controlPanelExpanded true.
        updateProtectionWaiting(snapshot)
        if (isProtectionWaiting) {
            controlPanelRoot.visibility = View.GONE
            viewport.updateGestureExclusion(isPanelVisible, isProtectionWaiting)
            return
        }
        if (!snapshot.controlPanelExpanded) {
            showSettingsPage(false)
            controlPanelRoot.visibility = View.GONE
            inputRouter.endCoveredContacts()
            viewport.updateGestureExclusion(isPanelVisible, isProtectionWaiting)
            return
        }

        if (isPanelOpenPending || !checkNotNull(protection()).controlsReleased()) {
            controlPanelRoot.visibility = View.GONE
            return
        }

        if (controlPanelRoot.visibility != View.VISIBLE) {
            inputRouter.endProtectedContacts()
        }
        controlPanelRoot.visibility = View.VISIBLE
        val sourceName = snapshot.sourceDeviceName ?: activity.getString(R.string.control_panel_unknown_source)
        controlPanelSourceName.text = sourceName
        controlPanelResolutionValue.text = snapshot.handleResolutionText
        val refresh = snapshot.handleRefreshRateHz
        controlPanelRefreshValue.text = if (refresh != null) {
            activity.getString(R.string.handle_refresh_value, refresh)
        } else {
            ""
        }
        for ((scale, button) in scaleButtons) {
            val active = scale == snapshot.pictureScale
            val bg = if (active) R.color.mirax_accent else android.R.color.transparent
            val fg = if (active) R.color.mirax_on_accent else R.color.mirax_on_surface
            button.backgroundTintList = ColorStateList.valueOf(activity.getColor(bg))
            button.setTextColor(activity.getColor(fg))
        }
        if (::controlPanelOrientationSubtitle.isInitialized) {
            val isLandscape = if (snapshot.orientationLockEnabled) {
                viewport.lockedDirectionIsLandscape
            } else {
                activity.resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
            }
            val direction = if (isLandscape) {
                activity.getString(R.string.control_panel_landscape)
            } else {
                activity.getString(R.string.control_panel_portrait)
            }
            controlPanelOrientationSubtitle.text = activity.getString(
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
        if (::controlPanelPreventGestureExitSwitch.isInitialized && controlPanelPreventGestureExitSwitch.isChecked != snapshot.preventGestureExit) {
            controlPanelPreventGestureExitSwitch.isChecked = snapshot.preventGestureExit
        }
        controlPanelRoot.visibility = if (snapshot.controlPanelExpanded) View.VISIBLE else View.GONE
        viewport.updateGestureExclusion(isPanelVisible, isProtectionWaiting)
    }

    /**
     * Settles the ordinary waiting cover and picture-input admission from one presentation
     * decision. No panel/session ownership change; decoder Surface and panel scrim untouched.
     */
    fun updateProtectionWaiting(snapshot: SessionSnapshot) {
        val gestureProtection = protection()
        val waiting = picturePresentation(
            showPicture = snapshot.showPicture,
            panelExpanded = snapshot.controlPanelExpanded,
            preventGestureExit = snapshot.preventGestureExit,
            coordinatorInitialized = gestureProtection != null,
            transitionPending = isPanelOpenPending || isConfirmDialogPending ||
                (snapshot.controlPanelExpanded && gestureProtection != null && !gestureProtection.controlsReleased()),
            state = gestureProtection?.currentProductState() ?: PictureGestureProtection.ProductState.Starting,
        ) == PicturePresentation.WAITING
        if (waiting != isProtectionWaiting) {
            // Drop contacts held across the transition; the next fresh DOWN is not replayed.
            inputRouter.endProtectedContacts()
            isProtectionWaiting = waiting
        }
        if (::protectionWaitingCover.isInitialized) {
            protectionWaitingCover.visibility = if (isProtectionWaiting) View.VISIBLE else View.GONE
        }
    }

    /** Switch the right-hand pane in landscape, or the whole body in portrait. */
    private fun showSettingsPage(show: Boolean) {
        controlPanelCardScrollView.scrollTo(0, 0)
        showingSettingsPage = show
        controlPanelPrimaryPage.visibility = if (show) View.INVISIBLE else View.VISIBLE
        controlPanelSettingsPage.visibility = if (show) View.VISIBLE else View.INVISIBLE
    }

    private fun currentSnapshot(): SessionSnapshot = MiraxApp.instance.session.snapshot()
}

/** @return Whether the selected source and the shared confirmation route are wired. */
internal fun isSelectedEntryOperable(
    entry: ControlPanelEntry,
    volumeKeysSupported: Boolean,
    handleUsable: Boolean,
    confirmationBound: Boolean,
): Boolean = confirmationBound && when (entry) {
    ControlPanelEntry.VOLUME_KEYS -> volumeKeysSupported
    ControlPanelEntry.FLOATING_BUTTON -> handleUsable
}

/** In-App picture presentation while protection reacquires; panel/session ownership unchanged. */
internal enum class PicturePresentation { READY, WAITING }

/**
 * Whether collapse must show a visibly distinct waiting surface instead of the usable picture.
 * PGE On + projecting + release still pending must WAIT, even if the logical panel is
 * already expanded but not yet shown; after controls own the surface, the expanded panel
 * keeps its normal rendering. Off and known Unavailable keep the ADR0006 fallback and
 * never trap. CleanupFailed is a distinct unsettled terminal, never forwarded as settled.
 */
internal fun picturePresentation(
    showPicture: Boolean,
    panelExpanded: Boolean,
    preventGestureExit: Boolean,
    coordinatorInitialized: Boolean,
    transitionPending: Boolean,
    state: PictureGestureProtection.ProductState,
): PicturePresentation {
    if (!showPicture) return PicturePresentation.READY
    if (!preventGestureExit) return PicturePresentation.READY
    if (state is PictureGestureProtection.ProductState.Unavailable &&
        state.reason == PictureGestureProtection.UnavailableReason.CleanupFailed
    ) return PicturePresentation.WAITING
    if (!coordinatorInitialized) return PicturePresentation.WAITING
    if (transitionPending) return PicturePresentation.WAITING
    if (panelExpanded) return PicturePresentation.READY
    return if (admitsInteractivePicture(state)) PicturePresentation.READY else PicturePresentation.WAITING
}

/** @return Whether in-App picture may accept fresh input; Starting/Paused wait, Off/Unavailable keep ADR0006. */
internal fun admitsInteractivePicture(state: PictureGestureProtection.ProductState): Boolean = when (state) {
    PictureGestureProtection.ProductState.Active, PictureGestureProtection.ProductState.Off,
    is PictureGestureProtection.ProductState.Unavailable -> true
    PictureGestureProtection.ProductState.Starting, is PictureGestureProtection.ProductState.Paused -> false
}
