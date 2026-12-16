package me.trinitrix.mirax.ui.home

import android.content.Intent
import android.content.res.Configuration
import android.os.Bundle
import android.util.Size
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.widget.EditText
import android.widget.FrameLayout
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.launch
import me.trinitrix.mirax.MiraxApp
import me.trinitrix.mirax.SessionHost
import me.trinitrix.mirax.data.standby.theme.StandbyThemeId
import me.trinitrix.mirax.databinding.ActivityMainBinding
import me.trinitrix.mirax.host.HostEnvironment
import me.trinitrix.mirax.host.SessionPlatformBinding
import me.trinitrix.mirax.session.AppLanguage
import me.trinitrix.mirax.session.DeviceNameReport
import me.trinitrix.mirax.session.MiraxDisplayReport
import me.trinitrix.mirax.session.PrePlayFailureCause
import me.trinitrix.mirax.session.RootExitConfirmation
import me.trinitrix.mirax.session.SessionAction
import me.trinitrix.mirax.session.SessionSnapshot
import me.trinitrix.mirax.session.StandbyDestination
import me.trinitrix.mirax.session.StandbyNavigationState
import me.trinitrix.mirax.session.SystemLocaleReport
import me.trinitrix.mirax.ui.projection.PictureActivity
import me.trinitrix.mirax.ui.standby.BigStandbyHost
import me.trinitrix.mirax.ui.standby.StandbyMediaEdit
import me.trinitrix.mirax.ui.standby.framing.StandbyFramingEditorView
import me.trinitrix.mirax.ui.standby.runtime.StandbyRuntimeHost

/**
 * Slim Android lifecycle shell over the home hosts.
 *
 * Renders [MiraxSession][me.trinitrix.mirax.session.MiraxSession] and forwards user actions.
 * Narrow windows replace the page. Wide windows keep a 50/50 split for settings,
 * while Standby occupies the full window. Spacing, chips, and the hamburger
 * drawer follow the dashboard visual system.
 */
class MainActivity : AppCompatActivity() {
    internal lateinit var binding: ActivityMainBinding
        private set
    internal val navigation = MainNavigationController(this)
    internal val standby = StandbyHomeHost(this)
    internal val settings = SettingsPagesHost(this)
    internal val history = ConnectionHistoryPageHost(this)

    internal var activityStarted = false
    internal var enableBallWhenOverlayGranted = false
    internal var appliedAppLanguage: AppLanguage? = null
        private set
    private var justCreated = false

    internal fun isBindingInitialized(): Boolean = ::binding.isInitialized
    internal fun isCurrentInstance(): Boolean = instance === this
    internal fun superDispatchTouchEvent(ev: MotionEvent): Boolean = super.dispatchTouchEvent(ev)

    /**
     * @param event Hardware key input for the active window.
     * @return True when Escape dismisses the drawer, otherwise the normal dispatch result.
     */
    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.keyCode == KeyEvent.KEYCODE_ESCAPE && navigation.drawerOpen && standby.mediaEditor == null) {
            if (event.action == KeyEvent.ACTION_UP && !event.isCanceled) navigation.closeDrawer()
            return true
        }
        return super.dispatchKeyEvent(event)
    }

    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        if (standby.mediaEditor == null && navigation.onDrawerSwipe(ev)) {
            return true
        }
        if (ev.actionMasked == MotionEvent.ACTION_DOWN && !finishBroadcastNameEditingIfTapOutside(ev)) {
            navigation.rejectDrawerSwipe()
            return true
        }
        return super.dispatchTouchEvent(ev)
    }

    /**
     * Tap outside the name field (and outside the IME) commits like keyboard Done.
     *
     * Persist and clear focus only — do not render / rebuild the drawer here.
     * A synchronous rebuild on ACTION_DOWN destroys the view under the finger
     * (Menu, drawer rows), so the click never lands and navigation sticks on
     * Broadcast. The click target's own handler will render afterwards.
     * @param ev Original touch event.
     * @return Whether dispatch can continue without a failed editing handoff.
     */
    private fun finishBroadcastNameEditingIfTapOutside(ev: MotionEvent): Boolean {
        val field = currentFocus as? EditText ?: return true
        if (field.tag != "name" || touchHitsView(ev, field)) {
            return true
        }
        return navigation.finishEditingBeforeNavigation()
    }

    private fun touchHitsView(ev: MotionEvent, view: View): Boolean {
        val onScreen = IntArray(2)
        view.getLocationOnScreen(onScreen)
        val x = ev.rawX
        val y = ev.rawY
        return x >= onScreen[0] && x < onScreen[0] + view.width &&
            y >= onScreen[1] && y < onScreen[1] + view.height
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)
        navigation.keepDashboardBelowSystemBars()
        navigation.restoreState(savedInstanceState)
        binding.menuButton.setOnClickListener { navigation.openDrawer() }
        navigation.onStartBack()
        navigation.onEndBack()
        binding.drawerScrim.setOnClickListener { navigation.closeDrawer() }
        onBackPressedDispatcher.addCallback(
            this,
            object : OnBackPressedCallback(true) {
                override fun handleOnBackPressed() {
                    navigation.onDashboardBack(this)
                }
            },
        )
        val session = MiraxApp.instance.session
        refreshEnvironmentInputs()
        session.handle(SessionAction.OpenApp)
        refreshPrivilege()
        justCreated = true
        maybeRequestShizuku(session.snapshot())
        navigation.render(session.snapshot())
        lifecycleScope.launch {
            session.historyLoadState.collect {
                if (activityStarted && (page == Page.HISTORY || page == Page.HISTORY_LOG || drawerOpen)) renderFromHost()
            }
        }
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) {
            navigation.syncSystemBars()
        }
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        if (isBindingInitialized()) {
            standby.notifyDisplayChanged()
            navigation.refreshDashboardInsets()
        }
    }

    override fun onStart() {
        super.onStart()
        PictureActivity.current()?.releaseGestureProtectionForCover()
        activityStarted = true
        instance = this
        showing = true
        standby.registerDisplayListener()
        standby.observeStandbyTheme()
        navigation.rootExit.reset()
        refreshEnvironmentInputs()
        if (!justCreated) {
            refreshPrivilege()
        } else {
            justCreated = false
        }
        val session = MiraxApp.instance.session
        if (enableBallWhenOverlayGranted && !session.snapshot().showOverlayPermissionReminder) {
            enableBallWhenOverlayGranted = false
            session.handle(SessionAction.SetFloatingBallEnabled(true))
        }
        val snapshot = SessionHost.openedMiraxDashboard(this)
        navigation.render(snapshot)
        standby.afterRenderStarted(snapshot)
        settings.bindLanguagePreference()
    }

    /**
     * Retry an unseen picture when the launcher reuses the already-started dashboard.
     *
     * @param intent latest launcher intent
     */
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (showing) {
            navigation.render(SessionHost.openedMiraxDashboard(this))
        }
    }

    override fun onStop() {
        activityStarted = false
        standby.onStop(MiraxApp.instance.session.snapshot())
        if (instance === this) {
            SessionHost.onStandbyForegroundVisible(false)
            instance = null
            showing = false
        }
        super.onStop()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        navigation.saveState(outState)
    }

    private fun renderFromHost() {
        if (!showing || !isBindingInitialized()) {
            return
        }
        navigation.render(MiraxApp.instance.session.snapshot())
    }

    internal fun refreshEnvironmentInputs() {
        val session = MiraxApp.instance.session
        session.report(SystemLocaleReport(HostEnvironment.isSystemTraditionalChinese(this)))
        session.report(DeviceNameReport(HostEnvironment.readDeviceName(this)))
        session.report(MiraxDisplayReport(binding.root.display?.displayId ?: 0))
        applyResolvedLanguage(session.snapshot().appLanguage)
    }

    internal fun applyResolvedLanguage(language: AppLanguage) {
        if (appliedAppLanguage == language) {
            return
        }
        HostEnvironment.applyAppLanguage(language)
        appliedAppLanguage = language
    }

    internal fun refreshPrivilege() {
        SessionHost.refreshPrivilegeAndSurfaces(this)
    }

    private fun maybeRequestShizuku(snapshot: SessionSnapshot) {
        if (snapshot.shouldRequestShizukuPermission) {
            SessionPlatformBinding.platform.requestShizukuPermission(this)
        }
    }

    internal val navState: StandbyNavigationState get() = navigation.navState
    internal val rootExit: RootExitConfirmation get() = navigation.rootExit
    internal val page: Page get() = navigation.page
    internal val drawerOpen: Boolean get() = navigation.drawerOpen
    internal val splitPreviousFocus: View? get() = navigation.splitPreviousFocus
    internal val standbyHost: BigStandbyHost? get() = standby.standbyHost
    internal fun setStandbyHostForTest(host: BigStandbyHost?) { standby.standbyHost = host }
    internal var standbyTheme: StandbyThemeId?
        get() = standby.standbyTheme
        set(value) { standby.standbyTheme = value }
    internal var standbyCopyMotionAllowed: Boolean?
        get() = standby.standbyCopyMotionAllowed
        set(value) { standby.standbyCopyMotionAllowed = value }
    internal val mediaLease: Long? get() = standby.mediaLease
    internal val mediaAcquireGeneration: Long get() = standby.mediaAcquireGeneration
    internal fun bumpMediaAcquireGenerationForTest() { standby.mediaAcquireGeneration += 1 }
    internal val mediaCleanupCancel: (() -> Unit)? get() = standby.mediaCleanupCancel
    internal var standbyMediaReady: Boolean
        get() = standby.standbyMediaReady
        set(value) { standby.standbyMediaReady = value }
    internal val mediaEdit: StandbyMediaEdit? get() = standby.mediaEdit
    internal val mediaEditorEdit: StandbyMediaEdit? get() = standby.mediaEditorEdit
    internal val mediaEditor: StandbyFramingEditorView? get() = standby.mediaEditor
    internal val mediaOverlay: FrameLayout? get() = standby.mediaOverlay
    internal val mediaStaging: Boolean get() = standby.mediaStaging
    internal val pendingMediaPresentation: Any? get() = if (standby.hasPendingMediaPresentation) Any() else null
    internal val renderingMediaPresentation: Boolean get() = standby.renderingMediaPresentation
    internal val standbyRuntime: StandbyRuntimeHost get() = standby.standbyRuntime
    internal var languageReady: Boolean
        get() = settings.languageReady
        set(value) { settings.languageReady = value }
    internal val frozenDialog: androidx.appcompat.app.AlertDialog? get() = standby.frozenDialog

    internal fun render(snapshot: SessionSnapshot) = navigation.render(snapshot)
    internal fun openPage(target: StandbyDestination) = navigation.openPage(target)
    internal fun openHome(home: StandbyDestination) = navigation.openHome(home)
    internal fun openDrawer() = navigation.openDrawer()
    internal fun closeDrawer() = navigation.closeDrawer()
    internal fun onDrawerSwipe(ev: MotionEvent): Boolean = navigation.onDrawerSwipe(ev)
    internal fun beginDrawerDrag() = navigation.beginDrawerDrag()
    internal fun finishDrawerDrag(dx: Float, velocityX: Float) = navigation.finishDrawerDrag(dx, velocityX)
    internal fun syncStandbyForeground(snapshot: SessionSnapshot) = standby.syncStandbyForeground(snapshot)
    internal fun prePlayFailureCause(snapshot: SessionSnapshot): PrePlayFailureCause? = standby.prePlayFailureCause(snapshot)
    internal fun refreshPrePlayFailureViews(snapshot: SessionSnapshot = MiraxApp.instance.session.snapshot()) =
        standby.refreshPrePlayFailureViews(snapshot)
    internal fun showFrozenInfoDialog(snapshot: SessionSnapshot) = standby.showFrozenInfoDialog(snapshot)
    internal fun updateStandby(root: View, snapshot: SessionSnapshot) = standby.updateStandby(root, snapshot)
    internal fun showMediaEditor(edit: StandbyMediaEdit) = standby.showMediaEditor(edit)
    internal fun removeMediaEditor(sync: Boolean) = standby.removeMediaEditor(sync)
    internal fun renderMediaPresentation(ready: Boolean, size: Size?, edit: StandbyMediaEdit?, staging: Boolean) =
        standby.renderMediaPresentation(ready, size, edit, staging)

    companion object {
        internal const val AUTO_WAIT_MS = 2_000L
        internal const val LEAVE_APP_CONFIRM_MS = 2_000L
        internal const val CLOCK_SKEW_MS = 50L
        internal const val MIN_CLOCK_DELAY_MS = 1_000L
        internal const val STATE_PAGE = "dashboard_page"
        internal const val STATE_HOME = "dashboard_home"
        internal const val PERMISSION_GUIDE_URL =
            "https://github.com/Morishima-Yoru/Mirax#other-privilege-paths"

        @Volatile
        private var showing: Boolean = false

        @Volatile
        private var instance: MainActivity? = null

        fun isShowing(): Boolean = showing

        fun refreshIfShowing() {
            val activity = instance ?: return
            activity.runOnUiThread { activity.renderFromHost() }
        }

        /**
         * Refreshes the current resolved failure presentation, including primary copy and scene flags.
         * Never re-runs Activity/session render, commit, broadcast, idle, or navigation work.
         */
        fun refreshPrePlayFailureOnly() {
            val activity = instance ?: return
            val view = activity as? AppCompatActivity ?: return
            if (view.isFinishing || view.isDestroyed) return
            view.runOnUiThread {
                if (view.isFinishing || view.isDestroyed) return@runOnUiThread
                activity.standby.refreshPrePlayFailureViews()
            }
        }

        internal fun dialogHost(): MainActivity? {
            val activity = instance
            return if (activity != null && !activity.isFinishing) activity else null
        }

        internal fun currentInstanceForTest(): MainActivity? = instance
        internal fun clearInstanceForTest() { instance = null }
        internal fun restoreInstanceForTest(activity: MainActivity?) { instance = activity }
    }
}
