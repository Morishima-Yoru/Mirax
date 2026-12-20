package me.trinitrix.mirax.ui.home

import android.content.DialogInterface
import android.content.Intent
import android.hardware.display.DisplayManager
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.util.Size
import android.view.Surface
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.graphics.Insets
import androidx.core.view.ViewCompat
import androidx.lifecycle.lifecycleScope
import com.google.android.material.button.MaterialButton
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import me.trinitrix.mirax.MiraxApp
import me.trinitrix.mirax.R
import me.trinitrix.mirax.SessionHost
import me.trinitrix.mirax.data.standby.theme.StandbyThemeId
import me.trinitrix.mirax.session.AppLanguage
import me.trinitrix.mirax.session.PrePlayFailureCause
import me.trinitrix.mirax.session.PrePlayFailureEpisodeOwner
import me.trinitrix.mirax.session.PrePlayFailurePresentation
import me.trinitrix.mirax.session.ScreenPhase
import me.trinitrix.mirax.session.SessionSnapshot
import me.trinitrix.mirax.session.prePlayFailurePresentation
import me.trinitrix.mirax.ui.standby.BigStandbyHost
import me.trinitrix.mirax.ui.standby.StandbyMediaCleanupPendingException
import me.trinitrix.mirax.ui.standby.StandbyMediaCleanupResult
import me.trinitrix.mirax.ui.standby.StandbyMediaEdit
import me.trinitrix.mirax.ui.standby.StandbyMediaEditStatus
import me.trinitrix.mirax.ui.standby.StandbyMediaHostCallbacks
import me.trinitrix.mirax.ui.standby.foreground.StandbyForegroundCallbacks
import me.trinitrix.mirax.ui.standby.foreground.StandbyForegroundState
import me.trinitrix.mirax.ui.standby.framing.StandbyFramingEditorView
import me.trinitrix.mirax.ui.standby.runtime.AndroidStandbyMotion
import me.trinitrix.mirax.ui.standby.runtime.StandbyRuntimeHost
import me.trinitrix.mirax.ui.standby.runtime.StandbyVisibilityState
import me.trinitrix.mirax.ui.standby.settings.StandbySettingsPanelModel
import me.trinitrix.mirax.ui.standby.settings.StandbySettingsPanelView
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Big Standby host wiring, theme/media/clock, Legacy Dashboard, failure banner and frozen dialog. */
internal class StandbyHomeHost(private val activity: MainActivity) {
    private val binding get() = activity.binding
    private val handler = Handler(Looper.getMainLooper())

    internal var standbyHost: BigStandbyHost? = null
    internal var standbyTheme: StandbyThemeId? = null
    internal var standbyCopyMotionAllowed: Boolean? = null
    private var standbyThemeJob: Job? = null
    internal var boundThemePanel: StandbySettingsPanelView? = null
    internal var mediaLease: Long? = null
    internal var mediaAcquireGeneration = 0L
    internal var mediaCleanupCancel: (() -> Unit)? = null
    internal var standbyMediaReady = false
    internal var mediaEdit: StandbyMediaEdit? = null
    internal var mediaEditorEdit: StandbyMediaEdit? = null
    private var pendingMediaPresentation: MediaPresentation? = null
    internal var renderingMediaPresentation = false
    internal val hasPendingMediaPresentation: Boolean get() = pendingMediaPresentation != null
    internal var mediaEditor: StandbyFramingEditorView? = null
    internal var mediaOverlay: FrameLayout? = null
    private var mediaRetry: Button? = null
    private var mediaBackgroundAccessibility = emptyList<Pair<View, Int>>()
    private var mediaBackgroundFocus = emptyList<Pair<ViewGroup, Int>>()
    private var mediaScrimFocusable: Boolean? = null
    internal var mediaStaging = false
    private var pendingMediaUri: Uri? = null
    internal var frozenDialog: androidx.appcompat.app.AlertDialog? = null
    internal var standbyInsets: Insets = Insets.NONE
    private val mediaPicker = activity.registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            pendingMediaUri = uri
            consumePendingMediaUri()
        }
    }
    private val mediaCallbacks = object : StandbyMediaHostCallbacks {
        override fun onMediaPresentation(ready: Boolean, decodedSize: Size?, edit: StandbyMediaEdit?, staging: Boolean) {
            if (activity.activityStarted && activity.isCurrentInstance()) {
                renderMediaPresentation(ready, decodedSize, edit, staging)
            }
        }

        override fun onMediaNotice(message: Int, failedFile: java.io.File?, token: Long?) {
            if (failedFile != null) Log.w("MainActivity", "Standby media failed: $failedFile, owner=$token")
            if (activity.activityStarted && activity.isCurrentInstance()) {
                Toast.makeText(activity, message, Toast.LENGTH_LONG).show()
            }
        }
    }
    private val standbyMotion by lazy {
        AndroidStandbyMotion(activity.applicationContext, { standbyHost }, ::standbyDisplayDegrees)
    }
    internal val standbyRuntime: StandbyRuntimeHost get() = standbyMotion.runtime
    private val displayListener = object : DisplayManager.DisplayListener {
        override fun onDisplayAdded(displayId: Int) = onDisplayChanged(displayId)
        override fun onDisplayRemoved(displayId: Int) = onDisplayChanged(displayId)
        override fun onDisplayChanged(displayId: Int) {
            if (activity.isBindingInitialized() && (binding.root.display == null || binding.root.display?.displayId == displayId)) {
                standbyMotion.notifyDisplayChanged()
            }
        }
    }

    internal fun launchMediaPicker() {
        mediaPicker.launch(arrayOf("image/*", "video/*"))
    }

    private fun standbyDisplayDegrees(): Int = when (binding.root.display?.rotation) {
        Surface.ROTATION_90 -> 90
        Surface.ROTATION_180 -> 180
        Surface.ROTATION_270 -> 270
        else -> 0
    }

    internal fun notifyDisplayChanged() {
        standbyMotion.notifyDisplayChanged()
    }

    internal fun registerDisplayListener() {
        activity.getSystemService(DisplayManager::class.java)?.registerDisplayListener(displayListener, handler)
    }

    internal fun unregisterDisplayListener() {
        activity.getSystemService(DisplayManager::class.java)?.unregisterDisplayListener(displayListener)
    }

    internal fun afterRenderStarted(snapshot: SessionSnapshot) {
        if (standbyHost == null) buildBigStandby(snapshot)
        mediaAcquireGeneration += 1
        acquireStandbyMedia(mediaAcquireGeneration, waitForCleanup = true)
        syncStandbyForeground(snapshot)
        scheduleAutoWaitIfFrozen()
    }

    internal fun onStop(snapshot: SessionSnapshot) {
        handler.removeCallbacks(autoWaitRunnable)
        handler.removeCallbacks(standbyClockTick)
        mediaAcquireGeneration += 1
        mediaCleanupCancel?.invoke()
        mediaCleanupCancel = null
        standbyMediaReady = false
        standbyHost?.setMediaVisible(false)
        val retiringLease = mediaLease
        mediaLease = null
        if (retiringLease != null) {
            try {
                MiraxApp.instance.standbyMediaOwner.release(retiringLease)
            } catch (cancelled: CancellationException) {
                Log.w("MainActivity", "Standby media release was cancelled", cancelled)
            } catch (failure: Exception) {
                Log.e("MainActivity", "Cannot release standby media", failure)
            }
        }
        removeMediaEditor(sync = false)
        standbyThemeJob?.cancel()
        standbyThemeJob = null
        boundThemePanel?.unbind()
        boundThemePanel?.visibility = View.GONE
        boundThemePanel = null
        unregisterDisplayListener()
        standbyHost?.setRuntimeVisible(false)
        standbyRuntime.onVisibilityChanged(StandbyVisibilityState.Background, snapshot.phase)
        if (standbyCopyMotionAllowed == true) standbyHost?.let { updateStandby(it, snapshot) }
        activity.settings.unbindLanguagePreference()
        activity.navigation.rootExit.reset()
        frozenDialog?.dismiss()
        frozenDialog = null
        updateStandbyAwake(false)
    }

    private val autoWaitRunnable = object : Runnable {
        override fun run() {
            val session = MiraxApp.instance.session
            session.handle(me.trinitrix.mirax.session.SessionAction.AutoWait)
            activity.refreshPrivilege()
            activity.navigation.render(session.snapshot())
            if (session.snapshot().phase == ScreenPhase.FROZEN) {
                handler.postDelayed(this, MainActivity.AUTO_WAIT_MS)
            }
        }
    }
    private val standbyClockTick = Runnable { syncStandbyClockTick() }

    internal fun observeStandbyTheme() {
        standbyThemeJob?.cancel()
        standbyThemeJob = activity.lifecycleScope.launch {
            try {
                MiraxApp.instance.standbyThemeGateway.themeFlow.collect { selected ->
                    val legacyChromeChanged = (selected == StandbyThemeId.LEGACY) !=
                        (standbyTheme == StandbyThemeId.LEGACY)
                    standbyTheme = selected
                    if (activity.isBindingInitialized() && legacyChromeChanged) {
                        activity.navigation.render(MiraxApp.instance.session.snapshot())
                    } else {
                        standbyHost?.let { updateStandby(it, MiraxApp.instance.session.snapshot()) }
                    }
                    refreshThemePanel()
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                Log.e("MainActivity", "Cannot observe standby theme", failure)
                if (activity.activityStarted) {
                    Toast.makeText(activity, R.string.standby_settings_theme_read_failed, Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    internal fun scheduleAutoWaitIfFrozen() {
        handler.removeCallbacks(autoWaitRunnable)
        if (MiraxApp.instance.session.snapshot().phase == ScreenPhase.FROZEN) {
            handler.postDelayed(autoWaitRunnable, MainActivity.AUTO_WAIT_MS)
        }
    }

    /**
     * Sync clock and keep-awake only when Standby is actually visible in the
     * foreground and not showing a live projection stream.
     *
     * Foreground Big Standby always holds keep-awake, including READY and
     * FROZEN; projecting, leaving, or backgrounding releases it. Animated
     * motion ignores system animation preferences and FROZEN does not pause it.
     * Matter sensors additionally require its attached foreground layer.
     *
     * @param snapshot Current session snapshot.
     */
    internal fun syncStandbyForeground(snapshot: SessionSnapshot) {
        val visibility = standbyVisibilityFor(snapshot)
        val visible = visibility == StandbyVisibilityState.Visible
        standbyHost?.setRuntimeVisible(visible)
        standbyRuntime.onVisibilityChanged(visibility, snapshot.phase)
        if (standbyCopyMotionAllowed != isStandbyCopyMotionAllowed(visible)) {
            standbyHost?.let { updateStandby(it, snapshot) }
        }
        if (activity.isCurrentInstance()) {
            SessionHost.onStandbyForegroundVisible(visible)
            refreshPrePlayFailureViews(snapshot)
        }
        updateStandbyAwake(standbyRuntime.shouldHoldKeepAwake())
        syncMediaVisibility(snapshot)
        handler.removeCallbacks(standbyClockTick)
        val isStandbyForeground = visibility == StandbyVisibilityState.Visible
        if (!isStandbyForeground) {
            return
        }
        renderStandbyClockIfVisible(snapshot)
        val now = System.currentTimeMillis()
        val delayMs = (1000L - (now % 1000L) + MainActivity.CLOCK_SKEW_MS).coerceIn(MainActivity.MIN_CLOCK_DELAY_MS, 1000L)
        handler.postDelayed(standbyClockTick, delayMs)
    }

    /**
     * Maps Activity truth to the standby visibility gate.
     *
     * FROZEN stays [StandbyVisibilityState.Visible] so approved frozen motion
     * keeps running; only leaving standby, projecting, or backgrounding
     * pauses the pipeline.
     *
     * @param snapshot Current session snapshot.
     * @return Mapped visibility.
     */
    internal fun standbyVisibilityFor(snapshot: SessionSnapshot): StandbyVisibilityState {
        if (!activity.activityStarted || !activity.isCurrentInstance()) return StandbyVisibilityState.Background
        if (activity.navigation.page != Page.STANDBY) return StandbyVisibilityState.Hidden
        if (snapshot.phase == ScreenPhase.CONNECTED) return StandbyVisibilityState.Projecting
        if (mediaEditor != null) return StandbyVisibilityState.Hidden
        return StandbyVisibilityState.Visible
    }

    private fun syncStandbyClockTick() {
        if (!activity.activityStarted || !activity.isCurrentInstance() || activity.navigation.page != Page.STANDBY) {
            updateStandbyAwake(false)
            return
        }
        val snapshot = MiraxApp.instance.session.snapshot()
        if (snapshot.phase == ScreenPhase.CONNECTED) {
            updateStandbyAwake(false)
            return
        }
        renderStandbyClockIfVisible(snapshot)
        val now = System.currentTimeMillis()
        val delayMs = (1000L - (now % 1000L) + MainActivity.CLOCK_SKEW_MS).coerceIn(MainActivity.MIN_CLOCK_DELAY_MS, 1000L)
        handler.postDelayed(standbyClockTick, delayMs)
    }

    private fun renderStandbyClockIfVisible(snapshot: SessionSnapshot) {
        standbyHost?.updateClock(standbyClockText(snapshot))
    }

    /** Binds the output, waiting once only for a known asynchronous cleanup. */
    private fun acquireStandbyMedia(generation: Long, waitForCleanup: Boolean) {
        if (!isCurrentMediaRequest(generation)) return
        val owner = MiraxApp.instance.standbyMediaOwner
        val host = standbyHost ?: return
        try {
            val lease = owner.acquire(host.mediaUnderlay, mediaCallbacks)
            if (!isCurrentMediaRequest(generation)) {
                owner.release(lease)
                return
            }
            mediaLease = lease
            owner.synchronize(lease)
            if (activity.activityStarted && activity.isCurrentInstance() && mediaAcquireGeneration == generation && mediaLease == lease) {
                syncMediaVisibility(MiraxApp.instance.session.snapshot())
                if (activity.activityStarted && activity.isCurrentInstance() && mediaAcquireGeneration == generation && mediaLease == lease) {
                    consumePendingMediaUri()
                }
            }
        } catch (pending: StandbyMediaCleanupPendingException) {
            if (!waitForCleanup || !isCurrentMediaRequest(generation)) {
                Log.e("MainActivity", "Cannot bind standby media after cleanup", pending)
                if (isCurrentMediaRequest(generation)) {
                    Toast.makeText(activity, R.string.standby_media_read_failed, Toast.LENGTH_LONG).show()
                }
                return
            }
            val cancel = owner.awaitCleanup(pending) { result ->
                if (isCurrentMediaRequest(generation)) {
                    mediaCleanupCancel = null
                    when (result) {
                        StandbyMediaCleanupResult.READY -> acquireStandbyMedia(generation, waitForCleanup = false)
                        StandbyMediaCleanupResult.FAILED -> {
                            Log.e("MainActivity", "Standby media cleanup failed")
                            Toast.makeText(activity, R.string.standby_media_read_failed, Toast.LENGTH_LONG).show()
                        }
                    }
                }
            }
            if (cancel == null) {
                Log.w("MainActivity", "Standby media cleanup was superseded", pending)
                if (isCurrentMediaRequest(generation)) {
                    Toast.makeText(activity, R.string.standby_media_read_failed, Toast.LENGTH_LONG).show()
                }
            } else {
                mediaCleanupCancel = cancel
            }
        } catch (cancelled: CancellationException) {
            Log.w("MainActivity", "Standby media binding was cancelled", cancelled)
        } catch (failure: Exception) {
            Log.e("MainActivity", "Cannot bind standby media", failure)
            Toast.makeText(activity, R.string.standby_media_read_failed, Toast.LENGTH_LONG).show()
        }
    }

    /** Checks that the started activity still owns this acquisition request. */
    private fun isCurrentMediaRequest(generation: Long): Boolean =
        activity.activityStarted && activity.isCurrentInstance() && mediaAcquireGeneration == generation && mediaLease == null

    private fun consumePendingMediaUri() {
        val lease = mediaLease ?: return
        val uri = pendingMediaUri ?: return
        pendingMediaUri = null
        MiraxApp.instance.standbyMediaOwner.importDocument(lease, uri)
    }

    private fun syncMediaVisibility(snapshot: SessionSnapshot) {
        val lease = mediaLease ?: return
        val visible = activity.activityStarted && activity.isCurrentInstance() && snapshot.phase != ScreenPhase.CONNECTED &&
            (standbyVisibilityFor(snapshot) == StandbyVisibilityState.Visible || mediaEditor != null)
        try {
            MiraxApp.instance.standbyMediaOwner.setVisible(lease, visible)
        } catch (cancelled: CancellationException) {
            Log.w("MainActivity", "Standby media visibility change was cancelled", cancelled)
        } catch (failure: Exception) {
            Log.e("MainActivity", "Cannot change standby media visibility", failure)
            Toast.makeText(activity, R.string.standby_media_playback_failed, Toast.LENGTH_LONG).show()
        }
    }

    /**
     * Retains the latest owner publication during synchronous preview handoff.
     *
     * @param ready Whether the current output is ready.
     * @param size Current decoded dimensions.
     * @param edit Current retained transaction, or null after retirement.
     * @param staging Whether an import is being staged.
     */
    private data class MediaPresentation(
        val ready: Boolean,
        val size: Size?,
        val edit: StandbyMediaEdit?,
        val staging: Boolean,
    )

    /**
     * Serializes editor ownership changes and drains synchronous owner updates.
     *
     * @param ready Whether the current output is ready.
     * @param size Current decoded dimensions.
     * @param edit Current retained transaction, or null after retirement.
     * @param staging Whether an import is being staged.
     */
    internal fun renderMediaPresentation(ready: Boolean, size: Size?, edit: StandbyMediaEdit?, staging: Boolean) {
        pendingMediaPresentation = MediaPresentation(ready, size, edit, staging)
        if (renderingMediaPresentation) return
        renderingMediaPresentation = true
        try {
            while (activity.activityStarted && activity.isCurrentInstance()) {
                val presentation = pendingMediaPresentation ?: break
                pendingMediaPresentation = null
                val currentEdit = presentation.edit
                mediaEdit = currentEdit
                mediaStaging = presentation.staging
                val readinessChanged = standbyMediaReady != presentation.ready
                standbyMediaReady = presentation.ready
                standbyHost?.setMediaVisible(presentation.ready)
                if (readinessChanged) {
                    val snapshot = MiraxApp.instance.session.snapshot()
                    val visible = standbyVisibilityFor(snapshot) == StandbyVisibilityState.Visible
                    if (standbyCopyMotionAllowed != isStandbyCopyMotionAllowed(visible)) {
                        standbyHost?.let { updateStandby(it, snapshot) }
                    }
                }
                updateMediaImportControls()
                if (pendingMediaPresentation != null) continue
                if (currentEdit == null) {
                    if (mediaEditorEdit != null) {
                        removeMediaEditor(sync = true)
                    }
                    mediaEditorEdit = null
                    continue
                }
                if (mediaEditor == null || mediaEditorEdit?.candidate != currentEdit.candidate) {
                    removeMediaEditor(sync = false)
                    mediaEditorEdit = null
                    if (pendingMediaPresentation != null) continue
                    showMediaEditor(currentEdit)
                    mediaEditorEdit = currentEdit
                }
                // Preview detach/attach can publish a newer readiness before show returns.
                if (pendingMediaPresentation != null) continue
                presentation.size?.let { mediaEditor?.setContentSize(it.width.toFloat(), it.height.toFloat()) }
                if (pendingMediaPresentation != null) continue
                mediaEditor?.setPlaybackReady(presentation.ready)
                mediaRetry?.visibility = if (currentEdit.status == StandbyMediaEditStatus.UNKNOWN) View.VISIBLE else View.GONE
                if (currentEdit.status == StandbyMediaEditStatus.COMMITTED && mediaEditor?.completeCommit() == true) {
                    mediaLease?.let { MiraxApp.instance.standbyMediaOwner.acknowledgeCommit(it) }
                }
            }
        } finally {
            renderingMediaPresentation = false
        }
    }

    private inline fun runMediaPresentationLocked(block: () -> Unit) {
        val ownsPresentation = !renderingMediaPresentation
        if (ownsPresentation) renderingMediaPresentation = true
        var completed = false
        try {
            block()
            completed = true
        } finally {
            if (ownsPresentation) {
                renderingMediaPresentation = false
                if (completed) {
                    val queued = pendingMediaPresentation
                    pendingMediaPresentation = null
                    if (queued != null) {
                        renderMediaPresentation(queued.ready, queued.size, queued.edit, queued.staging)
                    }
                }
            }
        }
    }

    internal fun showMediaEditor(edit: StandbyMediaEdit) {
        runMediaPresentationLocked {
            activity.navigation.closeDrawer()
            val host = standbyHost ?: buildBigStandby(MiraxApp.instance.session.snapshot())
            val preview = host.takeMediaPreview()
            try {
                val editor = StandbyFramingEditorView(
                    context = activity,
                    preview = preview,
                    model = edit.model,
                    onPreview = { framing -> mediaLease?.let { MiraxApp.instance.standbyMediaOwner.preview(it, framing) } },
                    onConfirm = { framing -> mediaLease?.let { MiraxApp.instance.standbyMediaOwner.confirm(it, framing) } },
                    onCancel = { mediaLease?.let { MiraxApp.instance.standbyMediaOwner.cancel(it) } },
                    commitPending = edit.status != StandbyMediaEditStatus.EDITING,
                )
                val retry = Button(activity).apply {
                    setText(R.string.standby_media_retry_confirmation)
                    minHeight = activity.settings.style.dp(48)
                    visibility = View.GONE
                    setOnClickListener { mediaLease?.let { MiraxApp.instance.standbyMediaOwner.retryUnknown(it) } }
                }
                val column = LinearLayout(activity).apply {
                    orientation = LinearLayout.VERTICAL
                    addView(editor, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))
                    addView(retry, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
                }
                val overlay = FrameLayout(activity).apply {
                    isClickable = true
                    isFocusableInTouchMode = true
                    elevation = binding.drawer.elevation + 1f
                    ViewCompat.setAccessibilityPaneTitle(this, activity.getString(R.string.standby_framing_title))
                    if (activity.navigation.page == Page.STANDBY) {
                        setPadding(standbyInsets.left, standbyInsets.top, standbyInsets.right, standbyInsets.bottom)
                    }
                    addView(column, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
                }
                mediaEditor = editor
                mediaRetry = retry
                mediaOverlay = overlay
                binding.root.addView(overlay, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
                activity.navigation.syncSplitIsolation()
                val background = listOf(binding.drawer, binding.drawerScrim)
                mediaBackgroundAccessibility = background.map { it to it.importantForAccessibility }
                mediaBackgroundFocus = listOf(binding.drawer).map { it to it.descendantFocusability }
                mediaScrimFocusable = binding.drawerScrim.isFocusable
                background.forEach { it.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS }
                mediaBackgroundFocus.forEach { (view, _) -> view.descendantFocusability = ViewGroup.FOCUS_BLOCK_DESCENDANTS }
                binding.drawerScrim.isFocusable = false
                overlay.requestFocus()
                syncStandbyForeground(MiraxApp.instance.session.snapshot())
            } catch (failure: Throwable) {
                if (mediaOverlay != null) {
                    removeMediaEditor(sync = false)
                } else {
                    host.restoreMediaPreview()
                }
                throw failure
            }
        }
    }

    internal fun removeMediaEditor(sync: Boolean) {
        runMediaPresentationLocked {
            mediaEditorEdit = null
            val overlay = mediaOverlay ?: return@runMediaPresentationLocked
            mediaOverlay = null
            mediaEditor = null
            mediaRetry = null
            try {
                standbyHost?.restoreMediaPreview()
            } finally {
                try {
                    binding.root.removeView(overlay)
                } finally {
                    mediaBackgroundAccessibility.forEach { (view, value) -> view.importantForAccessibility = value }
                    mediaBackgroundFocus.forEach { (view, value) -> view.descendantFocusability = value }
                    mediaScrimFocusable?.let { binding.drawerScrim.isFocusable = it }
                    mediaBackgroundAccessibility = emptyList()
                    mediaBackgroundFocus = emptyList()
                    mediaScrimFocusable = null
                    activity.navigation.syncSplitIsolation()
                }
            }
            if (sync && activity.activityStarted && activity.isCurrentInstance()) {
                syncStandbyForeground(MiraxApp.instance.session.snapshot())
            }
        }
    }

    private fun updateMediaImportControls() {
        if (!activity.isBindingInitialized()) return
        val enabled = activity.activityStarted && mediaLease != null && !mediaStaging && mediaEdit == null
        listOf(binding.pageStart, binding.pageEnd).forEach { pane ->
            pane.findViewWithTag<View>("standby-media-import")?.isEnabled = enabled
            pane.findViewWithTag<View>("standby-media-restore")?.isEnabled =
                enabled && MiraxApp.instance.standbyMediaOwner.hasCommittedCustomBackground
            pane.findViewWithTag<View>("standby-media-importing")?.visibility =
                if (mediaStaging) View.VISIBLE else View.GONE
        }
    }

    /**
     * Holds or releases the window keep-awake flag for Big Standby.
     *
     * Foreground standby holds it in every phase (including READY and
     * FROZEN); leaving, projecting, or backgrounding releases it. Never
     * changes brightness or animation preferences.
     *
     * @param keepAwake True while standby is foreground-visible.
     */
    private fun updateStandbyAwake(keepAwake: Boolean) {
        if (keepAwake) {
            activity.window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        } else {
            activity.window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
    }

    private fun standbyClockText(snapshot: SessionSnapshot): String {
        val locale = when (snapshot.appLanguage) {
            AppLanguage.TRADITIONAL_CHINESE -> Locale.TRADITIONAL_CHINESE
            AppLanguage.ENGLISH -> Locale.ENGLISH
        }
        return SimpleDateFormat("HH:mm:ss", locale).format(Date(System.currentTimeMillis()))
    }

    private fun onRetry() {
        val session = MiraxApp.instance.session
        session.handle(me.trinitrix.mirax.session.SessionAction.Retry)
        activity.refreshEnvironmentInputs()
        activity.refreshPrivilege()
        activity.navigation.render(session.snapshot())
    }

    /**
     * Returns current FAILED cause only while standby foreground-visible.
     *
     * @param snapshot Current session state.
     * @return Latest failure cause, null when hidden superseded.
     */
    internal fun prePlayFailureCause(snapshot: SessionSnapshot): PrePlayFailureCause? {
        val episode = PrePlayFailureEpisodeOwner.getInstance().snapshot()
        val presentation = prePlayFailurePresentation(
            episode,
            SessionHost.latestPrePlayAttempt(),
            standbyVisibilityFor(snapshot) == StandbyVisibilityState.Visible,
            snapshot.phase,
        )
        return (presentation as? PrePlayFailurePresentation.Shown)?.cause
    }

    private fun isPrePlayFailureVisible(): Boolean =
        prePlayFailureCause(MiraxApp.instance.session.snapshot()) != null

    /**
     * Formats only provable FAILED facts: no invented codes or reasons.
     *
     * @return Localized FAILED line for the current episode, or empty.
     */
    private fun prePlayFailureText(
        cause: PrePlayFailureCause? =
            prePlayFailureCause(MiraxApp.instance.session.snapshot()),
    ): String {
        return when (cause) {
            null -> ""
            PrePlayFailureCause.PRE_PLAY_TIMEOUT ->
                activity.getString(R.string.preplay_failed_timeout)
            PrePlayFailureCause.ESTABLISHMENT_FAILED ->
                activity.getString(R.string.preplay_failed_establishment)
            PrePlayFailureCause.NEGOTIATION_FAILED ->
                activity.getString(R.string.preplay_failed_negotiation)
        }
    }

    /**
     * Refreshes resolved standby copy and scene flags through the normal presentation binding.
     * Runs no Activity/session render, commit, broadcast, idle, or navigation work.
     *
     * @param snapshot current host truth used by the same binding as a normal standby update.
     */
    internal fun refreshPrePlayFailureViews(
        snapshot: SessionSnapshot = MiraxApp.instance.session.snapshot(),
    ) {
        if (!activity.isBindingInitialized() || !activity.activityStarted || !activity.isCurrentInstance() || activity.navigation.page != Page.STANDBY) return
        standbyHost?.let { updateStandby(it, snapshot) }
    }

    /**
     * Opens the permission setup guide in the project README.
     *
     * Shows localized feedback when no handler can open the link.
     */
    private fun openPermissionGuide() {
        val intent = Intent(
            Intent.ACTION_VIEW,
            Uri.parse(MainActivity.PERMISSION_GUIDE_URL),
        )
        try {
            activity.startActivity(intent)
        } catch (err: android.content.ActivityNotFoundException) {
            Log.w("MainActivity", "Cannot open permission guide", err)
            Toast.makeText(activity, R.string.frozen_guide_unavailable, Toast.LENGTH_LONG).show()
        } catch (err: SecurityException) {
            Log.w("MainActivity", "Cannot open permission guide", err)
            Toast.makeText(activity, R.string.frozen_guide_unavailable, Toast.LENGTH_LONG).show()
        }
    }

    /**
     * Shows a dialog explaining why broadcast is unavailable.
     *
     * @param snapshot Current session state to inspect.
     */
    internal fun showFrozenInfoDialog(snapshot: SessionSnapshot) {
        if (snapshot.phase != ScreenPhase.FROZEN) {
            frozenDialog?.dismiss()
            return
        }
        frozenDialog?.dismiss()
        val builder = MaterialAlertDialogBuilder(activity)
            .setTitle(R.string.frozen_dialog_title)
            .setMessage(R.string.frozen_dialog_body)
            .setPositiveButton(android.R.string.ok) { dialog, _ ->
                dialog.dismiss()
            }
            .setNegativeButton(R.string.frozen_open_guide) { _, _ ->
                openPermissionGuide()
            }
            .setNeutralButton(R.string.frozen_open_shizuku) { _, _ ->
                val current = MiraxApp.instance.session.snapshot()
                if (current.phase == ScreenPhase.FROZEN && current.canOfferShizukuPermission) {
                    MiraxApp.instance.session.handle(
                        me.trinitrix.mirax.session.SessionAction.RequestShizukuAuthorization,
                    )
                    SessionHost.commit(activity)
                }
            }
        builder.setOnCancelListener {
            activity.navigation.rootExit.reset()
        }
        builder.setOnDismissListener { dialog ->
            if (frozenDialog === dialog) {
                frozenDialog = null
            }
        }
        val shown = builder.show()
        frozenDialog = shown
        syncFrozenShizukuVisibility(shown, snapshot.canOfferShizukuPermission)
    }

    /**
     * Shows or hides the already-created neutral Shizuku action in place.
     *
     * @param dialog Dialog owning the neutral button, or null.
     * @param offer Whether live eligibility currently offers the action.
     */
    internal fun syncFrozenShizukuVisibility(dialog: androidx.appcompat.app.AlertDialog?, offer: Boolean) {
        dialog?.getButton(DialogInterface.BUTTON_NEUTRAL)?.visibility =
            if (offer) View.VISIBLE else View.GONE
    }

    internal fun refreshThemePanel() {
        if (!activity.isBindingInitialized()) return
        listOf(binding.pageStart, binding.pageEnd).forEach { pane ->
            pane.findViewWithTag<StandbySettingsPanelView>("standby-theme-settings")?.let(::bindThemePanel)
        }
    }

    internal fun bindThemePanel(panel: StandbySettingsPanelView) {
        val selected = standbyTheme ?: return
        if (!activity.activityStarted || !activity.isCurrentInstance() || !panel.isAttachedToWindow) return
        panel.render(StandbySettingsPanelModel(theme = selected))
        if (boundThemePanel !== panel) {
            boundThemePanel?.unbind()
            panel.bind(
                MiraxApp.instance.standbyThemeGateway,
                MiraxApp.instance.standbyLanguageGateway,
                activity.lifecycleScope,
            )
            boundThemePanel = panel
        }
        panel.visibility = View.VISIBLE
    }

    internal fun buildBigStandby(snapshot: SessionSnapshot): BigStandbyHost {
        val existing = standbyHost
        if (existing != null) {
            updateStandby(existing, snapshot)
            return existing
        }
        val callbacks = StandbyForegroundCallbacks(
            onToggleBroadcast = {
                val live = MiraxApp.instance.session.snapshot()
                if (live.phase != ScreenPhase.FROZEN) {
                    val enable = live.phase != ScreenPhase.WIFI_PAUSED && !live.advertisingEnabled
                    activity.navigation.render(SessionHost.setAdvertising(activity, enable))
                }
            },
            onDismissFailure = { SessionHost.dismissPrePlayFailure() },
            onShowFrozenInfo = { showFrozenInfoDialog(MiraxApp.instance.session.snapshot()) },
            onOpenSettings = { activity.navigation.openDrawer() },
            onStopBroadcastWhilePaused = {
                if (MiraxApp.instance.session.snapshot().phase == ScreenPhase.WIFI_PAUSED) {
                    activity.navigation.render(SessionHost.setAdvertising(activity, false))
                }
            },
        )
        val host = BigStandbyHost(activity, callbacks)
        standbyHost = host
        host.onViewportChanged = { standbyMotion.notifyDisplayChanged() }
        host.onMatterMotionAvailabilityChanged = standbyRuntime::onMatterLayerAvailabilityChanged
        host.applySafeInsets(standbyInsets)
        updateStandby(host, snapshot)
        return host
    }

    private fun buildStandby(snapshot: SessionSnapshot): LinearLayout {
        val settings = activity.settings.style
        val column = settings.column()
        val frozen = snapshot.phase == ScreenPhase.FROZEN
        column.addView(settings.phaseTitle(activity.getString(R.string.standby_title)).apply { tag = "phase" })
        column.addView(settings.hint(activity.getString(R.string.standby_status, standbyStatusText(snapshot))).apply { tag = "hint" })
        column.addView(clockText(standbyClockText(snapshot)).apply { tag = "clock" })
        column.addView(settings.hint(standbyFactsText(snapshot)).apply { tag = "facts" })
        column.addView(settings.linkButton(activity.getString(R.string.frozen_dialog_title)) {
            showFrozenInfoDialog(MiraxApp.instance.session.snapshot())
        }.apply {
            tag = "frozen_info"
            (layoutParams as LinearLayout.LayoutParams).topMargin = settings.dp(8)
            visibility = if (frozen) View.VISIBLE else View.GONE
        })
        column.addView(settings.linkButton(activity.getString(R.string.waiting_retry)) { onRetry() }.apply {
            tag = "retry"
            (layoutParams as LinearLayout.LayoutParams).topMargin = settings.dp(8)
            visibility = if (frozen) View.VISIBLE else View.GONE
        })
        column.addView(settings.hint(prePlayFailureText()).apply {
            tag = "preplay_failed"
            (layoutParams as LinearLayout.LayoutParams).topMargin = settings.dp(8)
            visibility = if (isPrePlayFailureVisible()) View.VISIBLE else View.GONE
        })
        column.addView(settings.linkButton(activity.getString(R.string.preplay_failed_dismiss)) {
            // Purely presentational: changes no broadcast, idle clock, or navigation.
            SessionHost.dismissPrePlayFailure()
        }.apply {
            tag = "preplay_failed_dismiss"
            (layoutParams as LinearLayout.LayoutParams).topMargin = settings.dp(8)
            visibility = if (isPrePlayFailureVisible()) View.VISIBLE else View.GONE
        })
        val isPausedBuild = snapshot.phase == ScreenPhase.WIFI_PAUSED
        column.addView(settings.hint(activity.getString(R.string.standby_wifi_warning)).apply {
            tag = "wifi_warning"
            (layoutParams as LinearLayout.LayoutParams).topMargin = settings.dp(8)
            visibility = if (isPausedBuild) View.VISIBLE else View.GONE
        })
        column.addView(settings.broadcastButton(
            activity.getString(R.string.standby_wifi_warning_stop),
            enabled = true,
            advertising = false,
        ) {
            // Warning switch: stops advertising; intent resumes on Wi-Fi return
            // subject to readiness/privilege. Distinct from the FROZEN info action.
            activity.navigation.render(SessionHost.setAdvertising(activity, false))
        }.apply {
            tag = "wifi_warning_stop"
            visibility = if (isPausedBuild) View.VISIBLE else View.GONE
        })
        column.addView(settings.broadcastButton(
            broadcastLabel(snapshot),
            enabled = !frozen,
            advertising = snapshot.advertisingEnabled || isPausedBuild,
        ) {
            val live = MiraxApp.instance.session.snapshot()
            if (live.phase == ScreenPhase.FROZEN) {
                return@broadcastButton
            }
            if (live.phase == ScreenPhase.WIFI_PAUSED || live.advertisingEnabled) {
                activity.navigation.render(SessionHost.setAdvertising(activity, false))
            } else {
                activity.navigation.render(SessionHost.setAdvertising(activity, true))
            }
        }.apply { tag = "broadcast" })
        column.addView(settings.linkButton(activity.getString(R.string.standby_open_dashboard)) {
            activity.navigation.openHome(Page.DASHBOARD)
        }.apply {
            tag = "legacy"
            (layoutParams as LinearLayout.LayoutParams).topMargin = settings.dp(12)
        })
        column.addView(settings.jump(activity.getString(R.string.history_entry), settings.historyCount(snapshot), topDp = 20) {
            activity.navigation.openPage(Page.HISTORY)
        })
        return column
    }

    /** Applies the selected theme's copy-motion gate to real media readiness. */
    internal fun isStandbyCopyMotionAllowed(visible: Boolean): Boolean =
        visible && standbyTheme != me.trinitrix.mirax.data.standby.theme.StandbyThemeId.MATTER &&
            (standbyTheme != me.trinitrix.mirax.data.standby.theme.StandbyThemeId.HARDLINE || !standbyMediaReady)

    internal fun updateStandby(root: View, snapshot: SessionSnapshot) {
        val host = root as? BigStandbyHost ?: return
        if (standbyTheme == StandbyThemeId.LEGACY) {
            // Legacy dashboard is a standby theme now, not its own page: build its
            // card column once inside the theme host, then keep it updated in place.
            if (host.legacyHost.childCount == 0) {
                host.legacyHost.addView(
                    activity.settings.style.scroll(buildDashboard(snapshot)),
                    FrameLayout.LayoutParams(
                        FrameLayout.LayoutParams.MATCH_PARENT,
                        FrameLayout.LayoutParams.MATCH_PARENT,
                    ),
                )
            }
            host.legacyHost.getChildAt(0)?.let { updateDashboard(it, snapshot) }
        }
        val cause = prePlayFailureCause(snapshot)
        val projecting = snapshot.phase == ScreenPhase.CONNECTED
        val copyMotionAllowed = isStandbyCopyMotionAllowed(
            standbyVisibilityFor(snapshot) == StandbyVisibilityState.Visible,
        )
        standbyCopyMotionAllowed = copyMotionAllowed
        val state = StandbyForegroundState(
            phase = snapshot.phase,
            advertisingEnabled = snapshot.advertisingEnabled,
            receiverName = snapshot.effectiveBroadcastName,
            clockText = standbyClockText(snapshot),
            failureCause = cause,
            failureText = prePlayFailureText(cause),
            copyMotionAllowed = copyMotionAllowed,
            isProjecting = projecting,
        )
        host.render(
            standbyTheme,
            state,
            standbyPhaseCopyTitle(snapshot, cause),
            standbyPhaseCopyEyebrow(snapshot, cause),
            standbyPhaseCopyDetail(snapshot, cause),
        )
    }

    /** Prototype phase title for the current phase, or the FAILED episode title. */
    private fun standbyPhaseCopyTitle(
        snapshot: SessionSnapshot,
        cause: PrePlayFailureCause?,
    ): String = if (cause != null) {
        activity.getString(R.string.standby_foreground_phase_failed_title)
    } else {
        when (snapshot.phase) {
            ScreenPhase.READY -> activity.getString(R.string.standby_foreground_phase_off_title)
            ScreenPhase.ARMING -> activity.getString(R.string.standby_foreground_phase_arming_title)
            ScreenPhase.ADVERTISING -> activity.getString(R.string.standby_foreground_phase_waiting_title)
            ScreenPhase.CONNECTING -> activity.getString(R.string.standby_foreground_phase_connecting_title)
            ScreenPhase.CONNECTED -> activity.getString(R.string.standby_foreground_phase_projecting_title)
            ScreenPhase.WIFI_PAUSED -> activity.getString(R.string.standby_foreground_phase_wifi_paused_title)
            ScreenPhase.FROZEN -> activity.getString(R.string.standby_foreground_phase_frozen_title)
        }
    }

    /** Prototype phase eyebrow for the current phase, or the FAILED episode eyebrow. */
    private fun standbyPhaseCopyEyebrow(
        snapshot: SessionSnapshot,
        cause: PrePlayFailureCause?,
    ): String = if (cause != null) {
        activity.getString(R.string.standby_foreground_phase_failed_eyebrow)
    } else {
        when (snapshot.phase) {
            ScreenPhase.READY -> activity.getString(R.string.standby_foreground_phase_off_eyebrow)
            ScreenPhase.ARMING -> activity.getString(R.string.standby_foreground_phase_arming_eyebrow)
            ScreenPhase.ADVERTISING -> activity.getString(R.string.standby_foreground_phase_waiting_eyebrow)
            ScreenPhase.CONNECTING -> activity.getString(R.string.standby_foreground_phase_connecting_eyebrow)
            ScreenPhase.CONNECTED -> activity.getString(R.string.standby_foreground_phase_projecting_eyebrow)
            ScreenPhase.WIFI_PAUSED -> activity.getString(R.string.standby_foreground_phase_wifi_paused_eyebrow)
            ScreenPhase.FROZEN -> activity.getString(R.string.standby_foreground_phase_frozen_eyebrow)
        }
    }

    /** Prototype phase detail for the current phase, or the provable FAILED text. */
    private fun standbyPhaseCopyDetail(
        snapshot: SessionSnapshot,
        cause: PrePlayFailureCause?,
    ): String = if (cause != null) {
        prePlayFailureText(cause)
    } else {
        when (snapshot.phase) {
            ScreenPhase.READY -> activity.getString(R.string.standby_foreground_phase_off_detail)
            ScreenPhase.ARMING -> activity.getString(R.string.standby_foreground_phase_arming_detail)
            ScreenPhase.ADVERTISING -> activity.getString(R.string.standby_foreground_phase_waiting_detail)
            ScreenPhase.CONNECTING -> activity.getString(R.string.standby_foreground_phase_connecting_detail)
            ScreenPhase.CONNECTED -> ""
            ScreenPhase.WIFI_PAUSED -> activity.getString(R.string.standby_foreground_phase_wifi_paused_detail)
            ScreenPhase.FROZEN -> activity.getString(R.string.standby_foreground_phase_frozen_detail)
        }
    }

    /**
     * @param snapshot Latest published receiver state.
     * @return Localized status for both the standby screen and drawer.
     */
    internal fun standbyStatusText(snapshot: SessionSnapshot): String {
        return when (snapshot.phase) {
            ScreenPhase.FROZEN -> activity.getString(R.string.standby_phase_frozen)
            ScreenPhase.READY -> activity.getString(R.string.standby_phase_ready)
            ScreenPhase.ARMING -> activity.getString(R.string.standby_phase_arming)
            ScreenPhase.ADVERTISING -> activity.getString(R.string.standby_phase_advertising)
            ScreenPhase.CONNECTING -> activity.getString(R.string.standby_phase_connecting)
            ScreenPhase.CONNECTED -> activity.getString(R.string.standby_phase_connected)
            ScreenPhase.WIFI_PAUSED -> activity.getString(R.string.standby_phase_wifi_paused)
        }
    }

    private fun standbyFactsText(snapshot: SessionSnapshot): String {
        return activity.getString(
            R.string.standby_facts,
            snapshot.effectiveBroadcastName.ifBlank { activity.getString(R.string.fact_none) },
            standbyStatusText(snapshot),
        )
    }

    private fun clockText(value: String): TextView {
        return TextView(activity).apply {
            text = value
            textSize = 44f
            typeface = activity.settings.style.weight(700)
            setTextColor(activity.getColor(R.color.mirax_on_surface))
            setLineSpacing(0f, 1.1f)
            contentDescription = activity.getString(R.string.standby_clock_description, value)
        }
    }

    internal fun buildDashboard(snapshot: SessionSnapshot): LinearLayout {
        val settings = activity.settings.style
        val column = settings.column()
        val frozen = snapshot.phase == ScreenPhase.FROZEN
        column.tag = "legacyIdentity"
        column.addView(settings.phaseTitle(if (frozen) activity.getString(R.string.waiting_title) else dashboardTitle(snapshot)).apply {
            tag = "phase"
        })
        column.addView(settings.hint(if (frozen) activity.getString(R.string.waiting_body) else dashboardHint(snapshot)).apply {
            tag = "hint"
        })
        val isPaused = snapshot.phase == ScreenPhase.WIFI_PAUSED
        column.addView(settings.broadcastButton(
            broadcastLabel(snapshot),
            enabled = !frozen,
            advertising = snapshot.advertisingEnabled || isPaused,
        ) {
            val live = MiraxApp.instance.session.snapshot()
            if (live.phase == ScreenPhase.FROZEN) {
                return@broadcastButton
            }
            if (live.phase == ScreenPhase.WIFI_PAUSED || live.advertisingEnabled) {
                activity.navigation.render(SessionHost.setAdvertising(activity, false))
            } else {
                activity.navigation.render(SessionHost.setAdvertising(activity, true))
            }
        }.apply { tag = "broadcast" })
        if (!frozen) {
            column.addView(settings.handshakeScroller())
            updateDashboard(column, snapshot)
        }
        return column
    }

    internal fun updateDashboard(root: View, snapshot: SessionSnapshot) {
        if (snapshot.phase == ScreenPhase.FROZEN) {
            return
        }
        val settings = activity.settings.style
        val column = settings.contentColumn(root)
        column.findViewWithTag<TextView>("phase")?.text = dashboardTitle(snapshot)
        column.findViewWithTag<TextView>("hint")?.text = dashboardHint(snapshot)
        val connecting = snapshot.phase == ScreenPhase.CONNECTING
        val showLog = connecting && snapshot.showDebugMessages
        column.findViewWithTag<TextView>("log")?.text = snapshot.handshakeLog
        column.findViewWithTag<ScrollView>("handshake")?.let { logScroll ->
            logScroll.visibility = if (showLog) View.VISIBLE else View.GONE
            if (connecting) {
                logScroll.post {
                    settings.fitHandshake(logScroll)
                    logScroll.post { logScroll.fullScroll(View.FOCUS_DOWN) }
                }
            }
        }
        column.findViewWithTag<MaterialButton>("broadcast")?.let { button ->
            button.text = broadcastLabel(snapshot)
            button.isEnabled = snapshot.phase != ScreenPhase.FROZEN
            settings.styleBroadcast(button, snapshot.advertisingEnabled || snapshot.phase == ScreenPhase.WIFI_PAUSED)
        }
    }

    internal fun dashboardTitle(snapshot: SessionSnapshot): String {
        return when (snapshot.phase) {
            ScreenPhase.READY -> activity.getString(R.string.display_card_status_ready)
            ScreenPhase.ARMING -> activity.getString(R.string.display_card_status_arming)
            ScreenPhase.CONNECTING -> activity.getString(R.string.keepalive_status_connecting)
            ScreenPhase.WIFI_PAUSED -> activity.getString(R.string.display_card_status_wifi_paused)
            ScreenPhase.ADVERTISING, ScreenPhase.CONNECTED ->
                activity.getString(R.string.display_card_status_advertising)
            ScreenPhase.FROZEN -> activity.getString(R.string.waiting_title)
        }
    }

    internal fun dashboardHint(snapshot: SessionSnapshot): String {
        if (snapshot.phase == ScreenPhase.CONNECTING && snapshot.showDebugMessages) {
            return activity.getString(R.string.connecting_hint)
        }
        return when (snapshot.phase) {
            ScreenPhase.READY -> activity.getString(R.string.dashboard_hint_ready)
            ScreenPhase.ARMING -> activity.getString(R.string.dashboard_hint_arming)
            ScreenPhase.WIFI_PAUSED -> activity.getString(R.string.dashboard_hint_wifi_paused)
            ScreenPhase.ADVERTISING, ScreenPhase.CONNECTED ->
                activity.getString(R.string.dashboard_hint_active)
            ScreenPhase.FROZEN -> activity.getString(R.string.waiting_body)
            else -> activity.getString(R.string.dashboard_hint_active)
        }
    }

    private fun broadcastLabel(snapshot: SessionSnapshot): String {
        return activity.getString(
            if (snapshot.advertisingEnabled || snapshot.phase == ScreenPhase.WIFI_PAUSED) {
                R.string.stop_broadcast
            } else {
                R.string.start_broadcast
            },
        )
    }
}
