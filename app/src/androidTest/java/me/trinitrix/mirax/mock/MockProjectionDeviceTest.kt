package me.trinitrix.mirax.mock

import android.content.Intent
import android.os.SystemClock
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.UiDevice
import com.google.common.truth.Truth.assertThat
import me.trinitrix.mirax.MiraxApp
import me.trinitrix.mirax.R
import me.trinitrix.mirax.SessionHost
import me.trinitrix.mirax.session.ScreenPhase
import me.trinitrix.mirax.session.SessionAction
import me.trinitrix.mirax.session.VideoMode
import me.trinitrix.mirax.ui.home.MainActivity
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Verifies replayable mock projection scenarios on the real UI (issue #137).
 *
 * Each case enters through [MockProjectionRule], asserts the actual panel
 * presentation and exits; the rule restores idle so no case clears global
 * session state itself.
 */
@RunWith(AndroidJUnit4::class)
class MockProjectionDeviceTest {
    @get:Rule
    val mock = MockProjectionRule()

    private val app: MiraxApp = ApplicationProvider.getApplicationContext()
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val device: UiDevice = UiDevice.getInstance(instrumentation)

    @Test
    fun namedScenario_showsSourceModeAndExpandedPanel() {
        MockProjectionRule(
            MockProjection.Scenario(name = "Lab Source", mode = VideoMode(1280, 720, 30)),
        ).launch { scenario ->
            scenario.onActivity {
                val snapshot = app.session.snapshot()
                assertThat(snapshot.phase).isEqualTo(ScreenPhase.CONNECTED)
                assertThat(snapshot.sourceDeviceName).isEqualTo("Lab Source")
                assertThat(snapshot.selectedMode).isEqualTo(VideoMode(1280, 720, 30))
                assertThat(snapshot.controlPanelExpanded).isTrue()
            }
            assertThat(waitForText("Lab Source")).isTrue()
            assertThat(waitForText("1280×720")).isTrue()
            assertThat(waitForText("30 Hz")).isTrue()
            scenario.onActivity { assertThat(app.session.exportSettings().touchEnabled).isTrue() }
        }
    }

    @Test
    fun unknownSource_showsUnknownLabel_withCollapsedPanel() {
        MockProjectionRule(
            MockProjection.Scenario(name = null, panelExpanded = false),
        ).launch { scenario ->
            var unknownLabel = ""
            scenario.onActivity {
                unknownLabel = it.getString(R.string.control_panel_unknown_source)
                val snapshot = app.session.snapshot()
                assertThat(snapshot.sourceDeviceName).isNull()
                assertThat(snapshot.controlPanelExpanded).isFalse()
            }
            assertThat(device.findObject(By.text(unknownLabel))).isNull()
            scenario.onActivity { it.openControlPanelFromProtection() }
            val deadline = SystemClock.elapsedRealtime() + 10_000
            var expanded = false
            while (SystemClock.elapsedRealtime() < deadline && !expanded) {
                scenario.onActivity { expanded = app.session.snapshot().controlPanelExpanded }
                if (!expanded) Thread.sleep(100)
            }
            assertThat(expanded).isTrue()
            assertThat(waitForText(unknownLabel)).isTrue()
        }
    }

    @Test
    fun scenario_replays_fromSameStart_afterExit() {
        val rule = MockProjectionRule(MockProjection.Scenario(name = "Replay Source"))
        rule.launch { scenario ->
            scenario.onActivity {
                assertThat(app.session.snapshot().controlPanelExpanded).isTrue()
                SessionHost.toggleControlPanel(it)
                assertThat(app.session.snapshot().controlPanelExpanded).isFalse()
            }
        }
        assertThat(app.session.snapshot().showPicture).isFalse()
        assertThat(app.session.snapshot().phase).isNotEqualTo(ScreenPhase.CONNECTED)

        rule.launch { scenario ->
            scenario.onActivity {
                val snapshot = app.session.snapshot()
                assertThat(snapshot.phase).isEqualTo(ScreenPhase.CONNECTED)
                assertThat(snapshot.sourceDeviceName).isEqualTo("Replay Source")
                assertThat(snapshot.controlPanelExpanded).isTrue()
            }
            assertThat(waitForText("Replay Source")).isTrue()
        }
    }

    @Test
    fun projectingHome_showsConnectedStatus_onRealDashboard() {
        ActivityScenario.launch<MainActivity>(Intent(app, MainActivity::class.java)).use { home ->
            try {
                var statusText = ""
                var hintText = ""
                home.onActivity { activity ->
                    check(
                        MockProjection.presentSession(
                            activity,
                            MockProjection.Scenario(name = "Home Source"),
                        ),
                    ) { "Mock projection did not reach the connected picture" }
                    activity.navigation.render(app.session.snapshot())
                    statusText = activity.getString(R.string.standby_foreground_phase_projecting_eyebrow)
                    hintText = activity.getString(R.string.standby_foreground_phase_projecting_title)
                }
                assertThat(app.session.snapshot().phase).isEqualTo(ScreenPhase.CONNECTED)
                home.onActivity { activity ->
                    val root = activity.findViewById<android.view.ViewGroup>(android.R.id.content)
                    assertThat(findTextIn(root, statusText)).isTrue()
                    assertThat(findTextIn(root, hintText)).isTrue()
                }
            } finally {
                instrumentation.runOnMainSync {
                    app.session.handle(SessionAction.ConnectionEnded)
                    SessionHost.commit(app)
                }
            }
        }
    }

    private fun findTextIn(root: android.view.View, text: String): Boolean {
        if (root is android.widget.TextView && root.text?.toString() == text && root.visibility == android.view.View.VISIBLE) {
            return true
        }
        if (root is android.view.ViewGroup) {
            for (i in 0 until root.childCount) {
                if (findTextIn(root.getChildAt(i), text)) return true
            }
        }
        return false
    }

    @Test
    fun entry_refuses_busySession_withoutDisturbingIt() {
        val session = app.session
        instrumentation.runOnMainSync {
            assertThat(MockProjection.canStart(app, session.snapshot())).isTrue()
        }
        MockProjectionRule().launch {
            instrumentation.runOnMainSync {
                assertThat(MockProjection.canStart(app, session.snapshot())).isFalse()
                val before = session.snapshot()
                val intruded = MockProjection.present(
                    app,
                    MockProjection.Scenario(name = "Intruder", mode = VideoMode(640, 480, 30)),
                )
                assertThat(intruded).isFalse()
                val after = session.snapshot()
                assertThat(after.selectedMode).isEqualTo(before.selectedMode)
                assertThat(after.sourceDeviceName).isEqualTo(before.sourceDeviceName)
            }
        }
    }

    private fun waitForText(text: String, timeoutMs: Long = 10_000): Boolean {
        val deadline = SystemClock.elapsedRealtime() + timeoutMs
        while (SystemClock.elapsedRealtime() < deadline) {
            if (device.findObject(By.text(text)) != null) return true
            Thread.sleep(100)
        }
        return false
    }
}
