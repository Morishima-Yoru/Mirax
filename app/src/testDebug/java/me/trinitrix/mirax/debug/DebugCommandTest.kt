package me.trinitrix.mirax.debug

import com.google.common.truth.Truth.assertThat
import me.trinitrix.mirax.mock.MockProjection
import me.trinitrix.mirax.session.PrivilegeReport
import me.trinitrix.mirax.session.ScreenPhase
import me.trinitrix.mirax.session.SessionSnapshot
import me.trinitrix.mirax.session.TileState
import me.trinitrix.mirax.session.VideoMode
import me.trinitrix.mirax.session.WfdOwner
import me.trinitrix.mirax.session.WidgetStatus
import org.junit.Test

/** Allowlist, admission and status formatting for the debug adb command surface (ADR 0012). */
class DebugCommandTest {
    @Test
    fun canonicalMock_withoutScenario_usesDefaultScenario() {
        val command = DebugCommand.parse(
            action = DebugCommand.ACTION,
            command = DebugCommand.COMMAND_MOCK,
            scenarioWire = null,
            legacyScenarioWire = null,
        )

        assertThat(command).isEqualTo(DebugCommand.Command.Mock(MockProjection.Scenario()))
    }

    @Test
    fun canonicalMock_withScenario_roundTrips() {
        val scenario = MockProjection.Scenario(
            name = "Adb Source",
            mode = VideoMode(1280, 720, 30),
            panelExpanded = false,
        )

        val command = DebugCommand.parse(
            action = DebugCommand.ACTION,
            command = DebugCommand.COMMAND_MOCK,
            scenarioWire = scenario.toWire(),
            legacyScenarioWire = null,
        )

        assertThat(command).isEqualTo(DebugCommand.Command.Mock(scenario))
    }

    @Test
    fun canonicalCommands_allowlistExactNames() {
        assertThat(
            DebugCommand.parse(DebugCommand.ACTION, DebugCommand.COMMAND_SHIZUKU_REQUEST, null, null),
        ).isEqualTo(DebugCommand.Command.ShizukuRequest)
        assertThat(
            DebugCommand.parse(DebugCommand.ACTION, DebugCommand.COMMAND_STATUS, null, null),
        ).isEqualTo(DebugCommand.Command.Status)
    }

    @Test
    fun legacyMockAction_preservesScenario() {
        val scenario = MockProjection.Scenario(name = "Legacy Source", panelExpanded = false)

        val command = DebugCommand.parse(
            action = MockProjection.ACTION,
            command = null,
            scenarioWire = null,
            legacyScenarioWire = scenario.toWire(),
        )

        assertThat(command).isEqualTo(DebugCommand.Command.Mock(scenario))
    }

    @Test
    fun parse_rejectsUnknownActionCommandAndMalformedPayload() {
        assertThat(DebugCommand.parse("other.action", DebugCommand.COMMAND_STATUS, null, null)).isNull()
        assertThat(DebugCommand.parse(DebugCommand.ACTION, null, null, null)).isNull()
        assertThat(DebugCommand.parse(DebugCommand.ACTION, "status ", null, null)).isNull()
        assertThat(DebugCommand.parse(DebugCommand.ACTION, "reserved", null, null)).isNull()
        assertThat(DebugCommand.parse(DebugCommand.ACTION, DebugCommand.COMMAND_MOCK, "v0;bad", null)).isNull()
        assertThat(DebugCommand.parse(MockProjection.ACTION, null, null, null)).isNull()
        assertThat(DebugCommand.parse(MockProjection.ACTION, null, null, "not-wire")).isNull()
    }

    @Test
    fun idleRule_allowsOnlyUnbusyReadyOrFrozenPhases() {
        assertThat(DebugCommand.isIdle(snapshot(ScreenPhase.FROZEN))).isTrue()
        assertThat(DebugCommand.isIdle(snapshot(ScreenPhase.READY))).isTrue()
        assertThat(DebugCommand.isIdle(snapshot(ScreenPhase.ADVERTISING))).isFalse()
        assertThat(DebugCommand.isIdle(snapshot(ScreenPhase.READY, advertisingEnabled = true))).isFalse()
        assertThat(DebugCommand.isIdle(snapshot(ScreenPhase.FROZEN, showPicture = true))).isFalse()
    }

    @Test
    fun statusFormat_isDeterministic() {
        val report = PrivilegeReport(
            shizukuServiceRunning = true,
            shizukuAuthorized = true,
            helperRunning = true,
            rootAvailable = true,
        )
        val snapshot = snapshot(ScreenPhase.READY, wfdOwner = WfdOwner.SHIZUKU)

        assertThat(DebugCommand.formatStatus(report, snapshot)).isEqualTo(
            "owner=SHIZUKU phase=READY helper=true shizukuRunning=true shizukuAuthorized=true " +
                "rootAvailable=true advertising=false picture=false",
        )
    }

    private fun snapshot(
        phase: ScreenPhase,
        wfdOwner: WfdOwner = WfdOwner.NONE,
        advertisingEnabled: Boolean = false,
        showPicture: Boolean = false,
    ): SessionSnapshot = SessionSnapshot(
        phase = phase,
        wfdOwner = wfdOwner,
        tileState = TileState.GRAY,
        widgetStatus = WidgetStatus.UNAVAILABLE,
        advertisingEnabled = advertisingEnabled,
        shouldRequestShizukuPermission = false,
        canReadWmSize = false,
        showPicture = showPicture,
    )
}
