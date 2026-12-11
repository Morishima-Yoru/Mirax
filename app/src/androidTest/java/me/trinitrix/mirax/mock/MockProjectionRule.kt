package me.trinitrix.mirax.mock

import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.UiDevice
import me.trinitrix.mirax.MiraxApp
import me.trinitrix.mirax.SessionHost
import me.trinitrix.mirax.session.ScreenPhase
import me.trinitrix.mirax.session.SessionAction
import me.trinitrix.mirax.ui.projection.PictureActivity
import org.junit.rules.TestRule
import org.junit.runner.Description
import org.junit.runners.model.Statement

/**
 * Enters one replayable mock projection and restores idle afterwards.
 *
 * The rule presents the scenario through the debug admission module, runs
 * the case against the live `PictureActivity`, then ends the connection and
 * closes the Activity, so cases never clear global session state themselves.
 */
class MockProjectionRule(
    private val scenario: MockProjection.Scenario = MockProjection.Scenario(),
) : TestRule {
    private val app: MiraxApp = ApplicationProvider.getApplicationContext()
    private var activityScenario: ActivityScenario<PictureActivity>? = null

    /** Launch the mock projection and run [block] against the live Activity.
     *
     * @param block assertions to run against the live scenario.
     */
    fun launch(block: (ActivityScenario<PictureActivity>) -> Unit) {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val snapshot = app.session.snapshot()
        check(!snapshot.advertisingEnabled && !snapshot.showPicture) {
            "Mock projection requires an idle receiver, not an active or advertised connection"
        }
        check(snapshot.phase == ScreenPhase.READY || snapshot.phase == ScreenPhase.FROZEN) {
            "Mock projection requires an idle phase, not ${snapshot.phase}"
        }
        check(PictureActivity.current() == null) { "Another projection Activity is already present" }
        var presented = false
        instrumentation.runOnMainSync {
            presented = MockProjection.presentSession(app, scenario)
        }
        check(presented) { "Mock projection did not reach the connected picture" }
        val entered = ActivityScenario.launch<PictureActivity>(PictureActivity::class.java)
        activityScenario = entered
        try {
            instrumentation.waitForIdleSync()
            val device = UiDevice.getInstance(instrumentation)
            device.wakeUp()
            device.executeShellCommand("wm dismiss-keyguard")
            // Mirror the legacy entry: the panel starts expanded on the live
            // Activity, then collapses through the production path when the
            // scenario asks for a hidden panel.
            if (!scenario.panelExpanded) {
                entered.onActivity {
                    SessionHost.collapseControlPanel(it)
                    PictureActivity.refreshIfShowing()
                }
                instrumentation.waitForIdleSync()
            }
            block(entered)
        } finally {
            try {
                instrumentation.runOnMainSync {
                    app.session.handle(SessionAction.ConnectionEnded)
                    SessionHost.commit(app)
                }
            } finally {
                try {
                    entered.close()
                } finally {
                    activityScenario = null
                    instrumentation.runOnMainSync { SessionHost.commit(app) }
                    check(!app.session.snapshot().showPicture) { "Mock exit did not return to idle" }
                    check(PictureActivity.current() == null || PictureActivity.current()?.isFinishing == true) {
                        "Mock exit left a projection Activity behind"
                    }
                }
            }
        }
    }

    override fun apply(base: Statement, description: Description): Statement =
        object : Statement() {
            override fun evaluate() {
                try {
                    base.evaluate()
                } finally {
                    activityScenario?.close()
                    activityScenario = null
                    val appContext = app.applicationContext
                    InstrumentationRegistry.getInstrumentation().runOnMainSync {
                        app.session.handle(SessionAction.ConnectionEnded)
                        SessionHost.commit(appContext)
                    }
                }
            }
        }
}
