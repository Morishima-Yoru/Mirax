package me.trinitrix.mirax

import com.google.common.truth.Truth.assertThat
import me.trinitrix.mirax.session.ConnectionDiagnosticsRepository
import me.trinitrix.mirax.session.ConnectionHistory
import me.trinitrix.mirax.session.ConnectionRun
import me.trinitrix.mirax.session.MiraxSession
import me.trinitrix.mirax.session.OverlayPermissionReport
import me.trinitrix.mirax.session.PrivilegeReport
import me.trinitrix.mirax.session.ScreenPhase
import me.trinitrix.mirax.session.SessionAction
import me.trinitrix.mirax.session.SessionEffect
import me.trinitrix.mirax.session.SessionSettings
import me.trinitrix.mirax.session.SessionSnapshot
import me.trinitrix.mirax.session.TestConnectionHistory
import me.trinitrix.mirax.session.VideoMode
import me.trinitrix.mirax.session.WifiReport
import me.trinitrix.mirax.session.WmSizeReading
import org.junit.Test

/** Exercises the production-used dispatch, commit, provisioning and acknowledgement sequence. */
class SessionHostDispatchTest {
    private val beforeEffects = listOf(
        HostCall.SAVE_ADVERTISING, HostCall.SAVE_RESOLUTION, HostCall.WIFI, HostCall.AUTO_STOP,
        HostCall.KEEP_ALIVE, HostCall.WIDGET, HostCall.TILE, HostCall.FLOATING_BALL,
    )
    private val afterEffects = listOf(HostCall.OWNER, HostCall.ADVERTISE, HostCall.RECEIVER, HostCall.REFRESH)
    private val fullRoute = listOf(HostCall.OWNER) + beforeEffects + afterEffects

    /** Public dependencies of one real host, without Android construction or name resolution. */
    private class Fixture(
        settings: SessionSettings = SessionSettings(advertisingEnabled = true, provisioningConsumed = true),
        ownerReady: Boolean = true,
    ) {
        val history = TestConnectionHistory()
        val session = MiraxSession(settings, history)
        val native = RecordingSessionHostEffects(session)
        val host = SessionHostImplementation(session, native)

        init {
            if (ownerReady) {
                session.report(PrivilegeReport(helperRunning = true))
                session.handle(SessionAction.BeaconListening)
            }
        }
    }

    /** @return separately recorded calls after verifying the log, state, history and normal refresh */
    private fun dispatchPureLog(): RecordingSessionHostEffects {
        val fixture = Fixture()
        fixture.host.dispatchConnectionEvent(SessionAction.BeginConnectionRun("offline-source"))
        fixture.native.calls.clear()
        fixture.native.refreshSnapshots.clear()
        val before = fixture.session.snapshot()
        val result = fixture.host.dispatchConnectionEvent(SessionAction.AppendConnectionLog("  W/MiraxSink: warning  "))
        assertThat(result.handshakeLog).isEqualTo("W/MiraxSink: warning")
        assertThat(fixture.history.currentHandshakeLog()).isEqualTo("W/MiraxSink: warning")
        assertThat(before.copy(handshakeLog = result.handshakeLog)).isEqualTo(result)
        assertThat(fixture.native.refreshSnapshots).containsExactly(result)
        assertThat(result.effects).isEmpty()
        println("effectFreeLog actualCounts=${fixture.native.calls.groupingBy { it }.eachCount()} order=${fixture.native.calls}")
        return fixture.native
    }

    /** Log-only AppendConnectionLog takes exactly one no-effects local snapshot before the single refresh. */
    @Test
    fun effectFreeLog_singleLocalSnapshotBeforeRefresh() {
        val history = CountingHistory(TestConnectionHistory())
        val session = MiraxSession(
            SessionSettings(advertisingEnabled = true, provisioningConsumed = true),
            history,
        )
        session.report(PrivilegeReport(helperRunning = true))
        session.handle(SessionAction.BeaconListening)
        val native = RecordingSessionHostEffects(session)
        val host = SessionHostImplementation(session, native)
        host.dispatchConnectionEvent(SessionAction.BeginConnectionRun("offline-source"))
        val atEntry = history.runsCalls
        native.calls.clear()
        native.refreshSnapshots.clear()
        val result = host.dispatchConnectionEvent(SessionAction.AppendConnectionLog("  W/MiraxSink: warning  "))
        assertThat(result.handshakeLog).isEqualTo("W/MiraxSink: warning")
        // One local no-effects snapshot plus the unchanged fake refresh snapshot.
        assertThat(history.runsCalls - atEntry).isEqualTo(2)
        assertThat(result.effects).isEmpty()
        assertThat(native.calls).containsExactly(HostCall.REFRESH)
        assertThat(native.refreshSnapshots).containsExactly(result)
    }

    /** Public runs() counter; delegates every call to the real in-memory history. */
    private class CountingHistory(private val delegate: TestConnectionHistory) : ConnectionHistory by delegate {
        var runsCalls = 0
        override fun runs(): List<ConnectionRun> {
            runsCalls++
            return delegate.runs()
        }
    }

    @Test
    fun effectFreeLog_skipsBothPreferenceCalls() {
        val native = dispatchPureLog()
        assertThat(native.calls.count { it == HostCall.SAVE_ADVERTISING }).isEqualTo(0)
        assertThat(native.calls.count { it == HostCall.SAVE_RESOLUTION }).isEqualTo(0)
    }

    @Test
    fun effectFreeLog_skipsWifiAndServiceCalls() {
        val native = dispatchPureLog()
        assertThat(native.calls.filter {
            it in listOf(HostCall.WIFI, HostCall.AUTO_STOP, HostCall.KEEP_ALIVE, HostCall.FLOATING_BALL)
        }).isEmpty()
    }

    @Test
    fun effectFreeLog_skipsWidgetCalls() {
        assertThat(dispatchPureLog().calls.count { it == HostCall.WIDGET }).isEqualTo(0)
    }

    @Test
    fun effectFreeLog_skipsTileCalls() {
        assertThat(dispatchPureLog().calls.count { it == HostCall.TILE }).isEqualTo(0)
    }

    @Test
    fun effectFreeLog_skipsAdvertiseCalls() {
        assertThat(dispatchPureLog().calls.count { it == HostCall.ADVERTISE }).isEqualTo(0)
    }

    @Test
    fun effectFreeLog_onlyRefreshesWithoutOwnerOrReceiverSync() {
        assertThat(dispatchPureLog().calls).containsExactly(HostCall.REFRESH)
    }

    @Test
    fun nonLogActions_keepOriginalFullRouteAndOneShotOrder() {
        val fixture = Fixture()
        val actions = listOf(
            SessionAction.BeginConnectionRun("offline-source") to listOf(HostCall.RESOLVER),
            SessionAction.BeaconListening to emptyList(),
            SessionAction.EnteredPlay to emptyList(),
            SessionAction.FinishConnectionRun(true, emptyList()) to emptyList(),
            SessionAction.RequestEndConnection to emptyList(),
            SessionAction.EndConnection to emptyList(),
            SessionAction.ConnectionEnded to emptyList(),
            SessionAction.BeaconFailed to emptyList(),
            SessionAction.SetShowDebugMessages(false) to emptyList(),
        )
        for ((action, tail) in actions) {
            fixture.native.calls.clear()
            val oneShots = when (action) {
                SessionAction.EnteredPlay -> listOf(HostCall.BRING_PROJECTION)
                SessionAction.RequestEndConnection -> listOf(HostCall.CONFIRM_END)
                SessionAction.EndConnection -> listOf(HostCall.DROP)
                SessionAction.BeaconFailed -> listOf(HostCall.ADVERTISE_TOAST)
                else -> emptyList()
            }
            val result = fixture.host.dispatchConnectionEvent(action)
            assertThat(fixture.native.calls).containsExactlyElementsIn(
                listOf(HostCall.OWNER) + beforeEffects + oneShots + afterEffects + tail,
            ).inOrder()
            assertThat(result).isEqualTo(fixture.native.refreshSnapshots.last())
            assertThat(result.effects).isEmpty()
            println("nonLog action=$action order=${fixture.native.calls}")
        }
        assertThat(fixture.history.runs().single().succeeded).isTrue()
        assertThat(fixture.session.snapshot().showPicture).isFalse()
        assertThat(fixture.session.snapshot().advertisingEnabled).isFalse()
    }

    @Test
    fun pendingProvisioning_logReadsAndAppliesBeforeSavingPreferences() {
        val fixture = Fixture(SessionSettings(advertisingEnabled = true))
        fixture.native.wmSize = WmSizeReading(1200, 1920)
        fixture.native.rotation = 90
        assertThat(fixture.session.snapshot().effects).contains(SessionEffect.ReadPlainWmSizeForProvisioning)
        val result = fixture.host.dispatchConnectionEvent(SessionAction.AppendConnectionLog("provisioning pending"))
        assertThat(fixture.native.calls).containsExactlyElementsIn(
            listOf(HostCall.OWNER, HostCall.READ_WM_SIZE, HostCall.ROTATION) + beforeEffects + afterEffects,
        ).inOrder()
        assertThat(result.preferredMode).isEqualTo(VideoMode(1920, 1200, 60))
        assertThat(fixture.native.savedSettings.single()).isEqualTo(fixture.session.exportSettings())
        assertThat(fixture.native.savedSettings.single().provisioningConsumed).isTrue()
        assertThat(result.effects).isEmpty()
        fixture.native.calls.clear()
        fixture.host.dispatchConnectionEvent(SessionAction.AppendConnectionLog("provisioning completed"))
        assertThat(fixture.native.calls).containsExactly(HostCall.REFRESH)
    }

    @Test
    fun pendingOneShots_logPreservesNativeOrderAndRetainedProvisioningUntilReadSucceeds() {
        val fixture = Fixture(SessionSettings(), ownerReady = false)
        fixture.session.handle(SessionAction.TileTap)
        fixture.session.report(PrivilegeReport(helperRunning = true))
        fixture.session.report(WifiReport(false))
        fixture.session.handle(SessionAction.SetAdvertising(true))
        fixture.session.report(WifiReport(true))
        fixture.session.handle(SessionAction.SetAdvertising(true))
        fixture.session.handle(SessionAction.RequestOverlayPermission)
        fixture.session.report(OverlayPermissionReport(granted = false, canPrompt = false))
        fixture.session.handle(SessionAction.RequestOverlayPermission)
        fixture.session.enterMockConnected()
        fixture.session.report(OverlayPermissionReport(granted = true))
        fixture.session.handle(SessionAction.LeftProjectionToHome)
        fixture.session.handle(SessionAction.FloatingBallTapped)
        fixture.session.handle(SessionAction.RequestEndConnection)
        fixture.session.handle(SessionAction.EndConnection)
        fixture.session.handle(SessionAction.BeaconFailed)
        assertThat(fixture.session.snapshot().effects).containsExactly(
            SessionEffect.ReadPlainWmSizeForProvisioning, SessionEffect.ShowShizukuNotOpenToast,
            SessionEffect.ShowAdvertiseFailedToast, SessionEffect.ConfirmEndConnection, SessionEffect.DropActiveConnection,
            SessionEffect.RequestOverlayPermission, SessionEffect.OpenOverlaySettings, SessionEffect.BringProjectionToFront,
            SessionEffect.PromptEnableWifi,
        )
        val oneShots = listOf(
            HostCall.SHIZUKU_TOAST, HostCall.ADVERTISE_TOAST, HostCall.CONFIRM_END, HostCall.DROP,
            HostCall.REQUEST_OVERLAY, HostCall.OPEN_OVERLAY, HostCall.BRING_PROJECTION, HostCall.PROMPT_WIFI,
        )
        val result = fixture.host.dispatchConnectionEvent(SessionAction.AppendConnectionLog("all pending effects"))
        assertThat(fixture.native.calls).containsExactlyElementsIn(
            listOf(HostCall.OWNER, HostCall.READ_WM_SIZE) + beforeEffects + oneShots + afterEffects,
        ).inOrder()
        assertThat(result.effects).containsExactly(SessionEffect.ReadPlainWmSizeForProvisioning)
        fixture.native.calls.clear()
        fixture.host.dispatchConnectionEvent(SessionAction.AppendConnectionLog("still unavailable"))
        assertThat(fixture.native.calls).containsExactlyElementsIn(
            listOf(HostCall.OWNER, HostCall.READ_WM_SIZE) + beforeEffects + afterEffects,
        ).inOrder()
        assertThat(fixture.session.snapshot().effects).containsExactly(SessionEffect.ReadPlainWmSizeForProvisioning)
        fixture.native.calls.clear()
        fixture.native.wmSize = WmSizeReading(1200, 1920)
        fixture.host.dispatchConnectionEvent(SessionAction.AppendConnectionLog("read available"))
        assertThat(fixture.native.calls).containsExactlyElementsIn(
            listOf(HostCall.OWNER, HostCall.READ_WM_SIZE, HostCall.ROTATION) + beforeEffects + afterEffects,
        ).inOrder()
        assertThat(fixture.session.snapshot().effects).isEmpty()
    }

    @Test
    fun advertiseFailure_usesRealBeaconFailedAndOriginalCapturedReceiverCommand() {
        val fixture = Fixture()
        fixture.session.handle(SessionAction.EnteredPlay)
        fixture.native.advertiseOk = false
        val captured = fixture.session.snapshot().wfdAdvertise
        assertThat(captured).isNotNull()
        val result = fixture.host.dispatchConnectionEvent(SessionAction.AppendConnectionLog("pending play effect"))
        assertThat(fixture.native.calls).containsExactlyElementsIn(
            listOf(HostCall.OWNER) + beforeEffects + listOf(
                HostCall.BRING_PROJECTION, HostCall.OWNER, HostCall.ADVERTISE,
                HostCall.ADVERTISE_TOAST, HostCall.DROP, HostCall.RECEIVER, HostCall.REFRESH,
            ),
        ).inOrder()
        assertThat(fixture.native.savedAdvertising).containsExactly(true)
        assertThat(fixture.native.advertised).containsExactly(captured)
        assertThat(fixture.native.received).containsExactly(captured)
        assertThat(result.advertisingEnabled).isFalse()
        assertThat(result.wfdAdvertise).isNull()
        assertThat(result.showPicture).isFalse()
        assertThat(result.effects).isEmpty()
    }

    @Test
    fun beginRun_resolverUsesPostCommitPostRefreshGeneration() {
        val fixture = Fixture()
        val beforeGeneration = fixture.session.sourceNameGeneration
        fixture.native.onRefresh = { fixture.session.handle(SessionAction.ConnectionEnded) }
        val returned = fixture.host.dispatchConnectionEvent(SessionAction.BeginConnectionRun("offline-source"))
        assertThat(fixture.native.calls).containsExactlyElementsIn(fullRoute + HostCall.RESOLVER).inOrder()
        assertThat(fixture.session.sourceNameGeneration).isGreaterThan(beforeGeneration + 1)
        assertThat(fixture.native.resolved).containsExactly("offline-source" to fixture.session.sourceNameGeneration)
        assertThat(returned).isEqualTo(fixture.native.refreshSnapshots.single())
    }

    @Test
    fun blankBeginRun_preservesFullCommitAndRefreshWithoutResolver() {
        val fixture = Fixture()
        fixture.host.dispatchConnectionEvent(SessionAction.BeginConnectionRun(" \t "))
        assertThat(fixture.native.calls).containsExactlyElementsIn(fullRoute).inOrder()
        assertThat(fixture.native.resolved).isEmpty()
    }

    @Test
    fun noActiveRun_warningAndBlankLogsOnlyRefreshAndPreserveState() {
        val fixture = Fixture()
        val before = fixture.session.snapshot()
        for (line in listOf("W/MiraxSink: no active attempt", " \t ", "")) {
            assertThat(fixture.host.dispatchConnectionEvent(SessionAction.AppendConnectionLog(line))).isEqualTo(before)
        }
        assertThat(fixture.native.calls).containsExactly(HostCall.REFRESH, HostCall.REFRESH, HostCall.REFRESH)
        assertThat(fixture.history.runs()).isEmpty()
        assertThat(fixture.history.activeRun()).isNull()
    }

    @Test
    fun manyLogs_keepDiagnostic200LineBoundAndHistoryOrderWhileDebugHidden() {
        val fixture = Fixture()
        fixture.host.dispatchConnectionEvent(SessionAction.BeginConnectionRun("offline-source"))
        fixture.native.calls.clear()
        val lines = (0..204).map { "W/MiraxSink: warning-$it" }
        for (line in lines) {
            fixture.host.dispatchConnectionEvent(SessionAction.AppendConnectionLog(" $line "))
        }
        assertThat(fixture.native.calls).containsExactlyElementsIn(List(205) { HostCall.REFRESH })
        assertThat(fixture.session.snapshot().handshakeLog.lines()).containsExactlyElementsIn(lines.takeLast(200)).inOrder()
        fixture.host.dispatchConnectionEvent(SessionAction.SetShowDebugMessages(false))
        val hidden = fixture.host.dispatchConnectionEvent(SessionAction.AppendConnectionLog("W/MiraxSink: hidden"))
        assertThat(hidden.handshakeLog).isEmpty()
        fixture.host.dispatchConnectionEvent(SessionAction.FinishConnectionRun(false, emptyList()))
        assertThat(fixture.history.runs().single().log.lines()).containsExactlyElementsIn(lines + "W/MiraxSink: hidden").inOrder()
        assertThat(fixture.history.runs().single().succeeded).isFalse()
        // The existing memory history has no line cap; the real disk contract is tested separately.
    }

    /** @return public snapshot semantics, ignoring only independently generated wall-clock timestamps */
    private fun stable(snapshot: SessionSnapshot): SessionSnapshot = snapshot.copy(
        connectionRuns = snapshot.connectionRuns.map { it.copy(startedAtEpochMs = 0, endedAtEpochMs = 0) },
    )

    @Test
    fun mixedLogsAndRealActions_matchActualFullCommitControlOnPublicSemantics() {
        val candidate = Fixture()
        val control = Fixture()
        val actions = listOf(
            SessionAction.BeginConnectionRun("offline-one"),
            SessionAction.AppendConnectionLog(" first "),
            SessionAction.AppendConnectionLog("W/MiraxSink: warning"),
            SessionAction.AppendConnectionLog(" \t "),
            SessionAction.SetShowDebugMessages(false),
            SessionAction.AppendConnectionLog("hidden"),
            SessionAction.FinishConnectionRun(false, emptyList()),
            SessionAction.BeginConnectionRun("offline-two"),
            SessionAction.EnteredPlay,
            SessionAction.AppendConnectionLog("after play"),
            SessionAction.FinishConnectionRun(true, emptyList()),
            SessionAction.EndConnection,
            SessionAction.BeaconFailed,
        )
        for (action in actions) {
            candidate.native.calls.clear()
            control.native.calls.clear()
            val actual = candidate.host.dispatchConnectionEvent(action)
            val expected = if (action is SessionAction.AppendConnectionLog) {
                control.session.handle(action)
                control.host.commit().also { control.native.refresh() }
            } else {
                control.host.dispatchConnectionEvent(action)
            }
            assertThat(stable(actual)).isEqualTo(stable(expected))
            assertThat(candidate.session.exportSettings()).isEqualTo(control.session.exportSettings())
            assertThat(candidate.session.sourceNameGeneration).isEqualTo(control.session.sourceNameGeneration)
            if (action is SessionAction.AppendConnectionLog) {
                assertThat(candidate.native.calls).containsExactly(HostCall.REFRESH)
                assertThat(control.native.calls).containsExactlyElementsIn(fullRoute).inOrder()
            } else {
                assertThat(candidate.native.calls).containsExactlyElementsIn(control.native.calls).inOrder()
            }
        }
        assertThat(candidate.session.snapshot().phase).isNotEqualTo(ScreenPhase.CONNECTED)
        assertThat(candidate.history.runs().map { it.remoteHost }).containsExactly("offline-two", "offline-one").inOrder()
    }

    @Test
    fun diagnosticRepository_retains32FinishedRunsAnd200LinesThroughItsRealInterface() {
        val diagnostics = ConnectionDiagnosticsRepository()
        for (run in 0..34) {
            diagnostics.beginRun("offline-$run", emptyList())
            for (line in 0..204) diagnostics.appendLog("warning-$line")
            diagnostics.appendLog(" \t ")
            diagnostics.finishRun(false, emptyList())
        }
        assertThat(diagnostics.runs().map { it.remoteHost }).containsExactlyElementsIn(
            (3..34).reversed().map { "offline-$it" },
        ).inOrder()
        assertThat(diagnostics.runs().first().log.lines()).containsExactlyElementsIn(
            (5..204).map { "warning-$it" },
        ).inOrder()
    }

    @Test
    fun syncReceiver_carriesExplicitPreferredModeWithoutChangingAdvertiseCommand() {
        val preferred = VideoMode(1920, 1200, 60)
        val other = VideoMode(1280, 720, 50)
        val fixture = Fixture(
            SessionSettings(
                advertisingEnabled = true,
                preferredMode = preferred,
                checkedStandardModes = setOf(preferred, other),
                provisioningConsumed = true,
            ),
        )
        val captured = fixture.session.snapshot().wfdAdvertise
        assertThat(captured).isNotNull()

        fixture.host.commit()
        fixture.session.handle(SessionAction.CommitPreferredModeText(other.format()))
        fixture.host.commit()

        assertThat(fixture.native.advertised).containsExactly(captured, captured)
        assertThat(fixture.native.received).containsExactly(captured, captured)
        assertThat(fixture.native.receivedPreferred).containsExactly(preferred, other).inOrder()
    }
}
