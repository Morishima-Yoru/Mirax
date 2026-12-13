package me.trinitrix.mirax.ui.projection

import android.content.Context
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.res.Configuration
import android.graphics.Rect
import android.view.SurfaceView
import android.view.View
import android.view.ViewGroup
import android.widget.ScrollView
import android.widget.TextView
import androidx.core.view.descendants
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.espresso.Espresso.onView
import androidx.test.espresso.action.ViewActions.scrollTo
import androidx.test.espresso.matcher.ViewMatchers.withText
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.BySelector
import androidx.test.uiautomator.Configurator
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.UiObject2
import com.google.common.truth.Truth.assertThat
import me.trinitrix.mirax.MiraxApp
import me.trinitrix.mirax.R
import me.trinitrix.mirax.SessionHost
import me.trinitrix.mirax.SessionPreferences
import me.trinitrix.mirax.mock.MockProjection
import me.trinitrix.mirax.mock.MockProjectionRule
import me.trinitrix.mirax.session.PictureScale
import me.trinitrix.mirax.session.SessionAction
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.util.Locale

/**
 * End-to-end integration tests for the control panel (issue #22).
 *
 * These tests use [MockProjectionRule] to present a replayable mock scenario
 * on the real PictureActivity without a real Miracast connection.
 *
 * Run with: ./gradlew connectedAndroidTest
 */
@RunWith(AndroidJUnit4::class)
class ControlPanelE2ETest {

    private lateinit var device: UiDevice
    private lateinit var context: Context
    private var gesturePreference: LegacyPanelGesturePreference? = null
    private val packageName = "me.trinitrix.mirax"
    private val launchTimeoutMs = 10000L
    private var originalOrientationLock = false
    private var originalPersistedOrientationLock: Boolean? = null

    /**
     * Helper to get a non-null UiObject2 by polling device.findObject() until found or timeout.
     * Throws AssertionError if not found within timeout.
     */
    private fun waitForObject(selector: BySelector, timeout: Long): UiObject2 {
        val startTime = System.currentTimeMillis()
        while (System.currentTimeMillis() - startTime < timeout) {
            val obj = device.findObject(selector)
            if (obj != null) return obj
            Thread.sleep(100)
        }
        throw AssertionError("UI object not found within ${timeout}ms")
    }

    /**
     * Helper to get a non-null UiObject2 from device.findObject() using BySelector.
     * Throws AssertionError if not found.
     */
    private fun findObject(selector: BySelector): UiObject2 {
        return device.findObject(selector) ?: throw AssertionError("UI object not found")
    }

    /**
     * Resolve the button before the final focus check and verify the tap still targets it.
     * @param scenario The active projection.
     * @param label Text or content description of the button.
     * @param byDescription Whether [label] is a content description.
     */
    private fun tapPanelButton(
        scenario: ActivityScenario<PictureActivity>,
        label: String,
        byDescription: Boolean = false,
    ) {
        val ownedButton = By.pkg(packageName).clickable(true)
        val selector = if (byDescription) ownedButton.desc(label) else ownedButton.text(label)
        val bounds = waitForObject(selector, launchTimeoutMs).visibleBounds
        check(!bounds.isEmpty) { "Panel button is not visible: $label" }
        val x = bounds.centerX()
        val y = bounds.centerY()
        scenario.requirePictureFocus(panelVisible = true) { activity ->
            val button = activity.controlPanelRoot.descendants.filterIsInstance<TextView>().single {
                it.isShown && it.isEnabled && it.isClickable &&
                    (if (byDescription) it.contentDescription else it.text)?.toString() == label
            }
            check(button.requireVisibleBoundsOnScreen().contains(x, y)) { "Panel button moved before tap: $label" }
        }
        assertThat(device.click(x, y)).isTrue()
    }

    /**
     * Scroll down with one upward swipe inside the visible scroll pane.
     * @param scenario The active projection.
     * @param scrollView The package-scoped panel scroll pane.
     */
    private fun swipePanelUp(scenario: ActivityScenario<PictureActivity>, scrollView: UiObject2) {
        val bounds = scrollView.visibleBounds
        check(!bounds.isEmpty) { "Panel scroll pane is not visible" }
        val x = bounds.centerX()
        val inset = bounds.height() / 10
        val startY = bounds.bottom - 1 - inset
        val endY = bounds.top + inset
        check(startY > endY) { "Panel scroll pane is too short for a swipe" }
        scenario.requirePictureFocus(panelVisible = true) { activity ->
            val pane = activity.controlPanelRoot.descendants.filterIsInstance<ScrollView>().single()
            val visible = pane.requireVisibleBoundsOnScreen()
            check(visible.contains(x, startY) && visible.contains(x, endY)) { "Panel scroll pane moved before swipe" }
        }
        assertThat(device.swipe(x, startY, x, endY, 30)).isTrue()
    }

    /** @return The nonempty visible screen bounds of an owned view, read on MAIN. */
    private fun View.requireVisibleBoundsOnScreen(): Rect {
        val bounds = Rect()
        check(isShown && getLocalVisibleRect(bounds) && !bounds.isEmpty) { "${javaClass.simpleName} is not visible" }
        val location = IntArray(2)
        getLocationOnScreen(location)
        bounds.offset(location[0], location[1])
        return bounds
    }

    /** Isolate default/unlocked layout cases from a saved user orientation lock. */
    @Before
    fun setUp() {
        val instrumentation = androidx.test.platform.app.InstrumentationRegistry.getInstrumentation()
        device = UiDevice.getInstance(instrumentation)
        val app = ApplicationProvider.getApplicationContext<MiraxApp>()
        val session = app.session
        originalOrientationLock = session.snapshot().orientationLockEnabled
        val preferences = app.getSharedPreferences("mirax_session", Context.MODE_PRIVATE)
        originalPersistedOrientationLock = if (preferences.contains("orientation_lock_enabled")) {
            preferences.getBoolean("orientation_lock_enabled", false)
        } else {
            null
        }
        val preference = LegacyPanelGesturePreference(app)
        gesturePreference = preference
        preference.pinOff()
        context = app
        session.handle(SessionAction.SetOrientationLock(false))
        if (session.snapshot().controlPanelExpanded) {
            session.handle(me.trinitrix.mirax.session.SessionAction.ToggleControlPanel)
        }
    }

    /** Restore both the runtime lock and the exact persisted key presence after each case. */
    @After
    fun tearDown() {
        try {
            if (::context.isInitialized) {
                (context as MiraxApp).session.handle(SessionAction.SetOrientationLock(originalOrientationLock))
                val editor = context.getSharedPreferences("mirax_session", Context.MODE_PRIVATE).edit()
                val persisted = originalPersistedOrientationLock
                if (persisted == null) {
                    editor.remove("orientation_lock_enabled")
                } else {
                    editor.putBoolean("orientation_lock_enabled", persisted)
                }
                check(editor.commit()) { "Could not restore the original orientation-lock preference" }
            }
        } finally {
            gesturePreference?.restore()
        }
    }

    /** Verify the debug mock opens the control panel on launch. */
    @Test
    fun testMockSession_controlPanelVisibleByDefault() {
        MockProjectionRule().launch { scenario ->
            lateinit var closeLabel: String
            var minTouchSize = 0
            scenario.onActivity { activity ->
                assertThat((activity.application as MiraxApp).session.snapshot().controlPanelExpanded).isTrue()
                closeLabel = activity.getString(R.string.control_panel_close)
                minTouchSize = (48 * activity.resources.displayMetrics.density).toInt()
            }
            waitForObject(By.text(MockProjection.DEFAULT_NAME), launchTimeoutMs)
            val closeButton = waitForObject(By.desc(closeLabel), launchTimeoutMs)
            assertThat(closeButton.visibleBounds.width()).isAtLeast(minTouchSize)
            assertThat(closeButton.visibleBounds.height()).isAtLeast(minTouchSize)
        }
    }

    /** Verify portrait settings replace the body without hiding status or disconnect. */
    @Test
    fun testMockSession_portraitSettingsPageKeepsActionsVisible() {
        val originalRotation = device.executeShellCommand("cmd window user-rotation").trim()
        val originalAngle = device.executeShellCommand("settings get system user_rotation").trim()
        try {
            device.executeShellCommand("cmd window user-rotation lock 0")
            MockProjectionRule().launch { scenario ->
                lateinit var settingsLabel: String
                lateinit var sourceLabel: String
                lateinit var scaleLabel: String
                lateinit var debugLabel: String
                lateinit var endLabel: String
                lateinit var statusLabel: String
                lateinit var backLabel: String
                scenario.onActivity { activity ->
                    settingsLabel = activity.getString(R.string.control_panel_other_settings)
                    sourceLabel = activity.getString(R.string.control_panel_source_device)
                    scaleLabel = activity.getString(R.string.control_panel_scale_title)
                    debugLabel = activity.getString(R.string.control_panel_debug_overlay)
                    endLabel = activity.getString(R.string.end_connection_confirm_action)
                    statusLabel = activity.getString(R.string.control_panel_casting_status)
                    backLabel = activity.getString(R.string.nav_back)
                }
                val mainPanelBounds = waitForObject(By.clazz(ScrollView::class.java), launchTimeoutMs).visibleBounds
                tapPanelButton(scenario, settingsLabel)
                waitForObject(By.text(debugLabel), launchTimeoutMs)
                assertThat(waitForObject(By.clazz(ScrollView::class.java), launchTimeoutMs).visibleBounds)
                    .isEqualTo(mainPanelBounds)
                assertThat(device.findObject(By.text(sourceLabel))).isNull()
                assertThat(device.findObject(By.text(scaleLabel))).isNull()
                waitForObject(By.text(statusLabel), launchTimeoutMs)
                waitForObject(By.text(endLabel), launchTimeoutMs)
                scenario.pressPanelBack()
                waitForObject(By.text(sourceLabel), launchTimeoutMs)
                waitForObject(By.text(scaleLabel), launchTimeoutMs)
                tapPanelButton(scenario, settingsLabel)
                tapPanelButton(scenario, backLabel, byDescription = true)
                waitForObject(By.text(sourceLabel), launchTimeoutMs)
                waitForObject(By.text(scaleLabel), launchTimeoutMs)
                assertThat(waitForObject(By.clazz(ScrollView::class.java), launchTimeoutMs).visibleBounds)
                    .isEqualTo(mainPanelBounds)
            }
        } finally {
            if (originalRotation == "free" && originalAngle in listOf("0", "1", "2", "3")) {
                device.executeShellCommand("cmd window user-rotation lock $originalAngle")
            }
            device.executeShellCommand("cmd window user-rotation $originalRotation")
        }
    }

    /** Verify the panel toggle closes and reopens the debug mock session. */
    @Test
    fun testMockSession_controlPanelExpandsOnToggle() {
        MockProjectionRule().launch { scenario ->
            scenario.onActivity { activity ->
                val session = (activity.application as MiraxApp).session
                assertThat(session.snapshot().controlPanelExpanded).isTrue()

                session.handle(me.trinitrix.mirax.session.SessionAction.ToggleControlPanel)
                assertThat(session.snapshot().controlPanelExpanded).isFalse()

                session.handle(me.trinitrix.mirax.session.SessionAction.ToggleControlPanel)
                assertThat(session.snapshot().controlPanelExpanded).isTrue()
            }
        }
    }

    /** Verify tapping a scale button persists the selected picture scale. */
    @Test
    fun testMockSession_scaleClickPersistsSelection() {
        val originalScale = SessionPreferences.load(context).pictureScale
        val targetScale = if (originalScale == PictureScale.CENTER_CROP) PictureScale.MATCH_EDGES else PictureScale.CENTER_CROP
        MockProjectionRule().launch { scenario ->
            try {
                lateinit var scaleLabel: String
                scenario.onActivity { activity ->
                    assertThat((activity.application as MiraxApp).session.snapshot().controlPanelExpanded).isTrue()
                    scaleLabel = activity.getString(
                        if (targetScale == PictureScale.CENTER_CROP) R.string.control_panel_scale_crop
                        else R.string.control_panel_scale_stretch,
                    )
                }
                scenario.requirePictureFocus(panelVisible = true)
                onView(withText(scaleLabel)).perform(scrollTo())
                val instrumentation = InstrumentationRegistry.getInstrumentation()
                instrumentation.waitForIdleSync()
                tapPanelButton(scenario, scaleLabel)
                instrumentation.waitForIdleSync()
                assertThat(SessionPreferences.load(context).pictureScale).isEqualTo(targetScale)
            } finally {
                scenario.onActivity { activity -> SessionHost.setPictureScale(activity, originalScale) }
            }
        }
    }

    /** Verify Back only collapses the panel and never requests disconnection. */
    @Test
    fun testMockSession_backKeyLogic() {
        MockProjectionRule().launch { scenario ->
            scenario.onActivity { activity: PictureActivity ->
                val session = activity.application as me.trinitrix.mirax.MiraxApp

                var snapshot = session.session.snapshot()
                assertThat(snapshot.controlPanelExpanded).isTrue()

                session.session.handle(me.trinitrix.mirax.session.SessionAction.SystemBack)
                snapshot = session.session.snapshot()
                assertThat(snapshot.controlPanelExpanded).isFalse()

                session.session.handle(me.trinitrix.mirax.session.SessionAction.SystemBack)
                snapshot = session.session.snapshot()
                assertThat(snapshot.controlPanelExpanded).isFalse()
                assertThat(snapshot.effects).doesNotContain(me.trinitrix.mirax.session.SessionEffect.ConfirmEndConnection)
                assertThat(snapshot.phase).isEqualTo(me.trinitrix.mirax.session.ScreenPhase.CONNECTED)
                session.session.handle(me.trinitrix.mirax.session.SessionAction.AcknowledgeEffects)
            }
        }
    }

    /**
     * Test that orientation lock switch toggles correctly in mock session.
     */
    @Test
    fun testMockSession_orientationLockToggle() {
        MockProjectionRule().launch { scenario ->
            scenario.onActivity { activity: PictureActivity ->
                Thread.sleep(1000)

                val session = activity.application as me.trinitrix.mirax.MiraxApp

                // Initial state - orientation lock off
                var snapshot = session.session.snapshot()
                assertThat(snapshot.orientationLockEnabled).isFalse()

                // Toggle orientation lock on
                session.session.handle(me.trinitrix.mirax.session.SessionAction.SetOrientationLock(true))
                snapshot = session.session.snapshot()
                assertThat(snapshot.orientationLockEnabled).isTrue()

                // Toggle orientation lock off
                session.session.handle(me.trinitrix.mirax.session.SessionAction.SetOrientationLock(false))
                snapshot = session.session.snapshot()
                assertThat(snapshot.orientationLockEnabled).isFalse()
            }
        }
    }

    /**
     * Test that source device name is displayed correctly in mock session.
     */
    @Test
    fun testMockSession_sourceDeviceName() {
        MockProjectionRule().launch { scenario ->
            scenario.onActivity { activity: PictureActivity ->
                Thread.sleep(1000)

                val session = activity.application as me.trinitrix.mirax.MiraxApp

                // Initial state - mock device name
                var snapshot = session.session.snapshot()
                assertThat(snapshot.sourceDeviceName).isEqualTo(MockProjection.DEFAULT_NAME)

            // Update source device name
            session.session.handle(me.trinitrix.mirax.session.SessionAction.SetSourceDeviceName("TestSource"))
            snapshot = session.session.snapshot()
            assertThat(snapshot.sourceDeviceName).isEqualTo("TestSource")

            // Clear source device name
            session.session.handle(me.trinitrix.mirax.session.SessionAction.SetSourceDeviceName(null))
            snapshot = session.session.snapshot()
            assertThat(snapshot.sourceDeviceName).isNull()
            }
        }
    }

    /**
     * Test that end connection button shows confirm dialog.
     */
    @Test
    fun testMockSession_endConnectionShowsConfirm() {
        MockProjectionRule().launch { scenario ->
            scenario.onActivity { activity: PictureActivity ->
                Thread.sleep(1000)

                val session = activity.application as me.trinitrix.mirax.MiraxApp

                // Request end connection
                session.session.handle(me.trinitrix.mirax.session.SessionAction.RequestEndConnection)
                var snapshot = session.session.snapshot()

                // Should show confirm dialog
                assertThat(snapshot.effects).contains(me.trinitrix.mirax.session.SessionEffect.ConfirmEndConnection)

                // Acknowledge and end
                session.session.handle(me.trinitrix.mirax.session.SessionAction.AcknowledgeEffects)
                session.session.handle(me.trinitrix.mirax.session.SessionAction.EndConnection)

                snapshot = session.session.snapshot()
                assertThat(snapshot.phase).isNotEqualTo(me.trinitrix.mirax.session.ScreenPhase.CONNECTED)

                // The confirmed host commit must also retire the live picture surface.
                SessionHost.confirmEndConnection(activity)
                assertThat(activity.isFinishing).isTrue()
            }
        }
    }

    /**
     * Test that the mock session provides correct initial values.
     */
    @Test
    fun testMockSession_initialValues() {
        MockProjectionRule().launch { scenario ->
            scenario.onActivity { activity: PictureActivity ->
                Thread.sleep(1000)

                val session = activity.application as me.trinitrix.mirax.MiraxApp
                val snapshot = session.session.snapshot()

                assertThat(snapshot.phase).isEqualTo(me.trinitrix.mirax.session.ScreenPhase.CONNECTED)
                assertThat(snapshot.handleResolutionText).isEqualTo("1920×1080")
                assertThat(snapshot.handleRefreshRateHz).isEqualTo(60)
                assertThat(snapshot.sourceDeviceName).isEqualTo(MockProjection.DEFAULT_NAME)
                assertThat(snapshot.touchEnabled).isTrue()
                assertThat(snapshot.pictureScale).isEqualTo(me.trinitrix.mirax.session.PictureScale.PROPORTIONAL)
                assertThat(snapshot.cameraCutoutAffectsLayout).isFalse()
                assertThat(snapshot.showDebugOverlay).isFalse()
                assertThat(snapshot.controlPanelExpanded).isTrue()
                assertThat(snapshot.orientationLockEnabled).isFalse()
            }
        }
    }

    /** Verify a saved lock applies immediately, even after Back hides the panel. */
    @Test
    fun testMockSession_orientationLockAppliesWithPanelHidden() {
        val session = (context as MiraxApp).session
        val originalLock = session.snapshot().orientationLockEnabled
        session.handle(me.trinitrix.mirax.session.SessionAction.SetOrientationLock(true))
        MockProjectionRule().launch { scenario ->
            try {
                var expectedOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
                scenario.onActivity { activity ->
                    expectedOrientation = if (activity.resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE) {
                        ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
                    } else {
                        ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT
                    }
                    assertThat(activity.requestedOrientation).isEqualTo(expectedOrientation)
                }
                scenario.pressPanelBack()
                scenario.onActivity { activity ->
                    assertThat(session.snapshot().controlPanelExpanded).isFalse()
                    assertThat(activity.requestedOrientation).isEqualTo(expectedOrientation)
                }
            } finally {
                androidx.test.platform.app.InstrumentationRegistry.getInstrumentation().runOnMainSync {
                    SessionHost.toggleOrientationLock(context, originalLock)
                }
            }
        }
    }

    /** A display-only picture tap must not become a phone control-panel action. */
    @Test
    fun testMockSession_displayOnlyTouchDoesNotOpenPanel() {
        val session = (context as MiraxApp).session
        val originalTouchEnabled = session.snapshot().touchEnabled
        MockProjectionRule().launch { scenario ->
            try {
                scenario.onActivity { activity ->
                    session.handle(me.trinitrix.mirax.session.SessionAction.SetTouchEnabled(false))
                    SessionHost.commit(activity)
                }
                scenario.pressPanelBack()
                scenario.onActivity { assertThat(session.snapshot().controlPanelExpanded).isFalse() }
                val tapX = device.displayWidth / 2
                val tapY = device.displayHeight / 2
                scenario.requirePictureFocus { activity ->
                    val content = activity.findViewById<ViewGroup>(android.R.id.content)
                    val surface = content.descendants.filterIsInstance<SurfaceView>().single()
                    val bounds = surface.requireVisibleBoundsOnScreen()
                    check(bounds.contains(tapX, tapY)) {
                        "Display center ($tapX,$tapY) is outside the picture bounds $bounds"
                    }
                }
                assertThat(device.click(tapX, tapY)).isTrue()
                scenario.onActivity { assertThat(session.snapshot().controlPanelExpanded).isFalse() }
            } finally {
                scenario.onActivity { activity ->
                    session.handle(me.trinitrix.mirax.session.SessionAction.SetTouchEnabled(originalTouchEnabled))
                    SessionHost.commit(activity)
                }
            }
        }
    }

    /** Verify landscape settings replace the right pane while the source and actions stay visible. */
    @Test
    fun testMockSession_landscapeEndActionStaysVisible() {
        val originalRotation = device.executeShellCommand("cmd window user-rotation").trim()
        val originalAngle = device.executeShellCommand("settings get system user_rotation").trim()
        try {
            device.executeShellCommand("cmd window user-rotation lock 1")
            MockProjectionRule().launch { scenario ->
                device.waitForIdle()
                lateinit var endLabel: String
                lateinit var statusLabel: String
                lateinit var sourceLabel: String
                lateinit var scaleLabel: String
                lateinit var settingsLabel: String
                lateinit var debugLabel: String
                lateinit var touchLabel: String
                lateinit var cutoutLabel: String
                lateinit var pgeLabel: String
                scenario.onActivity { activity ->
                    endLabel = activity.getString(R.string.end_connection_confirm_action)
                    statusLabel = activity.getString(R.string.control_panel_casting_status)
                    sourceLabel = activity.getString(R.string.control_panel_source_device)
                    scaleLabel = activity.getString(R.string.control_panel_scale_title)
                    settingsLabel = activity.getString(R.string.control_panel_other_settings)
                    debugLabel = activity.getString(R.string.control_panel_debug_overlay)
                    touchLabel = activity.getString(R.string.control_panel_touch_input)
                    cutoutLabel = activity.getString(R.string.control_panel_avoid_cutout)
                    pgeLabel = activity.getString(R.string.prevent_gesture_exit)
                }
                val endButton = waitForObject(By.text(endLabel), launchTimeoutMs)
                val status = waitForObject(By.text(statusLabel), launchTimeoutMs)
                waitForObject(By.text(sourceLabel), launchTimeoutMs)
                waitForObject(By.text(scaleLabel), launchTimeoutMs)
                val scrollView = waitForObject(By.pkg(packageName).clazz(ScrollView::class.java), launchTimeoutMs)
                assertThat(scrollView.findObject(By.text(endLabel))).isNull()
                assertThat(scrollView.findObject(By.text(statusLabel))).isNull()
                val panelBounds = scrollView.parent.visibleBounds
                assertThat(panelBounds.width()).isAtMost(device.displayWidth * 4 / 5)
                assertThat(panelBounds.height()).isAtMost(device.displayHeight * 4 / 5)
                val buttonBounds = endButton.visibleBounds
                val statusBounds = status.visibleBounds
                assertThat(buttonBounds.height()).isGreaterThan(0)
                assertThat(buttonBounds.top).isLessThan(scrollView.visibleBounds.top)
                assertThat(buttonBounds.bottom).isAtMost(device.displayHeight)
                if (scrollView.isScrollable) {
                    swipePanelUp(scenario, scrollView)
                    // On TCL the ScrollView still consumed the next tap after UiDevice reported idle.
                    val automation = InstrumentationRegistry.getInstrumentation()
                        .getUiAutomation(Configurator.getInstance().uiAutomationFlags)
                    checkNotNull(automation).waitForIdle(750L, launchTimeoutMs)
                    assertThat(waitForObject(By.text(endLabel), launchTimeoutMs).visibleBounds)
                        .isEqualTo(buttonBounds)
                    assertThat(waitForObject(By.text(statusLabel), launchTimeoutMs).visibleBounds)
                        .isEqualTo(statusBounds)
                }
                tapPanelButton(scenario, settingsLabel)
                waitForObject(By.text(debugLabel), launchTimeoutMs)
                waitForObject(By.text(sourceLabel), launchTimeoutMs)
                assertThat(device.findObject(By.text(scaleLabel))).isNull()
                assertThat(waitForObject(By.text(endLabel), launchTimeoutMs).visibleBounds).isEqualTo(buttonBounds)
                assertThat(scrollView.parent.visibleBounds).isEqualTo(panelBounds)
                if (scrollView.isScrollable) {
                    swipePanelUp(scenario, scrollView)
                }
                waitForObject(By.text(touchLabel), launchTimeoutMs)
                waitForObject(By.text(cutoutLabel), launchTimeoutMs)
                waitForObject(By.text(pgeLabel), launchTimeoutMs)
                assertThat(waitForObject(By.text(endLabel), launchTimeoutMs).visibleBounds).isEqualTo(buttonBounds)
                scenario.pressPanelBack()
                waitForObject(By.text(scaleLabel), launchTimeoutMs)
                waitForObject(By.text(sourceLabel), launchTimeoutMs)
                assertThat(scrollView.parent.visibleBounds).isEqualTo(panelBounds)
            }
        } finally {
            if (originalRotation == "free" && originalAngle in listOf("0", "1", "2", "3")) {
                device.executeShellCommand("cmd window user-rotation lock $originalAngle")
            }
            device.executeShellCommand("cmd window user-rotation $originalRotation")
        }
    }

    /** Verify the panel resources are available in both supported app languages. */
    @Test
    fun testControlPanel_stringsInBothLanguages() {
        val english = context.createConfigurationContext(
            Configuration(context.resources.configuration).apply { setLocale(Locale.ENGLISH) },
        )
        val chinese = context.createConfigurationContext(
            Configuration(context.resources.configuration).apply { setLocale(Locale.TAIWAN) },
        )
        assertThat(english.getString(R.string.control_panel_casting_status)).isEqualTo("Projection active")
        assertThat(chinese.getString(R.string.control_panel_casting_status)).isEqualTo("投放中")
        assertThat(english.getString(R.string.control_panel_scale_fit)).isEqualTo("Fit")
        assertThat(chinese.getString(R.string.control_panel_scale_fit)).isEqualTo("等比")
        assertThat(english.getString(R.string.control_panel_other_settings)).isEqualTo("Other settings")
        assertThat(chinese.getString(R.string.control_panel_other_settings)).isEqualTo("其他設定")
        assertThat(english.getString(R.string.control_panel_close)).isEqualTo("Close control panel")
        assertThat(chinese.getString(R.string.control_panel_close)).isEqualTo("關閉投放控制面板")
        assertThat(english.getString(R.string.control_panel_rotate)).isEqualTo("Switch orientation")
        assertThat(chinese.getString(R.string.control_panel_rotate)).isEqualTo("切換螢幕方向")
        assertThat(english.getString(R.string.end_connection_confirm_action)).isEqualTo("End connection")
        assertThat(chinese.getString(R.string.end_connection_confirm_action)).isEqualTo("結束連線")
    }
}
