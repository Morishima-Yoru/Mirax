package me.trinitrix.mirax.ui.projection

import android.graphics.Rect
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.view.InputDevice
import android.view.MotionEvent
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.View
import android.view.ViewGroup
import androidx.core.view.descendants
import androidx.lifecycle.Lifecycle
import me.trinitrix.mirax.session.PictureScale
import me.trinitrix.mirax.session.ScreenPhase
import me.trinitrix.mirax.wfd.DebugOverlayView
import me.trinitrix.mirax.wfd.UibcTouchChannel

/**
 * Dispatches a finger at 25% or a stylus at 75% across the visible picture, both 50% down.
 * Uses window coordinates and the existing Activity, not Android system input.
 * @param activity Original projection host, captured on MAIN with its attached window and input generation.
 */
internal class PicturePointer(private val activity: PictureActivity) {
    private val windowToken = attachedWindowToken()
    val windowIdentity = System.identityHashCode(activity.window)
    val mode = checkNotNull(activity.currentSnapshot().selectedMode) { "No selected picture mode" }
    private val generation = UibcTouchChannel.inputIdentity().generation
    private var held: Press? = null
    private var preparedFinger: PreparedFinger? = null

    /**
     * Fixed pointer profiles for the picture.
     * @param toolType Android MotionEvent tool type.
     * @param source Android input device source.
     * @param xFraction Horizontal fraction of the visible picture.
     */
    enum class Tool(val toolType: Int, val source: Int, val xFraction: Float) {
        FINGER(MotionEvent.TOOL_TYPE_FINGER, InputDevice.SOURCE_TOUCHSCREEN, 0.25f),
        STYLUS(MotionEvent.TOOL_TYPE_STYLUS, InputDevice.SOURCE_STYLUS, 0.75f),
    }

    /** Local dispatch evidence; boot-time brackets and MotionEvent uptime are separate clocks. */
    data class Dispatch(
        val generation: Long,
        val windowX: Float,
        val windowY: Float,
        val downTimeUptimeMs: Long,
        val eventTimeUptimeMs: Long,
        val beforeBootNs: Long,
        val afterBootNs: Long,
    )

    private data class Target(val surface: SurfaceView, val bounds: Rect, val tool: Tool) {
        val x = bounds.left + bounds.width() * tool.xFraction
        val y = bounds.top + bounds.height() * 0.5f
    }

    private data class Press(val target: Target, val downTime: Long)

    /**
     * Watches the public SurfaceView lifecycle while a finger target is prepared on MAIN.
     * @param target The fixed finger target at preparation.
     * @param displayId The target display at preparation.
     * @param rotation The display rotation at preparation.
     */
    private class PreparedFinger(
        val target: Target,
        val displayId: Int,
        val rotation: Int,
    ) : SurfaceHolder.Callback {
        val holder = target.surface.holder
        val surface = checkNotNull(holder.surface?.takeIf { it.isValid }) { "Invalid prepared picture surface" }
        val frame = Rect(holder.surfaceFrame)
        var invalidated = false
            private set

        override fun surfaceCreated(holder: SurfaceHolder) {
            invalidated = true
        }

        override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
            invalidated = true
        }

        override fun surfaceDestroyed(holder: SurfaceHolder) {
            invalidated = true
        }
    }

    /**
     * Dispatches DOWN on MAIN. The caller must attempt [up] in cleanup after a successful DOWN.
     * @param touchEnabled Expected Mirax Touch setting at DOWN.
     * @param deadlineMs Optional exclusive device elapsed-realtime deadline for DOWN.
     * @param tool Fixed tool and picture position for the entire contact.
     * @return Local dispatch evidence.
     */
    fun down(touchEnabled: Boolean, deadlineMs: Long? = null, tool: Tool = Tool.FINGER): Dispatch =
        dispatchDown(requireUncoveredTarget(touchEnabled, tool), deadlineMs)

    /**
     * Admits the fixed Touch-on finger on MAIN without sending input.
     * The surface callback stays registered until consumption or [cancelPreparedFinger].
     * @return The original live UIBC generation at preparation.
     */
    fun prepareFinger(): Long {
        requireMainThread()
        requireIdlePointer()
        val target = requireUncoveredTarget(touchEnabled = true, tool = Tool.FINGER)
        val display = checkNotNull(target.surface.display?.takeIf { it.isValid }) { "No valid picture display" }
        val prepared = PreparedFinger(target, display.displayId, display.rotation)
        preparedFinger = prepared
        try {
            prepared.holder.addCallback(prepared)
            check(!prepared.invalidated) { "Picture surface changed during preparation" }
            return requireLiveGeneration()
        } catch (failure: Throwable) {
            cancelPreparedFinger()
            throw failure
        }
    }

    /**
     * Consumes the prepared finger on MAIN, even if validation or dispatch fails.
     * As with [down], a successful dispatch requires the caller to attempt [up].
     * @param deadlineMs Exclusive device elapsed-realtime cutoff for DOWN.
     * @return Local dispatch evidence for the prepared finger.
     */
    fun downPreparedFinger(deadlineMs: Long): Dispatch {
        requireMainThread()
        val prepared = checkNotNull(preparedFinger) { "No picture finger is prepared" }
        cancelPreparedFinger()
        check(!prepared.invalidated) { "Prepared picture surface lifecycle changed" }
        val target = requireUncoveredTarget(touchEnabled = true, tool = Tool.FINGER)
        val holder = target.surface.holder
        val display = target.surface.display
        check(target == prepared.target && holder === prepared.holder &&
            holder.surface === prepared.surface && prepared.surface.isValid && holder.surfaceFrame == prepared.frame &&
            display != null && display.isValid && display.displayId == prepared.displayId &&
            display.rotation == prepared.rotation
        ) { "Prepared picture target changed" }
        return dispatchDown(target, deadlineMs)
    }

    /** Removes any prepared finger and its callback on MAIN. Does not release a dispatched press. */
    fun cancelPreparedFinger() {
        requireMainThread()
        val prepared = preparedFinger ?: return
        preparedFinger = null
        prepared.holder.removeCallback(prepared)
    }

    /**
     * Dispatches UP on MAIN with the held tool only if the original window, generation and target still match.
     * @param touchEnabled Expected Mirax Touch setting at UP, including after a local gate change.
     * @return Local dispatch evidence, even if the DOWN deadline has passed.
     */
    fun up(touchEnabled: Boolean): Dispatch {
        requireMainThread()
        val press = checkNotNull(held) { "No picture pointer is down" }
        val target = requireUncoveredTarget(touchEnabled, press.target.tool)
        check(press.target == target) { "Picture surface or bounds changed since DOWN" }
        held = null
        return dispatch(press, MotionEvent.ACTION_UP)
    }

    /**
     * Checks overlay coverage on MAIN before a stylus tap with Touch on and no held contact.
     * All other admission guards still apply. This query neither changes the overlay nor dispatches input.
     * @return Whether a shown debug overlay covers the fixed stylus target.
     */
    fun stylusCoveredByOverlay(): Boolean {
        val target = requireTarget(touchEnabled = true, tool = Tool.STYLUS)
        check(held == null) { "A picture pointer is already down" }
        val covered = overlayCovers(target)
        requireLiveGeneration()
        return covered
    }

    /**
     * Dispatches DOWN for a validated target and retains the press only on success.
     * @param target Fixed, uncovered picture target on MAIN.
     * @param deadlineMs Optional exclusive device elapsed-realtime cutoff for DOWN.
     * @return Local dispatch evidence.
     */
    private fun dispatchDown(target: Target, deadlineMs: Long?): Dispatch {
        requireIdlePointer()
        val press = Press(target, SystemClock.uptimeMillis())
        val dispatched = dispatch(press, MotionEvent.ACTION_DOWN, deadlineMs)
        held = press
        return dispatched
    }

    /** Rejects a competing press or preparation. */
    private fun requireIdlePointer() {
        check(held == null) { "A picture pointer is already down" }
        check(preparedFinger == null) { "A picture finger is already prepared" }
    }

    /** Refuses to inspect the Activity or pointer state off MAIN. */
    private fun requireMainThread() {
        check(Looper.myLooper() === Looper.getMainLooper()) { "Picture input must run on MAIN" }
    }

    /** @return The original Activity's current attached window token, sampled on MAIN. */
    private fun attachedWindowToken(): IBinder {
        requireMainThread()
        check(PictureActivity.current() === activity && !activity.isFinishing && !activity.isDestroyed) {
            "Original PictureActivity is no longer current"
        }
        val decor = checkNotNull(activity.window.peekDecorView()) { "No picture decor" }
        check(decor.isAttachedToWindow) { "Picture window is detached" }
        return checkNotNull(decor.windowToken) { "No attached picture window token" }
    }

    /**
     * @param touchEnabled Expected Mirax Touch setting.
     * @param tool Tool whose fixed point must be uncovered.
     * @return The fixed target after all view and control checks.
     */
    private fun requireUncoveredTarget(touchEnabled: Boolean, tool: Tool): Target {
        val target = requireTarget(touchEnabled, tool)
        check(!overlayCovers(target)) { "Fixed picture target is covered by a phone control" }
        return target
    }

    /**
     * @param touchEnabled Expected Mirax Touch setting.
     * @param tool Tool whose fixed target to locate.
     * @return The target after owner, picture and handle checks, before checking the debug overlay.
     */
    private fun requireTarget(touchEnabled: Boolean, tool: Tool): Target {
        check(attachedWindowToken() === windowToken) { "Picture window was replaced" }
        activity.requireUnlockedDisplay()
        check(activity.lifecycle.currentState == Lifecycle.State.RESUMED && activity.hasWindowFocus() &&
            activity.hasProtectionFullscreenHost()
        ) { "Expected the resumed, focused fullscreen picture" }
        val snapshot = activity.currentSnapshot()
        check(snapshot.phase == ScreenPhase.CONNECTED && snapshot.showPicture && snapshot.selectedMode == mode &&
            snapshot.pictureScale == PictureScale.PROPORTIONAL
        ) { "Expected the original connected mode and proportional scale" }
        check(snapshot.touchEnabled == touchEnabled) { "Expected Mirax Touch enabled=$touchEnabled" }
        check(!snapshot.preventGestureExit && activity.gestureProtection.controlsReleased() &&
            !snapshot.controlPanelExpanded && activity.controlPanelRoot.visibility == View.GONE &&
            !activity.isProtectionWaiting && !activity.isPanelOpenPending && !activity.isConfirmDialogShowing()
        ) { "Gesture protection, the panel and confirmation must be inactive" }
        val content = checkNotNull(activity.findViewById<ViewGroup>(android.R.id.content))
        val surface = checkNotNull(content.descendants.filterIsInstance<SurfaceView>().singleOrNull()) {
            "Expected one picture surface"
        }
        val visible = Rect()
        check(surface.isShown && surface.windowToken === windowToken && surface.holder.surface?.isValid == true &&
            surface.width > 0 && surface.height > 0 && surface.matrix.isIdentity && surface.clipBounds == null &&
            surface.getLocalVisibleRect(visible) && visible == Rect(0, 0, surface.width, surface.height)
        ) { "Expected a fully visible picture surface in the original window" }
        val target = Target(surface, surface.boundsInWindow(), tool)
        check(!activity.controlButton.covers(target)) { "Fixed picture target is covered by a phone control" }
        return target
    }

    /** @return Whether a shown debug overlay covers [target]. */
    private fun overlayCovers(target: Target): Boolean =
        checkNotNull(activity.findViewById<ViewGroup>(android.R.id.content))
            .descendants.filterIsInstance<DebugOverlayView>().any { it.covers(target) }

    /** @return The original generation, sampled again immediately before use. */
    private fun requireLiveGeneration(): Long {
        val currentGeneration = UibcTouchChannel.inputIdentity().generation
        check(currentGeneration == generation && UibcTouchChannel.canForwardInput(currentGeneration)) {
            "Expected the original live UIBC generation"
        }
        return currentGeneration
    }

    /** @return Full view bounds in window coordinates, as used for picture input exclusion. */
    private fun View.boundsInWindow(): Rect {
        val origin = IntArray(2)
        getLocationInWindow(origin)
        return Rect(origin[0], origin[1], origin[0] + width, origin[1] + height)
    }

    /** @return Whether a shown handle or overlay could cover the fixed target. */
    private fun View.covers(target: Target): Boolean {
        if (!isShown || width <= 0 || height <= 0) return false
        val bounds = boundsInWindow()
        bounds.inset(-1, -1) // Window locations are rounded even while controls are moving.
        return target.x >= bounds.left && target.x < bounds.right && target.y >= bounds.top && target.y < bounds.bottom
    }

    /**
     * Dispatches one typed event through the bound Activity and recycles it even on rejection.
     * @param press Fixed window target and shared DOWN time.
     * @param action Android pointer action.
     * @param deadlineMs Exclusive device elapsed-realtime cutoff for a requested DOWN; null for UP.
     * @return Local evidence from this dispatch, not proof of forwarding.
     */
    private fun dispatch(press: Press, action: Int, deadlineMs: Long? = null): Dispatch {
        val tool = press.target.tool
        val properties = arrayOf(MotionEvent.PointerProperties().apply { id = 0; toolType = tool.toolType })
        val coordinates = arrayOf(MotionEvent.PointerCoords().apply {
            x = press.target.x
            y = press.target.y
            pressure = if (action == MotionEvent.ACTION_UP) 0f else 1f
            size = 1f
        })
        val event = MotionEvent.obtain(
            press.downTime, SystemClock.uptimeMillis(), action, 1, properties, coordinates,
            0, 0, 1f, 1f, 0, 0, tool.source, 0,
        )
        try {
            val currentGeneration = requireLiveGeneration()
            val beforeBootNs = SystemClock.elapsedRealtimeNanos()
            check(deadlineMs == null || beforeBootNs / 1_000_000L < deadlineMs) { "Expired Mirax finger request" }
            val handled = activity.dispatchTouchEvent(event)
            val afterBootNs = SystemClock.elapsedRealtimeNanos()
            check(handled) { "Picture did not handle $tool action $action" }
            return Dispatch(
                currentGeneration, press.target.x, press.target.y, event.downTime, event.eventTime,
                beforeBootNs, afterBootNs,
            )
        } finally {
            event.recycle()
        }
    }
}
