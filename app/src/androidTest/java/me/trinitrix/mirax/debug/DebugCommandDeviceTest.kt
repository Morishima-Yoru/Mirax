package me.trinitrix.mirax.debug

import android.content.Intent
import android.os.SystemClock
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.google.common.truth.Truth.assertThat
import me.trinitrix.mirax.MiraxApp
import me.trinitrix.mirax.SessionHost
import me.trinitrix.mirax.mock.MockProjection
import me.trinitrix.mirax.session.ScreenPhase
import me.trinitrix.mirax.session.SessionAction
import me.trinitrix.mirax.session.VideoMode
import me.trinitrix.mirax.ui.projection.PictureActivity
import org.junit.Test
import org.junit.runner.RunWith

/** Debug-only adb command receiver wiring and admission on a cold idle app (ADR 0012). */
@RunWith(AndroidJUnit4::class)
class DebugCommandDeviceTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val app: MiraxApp = ApplicationProvider.getApplicationContext()
    private val receiver = DebugCommandReceiver()

    @Test
    fun manifest_registersDebugCommandReceiverForBothActions() {
        assertThat(query(DebugCommand.ACTION)).contains(DebugCommandReceiver::class.java.name)
        assertThat(query(MockProjection.ACTION)).contains(DebugCommandReceiver::class.java.name)
    }

    @Test
    fun statusCommand_leavesIdleSessionWithoutPictureOrAdvertising() {
        val before = app.session.snapshot()
        assertThat(before.showPicture).isFalse()
        assertThat(before.advertisingEnabled).isFalse()

        instrumentation.runOnMainSync { receiver.onReceive(app, commandIntent("status")) }
        waitForFreshProbeCommands()

        val after = app.session.snapshot()
        assertThat(after.advertisingEnabled).isFalse()
        assertThat(after.showPicture).isFalse()
    }

    @Test
    fun mockCommand_presentsScenario_andMalformedPayloadLeavesItUntouched() {
        val before = app.session.snapshot()
        check(!before.advertisingEnabled && !before.showPicture) {
            "Debug command mock requires an idle receiver"
        }
        val scenario = MockProjection.Scenario(
            name = "Adb Source",
            mode = VideoMode(1280, 720, 30),
            panelExpanded = false,
        )
        instrumentation.runOnMainSync {
            receiver.onReceive(
                app,
                commandIntent("mock").putExtra(DebugCommand.EXTRA_SCENARIO, scenario.toWire()),
            )
        }
        val mock = app.session.snapshot()
        assertThat(mock.phase).isEqualTo(ScreenPhase.CONNECTED)
        assertThat(mock.sourceDeviceName).isEqualTo("Adb Source")
        assertThat(mock.selectedMode).isEqualTo(VideoMode(1280, 720, 30))
        try {
            instrumentation.runOnMainSync {
                receiver.onReceive(
                    app,
                    commandIntent("mock").putExtra(DebugCommand.EXTRA_SCENARIO, "malformed"),
                )
            }
            val unchanged = app.session.snapshot()
            assertThat(unchanged.selectedMode).isEqualTo(mock.selectedMode)
            assertThat(unchanged.sourceDeviceName).isEqualTo(mock.sourceDeviceName)
        } finally {
            instrumentation.runOnMainSync {
                app.session.handle(SessionAction.ConnectionEnded)
                SessionHost.commit(app)
                PictureActivity.current()?.finish()
            }
            instrumentation.waitForIdleSync()
        }
    }

    private fun waitForFreshProbeCommands() {
        val deadline = SystemClock.elapsedRealtime() + 5_000
        while (DebugCommandReceiver.inFlight.get() > 0 && SystemClock.elapsedRealtime() < deadline) {
            Thread.sleep(10)
        }
        instrumentation.waitForIdleSync()
        assertThat(DebugCommandReceiver.inFlight.get()).isEqualTo(0)
    }

    private fun query(action: String): List<String> =
        app.packageManager.queryBroadcastReceivers(
            Intent(action).setPackage(app.packageName),
            0,
        ).map { it.activityInfo.name }

    private fun commandIntent(command: String): Intent =
        Intent(DebugCommand.ACTION)
            .setPackage(app.packageName)
            .putExtra(DebugCommand.EXTRA_COMMAND, command)
}
