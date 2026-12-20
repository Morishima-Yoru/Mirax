package me.trinitrix.mirax.ui.home

import android.graphics.Rect
import android.os.SystemClock
import android.view.InputDevice
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.util.concurrent.atomic.AtomicReference
import me.trinitrix.mirax.MiraxApp
import me.trinitrix.mirax.R
import me.trinitrix.mirax.SessionHost
import me.trinitrix.mirax.session.ConnectionRunFact
import me.trinitrix.mirax.session.SessionAction
import me.trinitrix.mirax.session.StandbyDestination
import me.trinitrix.mirax.session.StandbyNavigationState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Lane 41 RED: History toggle keeps scroll position. Seeded via public session actions.
 * Overflow from filler rows, not the Terminal. 200-line log verifies the inner Terminal.
 */
@RunWith(AndroidJUnit4::class)
class ScrollPositionRedTest {

    @Test
    fun historySameRowCollapse_keepsScrollAndRowPosition() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            try {
                seedHistoryWithFillers()
                onActivity(scenario) { openPage(it, StandbyDestination.HISTORY) }
                InstrumentationRegistry.getInstrumentation().waitForIdleSync()
                assertEquals(2, targetHeaderCount(scenario))
                assertHistoryClosed(scenario)
                val before = scrollHeaderToVisible(scenario, HEADER_A, 200)
                assertTrue("History fixture INCOMPLETE: no nonzero scroll", before.scrollY > 0)
                assertTrue("History fixture INCOMPLETE: header not visible", before.headerVisible)
                onActivity(scenario) { headers(it)[HEADER_A].performClick() }
                InstrumentationRegistry.getInstrumentation().waitForIdleSync()
                assertHistorySelection(scenario, HEADER_A)
                onActivity(scenario) { activity ->
                    if (activity.findViewById<View>(R.id.paneEnd).isShown) {
                        activity.onBackPressedDispatcher.onBackPressed()
                    } else {
                        headers(activity)[HEADER_A].performClick()
                    }
                    assertEquals(StandbyDestination.HISTORY, activity.navigation.page)
                }
                InstrumentationRegistry.getInstrumentation().waitForIdleSync()
                assertHistoryClosed(scenario)
                val after = scrollAndRowY(scenario, HEADER_A)
                assertTrue("RED: history same-row collapse jumped to top", after.scrollY > 0)
                assertEquals(before.scrollY, after.scrollY)
                assertEquals(before.rowY, after.rowY)
            } finally {
                clearHistorySync()
            }
        }
    }

    @Test
    fun historySwitchRow_keepsClickedRowY() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            try {
                seedHistoryWithFillers()
                val fromDashboard = StandbyNavigationState(StandbyDestination.HISTORY, StandbyDestination.DASHBOARD)
                onActivity(scenario) { activity ->
                    activity.navigation.openHome(StandbyDestination.DASHBOARD)
                    openPage(activity, StandbyDestination.HISTORY)
                    assertEquals(fromDashboard, activity.navigation.navState)
                }
                InstrumentationRegistry.getInstrumentation().waitForIdleSync()
                onActivity(scenario) { headers(it)[HEADER_B].performClick() }
                InstrumentationRegistry.getInstrumentation().waitForIdleSync()
                assertHistorySelection(scenario, HEADER_B)
                val before = scrollHeaderToVisible(scenario, HEADER_A, 200)
                assertTrue("History fixture INCOMPLETE: no nonzero scroll", before.scrollY > 0)
                assertTrue("History fixture INCOMPLETE: header not visible", before.headerVisible)
                onActivity(scenario) { headers(it)[HEADER_A].performClick() }
                InstrumentationRegistry.getInstrumentation().waitForIdleSync()
                assertHistorySelection(scenario, HEADER_A)
                val terminal = terminalState(scenario, HEADER_A)
                assertTrue("History terminal height INCOMPLETE: ${terminal.first}", terminal.first in 1..1000)
                assertTrue("History terminal must scroll internally", terminal.second)
                assertHistoryUx(scenario, HEADER_A, terminal.first)
                onActivity(scenario) { innerScroll(it, HEADER_A).scrollTo(0, 100_000) }
                InstrumentationRegistry.getInstrumentation().waitForIdleSync()
                val innerAfter = terminalState(scenario, HEADER_A)
                assertTrue("History terminal did not retain inner scroll", innerAfter.third > 0)
                val after = scrollAndRowY(scenario, HEADER_A)
                assertEquals(before.rowY, after.rowY)
                // Only the inline detail shares the history list's outer scroll.
                if (onActivityValue(scenario) { !it.findViewById<View>(R.id.paneEnd).isShown }) {
                    assertNestedHandoffToOuter(scenario, HEADER_A)
                }

                onActivity(scenario) { activity ->
                    assertEquals(fromDashboard, activity.navigation.navState)
                    activity.onBackPressedDispatcher.onBackPressed()
                    assertEquals(fromDashboard, activity.navigation.navState)
                }
                InstrumentationRegistry.getInstrumentation().waitForIdleSync()
                assertHistoryClosed(scenario)
                onActivity(scenario) { activity ->
                    activity.onBackPressedDispatcher.onBackPressed()
                    assertEquals(
                        StandbyNavigationState(StandbyDestination.STANDBY, StandbyDestination.STANDBY),
                        activity.navigation.navState,
                    )
                }
            } finally {
                clearHistorySync()
            }
        }
    }

    @Test
    fun broadcastStepperPlus_keepsScrollAndRowPosition() {
        autoStopDelta_keepsScrollAndRowPosition(delta = 1)
    }

    @Test
    fun broadcastStepperMinus_keepsScrollAndRowPosition() {
        autoStopDelta_keepsScrollAndRowPosition(delta = -1)
    }

    private fun autoStopDelta_keepsScrollAndRowPosition(delta: Int) {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            val original = snapshotMinutes()
            onActivity(scenario) { activity ->
                MiraxApp.instance.session.handle(SessionAction.SetBroadcastAutoStopMinutes(90))
                openPage(activity, StandbyDestination.BROADCAST)
            }
            InstrumentationRegistry.getInstrumentation().waitForIdleSync()
            try {
                onActivity(scenario) { activity ->
                    val column = autoStopRow(activity).parent as LinearLayout
                    column.addView(View(activity), LinearLayout.LayoutParams(1, pageScroll(activity).height))
                }
                InstrumentationRegistry.getInstrumentation().waitForIdleSync()
                val before = scrollAutoStopRowToVisible(scenario)
                assertTrue(
                    "Broadcast fixture INCOMPLETE: no scroll " +
                        "(child=${before.childH} view=${before.viewH})",
                    before.scrollY > 0,
                )
                assertTrue("Broadcast fixture INCOMPLETE: row not visible", before.rowVisible)
                val scrollId = outerScrollIdentity(scenario)
                val rowId = autoStopRowIdentity(scenario)
                onActivity(scenario) { autoStopButton(it, delta).performClick() }
                InstrumentationRegistry.getInstrumentation().waitForIdleSync()
                val after = autoStopReading(scenario)
                assertEquals(before.minutes + delta, after.minutes)
                assertEquals(scrollId, outerScrollIdentity(scenario))
                assertEquals(rowId, autoStopRowIdentity(scenario))
                assertTrue("RED: Broadcast stepper jumped to top", after.scrollY > 0)
                assertEquals(before.scrollY, after.scrollY)
                assertEquals(before.rowY, after.rowY)
            } finally {
                onActivity(scenario) { activity ->
                    MiraxApp.instance.session.handle(SessionAction.SetBroadcastAutoStopMinutes(original))
                    SessionHost.commit(activity)
                }
                InstrumentationRegistry.getInstrumentation().waitForIdleSync()
            }
        }
    }

    private data class ScrollRow(val scrollY: Int, val rowY: Int)

    private data class ScrollHeader(val scrollY: Int, val rowY: Int, val headerVisible: Boolean)

    private data class AutoStop(
        val minutes: Int,
        val scrollY: Int,
        val rowY: Int,
        val rowVisible: Boolean,
        val childH: Int,
        val viewH: Int,
    )

    private companion object {
        private const val HEADER_A = 0
        private const val HEADER_B = 1
        private const val FILLERS_EACH_SIDE = 12
    }

    private fun onActivity(scenario: ActivityScenario<MainActivity>, action: (MainActivity) -> Unit) {
        val failure = AtomicReference<Throwable?>(null)
        scenario.onActivity { activity ->
            try {
                action(activity)
            } catch (error: Throwable) {
                failure.set(error)
            }
        }
        failure.get()?.let { throw it }
    }

    private fun <T> onActivityValue(scenario: ActivityScenario<MainActivity>, action: (MainActivity) -> T): T {
        val out = AtomicReference<T?>(null)
        val failure = AtomicReference<Throwable?>(null)
        scenario.onActivity { activity ->
            try {
                out.set(action(activity))
            } catch (error: Throwable) {
                failure.set(error)
            }
        }
        failure.get()?.let { throw it }
        return requireNotNull(out.get())
    }

    private fun openPage(activity: MainActivity, target: StandbyDestination) {
        activity.navigation.openPage(target)
    }

    private fun historySize(): Int {
        val out = AtomicReference<Int?>(null)
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            out.set(MiraxApp.instance.session.snapshot().connectionRuns.size)
        }
        return requireNotNull(out.get())
    }

    private fun clearHistorySync() {
        repeat(3) {
            InstrumentationRegistry.getInstrumentation().runOnMainSync {
                MiraxApp.instance.session.handle(SessionAction.ClearConnectionHistory)
            }
            // Clear persists on an IO scheduler; settle so a stale clear cannot wipe the next seed.
            val start = SystemClock.elapsedRealtime()
            while (SystemClock.elapsedRealtime() - start < 10_000L) {
                if (historySize() == 0) {
                    Thread.sleep(500)
                    if (historySize() == 0) return
                }
                Thread.sleep(100)
            }
        }
        throw AssertionError("History clear did not settle")
    }

    private fun seedHistoryWithFillers() {
        clearHistorySync()
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            val session = MiraxApp.instance.session
            for (index in 0 until FILLERS_EACH_SIDE) {
                session.handle(SessionAction.BeginConnectionRun("history-fill-bottom-$index"))
                session.handle(SessionAction.AppendConnectionLog("filler $index"))
                session.handle(SessionAction.FinishConnectionRun(false, emptyList()))
            }
            session.handle(SessionAction.BeginConnectionRun("history-red-target-a"))
            repeat(200) { index -> session.handle(SessionAction.AppendConnectionLog("target a log line $index")) }
            session.handle(SessionAction.FinishConnectionRun(false, listOf(ConnectionRunFact("outcome", "closed"))))
            session.handle(SessionAction.BeginConnectionRun("history-red-target-b"))
            repeat(200) { index -> session.handle(SessionAction.AppendConnectionLog("target b log line $index")) }
            session.handle(SessionAction.FinishConnectionRun(true, listOf(ConnectionRunFact("outcome", "played"))))
            for (index in 0 until FILLERS_EACH_SIDE) {
                session.handle(SessionAction.BeginConnectionRun("history-fill-top-$index"))
                session.handle(SessionAction.AppendConnectionLog("filler top $index"))
                session.handle(SessionAction.FinishConnectionRun(false, emptyList()))
            }
        }
        val start = SystemClock.elapsedRealtime()
        val expected = FILLERS_EACH_SIDE * 2 + 2
        while (SystemClock.elapsedRealtime() - start < 10_000L) {
            if (historySize() == expected) return
            Thread.sleep(100)
        }
        throw AssertionError("History seed INCOMPLETE: size=${historySize()}")
    }

    private fun pageScroll(activity: MainActivity): ScrollView =
        activity.findViewById<FrameLayout>(R.id.pageStart).getChildAt(0) as ScrollView

    private fun headers(activity: MainActivity): List<View> {
        val found = mutableListOf<View>()
        fun walk(view: View) {
            val description = view.contentDescription?.toString().orEmpty()
            if (view.isClickable && description.startsWith("history-red-target-")) {
                found.add(view)
            }
            if (view is ViewGroup) {
                for (index in 0 until view.childCount) walk(view.getChildAt(index))
            }
        }
        walk(activity.findViewById(R.id.pageStart))
        return found.sortedBy { it.contentDescription.toString() }
    }

    private fun targetHeaderCount(scenario: ActivityScenario<MainActivity>): Int =
        onActivityValue(scenario) { headers(it).size }

    private fun rowYOnScreen(view: View): Int {
        val at = IntArray(2)
        view.getLocationOnScreen(at)
        return at[1]
    }

    private fun headerVisibleOnScreen(view: View): Boolean {
        val rect = Rect()
        return view.getGlobalVisibleRect(rect) && !rect.isEmpty
    }

    private fun scrollAndRowY(scenario: ActivityScenario<MainActivity>, index: Int): ScrollRow =
        onActivityValue(scenario) { activity ->
            ScrollRow(pageScroll(activity).scrollY, rowYOnScreen(headers(activity)[index]))
        }

    private fun scrollHeaderToVisible(scenario: ActivityScenario<MainActivity>, index: Int, marginPx: Int): ScrollHeader {
        val measured = onActivityValue(scenario) { activity ->
            val scroll = pageScroll(activity)
            val header = headers(activity)[index]
            val rect = Rect()
            header.getDrawingRect(rect)
            scroll.offsetDescendantRectToMyCoords(header, rect)
            val childH = (scroll.getChildAt(0)?.height ?: 0)
            Pair(Pair(rect.top, (childH - scroll.height).coerceAtLeast(0)), rowYOnScreen(header))
        }
        val rectTop = measured.first.first
        val maxScroll = measured.first.second
        val desired = (rectTop - marginPx).coerceIn(1, (maxScroll - 1).coerceAtLeast(1))
        onActivity(scenario) { activity -> pageScroll(activity).scrollTo(0, desired) }
        InstrumentationRegistry.getInstrumentation().waitForIdleSync()
        return onActivityValue(scenario) { activity ->
            val scroll = pageScroll(activity)
            val header = headers(activity)[index]
            ScrollHeader(scroll.scrollY, rowYOnScreen(header), headerVisibleOnScreen(header))
        }
    }

    /**
     * Verifies no fixture row is selected and no detail terminal is attached.
     * @param scenario The active History scenario.
     */
    private fun assertHistoryClosed(scenario: ActivityScenario<MainActivity>) = onActivity(scenario) { activity ->
        assertTrue(headers(activity).none { it.isSelected })
        assertNull(activity.window.decorView.findViewWithTag<ScrollView>("history-terminal"))
    }

    /**
     * Verifies the expected fixture row is the sole selection and shows its own log.
     * @param scenario The active History scenario.
     * @param index The expected row index among the fixture headers.
     */
    private fun assertHistorySelection(scenario: ActivityScenario<MainActivity>, index: Int) =
        onActivity(scenario) { activity ->
            assertEquals(StandbyDestination.HISTORY, activity.navigation.page)
            val rows = headers(activity)
            assertEquals(listOf(rows[index]), rows.filter { it.isSelected })
            val log = innerScroll(activity, index).getChildAt(0) as TextView
            val marker = if (index == HEADER_A) "target a log line " else "target b log line "
            assertTrue("History detail must show the selected run", log.text.contains(marker))
        }

    /**
     * @param activity The activity hosting History.
     * @param index The fixture row index used when detail is inline.
     * @return The inline row container or the end pane's content host.
     */
    private fun historyDetailRoot(activity: MainActivity, index: Int): View =
        if (activity.findViewById<View>(R.id.paneEnd).isShown) {
            activity.findViewById(R.id.pageEnd)
        } else {
            headers(activity)[index].parent as View
        }

    private fun innerScroll(activity: MainActivity, index: Int): ScrollView =
        requireNotNull(historyDetailRoot(activity, index).findViewWithTag("history-terminal"))

    private data class HistoryUxSetup(val screenHeightDp: Int, val density: Float)

    /** History UX acceptance on the already-open row; leaves row open and modes collapsed. */
    private fun assertHistoryUx(scenario: ActivityScenario<MainActivity>, index: Int, terminalHeight: Int) {
        val setup = onActivityValue(scenario) { activity ->
            val host = headers(activity)[index].contentDescription.toString().split(",").first().trim()
            val run = MiraxApp.instance.session.snapshot().connectionRuns
                .firstOrNull { it.remoteHost == host }
                ?: error("History UX fixture INCOMPLETE: no run for $host")
            val modes = run.configuration.firstOrNull { it.label == "standard modes" }
                ?.value.orEmpty().split(", ").filter { it.isNotBlank() }
            check(modes.size > 3) { "History UX fixture INCOMPLETE: standard modes <=3 for $host" }
            val preview = modes.take(3)
            val more = activity.getString(R.string.history_standard_modes_more, modes.size - preview.size)
            val less = activity.getString(R.string.history_standard_modes_less)
            val collapsed = activity.getString(R.string.history_collapsed)
            val expanded = activity.getString(R.string.history_expanded)
            val logHint = activity.getString(R.string.history_log_hint)
            val modesLabel = activity.getString(R.string.fact_standard_modes)
            val muted = activity.getColor(R.color.mirax_muted)
            fun isBold(view: TextView): Boolean =
                ((view.typeface?.style ?: android.graphics.Typeface.NORMAL) and android.graphics.Typeface.BOLD) != 0 ||
                    view.paint.isFakeBoldText
            val frame = historyDetailRoot(activity, index)
            val labelViews = shownTextViews(frame).filter { it.text.toString() == modesLabel }
            check(labelViews.size == 1) { "Standard modes label count=${labelViews.size}, need 1 <$modesLabel>" }
            check(labelViews.single().currentTextColor == muted) { "Standard modes label must use mirax_muted" }
            check(!isBold(labelViews.single())) { "Standard modes label must be nonbold" }
            val refLabel = activity.getString(R.string.fact_broadcast_name)
            val refViews = shownTextViews(frame).filter { it.text.toString() == refLabel }
            check(refViews.size == 1) { "Reference label count=${refViews.size}, need 1 <$refLabel>" }
            check(refViews.single().currentTextColor == labelViews.single().currentTextColor) {
                "Standard modes label color must match ordinary Settings labels"
            }
            check(!isBold(refViews.single())) { "Reference label fixture INCOMPLETE: bold <$refLabel>" }
            val toggle = requireNotNull(frame.findViewWithTag<TextView>("history-standard-modes"))
            val modesColumn = toggle.parent as View

            /** @return Visible mode values and the disclosure label in display order. */
            fun visibleModeLines(): List<String> = shownTextViews(modesColumn).flatMap { it.text.toString().lines() }

            check(toggle.stateDescription.toString() == collapsed) {
                "History modes must start collapsed, got ${toggle.stateDescription}"
            }
            check(visibleModeLines() == preview + more) { "History modes must show only the preview and more control" }
            toggle.performClick()
            check(toggle.stateDescription.toString() == expanded) {
                "History modes must expand, got ${toggle.stateDescription}"
            }
            check(visibleModeLines() == preview + less + modes.drop(preview.size)) {
                "History modes must show the preview, less control and remaining modes in order"
            }
            toggle.performClick()
            check(toggle.stateDescription.toString() == collapsed) {
                "History modes must re-collapse, got ${toggle.stateDescription}"
            }
            check(visibleModeLines() == preview + more) { "History modes must hide the extra modes again" }
            val terminal = frame.findViewWithTag<ScrollView>("history-terminal")
            val hintViews = shownTextViews(frame).filter { it.text.toString() == logHint }
            check(hintViews.size == 1) { "History log hint count=${hintViews.size}, need 1" }
            var parent = hintViews.single().parent as? View
            while (parent != null && parent !== frame) {
                check(parent !== terminal) { "History log hint must sit outside history-terminal" }
                parent = parent.parent as? View
            }
            HistoryUxSetup(activity.resources.configuration.screenHeightDp, activity.resources.displayMetrics.density)
        }
        val heightDp = (terminalHeight / setup.density).toInt()
        InstrumentationRegistry.getInstrumentation().sendStatus(2, android.os.Bundle().apply {
            putString("history_terminal", "h=${terminalHeight}px (${heightDp}dp) screen=${setup.screenHeightDp}dp")
        })
        val dp220 = (220 * setup.density).toInt()
        val dp280 = (280 * setup.density).toInt()
        assertTrue(
            "History terminal too tall: ${terminalHeight}px (${heightDp}dp), cap 280dp",
            terminalHeight <= dp280 + 1,
        )
        if (setup.screenHeightDp / 2 >= 220) {
            assertTrue(
                "History terminal too short: ${terminalHeight}px (${heightDp}dp), need 220..280dp",
                terminalHeight >= dp220 - 1,
            )
        }
        InstrumentationRegistry.getInstrumentation().waitForIdleSync()
    }

    private fun shownTextViews(root: View): List<TextView> {
        val out = mutableListOf<TextView>()
        fun walk(view: View) {
            if (view is TextView && view.visibility == View.VISIBLE) out.add(view)
            if (view is ViewGroup) for (i in 0 until view.childCount) walk(view.getChildAt(i))
        }
        walk(root)
        return out
    }

    private fun terminalState(scenario: ActivityScenario<MainActivity>, index: Int): Triple<Int, Boolean, Int> =
        onActivityValue(scenario) { activity ->
            val terminal = innerScroll(activity, index)
            Triple(
                terminal.height,
                (terminal.getChildAt(0)?.height ?: 0) > terminal.height,
                terminal.scrollY,
            )
        }

    private data class TerminalGeometry(val bounds: Rect, val innerMax: Int, val outerRoom: Int)

    /** One real gesture through the decor root; inner hits boundary and same stream moves outer. */
    private fun assertNestedHandoffToOuter(scenario: ActivityScenario<MainActivity>, index: Int) {
        val geometry = onActivityValue(scenario) { activity ->
            val terminal = innerScroll(activity, index)
            val outer = pageScroll(activity)
            outer.scrollTo(0, outer.scrollY + rowYOnScreen(terminal) - rowYOnScreen(outer))
            val bounds = Rect()
            check(terminal.getGlobalVisibleRect(bounds)) { "History terminal fixture INCOMPLETE: not visible" }
            val innerMax = requireNotNull(terminal.getChildAt(0)).height - terminal.height
            val outerRoom = requireNotNull(outer.getChildAt(0)).height - outer.height - outer.scrollY
            TerminalGeometry(bounds, innerMax, outerRoom)
        }
        val bounds = geometry.bounds
        val inset = (bounds.height() / 5).coerceAtLeast(16)
        assertTrue(
            "History terminal fixture INCOMPLETE: insufficient drag or scroll range",
            bounds.height() - inset * 2 > 80 && geometry.innerMax > 80 && geometry.outerRoom > 80,
        )
        val primed = onActivityValue(scenario) { activity ->
            val terminal = innerScroll(activity, index)
            terminal.scrollTo(0, geometry.innerMax - 32)
            terminal.scrollY to pageScroll(activity).scrollY
        }
        assertEquals("History terminal fixture INCOMPLETE: could not prime", geometry.innerMax - 32, primed.first)
        val rootX = bounds.centerX().toFloat()
        val rootStartY = (bounds.bottom - inset).toFloat()
        val rootEndY = (bounds.top + inset).toFloat()
        val moved = onActivityValue(scenario) { activity ->
            val decor = activity.window.decorView
            val downTime = SystemClock.uptimeMillis()
            var dispatched = true
            var eventTime = downTime
            fun send(action: Int, y: Float) {
                eventTime += 8
                var event: MotionEvent? = null
                try {
                    event = MotionEvent.obtain(downTime, eventTime, action, rootX, y, 0).apply {
                        source = InputDevice.SOURCE_TOUCHSCREEN
                    }
                    dispatched = decor.dispatchTouchEvent(event) && dispatched
                } finally {
                    event?.recycle()
                }
            }
            send(MotionEvent.ACTION_DOWN, rootStartY)
            val steps = 24
            for (step in 1..steps) {
                send(MotionEvent.ACTION_MOVE, rootStartY + (rootEndY - rootStartY) * step / steps)
            }
            val innerAtBoundary = innerScroll(activity, index).scrollY
            val outerDuringStream = pageScroll(activity).scrollY
            send(MotionEvent.ACTION_UP, rootEndY)
            Triple(dispatched, innerAtBoundary, outerDuringStream)
        }
        InstrumentationRegistry.getInstrumentation().waitForIdleSync()
        assertEquals(
            "Terminal gesture missed inner boundary during stream; dispatched=${moved.first} " +
                "inner ${primed.first} -> ${moved.second}/${geometry.innerMax} " +
                "outer ${primed.second} -> ${moved.third}",
            geometry.innerMax,
            moved.second,
        )
        assertTrue(
            "Terminal gesture did not continue scrolling the page during stream; dispatched=${moved.first} " +
                "inner ${primed.first} -> ${moved.second}/${geometry.innerMax} " +
                "outer ${primed.second} -> ${moved.third}",
            moved.third > primed.second,
        )
    }

    private fun snapshotMinutes(): Int {
        val out = AtomicReference<Int?>(null)
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            out.set(MiraxApp.instance.session.snapshot().broadcastAutoStopMinutes)
        }
        return requireNotNull(out.get())
    }

    private fun autoStopRow(activity: MainActivity): LinearLayout {
        val label = activity.findViewById<FrameLayout>(R.id.pageStart)
            .findViewWithTag<TextView>("auto-stop")
        return requireNotNull(label).parent as LinearLayout
    }

    private fun autoStopButton(activity: MainActivity, delta: Int): View =
        requireNotNull(autoStopRow(activity).findViewWithTag(if (delta < 0) "auto-stop-decrease" else "auto-stop-increase"))

    private fun autoStopReading(scenario: ActivityScenario<MainActivity>): AutoStop =
        onActivityValue(scenario) { activity ->
            val scroll = pageScroll(activity)
            val row = autoStopRow(activity)
            val label = row.findViewWithTag<TextView>("auto-stop")
            AutoStop(
                requireNotNull(label).text.toString().split(" ").first().toInt(),
                scroll.scrollY,
                rowYOnScreen(row),
                headerVisibleOnScreen(row),
                scroll.getChildAt(0)?.height ?: -1,
                scroll.height,
            )
        }

    private fun scrollAutoStopRowToVisible(scenario: ActivityScenario<MainActivity>): AutoStop {
        val measured = onActivityValue(scenario) { activity ->
            val scroll = pageScroll(activity)
            val row = autoStopRow(activity)
            val rect = Rect()
            row.getDrawingRect(rect)
            scroll.offsetDescendantRectToMyCoords(row, rect)
            val childH = (scroll.getChildAt(0)?.height ?: 0)
            Pair(Pair(rect.top, (childH - scroll.height).coerceAtLeast(0)), rowYOnScreen(row))
        }
        val rectTop = measured.first.first
        val maxScroll = measured.first.second
        val desired = (rectTop - 200).coerceIn(1, (maxScroll - 1).coerceAtLeast(1))
        onActivity(scenario) { activity -> pageScroll(activity).scrollTo(0, desired) }
        InstrumentationRegistry.getInstrumentation().waitForIdleSync()
        return autoStopReading(scenario)
    }

    private fun outerScrollIdentity(scenario: ActivityScenario<MainActivity>): Int =
        onActivityValue(scenario) { System.identityHashCode(pageScroll(it)) }

    private fun autoStopRowIdentity(scenario: ActivityScenario<MainActivity>): Int =
        onActivityValue(scenario) { System.identityHashCode(autoStopRow(it)) }
}
