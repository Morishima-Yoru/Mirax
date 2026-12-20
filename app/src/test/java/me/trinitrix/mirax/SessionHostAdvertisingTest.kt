package me.trinitrix.mirax

import android.content.ContextWrapper
import com.google.common.truth.Truth.assertThat
import java.util.concurrent.Executor
import me.trinitrix.mirax.session.MiraxSession
import me.trinitrix.mirax.session.OverlayPermissionReport
import me.trinitrix.mirax.session.PrivilegeReport
import me.trinitrix.mirax.session.ScreenPhase
import me.trinitrix.mirax.session.SessionAction
import me.trinitrix.mirax.session.SessionEffect
import me.trinitrix.mirax.session.SessionSettings
import me.trinitrix.mirax.session.SessionSnapshot
import me.trinitrix.mirax.session.ShizukuRequestPolicy
import me.trinitrix.mirax.data.history.TestConnectionHistory
import me.trinitrix.mirax.session.SinkAttemptSource
import me.trinitrix.mirax.session.TileState
import me.trinitrix.mirax.session.VideoMode
import me.trinitrix.mirax.session.WfdAdvertiseCommand
import me.trinitrix.mirax.session.WfdOwner
import me.trinitrix.mirax.session.WifiReport
import me.trinitrix.mirax.session.WidgetStatus
import me.trinitrix.mirax.session.WmSizeReading
import me.trinitrix.mirax.wfd.SinkProvisioningFence
import me.trinitrix.mirax.wfd.SinkWmReadCoordinator
import me.trinitrix.mirax.wfd.SinkWmReadScope
import org.junit.Test

/** Tests the real session through the host's advertising commit boundary. */
class SessionHostAdvertisingTest {
    @Test
    fun rejectedAdvertise_publishesOnlyFinalOffStateAndShowsOneFailure() {
        val session = MiraxSession(
            SessionSettings(advertisingEnabled = true, provisioningConsumed = true),
            TestConnectionHistory(),
        )
        session.report(PrivilegeReport(helperRunning = true))
        session.handle(SessionAction.RequestOverlayPermission)
        val published = mutableListOf<SessionSnapshot>()
        val effects = mutableListOf<SessionEffect>()
        val commands = mutableListOf<Boolean>()
        val sinkCommands = mutableListOf<Boolean>()

        val result = SessionHost.commitAdvertising(
            session = session,
            syncAdvertise = { command ->
                commands += command != null
                command == null
            },
            applyEffects = { snapshot ->
                effects += snapshot.effects
                session.handle(SessionAction.AcknowledgeEffects)
            },
            publish = { published += it },
            syncSink = { sinkCommands += it != null },
        )

        assertThat(commands).containsExactly(true, false).inOrder()
        assertThat(effects).containsExactly(
            SessionEffect.RequestOverlayPermission,
            SessionEffect.ShowAdvertiseFailedToast,
        ).inOrder()
        assertThat(published).containsExactly(result)
        assertThat(result.advertisingEnabled).isFalse()
        assertThat(result.tileState).isEqualTo(TileState.OFF)
        assertThat(result.wfdAdvertise).isNull()
        assertThat(result.widgetStatus).isEqualTo(WidgetStatus.OFF)
        assertThat(sinkCommands).containsExactly(false)
    }

    @Test
    fun armTimeout_afterAcceptedHandoff_publishesOffAndEndsActiveConnectionOnce() {
        val session = MiraxSession(
            SessionSettings(advertisingEnabled = true, provisioningConsumed = true),
            TestConnectionHistory(),
        )
        session.report(PrivilegeReport(helperRunning = true))
        val published = mutableListOf<SessionSnapshot>()
        val effects = mutableListOf<SessionEffect>()
        val sinkCommands = mutableListOf<Boolean>()
        val syncAdvertise: (WfdAdvertiseCommand?) -> Boolean = { true }
        val applyEffects: (SessionSnapshot) -> Unit = { snapshot ->
            effects += snapshot.effects
            session.handle(SessionAction.AcknowledgeEffects)
        }
        val publish: (SessionSnapshot) -> Unit = { published += it }
        val syncSink: (WfdAdvertiseCommand?) -> Unit = { sinkCommands += it != null }

        val arming = SessionHost.commitAdvertising(session, syncAdvertise, applyEffects, publish, syncSink)
        assertThat(arming.phase).isEqualTo(ScreenPhase.ARMING)
        assertThat(arming.tileState).isEqualTo(TileState.ARMING)
        assertThat(arming.advertisingEnabled).isTrue()
        assertThat(sinkCommands).containsExactly(true)

        session.handle(SessionAction.SetAdvertising(false))
        check(
            session.presentConnection(
                offeredModes = setOf(VideoMode(1920, 1080, 60)),
                selectedMode = VideoMode(1920, 1080, 60),
                sourceName = "Staging Source",
            ),
        ) { "Fixture must present a connected picture" }
        session.report(OverlayPermissionReport(granted = true))
        session.handle(SessionAction.LeftProjectionToHome)
        assertThat(session.snapshot().showFloatingBall).isTrue()
        session.handle(SessionAction.SetAdvertising(true))
        session.handle(SessionAction.BeaconFailed)
        val failed = SessionHost.commitAdvertising(session, syncAdvertise, applyEffects, publish, syncSink)
        SessionHost.commitAdvertising(session, syncAdvertise, applyEffects, publish, syncSink)

        assertThat(failed.advertisingEnabled).isFalse()
        assertThat(failed.tileState).isEqualTo(TileState.OFF)
        assertThat(failed.widgetStatus).isEqualTo(WidgetStatus.OFF)
        assertThat(failed.showPicture).isFalse()
        assertThat(failed.showFloatingBall).isFalse()
        assertThat(failed.wfdAdvertise).isNull()
        assertThat(published).containsExactly(arming, failed, failed).inOrder()
        assertThat(sinkCommands).containsExactly(true, false, false).inOrder()
        assertThat(effects).containsExactly(
            SessionEffect.ShowAdvertiseFailedToast,
            SessionEffect.DropActiveConnection,
        )
    }

    @Test
    fun listeningConfirmed_keepsBroadcastOn_withoutFailureToast() {
        val session = MiraxSession(
            SessionSettings(advertisingEnabled = true, provisioningConsumed = true),
            TestConnectionHistory(),
        )
        session.report(PrivilegeReport(helperRunning = true))
        val published = mutableListOf<SessionSnapshot>()
        val effects = mutableListOf<SessionEffect>()
        val sinkCommands = mutableListOf<Boolean>()
        val syncAdvertise: (WfdAdvertiseCommand?) -> Boolean = { true }
        val applyEffects: (SessionSnapshot) -> Unit = { snapshot ->
            effects += snapshot.effects
            session.handle(SessionAction.AcknowledgeEffects)
        }
        val publish: (SessionSnapshot) -> Unit = { published += it }
        val syncSink: (WfdAdvertiseCommand?) -> Unit = { sinkCommands += it != null }

        SessionHost.commitAdvertising(session, syncAdvertise, applyEffects, publish, syncSink)
        session.handle(SessionAction.BeaconListening)
        val listening = SessionHost.commitAdvertising(session, syncAdvertise, applyEffects, publish, syncSink)

        assertThat(listening.phase).isEqualTo(ScreenPhase.ADVERTISING)
        assertThat(listening.tileState).isEqualTo(TileState.ADVERTISING)
        assertThat(listening.advertisingEnabled).isTrue()
        assertThat(published.last()).isEqualTo(listening)
        assertThat(sinkCommands).containsExactly(true, true).inOrder()
        assertThat(effects).isEmpty()
    }

    @Test
    fun provisioningWmSize_readsOffMainAndHoldsAdvertiseUntilCalibrated() {
        val fixture = CalibrationFixture(provisioningConsumed = false)
        val initial = fixture.commit()
        assertThat(initial.phase).isEqualTo(ScreenPhase.ARMING)
        assertThat(fixture.displaysRead).isEmpty()
        assertThat(fixture.ownerCommands).isEmpty()
        assertThat(fixture.sinkCommands).isEmpty()

        fixture.runWorker()
        assertThat(fixture.displaysRead).containsExactly(null)
        assertThat(fixture.session.snapshot().preferredMode).isNull()
        assertThat(fixture.ownerCommands).isEmpty()
        assertThat(fixture.refreshes).isEqualTo(0)

        fixture.runMain()
        val calibrated = VideoMode(2176, 1812, 60)
        assertThat(fixture.ownerCommands.single()?.modes).contains(calibrated)
        assertThat(fixture.sinkCommands.single()?.modes).contains(calibrated)
        assertThat(fixture.published.last().preferredModeText).isEqualTo("2176×1812@60")
        assertThat(fixture.refreshes).isEqualTo(1)
    }

    @Test
    fun useThisScreen_readsOffMainAndCommitsCalibratedResolutionOnMain() {
        val fixture = CalibrationFixture()
        fixture.reading = WmSizeReading(1080, 2400)
        val immediate = fixture.useThisScreen(2)
        assertThat(immediate.miraxDisplayId).isEqualTo(2)
        assertThat(immediate.preferredMode).isNull()
        fixture.commit()
        assertThat(fixture.displaysRead).isEmpty()
        assertThat(fixture.ownerCommands).isEmpty()
        assertThat(fixture.sinkCommands).isEmpty()
        assertThat(fixture.refreshes).isEqualTo(0)

        fixture.runWorker()
        assertThat(fixture.displaysRead).containsExactly(2)
        assertThat(fixture.refreshes).isEqualTo(0)
        assertThat(fixture.ownerCommands).isEmpty()

        fixture.runMain()
        val calibrated = VideoMode(2400, 1080, 60)
        assertThat(fixture.refreshes).isEqualTo(1)
        assertThat(fixture.ownerCommands.single()?.modes).contains(calibrated)
        assertThat(fixture.sinkCommands.single()?.modes).contains(calibrated)
        assertThat(fixture.published.last().preferredMode).isEqualTo(calibrated)

        fixture.session.handle(SessionAction.FreezeConnectionOffer(null))
        assertThat(fixture.session.snapshot().connectionOffer?.preferredMode).isEqualTo(calibrated)
        assertThat(fixture.session.snapshot().connectionOffer?.modes).contains(calibrated)
    }

    @Test
    fun useThisScreen_does_not_overwrite_a_later_manual_resolution() {
        val manual = VideoMode(1920, 1080, 60)
        for (previousMode in listOf(null, manual)) {
            val fixture = CalibrationFixture(preferredMode = previousMode)
            fixture.reading = WmSizeReading(1080, 2400)
            fixture.useThisScreen(2)
            fixture.commit()
            assertThat(fixture.ownerCommands).isEmpty()

            fixture.runWorker()
            fixture.session.handle(SessionAction.PreferredModeFieldEdited)
            fixture.session.handle(SessionAction.CommitPreferredModeText("1920x1080@60"))
            fixture.runMain()

            assertThat(fixture.session.snapshot().preferredModeText).isEqualTo("1920×1080@60")
            assertThat(fixture.ownerCommands.single()?.modes).doesNotContain(VideoMode(2400, 1080, 60))
            assertThat(fixture.sinkCommands).containsExactlyElementsIn(fixture.ownerCommands)
            assertThat(fixture.refreshes).isEqualTo(0)
        }
    }

    @Test
    fun provisioningReleasesHandoffAtJoinedDeadlineWithoutApplyingLateRead() {
        val fixture = CalibrationFixture(provisioningConsumed = false)
        val originalDeadline = fixture.nowMs + 25L
        val originalRead = fixture.requestPlainWmReading(originalDeadline)
        val initialModes = fixture.commit().nextAdvertisementModes
        assertThat(fixture.ownerCommands).isEmpty()

        fixture.nowMs = originalDeadline
        fixture.runMain()
        assertThat(fixture.displaysRead).isEmpty()
        assertThat(fixture.activeWmRequest()).isSameInstanceAs(originalRead)
        assertThat(fixture.ownerCommands.single()?.modes).isEqualTo(initialModes)
        assertThat(fixture.sinkCommands).containsExactlyElementsIn(fixture.ownerCommands)

        fixture.runWorker()
        fixture.runMain()
        assertThat(fixture.displaysRead).containsExactly(null)
        assertThat(fixture.activeWmRequest()).isNull()
        assertThat(fixture.session.snapshot().preferredMode).isNull()
        assertThat(fixture.ownerCommands.map { it?.modes }.toSet()).containsExactly(initialModes)
        assertThat(fixture.refreshes).isEqualTo(0)
    }

    @Test
    fun provisioningRejectsOldScopeOnMainAndCommitsFreshRead() {
        for (rebind in listOf(true, false)) {
            val fixture = CalibrationFixture(provisioningConsumed = false)
            fixture.commit()
            fixture.runWorker()
            if (rebind) {
                fixture.ownerRevision++
            } else {
                fixture.fence = fixture.fence.copy(observedSource = SinkAttemptSource(1, 2L))
            }
            fixture.reading = WmSizeReading(1080, 2400)
            fixture.runMain()
            assertThat(fixture.session.snapshot().preferredMode).isNull()
            assertThat(fixture.ownerCommands).isEmpty()
            assertThat(fixture.refreshes).isEqualTo(0)

            fixture.runWorker()
            fixture.runMain()
            assertThat(fixture.displaysRead).containsExactly(null, null)
            assertThat(fixture.ownerCommands.single()?.modes).contains(VideoMode(2400, 1080, 60))
            assertThat(fixture.sinkCommands).containsExactlyElementsIn(fixture.ownerCommands)
            assertThat(fixture.refreshes).isEqualTo(1)
        }
    }

    @Test
    fun useThisScreen_releasesHandoffAtDeadlineWithoutRefreshingLateResult() {
        val fixture = CalibrationFixture()
        fixture.useThisScreen(2)
        val initialModes = fixture.commit().nextAdvertisementModes
        val deadline = checkNotNull(fixture.activeWmRequest()).deadlineMs
        fixture.nowMs = deadline - 1L
        fixture.runMain()
        assertThat(fixture.ownerCommands).isEmpty()

        fixture.nowMs = deadline
        fixture.runMain()
        assertThat(fixture.ownerCommands.single()?.modes).isEqualTo(initialModes)
        assertThat(fixture.sinkCommands).containsExactlyElementsIn(fixture.ownerCommands)
        fixture.runWorker()
        fixture.runMain()
        assertThat(fixture.session.snapshot().preferredMode).isNull()
        assertThat(fixture.ownerCommands).hasSize(1)
        assertThat(fixture.refreshes).isEqualTo(0)
    }

    @Test
    fun tileClick_wifiOff_promptsFromTileOnceAndDoesNotEnable() {
        val session = MiraxSession(
            SessionSettings(advertisingEnabled = false, provisioningConsumed = true),
            TestConnectionHistory(),
        )
        session.report(PrivilegeReport(helperRunning = true))
        session.report(WifiReport(enabled = false))
        session.handle(SessionAction.TileTap)
        var tilePrompts = 0
        var defaultPrompts = 0
        val applyEffects: (SessionSnapshot) -> Unit = { snapshot ->
            SessionHost.applyEffects(
                session = session,
                context = ContextWrapper(null),
                snapshot = snapshot,
                tileWifiPrompt = { tilePrompts++ },
                defaultWifiPrompt = { defaultPrompts++ },
            )
        }
        val commit = {
            SessionHost.commitAdvertising(
                session = session,
                syncAdvertise = { true },
                applyEffects = applyEffects,
                publish = {},
                syncSink = {},
            )
        }

        val snapshot = commit()
        assertThat(tilePrompts).isEqualTo(1)
        assertThat(defaultPrompts).isEqualTo(0)
        assertThat(snapshot.advertisingEnabled).isFalse()
        assertThat(snapshot.tileState).isEqualTo(TileState.OFF)
        assertThat(snapshot.wfdAdvertise).isNull()
        assertThat(snapshot.effects).isEmpty()

        commit()
        assertThat(tilePrompts).isEqualTo(1)
        assertThat(defaultPrompts).isEqualTo(0)
    }

    @Test
    fun promptEnableWifi_withoutTilePresenter_usesPlatformDefaultOnce() {
        val session = MiraxSession(
            SessionSettings(advertisingEnabled = false, provisioningConsumed = true),
            TestConnectionHistory(),
        )
        session.report(PrivilegeReport(helperRunning = true))
        session.report(WifiReport(enabled = false))
        session.handle(SessionAction.TileTap)
        var defaultPrompts = 0
        val applyEffects: (SessionSnapshot) -> Unit = { snapshot ->
            SessionHost.applyEffects(
                session = session,
                context = ContextWrapper(null),
                snapshot = snapshot,
                defaultWifiPrompt = { defaultPrompts++ },
            )
        }
        val snapshot = SessionHost.commitAdvertising(
            session = session,
            syncAdvertise = { true },
            applyEffects = applyEffects,
            publish = {},
            syncSink = {},
        )

        assertThat(defaultPrompts).isEqualTo(1)
        assertThat(snapshot.advertisingEnabled).isFalse()
        assertThat(snapshot.effects).isEmpty()
    }

    @Test
    fun tileTap_withoutOwner_offerable_emitsRequestEffectThroughCommit() {
        MiraxSession.shizukuAskedThisProcess = false
        val session = MiraxSession(
            SessionSettings(advertisingEnabled = false, provisioningConsumed = true),
            TestConnectionHistory(),
            ShizukuRequestPolicy.RELEASE,
        )
        session.report(
            PrivilegeReport(shizukuServiceRunning = true, shizukuAuthorized = false),
        )
        session.handle(SessionAction.TileTap)
        val seen = mutableListOf<SessionEffect>()
        val snapshot = SessionHost.commitAdvertising(
            session = session,
            syncAdvertise = { true },
            applyEffects = { seen += it.effects },
            publish = {},
            syncSink = {},
        )
        assertThat(seen).contains(SessionEffect.RequestShizukuPermission)
        assertThat(seen).doesNotContain(SessionEffect.ShowShizukuNotOpenToast)
        assertThat(snapshot.shouldRequestShizukuPermission).isTrue()
        assertThat(snapshot.effects).contains(SessionEffect.RequestShizukuPermission)
    }

    @Test
    fun setAdvertising_withoutOwner_offerable_emitsRequestEffectThroughCommit() {
        MiraxSession.shizukuAskedThisProcess = false
        val session = MiraxSession(
            SessionSettings(advertisingEnabled = false, provisioningConsumed = true),
            TestConnectionHistory(),
            ShizukuRequestPolicy.RELEASE,
        )
        session.report(
            PrivilegeReport(shizukuServiceRunning = true, shizukuAuthorized = false),
        )
        session.handle(SessionAction.SetAdvertising(true))
        val seen = mutableListOf<SessionEffect>()
        val snapshot = SessionHost.commitAdvertising(
            session = session,
            syncAdvertise = { true },
            applyEffects = { seen += it.effects },
            publish = {},
            syncSink = {},
        )
        assertThat(seen).contains(SessionEffect.RequestShizukuPermission)
        assertThat(snapshot.advertisingEnabled).isFalse()
        assertThat(snapshot.shouldRequestShizukuPermission).isTrue()
    }

    private class CalibrationFixture(
        provisioningConsumed: Boolean = true,
        preferredMode: VideoMode? = null,
    ) {
        val session = MiraxSession(
            SessionSettings(advertisingEnabled = true, provisioningConsumed = provisioningConsumed, preferredMode = preferredMode),
            TestConnectionHistory(),
        ).apply { report(PrivilegeReport(helperRunning = true)) }
        val ownerCommands = mutableListOf<WfdAdvertiseCommand?>()
        val sinkCommands = mutableListOf<WfdAdvertiseCommand?>()
        val published = mutableListOf<SessionSnapshot>()
        val displaysRead = mutableListOf<Int?>()
        var reading = WmSizeReading(1812, 2176)
        var fence = SinkProvisioningFence(1, null, null, null)
        var ownerRevision = 1L
        var nowMs = 1_000L
        var refreshes = 0
            private set

        private val workerTasks = ArrayDeque<Runnable>()
        private val mainTasks = mutableListOf<Pair<Long, () -> Unit>>()
        private val reader = SinkWmReadCoordinator(Executor { workerTasks.addLast(it) }) { displayId ->
            displaysRead += displayId
            reading
        }
        private val calibration = SessionWmCalibration(
            sessionNow = { session },
            nowMs = { nowMs },
            postMain = { delayMs, action -> mainTasks.add(nowMs + delayMs to action) },
            scopeNow = ::scope,
            requestReading = reader::request,
            activeRequest = reader::activeRequest,
        )

        fun commit(): SessionSnapshot {
            calibration.requestProvisioning(session, { 90 }, { commit() }, ::refresh)
            return SessionHost.commitAdvertising(
                session = session,
                syncAdvertise = { command ->
                    ownerCommands += command
                    true
                },
                applyEffects = { session.handle(SessionAction.AcknowledgeEffects) },
                publish = { published += it },
                syncSink = { sinkCommands += it },
                holdAdvertiseHandoff = { calibration.holdAdvertiseHandoff(session, it) },
            )
        }

        fun useThisScreen(displayId: Int): SessionSnapshot =
            calibration.useThisScreen(session, displayId, { 90 }, { commit() }, ::refresh)

        fun requestPlainWmReading(deadlineMs: Long): SinkWmReadCoordinator.Request =
            checkNotNull(reader.request(scope(WfdOwner.HELPER), deadlineMs))

        fun activeWmRequest(): SinkWmReadCoordinator.Request? = reader.activeRequest()

        fun runWorker() = workerTasks.removeFirst().run()

        fun runMain() {
            while (true) {
                val next = mainTasks.withIndex().minByOrNull { it.value.first } ?: return
                if (next.value.first > nowMs) return
                mainTasks.removeAt(next.index).second()
            }
        }

        private fun scope(owner: WfdOwner): SinkWmReadScope = SinkWmReadScope(owner, fence, ownerRevision)

        private fun refresh() {
            refreshes++
        }
    }
}
