package me.trinitrix.mirax

import android.content.pm.ActivityInfo
import android.media.MediaPlayer
import android.os.SystemClock
import android.util.Log
import android.view.Surface
import android.view.SurfaceView
import android.view.ViewGroup
import android.widget.CompoundButton
import android.widget.ScrollView
import android.widget.TextView
import androidx.core.view.descendants
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import me.trinitrix.mirax.session.ScreenPhase
import me.trinitrix.mirax.session.SessionAction
import me.trinitrix.mirax.session.SessionSnapshot
import me.trinitrix.mirax.session.VideoMode
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Checks projection startup and the first opening of the control panel on a real SurfaceView. */
@RunWith(AndroidJUnit4::class)
class PictureStartupDeviceTest {
    /** Verifies that collapsed startup defers panel widgets without changing first Back. */
    @Test
    fun collapsedStartupDefersControlPanelUntilFirstBack() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val session = MiraxApp.instance.session
        val mode = VideoMode(1920, 1200, 60)
        var mockGeneration: Long? = null
        var expectedOrientationLock = false
        try {
            instrumentation.runOnMainSync {
                val initial = session.snapshot()
                if (initial.showPicture || initial.advertisingEnabled || initial.controlPanelExpanded ||
                    initial.selectedMode != null || initial.connectionOfferModes != null ||
                    initial.sourceDeviceName != null || initial.effects.isNotEmpty() ||
                    PictureActivity.current() != null
                ) {
                    return@runOnMainSync
                }
                expectedOrientationLock = initial.orientationLockEnabled
                session.enterMockConnected(mode, MOCK_SOURCE)
                mockGeneration = session.sourceNameGeneration
            }
            assertNotNull("Fixture: requires an idle session without advertising or pending effects", mockGeneration)

            ActivityScenario.launch(PictureActivity::class.java).use { scenario ->
                val deadline = SystemClock.elapsedRealtime() + SURFACE_TIMEOUT_MS
                var startup: SessionSnapshot? = null
                var startupWidgets = emptyList<String>()
                var startupOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
                do {
                    scenario.onActivity { activity ->
                        val views = activity.requireViewById<ViewGroup>(android.R.id.content).descendants
                        if (views.filterIsInstance<SurfaceView>().none { it.holder.surface.isValid }) {
                            return@onActivity
                        }
                        startup = session.snapshot()
                        startupOrientation = activity.requestedOrientation
                        val status = activity.getString(R.string.control_panel_casting_status)
                        val source = activity.getString(R.string.control_panel_source_device)
                        val close = activity.getString(R.string.control_panel_close)
                        val debug = activity.getString(R.string.control_panel_debug_overlay)
                        // Traverse GONE and INVISIBLE branches as well as shown controls.
                        startupWidgets = views.mapNotNull { view ->
                            val text = (view as? TextView)?.text?.toString()
                            val description = view.contentDescription?.toString()
                            val marker = when {
                                view is ScrollView -> "ScrollView"
                                text == status || text == source || text == debug -> "text=$text"
                                description == close || description == debug -> "contentDescription=$description"
                                else -> null
                            }
                            marker?.let { "$it (isShown=${view.isShown})" }
                        }.toList()
                    }
                    if (startup != null) break
                    SystemClock.sleep(25L)
                } while (SystemClock.elapsedRealtime() < deadline)

                val atSurface = startup
                    ?: throw AssertionError("Fixture: no valid PictureActivity SurfaceView within ${SURFACE_TIMEOUT_MS}ms")
                assertEquals("Fixture: phase at valid Surface", ScreenPhase.CONNECTED, atSurface.phase)
                assertEquals("Fixture: source at valid Surface", MOCK_SOURCE, atSurface.sourceDeviceName)
                assertEquals("Fixture: mode at valid Surface", mode, atSurface.selectedMode)
                assertFalse("Fixture: panel expanded before first Back", atSurface.controlPanelExpanded)
                assertTrue(
                    "Control panel widgets already mounted at collapsed startup with valid Surface: $startupWidgets",
                    startupWidgets.isEmpty(),
                )
                assertTrue(
                    "Collapsed startup requestedOrientation=$startupOrientation, orientationLock=$expectedOrientationLock",
                    if (expectedOrientationLock) {
                        startupOrientation == ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE ||
                            startupOrientation == ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT
                    } else {
                        startupOrientation == ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
                    },
                )

                var expandedAfterBack: Boolean? = null
                var missingControls = emptySet<String>()
                var lockSwitchChecked: Boolean? = null
                scenario.onActivity { activity ->
                    val beforeBack = session.snapshot()
                    if (session.sourceNameGeneration != mockGeneration || !beforeBack.showPicture ||
                        beforeBack.advertisingEnabled || beforeBack.controlPanelExpanded || beforeBack.effects.isNotEmpty()
                    ) {
                        return@onActivity
                    }
                    activity.onBackPressedDispatcher.onBackPressed()
                    expandedAfterBack = session.snapshot().controlPanelExpanded
                    val shown = activity.requireViewById<ViewGroup>(android.R.id.content)
                        .descendants.filter { it.isShown }.toList()
                    val expectedText = setOf(
                        MOCK_SOURCE,
                        activity.getString(R.string.control_panel_source_device),
                        activity.getString(R.string.control_panel_casting_status),
                        "${mode.width}×${mode.height}",
                        activity.getString(R.string.handle_refresh_value, mode.refreshHz),
                        activity.getString(R.string.end_connection_confirm_action),
                    )
                    missingControls = expectedText - shown.filterIsInstance<TextView>().map { it.text.toString() }.toSet()
                    val close = activity.getString(R.string.control_panel_close)
                    if (shown.none { it.contentDescription?.toString() == close && it.isClickable }) {
                        missingControls = missingControls + close
                    }
                    val lock = activity.getString(R.string.control_panel_lock_orientation)
                    lockSwitchChecked = shown.filterIsInstance<CompoundButton>()
                        .firstOrNull { it.contentDescription?.toString() == lock }?.isChecked
                }
                val expanded = expandedAfterBack ?: throw AssertionError("Fixture: session changed before first Back")
                assertTrue("First Back did not expand the panel", expanded)
                assertTrue("First Back missing visible controls: $missingControls", missingControls.isEmpty())
                assertEquals("First Back orientation lock switch", expectedOrientationLock, lockSwitchChecked)
            }
        } finally {
            val generation = mockGeneration
            if (generation != null) {
                instrumentation.runOnMainSync {
                    if (session.sourceNameGeneration == generation) {
                        session.handle(SessionAction.ConnectionEnded)
                    }
                }
            }
        }
    }

    private companion object {
        const val MOCK_SOURCE = "Picture Startup Test Source"
        const val SURFACE_TIMEOUT_MS = 3_000L
        const val HEVC_ASSET = "h265_bframes.mp4"
        const val HEVC_TIMEOUT_MS = 10_000L
        const val TAG = "PictureStartupDeviceTest"
    }

    /**
     * Plays the frozen local HEVC asset once on the real picture Surface.
     *
     * This only proves MediaPlayer can render this asset to completion on the
     * borrowed Surface; it does not prove the Mirax decoder path or hardware selection.
     */
    @Test
    fun localHevcAssetRendersFirstFrameAndCompletes() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val session = MiraxApp.instance.session
        val mode = VideoMode(854, 480, 30)
        var mockGeneration: Long? = null
        try {
            instrumentation.runOnMainSync {
                val initial = session.snapshot()
                if (initial.showPicture || initial.advertisingEnabled || initial.controlPanelExpanded ||
                    initial.selectedMode != null || initial.connectionOfferModes != null ||
                    initial.sourceDeviceName != null || initial.effects.isNotEmpty() ||
                    PictureActivity.current() != null
                ) {
                    return@runOnMainSync
                }
                session.enterMockConnected(mode, MOCK_SOURCE)
                mockGeneration = session.sourceNameGeneration
            }
            assertNotNull("Fixture: requires an idle session without advertising or pending effects", mockGeneration)

            ActivityScenario.launch(PictureActivity::class.java).use { scenario ->
                val surface = awaitValidPictureSurface(scenario)
                val atSurface = session.snapshot()
                assertEquals("Fixture: phase at valid Surface", ScreenPhase.CONNECTED, atSurface.phase)
                assertEquals("Fixture: source at valid Surface", MOCK_SOURCE, atSurface.sourceDeviceName)
                assertEquals("Fixture: mode at valid Surface", mode, atSurface.selectedMode)

                val firstFrameRendered = AtomicBoolean(false)
                val completed = AtomicBoolean(false)
                val playerError = AtomicReference<String?>(null)
                val done = CountDownLatch(1)
                var player: MediaPlayer? = null
                try {
                    instrumentation.context.assets.openFd(HEVC_ASSET).use { assetFd ->
                        instrumentation.runOnMainSync {
                            val owned = MediaPlayer()
                            player = owned
                            owned.setOnInfoListener { _, what, _ ->
                                if (what == MediaPlayer.MEDIA_INFO_VIDEO_RENDERING_START) {
                                    firstFrameRendered.set(true)
                                }
                                false
                            }
                            owned.setOnCompletionListener {
                                completed.set(true)
                                done.countDown()
                            }
                            owned.setOnErrorListener { _, what, extra ->
                                playerError.compareAndSet(null, "what=$what extra=$extra")
                                done.countDown()
                                true
                            }
                            owned.setOnPreparedListener { prepared ->
                                try {
                                    prepared.start()
                                } catch (startError: Exception) {
                                    Log.w(TAG, "HEVC playback start failed", startError)
                                    playerError.compareAndSet(null, "start: ${startError.message}")
                                    done.countDown()
                                }
                            }
                            owned.setSurface(surface)
                            owned.setDataSource(assetFd.fileDescriptor, assetFd.startOffset, assetFd.length)
                            owned.prepareAsync()
                        }
                        if (!done.await(HEVC_TIMEOUT_MS, TimeUnit.MILLISECONDS)) {
                            throw AssertionError("HEVC playback: no natural completion within ${HEVC_TIMEOUT_MS}ms")
                        }
                    }
                } finally {
                    instrumentation.runOnMainSync {
                        try {
                            player?.release()
                        } catch (releaseError: Exception) {
                            Log.w(TAG, "HEVC playback release failed", releaseError)
                        }
                        player = null
                    }
                }
                // Borrowed Surface belongs to PictureActivity; never release it here.
                assertTrue("HEVC playback: first video frame never rendered", firstFrameRendered.get())
                assertTrue("HEVC playback: error=${playerError.get()}", playerError.get() == null)
                assertTrue("HEVC playback: no natural completion", completed.get())
            }
        } finally {
            val generation = mockGeneration
            if (generation != null) {
                instrumentation.runOnMainSync {
                    if (session.sourceNameGeneration == generation) {
                        session.handle(SessionAction.ConnectionEnded)
                    }
                }
            }
        }
    }

    /**
     * Waits for the real picture SurfaceView to become valid.
     *
     * @param scenario Running PictureActivity scenario.
     * @return The borrowed valid Surface; caller must not release it.
     */
    private fun awaitValidPictureSurface(scenario: ActivityScenario<PictureActivity>): Surface {
        val deadline = SystemClock.elapsedRealtime() + SURFACE_TIMEOUT_MS
        var surface: Surface? = null
        do {
            scenario.onActivity { activity ->
                val found = activity.requireViewById<ViewGroup>(android.R.id.content).descendants
                    .filterIsInstance<SurfaceView>()
                    .firstOrNull { it.holder.surface.isValid }
                    ?.holder?.surface?.takeIf { it.isValid }
                if (found != null) {
                    surface = found
                }
            }
            if (surface != null) break
            SystemClock.sleep(25L)
        } while (SystemClock.elapsedRealtime() < deadline)
        return surface ?: throw AssertionError("Fixture: no valid PictureActivity SurfaceView within ${SURFACE_TIMEOUT_MS}ms")
    }
}
