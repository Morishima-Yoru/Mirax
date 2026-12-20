package me.trinitrix.mirax.ui.home

import android.os.SystemClock
import android.view.InputDevice
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.widget.LinearLayout
import android.widget.TextView
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import com.google.common.truth.Truth.assertThat
import me.trinitrix.mirax.MiraxApp
import me.trinitrix.mirax.R
import me.trinitrix.mirax.SessionHost
import me.trinitrix.mirax.awaitActivityAction
import me.trinitrix.mirax.session.SessionAction
import me.trinitrix.mirax.session.StandbyDestination
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class AdvancedAutoStopStepperTest {
    @Test
    fun tapStepsOnce_holdRepeats_releaseStops_noTrailing() {
        val app = ApplicationProvider.getApplicationContext<MiraxApp>()
        val original = app.session.snapshot().broadcastAutoStopMinutes
        val scenario = ActivityScenario.launch(MainActivity::class.java)
        try {
            openPage(scenario, StandbyDestination.BROADCAST)
            idle()
            scenario.onActivity { activity -> setMinutes(activity, 5) }
            idle()
            val start = app.session.snapshot().broadcastAutoStopMinutes
            assertThat(start).isEqualTo(5)
            awaitStepperLaidOut(scenario, 1)

            scenario.onActivity { activity ->
                val plus = stepper(activity, 1)
                verifyLaidOut(plus)
                touch(plus, MotionEvent.ACTION_DOWN, plus.width / 2f, plus.height / 2f)
                touch(plus, MotionEvent.ACTION_UP, plus.width / 2f, plus.height / 2f)
            }
            idle()
            assertThat(app.session.snapshot().broadcastAutoStopMinutes).isEqualTo(start + 1)
            awaitStepperLaidOut(scenario, 1)

            scenario.onActivity { activity ->
                val plus = stepper(activity, 1)
                verifyLaidOut(plus)
                touch(plus, MotionEvent.ACTION_DOWN, plus.width / 2f, plus.height / 2f)
            }
            SystemClock.sleep(ViewConfiguration.getLongPressTimeout() + HOLD_SETTLE_MS)
            val held = IntArray(1)
            scenario.onActivity { activity ->
                held[0] = app.session.snapshot().broadcastAutoStopMinutes
                val plus = stepper(activity, 1)
                touch(plus, MotionEvent.ACTION_UP, plus.width / 2f, plus.height / 2f)
            }
            SystemClock.sleep(HOLD_SETTLE_MS)
            idle()
            assertThat(held[0]).isGreaterThan(start + 2)
            assertThat(app.session.snapshot().broadcastAutoStopMinutes).isEqualTo(held[0])

            scenario.onActivity { activity -> setMinutes(activity, 1) }
            idle()
            awaitStepperLaidOut(scenario, -1)
            scenario.onActivity { activity ->
                val minus = stepper(activity, -1)
                verifyLaidOut(minus)
                minus.performClick()
            }
            idle()
            assertThat(app.session.snapshot().broadcastAutoStopMinutes).isEqualTo(0)
            val off = arrayOf("")
            scenario.onActivity { activity -> off[0] = autoStopText(activity) }
            assertThat(off[0]).isEqualTo(activityOffText(scenario))
            awaitStepperLaidOut(scenario, -1)
            scenario.onActivity { activity ->
                val minus = stepper(activity, -1)
                minus.performClick()
                assertThat(app.session.snapshot().broadcastAutoStopMinutes).isEqualTo(0)
                touch(minus, MotionEvent.ACTION_DOWN, minus.width / 2f, minus.height / 2f)
            }
            SystemClock.sleep(ViewConfiguration.getLongPressTimeout() + HOLD_SETTLE_MS)
            scenario.onActivity { activity ->
                val minus = stepper(activity, -1)
                touch(minus, MotionEvent.ACTION_UP, minus.width / 2f, minus.height / 2f)
                assertThat(app.session.snapshot().broadcastAutoStopMinutes).isEqualTo(0)
                val plus = stepper(activity, 1)
                verifyLaidOut(plus)
                plus.performClick()
            }
            idle()
            assertThat(app.session.snapshot().broadcastAutoStopMinutes).isEqualTo(1)
        } finally {
            scenario.onActivity { activity -> restoreMinutes(activity, original) }
            scenario.close()
        }
    }

    @Test
    fun leaveBoundsThenReenterUp_neverClicks_cancelAndDetachStopRepeat() {
        val app = ApplicationProvider.getApplicationContext<MiraxApp>()
        val original = app.session.snapshot().broadcastAutoStopMinutes
        val scenario = ActivityScenario.launch(MainActivity::class.java)
        try {
            openPage(scenario, StandbyDestination.BROADCAST)
            idle()
            scenario.onActivity { activity -> setMinutes(activity, 5) }
            idle()
            val start = app.session.snapshot().broadcastAutoStopMinutes
            awaitStepperLaidOut(scenario, 1)

            scenario.onActivity { activity ->
                val plus = stepper(activity, 1)
                verifyLaidOut(plus)
                val cx = plus.width / 2f
                val cy = plus.height / 2f
                touch(plus, MotionEvent.ACTION_DOWN, cx, cy)
                touch(plus, MotionEvent.ACTION_MOVE, plus.width + 40f, cy)
                touch(plus, MotionEvent.ACTION_MOVE, cx, cy)
                touch(plus, MotionEvent.ACTION_UP, cx, cy)
            }
            idle()
            assertThat(app.session.snapshot().broadcastAutoStopMinutes).isEqualTo(start)
            awaitStepperLaidOut(scenario, 1)

            scenario.onActivity { activity ->
                val plus = stepper(activity, 1)
                verifyLaidOut(plus)
                touch(plus, MotionEvent.ACTION_DOWN, plus.width / 2f, plus.height / 2f)
            }
            SystemClock.sleep(ViewConfiguration.getLongPressTimeout() + HOLD_SETTLE_MS)
            scenario.onActivity { activity ->
                val plus = stepper(activity, 1)
                touch(plus, MotionEvent.ACTION_CANCEL, plus.width / 2f, plus.height / 2f)
            }
            SystemClock.sleep(HOLD_SETTLE_MS)
            idle()
            assertThat(app.session.snapshot().broadcastAutoStopMinutes).isGreaterThan(start)
            val afterCancel = app.session.snapshot().broadcastAutoStopMinutes
            SystemClock.sleep(HOLD_SETTLE_MS)
            idle()
            assertThat(app.session.snapshot().broadcastAutoStopMinutes).isEqualTo(afterCancel)

            scenario.onActivity { activity -> setMinutes(activity, 5) }
            idle()
            awaitStepperLaidOut(scenario, 1)
            scenario.onActivity { activity ->
                val plus = stepper(activity, 1)
                verifyLaidOut(plus)
                touch(plus, MotionEvent.ACTION_DOWN, plus.width / 2f, plus.height / 2f)
            }
            SystemClock.sleep(ViewConfiguration.getLongPressTimeout() + HOLD_SETTLE_MS)
            val held = IntArray(1)
            scenario.onActivity { activity ->
                held[0] = app.session.snapshot().broadcastAutoStopMinutes
                val plus = stepper(activity, 1)
                (plus.parent as LinearLayout).removeView(plus)
            }
            SystemClock.sleep(HOLD_SETTLE_MS)
            idle()
            assertThat(held[0]).isGreaterThan(start)
            assertThat(app.session.snapshot().broadcastAutoStopMinutes).isEqualTo(held[0])
        } finally {
            scenario.onActivity { activity -> restoreMinutes(activity, original) }
            scenario.close()
        }
    }

    /** Checks that auto-stop and cutout omit inline help and the cutout target is at least 48 dp. */
    @Test
    fun autoStopAndCutout_haveNoInlineHelp() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            openPage(scenario, StandbyDestination.BROADCAST)
            awaitStepperLaidOut(scenario, 1)
            scenario.onActivity { activity ->
                val decor = activity.window.decorView
                assertThat(decor.findViewWithTag<View>("auto-stop-info")).isNull()
                assertThat(decor.findViewWithTag<View>("auto-stop-hint")).isNull()
            }

            openPage(scenario, StandbyDestination.CONTROL)
            awaitLaidOut(scenario, StandbyDestination.CONTROL, "cutout") {
                it.window.decorView.findViewWithTag<View>("cutout")
            }
            scenario.onActivity { activity ->
                val decor = activity.window.decorView
                val cutout = checkNotNull(decor.findViewWithTag<View>("cutout"))
                verifyLaidOut(cutout)
                val minTargetPx = dpPx(activity, 48)
                assertThat(cutout.width).isAtLeast(minTargetPx)
                assertThat(cutout.height).isAtLeast(minTargetPx)
                assertThat(decor.findViewWithTag<View>("cutout-info")).isNull()
                assertThat(decor.findViewWithTag<View>("cutout-hint")).isNull()
            }
        }
    }

    private fun idle() {
        InstrumentationRegistry.getInstrumentation().waitForIdleSync()
    }

    private fun openPage(scenario: ActivityScenario<MainActivity>, page: StandbyDestination) =
        awaitReady(scenario, "Foreground Main before $page") { activity, foreground ->
            if (!foreground) return@awaitReady "not foreground"
            activity.navigation.openPage(page)
            null
        }

    private fun setMinutes(activity: MainActivity, minutes: Int) {
        val app = ApplicationProvider.getApplicationContext<MiraxApp>()
        app.session.handle(SessionAction.SetBroadcastAutoStopMinutes(minutes))
        SessionHost.commit(activity)
    }

    private fun stepper(activity: MainActivity, delta: Int): TextView =
        checkNotNull(findStepper(activity, delta)) { "Auto-stop stepper missing: delta=$delta" }

    private fun findStepper(activity: MainActivity, delta: Int): TextView? =
        activity.window.decorView.findViewWithTag(if (delta < 0) "auto-stop-decrease" else "auto-stop-increase")

    private fun autoStopText(activity: MainActivity): String =
        checkNotNull(activity.window.decorView.findViewWithTag<TextView>("auto-stop")).text.toString()

    private fun verifyLaidOut(view: View) {
        assertThat(view.isAttachedToWindow).isTrue()
        assertThat(view.isLaidOut).isTrue()
        assertThat(view.width).isGreaterThan(0)
        assertThat(view.height).isGreaterThan(0)
    }

    private fun awaitStepperLaidOut(scenario: ActivityScenario<MainActivity>, delta: Int) =
        awaitLaidOut(scenario, StandbyDestination.BROADCAST, "auto-stop stepper delta=$delta") { findStepper(it, delta) }

    private fun awaitLaidOut(
        scenario: ActivityScenario<MainActivity>,
        page: StandbyDestination,
        target: String,
        find: (MainActivity) -> View?,
    ) = awaitReady(scenario, "$page layout target=$target") { activity, foreground ->
        val view = find(activity) ?: return@awaitReady "target missing"
        if (foreground && activity.navigation.page == page && view.isAttachedToWindow &&
            view.isLaidOut && !view.isLayoutRequested && view.width > 0 && view.height > 0
        ) {
            null
        } else {
            "attached=${view.isAttachedToWindow} laidOut=${view.isLaidOut} " +
                "layoutRequested=${view.isLayoutRequested} size=${view.width}x${view.height}px"
        }
    }

    // Poll off MAIN so the framework can complete pending layout.
    private fun awaitReady(
        scenario: ActivityScenario<MainActivity>,
        label: String,
        blocker: (MainActivity, Boolean) -> String?,
    ) {
        val deadline = SystemClock.elapsedRealtime() + 5_000L
        var last = "no Main callback"
        while (true) {
            val remaining = deadline - SystemClock.elapsedRealtime()
            check(remaining > 0L) { "$label timed out: $last" }
            var blocked: String? = null
            awaitActivityAction(scenario, remaining) { activity ->
                val stage = ActivityLifecycleMonitorRegistry.getInstance().getLifecycleStageOf(activity)
                val current = activity.isCurrentInstance()
                val focused = activity.hasWindowFocus()
                val finishing = activity.isFinishing
                val foreground = stage == Stage.RESUMED && current && focused && !finishing
                blocked = blocker(activity, foreground)?.let {
                    "stage=$stage current=$current focus=$focused finishing=$finishing page=${activity.navigation.page} $it"
                }
            }
            last = blocked ?: return
            SystemClock.sleep(50L)
        }
    }

    private fun dpPx(activity: MainActivity, value: Int): Int =
        (value * activity.resources.displayMetrics.density).toInt()

    private fun touch(view: View, action: Int, x: Float, y: Float) {
        val now = SystemClock.uptimeMillis()
        val event = MotionEvent.obtain(now, now, action, x, y, 0).apply {
            source = InputDevice.SOURCE_TOUCHSCREEN
        }
        try {
            view.dispatchTouchEvent(event)
        } finally {
            event.recycle()
        }
    }

    private fun activityOffText(scenario: ActivityScenario<MainActivity>): String {
        val text = arrayOf("")
        scenario.onActivity { activity ->
            text[0] = activity.getString(R.string.broadcast_auto_stop_off)
        }
        return text[0]
    }

    private fun restoreMinutes(activity: MainActivity, minutes: Int) {
        val app = ApplicationProvider.getApplicationContext<MiraxApp>()
        app.session.handle(SessionAction.SetBroadcastAutoStopMinutes(minutes))
        SessionHost.commit(activity)
    }

    private companion object {
        const val HOLD_SETTLE_MS = 400L
    }
}
