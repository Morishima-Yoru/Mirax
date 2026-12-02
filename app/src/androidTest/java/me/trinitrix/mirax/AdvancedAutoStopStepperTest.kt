package me.trinitrix.mirax

import android.graphics.Rect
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
import com.google.common.truth.Truth.assertThat
import com.google.common.truth.Truth.assertWithMessage
import kotlin.math.abs
import me.trinitrix.mirax.session.SessionAction
import me.trinitrix.mirax.ui.home.MainActivity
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
            scenario.onActivity { activity -> openAdvanced(activity) }
            idle()
            scenario.onActivity { activity -> setMinutes(activity, 5) }
            idle()
            val start = app.session.snapshot().broadcastAutoStopMinutes
            assertThat(start).isEqualTo(5)

            scenario.onActivity { activity ->
                val plus = stepper(activity, 1)
                verifyLaidOut(plus)
                touch(plus, MotionEvent.ACTION_DOWN, plus.width / 2f, plus.height / 2f)
                touch(plus, MotionEvent.ACTION_UP, plus.width / 2f, plus.height / 2f)
            }
            idle()
            assertThat(app.session.snapshot().broadcastAutoStopMinutes).isEqualTo(start + 1)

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
            scenario.onActivity { activity -> openAdvanced(activity) }
            idle()
            scenario.onActivity { activity -> setMinutes(activity, 5) }
            idle()
            val start = app.session.snapshot().broadcastAutoStopMinutes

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

    @Test
    fun infoToggles_expandCollapse_onlyOwnHint() {
        val scenario = ActivityScenario.launch(MainActivity::class.java)
        try {
            scenario.onActivity { activity -> openAdvanced(activity) }
            idle()
            scenario.onActivity { activity ->
                val cutout = checkNotNull(activity.window.decorView.findViewWithTag<View>("cutout"))
                val cutoutInfo = infoView(activity, "cutout-info")
                verifyLaidOut(cutout)
                verifyLaidOut(cutoutInfo)
                val cutoutRect = Rect().also { cutout.getGlobalVisibleRect(it) }
                val infoRect = Rect().also { cutoutInfo.getGlobalVisibleRect(it) }
                val gapPx = if (infoRect.left >= cutoutRect.right) {
                    infoRect.left - cutoutRect.right
                } else {
                    cutoutRect.left - infoRect.right
                }
                val minGapPx = dpPx(activity, 8)
                assertWithMessage(
                    "cutout-info vs cutout horizontal gap=${gapPx}px, need >=${minGapPx}px (8dp)",
                ).that(gapPx).isAtLeast(minGapPx)
                val overlapPx = minOf(cutoutRect.bottom, infoRect.bottom) - maxOf(cutoutRect.top, infoRect.top)
                assertThat(overlapPx).isGreaterThan(0)
                val cutoutCenterY = (cutoutRect.top + cutoutRect.bottom) / 2
                val infoCenterY = (infoRect.top + infoRect.bottom) / 2
                assertThat(abs(cutoutCenterY - infoCenterY)).isAtMost(1)
                val minTargetPx = dpPx(activity, 48)
                assertThat(cutout.width).isAtLeast(minTargetPx)
                assertThat(cutout.height).isAtLeast(minTargetPx)
                assertThat(cutoutInfo.width).isAtLeast(minTargetPx)
                assertThat(cutoutInfo.height).isAtLeast(minTargetPx)
                val cutoutHint = hintView(activity, "cutout-hint")
                val autoHint = hintView(activity, "auto-stop-hint")
                val autoInfo = infoView(activity, "auto-stop-info")
                assertThat(cutoutHint.visibility).isEqualTo(View.GONE)
                assertThat(autoHint.visibility).isEqualTo(View.GONE)
                cutoutInfo.performClick()
                assertThat(cutoutHint.visibility).isEqualTo(View.VISIBLE)
                assertThat(autoHint.visibility).isEqualTo(View.GONE)
                autoInfo.performClick()
                assertThat(cutoutHint.visibility).isEqualTo(View.VISIBLE)
                assertThat(autoHint.visibility).isEqualTo(View.VISIBLE)
                cutoutInfo.performClick()
                autoInfo.performClick()
                assertThat(cutoutHint.visibility).isEqualTo(View.GONE)
                assertThat(autoHint.visibility).isEqualTo(View.GONE)
            }
            idle()
        } finally {
            scenario.close()
        }
    }

    private fun idle() {
        InstrumentationRegistry.getInstrumentation().waitForIdleSync()
    }

    private fun openAdvanced(activity: MainActivity) {
        activity.findViewById<View>(R.id.menuButton).performClick()
        val matches = ArrayList<View>()
        val label = activity.getString(R.string.nav_advanced)
        activity.window.decorView.findViewsWithText(matches, label, View.FIND_VIEWS_WITH_CONTENT_DESCRIPTION)
        matches.single { it.contentDescription.toString() == label && it.isClickable }.performClick()
    }

    private fun setMinutes(activity: MainActivity, minutes: Int) {
        val app = ApplicationProvider.getApplicationContext<MiraxApp>()
        app.session.handle(SessionAction.SetBroadcastAutoStopMinutes(minutes))
        SessionHost.commit(activity)
    }

    private fun stepper(activity: MainActivity, delta: Int): TextView {
        val row = checkNotNull(activity.window.decorView.findViewWithTag<LinearLayout>("auto-stop-row"))
        return if (delta < 0) row.getChildAt(0) as TextView else row.getChildAt(2) as TextView
    }

    private fun hintView(activity: MainActivity, tag: String): TextView =
        checkNotNull(activity.window.decorView.findViewWithTag(tag))

    private fun infoView(activity: MainActivity, tag: String): TextView =
        checkNotNull(activity.window.decorView.findViewWithTag(tag))

    private fun autoStopText(activity: MainActivity): String =
        checkNotNull(activity.window.decorView.findViewWithTag<TextView>("auto-stop")).text.toString()

    private fun verifyLaidOut(view: View) {
        assertThat(view.isAttachedToWindow).isTrue()
        assertThat(view.width).isGreaterThan(0)
        assertThat(view.height).isGreaterThan(0)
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
