package me.trinitrix.mirax.ui.projection

import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Rect
import android.os.Bundle
import android.os.IBinder
import android.os.SystemClock
import android.util.Log
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.widget.FrameLayout
import androidx.core.view.children
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.google.common.truth.Truth.assertThat
import me.trinitrix.mirax.MiraxApp
import me.trinitrix.mirax.SessionHost
import me.trinitrix.mirax.baseline.DeviceBaseline
import me.trinitrix.mirax.mock.MockProjection
import me.trinitrix.mirax.mock.MockProjectionRule
import me.trinitrix.mirax.session.ControlPanelEntry
import me.trinitrix.mirax.session.PictureRotationReport
import me.trinitrix.mirax.session.PictureScale
import me.trinitrix.mirax.session.SessionAction
import me.trinitrix.mirax.session.VideoMode
import java.io.File
import kotlin.math.abs
import kotlin.math.min
import kotlin.math.roundToInt
import org.junit.Test
import org.junit.runner.RunWith

/** Observes a static mock picture through real Activity rotation and display composition. */
@RunWith(AndroidJUnit4::class)
class PictureRotationLayoutTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val app = ApplicationProvider.getApplicationContext<MiraxApp>()

    /** Switching from clone to Extend must resize the existing picture without a rotation or panel action. */
    @Test
    fun proportional_sourceReselectsMode_repositionsVisiblePicture() {
        val clone = VideoMode(1600, 1200, 60)
        val extend = VideoMode(1920, 1200, 60)
        MockProjectionRule(
            MockProjection.Scenario(mode = clone, panelExpanded = false),
            offeredModes = setOf(clone, extend),
        ).launch { active ->
            val before = scene(active)
            assertThat(before.scale).isEqualTo(PictureScale.PROPORTIONAL)
            assertThat(before.mode).isEqualTo(clone)
            assertThat(before.picture).isEqualTo(before.expectedPicture(clone))

            active.onActivity { SessionHost.dispatchConnectionEvent(it, SessionAction.SourceSelectedMode(extend)) }
            val after = scene(active)
            assertThat(after.mode).isEqualTo(extend)
            assertThat(after.panel).isEqualTo(before.panel)
            assertThat(after.picture).isEqualTo(after.expectedPicture(extend))

            // A late selection must not render into the retiring host before onDestroy.
            active.onActivity { activity ->
                val surface = pictureSurface(activity)
                activity.finish()
                assertThat(activity.isFinishing).isTrue()
                val latest = SessionHost.dispatchConnectionEvent(activity, SessionAction.SourceSelectedMode(clone))
                assertThat(latest.selectedMode).isEqualTo(clone)
                assertThat(surface.layoutParams.width).isEqualTo(after.requestedWidth)
                assertThat(surface.layoutParams.height).isEqualTo(after.requestedHeight)
            }
        }
    }

    /** A round trip must converge without changing scale or submitting replacement picture frames. */
    @Test
    fun proportional_rotationRoundTrip_keepsStaticPictureCentered() = verifyRotationSequence(
        listOf("before" to 0, "rotated" to 1, "returned" to 0),
    )

    /** Repeated quarter turns and same-axis half turns must not leave a stale picture. */
    @Test
    fun proportional_twentyRotations_keepsStaticPictureCentered() {
        val rotations = listOf(1, 3, 2, 0)
        verifyRotationSequence(listOf("before" to 0) + List(20) { index ->
            "turn-${index + 1}" to rotations[index % rotations.size]
        })
    }

    /**
     * Times each turn from the WM response, or from the checkpoint when no turn is requested.
     * @param checkpoints Ordered display rotations and their artifact labels.
     */
    private fun verifyRotationSequence(checkpoints: List<Pair<String, Int>>) {
        val session = app.session
        val original = session.snapshot()
        val originalSettings = session.exportSettings()
        val preferences = app.getSharedPreferences("mirax_session", Context.MODE_PRIVATE)
        val persisted = preferences.all.toMap()
        val displayRotation = TestDisplayRotation(app)
        val artifacts = File(DeviceBaseline.evidenceDir(app), "picture-rotation-${SystemClock.elapsedRealtime()}")
        check(artifacts.isDirectory || artifacts.mkdirs()) { "Cannot create $artifacts" }
        val timeline = File(artifacts, "timeline.txt")
        val painter = StaticPicture(timeline)
        Log.i(TAG, "Rotation tracer artifacts: $artifacts")
        instrumentation.sendStatus(0, Bundle().apply {
            putString("stream", "Rotation tracer artifacts: $artifacts\n")
        })
        displayRotation.use {
            AutoCloseable {
                instrumentation.runOnMainSync {
                    // Restore the tracer settings after the mock rule ends the session.
                    session.handle(SessionAction.SetPictureScale(original.pictureScale))
                    session.handle(SessionAction.SetOrientationLock(original.orientationLockEnabled))
                    session.handle(SessionAction.SetCameraCutoutAffectsLayout(original.cameraCutoutAffectsLayout))
                    session.handle(SessionAction.SetShowDebugOverlay(original.showDebugOverlay))
                    session.handle(SessionAction.SetControlPanelEntry(original.controlPanelEntry))
                    session.report(PictureRotationReport(displayRotation.originalDisplayRotation * 90))
                }
                restorePreferences(preferences, persisted)
            }.use {
                instrumentation.runOnMainSync {
                    session.handle(SessionAction.SetPictureScale(PictureScale.PROPORTIONAL))
                    session.handle(SessionAction.SetOrientationLock(false))
                    session.handle(SessionAction.SetCameraCutoutAffectsLayout(false))
                    session.handle(SessionAction.SetShowDebugOverlay(false))
                    session.handle(SessionAction.SetControlPanelEntry(ControlPanelEntry.VOLUME_KEYS))
                }
                displayRotation.launch(
                    0,
                    MockProjectionRule(MockProjection.Scenario(panelExpanded = false)),
                    panelVisible = false,
                ) { active ->
                    var initialActivity: PictureActivity? = null
                    var holder: SurfaceHolder? = null
                    AutoCloseable { instrumentation.runOnMainSync { holder?.removeCallback(painter) } }.use {
                        active.onActivity { activity ->
                            initialActivity = activity
                            holder = pictureSurface(activity).holder.also { it.addCallback(painter) }
                        }
                        val owner = checkNotNull(initialActivity)
                        awaitScene(active, owner, 0, artifacts, "initial")
                        painter.draw(checkNotNull(holder))
                        for ((label, rotation) in checkpoints) {
                            val startedAt = if (label == "before") {
                                SystemClock.uptimeMillis()
                            } else {
                                displayRotation.lockPicture(rotation, active, owner)
                            }
                            awaitScene(active, owner, rotation, artifacts, label, startedAt + TRANSITION_TIMEOUT_MS)
                            assertComposition(active, owner, rotation, artifacts, label)
                            active.onActivity { activity ->
                                assertThat(activity).isSameInstanceAs(owner)
                                val snapshot = session.snapshot()
                                assertThat(snapshot.selectedMode).isEqualTo(VideoMode(1920, 1080, 60))
                                assertThat(snapshot.pictureScale).isEqualTo(PictureScale.PROPORTIONAL)
                                assertThat(session.exportSettings().preferredMode).isEqualTo(originalSettings.preferredMode)
                                assertThat(snapshot.controlPanelExpanded).isFalse()
                            }
                        }
                    }
                }
            }
        }
    }

    /** @return the existing picture surface, without adding a production test accessor */
    private fun pictureSurface(activity: PictureActivity): SurfaceView =
        (activity.findViewById<FrameLayout>(android.R.id.content).getChildAt(0) as FrameLayout)
            .children.filterIsInstance<SurfaceView>().single()

    /** A read-only snapshot separates requested geometry, actual View bounds, and buffer bounds. */
    private data class Scene(
        val rotation: Int,
        val window: Rect,
        val stage: Rect,
        val padding: Rect,
        val panel: Rect,
        val picture: Rect,
        val buffer: Rect,
        val requestedWidth: Int,
        val requestedHeight: Int,
        val mode: VideoMode?,
        val scale: PictureScale,
        val ready: Boolean,
    ) {
        /**
         * @param source The expected negotiated mode, independent of the observed session.
         * @return The centered proportional rectangle in screen coordinates.
         */
        fun expectedPicture(source: VideoMode = VideoMode(1920, 1080, 60)): Rect {
            val factor = min(panel.width().toDouble() / source.width, panel.height().toDouble() / source.height)
            val width = (source.width * factor).roundToInt()
            val height = (source.height * factor).roundToInt()
            val left = panel.left + (panel.width() - width) / 2
            val top = panel.top + (panel.height() - height) / 2
            return Rect(left, top, left + width, top + height)
        }
    }

    /** @return current geometry; reading it never asks the app to lay out or refresh */
    private fun scene(scenario: ActivityScenario<PictureActivity>): Scene {
        var result: Scene? = null
        scenario.onActivity { activity ->
            val surface = pictureSurface(activity)
            val stage = surface.parent as FrameLayout
            val snapshot = app.session.snapshot()
            fun bounds(view: android.view.View): Rect {
                val location = IntArray(2)
                view.getLocationOnScreen(location)
                return Rect(location[0], location[1], location[0] + view.width, location[1] + view.height)
            }
            val panel = bounds(stage).apply {
                left += stage.paddingLeft
                top += stage.paddingTop
                right -= stage.paddingRight
                bottom -= stage.paddingBottom
            }
            result = Scene(
                rotation = checkNotNull(activity.display).rotation,
                window = Rect(activity.windowManager.currentWindowMetrics.bounds),
                stage = bounds(stage),
                padding = Rect(stage.paddingLeft, stage.paddingTop, stage.paddingRight, stage.paddingBottom),
                panel = panel,
                picture = bounds(surface),
                buffer = Rect(surface.holder.surfaceFrame),
                requestedWidth = surface.layoutParams.width,
                requestedHeight = surface.layoutParams.height,
                mode = snapshot.selectedMode,
                scale = snapshot.pictureScale,
                ready = surface.holder.surface.isValid && !stage.isLayoutRequested && !stage.isInLayout,
            )
        }
        return checkNotNull(result)
    }

    /**
     * @param scenario The projection allowed to own the display during capture.
     * @param owner The original Activity, never a replacement.
     * @param deadline The composition sample deadline; failure diagnostics do not contribute to the verdict.
     * @return A caller-owned image, or null if unavailable or too late.
     */
    private fun captureDisplay(
        scenario: ActivityScenario<PictureActivity>,
        owner: PictureActivity,
        deadline: Long = Long.MAX_VALUE,
    ): Bitmap? {
        if (SystemClock.uptimeMillis() >= deadline) return null
        val automation = instrumentation.uiAutomation
        lateinit var token: IBinder
        scenario.requirePictureFocus {
            check(it === owner) { "Projection was replaced before capture" }
            token = checkNotNull(it.window.decorView.windowToken)
        }
        if (SystemClock.uptimeMillis() >= deadline) return null
        val bitmap = automation.takeScreenshot()
        try {
            scenario.requirePictureFocus {
                check(it === owner && it.window.decorView.windowToken === token) { "Projection changed during capture" }
            }
            if (SystemClock.uptimeMillis() < deadline) return bitmap
        } catch (failure: Throwable) {
            bitmap?.recycle()
            throw failure
        }
        bitmap?.recycle()
        return null
    }

    /** Accepts a ready scene strictly before [deadline], using the turn's remaining time when supplied. */
    private fun awaitScene(
        scenario: ActivityScenario<PictureActivity>,
        owner: PictureActivity,
        rotation: Int,
        artifacts: File,
        label: String,
        deadline: Long = SystemClock.uptimeMillis() + TRANSITION_TIMEOUT_MS,
    ) {
        var last: Scene? = null
        while (SystemClock.uptimeMillis() < deadline) {
            last = scene(scenario)
            File(artifacts, "timeline.txt").appendText("${SystemClock.uptimeMillis()} $label transition $last\n")
            if (last.rotation == rotation && last.ready && !last.panel.isEmpty && last.picture.width() > 0 &&
                SystemClock.uptimeMillis() < deadline
            ) return
            val remaining = deadline - SystemClock.uptimeMillis()
            if (remaining <= 0) break
            SystemClock.sleep(minOf(25, remaining))
        }
        val failure = AssertionError("Display transition did not settle: target=$rotation scene=$last artifacts=$artifacts")
        Log.e(TAG, "$label transition failed", failure)
        try {
            captureDisplay(scenario, owner)?.let { bitmap ->
                try {
                    saveCapture(bitmap, artifacts, label)
                } finally {
                    bitmap.recycle()
                }
            }
        } catch (captureFailure: Throwable) {
            Log.e(TAG, "Could not retain $label transition capture", captureFailure)
            failure.addSuppressed(captureFailure)
        }
        throw failure
    }

    /** Check independent geometry and whole-display pixels without refreshing the static source. */
    private fun assertComposition(
        scenario: ActivityScenario<PictureActivity>,
        owner: PictureActivity,
        rotation: Int,
        artifacts: File,
        label: String,
    ) {
        val deadline = SystemClock.uptimeMillis() + 2_000
        var failure = "No display capture"
        var lastCapture: Bitmap? = null
        var lastScene: Scene? = null
        var primaryFailure: Throwable? = null
        try {
            do {
                val before = scene(scenario)
                val bitmap = captureDisplay(scenario, owner, deadline)
                if (bitmap != null) {
                    lastCapture?.recycle()
                    lastCapture = bitmap
                    lastScene = scene(scenario)
                    failure = when {
                        before != lastScene || lastScene.rotation != rotation || !lastScene.ready ->
                            "Geometry changed during capture"
                        else -> compositionProblem(lastScene, bitmap)
                    }.orEmpty()
                    File(artifacts, "timeline.txt").appendText(
                        "${SystemClock.uptimeMillis()} $label $lastScene expected=${lastScene.expectedPicture()} " +
                            "capture=${bitmap.width}x${bitmap.height} result=$failure\n",
                    )
                    if (failure.isEmpty()) {
                        if (SystemClock.uptimeMillis() < deadline) return
                        failure = "Composition exceeded the capture deadline"
                    }
                }
                val remaining = deadline - SystemClock.uptimeMillis()
                if (remaining <= 0) break
                SystemClock.sleep(minOf(25, remaining))
            } while (SystemClock.uptimeMillis() < deadline)
            throw AssertionError("$label: $failure; scene=$lastScene artifacts=$artifacts")
        } catch (error: Throwable) {
            primaryFailure = error
            throw error
        } finally {
            try {
                lastCapture?.let { saveCapture(it, artifacts, label) }
            } catch (captureFailure: Throwable) {
                Log.e(TAG, "Could not retain $label capture", captureFailure)
                val primary = primaryFailure ?: throw captureFailure
                if (primary !== captureFailure) primary.addSuppressed(captureFailure)
            } finally {
                lastCapture?.recycle()
                Log.i(TAG, "$label: $lastScene file=$artifacts/$label.png $failure")
            }
        }
    }

    /** Save a whole-display bitmap; the caller retains ownership and must recycle it. */
    private fun saveCapture(bitmap: Bitmap, artifacts: File, label: String) {
        File(artifacts, "$label.png").outputStream().use { output ->
            check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, output)) { "Cannot save display capture" }
        }
    }

    /** @return a user-visible geometry or compositor mismatch, or null when both agree */
    private fun compositionProblem(scene: Scene, bitmap: Bitmap): String? {
        val expected = scene.expectedPicture()
        if (abs(scene.picture.left - expected.left) > 2 || abs(scene.picture.top - expected.top) > 2 ||
            abs(scene.picture.right - expected.right) > 2 || abs(scene.picture.bottom - expected.bottom) > 2
        ) return "Picture bounds differ: expected=$expected scene=$scene"
        if (scene.requestedWidth != expected.width() || scene.requestedHeight != expected.height()) {
            return "Requested picture size differs: expected=$expected scene=$scene"
        }
        if (scene.buffer.width() != 1920 || scene.buffer.height() != 1080) return "Source buffer changed: $scene"
        if (scene.window.left != 0 || scene.window.top != 0 || !scene.window.contains(scene.panel)) {
            return "Tracer requires a full-display window: $scene"
        }
        val scaleX = bitmap.width.toDouble() / scene.window.width()
        val scaleY = bitmap.height.toDouble() / scene.window.height()
        if (abs(scaleX - scaleY) > 0.01) return "Capture orientation differs from logical window: $scene"
        val panelLeft = (scene.panel.left * scaleX).roundToInt()
        val panelRight = (scene.panel.right * scaleX).roundToInt().coerceAtMost(bitmap.width)
        val panelTop = (scene.panel.top * scaleY).roundToInt()
        val panelBottom = (scene.panel.bottom * scaleY).roundToInt().coerceAtMost(bitmap.height)
        for (fraction in listOf(0.25, 0.75)) {
            val x = ((expected.left + expected.width() * fraction) * scaleX).roundToInt()
            val y = ((expected.top + expected.height() * fraction) * scaleY).roundToInt()
            val row = panelLeft until panelRight
            val column = panelTop until panelBottom
            val left = row.firstOrNull { sameColor(bitmap.getPixel(it, y), Color.MAGENTA) }
            val right = row.lastOrNull { sameColor(bitmap.getPixel(it, y), Color.MAGENTA) }
            val top = column.firstOrNull { sameColor(bitmap.getPixel(x, it), Color.MAGENTA) }
            val bottom = column.lastOrNull { sameColor(bitmap.getPixel(x, it), Color.MAGENTA) }
            if (left == null || right == null || top == null || bottom == null ||
                abs(left / scaleX - expected.left) > 2 || abs((right + 1) / scaleX - expected.right) > 2 ||
                abs(top / scaleY - expected.top) > 2 || abs((bottom + 1) / scaleY - expected.bottom) > 2
            ) return "Composited border differs: expected=$expected markers=($left,$top,$right,$bottom) scene=$scene"
            val innerLeft = (left..right).firstOrNull { !sameColor(bitmap.getPixel(it, y), Color.MAGENTA) }
            val innerRight = (left..right).lastOrNull { !sameColor(bitmap.getPixel(it, y), Color.MAGENTA) }
            val innerTop = (top..bottom).firstOrNull { !sameColor(bitmap.getPixel(x, it), Color.MAGENTA) }
            val innerBottom = (top..bottom).lastOrNull { !sameColor(bitmap.getPixel(x, it), Color.MAGENTA) }
            val borderWidth = expected.width() * SOURCE_BORDER_PX / 1920.0
            val borderHeight = expected.height() * SOURCE_BORDER_PX / 1080.0
            if (innerLeft == null || innerRight == null || innerTop == null || innerBottom == null ||
                abs(innerLeft / scaleX - expected.left - borderWidth) > 2 ||
                abs((innerRight + 1) / scaleX - expected.right + borderWidth) > 2 ||
                abs(innerTop / scaleY - expected.top - borderHeight) > 2 ||
                abs((innerBottom + 1) / scaleY - expected.bottom + borderHeight) > 2
            ) return "Composited inner border differs: expected=$expected markers=" +
                "($innerLeft,$innerTop,$innerRight,$innerBottom) scene=$scene"
        }
        val samples = listOf(
            Triple(0.1, 0.1, Color.RED), Triple(0.9, 0.1, Color.GREEN),
            Triple(0.1, 0.9, Color.BLUE), Triple(0.9, 0.9, Color.YELLOW),
            Triple(0.5, 0.5, Color.WHITE),
        )
        for ((x, y, color) in samples) {
            val px = ((expected.left + expected.width() * x) * scaleX).roundToInt()
            val py = ((expected.top + expected.height() * y) * scaleY).roundToInt()
            if (px !in 0 until bitmap.width || py !in 0 until bitmap.height) return "Sample outside display: ($px,$py)"
            val actual = bitmap.getPixel(px, py)
            if (!sameColor(actual, color)) return "Wrong pixel at ($px,$py): actual=$actual expected=$color scene=$scene"
        }
        val margins = listOf(
            Rect(scene.panel.left, scene.panel.top, expected.left, scene.panel.bottom),
            Rect(expected.right, scene.panel.top, scene.panel.right, scene.panel.bottom),
            Rect(scene.panel.left, scene.panel.top, scene.panel.right, expected.top),
            Rect(scene.panel.left, expected.bottom, scene.panel.right, scene.panel.bottom),
        )
        for (margin in margins.filter { it.width() > 8 && it.height() > 8 }) {
            val x = (margin.exactCenterX() * scaleX).roundToInt().coerceIn(0, bitmap.width - 1)
            val y = (margin.exactCenterY() * scaleY).roundToInt().coerceIn(0, bitmap.height - 1)
            if (!sameColor(bitmap.getPixel(x, y), Color.BLACK)) return "Picture escaped into a margin: $scene"
        }
        return null
    }

    /** @return whether composition preserved the source marker within a small channel tolerance */
    private fun sameColor(actual: Int, expected: Int): Boolean =
        abs(Color.red(actual) - Color.red(expected)) <= 24 &&
            abs(Color.green(actual) - Color.green(expected)) <= 24 &&
            abs(Color.blue(actual) - Color.blue(expected)) <= 24

    /** Redraws only when a genuinely new Surface needs its initial static source image. */
    private class StaticPicture(private val timeline: File) : SurfaceHolder.Callback {
        private var newlyCreated = false

        /** Mark a real lifecycle transition; ordinary view size changes do not redraw the source. */
        override fun surfaceCreated(holder: SurfaceHolder) {
            newlyCreated = true
            Log.i(TAG, "Static source surface created")
            timeline.appendText("${SystemClock.uptimeMillis()} surfaceCreated\n")
        }

        /** Supply a frame only after creation, not for every size or transform callback. */
        override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
            val event = "surfaceChanged format=$format size=${width}x$height new=$newlyCreated"
            Log.i(TAG, event)
            timeline.appendText("${SystemClock.uptimeMillis()} $event\n")
            if (newlyCreated) {
                draw(holder)
                newlyCreated = false
            }
        }

        /** Stop referring to the destroyed surface until the next creation callback. */
        override fun surfaceDestroyed(holder: SurfaceHolder) {
            newlyCreated = false
            Log.i(TAG, "Static source surface destroyed")
            timeline.appendText("${SystemClock.uptimeMillis()} surfaceDestroyed\n")
        }

        /** @param holder valid source buffer to fill completely, independent of its display bounds */
        fun draw(holder: SurfaceHolder) {
            val canvas = checkNotNull(holder.lockCanvas()) { "Static source surface is unavailable" }
            try {
                val paint = android.graphics.Paint()
                val halfWidth = canvas.width / 2f
                val halfHeight = canvas.height / 2f
                canvas.drawColor(Color.RED)
                paint.color = Color.GREEN
                canvas.drawRect(halfWidth, 0f, canvas.width.toFloat(), halfHeight, paint)
                paint.color = Color.BLUE
                canvas.drawRect(0f, halfHeight, halfWidth, canvas.height.toFloat(), paint)
                paint.color = Color.YELLOW
                canvas.drawRect(halfWidth, halfHeight, canvas.width.toFloat(), canvas.height.toFloat(), paint)
                paint.color = Color.WHITE
                canvas.drawRect(halfWidth * 0.9f, halfHeight * 0.9f, halfWidth * 1.1f, halfHeight * 1.1f, paint)
                paint.color = Color.MAGENTA
                canvas.drawRect(0f, 0f, canvas.width.toFloat(), SOURCE_BORDER_PX, paint)
                canvas.drawRect(0f, canvas.height - SOURCE_BORDER_PX, canvas.width.toFloat(), canvas.height.toFloat(), paint)
                canvas.drawRect(0f, 0f, SOURCE_BORDER_PX, canvas.height.toFloat(), paint)
                canvas.drawRect(canvas.width - SOURCE_BORDER_PX, 0f, canvas.width.toFloat(), canvas.height.toFloat(), paint)
            } finally {
                holder.unlockCanvasAndPost(canvas)
            }
        }
    }

    /** Restore exact persisted values and key presence without clearing unrelated preference files. */
    private fun restorePreferences(preferences: SharedPreferences, original: Map<String, *>) {
        val editor = preferences.edit()
        for (key in preferences.all.keys - original.keys) editor.remove(key)
        for ((key, value) in original) {
            when (value) {
                is Boolean -> editor.putBoolean(key, value)
                is Int -> editor.putInt(key, value)
                is Long -> editor.putLong(key, value)
                is Float -> editor.putFloat(key, value)
                is String -> editor.putString(key, value)
                is Set<*> -> editor.putStringSet(key, value.filterIsInstance<String>().toSet())
                null -> editor.remove(key)
                else -> error("Unsupported preference type for $key")
            }
        }
        check(editor.commit()) { "Could not restore session preferences" }
    }

    private companion object {
        const val TAG = "PictureRotationTest"
        const val SOURCE_BORDER_PX = 12f
        const val TRANSITION_TIMEOUT_MS = 10_000L
    }
}
