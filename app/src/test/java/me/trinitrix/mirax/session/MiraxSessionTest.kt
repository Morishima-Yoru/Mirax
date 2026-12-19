package me.trinitrix.mirax.session

import com.google.common.truth.Truth.assertThat
import me.trinitrix.mirax.data.history.TestConnectionHistory
import me.trinitrix.mirax.wfd.rtsp.RtspSinkSession
import me.trinitrix.mirax.wfd.rtsp.WfdCapabilityTable
import org.junit.Before
import org.junit.Test

/**
 * Behaviour tests for the Mirax session seam (issues #2–#9, #11–#12).
 *
 * Seam under test: [MiraxSession] — feed settings, privilege reports, user
 * actions, picture rotation, and connection events; assert phase, WFD owner,
 * tile/widget state, next advertisement set, preferred mode (including
 * visible-picture axes), selected mode, picture scale, the WFD advertise
 * command, Back panel dismissal, and bottom-handle outputs. The frozen offer is
 * also exercised through its RTSP consumer. Placement is covered by [PicturePlacementTest].
 */
class MiraxSessionTest {
    @Before
    fun resetProcessShizukuFlag() {
        MiraxSession.shizukuAskedThisProcess = false
    }

    /** Privileged owner ready and listen confirmed — UI may say Broadcasting. */
    private fun sessionWithBroadcast(
        settings: SessionSettings = SessionSettings(advertisingEnabled = true),
        privilege: PrivilegeReport = PrivilegeReport(helperRunning = true),
    ): MiraxSession {
        val session = MiraxSession(settings, TestConnectionHistory())
        session.report(privilege)
        if (settings.advertisingEnabled && session.snapshot().wfdOwner != WfdOwner.NONE) {
            session.handle(SessionAction.BeaconListening)
        }
        return session
    }

    private fun freshSession(): MiraxSession = MiraxSession(SessionSettings(), TestConnectionHistory())

    private fun releaseSession(): MiraxSession =
        MiraxSession(SessionSettings(), TestConnectionHistory(), ShizukuRequestPolicy.RELEASE)


    @Test
    fun freshInstall_advertisingIsOff() {
        val session = freshSession()
        assertThat(session.snapshot().advertisingEnabled).isFalse()
    }

    @Test
    fun noOwner_phaseIsFrozen_tileGray_widgetUnavailable() {
        val session = freshSession()
        session.report(PrivilegeReport())
        val snap = session.snapshot()
        assertThat(snap.phase).isEqualTo(ScreenPhase.FROZEN)
        assertThat(snap.wfdOwner).isEqualTo(WfdOwner.NONE)
        assertThat(snap.tileState).isEqualTo(TileState.GRAY)
        assertThat(snap.widgetStatus).isEqualTo(WidgetStatus.UNAVAILABLE)
    }

    @Test
    fun frozen_cannotTurnAdvertisingOn_andCannotReadWmSize() {
        val session = freshSession()
        session.report(PrivilegeReport())
        session.handle(SessionAction.SetAdvertising(true))
        val snap = session.snapshot()
        assertThat(snap.advertisingEnabled).isFalse()
        assertThat(snap.phase).isEqualTo(ScreenPhase.FROZEN)
        assertThat(snap.canReadWmSize).isFalse()
    }

    @Test
    fun debugPolicy_neverRequestsShizukuPermission() {
        val session = freshSession()
        session.report(
            PrivilegeReport(shizukuServiceRunning = true, shizukuAuthorized = false),
        )
        session.handle(SessionAction.OpenApp)
        val opened = session.snapshot()
        assertThat(opened.shouldRequestShizukuPermission).isFalse()
        assertThat(opened.canOfferShizukuPermission).isFalse()
        assertThat(opened.effects).doesNotContain(SessionEffect.RequestShizukuPermission)
        session.handle(SessionAction.TileTap)
        assertThat(session.snapshot().shouldRequestShizukuPermission).isFalse()
        session.handle(SessionAction.RequestShizukuAuthorization)
        assertThat(session.snapshot().shouldRequestShizukuPermission).isFalse()
    }

    @Test
    fun releasePolicy_openAppThenPrivilegeReport_requestsOnceAfterInitialization() {
        val session = releaseSession()
        session.handle(SessionAction.OpenApp)
        assertThat(session.snapshot().shouldRequestShizukuPermission).isFalse()

        session.report(
            PrivilegeReport(shizukuServiceRunning = true, shizukuAuthorized = false),
        )
        val requested = session.snapshot()
        assertThat(requested.shouldRequestShizukuPermission).isTrue()
        assertThat(requested.canOfferShizukuPermission).isTrue()
        assertThat(requested.effects).contains(SessionEffect.RequestShizukuPermission)

        session.handle(SessionAction.AcknowledgeEffects)
        session.handle(SessionAction.Retry)
        session.report(
            PrivilegeReport(shizukuServiceRunning = true, shizukuAuthorized = false),
        )
        assertThat(session.snapshot().shouldRequestShizukuPermission).isFalse()
        assertThat(session.snapshot().effects).doesNotContain(SessionEffect.RequestShizukuPermission)
    }

    @Test
    fun releasePolicy_helperOwner_skipsLaunchRequest() {
        val session = releaseSession()
        session.handle(SessionAction.OpenApp)
        session.report(
            PrivilegeReport(
                shizukuServiceRunning = true,
                shizukuAuthorized = false,
                helperRunning = true,
            ),
        )
        val snap = session.snapshot()
        assertThat(snap.wfdOwner).isEqualTo(WfdOwner.HELPER)
        assertThat(snap.shouldRequestShizukuPermission).isFalse()
        assertThat(snap.effects).doesNotContain(SessionEffect.RequestShizukuPermission)
    }

    @Test
    fun releasePolicy_authorizedShizuku_skipsLaunchRequest() {
        val session = releaseSession()
        session.handle(SessionAction.OpenApp)
        session.report(
            PrivilegeReport(shizukuServiceRunning = true, shizukuAuthorized = true),
        )
        val snap = session.snapshot()
        assertThat(snap.wfdOwner).isEqualTo(WfdOwner.SHIZUKU)
        assertThat(snap.shouldRequestShizukuPermission).isFalse()
    }

    @Test
    fun releasePolicy_firstReportWithoutShizuku_consumesLaunchEvaluation() {
        val session = releaseSession()
        session.handle(SessionAction.OpenApp)
        session.report(PrivilegeReport())
        assertThat(session.snapshot().shouldRequestShizukuPermission).isFalse()
        session.report(
            PrivilegeReport(shizukuServiceRunning = true, shizukuAuthorized = false),
        )
        assertThat(session.snapshot().shouldRequestShizukuPermission).isFalse()
    }

    @Test
    fun releasePolicy_openAppAfterPrivilegeReport_requestsImmediately() {
        val session = releaseSession()
        session.report(
            PrivilegeReport(shizukuServiceRunning = true, shizukuAuthorized = false),
        )
        assertThat(session.snapshot().shouldRequestShizukuPermission).isFalse()
        session.handle(SessionAction.OpenApp)
        assertThat(session.snapshot().shouldRequestShizukuPermission).isTrue()
    }

    @Test
    fun releasePolicy_dialogAction_requestsWhenNotYetAsked() {
        val session = releaseSession()
        session.report(
            PrivilegeReport(shizukuServiceRunning = true, shizukuAuthorized = false),
        )
        session.handle(SessionAction.RequestShizukuAuthorization)
        assertThat(session.snapshot().shouldRequestShizukuPermission).isTrue()
        assertThat(session.snapshot().effects).contains(SessionEffect.RequestShizukuPermission)
    }

    @Test
    fun tileTap_withoutOwner_requestsPermissionOnceWhenOfferable() {
        val session = releaseSession()
        session.report(
            PrivilegeReport(shizukuServiceRunning = true, shizukuAuthorized = false),
        )
        session.handle(SessionAction.TileTap)
        assertThat(session.snapshot().shouldRequestShizukuPermission).isTrue()
        assertThat(session.snapshot().effects).doesNotContain(SessionEffect.ShowShizukuNotOpenToast)

        session.handle(SessionAction.Retry)
        assertThat(session.snapshot().shouldRequestShizukuPermission).isFalse()
    }

    @Test
    fun setAdvertising_withoutOwner_requestsPermissionOnceWhenOfferable() {
        val session = releaseSession()
        session.report(
            PrivilegeReport(shizukuServiceRunning = true, shizukuAuthorized = false),
        )
        session.handle(SessionAction.SetAdvertising(true))
        assertThat(session.snapshot().shouldRequestShizukuPermission).isTrue()
        assertThat(session.snapshot().advertisingEnabled).isFalse()
    }

    @Test
    fun broadcastAction_withHelperOwner_neverRequestsPermission() {
        val session = releaseSession()
        session.report(PrivilegeReport(helperRunning = true))
        session.handle(SessionAction.TileTap)
        assertThat(session.snapshot().shouldRequestShizukuPermission).isFalse()
        session.handle(SessionAction.SetAdvertising(true))
        assertThat(session.snapshot().shouldRequestShizukuPermission).isFalse()
    }

    @Test
    fun setAdvertisingOff_offerableProbe_neverRequestsPermission() {
        val session = releaseSession()
        session.report(
            PrivilegeReport(shizukuServiceRunning = true, shizukuAuthorized = false),
        )
        session.handle(SessionAction.SetAdvertising(false))
        assertThat(session.snapshot().shouldRequestShizukuPermission).isFalse()
        assertThat(session.snapshot().effects).doesNotContain(SessionEffect.RequestShizukuPermission)
    }

    @Test
    fun newStay_doesNotReaskShizukuWithinProcess() {
        val first = releaseSession()
        first.report(
            PrivilegeReport(shizukuServiceRunning = true, shizukuAuthorized = false),
        )
        first.handle(SessionAction.TileTap)
        assertThat(first.snapshot().shouldRequestShizukuPermission).isTrue()
        first.handle(SessionAction.Retry)
        assertThat(first.snapshot().shouldRequestShizukuPermission).isFalse()

        // Same process, new session: the dialog already fired once, so later
        // user broadcast actions skip instead of re-popping.
        val second = releaseSession()
        second.report(
            PrivilegeReport(shizukuServiceRunning = true, shizukuAuthorized = false),
        )
        second.handle(SessionAction.TileTap)
        assertThat(second.snapshot().shouldRequestShizukuPermission).isFalse()
    }

    @Test
    fun explicitShizukuOffer_followsLiveProbeThroughAutoWait() {
        val session = releaseSession()
        session.handle(SessionAction.OpenApp)
        assertThat(session.snapshot().canOfferShizukuPermission).isFalse()

        session.report(
            PrivilegeReport(shizukuServiceRunning = true, shizukuAuthorized = false),
        )
        assertThat(session.snapshot().phase).isEqualTo(ScreenPhase.FROZEN)
        assertThat(session.snapshot().canOfferShizukuPermission).isTrue()

        session.handle(SessionAction.AutoWait)
        assertThat(session.snapshot().canOfferShizukuPermission).isTrue()
        assertThat(session.snapshot().shouldRequestShizukuPermission).isFalse()

        session.report(
            PrivilegeReport(shizukuServiceRunning = false, shizukuAuthorized = false),
        )
        assertThat(session.snapshot().canOfferShizukuPermission).isFalse()

        session.report(
            PrivilegeReport(shizukuServiceRunning = true, shizukuAuthorized = true),
        )
        val ready = session.snapshot()
        assertThat(ready.canOfferShizukuPermission).isFalse()
        assertThat(ready.phase).isEqualTo(ScreenPhase.READY)
    }

    @Test
    fun helperOnly_ownerIsHelper_readyWhenAdvertisingOff() {
        val session = freshSession()
        session.report(PrivilegeReport(helperRunning = true))
        val snap = session.snapshot()
        assertThat(snap.wfdOwner).isEqualTo(WfdOwner.HELPER)
        assertThat(snap.phase).isEqualTo(ScreenPhase.READY)
        assertThat(snap.tileState).isEqualTo(TileState.OFF)
        assertThat(snap.widgetStatus).isEqualTo(WidgetStatus.OFF)
        assertThat(snap.canReadWmSize).isTrue()
    }

    @Test
    fun helperOnly_advertisingOn_phaseIsAdvertising() {
        val session = sessionWithBroadcast()
        val snap = session.snapshot()
        assertThat(snap.wfdOwner).isEqualTo(WfdOwner.HELPER)
        assertThat(snap.phase).isEqualTo(ScreenPhase.ADVERTISING)
        assertThat(snap.tileState).isEqualTo(TileState.ADVERTISING)
        assertThat(snap.widgetStatus).isEqualTo(WidgetStatus.ADVERTISING)
    }

    @Test
    fun shizukuReady_takesPriorityOverHelper() {
        val session = MiraxSession(SessionSettings(advertisingEnabled = true), TestConnectionHistory())
        session.report(
            PrivilegeReport(
                shizukuServiceRunning = true,
                shizukuAuthorized = true,
                helperRunning = true,
                rootAvailable = true,
            ),
        )
        val snap = session.snapshot()
        assertThat(snap.wfdOwner).isEqualTo(WfdOwner.SHIZUKU)
        assertThat(snap.wfdAdvertise?.owner).isEqualTo(WfdOwner.SHIZUKU)
        assertThat(snap.advertisingEnabled).isTrue()
        assertThat(snap.phase).isEqualTo(ScreenPhase.ARMING)
    }

    @Test
    fun advertisingOn_withoutBeaconListening_isArmingNotBroadcasting() {
        val session = MiraxSession(SessionSettings(advertisingEnabled = true), TestConnectionHistory())
        session.report(PrivilegeReport(helperRunning = true))
        assertThat(session.snapshot().phase).isEqualTo(ScreenPhase.ARMING)
        assertThat(session.snapshot().advertisingEnabled).isTrue()
        assertThat(session.snapshot().tileState).isEqualTo(TileState.ARMING)
    }

    @Test
    fun beaconListening_promotesArmingToAdvertising() {
        val session = MiraxSession(SessionSettings(advertisingEnabled = true), TestConnectionHistory())
        session.report(PrivilegeReport(helperRunning = true))
        session.handle(SessionAction.BeaconListening)
        assertThat(session.snapshot().phase).isEqualTo(ScreenPhase.ADVERTISING)
        assertThat(session.snapshot().tileState).isEqualTo(TileState.ADVERTISING)
    }

    @Test
    fun beaconFailed_clearsSwitch_andToasts() {
        val session = MiraxSession(SessionSettings(advertisingEnabled = true), TestConnectionHistory())
        session.report(PrivilegeReport(helperRunning = true))
        session.handle(SessionAction.BeaconFailed)
        val snap = session.snapshot()
        assertThat(snap.advertisingEnabled).isFalse()
        assertThat(snap.phase).isEqualTo(ScreenPhase.READY)
        assertThat(snap.effects).contains(SessionEffect.ShowAdvertiseFailedToast)
    }

    /** Verifies domain rejection preserves pending provisioning without replaying acknowledged failure effects. */
    @Test
    fun beaconFailed_afterBroadcastNameChange_keepsDomainOffAndProvisioningPending() {
        val session = sessionWithBroadcast()
        val before = session.snapshot()
        assertThat(before.phase).isEqualTo(ScreenPhase.ADVERTISING)
        assertThat(before.wfdAdvertise).isNotNull()
        assertThat(before.effects).containsExactly(SessionEffect.ReadPlainWmSizeForProvisioning)

        session.handle(SessionAction.SetDisplayNameOverride("Renamed receiver"))
        val changed = session.snapshot()
        assertThat(changed.wfdAdvertise?.broadcastName).isEqualTo("Renamed receiver")
        assertThat(changed.wfdAdvertise).isNotEqualTo(before.wfdAdvertise)
        session.handle(SessionAction.AcknowledgeEffects)
        session.handle(SessionAction.BeaconFailed)

        val failed = session.snapshot()
        assertThat(failed.phase).isEqualTo(ScreenPhase.READY)
        assertThat(failed.advertisingEnabled).isFalse()
        assertThat(failed.wfdAdvertise).isNull()
        assertThat(session.exportSettings().advertisingEnabled).isFalse()
        assertThat(failed.widgetStatus).isEqualTo(WidgetStatus.OFF)
        assertThat(failed.effects).containsExactly(
            SessionEffect.ReadPlainWmSizeForProvisioning,
            SessionEffect.ShowAdvertiseFailedToast,
        )

        session.handle(SessionAction.AcknowledgeEffects)
        val acknowledged = session.snapshot()
        assertThat(acknowledged.effects).containsExactly(SessionEffect.ReadPlainWmSizeForProvisioning)
        session.handle(SessionAction.BeaconFailed)
        assertThat(session.snapshot()).isEqualTo(acknowledged)
    }

    @Test
    fun ownerDisappears_returnsToFrozen_switchPreserved_noSpawnEffects() {
        val session = sessionWithBroadcast()
        session.report(PrivilegeReport())
        val snap = session.snapshot()
        assertThat(snap.phase).isEqualTo(ScreenPhase.FROZEN)
        assertThat(snap.wfdOwner).isEqualTo(WfdOwner.NONE)
        assertThat(snap.advertisingEnabled).isTrue()
        assertThat(snap.tileState).isEqualTo(TileState.GRAY)
        assertThat(snap.widgetStatus).isEqualTo(WidgetStatus.UNAVAILABLE)
        assertThat(snap.effects).isEmpty()
    }

    @Test
    fun frozen_orBeaconFailed_showsCompatibilityNotice() {
        val frozen = freshSession().snapshot()
        assertThat(frozen.phase).isEqualTo(ScreenPhase.FROZEN)
        assertThat(frozen.showCompatibilityNotice).isTrue()

        val denied = MiraxSession(SessionSettings(advertisingEnabled = true), TestConnectionHistory())
        denied.report(PrivilegeReport(helperRunning = true))
        assertThat(denied.snapshot().showCompatibilityNotice).isFalse()
        denied.handle(SessionAction.BeaconFailed)
        val snapshot = denied.snapshot()
        assertThat(snapshot.phase).isEqualTo(ScreenPhase.READY)
        assertThat(snapshot.wfdOwner).isEqualTo(WfdOwner.HELPER)
        assertThat(snapshot.advertisingEnabled).isFalse()
        assertThat(snapshot.showCompatibilityNotice).isTrue()
        assertThat(snapshot.effects).contains(SessionEffect.ShowAdvertiseFailedToast)
    }

    @Test
    fun broadcastAutoStop_defaultsToFiveMinutes_invalidNegativeFallsBack() {
        val session = freshSession()
        assertThat(session.exportSettings().broadcastAutoStopMinutes).isEqualTo(5)
        session.handle(SessionAction.SetBroadcastAutoStopMinutes(-3))
        assertThat(session.snapshot().broadcastAutoStopMinutes).isEqualTo(1)
        session.handle(SessionAction.SetBroadcastAutoStopMinutes(0))
        assertThat(session.snapshot().broadcastAutoStopMinutes).isEqualTo(0)
        session.handle(SessionAction.SetBroadcastAutoStopMinutes(200))
        assertThat(session.snapshot().broadcastAutoStopMinutes).isEqualTo(180)
    }

    @Test
    fun standbyNavigation_allDestinationsAndHierarchy() {
        val start = StandbyNavigationState()
        assertThat(start.current).isEqualTo(StandbyDestination.STANDBY)
        assertThat(start.homeOrigin).isEqualTo(StandbyDestination.STANDBY)
        assertThat(start.parent()).isNull()
        assertThat(start.stepUp()).isNull()

        // Switch to legacy dashboard home
        val dashboard = start.openHome(StandbyDestination.DASHBOARD)
        assertThat(dashboard.current).isEqualTo(StandbyDestination.DASHBOARD)
        assertThat(dashboard.homeOrigin).isEqualTo(StandbyDestination.DASHBOARD)
        assertThat(dashboard.parent()).isNull()

        // History and About are standalone, including when opened from the legacy home.
        for (page in listOf(StandbyDestination.HISTORY, StandbyDestination.ABOUT)) {
            val standalone = dashboard.navigateTo(page)
            assertThat(standalone.parent()).isEqualTo(StandbyDestination.STANDBY)
            assertThat(standalone.stepUp()).isEqualTo(start)
        }

        // From Standby: sections return to Standby
        val standby = dashboard.openHome(StandbyDestination.STANDBY)
        for (section in listOf(
            StandbyDestination.HISTORY,
            StandbyDestination.BROADCAST,
            StandbyDestination.PICTURE,
            StandbyDestination.CONTROL,
            StandbyDestination.APP,
            StandbyDestination.ABOUT,
        )) {
            val state = standby.navigateTo(section)
            assertThat(state.parent()).isEqualTo(StandbyDestination.STANDBY)
            assertThat(state.stepUp()?.current).isEqualTo(StandbyDestination.STANDBY)
        }

        // Subpages: Language/Appearance -> App -> Standby
        for (sub in listOf(StandbyDestination.LANGUAGE, StandbyDestination.APPEARANCE)) {
            val child = standby.navigateTo(sub)
            assertThat(child.parent()).isEqualTo(StandbyDestination.APP)
            val app = child.stepUp()
            assertThat(app?.current).isEqualTo(StandbyDestination.APP)
            assertThat(app?.stepUp()).isEqualTo(standby)
        }

        // Subpages: Custom/Modes -> Picture -> Standby
        for (sub in listOf(StandbyDestination.CUSTOM, StandbyDestination.MODES)) {
            val subState = standby.navigateTo(sub)
            assertThat(subState.parent()).isEqualTo(StandbyDestination.PICTURE)
            val picState = subState.stepUp()
            assertThat(picState?.current).isEqualTo(StandbyDestination.PICTURE)
            assertThat(picState?.stepUp()?.current).isEqualTo(StandbyDestination.STANDBY)
        }
    }

    @Test
    fun rootExitConfirmation_firstInsideBoundaryExpiredAndReset() {
        var currentTime = 1_000L
        val confirmation = RootExitConfirmation(timeoutMs = 2_000L, clock = { currentTime })

        assertThat(confirmation.isPending).isFalse()

        // 1. First press: arms confirmation, returns false (show toast)
        assertThat(confirmation.onPress()).isFalse()
        assertThat(confirmation.isPending).isTrue()

        // 2. Second press inside window (e.g. +1000ms): returns true (leave app)
        currentTime += 1_000L
        assertThat(confirmation.onPress()).isTrue()
        assertThat(confirmation.isPending).isFalse()

        // 3. Exact boundary (press at t=0, second press at t=2000): should confirm
        currentTime = 5_000L
        assertThat(confirmation.onPress()).isFalse()
        currentTime = 7_000L // exact 2000ms boundary
        assertThat(confirmation.isPending).isTrue()
        assertThat(confirmation.onPress()).isTrue()

        // 4. Expired boundary (press at t=0, second press at t=2001): expired, arms new cycle
        currentTime = 10_000L
        assertThat(confirmation.onPress()).isFalse()
        currentTime = 12_001L // 2001ms (expired)
        assertThat(confirmation.isPending).isFalse()
        assertThat(confirmation.onPress()).isFalse() // first press of new cycle
        assertThat(confirmation.isPending).isTrue()

        // 5. Reset on navigation/background/overlay cancels pending state
        confirmation.reset()
        assertThat(confirmation.isPending).isFalse()
        assertThat(confirmation.onPress()).isFalse()
    }

    @Test
    fun shizukuServiceUpButUnauthorized_withHelper_ownerRemainsHelper() {
        val session = freshSession()
        session.report(
            PrivilegeReport(
                shizukuServiceRunning = true,
                shizukuAuthorized = false,
                helperRunning = true,
            ),
        )
        assertThat(session.snapshot().wfdOwner).isEqualTo(WfdOwner.HELPER)
        assertThat(session.snapshot().phase).isEqualTo(ScreenPhase.READY)
    }

    @Test
    fun shizukuReady_meansServiceAndAuthorized() {
        val session = freshSession()
        session.report(
            PrivilegeReport(shizukuServiceRunning = true, shizukuAuthorized = false),
        )
        assertThat(session.snapshot().wfdOwner).isEqualTo(WfdOwner.NONE)

        session.report(
            PrivilegeReport(shizukuServiceRunning = true, shizukuAuthorized = true),
        )
        assertThat(session.snapshot().wfdOwner).isEqualTo(WfdOwner.SHIZUKU)
        assertThat(session.snapshot().phase).isEqualTo(ScreenPhase.READY)
    }

    @Test
    fun unfrozen_userCanToggleAdvertising() {
        val session = freshSession()
        session.report(PrivilegeReport(helperRunning = true))
        session.handle(SessionAction.SetAdvertising(true))
        session.handle(SessionAction.BeaconListening)
        assertThat(session.snapshot().phase).isEqualTo(ScreenPhase.ADVERTISING)
        session.handle(SessionAction.SetAdvertising(false))
        assertThat(session.snapshot().phase).isEqualTo(ScreenPhase.READY)
    }

    // --- Issue #3: language and effective broadcast name ---

    @Test
    fun followSystem_traditionalChineseSystem_resolvesTraditionalChinese() {
        val session = freshSession()
        session.report(SystemLocaleReport(isTraditionalChinese = true))
        val snap = session.snapshot()
        assertThat(snap.languagePreference).isEqualTo(LanguagePreference.FOLLOW_SYSTEM)
        assertThat(snap.appLanguage).isEqualTo(AppLanguage.TRADITIONAL_CHINESE)
    }

    @Test
    fun followSystem_nonTraditionalSystem_includingSimplified_resolvesEnglish() {
        val session = freshSession()
        session.report(SystemLocaleReport(isTraditionalChinese = false))
        assertThat(session.snapshot().appLanguage).isEqualTo(AppLanguage.ENGLISH)
    }

    @Test
    fun pinTraditionalChinese_overridesSystemLocale() {
        val session = freshSession()
        session.report(SystemLocaleReport(isTraditionalChinese = false))
        session.handle(SessionAction.SetLanguagePreference(LanguagePreference.TRADITIONAL_CHINESE))
        val snap = session.snapshot()
        assertThat(snap.languagePreference).isEqualTo(LanguagePreference.TRADITIONAL_CHINESE)
        assertThat(snap.appLanguage).isEqualTo(AppLanguage.TRADITIONAL_CHINESE)
    }

    @Test
    fun pinEnglish_overridesTraditionalChineseSystem() {
        val session = freshSession()
        session.report(SystemLocaleReport(isTraditionalChinese = true))
        session.handle(SessionAction.SetLanguagePreference(LanguagePreference.ENGLISH))
        val snap = session.snapshot()
        assertThat(snap.languagePreference).isEqualTo(LanguagePreference.ENGLISH)
        assertThat(snap.appLanguage).isEqualTo(AppLanguage.ENGLISH)
    }

    @Test
    fun returnToFollowSystem_usesLatestLocaleReport() {
        val session = MiraxSession(
            SessionSettings(languagePreference = LanguagePreference.ENGLISH),
            TestConnectionHistory(),
        )
        session.report(SystemLocaleReport(isTraditionalChinese = true))
        session.handle(SessionAction.SetLanguagePreference(LanguagePreference.FOLLOW_SYSTEM))
        assertThat(session.snapshot().appLanguage).isEqualTo(AppLanguage.TRADITIONAL_CHINESE)
    }

    @Test
    fun withoutOverride_effectiveNameFollowsDeviceNameReports() {
        val session = freshSession()
        session.report(DeviceNameReport("Fold-One"))
        assertThat(session.snapshot().effectiveBroadcastName).isEqualTo("Fold-One")
        assertThat(session.snapshot().displayNameFollowsDevice).isTrue()
        assertThat(session.snapshot().displayNameOverride).isNull()

        session.report(DeviceNameReport("Fold-Two"))
        assertThat(session.snapshot().effectiveBroadcastName).isEqualTo("Fold-Two")
        assertThat(session.snapshot().displayNameFollowsDevice).isTrue()
    }

    @Test
    fun savedNonEmptyOverride_stopsFollowing_evenIfEqualToDeviceName() {
        val session = freshSession()
        session.report(DeviceNameReport("Phone-A"))
        session.handle(SessionAction.SetDisplayNameOverride("Phone-A"))
        var snap = session.snapshot()
        assertThat(snap.effectiveBroadcastName).isEqualTo("Phone-A")
        assertThat(snap.displayNameFollowsDevice).isFalse()
        assertThat(snap.displayNameOverride).isEqualTo("Phone-A")

        session.report(DeviceNameReport("Phone-B"))
        snap = session.snapshot()
        assertThat(snap.effectiveBroadcastName).isEqualTo("Phone-A")
        assertThat(snap.displayNameFollowsDevice).isFalse()
    }

    @Test
    fun emptyOrWhitespaceOverride_clearsAndResumesFollowing() {
        val session = MiraxSession(
            SessionSettings(displayNameOverride = "Custom"),
            TestConnectionHistory(),
        )
        session.report(DeviceNameReport("Device-X"))
        assertThat(session.snapshot().effectiveBroadcastName).isEqualTo("Custom")

        session.handle(SessionAction.SetDisplayNameOverride("   "))
        var snap = session.snapshot()
        assertThat(snap.displayNameOverride).isNull()
        assertThat(snap.displayNameFollowsDevice).isTrue()
        assertThat(snap.effectiveBroadcastName).isEqualTo("Device-X")

        session.handle(SessionAction.SetDisplayNameOverride(""))
        snap = session.snapshot()
        assertThat(snap.displayNameFollowsDevice).isTrue()
        assertThat(snap.effectiveBroadcastName).isEqualTo("Device-X")
    }

    @Test
    fun following_fieldHintIsDeviceName_notVariableToken() {
        val session = freshSession()
        session.report(DeviceNameReport("Living Room Fold"))
        val snap = session.snapshot()
        assertThat(snap.displayNameFollowsDevice).isTrue()
        assertThat(snap.displayNameFieldHint).isEqualTo("Living Room Fold")
        assertThat(snap.displayNameFieldHint).doesNotContain("$")
        assertThat(snap.effectiveBroadcastName).isEqualTo("Living Room Fold")
    }

    @Test
    fun frozen_languageAndDisplayNameRemainEditable() {
        val session = freshSession()
        session.report(PrivilegeReport())
        session.report(SystemLocaleReport(isTraditionalChinese = false))
        session.report(DeviceNameReport("Frozen-Phone"))
        assertThat(session.snapshot().phase).isEqualTo(ScreenPhase.FROZEN)

        session.handle(SessionAction.SetLanguagePreference(LanguagePreference.TRADITIONAL_CHINESE))
        session.handle(SessionAction.SetDisplayNameOverride("Sink-1"))
        val snap = session.snapshot()
        assertThat(snap.phase).isEqualTo(ScreenPhase.FROZEN)
        assertThat(snap.appLanguage).isEqualTo(AppLanguage.TRADITIONAL_CHINESE)
        assertThat(snap.effectiveBroadcastName).isEqualTo("Sink-1")
        assertThat(snap.displayNameFollowsDevice).isFalse()
    }

    // --- Issue #4: shared broadcast switch, tile tap/probe, widget status ---

    @Test
    fun tileAndWidget_coverGrayOffAdvertisingConnectedAndUnavailable() {
        val session = freshSession()
        session.report(PrivilegeReport())
        assertThat(session.snapshot().tileState).isEqualTo(TileState.GRAY)
        assertThat(session.snapshot().widgetStatus).isEqualTo(WidgetStatus.UNAVAILABLE)

        session.report(PrivilegeReport(helperRunning = true))
        assertThat(session.snapshot().tileState).isEqualTo(TileState.OFF)
        assertThat(session.snapshot().widgetStatus).isEqualTo(WidgetStatus.OFF)

        session.handle(SessionAction.SetAdvertising(true))
        assertThat(session.snapshot().tileState).isEqualTo(TileState.ARMING)
        assertThat(session.snapshot().widgetStatus).isEqualTo(WidgetStatus.ADVERTISING)
        session.handle(SessionAction.BeaconListening)
        assertThat(session.snapshot().tileState).isEqualTo(TileState.ADVERTISING)
        assertThat(session.snapshot().widgetStatus).isEqualTo(WidgetStatus.ADVERTISING)

        session.handle(SessionAction.ConnectionEstablished)
        assertThat(session.snapshot().tileState).isEqualTo(TileState.CONNECTED)
        assertThat(session.snapshot().widgetStatus).isEqualTo(WidgetStatus.CONNECTED)
    }

    @Test
    fun tileTap_withOwner_togglesAdvertising() {
        val session = freshSession()
        session.report(PrivilegeReport(helperRunning = true))
        session.handle(SessionAction.TileTap)
        session.handle(SessionAction.BeaconListening)
        assertThat(session.snapshot().advertisingEnabled).isTrue()
        assertThat(session.snapshot().phase).isEqualTo(ScreenPhase.ADVERTISING)

        session.handle(SessionAction.TileTap)
        assertThat(session.snapshot().advertisingEnabled).isFalse()
        assertThat(session.snapshot().phase).isEqualTo(ScreenPhase.READY)
    }

    @Test
    fun tileTap_withoutOwner_offerable_requestsPermissionInsteadOfToast() {
        val session = releaseSession()
        session.report(
            PrivilegeReport(shizukuServiceRunning = true, shizukuAuthorized = false),
        )
        session.handle(SessionAction.TileTap)
        val snap = session.snapshot()
        assertThat(snap.advertisingEnabled).isFalse()
        assertThat(snap.phase).isEqualTo(ScreenPhase.FROZEN)
        assertThat(snap.shouldRequestShizukuPermission).isTrue()
        assertThat(snap.effects).doesNotContain(SessionEffect.ShowShizukuNotOpenToast)
    }

    @Test
    fun tileTap_withoutOwner_unofferable_showsToastWithoutRequest() {
        val session = freshSession()
        session.report(PrivilegeReport())
        session.handle(SessionAction.TileTap)
        val snap = session.snapshot()
        assertThat(snap.advertisingEnabled).isFalse()
        assertThat(snap.phase).isEqualTo(ScreenPhase.FROZEN)
        assertThat(snap.shouldRequestShizukuPermission).isFalse()
        assertThat(snap.effects).contains(SessionEffect.ShowShizukuNotOpenToast)
    }

    @Test
    fun tileTap_shizukuDown_sameToast_switchUnchanged() {
        val session = freshSession()
        session.report(PrivilegeReport())
        session.handle(SessionAction.TileTap)
        val snap = session.snapshot()
        assertThat(snap.advertisingEnabled).isFalse()
        assertThat(snap.effects).contains(SessionEffect.ShowShizukuNotOpenToast)
        assertThat(snap.shouldRequestShizukuPermission).isFalse()
    }

    @Test
    fun grayTileProbeSuccess_hostTurnsAdvertisingOn_viaSetAdvertising() {
        // Tile host: report privilege first, then SetAdvertising(true) when owner appears.
        val session = freshSession()
        session.report(PrivilegeReport())
        assertThat(session.snapshot().tileState).isEqualTo(TileState.GRAY)

        session.report(
            PrivilegeReport(shizukuServiceRunning = true, shizukuAuthorized = true),
        )
        session.handle(SessionAction.SetAdvertising(true))
        session.handle(SessionAction.BeaconListening)
        val snap = session.snapshot()
        assertThat(snap.advertisingEnabled).isTrue()
        assertThat(snap.phase).isEqualTo(ScreenPhase.ADVERTISING)
        assertThat(snap.tileState).isEqualTo(TileState.ADVERTISING)
        assertThat(snap.shouldRequestShizukuPermission).isFalse()
    }

    @Test
    fun advertisingOn_ownerAppears_phaseBecomesAdvertising() {
        val session = MiraxSession(SessionSettings(advertisingEnabled = true), TestConnectionHistory())
        session.report(PrivilegeReport())
        assertThat(session.snapshot().phase).isEqualTo(ScreenPhase.FROZEN)

        session.report(PrivilegeReport(helperRunning = true))
        assertThat(session.snapshot().phase).isEqualTo(ScreenPhase.ARMING)
        session.handle(SessionAction.BeaconListening)
        assertThat(session.snapshot().phase).isEqualTo(ScreenPhase.ADVERTISING)
        assertThat(session.snapshot().advertisingEnabled).isTrue()
    }

    @Test
    fun turnAdvertisingOff_whileConnected_endsConnection_returnsToReady() {
        val session = sessionWithBroadcast()
        session.handle(SessionAction.ConnectionEstablished)
        assertThat(session.snapshot().phase).isEqualTo(ScreenPhase.CONNECTED)

        session.handle(SessionAction.SetAdvertising(false))
        val snap = session.snapshot()
        assertThat(snap.advertisingEnabled).isFalse()
        assertThat(snap.phase).isEqualTo(ScreenPhase.READY)
        assertThat(snap.effects).contains(SessionEffect.DropActiveConnection)
        assertThat(snap.tileState).isEqualTo(TileState.OFF)
        assertThat(snap.widgetStatus).isEqualTo(WidgetStatus.OFF)
    }

    @Test
    fun connectionEnded_doesNotTurnAdvertisingOff() {
        val session = sessionWithBroadcast()
        session.handle(SessionAction.ConnectionEstablished)
        session.handle(SessionAction.ConnectionEnded)
        val snap = session.snapshot()
        assertThat(snap.advertisingEnabled).isTrue()
        assertThat(snap.phase).isEqualTo(ScreenPhase.ADVERTISING)
        assertThat(snap.tileState).isEqualTo(TileState.ADVERTISING)
        assertThat(snap.widgetStatus).isEqualTo(WidgetStatus.ADVERTISING)
    }

    @Test
    fun tileTap_whileConnected_turnsOffAndEndsConnection() {
        val session = MiraxSession(SessionSettings(advertisingEnabled = true), TestConnectionHistory())
        session.report(
            PrivilegeReport(shizukuServiceRunning = true, shizukuAuthorized = true),
        )
        session.handle(SessionAction.ConnectionEstablished)
        session.handle(SessionAction.TileTap)
        val snap = session.snapshot()
        assertThat(snap.advertisingEnabled).isFalse()
        assertThat(snap.phase).isEqualTo(ScreenPhase.READY)
    }

    // --- Issue #5: preferred mode, standard checklist, advertisement set ---

    @Test
    fun preferredMode_keepsLegalSizes_includingNonMultipleOf16_andFoldSizes() {
        val session = freshSession()
        session.handle(SessionAction.CommitPreferredModeText("2176×1812@60"))
        assertThat(session.snapshot().preferredMode).isEqualTo(VideoMode(2176, 1812, 60))

        session.handle(SessionAction.CommitPreferredModeText("2112x1760@60"))
        assertThat(session.snapshot().preferredMode).isEqualTo(VideoMode(2112, 1760, 60))

        session.handle(SessionAction.CommitPreferredModeText("1920×1080@60"))
        assertThat(session.snapshot().preferredMode).isEqualTo(VideoMode(1920, 1080, 60))
    }

    @Test
    fun preferredMode_2112x1760at60_staysItsOwnMode() {
        val session = freshSession()
        session.handle(SessionAction.CommitPreferredModeText("2112×1760@60"))
        assertThat(session.snapshot().preferredMode).isEqualTo(VideoMode(2112, 1760, 60))
        assertThat(session.snapshot().preferredMode).isNotEqualTo(VideoMode(2176, 1812, 60))
    }

    /** Verifies preferred text rounds to integer Hz, ties up, within 24 through 240. */
    @Test
    fun preferredRefresh_roundsToIntegerWithTiesUp_andClampsPositiveInputs() {
        val cases = listOf(
            "24" to 24,
            "27" to 27,
            "27.5" to 28,
            "42" to 42,
            "55" to 55,
            "59.49" to 59,
            "59.5" to 60,
            "119.5" to 120,
            "144" to 144,
            "239.49" to 239,
            "239.5" to 240,
            "240" to 240,
            "0.1" to 24,
            "23" to 24,
            "240.5" to 240,
            "1000" to 240,
        )
        val session = freshSession()
        for ((input, expectedHz) in cases) {
            session.handle(SessionAction.CommitPreferredModeText("1280×720@$input"))
            assertThat(session.snapshot().preferredMode).isEqualTo(VideoMode(1280, 720, expectedHz))
        }
    }

    /** Verifies high refresh shrinks the picture along its aspect, not the requested Hz. */
    @Test
    fun preferredMode_overLevel51_shrinksAlongAspect() {
        val session = freshSession()
        for (refreshHz in listOf(60, 120, 240)) {
            session.handle(SessionAction.CommitPreferredModeText("7680×4320@$refreshHz"))
            val mode = checkNotNull(session.snapshot().preferredMode)
            assertThat(mode.refreshHz).isEqualTo(refreshHz)
            assertThat(mode.width).isLessThan(7680)
            assertThat(mode.height).isLessThan(4320)
            assertThat(H264Level51.fits(mode)).isTrue()
            val aspect = 7680.0 / 4320.0
            assertThat(mode.width.toDouble() / mode.height.toDouble()).isWithin(0.05).of(aspect)
            assertThat(mode).isNotEqualTo(VideoMode(1920, 1080, 60))
        }
    }

    @Test
    fun preferredMode_unparseable_restoresLastAccepted_orStaysEmpty() {
        val session = freshSession()
        session.handle(SessionAction.CommitPreferredModeText("not-a-mode"))
        assertThat(session.snapshot().preferredMode).isNull()
        assertThat(session.snapshot().preferredModeText).isEmpty()

        session.handle(SessionAction.CommitPreferredModeText("1280×720@144"))
        assertThat(session.snapshot().preferredMode).isEqualTo(VideoMode(1280, 720, 144))

        val invalidInputs = listOf(
            "garbage", "0×720@60", "1280×0@60", "2147483648×720@60",
            "1280×720@0", "1280×720@-1", "1280×720@NaN", "1280×720@Infinity",
            "1280×720@1e2", "1280×720@.5", "1280×720@60.",
        )
        for (input in invalidInputs) {
            session.handle(SessionAction.CommitPreferredModeText(input))
            assertThat(session.snapshot().preferredMode).isEqualTo(VideoMode(1280, 720, 144))
            assertThat(session.snapshot().preferredModeText).isEqualTo("1280×720@144")
        }
    }

    @Test
    fun preferredMode_blankClearsPreferredMode() {
        val session = MiraxSession(
            SessionSettings(preferredMode = VideoMode(1280, 720, 60), provisioningConsumed = true),
            TestConnectionHistory(),
        )
        session.handle(SessionAction.CommitPreferredModeText("   "))
        assertThat(session.snapshot().preferredMode).isNull()
        assertThat(session.snapshot().nextAdvertisementModes)
            .containsAtLeastElementsIn(StandardVideoModes.DEFAULT_CHECKED)
        assertThat(session.snapshot().customModes).contains(VideoMode(1280, 720, 60))
    }

    @Test
    fun freshInstall_defaultStandardChecks_andNoPreferred_advertisesOnlyChecked() {
        val session = freshSession()
        val snap = session.snapshot()
        assertThat(snap.preferredMode).isNull()
        assertThat(snap.nextAdvertisementModes)
            .containsExactlyElementsIn(StandardVideoModes.DEFAULT_CHECKED)
        val checked = snap.standardModes.filter { it.checked }.map { it.mode }.toSet()
        assertThat(checked).containsExactlyElementsIn(StandardVideoModes.DEFAULT_CHECKED)
        assertThat(checked.map { it.width to it.height }.toSet()).containsExactly(
            1920 to 1080,
            1920 to 1200,
            1600 to 1200,
        )
    }

    /** Verifies opt-in Microsoft selections survive settings export and restoration. */
    @Test
    fun microsoftModesAreOptInAndRetainedAcrossSettingsRestore() {
        val session = freshSession()
        val mode = VideoMode(2160, 1440, 60)
        assertThat(session.snapshot().nextAdvertisementModes).doesNotContain(mode)

        session.handle(SessionAction.SetStandardModeChecked(mode, checked = true))

        assertThat(session.snapshot().nextAdvertisementModes).contains(mode)
        val saved = session.exportSettings()
        assertThat(saved.checkedStandardModes).contains(mode)
        val restored = MiraxSession(saved, TestConnectionHistory())
        assertThat(restored.snapshot().nextAdvertisementModes).contains(mode)

        restored.handle(SessionAction.SetStandardModeChecked(mode, checked = false))
        assertThat(restored.snapshot().nextAdvertisementModes).doesNotContain(mode)
        assertThat(restored.exportSettings().checkedStandardModes).doesNotContain(mode)
    }

    /** Verifies first-time provisioning cannot opt into a Microsoft mode in either orientation. */
    @Test
    fun automaticProvisioningDoesNotEnableUncheckedMicrosoftModes() {
        for (rotation in listOf(0, 90)) {
            val session = freshSession()
            session.report(PrivilegeReport(helperRunning = true))
            session.report(PictureRotationReport(degrees = rotation))
            val reading = if (rotation == 0) {
                WmSizeReading(physicalWidth = 2160, physicalHeight = 1440)
            } else {
                WmSizeReading(physicalWidth = 1440, physicalHeight = 2160)
            }

            session.handle(SessionAction.ApplyProvisioningWmSize(reading))

            assertThat(session.snapshot().preferredMode).isNull()
            assertThat(session.snapshot().microsoftModes.any { it.checked }).isFalse()
            assertThat(session.snapshot().nextAdvertisementModes)
                .containsExactlyElementsIn(StandardVideoModes.DEFAULT_CHECKED)
            assertThat(session.exportSettings().provisioningConsumed).isTrue()
            assertThat(session.exportSettings().preferredMode).isNull()
            session.report(PrivilegeReport())
            session.report(PrivilegeReport(helperRunning = true))
            assertThat(session.snapshot().effects)
                .doesNotContain(SessionEffect.ReadPlainWmSizeForProvisioning)
        }
    }

    /** Verifies provisioning can prefer a Microsoft mode already explicitly enabled. */
    @Test
    fun automaticProvisioningRetainsExplicitMicrosoftOptIn() {
        val mode = VideoMode(2160, 1440, 60)
        val session = freshSession()
        session.handle(SessionAction.SetStandardModeChecked(mode, checked = true))
        session.report(PrivilegeReport(helperRunning = true))

        session.handle(
            SessionAction.ApplyProvisioningWmSize(WmSizeReading(physicalWidth = 2160, physicalHeight = 1440)),
        )

        assertThat(session.snapshot().preferredMode).isEqualTo(mode)
        assertThat(session.snapshot().nextAdvertisementModes).contains(mode)
        assertThat(session.exportSettings().checkedStandardModes).contains(mode)
    }

    /** Verifies provisioning does not enable a sibling refresh of an opted-in Microsoft mode. */
    @Test
    fun automaticProvisioningDoesNotPromoteAnUncheckedMicrosoftSibling() {
        val selected = VideoMode(2160, 1440, 30)
        val session = freshSession()
        session.handle(SessionAction.SetStandardModeChecked(selected, checked = true))
        session.report(PrivilegeReport(helperRunning = true))

        session.handle(
            SessionAction.ApplyProvisioningWmSize(WmSizeReading(physicalWidth = 2160, physicalHeight = 1440)),
        )

        assertThat(session.snapshot().preferredMode).isNull()
        assertThat(session.snapshot().nextAdvertisementModes).contains(selected)
        assertThat(session.snapshot().nextAdvertisementModes).doesNotContain(VideoMode(2160, 1440, 60))
        assertThat(session.exportSettings().checkedStandardModes).contains(selected)
    }

    /** Verifies the picker exposes supported modes and applies bulk selection changes. */
    @Test
    fun microsoftPickerShowsOnlySupportedModesAndBulkSelectionUpdatesRows() {
        val session = freshSession()
        val expected = listOf(
            VideoMode(1920, 1280, 30), VideoMode(1920, 1280, 60), VideoMode(1920, 1280, 24),
            VideoMode(2160, 1440, 30), VideoMode(2160, 1440, 60), VideoMode(2160, 1440, 24),
            VideoMode(2256, 1504, 30), VideoMode(2256, 1504, 60), VideoMode(2256, 1504, 24),
            VideoMode(2736, 1824, 30), VideoMode(2736, 1824, 24),
            VideoMode(3000, 2000, 30), VideoMode(3000, 2000, 24),
            VideoMode(3240, 2160, 30), VideoMode(3240, 2160, 24),
        )
        assertThat(session.snapshot().microsoftModes.map { it.mode }).containsExactlyElementsIn(expected)
        assertThat(session.snapshot().microsoftModes.any { it.checked }).isFalse()
        assertThat(session.snapshot().standardModes.map { it.mode }).containsNoneIn(expected)

        val unsupported = VideoMode(2736, 1824, 60)
        session.handle(SessionAction.SetStandardModesChecked(expected + unsupported, checked = true))
        assertThat(session.snapshot().microsoftModes.all { it.checked }).isTrue()
        assertThat(session.snapshot().nextAdvertisementModes).containsAtLeastElementsIn(expected)
        assertThat(session.snapshot().nextAdvertisementModes).doesNotContain(unsupported)

        session.handle(SessionAction.SetStandardModesChecked(expected, checked = false))
        assertThat(session.snapshot().microsoftModes.any { it.checked }).isFalse()
        assertThat(session.snapshot().nextAdvertisementModes).containsNoneIn(expected)
    }

    /** Verifies restored custom settings cannot advertise unsupported Microsoft modes. */
    @Test
    fun restoredOversizedMicrosoftModesCannotBypassOfferLimitsThroughCustomSettings() {
        val safe = VideoMode(2160, 1440, 60)
        val oversized = listOf(VideoMode(3000, 2000, 60), VideoMode(4500, 3000, 24))
        val session = MiraxSession(
            SessionSettings(
                checkedStandardModes = setOf(safe) + oversized,
                customModes = oversized,
                preferredMode = oversized.first(),
            ),
            TestConnectionHistory(),
        )
        assertThat(session.snapshot().nextAdvertisementModes).containsExactly(safe)
        // Loading on this receiver filters the offer without destroying saved choices.
        assertThat(session.exportSettings().customModes).containsExactlyElementsIn(oversized)
    }

    /** Verifies automatic screen sizing never enables an unchecked Microsoft refresh. */
    @Test
    fun automaticScreenSizeDoesNotInjectAnUncheckedMicrosoftSiblingRefresh() {
        val selected = VideoMode(2160, 1440, 60)
        val sibling = VideoMode(2160, 1440, 30)
        val session = sessionWithBroadcast(
            SessionSettings(advertisingEnabled = true, checkedStandardModes = setOf(selected)),
        )
        val reading = WmSizeReading(physicalWidth = 2160, physicalHeight = 1440)

        session.handle(SessionAction.FreezeConnectionOffer(reading))

        assertThat(session.snapshot().connectionOfferModes).containsExactly(selected)
        assertThat(session.snapshot().connectionPreferredMode).isNull()

        session.handle(SessionAction.ConnectionEnded)
        session.handle(SessionAction.SetStandardModeChecked(sibling, checked = true))
        session.handle(SessionAction.SetAdvertising(true))
        session.handle(SessionAction.BeaconListening)
        session.handle(SessionAction.FreezeConnectionOffer(reading))
        assertThat(session.snapshot().connectionOfferModes).containsExactly(selected, sibling)
        assertThat(session.snapshot().connectionPreferredMode).isEqualTo(sibling)
    }

    @Test
    fun frozenConnectionOfferMatchesM3AndCannotBeWidenedByM4OrSettings() {
        val preferred = VideoMode(2176, 1812, 60)
        val fallback = VideoMode(2176, 1812, 30)
        val injected = VideoMode(720, 1280, 30)
        val standard = VideoMode(640, 480, 60)
        val microsoft = VideoMode(2160, 1440, 60)
        val uncheckedSibling = VideoMode(2160, 1440, 30)
        val session = sessionWithBroadcast(SessionSettings(
            advertisingEnabled = true,
            preferredMode = preferred,
            checkedStandardModes = setOf(standard, microsoft),
            touchEnabled = true,
        ))
        session.handle(SessionAction.BeginConnectionRun("192.0.2.1"))
        session.handle(SessionAction.FreezeConnectionOffer(WmSizeReading(720, 1280)))

        val frozen = session.snapshot()
        assertThat(frozen.connectionPreferredMode).isEqualTo(preferred)
        assertThat(frozen.selectedMode).isNull()
        val expectedOffer = setOf(preferred, fallback, injected, standard, microsoft)
        assertThat(frozen.connectionOfferModes).containsExactlyElementsIn(expectedOffer)
        assertThat(frozen.nextAdvertisementModes).containsNoneOf(fallback, injected, uncheckedSibling)
        val rtsp = RtspSinkSession(WfdCapabilityTable(
            requireNotNull(frozen.connectionOfferModes), frozen.connectionPreferredMode, "Mirax", frozen.touchEnabled,
            frozen.maxVideoBitrateBps,
        ))
        val reply = rtsp.handle(
            "GET_PARAMETER rtsp://localhost/wfd1.0 RTSP/1.0\r\nCSeq: 2\r\n\r\n" +
                "wfd_video_formats\r\nmicrosoft_video_formats\r\nmicrosoft_custom_video_formats\r\n",
        ).single()
        assertThat(reply).contains("microsoft_custom_video_formats: 0880 0714 003C, 02D0 0500 001E, 0880 0714 001E\r\n")
        assertThat(reply).contains("microsoft_video_formats: 000000000010\r\n")
        rtsp.handle(
            "SET_PARAMETER rtsp://localhost/wfd1.0 RTSP/1.0\r\nCSeq: 3\r\n\r\n" +
                "microsoft_custom_video_formats: 0880 0714 001E\r\n",
        )
        assertThat(rtsp.snapshot.selectedMode).isEqualTo(fallback)
        session.handle(SessionAction.SourceSelectedMode(requireNotNull(rtsp.snapshot.selectedMode)))

        session.handle(SessionAction.SetStandardModeChecked(uncheckedSibling, checked = true))
        session.handle(SessionAction.FreezeConnectionOffer(null))
        rtsp.handle(
            "SET_PARAMETER rtsp://localhost/wfd1.0 RTSP/1.0\r\nCSeq: 4\r\n\r\n" +
                "microsoft_video_formats: 000000000008\r\n",
        )
        assertThat(rtsp.snapshot.selectedMode).isEqualTo(fallback)
        session.handle(SessionAction.SourceSelectedMode(uncheckedSibling))
        session.handle(SessionAction.EnteredPlay)
        val active = session.snapshot()
        assertThat(active.selectedMode).isEqualTo(fallback)
        assertThat(active.connectionOfferModes).containsExactlyElementsIn(expectedOffer)
        assertThat(active.nextAdvertisementModes).contains(uncheckedSibling)

        session.handle(SessionAction.BeginConnectionRun("192.0.2.2"))
        session.handle(SessionAction.FreezeConnectionOffer(null))
        assertThat(session.snapshot().connectionOfferModes).contains(uncheckedSibling)
        assertThat(session.snapshot().connectionOfferModes).doesNotContain(injected)
        assertThat(session.snapshot().selectedMode).isNull()
    }

    /** Verifies setting changes preserve the frozen offer and active source selection. */
    @Test
    fun microsoftSettingEditsDoNotMutateFrozenOfferOrSelectedResolution() {
        val mode = VideoMode(2160, 1440, 60)
        val oldSibling = VideoMode(2160, 1440, 24)
        val newSibling = VideoMode(2160, 1440, 30)
        val session = sessionWithBroadcast(
            SessionSettings(
                advertisingEnabled = true,
                checkedStandardModes = setOf(mode, oldSibling),
                autoAddWmSizeOnConnect = false,
                touchEnabled = false,
            ),
        )
        session.handle(SessionAction.FreezeConnectionOffer(null))
        assertThat(session.snapshot().connectionOfferModes).containsExactly(mode, oldSibling)

        session.handle(SessionAction.SetStandardModeChecked(mode, checked = false))
        session.handle(SessionAction.SetStandardModeChecked(oldSibling, checked = false))
        session.handle(SessionAction.SetStandardModeChecked(newSibling, checked = true))
        assertThat(session.snapshot().nextAdvertisementModes).doesNotContain(mode)
        assertThat(session.snapshot().connectionOfferModes).containsExactly(mode, oldSibling)

        session.handle(SessionAction.SourceSelectedMode(mode))
        session.handle(SessionAction.EnteredPlay)
        assertThat(session.snapshot().connectionOfferModes).containsExactly(mode, oldSibling)
        assertThat(session.snapshot().selectedMode).isEqualTo(mode)
        assertThat(session.snapshot().currentResolutionText).isEqualTo("2160×1440@60")
    }

    @Test
    fun withPreferredMode_advertisementSetIsPreferredPlusChecked_deduped() {
        val session = freshSession()
        session.handle(SessionAction.CommitPreferredModeText("2176×1812@60"))
        var set = session.snapshot().nextAdvertisementModes
        assertThat(set).contains(VideoMode(2176, 1812, 60))
        assertThat(set).containsAtLeastElementsIn(StandardVideoModes.DEFAULT_CHECKED)

        // Preferred identical to a checked standard mode appears once.
        session.handle(SessionAction.CommitPreferredModeText("1920×1080@60"))
        set = session.snapshot().nextAdvertisementModes
        assertThat(set.count { it == VideoMode(1920, 1080, 60) }).isEqualTo(1)
        assertThat(set).contains(VideoMode(1920, 1200, 60))
    }

    @Test
    fun prePlayGroupDrop_doesNotChangeNextSet_andDoesNotAddExtraModes() {
        val session = freshSession()
        session.handle(SessionAction.CommitPreferredModeText("2176×1812@60"))
        session.report(PrivilegeReport(helperRunning = true))
        session.handle(SessionAction.AcknowledgeEffects)
        session.handle(SessionAction.SetAdvertising(true))
        val before = session.snapshot().nextAdvertisementModes
        assertThat(before).doesNotContain(VideoMode(1280, 720, 30))

        session.handle(SessionAction.PrePlayGroupDropped)
        assertThat(session.snapshot().nextAdvertisementModes).isEqualTo(before)

        session.handle(SessionAction.SetAdvertising(false))
        session.handle(SessionAction.SetAdvertising(true))
        assertThat(session.snapshot().nextAdvertisementModes).isEqualTo(before)
    }

    @Test
    fun useThisScreen_unavailableWhileFrozen_usesOverrideOrPhysical_keepsRefresh() {
        val session = freshSession()
        session.handle(SessionAction.CommitPreferredModeText("1280×720@30"))
        assertThat(session.snapshot().canUseThisScreen).isFalse()
        session.handle(
            SessionAction.UseThisScreen(
                WmSizeReading(physicalWidth = 1812, physicalHeight = 2176),
            ),
        )
        assertThat(session.snapshot().preferredMode).isEqualTo(VideoMode(1280, 720, 30))

        session.report(PrivilegeReport(helperRunning = true))
        session.handle(SessionAction.AcknowledgeEffects)
        assertThat(session.snapshot().canUseThisScreen).isTrue()

        session.report(MiraxDisplayReport(displayId = 0))
        session.handle(
            SessionAction.UseThisScreen(
                WmSizeReading(
                    physicalWidth = 904,
                    physicalHeight = 2316,
                    overrideWidth = 1812,
                    overrideHeight = 2176,
                ),
            ),
        )
        assertThat(session.snapshot().preferredMode).isEqualTo(VideoMode(1812, 2176, 30))
    }

    @Test
    fun useThisScreen_withoutOverride_keepsPhysicalAxes_noSwap() {
        val session = freshSession()
        session.report(PrivilegeReport(helperRunning = true))
        session.handle(SessionAction.AcknowledgeEffects)
        session.handle(SessionAction.CommitPreferredModeText("1280×720@60"))
        session.handle(
            SessionAction.UseThisScreen(
                WmSizeReading(physicalWidth = 904, physicalHeight = 2316),
            ),
        )
        assertThat(session.snapshot().preferredMode).isEqualTo(VideoMode(904, 2316, 60))
    }

    // --- Issue #11: preferred size follows the visible picture axes ---

    @Test
    fun useThisScreen_base1812x2176_rotation90_writes2176x1812_keepsRefresh() {
        val session = freshSession()
        session.report(PrivilegeReport(helperRunning = true))
        session.handle(SessionAction.AcknowledgeEffects)
        session.handle(SessionAction.CommitPreferredModeText("1280×720@30"))
        session.report(PictureRotationReport(degrees = 90))
        session.handle(
            SessionAction.UseThisScreen(
                WmSizeReading(physicalWidth = 1812, physicalHeight = 2176),
            ),
        )
        assertThat(session.snapshot().preferredMode).isEqualTo(VideoMode(2176, 1812, 30))
    }

    @Test
    fun useThisScreen_rotation270_swapsAxes_rotation0And180_doNot() {
        val at270 = freshSession()
        at270.report(PrivilegeReport(helperRunning = true))
        at270.handle(SessionAction.AcknowledgeEffects)
        at270.report(PictureRotationReport(degrees = 270))
        at270.handle(
            SessionAction.UseThisScreen(
                WmSizeReading(physicalWidth = 1812, physicalHeight = 2176),
            ),
        )
        assertThat(at270.snapshot().preferredMode).isEqualTo(VideoMode(2176, 1812, 60))

        val at0 = freshSession()
        at0.report(PrivilegeReport(helperRunning = true))
        at0.handle(SessionAction.AcknowledgeEffects)
        at0.report(PictureRotationReport(degrees = 0))
        at0.handle(
            SessionAction.UseThisScreen(
                WmSizeReading(physicalWidth = 1812, physicalHeight = 2176),
            ),
        )
        assertThat(at0.snapshot().preferredMode).isEqualTo(VideoMode(1812, 2176, 60))

        val at180 = freshSession()
        at180.report(PrivilegeReport(helperRunning = true))
        at180.handle(SessionAction.AcknowledgeEffects)
        at180.report(PictureRotationReport(degrees = 180))
        at180.handle(
            SessionAction.UseThisScreen(
                WmSizeReading(physicalWidth = 1812, physicalHeight = 2176),
            ),
        )
        assertThat(at180.snapshot().preferredMode).isEqualTo(VideoMode(1812, 2176, 60))
    }

    @Test
    fun provisioning_rotation90_writesSwappedAxes_refresh60_sameRuleAsButton() {
        val session = freshSession()
        session.report(PrivilegeReport(helperRunning = true))
        assertThat(session.snapshot().effects)
            .contains(SessionEffect.ReadPlainWmSizeForProvisioning)
        session.report(PictureRotationReport(degrees = 90))
        session.handle(
            SessionAction.ApplyProvisioningWmSize(
                WmSizeReading(physicalWidth = 1812, physicalHeight = 2176),
            ),
        )
        assertThat(session.snapshot().preferredMode).isEqualTo(VideoMode(2176, 1812, 60))
        assertThat(session.snapshot().effects)
            .doesNotContain(SessionEffect.ReadPlainWmSizeForProvisioning)
    }

    @Test
    fun preferredMode_saved_laterRotationReport_doesNotRewrite() {
        val session = freshSession()
        session.report(PrivilegeReport(helperRunning = true))
        session.handle(SessionAction.AcknowledgeEffects)
        session.report(PictureRotationReport(degrees = 0))
        session.handle(
            SessionAction.UseThisScreen(
                WmSizeReading(physicalWidth = 1812, physicalHeight = 2176),
            ),
        )
        assertThat(session.snapshot().preferredMode).isEqualTo(VideoMode(1812, 2176, 60))

        session.report(PictureRotationReport(degrees = 90))
        assertThat(session.snapshot().preferredMode).isEqualTo(VideoMode(1812, 2176, 60))

        // Another "use this screen" after rotation does rewrite.
        session.handle(
            SessionAction.UseThisScreen(
                WmSizeReading(physicalWidth = 1812, physicalHeight = 2176),
            ),
        )
        assertThat(session.snapshot().preferredMode).isEqualTo(VideoMode(2176, 1812, 60))
    }

    @Test
    fun provisioning_stillOnlyOnce_andOnlyWhilePreferredUntouched() {
        val afterProvision = freshSession()
        afterProvision.report(PrivilegeReport(helperRunning = true))
        afterProvision.report(PictureRotationReport(degrees = 90))
        afterProvision.handle(
            SessionAction.ApplyProvisioningWmSize(
                WmSizeReading(physicalWidth = 1812, physicalHeight = 2176),
            ),
        )
        assertThat(afterProvision.snapshot().preferredMode).isEqualTo(VideoMode(2176, 1812, 60))
        afterProvision.report(PrivilegeReport())
        afterProvision.report(PrivilegeReport(helperRunning = true))
        afterProvision.report(PictureRotationReport(degrees = 0))
        assertThat(afterProvision.snapshot().effects)
            .doesNotContain(SessionEffect.ReadPlainWmSizeForProvisioning)
        assertThat(afterProvision.snapshot().preferredMode).isEqualTo(VideoMode(2176, 1812, 60))

        val editedFirst = freshSession()
        editedFirst.handle(SessionAction.PreferredModeFieldEdited)
        editedFirst.report(PrivilegeReport(helperRunning = true))
        editedFirst.report(PictureRotationReport(degrees = 90))
        assertThat(editedFirst.snapshot().effects)
            .doesNotContain(SessionEffect.ReadPlainWmSizeForProvisioning)
        assertThat(editedFirst.snapshot().preferredMode).isNull()
    }

    @Test
    fun provisioning_waitsWithoutShell_readsOnceWhenOwnerAppears() {
        val session = freshSession()
        session.report(PrivilegeReport())
        assertThat(session.snapshot().canReadWmSize).isFalse()
        assertThat(session.snapshot().effects)
            .doesNotContain(SessionEffect.ReadPlainWmSizeForProvisioning)

        session.report(PrivilegeReport(helperRunning = true))
        assertThat(session.snapshot().effects)
            .contains(SessionEffect.ReadPlainWmSizeForProvisioning)

        session.handle(
            SessionAction.ApplyProvisioningWmSize(
                WmSizeReading(physicalWidth = 1812, physicalHeight = 2176),
            ),
        )
        assertThat(session.snapshot().preferredMode).isEqualTo(VideoMode(1812, 2176, 60))
        assertThat(session.snapshot().effects)
            .doesNotContain(SessionEffect.ReadPlainWmSizeForProvisioning)

        session.report(PrivilegeReport())
        session.report(PrivilegeReport(helperRunning = true))
        assertThat(session.snapshot().effects)
            .doesNotContain(SessionEffect.ReadPlainWmSizeForProvisioning)
        assertThat(session.snapshot().preferredMode).isEqualTo(VideoMode(1812, 2176, 60))
    }

    @Test
    fun provisioning_editOrUseThisScreen_consumesChance_standardToggleDoesNot() {
        val edited = freshSession()
        edited.handle(SessionAction.PreferredModeFieldEdited)
        edited.report(PrivilegeReport(helperRunning = true))
        assertThat(edited.snapshot().effects)
            .doesNotContain(SessionEffect.ReadPlainWmSizeForProvisioning)
        assertThat(edited.snapshot().preferredMode).isNull()

        val usedButton = freshSession()
        usedButton.report(PrivilegeReport(helperRunning = true))
        usedButton.handle(SessionAction.AcknowledgeEffects)
        usedButton.handle(
            SessionAction.UseThisScreen(
                WmSizeReading(physicalWidth = 1812, physicalHeight = 2176),
            ),
        )
        assertThat(usedButton.snapshot().preferredMode).isEqualTo(VideoMode(1812, 2176, 60))
        assertThat(usedButton.snapshot().effects)
            .doesNotContain(SessionEffect.ReadPlainWmSizeForProvisioning)
        usedButton.report(PrivilegeReport())
        usedButton.report(PrivilegeReport(helperRunning = true))
        assertThat(usedButton.snapshot().effects)
            .doesNotContain(SessionEffect.ReadPlainWmSizeForProvisioning)

        val toggled = freshSession()
        toggled.handle(
            SessionAction.SetStandardModeChecked(VideoMode(1280, 720, 30), checked = true),
        )
        toggled.report(PrivilegeReport(helperRunning = true))
        assertThat(toggled.snapshot().effects)
            .contains(SessionEffect.ReadPlainWmSizeForProvisioning)
    }

    @Test
    fun provisioning_leavingUntouchedEmptyField_doesNotConsumeChance() {
        val session = freshSession()
        session.handle(SessionAction.CommitPreferredModeText(""))
        session.handle(SessionAction.CommitPreferredModeText("   "))
        session.report(PrivilegeReport(helperRunning = true))
        assertThat(session.snapshot().effects)
            .contains(SessionEffect.ReadPlainWmSizeForProvisioning)

        session.handle(
            SessionAction.ApplyProvisioningWmSize(
                WmSizeReading(physicalWidth = 1812, physicalHeight = 2176),
            ),
        )
        assertThat(session.snapshot().preferredMode).isEqualTo(VideoMode(1812, 2176, 60))
    }

    @Test
    fun frozen_canEditPreferredTextAndStandardChecks() {
        val session = freshSession()
        session.report(PrivilegeReport())
        assertThat(session.snapshot().phase).isEqualTo(ScreenPhase.FROZEN)

        session.handle(SessionAction.CommitPreferredModeText("1280×720@60"))
        session.handle(
            SessionAction.SetStandardModeChecked(VideoMode(1920, 1080, 60), checked = false),
        )
        val snap = session.snapshot()
        assertThat(snap.phase).isEqualTo(ScreenPhase.FROZEN)
        assertThat(snap.preferredMode).isEqualTo(VideoMode(1280, 720, 60))
        assertThat(snap.nextAdvertisementModes).doesNotContain(VideoMode(1920, 1080, 60))
        assertThat(snap.nextAdvertisementModes).contains(VideoMode(1920, 1080, 30))
        assertThat(snap.nextAdvertisementModes).contains(VideoMode(1920, 1200, 60))
        assertThat(snap.nextAdvertisementModes).contains(VideoMode(1600, 1200, 60))
    }

    @Test
    fun setStandardModesChecked_togglesEveryRefreshForOneSize() {
        val session = freshSession()
        val modes = listOf(
            VideoMode(1920, 1080, 60),
            VideoMode(1920, 1080, 50),
            VideoMode(1920, 1080, 30),
            VideoMode(1920, 1080, 25),
            VideoMode(1920, 1080, 24),
        )
        session.handle(SessionAction.SetStandardModesChecked(modes, checked = true))
        assertThat(
            session.snapshot().standardModes
                .filter { it.mode.width == 1920 && it.mode.height == 1080 }
                .map { it.checked },
        ).containsExactly(true, true, true, true, true)

        session.handle(SessionAction.SetStandardModesChecked(modes, checked = false))
        assertThat(
            session.snapshot().standardModes
                .filter { it.mode.width == 1920 && it.mode.height == 1080 }
                .map { it.checked },
        ).containsExactly(false, false, false, false, false)
    }

    @Test
    fun standardCatalog_includesCeaVesaHhWithinLevelAndBitrate_oneRowPerMode() {
        val session = freshSession()
        val modes = session.snapshot().standardModes.map { it.mode }
        assertThat(modes).contains(VideoMode(1280, 720, 60))
        assertThat(modes).contains(VideoMode(1920, 1200, 60))
        assertThat(modes).contains(VideoMode(800, 480, 60))
        // WFD2 48-bit extended entries are selectable up to H.264 Level 5.1.
        assertThat(modes).contains(VideoMode(2560, 1440, 60))
        assertThat(modes).contains(VideoMode(2560, 1600, 60))
        assertThat(modes).contains(VideoMode(3840, 2160, 30))
        assertThat(modes).contains(VideoMode(4096, 2160, 25))
        assertThat(modes).doesNotContain(VideoMode(3840, 2160, 60))
        assertThat(modes).doesNotContain(VideoMode(4096, 2160, 30))
        assertThat(modes.toSet().size).isEqualTo(modes.size)
        val wfd2Only = setOf(
            VideoMode(2560, 1440, 30), VideoMode(2560, 1440, 60),
            VideoMode(2560, 1600, 30), VideoMode(2560, 1600, 60),
            VideoMode(3840, 2160, 24), VideoMode(3840, 2160, 25), VideoMode(3840, 2160, 30),
            VideoMode(4096, 2160, 24), VideoMode(4096, 2160, 25),
        )
        for (mode in modes) {
            assertThat(H264Level51.fits(mode)).isTrue()
            if (mode !in wfd2Only) {
                assertThat(StandardVideoModes.estimatedBitrateBps(mode))
                    .isAtMost(session.snapshot().maxVideoBitrateBps)
            }
        }
    }

    @Test
    fun bitrateCap_filtersClassicStandardList_doesNotRewritePreferredMode() {
        val session = MiraxSession(
            SessionSettings(
                preferredMode = VideoMode(1920, 1080, 60),
                maxVideoBitrateBps = 1_000L,
                provisioningConsumed = true,
                checkedStandardModes = emptySet(),
            ),
            TestConnectionHistory(),
        )
        // Floor clamp still hides classic modes vs preferred-mode offer; WFD2-only rows
        // keep the Microsoft-style opt-in policy.
        assertThat(session.snapshot().maxVideoBitrateBps)
            .isEqualTo(StandardVideoModes.BITRATE_FLOOR_BPS)
        assertThat(session.snapshot().preferredMode).isEqualTo(VideoMode(1920, 1080, 60))
        val rows = session.snapshot().standardModes.map { it.mode }
        assertThat(rows).doesNotContain(VideoMode(1920, 1080, 60))
        assertThat(rows).doesNotContain(VideoMode(1280, 720, 60))
        assertThat(rows).contains(VideoMode(2560, 1600, 60))
        assertThat(session.snapshot().nextAdvertisementModes)
            .containsExactly(VideoMode(1920, 1080, 60))
    }

    /** Batch edits to visible rates must not remove a filtered preference. */
    @Test
    fun bitrateFilter_reportsHiddenChecks_andRestoresThemAfterReloadAndBatchEdit() {
        val fast = VideoMode(1920, 1080, 60)
        val slow = VideoMode(1920, 1080, 30)
        val session = MiraxSession(SessionSettings(checkedStandardModes = setOf(fast, slow)), TestConnectionHistory())
        session.handle(SessionAction.SetMaxVideoBitrateBps(16_000_000L))
        val filtered = session.snapshot()
        assertThat(filtered.hiddenCheckedModeCount).isEqualTo(1)
        assertThat(filtered.standardModes.filter { it.checked }.map { it.mode }).containsExactly(slow)
        session.handle(SessionAction.SetStandardModesChecked(listOf(slow), checked = false))

        val restored = MiraxSession(session.exportSettings(), TestConnectionHistory())
        assertThat(restored.snapshot().hiddenCheckedModeCount).isEqualTo(1)
        restored.handle(SessionAction.SetMaxVideoBitrateBps(StandardVideoModes.BITRATE_CAP_BPS))
        val visible = restored.snapshot()
        assertThat(visible.hiddenCheckedModeCount).isEqualTo(0)
        assertThat(visible.standardModes.filter { it.checked }.map { it.mode }).containsExactly(fast)
    }

    @Test
    fun setMaxVideoBitrate_clampsAndExports() {
        val session = freshSession()
        session.handle(SessionAction.SetMaxVideoBitrateBps(12_000_000L))
        assertThat(session.snapshot().maxVideoBitrateBps).isEqualTo(12_000_000L)
        assertThat(session.exportSettings().maxVideoBitrateBps).isEqualTo(12_000_000L)

        session.handle(SessionAction.SetMaxVideoBitrateBps(99_000_000L))
        assertThat(session.snapshot().maxVideoBitrateBps)
            .isEqualTo(StandardVideoModes.BITRATE_CAP_BPS)

        assertThat(StandardVideoModes.maxBitrateBpsFromKbps(15000)).isEqualTo(15_000_000L)
        assertThat(StandardVideoModes.maxBitrateBpsFromKbps(0))
            .isEqualTo(StandardVideoModes.BITRATE_FLOOR_BPS)
        assertThat(StandardVideoModes.maxBitrateKbps(12_500_000L)).isEqualTo(12500)
    }

    @Test
    fun advertisingOff_withOwner_emitsNoWfdAdvertiseCommand() {
        val session = freshSession()
        session.report(PrivilegeReport(helperRunning = true))
        session.report(DeviceNameReport("Pixel Fold"))
        assertThat(session.snapshot().wfdAdvertise).isNull()
    }

    @Test
    fun advertisingOn_withoutOwner_emitsNoWfdAdvertiseCommand() {
        val session = MiraxSession(SessionSettings(advertisingEnabled = true), TestConnectionHistory())
        session.report(PrivilegeReport())
        session.report(DeviceNameReport("Pixel Fold"))
        assertThat(session.snapshot().phase).isEqualTo(ScreenPhase.FROZEN)
        assertThat(session.snapshot().wfdAdvertise).isNull()
    }

    @Test
    fun helperOwner_advertisingOn_emitsAdvertiseForHelperWithNameAndModes() {
        val session = sessionWithBroadcast()
        session.report(DeviceNameReport("Living Room Fold"))
        val snap = session.snapshot()
        val command = snap.wfdAdvertise
        assertThat(command).isNotNull()
        assertThat(command!!.owner).isEqualTo(WfdOwner.HELPER)
        assertThat(command.broadcastName).isEqualTo("Living Room Fold")
        assertThat(command.modes).isEqualTo(snap.nextAdvertisementModes)
        assertThat(command.modes)
            .containsExactlyElementsIn(StandardVideoModes.DEFAULT_CHECKED)
    }

    @Test
    fun renameWhileAdvertising_updatesWfdAdvertiseBroadcastName() {
        val session = sessionWithBroadcast()
        session.report(DeviceNameReport("Old-Name"))
        val before = session.snapshot().wfdAdvertise
        assertThat(before).isNotNull()
        assertThat(before!!.broadcastName).isEqualTo("Old-Name")

        session.handle(SessionAction.SetDisplayNameOverride("New-Name"))
        val after = session.snapshot().wfdAdvertise
        assertThat(after).isNotNull()
        assertThat(after!!.broadcastName).isEqualTo("New-Name")
        assertThat(after.owner).isEqualTo(before.owner)
        assertThat(after.modes).isEqualTo(before.modes)
        assertThat(after).isNotEqualTo(before)
    }

    @Test
    fun shizukuOwner_advertisingOn_emitsAdvertiseForShizukuWithOverrideName() {
        val session = MiraxSession(
            SessionSettings(
                advertisingEnabled = true,
                displayNameOverride = "Mirax Desk",
            ),
            TestConnectionHistory(),
        )
        session.report(
            PrivilegeReport(shizukuServiceRunning = true, shizukuAuthorized = true),
        )
        session.report(DeviceNameReport("Phone Model Name"))
        val command = session.snapshot().wfdAdvertise
        assertThat(command).isNotNull()
        assertThat(command!!.owner).isEqualTo(WfdOwner.SHIZUKU)
        assertThat(command.broadcastName).isEqualTo("Mirax Desk")
        assertThat(command.broadcastName).doesNotContain("Z Fold")
        assertThat(command.broadcastName).doesNotContain("ZFold")
        assertThat(command.modes).isEqualTo(session.snapshot().nextAdvertisementModes)
    }

    @Test
    fun shizukuAlone_advertisesAsShizuku_afterHelperGone() {
        val session = sessionWithBroadcast()
        assertThat(session.snapshot().wfdAdvertise!!.owner).isEqualTo(WfdOwner.HELPER)

        session.report(
            PrivilegeReport(
                shizukuServiceRunning = true,
                shizukuAuthorized = true,
                helperRunning = false,
            ),
        )
        val snap = session.snapshot()
        assertThat(snap.wfdAdvertise).isNotNull()
        assertThat(snap.wfdAdvertise!!.owner).isEqualTo(WfdOwner.SHIZUKU)
    }

    @Test
    fun turnAdvertisingOff_clearsWfdAdvertiseCommand() {
        val session = sessionWithBroadcast()
        assertThat(session.snapshot().wfdAdvertise).isNotNull()

        session.handle(SessionAction.SetAdvertising(false))
        assertThat(session.snapshot().wfdAdvertise).isNull()
        assertThat(session.snapshot().phase).isEqualTo(ScreenPhase.READY)
    }

    @Test
    fun ownerLostWhileAdvertising_clearsWfdAdvertiseCommand() {
        val session = sessionWithBroadcast()
        assertThat(session.snapshot().wfdAdvertise).isNotNull()

        session.report(PrivilegeReport())
        assertThat(session.snapshot().advertisingEnabled).isTrue()
        assertThat(session.snapshot().wfdAdvertise).isNull()
    }

    @Test
    fun preferredModesPassThroughAdvertiseCommand_unchangedPolicy() {
        val session = sessionWithBroadcast()
        session.handle(SessionAction.CommitPreferredModeText("2176×1812@60"))
        val snap = session.snapshot()
        assertThat(snap.wfdAdvertise!!.modes).isEqualTo(snap.nextAdvertisementModes)
        assertThat(snap.wfdAdvertise!!.modes).contains(VideoMode(2176, 1812, 60))
    }

    @Test
    fun connectionEvents_beforePlay_connectingPhase_tileStaysAdvertising() {
        val session = sessionWithBroadcast()
        session.handle(SessionAction.BecameDiscoverable)
        assertThat(session.snapshot().phase).isEqualTo(ScreenPhase.ADVERTISING)
        assertThat(session.snapshot().tileState).isEqualTo(TileState.ADVERTISING)

        session.handle(SessionAction.PrePlayProgress)
        assertThat(session.snapshot().phase).isEqualTo(ScreenPhase.CONNECTING)
        assertThat(session.snapshot().tileState).isEqualTo(TileState.ADVERTISING)
        assertThat(session.snapshot().widgetStatus).isEqualTo(WidgetStatus.ADVERTISING)
        assertThat(session.snapshot().selectedMode).isNull()
    }

    @Test
    fun sourceSelectedMode_alwaysAcceptsNegotiatedMode_andLatchesOffer() {
        val session = sessionWithBroadcast()
        session.handle(SessionAction.CommitPreferredModeText("2176×1812@60"))
        val advertised = session.snapshot().nextAdvertisementModes
        assertThat(advertised).contains(VideoMode(2176, 1812, 60))
        assertThat(advertised).doesNotContain(VideoMode(2560, 1440, 60))

        session.handle(SessionAction.BecameDiscoverable)
        // Windows may pick a mode outside the saved checklist (interactive remap);
        // still accept so UIBC/picture axes stay valid.
        session.handle(SessionAction.SourceSelectedMode(VideoMode(2560, 1440, 60)))
        assertThat(session.snapshot().selectedMode).isEqualTo(VideoMode(2560, 1440, 60))
        assertThat(session.snapshot().connectionOfferModes).contains(VideoMode(2560, 1440, 60))

        session.handle(SessionAction.SourceSelectedMode(VideoMode(2176, 1812, 60)))
        assertThat(session.snapshot().selectedMode).isEqualTo(VideoMode(2176, 1812, 60))
    }

    @Test
    fun enteredPlay_showsConnected_onCardTileAndWidget() {
        val session = sessionWithBroadcast()
        session.handle(SessionAction.BecameDiscoverable)
        session.handle(SessionAction.PrePlayProgress)
        session.handle(SessionAction.SourceSelectedMode(VideoMode(1920, 1080, 60)))
        session.handle(SessionAction.EnteredPlay)

        val snap = session.snapshot()
        assertThat(snap.phase).isEqualTo(ScreenPhase.CONNECTED)
        assertThat(snap.tileState).isEqualTo(TileState.CONNECTED)
        assertThat(snap.widgetStatus).isEqualTo(WidgetStatus.CONNECTED)
        assertThat(snap.selectedMode).isEqualTo(VideoMode(1920, 1080, 60))
        assertThat(snap.currentResolutionText).isEqualTo("1920×1080@60")
        assertThat(snap.showPicture).isTrue()
    }

    @Test
    fun connectionEnded_keepsBroadcastOn_returnsToAdvertising() {
        val session = sessionWithBroadcast()
        session.handle(SessionAction.SourceSelectedMode(VideoMode(1280, 720, 60)))
        session.handle(SessionAction.EnteredPlay)
        assertThat(session.snapshot().phase).isEqualTo(ScreenPhase.CONNECTED)

        session.handle(SessionAction.ConnectionEnded)
        val snap = session.snapshot()
        assertThat(snap.advertisingEnabled).isTrue()
        assertThat(snap.phase).isEqualTo(ScreenPhase.ADVERTISING)
        assertThat(snap.selectedMode).isNull()
        assertThat(snap.showPicture).isFalse()
        assertThat(snap.wfdAdvertise).isNotNull()
    }

    @Test
    fun prePlayGroupDrop_clearsSelectedMode_doesNotChangeNextSet() {
        val session = sessionWithBroadcast()
        session.handle(SessionAction.CommitPreferredModeText("2176×1812@60"))
        val before = session.snapshot().nextAdvertisementModes
        session.handle(SessionAction.BecameDiscoverable)
        session.handle(SessionAction.SourceSelectedMode(VideoMode(2176, 1812, 60)))
        assertThat(session.snapshot().selectedMode).isEqualTo(VideoMode(2176, 1812, 60))

        session.handle(SessionAction.PrePlayGroupDropped)
        assertThat(session.snapshot().nextAdvertisementModes).isEqualTo(before)
        assertThat(session.snapshot().selectedMode).isNull()
        assertThat(session.snapshot().phase).isEqualTo(ScreenPhase.ADVERTISING)
        assertThat(session.snapshot().showPicture).isFalse()
    }

    @Test
    fun heightNotMultipleOfSixteen_remainsLegalInAdvertisementSet() {
        val session = sessionWithBroadcast()
        session.handle(SessionAction.CommitPreferredModeText("2176×1812@60"))
        val modes = session.snapshot().nextAdvertisementModes
        assertThat(modes).contains(VideoMode(2176, 1812, 60))
        session.handle(SessionAction.SourceSelectedMode(VideoMode(2176, 1812, 60)))
        assertThat(session.snapshot().selectedMode).isEqualTo(VideoMode(2176, 1812, 60))
    }

    @Test
    fun connected_systemBackOnlyClosesPanel_neverRequestsDisconnect() {
        val session = connectedSession()
        repeat(3) { session.handle(SessionAction.SystemBack) }
        assertThat(session.snapshot().controlPanelExpanded).isFalse()
        assertThat(session.snapshot().effects).doesNotContain(SessionEffect.ConfirmEndConnection)

        session.handle(SessionAction.ToggleControlPanel)
        assertThat(session.snapshot().controlPanelExpanded).isTrue()
        session.handle(SessionAction.SystemBack)
        assertThat(session.snapshot().controlPanelExpanded).isFalse()
        repeat(3) { session.handle(SessionAction.SystemBack) }
        assertThat(session.snapshot().controlPanelExpanded).isFalse()
        assertThat(session.snapshot().phase).isEqualTo(ScreenPhase.CONNECTED)
        assertThat(session.snapshot().effects).doesNotContain(SessionEffect.ConfirmEndConnection)
        assertThat(session.snapshot().effects).doesNotContain(SessionEffect.DropActiveConnection)

        session.handle(SessionAction.RequestEndConnection)
        assertThat(session.snapshot().effects).contains(SessionEffect.ConfirmEndConnection)
    }

    @Test
    fun connectionEnded_resetsControlPanel_andBackCannotOpenItOnNextConnection() {
        val session = connectedSession()
        session.handle(SessionAction.ToggleControlPanel)
        assertThat(session.snapshot().controlPanelExpanded).isTrue()
        session.handle(SessionAction.ConnectionEnded)
        assertThat(session.snapshot().controlPanelExpanded).isFalse()

        session.handle(SessionAction.SourceSelectedMode(VideoMode(1920, 1080, 60)))
        session.handle(SessionAction.EnteredPlay)
        session.handle(SessionAction.SystemBack)
        assertThat(session.snapshot().phase).isEqualTo(ScreenPhase.CONNECTED)
        assertThat(session.snapshot().controlPanelExpanded).isFalse()
        assertThat(session.snapshot().effects).doesNotContain(SessionEffect.ConfirmEndConnection)
    }

    @Test
    fun requestEndConnection_fromHandle_showsConfirm_thenEndKeepsBroadcast() {
        val session = connectedSession()
        session.handle(SessionAction.RequestEndConnection)
        assertThat(session.snapshot().phase).isEqualTo(ScreenPhase.CONNECTED)
        assertThat(session.snapshot().effects).contains(SessionEffect.ConfirmEndConnection)

        session.handle(SessionAction.AcknowledgeEffects)
        session.handle(SessionAction.EndConnection)

        val snap = session.snapshot()
        assertThat(snap.phase).isEqualTo(ScreenPhase.ADVERTISING)
        assertThat(snap.advertisingEnabled).isTrue()
        assertThat(snap.showPicture).isFalse()
        assertThat(snap.effects).contains(SessionEffect.DropActiveConnection)
    }

@Test
    fun floatingBall_defaultsOn_andPersistsInExport() {
        val session = freshSession()
        assertThat(session.snapshot().floatingBallEnabled).isTrue()
        assertThat(session.exportSettings().floatingBallEnabled).isTrue()

        session.handle(SessionAction.SetFloatingBallEnabled(false))
        assertThat(session.snapshot().floatingBallEnabled).isFalse()
        assertThat(session.exportSettings().floatingBallEnabled).isFalse()

        session.handle(SessionAction.SetFloatingBallEnabled(true))
        assertThat(session.exportSettings().floatingBallEnabled).isTrue()
    }

    @Test
    fun controlPanelEntry_defaultsChangesExportsAndReloads_independentlyOfFloatingBall() {
        val session = freshSession()
        assertThat(session.snapshot().controlPanelEntry).isEqualTo(ControlPanelEntry.FLOATING_BUTTON)
        assertThat(session.exportSettings().controlPanelEntry).isEqualTo(ControlPanelEntry.FLOATING_BUTTON)

        session.handle(SessionAction.SetFloatingBallEnabled(false))
        session.handle(SessionAction.SetControlPanelEntry(ControlPanelEntry.VOLUME_KEYS))
        assertThat(session.snapshot().controlPanelEntry).isEqualTo(ControlPanelEntry.VOLUME_KEYS)
        assertThat(session.snapshot().floatingBallEnabled).isFalse()
        val exported = session.exportSettings()
        assertThat(exported.controlPanelEntry).isEqualTo(ControlPanelEntry.VOLUME_KEYS)
        assertThat(exported.floatingBallEnabled).isFalse()

        val reloaded = MiraxSession(exported, TestConnectionHistory())
        assertThat(reloaded.snapshot().controlPanelEntry).isEqualTo(ControlPanelEntry.VOLUME_KEYS)
        assertThat(reloaded.snapshot().floatingBallEnabled).isFalse()
        reloaded.handle(SessionAction.SetFloatingBallEnabled(true))
        assertThat(reloaded.snapshot().controlPanelEntry).isEqualTo(ControlPanelEntry.VOLUME_KEYS)
        reloaded.handle(SessionAction.SetControlPanelEntry(ControlPanelEntry.FLOATING_BUTTON))
        assertThat(reloaded.snapshot().floatingBallEnabled).isTrue()
        assertThat(reloaded.exportSettings().controlPanelEntry).isEqualTo(ControlPanelEntry.FLOATING_BUTTON)
    }

    @Test
    fun overlayReminder_shownOnlyWhenPermissionMissing() {
        val session = freshSession()
        session.report(OverlayPermissionReport(granted = false))
        assertThat(session.snapshot().showOverlayPermissionReminder).isTrue()

        session.report(OverlayPermissionReport(granted = true))
        session.handle(SessionAction.SetFloatingBallEnabled(false))
        assertThat(session.snapshot().showOverlayPermissionReminder).isFalse()
    }

    @Test
    fun openApp_doesNotLeaveTheDashboardForOverlayPermission() {
        val session = freshSession()
        session.report(OverlayPermissionReport(granted = false))
        assertThat(session.snapshot().phase).isEqualTo(ScreenPhase.FROZEN)

        session.handle(SessionAction.OpenApp)
        assertThat(session.snapshot().effects).doesNotContain(SessionEffect.RequestOverlayPermission)
    }

    @Test
    fun requestOverlayPermission_promptsWhenAllowed_elseOpensSettings() {
        val session = freshSession()
        session.report(OverlayPermissionReport(granted = false, canPrompt = true))
        session.handle(SessionAction.RequestOverlayPermission)
        assertThat(session.snapshot().effects).contains(SessionEffect.RequestOverlayPermission)

        session.handle(SessionAction.AcknowledgeEffects)
        session.report(OverlayPermissionReport(granted = false, canPrompt = false))
        session.handle(SessionAction.RequestOverlayPermission)
        assertThat(session.snapshot().effects).contains(SessionEffect.OpenOverlaySettings)
        assertThat(session.snapshot().effects).doesNotContain(SessionEffect.RequestOverlayPermission)
    }

    @Test
    fun connected_leftToHome_withOverlayAndBallOn_showsFloatingBall_keepsConnection() {
        val session = connectedSession()
        session.report(OverlayPermissionReport(granted = true))
        assertThat(session.snapshot().floatingBallEnabled).isTrue()

        session.handle(SessionAction.LeftProjectionToHome)

        val snap = session.snapshot()
        assertThat(snap.phase).isEqualTo(ScreenPhase.CONNECTED)
        assertThat(snap.advertisingEnabled).isTrue()
        assertThat(snap.showFloatingBall).isTrue()
        assertThat(snap.effects).doesNotContain(SessionEffect.DropActiveConnection)
    }

    @Test
    fun connected_leftToHome_withoutOverlay_endsImmediately_noToast_keepsBroadcast() {
        val session = connectedSession()
        session.report(OverlayPermissionReport(granted = false))

        session.handle(SessionAction.LeftProjectionToHome)

        val snap = session.snapshot()
        assertThat(snap.phase).isEqualTo(ScreenPhase.ADVERTISING)
        assertThat(snap.advertisingEnabled).isTrue()
        assertThat(snap.showFloatingBall).isFalse()
        assertThat(snap.effects).contains(SessionEffect.DropActiveConnection)
    }

    @Test
    fun connected_leftToHome_withBallOff_endsImmediately_noToast_keepsBroadcast() {
        val session = MiraxSession(
            SessionSettings(advertisingEnabled = true, floatingBallEnabled = false),
            TestConnectionHistory(),
        )
        session.report(PrivilegeReport(helperRunning = true))
        session.handle(SessionAction.BeaconListening)
        session.report(OverlayPermissionReport(granted = true))
        session.handle(SessionAction.SourceSelectedMode(VideoMode(1920, 1080, 60)))
        session.handle(SessionAction.EnteredPlay)

        session.handle(SessionAction.LeftProjectionToHome)

        val snap = session.snapshot()
        assertThat(snap.phase).isEqualTo(ScreenPhase.ADVERTISING)
        assertThat(snap.advertisingEnabled).isTrue()
        assertThat(snap.showFloatingBall).isFalse()
        assertThat(snap.effects).contains(SessionEffect.DropActiveConnection)
    }

    /** Recover a connected picture when its initial launch was consumed without presentation. */
    @Test
    fun connected_openedDashboard_beforePicturePresented_retriesConsumedLaunch() {
        val session = connectedSession()
        session.handle(SessionAction.AcknowledgeEffects)

        session.handle(SessionAction.OpenedMiraxDashboard)

        assertThat(session.snapshot().effects).contains(SessionEffect.BringProjectionToFront)
        assertThat(session.snapshot().phase).isEqualTo(ScreenPhase.CONNECTED)
    }

    /** Never launch a picture after its connection has ended. */
    @Test
    fun disconnected_openedDashboard_doesNotLaunchPicture() {
        val session = connectedSession()
        session.handle(SessionAction.AcknowledgeEffects)
        session.handle(SessionAction.ConnectionEnded)

        session.handle(SessionAction.OpenedMiraxDashboard)

        assertThat(session.snapshot().effects).doesNotContain(SessionEffect.BringProjectionToFront)
    }

    /** Keep repeated PLAY events from relaunching or ending an already-playing connection. */
    @Test
    fun connected_duplicatePlay_doesNotRelaunchPicture() {
        val session = connectedSession()
        session.handle(SessionAction.AcknowledgeEffects)

        session.handle(SessionAction.EnteredPlay)

        assertThat(session.snapshot().effects).doesNotContain(SessionEffect.BringProjectionToFront)
        assertThat(session.snapshot().phase).isEqualTo(ScreenPhase.CONNECTED)
    }

    /** Leave the dashboard visible after the connected picture has already been presented. */
    @Test
    fun connected_openedDashboard_afterPicturePresented_doesNotStealSettings() {
        val session = connectedSession()
        session.handle(SessionAction.ProjectionPresented)
        session.handle(SessionAction.AcknowledgeEffects)

        session.handle(SessionAction.OpenedMiraxDashboard)

        assertThat(session.snapshot().effects).doesNotContain(SessionEffect.BringProjectionToFront)
        assertThat(session.snapshot().phase).isEqualTo(ScreenPhase.CONNECTED)
    }

    /** Hide the home-screen ball on presentation without requesting another launch. */
    @Test
    fun connected_projectionPresented_hidesBall_withoutLaunchingAgain() {
        val session = connectedSession()
        session.report(OverlayPermissionReport(granted = true))
        session.handle(SessionAction.LeftProjectionToHome)
        assertThat(session.snapshot().showFloatingBall).isTrue()
        session.handle(SessionAction.AcknowledgeEffects)

        session.handle(SessionAction.ProjectionPresented)

        assertThat(session.snapshot().showFloatingBall).isFalse()
        assertThat(session.snapshot().effects).doesNotContain(SessionEffect.BringProjectionToFront)
        assertThat(session.snapshot().phase).isEqualTo(ScreenPhase.CONNECTED)
    }

    /** Retry a new connection even when the preceding picture was already presented. */
    @Test
    fun nextConnection_openedDashboard_retriesEvenWhenPreviousPictureWasPresented() {
        val session = connectedSession()
        session.handle(SessionAction.ProjectionPresented)
        session.handle(SessionAction.ConnectionEnded)
        session.handle(SessionAction.SourceSelectedMode(VideoMode(1920, 1080, 60)))
        session.handle(SessionAction.EnteredPlay)
        session.handle(SessionAction.AcknowledgeEffects)

        session.handle(SessionAction.OpenedMiraxDashboard)

        assertThat(session.snapshot().phase).isEqualTo(ScreenPhase.CONNECTED)
        assertThat(session.snapshot().effects).contains(SessionEffect.BringProjectionToFront)
    }

    @Test
    fun connected_openedDashboard_keepsConnection_doesNotShowBall() {
        val session = connectedSession()
        session.report(OverlayPermissionReport(granted = true))
        session.handle(SessionAction.LeftProjectionToHome)
        assertThat(session.snapshot().showFloatingBall).isTrue()

        session.handle(SessionAction.OpenedMiraxDashboard)

        val snap = session.snapshot()
        assertThat(snap.phase).isEqualTo(ScreenPhase.CONNECTED)
        assertThat(snap.showFloatingBall).isFalse()
        assertThat(snap.effects).doesNotContain(SessionEffect.DropActiveConnection)
    }

    /** Recover an explicit return through the owner even after the picture was previously presented. */
    @Test
    fun floatingBallTap_afterPresentation_recoversThroughOwnerDashboard() {
        val session = connectedSession()
        session.report(OverlayPermissionReport(granted = true))
        session.handle(SessionAction.ProjectionPresented)
        session.handle(SessionAction.AcknowledgeEffects)
        session.handle(SessionAction.LeftProjectionToHome)
        assertThat(session.snapshot().showFloatingBall).isTrue()

        session.handle(SessionAction.FloatingBallTapped)
        assertThat(session.snapshot().effects).contains(SessionEffect.BringProjectionToFront)
        session.handle(SessionAction.AcknowledgeEffects)
        session.handle(SessionAction.OpenedMiraxDashboard)

        assertThat(session.snapshot().effects).contains(SessionEffect.BringProjectionToFront)
        assertThat(session.snapshot().phase).isEqualTo(ScreenPhase.CONNECTED)
        assertThat(session.snapshot().showFloatingBall).isFalse()

        session.handle(SessionAction.AcknowledgeEffects)
        session.handle(SessionAction.ProjectionPresented)
        session.handle(SessionAction.OpenedMiraxDashboard)
        assertThat(session.snapshot().effects).doesNotContain(SessionEffect.BringProjectionToFront)
    }

    @Test
    fun floatingBallTap_returnsToProjection_hidesBall() {
        val session = connectedSession()
        session.report(OverlayPermissionReport(granted = true))
        session.handle(SessionAction.LeftProjectionToHome)
        assertThat(session.snapshot().showFloatingBall).isTrue()

        session.handle(SessionAction.SystemBack)
        session.handle(SessionAction.FloatingBallTapped)

        val snap = session.snapshot()
        assertThat(snap.phase).isEqualTo(ScreenPhase.CONNECTED)
        assertThat(snap.showFloatingBall).isFalse()
        assertThat(snap.effects).contains(SessionEffect.BringProjectionToFront)
        assertThat(snap.effects).doesNotContain(SessionEffect.ConfirmEndConnection)
    }

    @Test
    fun floatingBall_endConnection_hidesBall_keepsBroadcast_evenIfHandleOff() {
        val session = MiraxSession(
            SessionSettings(
                advertisingEnabled = true,
            ),
            TestConnectionHistory(),
        )
        session.report(PrivilegeReport(helperRunning = true))
        session.handle(SessionAction.BeaconListening)
        session.report(OverlayPermissionReport(granted = true))
        session.handle(SessionAction.SourceSelectedMode(VideoMode(1280, 720, 60)))
        session.handle(SessionAction.EnteredPlay)
        session.handle(SessionAction.LeftProjectionToHome)
        assertThat(session.snapshot().showFloatingBall).isTrue()

        session.handle(SessionAction.RequestEndConnection)
        session.handle(SessionAction.AcknowledgeEffects)
        session.handle(SessionAction.EndConnection)

        val snap = session.snapshot()
        assertThat(snap.phase).isEqualTo(ScreenPhase.ADVERTISING)
        assertThat(snap.advertisingEnabled).isTrue()
        assertThat(snap.showFloatingBall).isFalse()
        assertThat(snap.effects).contains(SessionEffect.DropActiveConnection)
    }

    @Test
    fun connectionEnded_hidesFloatingBall() {
        val session = connectedSession()
        session.report(OverlayPermissionReport(granted = true))
        session.handle(SessionAction.LeftProjectionToHome)
        assertThat(session.snapshot().showFloatingBall).isTrue()

        session.handle(SessionAction.ConnectionEnded)
        assertThat(session.snapshot().showFloatingBall).isFalse()
    }

    // --- Issue #12: picture scale on the session ---

    @Test
    fun pictureScale_freshInstall_isProportional_andPersistsInExport() {
        val session = freshSession()
        assertThat(session.snapshot().pictureScale).isEqualTo(PictureScale.PROPORTIONAL)
        assertThat(session.exportSettings().pictureScale).isEqualTo(PictureScale.PROPORTIONAL)
    }

    @Test
    fun pictureScale_allFourModes_selectable_andExported() {
        val session = freshSession()
        for (scale in PictureScale.entries) {
            session.handle(SessionAction.SetPictureScale(scale))
            assertThat(session.snapshot().pictureScale).isEqualTo(scale)
            assertThat(session.exportSettings().pictureScale).isEqualTo(scale)
        }
    }

    @Test
    fun pictureScale_change_doesNotAlterNextAdvertisementSet() {
        val session = MiraxSession(
            SessionSettings(preferredMode = VideoMode(1812, 2176, 60)),
            TestConnectionHistory(),
        )
        session.report(PrivilegeReport(helperRunning = true))
        val before = session.snapshot().nextAdvertisementModes
        assertThat(before).isNotEmpty()

        session.handle(SessionAction.SetPictureScale(PictureScale.CENTER_CROP))
        assertThat(session.snapshot().nextAdvertisementModes).isEqualTo(before)

        session.handle(SessionAction.SetPictureScale(PictureScale.MATCH_EDGES))
        assertThat(session.snapshot().nextAdvertisementModes).isEqualTo(before)

        session.handle(SessionAction.SetPictureScale(PictureScale.ACTUAL))
        assertThat(session.snapshot().nextAdvertisementModes).isEqualTo(before)

        session.handle(SessionAction.SetPictureScale(PictureScale.PROPORTIONAL))
        assertThat(session.snapshot().nextAdvertisementModes).isEqualTo(before)
    }

    @Test
    fun pictureScale_changeWhileConnected_isVisibleOnNextSnapshot() {
        val session = connectedSession()
        assertThat(session.snapshot().pictureScale).isEqualTo(PictureScale.PROPORTIONAL)

        session.handle(SessionAction.SetPictureScale(PictureScale.CENTER_CROP))
        assertThat(session.snapshot().phase).isEqualTo(ScreenPhase.CONNECTED)
        assertThat(session.snapshot().pictureScale).isEqualTo(PictureScale.CENTER_CROP)
    }

    @Test
    fun connecting_handshakeLogShowsOpenRun_andClearsAfterPlay() {
        val session = sessionWithBroadcast()
        session.handle(SessionAction.PrePlayProgress)
        session.handle(SessionAction.BeginConnectionRun("192.168.49.1"))
        session.handle(SessionAction.AppendConnectionLog("I/MiraxSink: M1 OPTIONS from source"))
        session.handle(SessionAction.AppendConnectionLog("I/MiraxSink: M3 GET_PARAMETER"))

        val connecting = session.snapshot()
        assertThat(connecting.phase).isEqualTo(ScreenPhase.CONNECTING)
        assertThat(connecting.handshakeLog).isEqualTo(
            "I/MiraxSink: M1 OPTIONS from source\nI/MiraxSink: M3 GET_PARAMETER",
        )

        session.handle(SessionAction.EnteredPlay)
        assertThat(session.snapshot().phase).isEqualTo(ScreenPhase.CONNECTED)
        assertThat(session.snapshot().handshakeLog).isEmpty()
    }

    @Test
    fun connecting_hidesHandshakeLogWhenDebugMessagesAreOff() {
        val session = MiraxSession(
            SessionSettings(advertisingEnabled = true, showDebugMessages = false),
            TestConnectionHistory(),
        )
        session.report(PrivilegeReport(helperRunning = true))
        session.handle(SessionAction.PrePlayProgress)
        session.handle(SessionAction.BeginConnectionRun("192.168.49.1"))
        session.handle(SessionAction.AppendConnectionLog("I/MiraxSink: M1 OPTIONS from source"))
        session.handle(SessionAction.AppendConnectionLog("I/MiraxSink: RTSP << OPTIONS * RTSP/1.0"))

        val connecting = session.snapshot()
        assertThat(connecting.phase).isEqualTo(ScreenPhase.CONNECTING)
        assertThat(connecting.showDebugMessages).isFalse()
        assertThat(connecting.handshakeLog).isEmpty()

        session.handle(
            SessionAction.FinishConnectionRun(
                succeeded = false,
                metadata = emptyList(),
            ),
        )
        assertThat(session.snapshot().connectionRuns.single().log).isEqualTo(
            "I/MiraxSink: M1 OPTIONS from source\nI/MiraxSink: RTSP << OPTIONS * RTSP/1.0",
        )
    }

    @Test
    fun prePlayDrop_returnsToAdvertising_andDoesNotKeepHandshakeLog() {
        val session = sessionWithBroadcast()
        val before = session.snapshot().nextAdvertisementModes
        session.handle(SessionAction.PrePlayProgress)
        session.handle(SessionAction.BeginConnectionRun("192.168.49.1"))
        session.handle(SessionAction.AppendConnectionLog("I/MiraxSink: P2P group up"))
        session.handle(SessionAction.PrePlayGroupDropped)

        val snap = session.snapshot()
        assertThat(snap.phase).isEqualTo(ScreenPhase.ADVERTISING)
        assertThat(snap.handshakeLog).isEmpty()
        assertThat(snap.nextAdvertisementModes).isEqualTo(before)
    }

    @Test
    fun autoWmSizeOnConnect_prefersCurrentVisibleSize_withoutSavingIt() {
        val session = sessionWithBroadcast()
        session.report(PictureRotationReport(90))
        session.handle(
            SessionAction.FreezeConnectionOffer(
                WmSizeReading(physicalWidth = 1280, physicalHeight = 720),
            ),
        )

        val snap = session.snapshot()
        assertThat(snap.phase).isEqualTo(ScreenPhase.CONNECTING)
        // Touch on → wm inject prefers 30 Hz (keeps panel axes).
        assertThat(snap.connectionPreferredMode).isEqualTo(VideoMode(720, 1280, 30))
        assertThat(snap.connectionOfferModes).contains(VideoMode(720, 1280, 30))
        assertThat(snap.preferredMode).isNull()
        assertThat(snap.customModes).isEmpty()
        assertThat(snap.nextAdvertisementModes).doesNotContain(VideoMode(720, 1280, 30))
    }

    @Test
    fun provisioningDoesNotOverrideInteractiveWmPreferenceUntilExplicitCommit() {
        val session = sessionWithBroadcast()
        val reading = WmSizeReading(720, 1280)
        val provisioned = VideoMode(720, 1280, 60)
        val interactive = VideoMode(720, 1280, 30)
        session.handle(SessionAction.ApplyProvisioningWmSize(reading))
        assertThat(session.snapshot().preferredMode).isEqualTo(provisioned)

        session.handle(SessionAction.FreezeConnectionOffer(reading))
        assertThat(session.snapshot().connectionPreferredMode).isEqualTo(interactive)
        assertThat(session.snapshot().connectionOfferModes).containsAtLeast(provisioned, interactive)

        session.handle(SessionAction.ConnectionEnded)
        session.handle(SessionAction.CommitPreferredModeText("720×1280@60"))
        session.handle(SessionAction.FreezeConnectionOffer(reading))
        assertThat(session.snapshot().connectionPreferredMode).isEqualTo(provisioned)
        assertThat(session.snapshot().connectionOfferModes).containsAtLeast(provisioned, interactive)
    }

    @Test
    fun autoWmSizeOff_keepsSavedCustomModeAsPreferred() {
        val fold = VideoMode(2176, 1812, 60)
        val session = MiraxSession(
            SessionSettings(
                advertisingEnabled = true,
                autoAddWmSizeOnConnect = false,
                customModes = listOf(fold),
            ),
            TestConnectionHistory(),
        )
        session.report(PrivilegeReport(helperRunning = true))
        session.handle(
            SessionAction.FreezeConnectionOffer(
                WmSizeReading(physicalWidth = 1280, physicalHeight = 720),
            ),
        )

        val snap = session.snapshot()
        assertThat(snap.connectionPreferredMode).isEqualTo(fold)
        assertThat(snap.connectionOfferModes).doesNotContain(VideoMode(720, 1280, 60))
        assertThat(snap.connectionOfferModes).contains(fold)
        assertThat(snap.customModes).containsExactly(fold).inOrder()
    }

    /** Verifies every allowed integer Hz survives adding, exporting, and restoring settings. */
    @Test
    fun customRefresh_everyIntegerFrom24Through240_survivesSettingsRestore() {
        val session = freshSession()
        val modes = (24..240).map { VideoMode(1280, 720, it) }
        for (mode in modes) {
            session.handle(SessionAction.AddCustomMode(mode.width, mode.height, mode.refreshHz))
        }
        assertThat(session.snapshot().customModes).containsExactlyElementsIn(modes).inOrder()
        assertThat(session.snapshot().nextAdvertisementModes).containsAtLeastElementsIn(modes)

        session.handle(SessionAction.CommitPreferredModeText("1280×720@144"))
        val restored = MiraxSession(session.exportSettings(), TestConnectionHistory())
        assertThat(restored.snapshot().customModes).containsExactlyElementsIn(modes).inOrder()
        assertThat(restored.snapshot().nextAdvertisementModes).containsAtLeastElementsIn(modes)
        assertThat(restored.snapshot().preferredMode).isEqualTo(VideoMode(1280, 720, 144))
        restored.handle(SessionAction.CommitPreferredModeText("1280×720"))
        assertThat(restored.snapshot().preferredMode).isEqualTo(VideoMode(1280, 720, 144))
    }

    /** Verifies custom inputs clamp only positive Hz and still reject invalid dimensions. */
    @Test
    fun customRefresh_clampsPositiveOutOfRange_andIgnoresNonpositiveInputs() {
        val session = freshSession()
        for (refreshHz in listOf(1, 23, 241, Int.MAX_VALUE)) {
            session.handle(SessionAction.AddCustomMode(1280, 720, refreshHz))
        }
        for (refreshHz in listOf(0, -1, Int.MIN_VALUE)) {
            session.handle(SessionAction.AddCustomMode(640, 480, refreshHz))
        }
        session.handle(SessionAction.AddCustomMode(0, 720, 120))
        session.handle(SessionAction.AddCustomMode(1280, -1, 120))
        assertThat(session.snapshot().customModes).containsExactly(
            VideoMode(1280, 720, 24), VideoMode(1280, 720, 240),
        ).inOrder()
    }

    @Test
    fun customModes_addMoveRemove_keepsOrder_andAdvertisesThem() {
        val session = sessionWithBroadcast()
        session.handle(SessionAction.AddCustomMode(2176, 1812, 60))
        session.handle(SessionAction.AddCustomMode(1600, 1200, 60))
        session.handle(SessionAction.AddCustomMode(2176, 1812, 60))
        assertThat(session.snapshot().customModes).containsExactly(
            VideoMode(2176, 1812, 60),
            VideoMode(1600, 1200, 60),
        ).inOrder()

        session.handle(SessionAction.MoveCustomMode(1, 0))
        assertThat(session.snapshot().customModes).containsExactly(
            VideoMode(1600, 1200, 60),
            VideoMode(2176, 1812, 60),
        ).inOrder()
        assertThat(session.snapshot().nextAdvertisementModes).contains(VideoMode(1600, 1200, 60))

        session.handle(SessionAction.RemoveCustomMode(VideoMode(1600, 1200, 60)))
        assertThat(session.snapshot().customModes).containsExactly(VideoMode(2176, 1812, 60))
    }

    @Test
    fun broadcastName_stripsEmojiAndWindowsPathCharacters() {
        val session = freshSession()
        session.report(DeviceNameReport("Phone"))
        session.handle(SessionAction.SetDisplayNameOverride("Fold😀/Desk:A"))
        assertThat(session.snapshot().displayNameOverride).isEqualTo("FoldDeskA")
        assertThat(session.snapshot().effectiveBroadcastName).isEqualTo("FoldDeskA")
    }

    @Test
    fun finishedRun_configurationKeepsConnectionSettingsOnly() {
        val session = MiraxSession(SessionSettings(advertisingEnabled = true, touchEnabled = false), TestConnectionHistory())
        session.report(PrivilegeReport(helperRunning = true))
        session.report(DeviceNameReport("Z Fold5"))
        session.handle(SessionAction.AddCustomMode(2176, 1812, 60))
        session.handle(SessionAction.BeginConnectionRun("10.0.0.8"))
        session.handle(
            SessionAction.FinishConnectionRun(
                succeeded = false,
                metadata = listOf(ConnectionRunFact("selected mode", "none")),
            ),
        )

        val run = session.snapshot().connectionRuns.single()
        assertThat(run.configuration.map { it.label }).containsExactly(
            "broadcast name",
            "custom resolutions",
            "standard modes",
            "touch",
        ).inOrder()
        assertThat(run.configuration[0].value).isEqualTo("Z Fold5")
        assertThat(run.configuration[1].value).isEqualTo("2176×1812@60")
        assertThat(run.configuration[3].value).isEqualTo("off")
    }

    @Test
    fun freshInstall_waitsToBroadcast_andAutoStopDefaultsToOneMinute() {
        val session = freshSession()
        session.report(PrivilegeReport(helperRunning = true))
        val snap = session.snapshot()
        assertThat(snap.advertisingEnabled).isFalse()
        assertThat(snap.phase).isEqualTo(ScreenPhase.READY)
        assertThat(snap.broadcastAutoStopMinutes).isEqualTo(5)
        assertThat(snap.wfdAdvertise).isNull()
    }

    @Test
    fun setAdvertising_wifiOff_showsPromptAndDoesNotEnable() {
        val session = freshSession()
        session.report(PrivilegeReport(helperRunning = true))
        session.report(WifiReport(enabled = false))
        session.handle(SessionAction.SetAdvertising(true))
        val snap = session.snapshot()
        assertThat(snap.advertisingEnabled).isFalse()
        assertThat(snap.effects).contains(SessionEffect.PromptEnableWifi)
    }

    @Test
    fun advertising_wifiDropped_entersWifiPaused_keepsUserIntent() {
        val session = freshSession()
        session.report(PrivilegeReport(helperRunning = true))
        session.handle(SessionAction.SetAdvertising(true))
        assertThat(session.snapshot().wfdAdvertise).isNotNull()
        session.report(WifiReport(enabled = false))
        val snap = session.snapshot()
        assertThat(snap.advertisingEnabled).isTrue()
        assertThat(snap.phase).isEqualTo(ScreenPhase.WIFI_PAUSED)
        assertThat(snap.wfdAdvertise).isNull()
    }

    @Test
    fun wifiPaused_wifiReturns_resumesAdvertise() {
        val session = freshSession()
        session.report(PrivilegeReport(helperRunning = true))
        session.handle(SessionAction.SetAdvertising(true))
        session.handle(SessionAction.BeaconListening)
        assertThat(session.snapshot().phase).isEqualTo(ScreenPhase.ADVERTISING)

        session.report(WifiReport(enabled = false))
        val paused = session.snapshot()
        assertThat(paused.advertisingEnabled).isTrue()
        assertThat(paused.phase).isEqualTo(ScreenPhase.WIFI_PAUSED)
        assertThat(paused.wfdAdvertise).isNull()

        session.report(WifiReport(enabled = true))
        val arming = session.snapshot()
        assertThat(arming.advertisingEnabled).isTrue()
        assertThat(arming.phase).isEqualTo(ScreenPhase.ARMING)
        assertThat(arming.wfdAdvertise).isNotNull()

        session.handle(SessionAction.BeaconListening)
        val snap = session.snapshot()
        assertThat(snap.phase).isEqualTo(ScreenPhase.ADVERTISING)
        assertThat(snap.advertisingEnabled).isTrue()
        assertThat(snap.wfdAdvertise).isNotNull()
    }

    // --- Issue #17: Expand session types (prefactor for control panel) ---

    @Test
    fun toggleControlPanel_togglesExpandedState() {
        val session = freshSession()
        assertThat(session.snapshot().controlPanelExpanded).isFalse()

        session.handle(SessionAction.ToggleControlPanel)
        assertThat(session.snapshot().controlPanelExpanded).isTrue()

        session.handle(SessionAction.ToggleControlPanel)
        assertThat(session.snapshot().controlPanelExpanded).isFalse()
    }

    @Test
    fun systemBackClosesPanelOpenedByToggle_withoutPreventingReopening() {
        val session = connectedSession()

        session.handle(SessionAction.ToggleControlPanel)
        assertThat(session.snapshot().controlPanelExpanded).isTrue()

        session.handle(SessionAction.SystemBack)
        assertThat(session.snapshot().controlPanelExpanded).isFalse()

        session.handle(SessionAction.ToggleControlPanel)
        assertThat(session.snapshot().controlPanelExpanded).isTrue()
    }

    @Test
    fun clearConnectionHistory_updatesSnapshotImmediately() {
        val session = freshSession()
        session.handle(SessionAction.BeginConnectionRun("192.0.2.1"))
        session.handle(SessionAction.FinishConnectionRun(true, emptyList()))
        assertThat(session.snapshot().connectionRuns).hasSize(1)

        session.handle(SessionAction.ClearConnectionHistory)

        assertThat(session.snapshot().connectionRuns).isEmpty()
    }

    @Test
    fun setOrientationLock_updatesSnapshotAndPersists() {
        val session = freshSession()
        assertThat(session.snapshot().orientationLockEnabled).isFalse()

        session.handle(SessionAction.SetOrientationLock(true))
        assertThat(session.snapshot().orientationLockEnabled).isTrue()
        assertThat(session.exportSettings().orientationLockEnabled).isTrue()

        session.handle(SessionAction.SetOrientationLock(false))
        assertThat(session.snapshot().orientationLockEnabled).isFalse()
        assertThat(session.exportSettings().orientationLockEnabled).isFalse()
    }

    @Test
    fun preventGestureExit_defaultsChangesExportsAndReloads() {
        val session = freshSession()
        assertThat(session.snapshot().preventGestureExit).isFalse()
        assertThat(session.exportSettings().preventGestureExit).isFalse()

        for (enabled in listOf(true, false)) {
            val before = session.snapshot()
            val settingsBefore = session.exportSettings()
            session.handle(SessionAction.SetPreventGestureExit(enabled))

            assertThat(session.snapshot()).isEqualTo(before.copy(preventGestureExit = enabled))
            val exported = session.exportSettings()
            assertThat(exported).isEqualTo(settingsBefore.copy(preventGestureExit = enabled))
            val reloaded = MiraxSession(exported, TestConnectionHistory())
            assertThat(reloaded.snapshot().preventGestureExit).isEqualTo(enabled)
            assertThat(reloaded.exportSettings().preventGestureExit).isEqualTo(enabled)
        }
    }

    @Test
    fun timestampedVsync_defaultsChangesExportsAndReloads() {
        val session = freshSession()
        assertThat(session.snapshot().timestampedVsyncEnabled).isFalse()
        assertThat(session.exportSettings().timestampedVsyncEnabled).isFalse()

        for (enabled in listOf(true, false)) {
            val before = session.snapshot()
            val settingsBefore = session.exportSettings()
            session.handle(SessionAction.SetTimestampedVsync(enabled))

            assertThat(session.snapshot()).isEqualTo(before.copy(timestampedVsyncEnabled = enabled))
            val exported = session.exportSettings()
            assertThat(exported).isEqualTo(settingsBefore.copy(timestampedVsyncEnabled = enabled))
            val reloaded = MiraxSession(exported, TestConnectionHistory())
            assertThat(reloaded.snapshot().timestampedVsyncEnabled).isEqualTo(enabled)
            assertThat(reloaded.exportSettings().timestampedVsyncEnabled).isEqualTo(enabled)
        }
    }

    @Test
    fun preventGestureExit_survivesConnectionEndAndReconnect_withoutChangingConnectionState() {
        for (enabled in listOf(true, false)) {
            val session = connectedSession()
            session.handle(SessionAction.SetTouchEnabled(false))
            session.handle(SessionAction.SetOrientationLock(true))
            session.handle(SessionAction.ToggleControlPanel)
            val before = session.snapshot()
            val settingsBefore = session.exportSettings()

            session.handle(SessionAction.SetPreventGestureExit(enabled))
            assertThat(session.snapshot()).isEqualTo(before.copy(preventGestureExit = enabled))
            assertThat(session.exportSettings()).isEqualTo(settingsBefore.copy(preventGestureExit = enabled))

            session.handle(SessionAction.ConnectionEnded)
            assertThat(session.snapshot().phase).isEqualTo(ScreenPhase.ADVERTISING)
            assertThat(session.snapshot().preventGestureExit).isEqualTo(enabled)
            assertThat(session.exportSettings().preventGestureExit).isEqualTo(enabled)

            session.handle(SessionAction.SourceSelectedMode(VideoMode(1920, 1080, 60)))
            session.handle(SessionAction.EnteredPlay)
            assertThat(session.snapshot().phase).isEqualTo(ScreenPhase.CONNECTED)
            assertThat(session.snapshot().preventGestureExit).isEqualTo(enabled)
            assertThat(session.snapshot().touchEnabled).isFalse()
            assertThat(session.snapshot().orientationLockEnabled).isTrue()

            session.handle(SessionAction.EndConnection)
            assertThat(session.snapshot().preventGestureExit).isEqualTo(enabled)
            assertThat(session.exportSettings().preventGestureExit).isEqualTo(enabled)
        }
    }

    @Test
    fun preventGestureExit_andTouchRemainIndependent() {
        val session = MiraxSession(SessionSettings(touchEnabled = false), TestConnectionHistory())

        session.handle(SessionAction.SetPreventGestureExit(true))
        assertThat(session.snapshot().preventGestureExit).isTrue()
        assertThat(session.snapshot().touchEnabled).isFalse()

        session.handle(SessionAction.SetTouchEnabled(true))
        assertThat(session.snapshot().preventGestureExit).isTrue()
        assertThat(session.snapshot().touchEnabled).isTrue()

        session.handle(SessionAction.SetPreventGestureExit(false))
        assertThat(session.snapshot().preventGestureExit).isFalse()
        assertThat(session.snapshot().touchEnabled).isTrue()

        session.handle(SessionAction.SetTouchEnabled(false))
        assertThat(session.snapshot().preventGestureExit).isFalse()
        assertThat(session.snapshot().touchEnabled).isFalse()
    }

    @Test
    fun collapseControlPanel_setsExpandedFalse() {
        val session = connectedSession()
        session.handle(SessionAction.ToggleControlPanel)
        assertThat(session.snapshot().controlPanelExpanded).isTrue()

        session.handle(SessionAction.CollapseControlPanel)
        assertThat(session.snapshot().controlPanelExpanded).isFalse()
    }

    @Test
    fun setSourceDeviceName_updatesSnapshot() {
        val session = freshSession()
        assertThat(session.snapshot().sourceDeviceName).isNull()

        session.handle(SessionAction.SetSourceDeviceName("Source Device"))
        assertThat(session.snapshot().sourceDeviceName).isEqualTo("Source Device")

        session.handle(SessionAction.SetSourceDeviceName(null))
        assertThat(session.snapshot().sourceDeviceName).isNull()
    }

    @Test
    fun connectionEnded_clearsSourceNameAndPanel() {
        val session = connectedSession()
        session.handle(SessionAction.SetSourceDeviceName("Previous source"))
        session.handle(SessionAction.ToggleControlPanel)

        session.handle(SessionAction.ConnectionEnded)

        assertThat(session.snapshot().sourceDeviceName).isNull()
        assertThat(session.snapshot().controlPanelExpanded).isFalse()
    }

    @Test
    fun beginConnectionRun_setsNativeSourceNameSynchronously() {
        val session = freshSession()

        session.handle(SessionAction.BeginConnectionRun("192.0.2.2", "Alice's Surface"))

        assertThat(session.snapshot().sourceDeviceName).isEqualTo("Alice's Surface")
    }

    @Test
    fun beginConnectionRun_replacesPreviousSourceName() {
        val session = freshSession()
        session.handle(SessionAction.BeginConnectionRun("192.0.2.1", "Previous source"))

        session.handle(SessionAction.BeginConnectionRun("192.0.2.2", "Current source"))

        assertThat(session.snapshot().sourceDeviceName).isEqualTo("Current source")
    }

    @Test
    fun beginConnectionRun_blankSourceNameRemainsUnknown() {
        val session = freshSession()

        session.handle(SessionAction.BeginConnectionRun("192.0.2.2", "  \t  "))

        assertThat(session.snapshot().sourceDeviceName).isNull()
    }

    @Test
    fun prePlayGroupDropped_clearsNativeSourceName() {
        val session = freshSession()
        session.handle(SessionAction.BeginConnectionRun("192.0.2.1", "Previous source"))

        session.handle(SessionAction.PrePlayGroupDropped)

        assertThat(session.snapshot().sourceDeviceName).isNull()
    }

    @Test
    fun beginConnectionRun_clearsPreviousSourceName() {
        val session = freshSession()
        session.handle(SessionAction.BeginConnectionRun("192.0.2.1", "Previous source"))

        session.handle(SessionAction.BeginConnectionRun("192.0.2.2"))

        assertThat(session.snapshot().sourceDeviceName).isNull()
    }

    @Test
    fun wifiPaused_lateBeaconListening_stillRequiresFreshReadiness() {
        val session = freshSession()
        session.report(PrivilegeReport(helperRunning = true))
        session.handle(SessionAction.SetAdvertising(true))
        session.handle(SessionAction.BeaconListening)
        assertThat(session.snapshot().phase).isEqualTo(ScreenPhase.ADVERTISING)

        session.report(WifiReport(enabled = false))
        session.handle(SessionAction.BeaconListening)
        val paused = session.snapshot()
        assertThat(paused.advertisingEnabled).isTrue()
        assertThat(paused.phase).isEqualTo(ScreenPhase.WIFI_PAUSED)
        assertThat(paused.wfdAdvertise).isNull()

        session.report(WifiReport(enabled = true))
        val arming = session.snapshot()
        assertThat(arming.advertisingEnabled).isTrue()
        assertThat(arming.phase).isEqualTo(ScreenPhase.ARMING)
        assertThat(arming.wfdAdvertise).isNotNull()

        session.handle(SessionAction.BeaconListening)
        val listening = session.snapshot()
        assertThat(listening.advertisingEnabled).isTrue()
        assertThat(listening.phase).isEqualTo(ScreenPhase.ADVERTISING)
        assertThat(listening.wfdAdvertise).isNotNull()
    }

    @Test
    fun wifiEnabled_duplicateReports_preserveListeningReadiness() {
        val session = freshSession()
        session.report(PrivilegeReport(helperRunning = true))
        session.handle(SessionAction.SetAdvertising(true))
        session.handle(SessionAction.BeaconListening)
        assertThat(session.snapshot().phase).isEqualTo(ScreenPhase.ADVERTISING)

        session.report(WifiReport(enabled = true))
        session.report(WifiReport(enabled = true))
        val listening = session.snapshot()
        assertThat(listening.advertisingEnabled).isTrue()
        assertThat(listening.phase).isEqualTo(ScreenPhase.ADVERTISING)
        assertThat(listening.wfdAdvertise).isNotNull()
    }

    private fun connectedSession(): MiraxSession {
        val session = sessionWithBroadcast()
        session.handle(SessionAction.SourceSelectedMode(VideoMode(1920, 1080, 60)))
        session.handle(SessionAction.EnteredPlay)
        assertThat(session.snapshot().phase).isEqualTo(ScreenPhase.CONNECTED)
        return session
    }

    /** Requires fresh public readiness for each replaced owner, but not for same-owner reports. */
    @Test
    fun ownerReplacement_requiresFreshReadiness() {
        val helper = PrivilegeReport(helperRunning = true)
        val shizuku = PrivilegeReport(
            shizukuServiceRunning = true,
            shizukuAuthorized = true,
            helperRunning = true,
        )
        val session = sessionWithBroadcast(
            settings = SessionSettings(advertisingEnabled = true, provisioningConsumed = true),
            privilege = helper,
        )
        assertThat(session.snapshot().phase).isEqualTo(ScreenPhase.ADVERTISING)
        assertThat(session.snapshot().wfdOwner).isEqualTo(WfdOwner.HELPER)

        session.report(shizuku)
        val shizukuArming = session.snapshot()
        assertThat(shizukuArming.phase).isEqualTo(ScreenPhase.ARMING)
        assertThat(shizukuArming.tileState).isEqualTo(TileState.ARMING)
        assertThat(shizukuArming.wfdOwner).isEqualTo(WfdOwner.SHIZUKU)
        assertThat(shizukuArming.advertisingEnabled).isTrue()
        assertThat(shizukuArming.wfdAdvertise).isNotNull()
        assertThat(shizukuArming.wfdAdvertise?.owner).isEqualTo(WfdOwner.SHIZUKU)
        session.handle(SessionAction.AutoWait)
        assertThat(session.snapshot().phase).isEqualTo(ScreenPhase.ARMING)
        session.handle(SessionAction.OpenedMiraxDashboard)
        assertThat(session.snapshot().phase).isEqualTo(ScreenPhase.ARMING)
        session.handle(SessionAction.BeaconListening)
        assertThat(session.snapshot().phase).isEqualTo(ScreenPhase.ADVERTISING)
        assertThat(session.snapshot().tileState).isEqualTo(TileState.ADVERTISING)

        session.report(shizuku.copy(helperRunning = false, rootAvailable = true))
        val sameShizuku = session.snapshot()
        assertThat(sameShizuku.phase).isEqualTo(ScreenPhase.ADVERTISING)
        assertThat(sameShizuku.tileState).isEqualTo(TileState.ADVERTISING)
        assertThat(sameShizuku.wfdOwner).isEqualTo(WfdOwner.SHIZUKU)
        assertThat(sameShizuku.advertisingEnabled).isTrue()
        assertThat(sameShizuku.wfdAdvertise?.owner).isEqualTo(WfdOwner.SHIZUKU)

        session.report(helper)
        val helperArming = session.snapshot()
        assertThat(helperArming.phase).isEqualTo(ScreenPhase.ARMING)
        assertThat(helperArming.tileState).isEqualTo(TileState.ARMING)
        assertThat(helperArming.wfdOwner).isEqualTo(WfdOwner.HELPER)
        assertThat(helperArming.advertisingEnabled).isTrue()
        assertThat(helperArming.wfdAdvertise).isNotNull()
        assertThat(helperArming.wfdAdvertise?.owner).isEqualTo(WfdOwner.HELPER)
        session.handle(SessionAction.AutoWait)
        assertThat(session.snapshot().phase).isEqualTo(ScreenPhase.ARMING)
        session.handle(SessionAction.OpenedMiraxDashboard)
        assertThat(session.snapshot().phase).isEqualTo(ScreenPhase.ARMING)
        session.handle(SessionAction.BeaconListening)
        assertThat(session.snapshot().phase).isEqualTo(ScreenPhase.ADVERTISING)
        session.report(helper.copy(rootAvailable = true))
        val sameHelper = session.snapshot()
        assertThat(sameHelper.phase).isEqualTo(ScreenPhase.ADVERTISING)
        assertThat(sameHelper.tileState).isEqualTo(TileState.ADVERTISING)
        assertThat(sameHelper.wfdOwner).isEqualTo(WfdOwner.HELPER)
        assertThat(sameHelper.advertisingEnabled).isTrue()
        assertThat(sameHelper.wfdAdvertise?.owner).isEqualTo(WfdOwner.HELPER)

        session.handle(SessionAction.SetAdvertising(false))
        session.report(shizuku)
        val offReplacement = session.snapshot()
        assertThat(offReplacement.phase).isEqualTo(ScreenPhase.READY)
        assertThat(offReplacement.tileState).isEqualTo(TileState.OFF)
        assertThat(offReplacement.wfdOwner).isEqualTo(WfdOwner.SHIZUKU)
        assertThat(offReplacement.advertisingEnabled).isFalse()
        assertThat(offReplacement.wfdAdvertise).isNull()

        session.handle(SessionAction.SetAdvertising(true))
        session.handle(SessionAction.BeaconFailed)
        session.report(helper)
        val deniedReplacement = session.snapshot()
        assertThat(deniedReplacement.phase).isEqualTo(ScreenPhase.READY)
        assertThat(deniedReplacement.tileState).isEqualTo(TileState.OFF)
        assertThat(deniedReplacement.wfdOwner).isEqualTo(WfdOwner.HELPER)
        assertThat(deniedReplacement.advertisingEnabled).isFalse()
        assertThat(deniedReplacement.wfdAdvertise).isNull()
        assertThat(deniedReplacement.effects).containsExactly(SessionEffect.ShowAdvertiseFailedToast)
    }

    /** Retains intent across no-owner and Wi-Fi-off paths without treating availability as readiness. */
    @Test
    fun ownerRestoration_whileWifiOff_preservesIntentAndWaitsForReadiness() {
        val settings = SessionSettings(advertisingEnabled = true, provisioningConsumed = true)
        val helper = PrivilegeReport(helperRunning = true)
        val acquisition = MiraxSession(settings, TestConnectionHistory())
        // An explicit no-owner report retires the constructor's initial advertising phase.
        acquisition.report(PrivilegeReport())
        acquisition.report(WifiReport(enabled = false))
        val unavailable = acquisition.snapshot()
        assertThat(unavailable.wfdOwner).isEqualTo(WfdOwner.NONE)
        assertThat(unavailable.phase).isEqualTo(ScreenPhase.FROZEN)
        assertThat(unavailable.advertisingEnabled).isTrue()
        assertThat(unavailable.wfdAdvertise).isNull()

        acquisition.report(helper)
        val acquiredPaused = acquisition.snapshot()
        assertThat(acquiredPaused.wfdOwner).isEqualTo(WfdOwner.HELPER)
        assertThat(acquiredPaused.phase).isEqualTo(ScreenPhase.WIFI_PAUSED)
        assertThat(acquiredPaused.advertisingEnabled).isTrue()
        assertThat(acquiredPaused.wfdAdvertise).isNull()
        acquisition.handle(SessionAction.BeaconListening)
        assertThat(acquisition.snapshot()).isEqualTo(acquiredPaused)
        acquisition.report(WifiReport(enabled = true))
        val acquiredArming = acquisition.snapshot()
        assertThat(acquiredArming.wfdOwner).isEqualTo(WfdOwner.HELPER)
        assertThat(acquiredArming.phase).isEqualTo(ScreenPhase.ARMING)
        assertThat(acquiredArming.tileState).isEqualTo(TileState.ARMING)
        assertThat(acquiredArming.advertisingEnabled).isTrue()
        assertThat(acquiredArming.wfdAdvertise).isNotNull()
        assertThat(acquiredArming.wfdAdvertise?.owner).isEqualTo(WfdOwner.HELPER)
        acquisition.handle(SessionAction.BeaconListening)
        assertThat(acquisition.snapshot().phase).isEqualTo(ScreenPhase.ADVERTISING)

        val restoration = sessionWithBroadcast(settings, helper)
        assertThat(restoration.snapshot().phase).isEqualTo(ScreenPhase.ADVERTISING)
        restoration.report(WifiReport(enabled = false))
        val beforeLoss = restoration.snapshot()
        assertThat(beforeLoss.phase).isEqualTo(ScreenPhase.WIFI_PAUSED)
        assertThat(beforeLoss.advertisingEnabled).isTrue()
        assertThat(beforeLoss.wfdAdvertise).isNull()
        restoration.report(PrivilegeReport())
        val lostOwner = restoration.snapshot()
        assertThat(lostOwner.wfdOwner).isEqualTo(WfdOwner.NONE)
        assertThat(lostOwner.phase).isEqualTo(ScreenPhase.FROZEN)
        assertThat(lostOwner.advertisingEnabled).isTrue()
        assertThat(lostOwner.wfdAdvertise).isNull()
        restoration.report(helper)
        val restoredPaused = restoration.snapshot()
        assertThat(restoredPaused.wfdOwner).isEqualTo(WfdOwner.HELPER)
        assertThat(restoredPaused.phase).isEqualTo(ScreenPhase.WIFI_PAUSED)
        assertThat(restoredPaused.advertisingEnabled).isTrue()
        assertThat(restoredPaused.wfdAdvertise).isNull()
        restoration.handle(SessionAction.BeaconListening)
        assertThat(restoration.snapshot()).isEqualTo(restoredPaused)
        restoration.report(WifiReport(enabled = true))
        val restoredArming = restoration.snapshot()
        assertThat(restoredArming.wfdOwner).isEqualTo(WfdOwner.HELPER)
        assertThat(restoredArming.phase).isEqualTo(ScreenPhase.ARMING)
        assertThat(restoredArming.tileState).isEqualTo(TileState.ARMING)
        assertThat(restoredArming.advertisingEnabled).isTrue()
        assertThat(restoredArming.wfdAdvertise).isNotNull()
        assertThat(restoredArming.wfdAdvertise?.owner).isEqualTo(WfdOwner.HELPER)
        restoration.handle(SessionAction.BeaconListening)
        assertThat(restoration.snapshot().phase).isEqualTo(ScreenPhase.ADVERTISING)

        restoration.report(WifiReport(enabled = false))
        restoration.handle(SessionAction.SetAdvertising(false))
        restoration.report(PrivilegeReport())
        val stoppedWithoutOwner = restoration.snapshot()
        assertThat(stoppedWithoutOwner.phase).isEqualTo(ScreenPhase.FROZEN)
        assertThat(stoppedWithoutOwner.advertisingEnabled).isFalse()
        assertThat(stoppedWithoutOwner.wfdAdvertise).isNull()
        restoration.report(helper)
        val stoppedRestoration = restoration.snapshot()
        assertThat(stoppedRestoration.wfdOwner).isEqualTo(WfdOwner.HELPER)
        assertThat(stoppedRestoration.phase).isEqualTo(ScreenPhase.READY)
        assertThat(stoppedRestoration.tileState).isEqualTo(TileState.OFF)
        assertThat(stoppedRestoration.advertisingEnabled).isFalse()
        assertThat(stoppedRestoration.wfdAdvertise).isNull()
        restoration.report(WifiReport(enabled = true))
        assertThat(restoration.snapshot().phase).isEqualTo(ScreenPhase.READY)
        assertThat(restoration.snapshot().advertisingEnabled).isFalse()
        assertThat(restoration.snapshot().wfdAdvertise).isNull()
    }

    /** Checks exact public entry effects independently of incidental provisioning work. */
    @Test
    fun connectionPhaseTransitions_emitExactPublicEntryEffects() {
        val session = sessionWithBroadcast(
            SessionSettings(advertisingEnabled = true, provisioningConsumed = true),
        )
        assertThat(session.snapshot().phase).isEqualTo(ScreenPhase.ADVERTISING)
        assertThat(session.snapshot().effects).isEmpty()
        session.handle(SessionAction.PrePlayProgress)
        val connecting = session.snapshot()
        assertThat(connecting.phase).isEqualTo(ScreenPhase.CONNECTING)
        assertThat(connecting.effects).isEmpty()

        session.handle(SessionAction.EnteredPlay)
        val connected = session.snapshot()
        assertThat(connected.phase).isEqualTo(ScreenPhase.CONNECTED)
        assertThat(connected.showPicture).isTrue()
        assertThat(connected.effects).containsExactly(SessionEffect.BringProjectionToFront)
        session.handle(SessionAction.AcknowledgeEffects)
        assertThat(session.snapshot().effects).isEmpty()

        session.report(WifiReport(enabled = false))
        val paused = session.snapshot()
        assertThat(paused.phase).isEqualTo(ScreenPhase.WIFI_PAUSED)
        assertThat(paused.showPicture).isFalse()
        assertThat(paused.wfdAdvertise).isNull()
        assertThat(paused.advertisingEnabled).isTrue()
        assertThat(paused.effects).containsExactly(SessionEffect.DropActiveConnection)
    }
}
