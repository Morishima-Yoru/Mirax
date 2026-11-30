package me.trinitrix.mirax.gesture

import android.view.MotionEvent
import com.google.common.truth.Truth.assertThat
import kotlinx.coroutines.flow.MutableStateFlow
import me.trinitrix.mirax.gesture.GestureProtectionController.Cleanup
import me.trinitrix.mirax.gesture.GestureProtectionController.Failure
import me.trinitrix.mirax.gesture.GestureProtectionController.Reason
import me.trinitrix.mirax.gesture.GestureProtectionController.RootFact
import me.trinitrix.mirax.gesture.GestureProtectionController.State
import me.trinitrix.mirax.gesture.PictureGestureProtectionGate.HoverFenceResult
import me.trinitrix.mirax.gesture.PictureGestureProtectionGate.PausedReason
import me.trinitrix.mirax.gesture.PictureGestureProtectionGate.ProductState
import me.trinitrix.mirax.gesture.PictureGestureProtectionGate.QueuedSampleDisposition
import me.trinitrix.mirax.gesture.PictureGestureProtectionGate.TouchFenceResult
import me.trinitrix.mirax.gesture.PictureGestureProtectionGate.UnavailableReason
import me.trinitrix.mirax.session.ControlPanelEntry
import me.trinitrix.mirax.session.PictureContactState
import me.trinitrix.mirax.wfd.UibcTouchChannel.InputIdentity
import org.junit.Test

/**
 * Functional unit tests for [PictureGestureProtectionGate] state machine and input fencing.
 * Validates pure decision rules, admission criteria, and fence rejections without Android dependencies.
 */
class PictureGestureProtectionTest {

    private val safeClosedInitial = State.Closed(
        epoch = 0L,
        reason = Reason.NOT_STARTED,
        cleanup = Cleanup(rootFact = RootFact.NEVER_QUEUED),
    )

    private val safeClosedCleaned = State.Closed(
        epoch = 1L,
        reason = Reason.STOPPED,
        cleanup = Cleanup(
            rootFact = RootFact.OBSERVED,
            rootState = HostRootLifetime.State.CLOSED,
            managedRetirementProven = true,
        ),
    )
    private val channelOne = InputIdentity(1L, -1L)
    private val channelTwo = InputIdentity(2L, -1L)

    /** Scenario adapter: forwards observed focus to production; unknown maps to false. */
    private fun admitWithFocus(
        hasTrustedGroupFocus: Boolean?,
        controllerState: State = safeClosedInitial,
        isEntryReachable: Boolean = true,
        predecessorUnresolved: Boolean = false,
    ): Boolean = PictureGestureProtectionGate.shouldAdmit(
        want = true,
        hasPictureActivity = true,
        activityResumed = true,
        hasTrustedGroupFocus = hasTrustedGroupFocus == true,
        isKeyguardLocked = false,
        isPanelExpanded = false,
        isConfirmShowing = false,
        isEntryReachable = isEntryReachable,
        controllerState = controllerState,
        predecessorUnresolved = predecessorUnresolved,
    )

    /** Scenario adapter: uses the same epoch/readiness inputs as the preserved legacy RED. */
    private fun deriveWithFocus(
        hasTrustedGroupFocus: Boolean?,
        deliverEpoch: Long? = 42L,
        inputReady: Boolean = true,
        entryReady: Boolean = true,
        controllerState: State = State.Attached(epoch = 42L, effectiveDeadlineMs = 5000L),
    ): ProductState = PictureGestureProtectionGate.derive(
        preferenceOn = true,
        hasPictureActivity = true,
        activityResumed = true,
        hasTrustedGroupFocus = hasTrustedGroupFocus == true,
        isKeyguardLocked = false,
        isPanelExpanded = false,
        isConfirmShowing = false,
        isEntryReachable = true,
        controllerState = controllerState,
        deliverEpoch = deliverEpoch,
        inputReady = inputReady,
        entryReady = entryReady,
    )

    @Test
    fun focus_unknownDoesNotAdmit() {
        assertThat(admitWithFocus(hasTrustedGroupFocus = null)).isFalse()
    }

    @Test
    fun focus_unfocusedDoesNotAdmit() {
        assertThat(admitWithFocus(hasTrustedGroupFocus = false)).isFalse()
    }

    @Test
    fun focus_unknownAttachedNeverActive() {
        assertThat(deriveWithFocus(hasTrustedGroupFocus = null)).isNotEqualTo(ProductState.Active)
    }

    @Test
    fun focus_unfocusedAttachedNeverActive() {
        assertThat(deriveWithFocus(hasTrustedGroupFocus = false)).isNotEqualTo(ProductState.Active)
    }

    @Test
    fun focus_focusedCurrentEpochWithReadinessIsActive() {
        assertThat(admitWithFocus(hasTrustedGroupFocus = true)).isTrue()
        assertThat(deriveWithFocus(hasTrustedGroupFocus = true)).isEqualTo(ProductState.Active)
    }

    @Test
    fun focus_focusedMismatchedEpochOrReadinessNeverActive() {
        assertThat(deriveWithFocus(hasTrustedGroupFocus = true, deliverEpoch = 41L)).isEqualTo(ProductState.Starting)
        assertThat(deriveWithFocus(hasTrustedGroupFocus = true, inputReady = false)).isEqualTo(ProductState.Starting)
        assertThat(deriveWithFocus(hasTrustedGroupFocus = true, entryReady = false)).isEqualTo(ProductState.Starting)
    }

    @Test
    fun featureFlags_receiverRemainsNotFocusable() {
        assertThat(WindowAddGatePolicy.FEATURE_FLAGS).isEqualTo(0x000001A8)
        assertThat(WindowAddGatePolicy.FEATURE_FLAGS and android.view.WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE)
            .isEqualTo(android.view.WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE)
    }

    @Test
    fun focus_unfocusedStatusIsTypedAndLocalized() {
        val state = deriveWithFocus(hasTrustedGroupFocus = false)
        assertThat(state).isEqualTo(ProductState.Paused(PausedReason.NotFocused))
        assertThat(PictureGestureProtectionGate.statusStringRes(state))
            .isEqualTo(me.trinitrix.mirax.R.string.status_prevent_gesture_exit_not_focused)
        assertThat(PictureGestureProtectionGate.statusSignature(state)).isEqualTo("paused:NotFocused")
    }

    @Test
    fun focusRetry_focusReturnsBeforeRetirement_waitsForMatchingStoppedEpochOnce() {
        val retry = PictureGestureProtectionGate.FocusReleaseRetry()
        retry.awaitRetirement(epoch = 7L)
        val pending = safeClosedCleaned.copy(
            epoch = 7L,
            cleanup = Cleanup(rootFact = RootFact.OBSERVED, rootState = HostRootLifetime.State.CLOSE_PENDING),
        )
        assertThat(admitWithFocus(hasTrustedGroupFocus = true, controllerState = pending)).isFalse()
        assertThat(retry.consume(pending)).isFalse()

        val retired = safeClosedCleaned.copy(epoch = 7L)
        assertThat(retry.consume(retired)).isTrue()
        assertThat(admitWithFocus(hasTrustedGroupFocus = true, controllerState = retired)).isTrue()
        assertThat(retry.consume(retired)).isFalse()
    }

    @Test
    fun focusRetry_queuedRootNeedsActualAbsenceProof() {
        val retry = PictureGestureProtectionGate.FocusReleaseRetry()
        retry.awaitRetirement(epoch = 7L)
        val pending = safeClosedCleaned.copy(epoch = 7L, cleanup = Cleanup(rootFact = RootFact.QUEUED))
        assertThat(retry.consume(pending)).isFalse()
        val absent = pending.copy(cleanup = Cleanup(rootFact = RootFact.ABSENT, managedRetirementProven = true))
        assertThat(retry.consume(absent)).isTrue()
    }

    @Test
    fun focusRetry_olderEpochCannotTrigger_butOwnProofStillCan() {
        val retry = PictureGestureProtectionGate.FocusReleaseRetry()
        retry.awaitRetirement(epoch = 7L)
        assertThat(retry.consume(safeClosedCleaned.copy(epoch = 6L))).isFalse()
        assertThat(retry.consume(safeClosedCleaned.copy(epoch = 7L))).isTrue()
    }

    @Test
    fun focusRetry_supersedingEpochCancelsLateOwnProof() {
        val retry = PictureGestureProtectionGate.FocusReleaseRetry()
        retry.awaitRetirement(epoch = 7L)
        assertThat(retry.consume(State.Attached(epoch = 8L, effectiveDeadlineMs = 5000L))).isFalse()
        assertThat(retry.consume(safeClosedCleaned.copy(epoch = 7L))).isFalse()
        assertThat(retry.consume(safeClosedCleaned.copy(epoch = 8L))).isFalse()
    }

    @Test
    fun focusRetry_failuresCancelWithoutAutomaticRetry() {
        val retired = safeClosedCleaned.copy(epoch = 7L)
        val failures: List<State> = listOf(
            State.Unavailable(7L, Failure(Reason.BINDING_LOST, "peer died"), retired.cleanup),
            retired.copy(reason = Reason.ROOT_FAILED),
            retired.copy(cleanup = retired.cleanup.copy(rootFailure = IllegalStateException("root failed"))),
            retired.copy(cleanup = retired.cleanup.copy(issues = listOf(Failure(Reason.CLEANUP_FAILED, "close failed")))),
            retired.copy(cleanup = Cleanup(rootFact = RootFact.UNPROVED)),
            retired.copy(cleanup = retired.cleanup.copy(rootState = HostRootLifetime.State.CLEANUP_FAILED)),
        )
        for (failure in failures) {
            val retry = PictureGestureProtectionGate.FocusReleaseRetry()
            retry.awaitRetirement(epoch = 7L)
            assertThat(retry.consume(failure)).isFalse()
            assertThat(retry.consume(retired)).isFalse()
        }
    }

    @Test
    fun focusRetry_cancelledOperationRejectsLateRetirement() {
        val retry = PictureGestureProtectionGate.FocusReleaseRetry()
        retry.awaitRetirement(epoch = 7L)
        retry.cancel()
        assertThat(retry.consume(safeClosedCleaned.copy(epoch = 7L))).isFalse()
    }

    @Test
    fun focusRetry_finalCloseRejectsLateRetirementAndFutureArming() {
        val retry = PictureGestureProtectionGate.FocusReleaseRetry()
        retry.awaitRetirement(epoch = 7L)
        retry.close()
        assertThat(retry.isClosed).isTrue()
        assertThat(retry.consume(safeClosedCleaned.copy(epoch = 7L))).isFalse()
        retry.awaitRetirement(epoch = 8L)
        assertThat(retry.consume(safeClosedCleaned.copy(epoch = 8L))).isFalse()
    }

    @Test
    fun focusRetry_retirementDoesNotConferCurrentFocus() {
        val retry = PictureGestureProtectionGate.FocusReleaseRetry()
        retry.awaitRetirement(epoch = 7L)
        val retired = safeClosedCleaned.copy(epoch = 7L)
        assertThat(retry.consume(retired)).isTrue()
        assertThat(admitWithFocus(hasTrustedGroupFocus = false, controllerState = retired)).isFalse()
        assertThat(retry.consume(retired)).isFalse()
        assertThat(admitWithFocus(hasTrustedGroupFocus = true, controllerState = retired)).isTrue()
    }

    @Test
    fun focusRetry_unarmedTerminalObservationsNeverRetry() {
        val retry = PictureGestureProtectionGate.FocusReleaseRetry()
        assertThat(retry.consume(safeClosedInitial)).isFalse()
        assertThat(retry.consume(safeClosedCleaned)).isFalse()
    }

    // region Gate.derive Tests

    @Test
    fun derive_preferenceOff_isOff() {
        val state = PictureGestureProtectionGate.derive(
            preferenceOn = false,
            hasPictureActivity = true,
            activityResumed = true,
            hasTrustedGroupFocus = true,
            isKeyguardLocked = false,
            isPanelExpanded = false,
            isConfirmShowing = false,
            isEntryReachable = true,
            controllerState = State.Attached(epoch = 1L, effectiveDeadlineMs = 5000L),
            deliverEpoch = 1L,
            inputReady = true,
            entryReady = true,
        )
        assertThat(state).isEqualTo(ProductState.Off)
    }

    @Test
    fun derive_noPictureActivity_isPausedNotProjecting() {
        val state = PictureGestureProtectionGate.derive(
            preferenceOn = true,
            hasPictureActivity = false,
            activityResumed = true,
            hasTrustedGroupFocus = true,
            isKeyguardLocked = false,
            isPanelExpanded = false,
            isConfirmShowing = false,
            isEntryReachable = true,
            controllerState = safeClosedInitial,
            deliverEpoch = null,
            inputReady = false,
            entryReady = false,
        )
        assertThat(state).isEqualTo(ProductState.Paused(PausedReason.NotProjecting))
    }

    @Test
    fun derive_entryUnreachable_isUnavailable() {
        val state = PictureGestureProtectionGate.derive(
            preferenceOn = true,
            hasPictureActivity = true,
            activityResumed = true,
            hasTrustedGroupFocus = true,
            isKeyguardLocked = false,
            isPanelExpanded = false,
            isConfirmShowing = false,
            isEntryReachable = false,
            controllerState = safeClosedCleaned,
            deliverEpoch = null,
            inputReady = false,
            entryReady = false,
        )
        assertThat(state).isEqualTo(ProductState.Unavailable(UnavailableReason.EntryUnreachable))
    }

    @Test
    fun derive_attachedAlone_neverActive_remainsStarting() {
        // State.Attached alone must NEVER yield Active until deliverEpoch, inputReady, and entryReady match
        val stateMissingAll = PictureGestureProtectionGate.derive(
            preferenceOn = true,
            hasPictureActivity = true,
            activityResumed = true,
            hasTrustedGroupFocus = true,
            isKeyguardLocked = false,
            isPanelExpanded = false,
            isConfirmShowing = false,
            isEntryReachable = true,
            controllerState = State.Attached(epoch = 10L, effectiveDeadlineMs = 5000L),
            deliverEpoch = null,
            inputReady = false,
            entryReady = false,
        )
        assertThat(stateMissingAll).isEqualTo(ProductState.Starting)

        val stateMissingInputReady = PictureGestureProtectionGate.derive(
            preferenceOn = true,
            hasPictureActivity = true,
            activityResumed = true,
            hasTrustedGroupFocus = true,
            isKeyguardLocked = false,
            isPanelExpanded = false,
            isConfirmShowing = false,
            isEntryReachable = true,
            controllerState = State.Attached(epoch = 10L, effectiveDeadlineMs = 5000L),
            deliverEpoch = 10L,
            inputReady = false,
            entryReady = true,
        )
        assertThat(stateMissingInputReady).isEqualTo(ProductState.Starting)

        val stateMissingEntryReady = PictureGestureProtectionGate.derive(
            preferenceOn = true,
            hasPictureActivity = true,
            activityResumed = true,
            hasTrustedGroupFocus = true,
            isKeyguardLocked = false,
            isPanelExpanded = false,
            isConfirmShowing = false,
            isEntryReachable = true,
            controllerState = State.Attached(epoch = 10L, effectiveDeadlineMs = 5000L),
            deliverEpoch = 10L,
            inputReady = true,
            entryReady = false,
        )
        assertThat(stateMissingEntryReady).isEqualTo(ProductState.Starting)

        val stateEpochMismatch = PictureGestureProtectionGate.derive(
            preferenceOn = true,
            hasPictureActivity = true,
            activityResumed = true,
            hasTrustedGroupFocus = true,
            isKeyguardLocked = false,
            isPanelExpanded = false,
            isConfirmShowing = false,
            isEntryReachable = true,
            controllerState = State.Attached(epoch = 10L, effectiveDeadlineMs = 5000L),
            deliverEpoch = 9L,
            inputReady = true,
            entryReady = true,
        )
        assertThat(stateEpochMismatch).isEqualTo(ProductState.Starting)
    }

    @Test
    fun derive_allConditionsMet_isActive() {
        val state = PictureGestureProtectionGate.derive(
            preferenceOn = true,
            hasPictureActivity = true,
            activityResumed = true,
            hasTrustedGroupFocus = true,
            isKeyguardLocked = false,
            isPanelExpanded = false,
            isConfirmShowing = false,
            isEntryReachable = true,
            controllerState = State.Attached(epoch = 42L, effectiveDeadlineMs = 5000L),
            deliverEpoch = 42L,
            inputReady = true,
            entryReady = true,
        )
        assertThat(state).isEqualTo(ProductState.Active)
    }

    @Test
    fun derive_panelExpanded_isPausedPanel() {
        val state = PictureGestureProtectionGate.derive(
            preferenceOn = true,
            hasPictureActivity = true,
            activityResumed = true,
            hasTrustedGroupFocus = true,
            isKeyguardLocked = false,
            isPanelExpanded = true,
            isConfirmShowing = false,
            isEntryReachable = true,
            controllerState = safeClosedCleaned,
            deliverEpoch = null,
            inputReady = false,
            entryReady = false,
        )
        assertThat(state).isEqualTo(ProductState.Paused(PausedReason.Panel))
    }

    @Test
    fun derive_confirmShowing_isPausedConfirm() {
        val state = PictureGestureProtectionGate.derive(
            preferenceOn = true,
            hasPictureActivity = true,
            activityResumed = true,
            hasTrustedGroupFocus = true,
            isKeyguardLocked = false,
            isPanelExpanded = false,
            isConfirmShowing = true,
            isEntryReachable = true,
            controllerState = safeClosedCleaned,
            deliverEpoch = null,
            inputReady = false,
            entryReady = false,
        )
        assertThat(state).isEqualTo(ProductState.Paused(PausedReason.Confirm))
    }

    @Test
    fun derive_keyguardLocked_isPausedKeyguard() {
        val state = PictureGestureProtectionGate.derive(
            preferenceOn = true,
            hasPictureActivity = true,
            activityResumed = true,
            hasTrustedGroupFocus = true,
            isKeyguardLocked = true,
            isPanelExpanded = false,
            isConfirmShowing = false,
            isEntryReachable = true,
            controllerState = safeClosedCleaned,
            deliverEpoch = null,
            inputReady = false,
            entryReady = false,
        )
        assertThat(state).isEqualTo(ProductState.Paused(PausedReason.Keyguard))
    }

    @Test
    fun derive_notResumed_isPausedNotResumed() {
        val state = PictureGestureProtectionGate.derive(
            preferenceOn = true,
            hasPictureActivity = true,
            activityResumed = false,
            hasTrustedGroupFocus = true,
            isKeyguardLocked = false,
            isPanelExpanded = false,
            isConfirmShowing = false,
            isEntryReachable = true,
            controllerState = safeClosedCleaned,
            deliverEpoch = null,
            inputReady = false,
            entryReady = false,
        )
        assertThat(state).isEqualTo(ProductState.Paused(PausedReason.NotResumed))
    }

    @Test
    fun derive_rootNotGoneWhenClosing_isPausedReleasePending() {
        val stateQueued = PictureGestureProtectionGate.derive(
            preferenceOn = true,
            hasPictureActivity = true,
            activityResumed = true,
            hasTrustedGroupFocus = true,
            isKeyguardLocked = false,
            isPanelExpanded = false,
            isConfirmShowing = false,
            isEntryReachable = true,
            controllerState = State.Closed(
                epoch = 1L,
                reason = Reason.STOPPED,
                cleanup = Cleanup(rootFact = RootFact.QUEUED),
            ),
            deliverEpoch = null,
            inputReady = false,
            entryReady = false,
        )
        assertThat(stateQueued).isEqualTo(ProductState.Paused(PausedReason.ReleasePending))
    }

    @Test
    fun contractUnsupportedIsNotSdkTooOld_andStartingStillGatesFreshInput() {
        val reasons = listOf(
            Reason.PERMISSION_REQUIRED to UnavailableReason.PermissionRequired,
            Reason.UNSUPPORTED_SDK to UnavailableReason.UnsupportedSdk,
            Reason.UNSUPPORTED_CONTRACT to UnavailableReason.ContractUnsupported,
            Reason.MANAGER_UNAVAILABLE to UnavailableReason.ManagerUnavailable,
            Reason.WRONG_SHIZUKU_UID to UnavailableReason.WrongShizukuUid,
            Reason.ROOT_FAILED to UnavailableReason.RootFailed,
            Reason.OPEN_FAILED to UnavailableReason.RootFailed,
            Reason.SESSION_UNAVAILABLE to UnavailableReason.RootFailed,
            Reason.ARM_FAILED to UnavailableReason.RootFailed,
            Reason.BINDING_LOST to UnavailableReason.BindingLost,
            Reason.BINDING_FAILED to UnavailableReason.BindingLost,
            Reason.RECONNECTED to UnavailableReason.BindingLost,
            Reason.INVALID_PEER to UnavailableReason.BindingLost,
            Reason.CLEANUP_FAILED to UnavailableReason.CleanupFailed,
            Reason.POST_REJECTED to UnavailableReason.Other,
        )

        for ((reason, expected) in reasons) {
            val state = PictureGestureProtectionGate.derive(
                preferenceOn = true,
                hasPictureActivity = true,
                activityResumed = true,
                hasTrustedGroupFocus = true,
                isKeyguardLocked = false,
                isPanelExpanded = false,
                isConfirmShowing = false,
                isEntryReachable = true,
                controllerState = State.Unavailable(
                    epoch = 1L,
                    failure = Failure(reason, "detail"),
                    cleanup = Cleanup(rootFact = RootFact.ABSENT),
                ),
                deliverEpoch = null,
                inputReady = false,
                entryReady = false,
            )
            assertThat(state).isEqualTo(ProductState.Unavailable(expected))
        }
        assertThat(PictureGestureProtectionGate.statusStringRes(
            ProductState.Unavailable(UnavailableReason.ContractUnsupported),
        )).isEqualTo(me.trinitrix.mirax.R.string.status_prevent_gesture_exit_contract_unsupported)
        assertThat(PictureGestureProtectionGate.statusStringRes(
            ProductState.Unavailable(UnavailableReason.UnsupportedSdk),
        )).isEqualTo(me.trinitrix.mirax.R.string.status_prevent_gesture_exit_unsupported_sdk)
        assertThat(PictureGestureProtectionGate.statusSignature(
            ProductState.Unavailable(UnavailableReason.ContractUnsupported),
        )).isEqualTo("unavailable:ContractUnsupported")
        // Same-activation Starting still waits: only Active admits fresh interactive picture.
        assertThat(PictureGestureProtectionGate.admitsInteractivePicture(ProductState.Starting)).isFalse()
        assertThat(PictureGestureProtectionGate.admitsInteractivePicture(ProductState.Paused(PausedReason.Panel))).isFalse()
        assertThat(PictureGestureProtectionGate.admitsInteractivePicture(ProductState.Paused(PausedReason.Confirm))).isFalse()
        assertThat(PictureGestureProtectionGate.admitsInteractivePicture(ProductState.Active)).isTrue()
        assertThat(PictureGestureProtectionGate.admitsInteractivePicture(ProductState.Off)).isTrue()
        // Off/unsupported keep the ADR0006 fallback path instead of trapping input.
        assertThat(PictureGestureProtectionGate.admitsInteractivePicture(
            ProductState.Unavailable(UnavailableReason.ContractUnsupported),
        )).isTrue()
        assertThat(PictureGestureProtectionGate.admitsInteractivePicture(
            ProductState.Unavailable(UnavailableReason.UnsupportedSdk),
        )).isTrue()
    }

    @Test
    fun collapseShowsWaitingUntilSameActivationReadiness_thenReadyPicture() {
        fun presentation(state: ProductState, coordinatorInitialized: Boolean = true) =
            PictureGestureProtectionGate.picturePresentation(
                showPicture = true,
                panelExpanded = false,
                preventGestureExit = true,
                coordinatorInitialized = coordinatorInitialized,
                transitionPending = false,
                state = state,
            )
        // Collapsed panel while protection reacquires: Starting waits visibly, not as usable picture.
        assertThat(presentation(ProductState.Starting))
            .isEqualTo(PictureGestureProtectionGate.PicturePresentation.WAITING)
        // Same-activation readiness returns: Active renders the ready picture again.
        assertThat(presentation(ProductState.Active))
            .isEqualTo(PictureGestureProtectionGate.PicturePresentation.READY)
        // Expanded panel with settled release uses normal rendering, never the waiting cover.
        assertThat(PictureGestureProtectionGate.picturePresentation(
            showPicture = true, panelExpanded = true, preventGestureExit = true,
            coordinatorInitialized = true, transitionPending = false, state = ProductState.Starting,
        )).isEqualTo(PictureGestureProtectionGate.PicturePresentation.READY)
        // Release still pending waits, whether or not the logical panel is already expanded.
        for (panelExpanded in listOf(false, true)) {
            assertThat(PictureGestureProtectionGate.picturePresentation(
                showPicture = true, panelExpanded = panelExpanded, preventGestureExit = true,
                coordinatorInitialized = true, transitionPending = true, state = ProductState.Active,
            )).isEqualTo(PictureGestureProtectionGate.PicturePresentation.WAITING)
        }
        // Off and known Unavailable never trap: usable fallback, no waiting cover.
        assertThat(presentation(ProductState.Off)).isEqualTo(PictureGestureProtectionGate.PicturePresentation.READY)
        assertThat(presentation(ProductState.Unavailable(UnavailableReason.ContractUnsupported)))
            .isEqualTo(PictureGestureProtectionGate.PicturePresentation.READY)
        // Cleanup failure is distinct unsettled: never forwarded as settled picture.
        assertThat(presentation(ProductState.Unavailable(UnavailableReason.CleanupFailed)))
            .isEqualTo(PictureGestureProtectionGate.PicturePresentation.WAITING)
        // PGE requested but coordinator uninitialized is not a readiness proof: wait visibly.
        assertThat(presentation(ProductState.Active, coordinatorInitialized = false))
            .isEqualTo(PictureGestureProtectionGate.PicturePresentation.WAITING)
    }

    @Test
    fun pendingReleaseStillPendingWaitsEvenWhenPanelLogicallyExpanded() {
        fun presentation(
            panelExpanded: Boolean,
            transitionPending: Boolean,
            coordinatorInitialized: Boolean = true,
            state: ProductState = ProductState.Active,
            showPicture: Boolean = true,
            preventGestureExit: Boolean = true,
        ) = PictureGestureProtectionGate.picturePresentation(
            showPicture = showPicture,
            panelExpanded = panelExpanded,
            preventGestureExit = preventGestureExit,
            coordinatorInitialized = coordinatorInitialized,
            transitionPending = transitionPending,
            state = state,
        )
        // PGE On + projecting + opening controls with release still pending must WAIT,
        // even if logical panel expanded but not yet shown.
        assertThat(presentation(panelExpanded = false, transitionPending = true))
            .isEqualTo(PictureGestureProtectionGate.PicturePresentation.WAITING)
        assertThat(presentation(panelExpanded = true, transitionPending = true))
            .isEqualTo(PictureGestureProtectionGate.PicturePresentation.WAITING)
        // PGE requested + coordinator not initialized must WAIT whenever displaying picture.
        assertThat(presentation(panelExpanded = true, transitionPending = false, coordinatorInitialized = false))
            .isEqualTo(PictureGestureProtectionGate.PicturePresentation.WAITING)
        assertThat(presentation(panelExpanded = false, transitionPending = true, coordinatorInitialized = false))
            .isEqualTo(PictureGestureProtectionGate.PicturePresentation.WAITING)
        assertThat(presentation(panelExpanded = true, transitionPending = true, coordinatorInitialized = false))
            .isEqualTo(PictureGestureProtectionGate.PicturePresentation.WAITING)
        // After controls own the surface, expanded panel uses normal rendering.
        assertThat(presentation(panelExpanded = true, transitionPending = false))
            .isEqualTo(PictureGestureProtectionGate.PicturePresentation.READY)
        // Off/not projecting retain existing non-protection path.
        assertThat(presentation(panelExpanded = false, transitionPending = true, preventGestureExit = false))
            .isEqualTo(PictureGestureProtectionGate.PicturePresentation.READY)
        assertThat(presentation(panelExpanded = false, transitionPending = true, showPicture = false))
            .isEqualTo(PictureGestureProtectionGate.PicturePresentation.READY)
    }

    @Test
    fun collapsePendingReleaseThenFailureKeepsLocalEscapeBeforeFreshActivation() {
        // Actual public state/presentation sequence for collapse with pending begin/release or failure.
        val pending = PictureGestureProtectionGate.derive(
            preferenceOn = true,
            hasPictureActivity = true,
            activityResumed = true,
            hasTrustedGroupFocus = true,
            isKeyguardLocked = false,
            isPanelExpanded = false,
            isConfirmShowing = false,
            isEntryReachable = true,
            controllerState = State.Closed(
                epoch = 7L,
                reason = Reason.STOPPED,
                cleanup = Cleanup(rootFact = RootFact.QUEUED),
            ),
            deliverEpoch = null,
            inputReady = false,
            entryReady = false,
        )
        assertThat(pending).isEqualTo(ProductState.Paused(PausedReason.ReleasePending))
        assertThat(PictureGestureProtectionGate.picturePresentation(
            showPicture = true, panelExpanded = false, preventGestureExit = true,
            coordinatorInitialized = true, transitionPending = true, state = pending,
        )).isEqualTo(PictureGestureProtectionGate.PicturePresentation.WAITING)
        val failed = PictureGestureProtectionGate.derive(
            preferenceOn = true,
            hasPictureActivity = true,
            activityResumed = true,
            hasTrustedGroupFocus = true,
            isKeyguardLocked = false,
            isPanelExpanded = false,
            isConfirmShowing = false,
            isEntryReachable = true,
            controllerState = State.Closed(
                epoch = 7L,
                reason = Reason.STOPPED,
                cleanup = Cleanup(
                    rootFact = RootFact.OBSERVED,
                    rootState = HostRootLifetime.State.CLEANUP_FAILED,
                ),
            ),
            deliverEpoch = null,
            inputReady = false,
            entryReady = false,
        )
        assertThat(failed).isEqualTo(ProductState.Unavailable(UnavailableReason.CleanupFailed))
        assertThat(PictureGestureProtectionGate.picturePresentation(
            showPicture = true, panelExpanded = false, preventGestureExit = true,
            coordinatorInitialized = true, transitionPending = false, state = failed,
        )).isEqualTo(PictureGestureProtectionGate.PicturePresentation.WAITING)
    }

    @Test
    fun waitingTransitionDropsHeldContactAndAdmitsOnlyFreshDown() {
        // First fresh input vs held contact, via the existing non-mock EventFence/contact seam.
        val fence = PictureGestureProtectionGate.EventFence(
            activeAdmissionToken = 100L,
            activeEpoch = 5L,
            activeGeometryGeneration = 1L,
            activeChannel = channelOne,
        )
        val contacts = PictureContactState(maxTouchSlots = 1, inputGeneration = channelOne.generation)
        assertThat(fence.checkTouch(
            100L, 5L, 1L, channelOne, 1000L, true, false, false,
        )).isEqualTo(TouchFenceResult.ADMIT)
        contacts.beginGesture()
        contacts.touchDown(pointerId = 0, insidePicture = true)
        assertThat(contacts.touchSlot(0)).isEqualTo(0)
        // Waiting transition drops the held contact; MOVE for it never revives.
        fence.stampDownTimeFence(5000L)
        contacts.endAll()
        assertThat(fence.checkTouch(
            100L, 5L, 1L, channelOne, 1000L, false, false, false,
        )).isEqualTo(TouchFenceResult.REJECT_STRAY_STREAM)
        assertThat(contacts.touchSlot(0)).isNull()
        // First fresh DOWN after waiting is admitted, with a reusable slot.
        contacts.beginGesture()
        assertThat(fence.checkTouch(
            100L, 5L, 1L, channelOne, 5001L, true, false, false,
        )).isEqualTo(TouchFenceResult.ADMIT)
        contacts.touchDown(pointerId = 0, insidePicture = true)
        assertThat(contacts.touchSlot(0)).isEqualTo(0)
    }

    @Test
    fun derive_cleanupFailedInCleanup_isUnavailableCleanupFailed() {
        val stateObservedCleanupFailed = PictureGestureProtectionGate.derive(
            preferenceOn = true,
            hasPictureActivity = true,
            activityResumed = true,
            hasTrustedGroupFocus = true,
            isKeyguardLocked = false,
            isPanelExpanded = false,
            isConfirmShowing = false,
            isEntryReachable = true,
            controllerState = State.Closed(
                epoch = 1L,
                reason = Reason.STOPPED,
                cleanup = Cleanup(
                    rootFact = RootFact.OBSERVED,
                    rootState = HostRootLifetime.State.CLEANUP_FAILED,
                ),
            ),
            deliverEpoch = null,
            inputReady = false,
            entryReady = false,
        )
        assertThat(stateObservedCleanupFailed).isEqualTo(ProductState.Unavailable(UnavailableReason.CleanupFailed))

        val stateRootFailure = PictureGestureProtectionGate.derive(
            preferenceOn = true,
            hasPictureActivity = true,
            activityResumed = true,
            hasTrustedGroupFocus = true,
            isKeyguardLocked = false,
            isPanelExpanded = false,
            isConfirmShowing = false,
            isEntryReachable = true,
            controllerState = State.Closed(
                epoch = 1L,
                reason = Reason.STOPPED,
                cleanup = Cleanup(
                    rootFact = RootFact.OBSERVED,
                    rootState = HostRootLifetime.State.CLOSED,
                    rootFailure = IllegalStateException("Root die failed"),
                ),
            ),
            deliverEpoch = null,
            inputReady = false,
            entryReady = false,
        )
        assertThat(stateRootFailure).isEqualTo(ProductState.Unavailable(UnavailableReason.CleanupFailed))
    }

    // endregion

    // region Gate.shouldAdmit Tests

    @Test
    fun shouldAdmit_acceptsWhenInitialSafeState() {
        val admit = PictureGestureProtectionGate.shouldAdmit(
            want = true,
            hasPictureActivity = true,
            activityResumed = true,
            hasTrustedGroupFocus = true,
            isKeyguardLocked = false,
            isPanelExpanded = false,
            isConfirmShowing = false,
            isEntryReachable = true,
            controllerState = safeClosedInitial,
        )
        assertThat(admit).isTrue()
    }

    @Test
    fun shouldAdmit_acceptsWhenObservedAndClosed() {
        val admit = PictureGestureProtectionGate.shouldAdmit(
            want = true,
            hasPictureActivity = true,
            activityResumed = true,
            hasTrustedGroupFocus = true,
            isKeyguardLocked = false,
            isPanelExpanded = false,
            isConfirmShowing = false,
            isEntryReachable = true,
            controllerState = safeClosedCleaned,
        )
        assertThat(admit).isTrue()
    }

    @Test
    fun shouldAdmit_rejectsWhenOldRootNotGone() {
        val stateQueued = State.Closed(
            epoch = 1L,
            reason = Reason.STOPPED,
            cleanup = Cleanup(rootFact = RootFact.QUEUED),
        )
        assertThat(PictureGestureProtectionGate.shouldAdmit(
            want = true,
            hasPictureActivity = true,
            activityResumed = true,
            hasTrustedGroupFocus = true,
            isKeyguardLocked = false,
            isPanelExpanded = false,
            isConfirmShowing = false,
            isEntryReachable = true,
            controllerState = stateQueued,
        )).isFalse()

        val stateCleanupFailed = State.Closed(
            epoch = 1L,
            reason = Reason.STOPPED,
            cleanup = Cleanup(rootFact = RootFact.OBSERVED, rootState = HostRootLifetime.State.CLEANUP_FAILED),
        )
        assertThat(PictureGestureProtectionGate.shouldAdmit(
            want = true,
            hasPictureActivity = true,
            activityResumed = true,
            hasTrustedGroupFocus = true,
            isKeyguardLocked = false,
            isPanelExpanded = false,
            isConfirmShowing = false,
            isEntryReachable = true,
            controllerState = stateCleanupFailed,
        )).isFalse()
    }

    @Test
    fun shouldAdmit_rejectsWhenStartingOrAttached() {
        val startingState = State.Starting(epoch = 1L, stage = GestureProtectionController.Stage.PREFLIGHT, effectiveDeadlineMs = null)
        assertThat(PictureGestureProtectionGate.shouldAdmit(
            want = true,
            hasPictureActivity = true,
            activityResumed = true,
            hasTrustedGroupFocus = true,
            isKeyguardLocked = false,
            isPanelExpanded = false,
            isConfirmShowing = false,
            isEntryReachable = true,
            controllerState = startingState,
        )).isFalse()

        val attachedState = State.Attached(epoch = 1L, effectiveDeadlineMs = 5000L)
        assertThat(PictureGestureProtectionGate.shouldAdmit(
            want = true,
            hasPictureActivity = true,
            activityResumed = true,
            hasTrustedGroupFocus = true,
            isKeyguardLocked = false,
            isPanelExpanded = false,
            isConfirmShowing = false,
            isEntryReachable = true,
            controllerState = attachedState,
        )).isFalse()
    }

    @Test
    fun shouldAdmit_rejectsWhenPreconditionsUnmet() {
        val base = { want: Boolean, resumed: Boolean, locked: Boolean, panel: Boolean, confirm: Boolean, reachable: Boolean ->
            PictureGestureProtectionGate.shouldAdmit(
                want = want,
                hasPictureActivity = true,
                activityResumed = resumed,
                hasTrustedGroupFocus = true,
                isKeyguardLocked = locked,
                isPanelExpanded = panel,
                isConfirmShowing = confirm,
                isEntryReachable = reachable,
                controllerState = safeClosedInitial,
            )
        }
        assertThat(base(false, true, false, false, false, true)).isFalse() // want = false
        assertThat(base(true, false, false, false, false, true)).isFalse() // not resumed
        assertThat(base(true, true, true, false, false, true)).isFalse()  // keyguard locked
        assertThat(base(true, true, false, true, false, true)).isFalse()  // panel expanded
        assertThat(base(true, true, false, false, true, true)).isFalse()  // confirm showing
        assertThat(base(true, true, false, false, false, false)).isFalse() // entry unreachable
    }

    // endregion

    @Test
    fun queuedSample_closedOrUnavailableSameEpoch_releasesOnlyMatchingAdmission() {
        val closed = safeClosedCleaned.copy(epoch = 7L)
        val unavailable = State.Unavailable(
            epoch = 7L,
            failure = Failure(Reason.ROOT_FAILED, "test"),
            cleanup = Cleanup(rootFact = RootFact.ABSENT, managedRetirementProven = true),
        )
        for (terminal in listOf(closed, unavailable)) {
            val fence = PictureGestureProtectionGate.EventFence(
                activeAdmissionToken = 100L,
                activeEpoch = 7L,
                activeGeometryGeneration = 1L,
                activeChannel = channelOne,
            )
            val contacts = PictureContactState(1, inputGeneration = channelOne.generation)
            fun touch(action: Int, downTime: Long = 1000L): TouchFenceResult = fence.checkTouch(
                100L, 7L, 1L, channelOne, downTime,
                action == MotionEvent.ACTION_DOWN,
                PictureGestureProtectionGate.isStreamCancel(action),
                action == MotionEvent.ACTION_UP,
            )
            fun hover(uptime: Long = 1001L): HoverFenceResult =
                fence.checkHover(100L, 7L, 1L, channelOne, uptime)

            assertThat(touch(MotionEvent.ACTION_DOWN)).isEqualTo(TouchFenceResult.ADMIT)
            contacts.beginGesture()
            contacts.touchDown(pointerId = 0, insidePicture = true)
            assertThat(contacts.touchSlot(0)).isEqualTo(0)
            assertThat(hover()).isEqualTo(HoverFenceResult.ADMIT)
            var releaseCount = 0
            val disposition = PictureGestureProtectionGate.queuedSampleDisposition(
                admissionMatches = true,
                admissionEpoch = 7L,
                deliverEpoch = 7L,
                terminalState = terminal,
                releaseAdmission = {
                    releaseCount++
                    fence.invalidateAdmission()
                    contacts.endAll()
                },
            )
            assertThat(disposition).isEqualTo(QueuedSampleDisposition.RELEASE)
            assertThat(releaseCount).isEqualTo(1)
            assertThat(contacts.touchSlot(0)).isNull()
            assertThat(touch(MotionEvent.ACTION_DOWN)).isEqualTo(TouchFenceResult.REJECT_STALE_ADMISSION)
            assertThat(hover()).isEqualTo(HoverFenceResult.REJECT_STALE_ADMISSION)
        }
    }

    @Test
    fun queuedSample_mismatchedOrStaleTerminal_doesNotReleaseNewerOwner() {
        val fence = PictureGestureProtectionGate.EventFence(
            activeAdmissionToken = 200L,
            activeEpoch = 8L,
            activeGeometryGeneration = 1L,
            activeChannel = channelOne,
        )
        var releaseCount = 0
        for (case in listOf(
            Triple(false, 8L, safeClosedCleaned.copy(epoch = 8L)),
            Triple(true, 8L, safeClosedCleaned.copy(epoch = 7L)),
            Triple(true, 7L, safeClosedCleaned.copy(epoch = 8L)),
        )) {
            val disposition = PictureGestureProtectionGate.queuedSampleDisposition(
                admissionMatches = case.first,
                admissionEpoch = 8L,
                deliverEpoch = case.second,
                terminalState = case.third,
                releaseAdmission = { releaseCount++ },
            )
            assertThat(disposition).isEqualTo(QueuedSampleDisposition.DROP)
        }
        assertThat(releaseCount).isEqualTo(0)
        assertThat(fence.activeAdmissionToken).isEqualTo(200L)
        assertThat(fence.activeEpoch).isEqualTo(8L)
    }

    @Test
    fun queuedSample_nonTerminalStates_preserveDeliveryAndCancel() {
        val states = listOf(
            GestureProtectionController.State.Starting(7L, GestureProtectionController.Stage.OPENING, null),
            GestureProtectionController.State.Starting(7L, GestureProtectionController.Stage.ARMING, null),
            GestureProtectionController.State.Starting(7L, GestureProtectionController.Stage.ROOT, null),
            State.Attached(epoch = 7L, effectiveDeadlineMs = 5000L),
        )
        for (state in states) {
            val fence = PictureGestureProtectionGate.EventFence(
                activeAdmissionToken = 100L,
                activeEpoch = 7L,
                activeGeometryGeneration = 1L,
                activeChannel = channelOne,
            )
            var releaseCount = 0
            val disposition = PictureGestureProtectionGate.queuedSampleDisposition(
                admissionMatches = true,
                admissionEpoch = 7L,
                deliverEpoch = 7L,
                terminalState = state,
                releaseAdmission = { releaseCount++ },
            )
            assertThat(disposition).isEqualTo(QueuedSampleDisposition.DELIVER)
            assertThat(releaseCount).isEqualTo(0)
            assertThat(fence.checkTouch(
                100L, 7L, 1L, channelOne, 1000L, true, false, false,
            )).isEqualTo(TouchFenceResult.ADMIT)
            assertThat(fence.checkTouch(
                100L, 7L, 1L, channelOne, 1000L, false, true, false,
            )).isEqualTo(TouchFenceResult.ADMIT)
            assertThat(fence.checkTouch(
                100L, 7L, 1L, channelOne, 1000L, false, false, false,
            )).isEqualTo(TouchFenceResult.REJECT_STRAY_STREAM)
            assertThat(fence.checkTouch(
                100L, 7L, 1L, channelOne, 2000L, true, false, false,
            )).isEqualTo(TouchFenceResult.ADMIT)
            assertThat(fence.checkHover(100L, 7L, 1L, channelOne, 2001L))
                .isEqualTo(HoverFenceResult.ADMIT)
        }
    }

    // region EventFence Tests

    /** Source-shared adapter; flags remain scenario metadata, not whole-stream cancellation. */
    @Suppress("UNUSED_PARAMETER")
    private fun checkRootTouch(
        fence: PictureGestureProtectionGate.EventFence,
        actionMasked: Int,
        flags: Int = 0,
        downTime: Long = 1000L,
    ): TouchFenceResult = fence.checkTouch(
        admissionToken = 100L,
        epoch = 5L,
        geometryGeneration = 1L,
        channel = channelOne,
        eventDownTime = downTime,
        isActionDown = actionMasked == MotionEvent.ACTION_DOWN,
        isActionCancel = PictureGestureProtectionGate.isStreamCancel(actionMasked),
        isActionUp = actionMasked == MotionEvent.ACTION_UP,
    )

    /** Exercises the real fence and contact owner without constructing Android MotionEvents. */
    private fun assertTwoContactSequence(pointerUpFlags: Int) {
        val fence = PictureGestureProtectionGate.EventFence(
            activeAdmissionToken = 100L,
            activeEpoch = 5L,
            activeGeometryGeneration = 1L,
            activeChannel = channelOne,
        )
        val contacts = PictureContactState(maxTouchSlots = 2)
        assertThat(checkRootTouch(fence, MotionEvent.ACTION_DOWN)).isEqualTo(TouchFenceResult.ADMIT)
        contacts.touchDown(pointerId = 7, insidePicture = true)
        assertThat(checkRootTouch(fence, MotionEvent.ACTION_POINTER_DOWN)).isEqualTo(TouchFenceResult.ADMIT)
        contacts.touchDown(pointerId = 8, insidePicture = true)

        assertThat(checkRootTouch(fence, MotionEvent.ACTION_POINTER_UP, flags = pointerUpFlags))
            .isEqualTo(TouchFenceResult.ADMIT)
        contacts.touchUp(pointerId = 7)
        assertThat(contacts.touchSlot(pointerId = 7)).isNull()
        assertThat(contacts.touchSlot(pointerId = 8)).isEqualTo(1)

        assertThat(checkRootTouch(fence, MotionEvent.ACTION_MOVE)).isEqualTo(TouchFenceResult.ADMIT)
        assertThat(contacts.touchMove(pointerId = 8, insidePicture = true, localX = 20f, localY = 30f))
            .isEqualTo(1)
        assertThat(checkRootTouch(fence, MotionEvent.ACTION_UP)).isEqualTo(TouchFenceResult.ADMIT)
        contacts.touchUp(pointerId = 8)
        assertThat(contacts.touchSlot(pointerId = 8)).isNull()
        assertThat(checkRootTouch(fence, MotionEvent.ACTION_MOVE)).isEqualTo(TouchFenceResult.REJECT_STRAY_STREAM)
    }

    @Test
    fun touchFence_canceledPointerUp_preservesRemainingContactThroughMoveAndUp() {
        assertTwoContactSequence(pointerUpFlags = MotionEvent.FLAG_CANCELED)
    }

    @Test
    fun touchFence_ordinaryPointerUp_preservesRemainingContactThroughMoveAndUp() {
        assertTwoContactSequence(pointerUpFlags = 0)
    }

    @Test
    fun touchFence_actualCancel_flaggedOrUnflagged_requiresFreshDown() {
        for (flags in listOf(0, MotionEvent.FLAG_CANCELED)) {
            val fence = PictureGestureProtectionGate.EventFence(
                activeAdmissionToken = 100L,
                activeEpoch = 5L,
                activeGeometryGeneration = 1L,
                activeChannel = channelOne,
            )
            assertThat(checkRootTouch(fence, MotionEvent.ACTION_DOWN)).isEqualTo(TouchFenceResult.ADMIT)
            assertThat(checkRootTouch(fence, MotionEvent.ACTION_POINTER_DOWN)).isEqualTo(TouchFenceResult.ADMIT)
            assertThat(checkRootTouch(fence, MotionEvent.ACTION_CANCEL, flags = flags)).isEqualTo(TouchFenceResult.ADMIT)
            assertThat(checkRootTouch(fence, MotionEvent.ACTION_MOVE)).isEqualTo(TouchFenceResult.REJECT_STRAY_STREAM)
            assertThat(checkRootTouch(fence, MotionEvent.ACTION_UP)).isEqualTo(TouchFenceResult.REJECT_STRAY_STREAM)
            assertThat(checkRootTouch(fence, MotionEvent.ACTION_DOWN, downTime = 2000L))
                .isEqualTo(TouchFenceResult.ADMIT)
            assertThat(checkRootTouch(fence, MotionEvent.ACTION_MOVE, downTime = 2000L))
                .isEqualTo(TouchFenceResult.ADMIT)
        }
    }

    @Test
    fun touchFence_finalActionUp_remainsTerminalUntilFreshDown() {
        val fence = PictureGestureProtectionGate.EventFence(
            activeAdmissionToken = 100L,
            activeEpoch = 5L,
            activeGeometryGeneration = 1L,
            activeChannel = channelOne,
        )
        assertThat(checkRootTouch(fence, MotionEvent.ACTION_DOWN)).isEqualTo(TouchFenceResult.ADMIT)
        assertThat(checkRootTouch(fence, MotionEvent.ACTION_UP)).isEqualTo(TouchFenceResult.ADMIT)
        assertThat(checkRootTouch(fence, MotionEvent.ACTION_MOVE)).isEqualTo(TouchFenceResult.REJECT_STRAY_STREAM)
        assertThat(checkRootTouch(fence, MotionEvent.ACTION_DOWN, downTime = 2000L)).isEqualTo(TouchFenceResult.ADMIT)
    }

    @Test
    fun touchFence_admitsFreshDown() {
        val fence = PictureGestureProtectionGate.EventFence(
            activeAdmissionToken = 100L,
            activeEpoch = 5L,
            activeGeometryGeneration = 1L,
            activeChannel = channelOne,
        )

        val result = fence.checkTouch(
            admissionToken = 100L,
            epoch = 5L,
            geometryGeneration = 1L,
            channel = channelOne,
            eventDownTime = 1000L,
            isActionDown = true,
            isActionCancel = false,
            isActionUp = false,
        )
        assertThat(result).isEqualTo(TouchFenceResult.ADMIT)
    }

    @Test
    fun touchFence_rejectsStaleAdmission() {
        val fence = PictureGestureProtectionGate.EventFence(
            activeAdmissionToken = 100L,
            activeEpoch = 5L,
            activeGeometryGeneration = 1L,
            activeChannel = channelOne,
        )

        assertThat(fence.checkTouch(
            admissionToken = 0L,
            epoch = 5L,
            geometryGeneration = 1L,
            channel = channelOne,
            eventDownTime = 1000L,
            isActionDown = true,
            isActionCancel = false,
            isActionUp = false,
        )).isEqualTo(TouchFenceResult.REJECT_STALE_ADMISSION)

        assertThat(fence.checkTouch(
            admissionToken = 99L,
            epoch = 5L,
            geometryGeneration = 1L,
            channel = channelOne,
            eventDownTime = 1000L,
            isActionDown = true,
            isActionCancel = false,
            isActionUp = false,
        )).isEqualTo(TouchFenceResult.REJECT_STALE_ADMISSION)
    }

    @Test
    fun touchFence_rejectsStaleEpoch() {
        val fence = PictureGestureProtectionGate.EventFence(
            activeAdmissionToken = 100L,
            activeEpoch = 5L,
            activeGeometryGeneration = 1L,
            activeChannel = channelOne,
        )

        assertThat(fence.checkTouch(
            admissionToken = 100L,
            epoch = 0L,
            geometryGeneration = 1L,
            channel = channelOne,
            eventDownTime = 1000L,
            isActionDown = true,
            isActionCancel = false,
            isActionUp = false,
        )).isEqualTo(TouchFenceResult.REJECT_STALE_EPOCH)

        assertThat(fence.checkTouch(
            admissionToken = 100L,
            epoch = 4L,
            geometryGeneration = 1L,
            channel = channelOne,
            eventDownTime = 1000L,
            isActionDown = true,
            isActionCancel = false,
            isActionUp = false,
        )).isEqualTo(TouchFenceResult.REJECT_STALE_EPOCH)
    }

    @Test
    fun touchFence_rejectsGeometryMismatch() {
        val fence = PictureGestureProtectionGate.EventFence(
            activeAdmissionToken = 100L,
            activeEpoch = 5L,
            activeGeometryGeneration = 2L,
            activeChannel = channelOne,
        )

        assertThat(fence.checkTouch(
            admissionToken = 100L,
            epoch = 5L,
            geometryGeneration = 1L,
            channel = channelOne,
            eventDownTime = 1000L,
            isActionDown = true,
            isActionCancel = false,
            isActionUp = false,
        )).isEqualTo(TouchFenceResult.REJECT_GEOMETRY_MISMATCH)
    }

    @Test
    fun touchFence_channelMismatchKeepsOnlyLocalInput() {
        val fence = PictureGestureProtectionGate.EventFence(
            activeAdmissionToken = 100L,
            activeEpoch = 5L,
            activeGeometryGeneration = 1L,
            activeChannel = channelTwo,
        )

        assertThat(fence.checkTouch(
            admissionToken = 100L,
            epoch = 5L,
            geometryGeneration = 1L,
            channel = channelOne,
            eventDownTime = 1000L,
            isActionDown = true,
            isActionCancel = false,
            isActionUp = false,
        )).isEqualTo(TouchFenceResult.LOCAL_ONLY)
    }

    @Test
    fun channelCut_preCutAndSameTickDownStayLocalEvenWithTheNewIdentity() {
        val current = InputIdentity(2L, 2000L)
        val fence = PictureGestureProtectionGate.EventFence(
            activeAdmissionToken = 100L, activeEpoch = 5L, activeGeometryGeneration = 1L,
            activeChannel = channelOne,
        )
        fun sample(action: Int, downTime: Long, receipt: InputIdentity = current) = fence.checkTouch(
            100L, 5L, 1L, receipt, downTime, action == MotionEvent.ACTION_DOWN,
            PictureGestureProtectionGate.isStreamCancel(action), action == MotionEvent.ACTION_UP,
        )
        val contacts = PictureContactState(1, inputGeneration = channelOne.generation)
        contacts.touchDown(0, insidePicture = true)
        contacts.observeInputGeneration(current.generation)
        fence.updateChannel(current)

        for ((downTime, receipt) in listOf(1500L to channelOne, 1999L to current, 2000L to current)) {
            assertThat(sample(MotionEvent.ACTION_DOWN, downTime, receipt)).isEqualTo(TouchFenceResult.LOCAL_ONLY)
            assertThat(sample(MotionEvent.ACTION_MOVE, downTime)).isEqualTo(TouchFenceResult.LOCAL_ONLY)
            val terminal = sample(MotionEvent.ACTION_UP, downTime)
            assertThat(terminal).isEqualTo(TouchFenceResult.LOCAL_ONLY)
            assertThat(terminal.dispatchTouch).isTrue()
        }
        assertThat(sample(MotionEvent.ACTION_MOVE, 2000L)).isEqualTo(TouchFenceResult.REJECT_STRAY_STREAM)
        assertThat(fence.checkHover(100L, 5L, 1L, channelOne, 2001L)).isEqualTo(HoverFenceResult.REJECT_CHANNEL_MISMATCH)
        assertThat(fence.checkHover(100L, 5L, 1L, current, 2000L)).isEqualTo(HoverFenceResult.REJECT_CHANNEL_CUT)
        assertThat(fence.checkHover(100L, 5L, 1L, current, 2001L)).isEqualTo(HoverFenceResult.ADMIT)
        assertThat(sample(MotionEvent.ACTION_DOWN, 2001L)).isEqualTo(TouchFenceResult.ADMIT)
        contacts.beginGesture()
        contacts.touchDown(0, insidePicture = true)
        assertThat(contacts.touchSlot(0)).isEqualTo(0)
    }

    @Test
    fun oldMotionAndTerminalCannotAffectFreshStreamWithTheSameGeneration() {
        val fence = PictureGestureProtectionGate.EventFence(
            activeAdmissionToken = 100L, activeEpoch = 5L, activeGeometryGeneration = 1L,
            activeChannel = channelOne,
        )
        assertThat(checkRootTouch(fence, MotionEvent.ACTION_DOWN, downTime = 2000L)).isEqualTo(TouchFenceResult.ADMIT)
        for (action in listOf(MotionEvent.ACTION_MOVE, MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL)) {
            assertThat(checkRootTouch(fence, action, downTime = 1000L).dispatchTouch).isFalse()
        }
        assertThat(checkRootTouch(fence, MotionEvent.ACTION_MOVE, downTime = 2000L)).isEqualTo(TouchFenceResult.ADMIT)
        assertThat(checkRootTouch(fence, MotionEvent.ACTION_UP, downTime = 2000L)).isEqualTo(TouchFenceResult.ADMIT)
    }

    @Test
    fun handleSplitPolicy_cancelsArmedHandleBeforeSplitAndKeepsSurvivorMove() {
        val gate = PictureGestureProtectionGate
        val canceled = MotionEvent.FLAG_CANCELED
        assertThat(gate.cancelsArmedHandleBeforeSplit(MotionEvent.ACTION_POINTER_DOWN)).isTrue()
        assertThat(gate.cancelsArmedHandleBeforeSplit(MotionEvent.ACTION_DOWN)).isFalse()
        assertThat(gate.cancelsArmedHandleBeforeSplit(MotionEvent.ACTION_MOVE)).isFalse()
        assertThat(gate.isCanceledPointerUp(MotionEvent.ACTION_POINTER_UP, canceled)).isTrue()
        assertThat(gate.isCanceledPointerUp(MotionEvent.ACTION_POINTER_UP, 0)).isFalse()
        assertThat(gate.isCanceledPointerUp(MotionEvent.ACTION_CANCEL, canceled)).isFalse()
        for ((local, other) in listOf(0 to 1, 1 to 0)) {
            assertThat(gate.cancelsHandleContact(MotionEvent.ACTION_MOVE, canceled, other, local)).isFalse()
            assertThat(gate.cancelsHandleContact(MotionEvent.ACTION_UP, canceled, local, local)).isTrue()
            assertThat(gate.cancelsHandleContact(MotionEvent.ACTION_CANCEL, 0, null, local)).isTrue()
            assertThat(gate.cancelsHandleContact(MotionEvent.ACTION_UP, canceled, null, local)).isTrue()
        }
    }

    @Test
    fun touchFence_rejectsDownTimeRegression() {
        val fence = PictureGestureProtectionGate.EventFence(
            activeAdmissionToken = 100L,
            activeEpoch = 5L,
            activeGeometryGeneration = 1L,
            activeChannel = channelOne,
        )

        // First DOWN at 2000L
        assertThat(fence.checkTouch(
            admissionToken = 100L,
            epoch = 5L,
            geometryGeneration = 1L,
            channel = channelOne,
            eventDownTime = 2000L,
            isActionDown = true,
            isActionCancel = false,
            isActionUp = false,
        )).isEqualTo(TouchFenceResult.ADMIT)

        // UP
        fence.checkTouch(
            admissionToken = 100L,
            epoch = 5L,
            geometryGeneration = 1L,
            channel = channelOne,
            eventDownTime = 2000L,
            isActionDown = false,
            isActionCancel = false,
            isActionUp = true,
        )

        // Second DOWN with downTime < 2000L must be rejected
        assertThat(fence.checkTouch(
            admissionToken = 100L,
            epoch = 5L,
            geometryGeneration = 1L,
            channel = channelOne,
            eventDownTime = 1999L,
            isActionDown = true,
            isActionCancel = false,
            isActionUp = false,
        )).isEqualTo(TouchFenceResult.REJECT_DOWN_TIME_ORDER)
    }

    @Test
    fun touchFence_rejectsStrayMoveWithoutPriorDown() {
        val fence = PictureGestureProtectionGate.EventFence(
            activeAdmissionToken = 100L,
            activeEpoch = 5L,
            activeGeometryGeneration = 1L,
            activeChannel = channelOne,
        )

        val result = fence.checkTouch(
            admissionToken = 100L,
            epoch = 5L,
            geometryGeneration = 1L,
            channel = channelOne,
            eventDownTime = 1000L,
            isActionDown = false,
            isActionCancel = false,
            isActionUp = false,
        )
        assertThat(result).isEqualTo(TouchFenceResult.REJECT_STRAY_STREAM)
    }

    @Test
    fun touchFence_admitsMoveAfterDown() {
        val fence = PictureGestureProtectionGate.EventFence(
            activeAdmissionToken = 100L,
            activeEpoch = 5L,
            activeGeometryGeneration = 1L,
            activeChannel = channelOne,
        )

        fence.checkTouch(
            admissionToken = 100L,
            epoch = 5L,
            geometryGeneration = 1L,
            channel = channelOne,
            eventDownTime = 1000L,
            isActionDown = true,
            isActionCancel = false,
            isActionUp = false,
        )

        val moveResult = fence.checkTouch(
            admissionToken = 100L,
            epoch = 5L,
            geometryGeneration = 1L,
            channel = channelOne,
            eventDownTime = 1000L,
            isActionDown = false,
            isActionCancel = false,
            isActionUp = false,
        )
        assertThat(moveResult).isEqualTo(TouchFenceResult.ADMIT)
    }

    @Test
    fun touchFence_cancelOrUpClearsStream() {
        val fence = PictureGestureProtectionGate.EventFence(
            activeAdmissionToken = 100L,
            activeEpoch = 5L,
            activeGeometryGeneration = 1L,
            activeChannel = channelOne,
        )

        // Stream 1: DOWN then CANCEL
        fence.checkTouch(
            admissionToken = 100L,
            epoch = 5L,
            geometryGeneration = 1L,
            channel = channelOne,
            eventDownTime = 1000L,
            isActionDown = true,
            isActionCancel = false,
            isActionUp = false,
        )
        val cancelResult = fence.checkTouch(
            admissionToken = 100L,
            epoch = 5L,
            geometryGeneration = 1L,
            channel = channelOne,
            eventDownTime = 1000L,
            isActionDown = false,
            isActionCancel = true,
            isActionUp = false,
        )
        assertThat(cancelResult).isEqualTo(TouchFenceResult.ADMIT)

        // Subsequent MOVE is rejected
        assertThat(fence.checkTouch(
            admissionToken = 100L,
            epoch = 5L,
            geometryGeneration = 1L,
            channel = channelOne,
            eventDownTime = 1000L,
            isActionDown = false,
            isActionCancel = false,
            isActionUp = false,
        )).isEqualTo(TouchFenceResult.REJECT_STRAY_STREAM)

        // Stream 2: DOWN then UP
        fence.checkTouch(
            admissionToken = 100L,
            epoch = 5L,
            geometryGeneration = 1L,
            channel = channelOne,
            eventDownTime = 2000L,
            isActionDown = true,
            isActionCancel = false,
            isActionUp = false,
        )
        val upResult = fence.checkTouch(
            admissionToken = 100L,
            epoch = 5L,
            geometryGeneration = 1L,
            channel = channelOne,
            eventDownTime = 2000L,
            isActionDown = false,
            isActionCancel = false,
            isActionUp = true,
        )
        assertThat(upResult).isEqualTo(TouchFenceResult.ADMIT)

        // Subsequent MOVE is rejected
        assertThat(fence.checkTouch(
            admissionToken = 100L,
            epoch = 5L,
            geometryGeneration = 1L,
            channel = channelOne,
            eventDownTime = 2000L,
            isActionDown = false,
            isActionCancel = false,
            isActionUp = false,
        )).isEqualTo(TouchFenceResult.REJECT_STRAY_STREAM)
    }

    @Test
    fun touchFence_stampDownTimeFence_rejectsPriorDown() {
        val fence = PictureGestureProtectionGate.EventFence(
            activeAdmissionToken = 100L,
            activeEpoch = 5L,
            activeGeometryGeneration = 1L,
            activeChannel = channelOne,
        )
        fence.stampDownTimeFence(5000L)

        val rejected = fence.checkTouch(
            admissionToken = 100L,
            epoch = 5L,
            geometryGeneration = 1L,
            channel = channelOne,
            eventDownTime = 4999L,
            isActionDown = true,
            isActionCancel = false,
            isActionUp = false,
        )
        assertThat(rejected).isEqualTo(TouchFenceResult.REJECT_DOWN_TIME_ORDER)

        val admitted = fence.checkTouch(
            admissionToken = 100L,
            epoch = 5L,
            geometryGeneration = 1L,
            channel = channelOne,
            eventDownTime = 5001L,
            isActionDown = true,
            isActionCancel = false,
            isActionUp = false,
        )
        assertThat(admitted).isEqualTo(TouchFenceResult.ADMIT)
    }

    @Test
    fun touchFence_updateGeometry_resetsStreamAndRequiresNewDown() {
        val fence = PictureGestureProtectionGate.EventFence(
            activeAdmissionToken = 100L,
            activeEpoch = 5L,
            activeGeometryGeneration = 1L,
            activeChannel = channelOne,
        )
        fence.checkTouch(
            admissionToken = 100L,
            epoch = 5L,
            geometryGeneration = 1L,
            channel = channelOne,
            eventDownTime = 1000L,
            isActionDown = true,
            isActionCancel = false,
            isActionUp = false,
        )

        fence.updateGeometry(2L)

        // Old geometry MOVE rejected
        assertThat(fence.checkTouch(
            admissionToken = 100L,
            epoch = 5L,
            geometryGeneration = 1L,
            channel = channelOne,
            eventDownTime = 1000L,
            isActionDown = false,
            isActionCancel = false,
            isActionUp = false,
        )).isEqualTo(TouchFenceResult.REJECT_GEOMETRY_MISMATCH)

        // New geometry MOVE without DOWN rejected as stray stream
        assertThat(fence.checkTouch(
            admissionToken = 100L,
            epoch = 5L,
            geometryGeneration = 2L,
            channel = channelOne,
            eventDownTime = 1000L,
            isActionDown = false,
            isActionCancel = false,
            isActionUp = false,
        )).isEqualTo(TouchFenceResult.REJECT_STRAY_STREAM)

        // Fresh DOWN with new geometry admitted
        assertThat(fence.checkTouch(
            admissionToken = 100L,
            epoch = 5L,
            geometryGeneration = 2L,
            channel = channelOne,
            eventDownTime = 2000L,
            isActionDown = true,
            isActionCancel = false,
            isActionUp = false,
        )).isEqualTo(TouchFenceResult.ADMIT)
    }

    @Test
    fun hoverFence_admitsWithoutPriorDown() {
        val fence = PictureGestureProtectionGate.EventFence(
            activeAdmissionToken = 100L,
            activeEpoch = 5L,
            activeGeometryGeneration = 1L,
            activeChannel = channelOne,
        )

        val result = fence.checkHover(
            admissionToken = 100L,
            epoch = 5L,
            geometryGeneration = 1L,
            channel = channelOne,
            firstSampleUptimeMs = 1000L,
        )
        assertThat(result).isEqualTo(HoverFenceResult.ADMIT)
    }

    @Test
    fun hoverFence_rejectsStaleAdmissionOrEpoch() {
        val fence = PictureGestureProtectionGate.EventFence(
            activeAdmissionToken = 100L,
            activeEpoch = 5L,
            activeGeometryGeneration = 1L,
            activeChannel = channelOne,
        )

        assertThat(fence.checkHover(
            admissionToken = 0L,
            epoch = 5L,
            geometryGeneration = 1L,
            channel = channelOne,
            firstSampleUptimeMs = 1000L,
        )).isEqualTo(HoverFenceResult.REJECT_STALE_ADMISSION)

        assertThat(fence.checkHover(
            admissionToken = 100L,
            epoch = 4L,
            geometryGeneration = 1L,
            channel = channelOne,
            firstSampleUptimeMs = 1000L,
        )).isEqualTo(HoverFenceResult.REJECT_STALE_EPOCH)

        assertThat(fence.checkHover(
            admissionToken = 100L,
            epoch = 5L,
            geometryGeneration = 2L,
            channel = channelOne,
            firstSampleUptimeMs = 1000L,
        )).isEqualTo(HoverFenceResult.REJECT_GEOMETRY_MISMATCH)

        assertThat(fence.checkHover(
            admissionToken = 100L,
            epoch = 5L,
            geometryGeneration = 1L,
            channel = channelTwo,
            firstSampleUptimeMs = 1000L,
        )).isEqualTo(HoverFenceResult.REJECT_CHANNEL_MISMATCH)
    }

    // endregion

    // region Status Signature Tests

    @Test
    fun statusSignature_deterministic() {
        assertThat(PictureGestureProtectionGate.statusSignature(ProductState.Off)).isEqualTo("off")
        assertThat(PictureGestureProtectionGate.statusSignature(ProductState.Starting)).isEqualTo("starting")
        assertThat(PictureGestureProtectionGate.statusSignature(ProductState.Active)).isEqualTo("active")
        assertThat(PictureGestureProtectionGate.statusSignature(ProductState.Paused(PausedReason.Panel))).isEqualTo("paused:Panel")
        assertThat(PictureGestureProtectionGate.statusSignature(ProductState.Unavailable(UnavailableReason.PermissionRequired)))
            .isEqualTo("unavailable:PermissionRequired")
    }

    // endregion

    private fun fullscreenHost(
        attached: Boolean = true,
        displayId: Int = 0,
        inMultiWindowMode: Boolean = false,
        inPictureInPictureMode: Boolean = false,
        width: Int = 1080,
        height: Int = 2400,
    ): Boolean = PictureGestureProtectionGate.isFullscreenHost(
        attached, displayId, inMultiWindowMode, inPictureInPictureMode, width, height, 1080, 2400,
    )

    @Test
    fun fullscreenGate_deniesForeignPartialOrUnknownHostEvenWithFocus() {
        assertThat(admitWithFocus(fullscreenHost())).isTrue()
        val unsupported = listOf(
            fullscreenHost(displayId = 2),
            fullscreenHost(width = 540),
            fullscreenHost(height = 1200),
            fullscreenHost(width = 0),
            fullscreenHost(attached = false),
            fullscreenHost(inMultiWindowMode = true),
            fullscreenHost(inPictureInPictureMode = true),
        )
        assertThat(unsupported.map { admitWithFocus(it) }).containsExactlyElementsIn(List(unsupported.size) { false })
    }

    @Test
    fun missingSelectedEntryOrConfirmationDeniesAdmission() {
        fun admit(entry: ControlPanelEntry, volume: Boolean, handle: Boolean, confirm: Boolean): Boolean =
            admitWithFocus(
                hasTrustedGroupFocus = true,
                isEntryReachable = PictureGestureProtectionGate.isSelectedEntryOperable(entry, volume, handle, confirm),
            )
        assertThat(admit(ControlPanelEntry.VOLUME_KEYS, volume = false, handle = true, confirm = true)).isFalse()
        assertThat(admit(ControlPanelEntry.FLOATING_BUTTON, volume = true, handle = false, confirm = true)).isFalse()
        assertThat(admit(ControlPanelEntry.FLOATING_BUTTON, volume = false, handle = true, confirm = false)).isFalse()
        assertThat(admit(ControlPanelEntry.VOLUME_KEYS, volume = true, handle = false, confirm = true)).isTrue()
        assertThat(admit(ControlPanelEntry.FLOATING_BUTTON, volume = false, handle = true, confirm = true)).isTrue()
    }

    @Test
    fun handoff_doesNotReplacePredecessorOnOverlapOrWithUnrelatedProof() {
        val previous = MutableStateFlow<State>(safeClosedInitial)
        val successor = MutableStateFlow<State>(safeClosedInitial)
        val handoff = PictureGestureProtectionGate.RetirementHandoff()
        val original = checkNotNull(handoff.reserve(previous))
        assertThat(handoff.reserve(successor)).isNull() // Even before the old start publishes.
        previous.value = State.Attached(1L, 5000L)
        successor.value = safeClosedCleaned // Same local epoch, different controller.
        assertThat(handoff.predecessor(successor)).isSameInstanceAs(original)
        assertThat(admitWithFocus(true, successor.value, predecessorUnresolved = true)).isFalse()

        for (unproved in listOf(
            safeClosedInitial,
            safeClosedCleaned.copy(epoch = 2L),
            safeClosedCleaned.copy(cleanup = Cleanup(rootFact = RootFact.QUEUED)),
            State.Unavailable(1L, Failure(Reason.BINDING_LOST, "peer died"), Cleanup(rootFact = RootFact.UNPROVED)),
            safeClosedCleaned.copy(cleanup = Cleanup(rootFact = RootFact.OBSERVED, rootState = HostRootLifetime.State.CLEANUP_FAILED)),
        )) {
            previous.value = unproved
            assertThat(handoff.reserve(successor)).isNull()
            assertThat(handoff.predecessor(successor)).isSameInstanceAs(original)
        }
    }

    @Test
    fun handoff_allowsNewReservationOnlyAfterExactRetirement() {
        val previous = MutableStateFlow<State>(safeClosedInitial)
        val successor = MutableStateFlow<State>(safeClosedInitial)
        val handoff = PictureGestureProtectionGate.RetirementHandoff()
        val original = checkNotNull(handoff.reserve(previous))
        previous.value = safeClosedCleaned.copy(cleanup = Cleanup(rootFact = RootFact.QUEUED))
        assertThat(handoff.predecessor(successor)).isSameInstanceAs(original)
        previous.value = safeClosedCleaned
        assertThat(handoff.predecessor(successor)).isNull()
        assertThat(handoff.reserve(successor)?.source).isSameInstanceAs(successor)
    }

    @Test
    fun foregroundRetry_survivesCoverAndWaitsForResumeAndExactManagedProof() {
        val rootOnly = safeClosedCleaned.copy(cleanup = safeClosedCleaned.cleanup.copy(managedRetirementProven = false))
        for (resumeEarly in listOf(false, true)) {
            val retry = PictureGestureProtectionGate.FocusReleaseRetry()
            retry.awaitRunningRetirement(State.Attached(1L, 5000L)) // onPause
            retry.onCovered(rootOnly) // Dashboard can cover after the stop was armed.
            assertThat(retry.permitsForeground).isFalse()
            assertThat(retry.isWaiting).isTrue()
            if (resumeEarly) retry.onResumed()
            assertThat(retry.consume(rootOnly)).isFalse()
            assertThat(admitWithFocus(true, rootOnly)).isFalse()
            if (!resumeEarly) {
                assertThat(retry.consume(safeClosedCleaned)).isFalse()
                assertThat(retry.isWaiting).isTrue()
                retry.onResumed()
            }
            assertThat(retry.consume(safeClosedCleaned, foregroundEligible = false)).isFalse()
            assertThat(retry.consume(safeClosedCleaned)).isTrue()
            assertThat(admitWithFocus(true, safeClosedCleaned, isEntryReachable = false)).isFalse()
            assertThat(retry.consume(safeClosedCleaned)).isFalse()
        }
    }

    @Test
    fun cleanupIssueBlocksAdmissionAndDoesNotLookLikeAnOrdinaryReleaseWait() {
        val pending = safeClosedCleaned.copy(cleanup = safeClosedCleaned.cleanup.copy(managedRetirementProven = false))
        val failed = safeClosedCleaned.copy(cleanup = safeClosedCleaned.cleanup.copy(
            issues = listOf(Failure(Reason.CLEANUP_FAILED, "late cleanup issue")),
        ))
        assertThat(deriveWithFocus(true, controllerState = pending)).isEqualTo(ProductState.Paused(PausedReason.ReleasePending))
        assertThat(deriveWithFocus(true, controllerState = failed)).isEqualTo(ProductState.Unavailable(UnavailableReason.CleanupFailed))
        assertThat(admitWithFocus(true, failed)).isFalse()
    }

    @Test
    fun ctrlEnter_pairsOnlyAnActiveDownEvenWhenTheKeyClosesProtection() {
        val press = PictureGestureProtectionGate.CtrlEnterPress()
        for (idle in listOf(ProductState.Off, ProductState.Starting, ProductState.Unavailable(UnavailableReason.HostUnsupported))) {
            assertThat(press.onDown(1, 100L, isRepeat = false, productState = { idle }) {
                error("Idle shortcut opened panel")
            }).isFalse()
        }
        assertThat(press.onDown(1, 100L, isRepeat = true, productState = { ProductState.Active }) {
            error("Unowned repeat opened panel")
        }).isFalse()
        assertThat(press.onUp(1, 100L)).isFalse()

        var state = deriveWithFocus(true)
        assertThat(press.onDown(1, 200L, isRepeat = false, productState = { state }) {
            state = ProductState.Paused(PausedReason.Panel)
            true
        }).isTrue()
        assertThat(press.onDown(1, 200L, isRepeat = true, productState = { state }) {
            error("Owned repeat reopened panel")
        }).isTrue()
        assertThat(press.onUp(2, 200L)).isFalse()
        assertThat(press.onUp(1, 100L)).isFalse()
        assertThat(press.onUp(1, 200L)).isTrue()
        assertThat(press.onUp(1, 200L)).isFalse()
    }

    @Test
    fun shouldKeepStandby_requiresEveryProtectableCondition() {
        assertThat(PictureGestureProtectionGate.shouldKeepStandby(
            preferenceOn = true, hasPictureActivity = true, activityResumed = true,
            isKeyguardLocked = false, hasFullscreenHost = true,
        )).isTrue()
        // Panel expansion or a confirmation dialog stealing decor focus must not discard the standby.
        assertThat(PictureGestureProtectionGate.shouldKeepStandby(
            preferenceOn = true, hasPictureActivity = true, activityResumed = true,
            isKeyguardLocked = false, hasFullscreenHost = true,
        )).isTrue()
        assertThat(PictureGestureProtectionGate.shouldKeepStandby(
            preferenceOn = false, hasPictureActivity = true, activityResumed = true,
            isKeyguardLocked = false, hasFullscreenHost = true,
        )).isFalse()
        assertThat(PictureGestureProtectionGate.shouldKeepStandby(
            preferenceOn = true, hasPictureActivity = false, activityResumed = true,
            isKeyguardLocked = false, hasFullscreenHost = true,
        )).isFalse()
        assertThat(PictureGestureProtectionGate.shouldKeepStandby(
            preferenceOn = true, hasPictureActivity = true, activityResumed = false,
            isKeyguardLocked = false, hasFullscreenHost = true,
        )).isFalse()
        assertThat(PictureGestureProtectionGate.shouldKeepStandby(
            preferenceOn = true, hasPictureActivity = true, activityResumed = true,
            isKeyguardLocked = true, hasFullscreenHost = true,
        )).isFalse()
        assertThat(PictureGestureProtectionGate.shouldKeepStandby(
            preferenceOn = true, hasPictureActivity = true, activityResumed = true,
            isKeyguardLocked = false, hasFullscreenHost = false,
        )).isFalse()
    }
}
