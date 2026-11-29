package me.trinitrix.mirax.wfd

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View.MeasureSpec
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.FrameLayout
import androidx.test.annotation.UiThreadTest
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import me.trinitrix.mirax.wfd.DebugOverlayView.FrameNode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Exercises real overlay drawing and parent layout requests without launching an activity. */
@RunWith(AndroidJUnit4::class)
class DebugOverlayLayoutDeviceTest {
    private val frame = FrameNode("Decoder", 1111, 1080)

    /** A changed value must be visible even before another layout pass. */
    @Test
    @UiThreadTest
    fun sameGeometryValueChangeRedrawsWithoutRequestingLayout() {
        val (parent, overlay) = laidOutOverlay()
        val bounds = overlay.bounds()
        val before = Bitmap.createBitmap(bounds.width(), bounds.height(), Bitmap.Config.ARGB_8888)
        val after = Bitmap.createBitmap(bounds.width(), bounds.height(), Bitmap.Config.ARGB_8888)
        try {
            overlay.draw(Canvas(before))
            overlay.updateFrameTree(listOf(frame.copy(width = 8888)))
            val parentRequested = parent.isLayoutRequested
            val overlayRequested = overlay.isLayoutRequested
            assertEquals("Bounds before any new pass", bounds, overlay.bounds())
            overlay.draw(Canvas(after))
            assertFalse("Updated frame value must change visible pixels", before.sameAs(after))

            parent.measureAndLayout()
            assertEquals("Fixture: a value change has the same laid-out bounds", bounds, overlay.bounds())
            assertFalse(
                "Same-geometry update requested layout: parent=$parentRequested, overlay=$overlayRequested",
                parentRequested || overlayRequested,
            )
        } finally {
            before.recycle()
            after.recycle()
        }
    }

    /** An additional row must still cause a layout that grows the overlay. */
    @Test
    @UiThreadTest
    fun addedFrameRowRequestsLayoutAndGrowsBounds() {
        val (parent, overlay) = laidOutOverlay()
        val bounds = overlay.bounds()
        overlay.updateFrameTree(listOf(frame, FrameNode("Input", 1920, 1080)))

        assertTrue("New row must request layout on the overlay", overlay.isLayoutRequested)
        assertTrue("New row must request layout on the parent", parent.isLayoutRequested)
        assertEquals("Request alone does not change bounds", bounds, overlay.bounds())
        parent.measureAndLayout()
        assertTrue("New row must increase the measured overlay height", overlay.height > bounds.height())
    }

    /** The first same-row update after parent growth must resize a scrolled overlay. */
    @Test
    @UiThreadTest
    fun sameRowUpdateAfterParentGrowthResizesAndResetsScroll() {
        val (largeParent, reference) = laidOutOverlay()
        assertTrue(
            "Fixture: the stable 800 dp viewport must not cap content",
            reference.height < (largeParent.height * 0.88f).toInt(),
        )
        val parent = FrameLayout(reference.context)
        val shortHeight = (400 * parent.resources.displayMetrics.density).toInt()
        val widthSpec = MeasureSpec.makeMeasureSpec(largeParent.width, MeasureSpec.EXACTLY)
        val heightSpec = MeasureSpec.makeMeasureSpec(shortHeight, MeasureSpec.EXACTLY)
        fun layoutShortParent() {
            parent.measure(widthSpec, heightSpec)
            parent.layout(0, 0, parent.measuredWidth, parent.measuredHeight)
        }

        layoutShortParent()
        val overlay = DebugOverlayView(parent.context, null)
        parent.addView(overlay, FrameLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT))
        overlay.updateFrameTree(listOf(frame))
        layoutShortParent()
        val shortBounds = overlay.bounds()
        assertTrue(
            "Fixture: short overlay must be drawable and smaller than the reference",
            shortBounds.width() > 0 && shortBounds.height() in 1 until reference.height,
        )

        val before = Bitmap.createBitmap(overlay.width, overlay.height, Bitmap.Config.ARGB_8888)
        val after = Bitmap.createBitmap(overlay.width, overlay.height, Bitmap.Config.ARGB_8888)
        try {
            overlay.draw(Canvas(before))
            parent.swipeOverlayUp(overlay)
            overlay.draw(Canvas(after))
            assertFalse("Fixture: swipe must scroll drawn content", before.sameAs(after))
        } finally {
            before.recycle()
            after.recycle()
        }

        parent.measureAndLayout()
        assertEquals("Fixture: parent grew to the reference height", largeParent.height, parent.height)
        val updatedTree = listOf(frame.copy(width = 8888))
        overlay.updateFrameTree(updatedTree)
        // Reuse the same specs so the update has to request a second measure.
        parent.measureAndLayout()

        assertTrue("Same-row update must increase the overlay's actual height", overlay.height > shortBounds.height())
        reference.updateFrameTree(updatedTree)
        assertEquals("Resized overlay must match stable large bounds", reference.bounds(), overlay.bounds())
        val resized = Bitmap.createBitmap(overlay.width, overlay.height, Bitmap.Config.ARGB_8888)
        val unscrolled = Bitmap.createBitmap(reference.width, reference.height, Bitmap.Config.ARGB_8888)
        try {
            overlay.draw(Canvas(resized))
            reference.draw(Canvas(unscrolled))
            assertTrue("Resized overlay must match unscrolled pixels", unscrolled.sameAs(resized))
        } finally {
            resized.recycle()
            unscrolled.recycle()
        }
    }

    /**
     * Retained latency without a new sample must stay visible and be marked stale.
     *
     * Drives one nonzero sample, then an equivalent snapshot with an unchanged frame
     * count. Not yet run on a device; stale marking is the expected RED behavior.
     */
    @Test
    @UiThreadTest
    fun retainedLatencyWithoutNewSample_marksRowStale() {
        val (_, overlay) = laidOutOverlay()
        val sample = H264SurfaceDecoder.DebugStats(
            decoderName = "test.avc.decoder",
            inputWidth = 16,
            inputHeight = 16,
            inputFps = 30,
            outputWidth = 16,
            outputHeight = 16,
            framesDecoded = 1,
            framesDropped = 0,
            pendingFrames = 0,
            awaitingKeyframe = false,
            currentBitrateKbps = 100,
            currentFps = 30,
            submitToFrameMs = 37,
            submitToFrameSampleId = 1L,
        )
        val retained = sample.copy()

        overlay.updateDecoderStats(sample)
        val fresh = drawLatencyRow(overlay)
        assertTrue("Fresh sample must show its value, got $fresh", hasLatencyValue(fresh.value))
        assertFalse("Fresh row must not mark stale, got $fresh", hasStaleMarker(fresh))

        overlay.updateDecoderStats(retained)
        val stale = drawLatencyRow(overlay)
        assertTrue("Retained sample must keep its value, got $stale", hasLatencyValue(stale.value))
        assertTrue("Retained row must mark stale, got $stale", hasStaleMarker(stale))
        val stalePlotTitle = drawLatencyPlotTitle(overlay)
        assertTrue(
            "Retained plot must mark stale, got $stalePlotTitle",
            "stale" in stalePlotTitle.lowercase(),
        )

        overlay.updateDecoderStats(retained.copy(framesDecoded = 2))
        val staleAcrossFrames = drawLatencyRow(overlay)
        assertTrue(
            "Unchanged ID must stay stale across frame advance, got $staleAcrossFrames",
            hasStaleMarker(staleAcrossFrames),
        )
        assertTrue(
            "Unchanged ID must keep its value, got $staleAcrossFrames",
            hasLatencyValue(staleAcrossFrames.value),
        )

        overlay.updateDecoderStats(sample.copy(submitToFrameSampleId = 2L))
        val freshSameMs = drawLatencyRow(overlay)
        assertTrue(
            "New same-ms ID must show its value, got $freshSameMs",
            hasLatencyValue(freshSameMs.value),
        )
        assertFalse(
            "New same-ms ID must not mark stale, got $freshSameMs",
            hasStaleMarker(freshSameMs),
        )

        overlay.updateDecoderStats(sample.copy(submitToFrameSampleId = 0L, submitToFrameMs = 0))
        val reset = drawLatencyRow(overlay)
        assertTrue("Reset must report no sample, got $reset", "no sample" in reset.value.lowercase())
        assertFalse("Reset must not show a value, got $reset", hasLatencyValue(reset.value))
        val resetPlotTitle = drawLatencyPlotTitle(overlay)
        assertTrue(
            "Reset plot must report no sample, got $resetPlotTitle",
            "no sample" in resetPlotTitle.lowercase(),
        )

        val (_, single) = laidOutOverlay()
        single.updateDecoderStats(sample)
        val points = drawLatencyPlotPoints(single)
        assertTrue("Isolated fresh point must draw at its slot, got $points", points.isNotEmpty())
    }

    /** Drawn key/value text of the Latency row. */
    private data class LatencyRow(val key: String, val value: String)

    /**
     * Checks the semantic latency value without constraining whole-row formatting.
     *
     * @param value drawn value text
     * @return true when the value carries 37 ms as a standalone token
     */
    private fun hasLatencyValue(value: String): Boolean =
        Regex("""(^|\s)37\s*ms($|\s)""").containsMatchIn(value)

    /**
     * Checks either drawn call for a stale marker without fixing its position.
     *
     * @param row drawn Latency key/value text
     * @return true when key or value contains a stale token
     */
    private fun hasStaleMarker(row: LatencyRow): Boolean =
        "stale" in (row.key + " " + row.value).lowercase()

    /**
     * Records the drawn Latency plot title.
     *
     * @param overlay laid-out overlay under test
     * @return the LATENCY plot title text
     */
    private fun drawLatencyPlotTitle(overlay: DebugOverlayView): String {
        val bitmap = Bitmap.createBitmap(overlay.width, overlay.height, Bitmap.Config.ARGB_8888)
        try {
            val texts = mutableListOf<String>()
            val recorder = object : Canvas(bitmap) {
                override fun drawText(text: String, x: Float, y: Float, paint: Paint) {
                    texts.add(text)
                    super.drawText(text, x, y, paint)
                }
            }
            overlay.draw(recorder)
            return texts.first { it.startsWith("LATENCY") }
        } finally {
            bitmap.recycle()
        }
    }

    /**
     * Records isolated latency plot points drawn via the shared Canvas seam.
     *
     * @param overlay laid-out overlay under test
     * @return drawn point coordinates
     */
    private fun drawLatencyPlotPoints(overlay: DebugOverlayView): List<Pair<Float, Float>> {
        val bitmap = Bitmap.createBitmap(overlay.width, overlay.height, Bitmap.Config.ARGB_8888)
        try {
            val points = mutableListOf<Pair<Float, Float>>()
            val recorder = object : Canvas(bitmap) {
                override fun drawPoint(x: Float, y: Float, paint: Paint) {
                    points.add(x to y)
                    super.drawPoint(x, y, paint)
                }
            }
            overlay.draw(recorder)
            return points
        } finally {
            bitmap.recycle()
        }
    }

    /**
     * Draws the overlay and records the two drawText calls on the Latency baseline.
     *
     * @param overlay laid-out overlay under test
     * @return key text and value text drawn for the Latency row
     */
    private fun drawLatencyRow(overlay: DebugOverlayView): LatencyRow {
        val bitmap = Bitmap.createBitmap(overlay.width, overlay.height, Bitmap.Config.ARGB_8888)
        try {
            val texts = mutableListOf<Pair<Float, String>>()
            val recorder = object : Canvas(bitmap) {
                override fun drawText(text: String, x: Float, y: Float, paint: Paint) {
                    texts.add(y to text)
                    super.drawText(text, x, y, paint)
                }
            }
            overlay.draw(recorder)
            val keyCall = texts.first { it.second.startsWith("Latency") }
            val valueCall = texts.first { it.first == keyCall.first && it.second != keyCall.second }
            return LatencyRow(keyCall.second, valueCall.second)
        } finally {
            bitmap.recycle()
        }
    }

    /**
     * Sends an upward swipe starting below the title so the overlay scrolls rather than moves.
     *
     * @param overlay child receiving the gesture
     */
    private fun FrameLayout.swipeOverlayUp(overlay: DebugOverlayView) {
        val x = overlay.left + overlay.width / 2f
        val startY = overlay.top + overlay.height * 0.75f
        val endY = overlay.top + overlay.height * 0.25f
        val downTime = SystemClock.uptimeMillis()
        val steps = listOf(
            MotionEvent.ACTION_DOWN to startY,
            MotionEvent.ACTION_MOVE to endY,
            MotionEvent.ACTION_UP to endY,
        )
        for ((action, y) in steps) {
            val event = MotionEvent.obtain(downTime, SystemClock.uptimeMillis(), action, x, y, 0)
            try {
                assertTrue("Fixture: overlay must consume swipe action $action", dispatchTouchEvent(event))
            } finally {
                event.recycle()
            }
        }
    }

    /** Lays out an uncapped wrap-content overlay and checks both layout flags start clean. */
    private fun laidOutOverlay(): Pair<FrameLayout, DebugOverlayView> {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val parent = FrameLayout(context)
        parent.measureAndLayout() // Set the parent height before the overlay calculates its viewport cap.
        val overlay = DebugOverlayView(context, null)
        parent.addView(overlay, FrameLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT))
        overlay.updateFrameTree(listOf(frame))
        parent.measureAndLayout()

        assertTrue(
            "Fixture: overlay must be laid out and drawable",
            overlay.isLaidOut && overlay.width > 0 && overlay.height > 0,
        )
        assertFalse("Fixture: parent starts with clean layout", parent.isLayoutRequested)
        assertFalse("Fixture: overlay starts with clean layout", overlay.isLayoutRequested)
        return parent to overlay
    }

    /** Runs the actual view hierarchy measure/layout with room for every row. */
    private fun FrameLayout.measureAndLayout() {
        val size = (800 * resources.displayMetrics.density).toInt()
        val spec = MeasureSpec.makeMeasureSpec(size, MeasureSpec.EXACTLY)
        measure(spec, spec)
        layout(0, 0, measuredWidth, measuredHeight)
    }

    /** Captures the actual laid-out view edges. */
    private fun DebugOverlayView.bounds(): Rect = Rect(left, top, right, bottom)
}
