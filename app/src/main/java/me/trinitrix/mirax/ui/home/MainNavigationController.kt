package me.trinitrix.mirax.ui.home

import android.os.Bundle
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.VelocityTracker
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.WindowManager
import android.view.animation.PathInterpolator
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.ScrollView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.core.view.children
import androidx.core.view.doOnPreDraw
import androidx.core.view.isVisible
import me.trinitrix.mirax.MiraxApp
import me.trinitrix.mirax.R
import me.trinitrix.mirax.data.standby.theme.StandbyThemeId
import me.trinitrix.mirax.session.RootExitConfirmation
import me.trinitrix.mirax.session.ScreenPhase
import me.trinitrix.mirax.session.SessionSnapshot
import me.trinitrix.mirax.session.StandbyDestination
import me.trinitrix.mirax.session.StandbyNavigationState
import me.trinitrix.mirax.ui.standby.StandbyMediaEditStatus
import kotlin.math.abs

/**
 * Owns the dashboard page stack, drawer, transitions, focus parking and window insets.
 *
 * Renders [SessionSnapshot] into the start/end panes and forwards navigation actions.
 * Narrow windows replace the page. Wide windows keep a 50/50 split for settings,
 * while Standby occupies the full window.
 */
internal class MainNavigationController(private val activity: MainActivity) {
    private val binding get() = activity.binding

    private enum class PageMotion { NONE, FORWARD, BACK, FADE }

    internal var navState = StandbyNavigationState(StandbyDestination.STANDBY, StandbyDestination.STANDBY)
    internal val rootExit = RootExitConfirmation(
        timeoutMs = MainActivity.LEAVE_APP_CONFIRM_MS,
        clock = SystemClock::elapsedRealtime,
    )

    internal val page: Page
        get() = navState.current
    private val homeOrigin: Page
        get() = navState.homeOrigin
    internal var drawerOpen: Boolean = false
        private set
    private var drawerPresented: Boolean = false
    private var drawerSwipePointer = MotionEvent.INVALID_POINTER_ID
    private var drawerSwipeX = 0f
    private var drawerSwipeY = 0f
    private var drawerSwipeClaimed = false
    private var drawerSwipeRejected = false
    private val drawerSwipeVelocity = VelocityTracker.obtain()
    private var shownStart: Page? = null
    private var shownEnd: Page? = null
    private val motionInterpolator = PathInterpolator(0.2f, 0f, 0f, 1f)
    internal var updatingControls: Boolean = false
    private var splitAccessibility: Int? = null
    private var splitDescendantFocus: Int? = null
    internal var splitPreviousFocus: View? = null
        private set
    private var contentInsetsApplied: Boolean? = null

    /** Avoid commit re-entry while navigation is clearing focus. */
    internal var suppressBroadcastNameCommit: Boolean = false

    /** Avoid commit re-entry while navigation is clearing focus. */
    internal var suppressMaxBitrateCommit: Boolean = false

    private val pageScroll = Bundle()
    private val customDraft = Bundle()
    private var restoredFocus: String? = null
    private var lastWidthDp = 0

    /** @param outState Only transient UI anchors, never the settings or log payload. */
    internal fun saveState(outState: Bundle) {
        rememberScroll(binding.pageStart)
        rememberScroll(binding.pageEnd)
        outState.putString(MainActivity.STATE_PAGE, page.name)
        outState.putString(MainActivity.STATE_HOME, homeOrigin.name)
        outState.putBundle("pageScroll", Bundle(pageScroll))
        if (page == Page.HISTORY || page == Page.HISTORY_LOG) activity.history.saveState(outState)
        else outState.putString("pageFocus", binding.split.findFocus()?.tag as? String)
        if (page == Page.CUSTOM) outState.putBundle("customDraft", readCustomDraft())
        outState.putString("modesRatio", activity.settings.modesRatio)
        activity.settings.modesSize?.let { (width, height) ->
            outState.putInt("modeWidth", width)
            outState.putInt("modeHeight", height)
        }
    }

    /** @param savedInstanceState Previously saved navigation and page positions. */
    internal fun restoreState(savedInstanceState: Bundle?) {
        savedInstanceState?.getBundle("pageScroll")?.let(pageScroll::putAll)
        activity.history.restoreState(savedInstanceState)
        restoredFocus = savedInstanceState?.getString("pageFocus")
        savedInstanceState?.getBundle("customDraft")?.let(customDraft::putAll)
        savedInstanceState?.getString("modesRatio")?.let { activity.settings.modesRatio = it }
        if (savedInstanceState?.containsKey("modeWidth") == true) {
            activity.settings.modesSize = savedInstanceState.getInt("modeWidth") to savedInstanceState.getInt("modeHeight")
        }
        navState = StandbyNavigationState.restore(
            savedInstanceState?.getString(MainActivity.STATE_PAGE),
            savedInstanceState?.getString(MainActivity.STATE_HOME),
        )
    }

    /**
     * The status bar stays visible on the dashboard. Content is padded by the
     * system bars. Outside Standby, the camera cutout only insets the layout
     * when requested in Control; the window still draws into short-edge cutouts.
     */
    internal fun keepDashboardBelowSystemBars() {
        WindowCompat.setDecorFitsSystemWindows(activity.window, false)
        activity.window.setFlags(
            WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED,
            WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED,
        )
        @Suppress("DEPRECATION")
        activity.window.attributes = activity.window.attributes.apply {
            layoutInDisplayCutoutMode =
                WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
        }
        syncSystemBars()
        ViewCompat.setOnApplyWindowInsetsListener(binding.root) { view, insets ->
            applyDashboardInsets(view, insets)
            insets
        }
        binding.split.addOnLayoutChangeListener { split, _, _, _, _, _, _, _, _ ->
            val widthDp = availableWidthDp()
            if (widthDp != lastWidthDp && navState.panes(widthDp) != navState.panes(lastWidthDp)) {
                split.post {
                    if (split.isAttachedToWindow && availableWidthDp() != lastWidthDp) {
                        render(MiraxApp.instance.session.snapshot())
                    }
                }
            }
        }
        ViewCompat.requestApplyInsets(binding.root)
    }

    /**
     * Immersive fullscreen in Big Standby: hides both status bar and navigation bar (multitasking).
     * Restores system bars when drawer opens or when navigating to other pages.
     */
    internal fun syncSystemBars() {
        val window = activity.window ?: return
        val controller = WindowCompat.getInsetsController(window, binding.root)
        val isBigStandby = page == Page.STANDBY && activity.standby.standbyTheme != StandbyThemeId.LEGACY && !drawerOpen && activity.standby.mediaEditor == null
        if (isBigStandby) {
            controller.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            controller.hide(WindowInsetsCompat.Type.systemBars())
        } else {
            controller.show(WindowInsetsCompat.Type.systemBars())
        }
    }

    private fun applyDashboardInsets(view: View, insets: WindowInsetsCompat) {
        val types = if (page == Page.STANDBY || MiraxApp.instance.session.snapshot().cameraCutoutAffectsLayout) {
            WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
        } else {
            WindowInsetsCompat.Type.systemBars()
        }
        val bars = insets.getInsets(types)
        activity.standby.standbyInsets = bars
        if (page == Page.STANDBY && activity.standby.standbyTheme != StandbyThemeId.LEGACY) {
            view.setPadding(0, 0, 0, 0)
            binding.drawer.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            activity.standby.standbyHost?.applySafeInsets(bars)
            activity.standby.mediaOverlay?.setPadding(bars.left, bars.top, bars.right, bars.bottom)
        } else {
            view.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            binding.drawer.setPadding(0, 0, 0, 0)
            activity.standby.mediaOverlay?.setPadding(0, 0, 0, 0)
        }
    }

    internal fun refreshDashboardInsets() {
        if (!activity.isBindingInitialized()) {
            return
        }
        ViewCompat.requestApplyInsets(binding.root)
    }

    /** @return Width inside dashboard insets, or the launch configuration before first layout. */
    private fun availableWidthDp(): Int {
        val width = binding.split.width
        return if (width > 0) (width / activity.resources.displayMetrics.density).toInt()
        else activity.resources.configuration.screenWidthDp
    }

    /**
     * @param target Destination whose route is being followed.
     * @return Its direct parent or null for a home root.
     */
    internal fun parentOf(target: Page): Page? {
        return StandbyNavigationState(target, homeOrigin).parent()
    }

    /**
     * @param destination Destination of the toolbar action.
     * @return Localized Back label, including the parent when known.
     */
    private fun backContentDescription(destination: Page?): String {
        val name = when (destination) {
            Page.STANDBY -> activity.getString(R.string.nav_standby)
            Page.DASHBOARD -> activity.getString(R.string.nav_dashboard_legacy)
            Page.APP -> activity.getString(R.string.nav_app)
            Page.HISTORY -> activity.getString(R.string.history_title)
            Page.PICTURE -> activity.getString(R.string.nav_picture)
            Page.MODES -> activity.getString(R.string.standard_modes_label)
            else -> return activity.getString(R.string.nav_back)
        }
        return activity.getString(R.string.nav_back_to, name)
    }

    /**
     * Transfers focus once to the existing noninteractive root, without taking modal ownership.
     * @return Whether the root itself owns window/input focus rather than a descendant.
     */
    private fun parkNonEditingFocus(): Boolean {
        if (drawerOpen || activity.standby.mediaEditor != null || activity.standby.frozenDialog?.isShowing == true ||
            binding.drawer.visibility != View.GONE || binding.drawerScrim.visibility != View.GONE
        ) {
            Log.w("MainActivity", "Editing focus handoff blocked by overlay ownership")
            return false
        }
        val root = binding.root
        // Prefer the root for explicit parking, without blocking descendants or exposing an empty accessibility control.
        root.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        root.descendantFocusability = ViewGroup.FOCUS_BEFORE_DESCENDANTS
        root.isFocusable = true
        root.isFocusableInTouchMode = true
        // A fullscreen parking root has no spatial neighbour; DPAD exits through normal child traversal.
        root.setOnKeyListener { _, keyCode, event ->
            val direction = when (keyCode) {
                KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.KEYCODE_DPAD_RIGHT -> View.FOCUS_FORWARD
                KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_LEFT -> View.FOCUS_BACKWARD
                else -> null
            }
            if (root.isFocused && event.action == KeyEvent.ACTION_DOWN && direction != null) {
                val next = root.focusSearch(direction)
                next != null && next !== root && next.requestFocus() && !root.isFocused
            } else {
                false
            }
        }
        root.requestFocus()
        val focused = activity.currentFocus
        val parked = root.isFocused && focused !is EditText && focused === root && root.hasWindowFocus()
        if (!parked) Log.w("MainActivity", "Editing focus handoff did not reach the main root")
        return parked
    }

    /**
     * Commits inline edits and parks editable focus before navigation changes pane or drawer.
     * @return Whether editing ended; existing noneditable focus needs no parking.
     */
    internal fun finishEditingBeforeNavigation(): Boolean {
        val focused = activity.currentFocus
        val prepared = when {
            focused is EditText && focused.tag == "name" -> {
                suppressBroadcastNameCommit = true
                try {
                    activity.settings.persistBroadcastName(focused)
                    parkNonEditingFocus()
                } finally {
                    suppressBroadcastNameCommit = false
                }
            }
            focused is EditText && focused.tag == "max-bitrate" -> {
                suppressMaxBitrateCommit = true
                try {
                    activity.settings.persistMaxBitrate(focused)
                    parkNonEditingFocus()
                } finally {
                    suppressMaxBitrateCommit = false
                }
            }
            focused is EditText -> parkNonEditingFocus()
            else -> true
        }
        val imm = activity.getSystemService(InputMethodManager::class.java)
        imm?.hideSoftInputFromWindow(binding.root.windowToken, 0)
        return prepared
    }

    internal fun openPage(target: Page) {
        val prepared = finishEditingBeforeNavigation()
        rootExit.reset()
        if (!prepared) return
        navState = navState.navigateTo(target)
        closeDrawer()
        render(MiraxApp.instance.session.snapshot())
    }

    internal fun openHome(home: Page) {
        val prepared = finishEditingBeforeNavigation()
        rootExit.reset()
        if (!prepared) return
        navState = navState.openHome(home)
        closeDrawer()
        render(MiraxApp.instance.session.snapshot())
    }

    /**
     * Close history details before leaving the list. Failed edit handoff consumes Back.
     * @return False only at a home root.
     */
    private fun navigateUp(): Boolean {
        if (page == Page.HISTORY && activity.history.closeDetail()) {
            render(MiraxApp.instance.session.snapshot())
            return true
        }
        val next = navState.stepUp() ?: return false
        val prepared = finishEditingBeforeNavigation()
        rootExit.reset()
        if (!prepared) return true
        navState = next
        closeDrawer()
        render(MiraxApp.instance.session.snapshot())
        return true
    }

    /** Consumes editable Back even when parking or the optional IME service is unavailable. @return Whether an EditText owned focus. */
    private fun dismissKeyboardFirst(): Boolean {
        val focused = activity.currentFocus ?: return false
        if (focused !is EditText) {
            return false
        }
        finishEditingBeforeNavigation()
        return true
    }

    /**
     * Same path as the top-left / end-pane Back control: dismiss keyboard, close
     * the drawer, step to parent page, or confirm leaving when at a root home.
     *
     * @param callback System back callback.
     */
    internal fun onDashboardBack(callback: OnBackPressedCallback) {
        if (activity.standby.frozenDialog?.isShowing == true) {
            activity.standby.frozenDialog?.dismiss()
            rootExit.reset()
            return
        }
        if (activity.standby.mediaEditor != null) {
            rootExit.reset()
            val lease = activity.standby.mediaLease
            if (activity.standby.mediaEdit?.status == StandbyMediaEditStatus.EDITING && lease != null) {
                MiraxApp.instance.standbyMediaOwner.cancel(lease)
            } else {
                Toast.makeText(activity, R.string.standby_media_waiting_confirmation, Toast.LENGTH_SHORT).show()
            }
            return
        }
        if (activity.currentFocus is EditText && dismissKeyboardFirst()) {
            rootExit.reset()
            return
        }
        if (drawerOpen) {
            rootExit.reset()
            closeDrawer()
            return
        }
        if (navigateUp()) {
            rootExit.reset()
            return
        }
        if (rootExit.onPress()) {
            callback.isEnabled = false
            activity.onBackPressedDispatcher.onBackPressed()
            callback.isEnabled = true
        } else {
            Toast.makeText(
                activity,
                activity.getString(R.string.press_back_again_to_leave),
                Toast.LENGTH_SHORT,
            ).show()
        }
    }

    /** Bind the start toolbar to its own parent, even if a child occupies the end pane. */
    internal fun onStartBack() {
        binding.startBack.setOnClickListener {
            val start = shownStart
            if (start != null && start != page) parentOf(start)?.let(::openPage) else navigateUp()
        }
    }

    /** Close the visible child without skipping its parent. */
    internal fun onEndBack() {
        binding.endBack.setOnClickListener { navigateUp() }
    }

    internal fun openDrawer() {
        if (drawerOpen || activity.standby.mediaEditor != null) {
            return
        }
        rootExit.reset()
        val previousSplitFocus = binding.split.findFocus()
        if (!finishEditingBeforeNavigation()) return
        val rootOwnedFocus = binding.root.isFocused && activity.currentFocus === binding.root && binding.root.hasWindowFocus()
        drawerOpen = true
        if (splitAccessibility == null) splitPreviousFocus = previousSplitFocus
        val snapshot = MiraxApp.instance.session.snapshot()
        render(snapshot)
        activity.standby.syncStandbyForeground(snapshot)
        if ((rootOwnedFocus || previousSplitFocus != null) && drawerOpen && binding.drawer.hasWindowFocus()) {
            focusDrawerItem()
        }
    }

    /** Give keyboard focus to the active destination, or the first entry for an unlisted page. */
    private fun focusDrawerItem() {
        if (!binding.drawer.isVisible || activity.standby.mediaEditor != null) return
        val items = binding.drawerBody.children.filter { it.isClickable && it.isEnabled }
        val target = items.firstOrNull { it.isSelected } ?: items.firstOrNull() ?: return
        if (!target.requestFocusFromTouch()) Log.w("MainActivity", "Drawer item did not accept focus")
    }

    internal fun closeDrawer() {
        if (!drawerOpen) {
            return
        }
        rootExit.reset()
        drawerOpen = false
        syncDrawer()
        syncSystemBars()
        activity.standby.syncStandbyForeground(MiraxApp.instance.session.snapshot())
    }

    /** @param incoming Session state before a pane move can commit an active edit. */
    internal fun render(incoming: SessionSnapshot) {
        // A ratio switch clears the size without leaving RATES; only a stale size bounces back.
        if (page == Page.RATES && activity.settings.modesSize != null && !activity.settings.hasSelectedSize(incoming)) {
            navState = navState.navigateTo(Page.MODES)
        }
        val widthDp = availableWidthDp()
        val (startPage, endPage, reserveEnd) = navState.panes(widthDp)
        val moving = (shownEnd ?: shownStart) == page && shownStart != startPage
        val movingFocus = if (moving) binding.split.findFocus()?.tag else restoredFocus
        if (moving && page == Page.CUSTOM) customDraft.putAll(readCustomDraft())
        val focusedHost = when {
            hostHasFocus(binding.pageStart) -> binding.pageStart
            hostHasFocus(binding.pageEnd) -> binding.pageEnd
            else -> null
        }
        val focusedTarget = if (focusedHost === binding.pageStart) startPage else endPage
        val outgoing = focusedHost?.takeIf { focusedTarget == null || it.getChildAt(0)?.tag != focusedTarget }
        // Commit first so filtered modes, history keys and their rows use one snapshot.
        val snapshot = if (outgoing != null && activity.currentFocus is EditText) {
            if (!finishEditingBeforeNavigation()) return
            MiraxApp.instance.session.snapshot()
        } else incoming
        val onHistory = page == Page.HISTORY || page == Page.HISTORY_LOG
        if (onHistory) activity.history.prepare(snapshot, reserveEnd)
        else if (shownStart == Page.HISTORY || shownStart == Page.HISTORY_LOG) activity.history.leave()
        val historyDetail = page == Page.HISTORY && activity.history.hasDetail
        val keepingDetail = historyDetail && outgoing === binding.pageEnd && shownStart == Page.HISTORY
        if (outgoing != null && !keepingDetail && hostHasFocus(outgoing)) parkNonEditingFocus()
        lastWidthDp = widthDp
        rememberScroll(binding.pageStart)
        rememberScroll(binding.pageEnd)
        val fullStandby = page == Page.STANDBY && activity.standby.standbyTheme != StandbyThemeId.LEGACY
        binding.startBar.visibility = if (fullStandby) View.GONE else View.VISIBLE
        val contentInsets = !fullStandby
        if (contentInsetsApplied != contentInsets) {
            contentInsetsApplied = contentInsets
            val currentInsets = ViewCompat.getRootWindowInsets(binding.root)
            if (currentInsets != null) {
                applyDashboardInsets(binding.root, currentInsets)
            } else if (fullStandby) {
                binding.root.setPadding(0, 0, 0, 0)
            }
            refreshDashboardInsets()
        }

        val showEnd = endPage != null || historyDetail
        binding.paneEnd.visibility = when {
            showEnd -> View.VISIBLE
            reserveEnd -> View.INVISIBLE
            else -> View.GONE
        }

        val drawerParams = binding.drawer.layoutParams
        drawerParams.width = minOf(activity.settings.dp(320), (activity.resources.displayMetrics.widthPixels * 0.86f).toInt())
        binding.drawer.layoutParams = drawerParams
        binding.startBack.contentDescription = backContentDescription(parentOf(startPage))
        if (showEnd) binding.endBack.contentDescription = backContentDescription(startPage)

        val showMenu = navState.copy(current = startPage).showsMenu()
        revealBarControl(binding.menuButton, showMenu)
        revealBarControl(binding.startBack, !showMenu)
        revealBarControl(binding.endBar, showEnd)

        val startMotion = motionBetween(shownStart, startPage)
        val returning = shownEnd ?: shownStart
        showPage(binding.pageStart, startPage, snapshot, startMotion, reserveEnd)
        if (endPage != null) {
            val motion = if (shownEnd == null) PageMotion.FORWARD else motionBetween(shownEnd, endPage)
            showPage(binding.pageEnd, endPage, snapshot, motion)
        } else if (historyDetail) {
            activity.history.renderDetail(binding.pageEnd, snapshot)
        } else {
            binding.pageEnd.removeAllViews()
        }
        if (page == Page.HISTORY || page == Page.HISTORY_LOG) activity.history.afterRender()
        if (returning != null && parentOf(returning) == page) {
            val host = if (endPage == null) binding.pageStart else binding.pageEnd
            val anchor = if (returning == Page.RATES) {
                activity.settings.modesSize?.let { host.findViewWithTag<View>(activity.settings.modeSizeTag(it)) }
            } else if (returning == Page.HISTORY_LOG) {
                binding.split.findViewWithTag<View>("history-open-log")
            } else {
                host.findViewWithTag<View>("link-${returning.name}")
            }
            anchor?.let { restoreFocus(it) }
        }
        if (returning == Page.HISTORY && page == Page.HISTORY_LOG) {
            val host = if (endPage == Page.HISTORY_LOG) binding.pageEnd else binding.pageStart
            host.findViewWithTag<ScrollView>("history-terminal")?.getChildAt(0)?.let(::restoreFocus)
        }
        if (movingFocus != null) binding.split.findViewWithTag<View>(movingFocus)?.let(::restoreFocus)
        restoredFocus = null
        shownStart = startPage
        shownEnd = endPage
        activity.settings.renderDrawer(snapshot)
        syncDrawer()
        activity.standby.scheduleAutoWaitIfFrozen()
        activity.standby.syncStandbyForeground(snapshot)
        syncSystemBars()
        if (snapshot.phase != ScreenPhase.FROZEN) {
            activity.standby.frozenDialog?.dismiss()
        } else if (activity.standby.frozenDialog?.isShowing == true) {
            activity.standby.frozenDialog?.setMessage(activity.getString(R.string.frozen_dialog_body))
            activity.standby.syncFrozenShizukuVisibility(activity.standby.frozenDialog, snapshot.canOfferShizukuPermission)
        }
    }

    private fun motionBetween(from: Page?, to: Page): PageMotion {
        if (from == null || from == to) {
            return PageMotion.NONE
        }
        var cursor: Page? = to
        while (cursor != null) {
            if (parentOf(cursor) == from) {
                return PageMotion.FORWARD
            }
            cursor = parentOf(cursor)
        }
        cursor = from
        while (cursor != null) {
            if (parentOf(cursor) == to) {
                return PageMotion.BACK
            }
            cursor = parentOf(cursor)
        }
        return PageMotion.FADE
    }

    /**
     * Update the existing page unless its route or rendered list changed.
     * @param host Content area in the start or end pane.
     * @param target Destination displayed in this pane.
     * @param snapshot Session values after any input commit.
     * @param motion Transition when replacing a destination.
     * @param startOfSplit Move this pane's scrollbar to the outside edge.
     */
    private fun showPage(
        host: android.widget.FrameLayout,
        target: Page,
        snapshot: SessionSnapshot,
        motion: PageMotion,
        startOfSplit: Boolean = false,
    ) {
        val signature = pageSignature(target, snapshot)
        val existing = host.getChildAt(0)
        val pageChanged = existing == null || existing.tag != target
        val refreshList = target == Page.HISTORY || target == Page.HISTORY_LOG || target == Page.MODES || target == Page.RATES
        val root = if (pageChanged || (existing.getTag(R.id.page_signature) != signature &&
                (refreshList || !hostHasFocus(host)))) {
            val focusTag = if (pageChanged || target == Page.HISTORY || target == Page.HISTORY_LOG) null else existing.findFocus()?.tag
            host.removeAllViews()
            val built = buildPage(target, snapshot)
            built.setTag(R.id.page_signature, signature)
            host.addView(built)
            if (pageChanged && motion != PageMotion.NONE) playPageEnter(host, built, motion)
            if (built is ScrollView && pageScroll.containsKey(target.name)) {
                val y = pageScroll.getInt(target.name)
                built.doOnPreDraw { built.scrollTo(0, y) }
            }
            if (focusTag != null) built.findViewWithTag<View>(focusTag)?.let(::restoreFocus)
            built
        } else {
            updatePage(existing, target, snapshot)
            existing
        }
        if (root is ScrollView) {
            root.isVerticalScrollBarEnabled = true
            root.verticalScrollbarPosition = when {
                !startOfSplit -> View.SCROLLBAR_POSITION_DEFAULT
                isRtl() -> View.SCROLLBAR_POSITION_RIGHT
                else -> View.SCROLLBAR_POSITION_LEFT
            }
        }
    }

    private fun playPageEnter(host: View, view: View, motion: PageMotion) {
        val duration = motionDuration(android.R.integer.config_mediumAnimTime)
        if (duration == 0L) {
            return
        }
        view.alpha = 0f
        view.post {
            if (view.parent == null) {
                return@post
            }
            view.animate().cancel()
            if (motion == PageMotion.FADE) {
                view.animate().alpha(1f).setDuration(duration).setInterpolator(motionInterpolator).start()
                return@post
            }
            val travel = host.width.coerceAtLeast(1) * 0.22f
            val fromEnd = if (isRtl()) motion != PageMotion.FORWARD else motion == PageMotion.FORWARD
            view.translationX = if (fromEnd) travel else -travel
            view.animate()
                .translationX(0f)
                .alpha(1f)
                .setDuration(duration)
                .setInterpolator(motionInterpolator)
                .start()
        }
    }

    /** @return Unsubmitted resolution fields for a pane move or recreation. */
    private fun readCustomDraft(): Bundle = Bundle().apply {
        for (key in listOf("w", "h", "hz")) {
            val field = binding.split.findViewWithTag<EditText>(key) ?: continue
            putString(key, field.text.toString())
        }
    }

    /** @param host Capture both panes before either can displace the other page. */
    private fun rememberScroll(host: ViewGroup) {
        val scroll = host.getChildAt(0) as? ScrollView ?: return
        val target = scroll.tag as? Page ?: return
        // History restores from list anchors; the log belongs to one record, never an old offset.
        if (target != Page.HISTORY && target != Page.HISTORY_LOG && scroll.isLaidOut) pageScroll.putInt(target.name, scroll.scrollY)
    }

    /** @param anchor Restore the initiating row without scrolling the parent a second time. */
    private fun restoreFocus(anchor: View) {
        anchor.doOnPreDraw {
            if (!anchor.isShown || drawerOpen || activity.standby.mediaEditor != null) return@doOnPreDraw
            val scroll = activity.settings.enclosingScroll(anchor)
            val y = scroll?.scrollY ?: 0
            anchor.isFocusableInTouchMode = true
            anchor.requestFocus()
            scroll?.scrollTo(0, y)
        }
    }

    internal fun onDrawerSwipe(ev: MotionEvent): Boolean {
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                drawerSwipePointer = ev.getPointerId(0)
                drawerSwipeX = ev.rawX
                drawerSwipeY = ev.rawY
                drawerSwipeClaimed = false
                drawerSwipeRejected = drawerOpen || inSystemBackZone(ev.rawX)
                drawerSwipeVelocity.clear()
                drawerSwipeVelocity.addMovement(ev)
                return false
            }
            MotionEvent.ACTION_MOVE -> {
                if (drawerSwipeRejected || ev.findPointerIndex(drawerSwipePointer) < 0) {
                    return drawerSwipeClaimed
                }
                drawerSwipeVelocity.addMovement(ev)
                val dx = ev.rawX - drawerSwipeX
                val dy = ev.rawY - drawerSwipeY
                if (!drawerSwipeClaimed) {
                    val slop = ViewConfiguration.get(activity).scaledTouchSlop
                    if (abs(dx) < slop && abs(dy) < slop) {
                        return false
                    }
                    if (!isDrawerOpeningDelta(dx) || abs(dx) < abs(dy)) {
                        drawerSwipeRejected = true
                        return false
                    }
                    drawerSwipeClaimed = true
                    val cancel = MotionEvent.obtain(ev)
                    cancel.action = MotionEvent.ACTION_CANCEL
                    activity.superDispatchTouchEvent(cancel)
                    cancel.recycle()
                    beginDrawerDrag()
                }
                dragDrawerBy(ev.rawX - drawerSwipeX)
                return true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                val claimed = drawerSwipeClaimed
                drawerSwipeClaimed = false
                drawerSwipeRejected = false
                drawerSwipePointer = MotionEvent.INVALID_POINTER_ID
                if (claimed) {
                    val dx = ev.rawX - drawerSwipeX
                    if (ev.actionMasked == MotionEvent.ACTION_UP) {
                        drawerSwipeVelocity.addMovement(ev)
                        drawerSwipeVelocity.computeCurrentVelocity(1000)
                        finishDrawerDrag(dx, drawerSwipeVelocity.xVelocity)
                    } else {
                        finishDrawerDrag(0f, 0f)
                    }
                }
                return claimed
            }
            else -> return drawerSwipeClaimed
        }
    }

    internal fun rejectDrawerSwipe() {
        drawerSwipeRejected = true
        drawerSwipeClaimed = false
        drawerSwipePointer = MotionEvent.INVALID_POINTER_ID
    }

    private fun inSystemBackZone(rawX: Float): Boolean {
        val insets = ViewCompat.getRootWindowInsets(binding.root)
            ?.getInsets(WindowInsetsCompat.Type.systemGestures())
            ?: return false
        val location = IntArray(2)
        binding.root.getLocationOnScreen(location)
        val x = rawX - location[0]
        return if (isRtl()) {
            x > binding.root.width - insets.right
        } else {
            x < insets.left
        }
    }

    private fun isDrawerOpeningDelta(dx: Float): Boolean = if (isRtl()) dx < 0f else dx > 0f

    /** Shares the split's original focus boundary across overlapping drawer and media lifetimes. */
    internal fun syncSplitIsolation() {
        val split = binding.split
        val blocked = drawerOpen || activity.standby.mediaEditor != null || binding.drawer.visibility != View.GONE ||
            binding.drawerScrim.visibility != View.GONE
        if (blocked) {
            if (splitAccessibility == null) {
                splitAccessibility = split.importantForAccessibility
                splitDescendantFocus = split.descendantFocusability
                // openDrawer captures focus before committing edits; drag and media capture it here.
                if (!drawerOpen) splitPreviousFocus = split.findFocus()
            }
            val backgroundFocus = split.findFocus()
            split.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
            split.descendantFocusability = ViewGroup.FOCUS_BLOCK_DESCENDANTS
            // The parking root must not become a focus stop outside the active drawer/editor.
            binding.root.isFocusable = false
            backgroundFocus?.clearFocus()
            if (backgroundFocus != null) focusDrawerItem()
        } else {
            splitAccessibility?.let { split.importantForAccessibility = it }
            splitDescendantFocus?.let { split.descendantFocusability = it }
            val previousFocus = splitPreviousFocus
            splitAccessibility = null
            splitDescendantFocus = null
            splitPreviousFocus = null
            if (previousFocus != null && previousFocus.isAttachedToWindow && previousFocus.isShown &&
                previousFocus.isFocusable && previousFocus.isEnabled
            ) previousFocus.requestFocus()
        }
    }

    internal fun beginDrawerDrag() {
        val drawer = binding.drawer
        val scrim = binding.drawerScrim
        drawer.animate().cancel()
        scrim.animate().cancel()
        drawer.visibility = View.VISIBLE
        scrim.visibility = View.VISIBLE
        syncSplitIsolation()
        drawer.translationX = drawerOffscreen()
        scrim.alpha = 0f
        activity.standby.syncStandbyForeground(MiraxApp.instance.session.snapshot())
    }

    private fun dragDrawerBy(dx: Float) {
        val width = drawerWidth().coerceAtLeast(1f)
        val opened = if (isRtl()) -dx else dx
        val progress = (opened / width).coerceIn(0f, 1f)
        binding.drawer.translationX = drawerOffscreen() * (1f - progress)
        binding.drawerScrim.alpha = progress
    }

    internal fun finishDrawerDrag(dx: Float, velocityX: Float) {
        val width = drawerWidth().coerceAtLeast(1f)
        val opened = if (isRtl()) -dx else dx
        val openingVelocity = if (isRtl()) -velocityX else velocityX
        val fling = ViewConfiguration.get(activity).scaledMinimumFlingVelocity.toFloat()
        val settleOpen = openingVelocity > fling || (openingVelocity > -fling && opened / width > 0.4f)
        if (settleOpen) {
            drawerOpen = true
            drawerPresented = false
        } else {
            drawerOpen = false
            drawerPresented = true
        }
        syncDrawer()
        activity.standby.syncStandbyForeground(MiraxApp.instance.session.snapshot())
    }

    private fun drawerWidth(): Float {
        val measured = binding.drawer.width
        return (if (measured > 0) measured else binding.drawer.layoutParams.width).toFloat()
    }

    private fun syncDrawer() {
        syncSplitIsolation()
        if (drawerSwipeClaimed || drawerOpen == drawerPresented) {
            return
        }
        drawerPresented = drawerOpen
        animateDrawer(drawerOpen)
    }

    private fun animateDrawer(open: Boolean) {
        val drawer = binding.drawer
        val scrim = binding.drawerScrim
        drawer.animate().cancel()
        scrim.animate().cancel()
        val duration = motionDuration(android.R.integer.config_mediumAnimTime)
        if (duration == 0L) {
            drawer.translationX = 0f
            scrim.alpha = 1f
            drawer.visibility = if (open) View.VISIBLE else View.GONE
            scrim.visibility = if (open) View.VISIBLE else View.GONE
            syncSplitIsolation()
            return
        }
        val offscreen = drawerOffscreen()
        if (open) {
            val wasHidden = drawer.visibility != View.VISIBLE
            drawer.visibility = View.VISIBLE
            scrim.visibility = View.VISIBLE
            syncSplitIsolation()
            if (wasHidden) {
                drawer.translationX = offscreen
                scrim.alpha = 0f
            }
            drawer.animate().translationX(0f).setDuration(duration).setInterpolator(motionInterpolator).start()
            scrim.animate().alpha(1f).setDuration(duration).setInterpolator(motionInterpolator).start()
            return
        }
        drawer.animate()
            .translationX(offscreen)
            .setDuration(duration)
            .setInterpolator(motionInterpolator)
            .withEndAction {
                if (!drawerOpen) {
                    drawer.visibility = View.GONE
                    drawer.translationX = 0f
                    syncSplitIsolation()
                    activity.standby.syncStandbyForeground(MiraxApp.instance.session.snapshot())
                }
            }
            .start()
        scrim.animate()
            .alpha(0f)
            .setDuration(duration)
            .setInterpolator(motionInterpolator)
            .withEndAction {
                if (!drawerOpen) {
                    scrim.visibility = View.GONE
                    scrim.alpha = 1f
                    syncSplitIsolation()
                    activity.standby.syncStandbyForeground(MiraxApp.instance.session.snapshot())
                }
            }
            .start()
    }

    private fun drawerOffscreen(): Float {
        val width = binding.drawer.width.takeIf { it > 0 } ?: binding.drawer.layoutParams.width
        return if (isRtl()) width.toFloat() else -width.toFloat()
    }

    private fun revealBarControl(view: View, show: Boolean) {
        val showing = view.visibility == View.VISIBLE
        if (showing == show) {
            return
        }
        view.animate().cancel()
        if (!show) {
            view.visibility = View.GONE
            view.alpha = 1f
            return
        }
        val duration = motionDuration(android.R.integer.config_shortAnimTime)
        if (duration == 0L) {
            view.alpha = 1f
            view.visibility = View.VISIBLE
            return
        }
        view.alpha = 0f
        view.visibility = View.VISIBLE
        view.animate().alpha(1f).setDuration(duration).setInterpolator(motionInterpolator).start()
    }

    private fun motionDuration(systemDuration: Int): Long {
        val scale = Settings.Global.getFloat(
            activity.contentResolver,
            Settings.Global.TRANSITION_ANIMATION_SCALE,
            1f,
        )
        return (activity.resources.getInteger(systemDuration) * scale).toLong()
    }

    private fun isRtl(): Boolean {
        return binding.root.layoutDirection == View.LAYOUT_DIRECTION_RTL
    }

    /**
     * @param target Page whose content may need replacement.
     * @param snapshot Published session values.
     * @return Cache key for content that cannot be refreshed in place.
     */
    private fun pageSignature(target: Page, snapshot: SessionSnapshot): String {
        return when (target) {
            Page.STANDBY -> "standby"
            Page.DASHBOARD -> "${snapshot.phase}|${snapshot.advertisingEnabled}|${snapshot.connectionRuns.size}"
            // Keep input focus, stepper hold and media bindings while values update in place.
            Page.BROADCAST, Page.PICTURE, Page.CUSTOM, Page.CONTROL,
            Page.APP, Page.LANGUAGE, Page.APPEARANCE -> target.name
            Page.MODES, Page.RATES -> {
                val size = activity.settings.modesSize.takeIf { page == Page.RATES }
                "${activity.settings.modesRatio}|$size|${snapshot.hiddenCheckedModeCount}|" +
                    (snapshot.standardModes + snapshot.microsoftModes)
                        .joinToString { "${it.mode.format()}=${it.checked}" }
            }
            Page.HISTORY -> activity.history.historyRunKey(snapshot)
            Page.HISTORY_LOG -> "${activity.history.historyRunKey(snapshot)}|${activity.history.selectedKey}"
            Page.ABOUT -> activity.settings.versionName()
        }
    }

    private fun hostHasFocus(host: View): Boolean {
        var focused = activity.currentFocus
        while (focused != null) {
            if (focused === host) {
                return true
            }
            val parent = focused.parent
            focused = parent as? View
        }
        return false
    }

    /**
     * @param target Destination being mounted.
     * @param snapshot Values for the initial render.
     * @return Tagged root for this destination.
     */
    private fun buildPage(target: Page, snapshot: SessionSnapshot): View {
        val content = when (target) {
            Page.STANDBY -> return activity.standby.buildBigStandby(snapshot).apply { tag = target }
            Page.DASHBOARD -> activity.standby.buildDashboard(snapshot)
            Page.HISTORY -> activity.history.buildHistory(snapshot)
            Page.HISTORY_LOG -> activity.history.buildLogPage(snapshot)
            Page.BROADCAST -> activity.settings.buildBroadcast(snapshot)
            Page.APP -> activity.settings.buildApp(snapshot)
            Page.APPEARANCE -> activity.settings.buildAppearance()
            Page.LANGUAGE -> activity.settings.buildLanguage(snapshot)
            Page.PICTURE -> activity.settings.buildPicture(snapshot)
            Page.CUSTOM -> activity.settings.buildCustom(snapshot).apply {
                for (key in customDraft.keySet()) {
                    findViewWithTag<EditText>(key)?.setText(customDraft.getString(key))
                }
                customDraft.clear()
            }
            Page.MODES -> activity.settings.buildModes(snapshot)
            Page.RATES -> activity.settings.buildRates(snapshot)
            Page.CONTROL -> activity.settings.buildControl(snapshot)
            Page.ABOUT -> activity.settings.buildAbout()
        }
        return activity.settings.scroll(content, target == Page.ABOUT).apply { tag = target }
    }

    /**
     * @param root Mounted page whose controls should not be recreated.
     * @param target Destination displayed by [root].
     * @param snapshot Confirmed values to show without invoking user callbacks.
     */
    private fun updatePage(root: View, target: Page, snapshot: SessionSnapshot) {
        updatingControls = true
        when (target) {
            Page.STANDBY -> activity.standby.updateStandby(root, snapshot)
            Page.DASHBOARD -> activity.standby.updateDashboard(root, snapshot)
            Page.BROADCAST -> activity.settings.updateBroadcast(root, snapshot)
            Page.APP -> activity.settings.updateApp(root, snapshot)
            Page.PICTURE -> activity.settings.updatePicture(root, snapshot)
            Page.CUSTOM -> {
                activity.settings.updateSwitch(root, "auto-wm", snapshot.autoAddWmSizeOnConnect)
                activity.settings.updateCustomList(root, snapshot)
            }
            Page.MODES, Page.RATES -> Unit
            Page.LANGUAGE -> activity.settings.updateLanguage(root, snapshot)
            Page.CONTROL -> activity.settings.updateControl(root, snapshot)
            Page.HISTORY, Page.HISTORY_LOG, Page.APPEARANCE, Page.ABOUT -> Unit
        }
        updatingControls = false
    }
}
