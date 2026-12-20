package me.trinitrix.mirax.ui.home

import android.graphics.Rect
import android.os.SystemClock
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
 * Overflow from filler rows, not the terminal. The detail opens its 200-line log as a child page.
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
                assertHistoryLog(scenario, HEADER_B)
                val before = scrollHeaderToVisible(scenario, HEADER_A, 200)
                assertTrue("History fixture INCOMPLETE: no nonzero scroll", before.scrollY > 0)
                assertTrue("History fixture INCOMPLETE: header not visible", before.headerVisible)
                onActivity(scenario) { headers(it)[HEADER_A].performClick() }
                InstrumentationRegistry.getInstrumentation().waitForIdleSync()
                assertHistorySelection(scenario, HEADER_A)
                assertHistoryDetailUx(scenario, HEADER_A)
                val after = scrollAndRowY(scenario, HEADER_A)
                assertEquals(before.rowY, after.rowY)
                assertHistoryLog(scenario, HEADER_A)
                val afterLog = scrollAndRowY(scenario, HEADER_A)
                assertEquals(before.rowY, afterLog.rowY)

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
     * Verifies no fixture row is selected and its detail link is detached.
     * @param scenario The active History scenario.
     */
    private fun assertHistoryClosed(scenario: ActivityScenario<MainActivity>) = onActivity(scenario) { activity ->
        assertTrue(headers(activity).none { it.isSelected })
        assertNull(activity.window.decorView.findViewWithTag<View>("history-open-log"))
    }

    /**
     * Verifies the expected fixture row is the sole selection and owns the detail link.
     * @param scenario The active History scenario.
     * @param index The expected row index among the fixture headers.
     */
    private fun assertHistorySelection(scenario: ActivityScenario<MainActivity>, index: Int) =
        onActivity(scenario) { activity ->
            assertEquals(StandbyDestination.HISTORY, activity.navigation.page)
            val rows = headers(activity)
            assertEquals(listOf(rows[index]), rows.filter { it.isSelected })
            requireNotNull(historyDetailRoot(activity, index).findViewWithTag<View>("history-open-log")) {
                "History detail must link to the selected log"
            }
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

    /** History detail UX on the already-open row; leaves row open and modes collapsed. */
    private fun assertHistoryDetailUx(scenario: ActivityScenario<MainActivity>, index: Int) =
        onActivity(scenario) { activity ->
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
        }

    /**
     * Opens the selected run's log child page, checks its inner terminal, and returns.
     * @param scenario The active History scenario.
     * @param index The selected fixture row index.
     */
    private fun assertHistoryLog(scenario: ActivityScenario<MainActivity>, index: Int) {
        onActivity(scenario) { activity ->
            val link = requireNotNull(historyDetailRoot(activity, index).findViewWithTag<View>("history-open-log"))
            link.performClick()
        }
        InstrumentationRegistry.getInstrumentation().waitForIdleSync()
        val marker = if (index == HEADER_A) "target a log line " else "target b log line "
        onActivity(scenario) { activity ->
            assertEquals(StandbyDestination.HISTORY_LOG, activity.navigation.page)
            val terminal = requireNotNull(activity.window.decorView.findViewWithTag<ScrollView>("history-terminal"))
            val log = terminal.getChildAt(0) as TextView
            assertTrue("History log must show the selected run", log.text.contains(marker))
            val page = ancestorTagged(terminal, StandbyDestination.HISTORY_LOG)
            requireNotNull(page) { "History terminal must sit inside the log page" }
            val hint = activity.getString(R.string.history_log_hint)
            val hints = shownTextViews(page).filter { it.text.toString() == hint }
            assertEquals("History log hint count=${hints.size}, need 1", 1, hints.size)
            var parent = hints.single().parent as? View
            while (parent != null && parent !== page) {
                check(parent !== terminal) { "History log hint must sit outside history-terminal" }
                parent = parent.parent as? View
            }
            assertTrue("History terminal height INCOMPLETE: ${terminal.height}", terminal.height > 0)
            val pageScroll = page as? ScrollView
            requireNotNull(pageScroll) { "History log page must own the page scroller" }
            assertTrue(
                "History log page must scroll its terminal: content=${pageScroll.getChildAt(0)?.height} page=${pageScroll.height}",
                (pageScroll.getChildAt(0)?.height ?: 0) > pageScroll.height,
            )
            pageScroll.scrollTo(0, 100_000)
        }
        InstrumentationRegistry.getInstrumentation().waitForIdleSync()
        onActivity(scenario) { activity ->
            val terminal = requireNotNull(activity.window.decorView.findViewWithTag<ScrollView>("history-terminal"))
            val page = requireNotNull(ancestorTagged(terminal, StandbyDestination.HISTORY_LOG)) as ScrollView
            assertTrue("History log page did not scroll", page.scrollY > 0)
            activity.onBackPressedDispatcher.onBackPressed()
        }
        InstrumentationRegistry.getInstrumentation().waitForIdleSync()
        assertHistorySelection(scenario, index)
    }

    /** @return the nearest ancestor carrying [tag], or null when detached from it. */
    private fun ancestorTagged(start: View, tag: Any): View? {
        var cursor = start.parent as? View
        while (cursor != null) {
            if (cursor.tag == tag) return cursor
            cursor = cursor.parent as? View
        }
        return null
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
