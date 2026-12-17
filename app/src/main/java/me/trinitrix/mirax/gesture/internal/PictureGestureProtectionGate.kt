package me.trinitrix.mirax.gesture.internal

import android.view.MotionEvent
import kotlinx.coroutines.flow.StateFlow
import me.trinitrix.mirax.gesture.HostRootLifetime
import me.trinitrix.mirax.gesture.PictureGestureProtection.PausedReason
import me.trinitrix.mirax.gesture.PictureGestureProtection.ProductState
import me.trinitrix.mirax.gesture.PictureGestureProtection.UnavailableReason
import me.trinitrix.mirax.wfd.UibcTouchChannel.InputIdentity

/**
 * Pure decision and input-fence logic for gesture-exit protection.
 * Runs independently of Android framework types so it can be thoroughly
 * exercised in JVM unit tests.
 */
internal object PictureGestureProtectionGate {

    /**
     * Whether the unarmed standby pair may stay bound while the session is protectable.
     *
     * @param preferenceOn Whether the user enabled gesture-exit prevention.
     * @param hasPictureActivity Whether a picture session is showing.
     * @param activityResumed Whether the picture host is resumed in the foreground.
     * @param isKeyguardLocked Whether the keyguard is currently locked.
     * @param hasFullscreenHost Whether the host occupies the full default display.
     * @return Whether the standby must be kept; false means it must be discarded.
     */
    fun shouldKeepStandby(
        preferenceOn: Boolean,
        hasPictureActivity: Boolean,
        activityResumed: Boolean,
        isKeyguardLocked: Boolean,
        hasFullscreenHost: Boolean,
    ): Boolean = preferenceOn && hasPictureActivity && activityResumed && !isKeyguardLocked && hasFullscreenHost

    /** Shared disposition for a locally queued sample after its cached identity checks. */
    enum class QueuedSampleDisposition {
        DELIVER,
        DROP,
        RELEASE,
    }

    /**
     * Uses the authoritative controller state before forwarding a queued sample.
     * Terminal state releases only the matching admission; all other samples drop
     * without changing another owner's fences.
     */
    fun queuedSampleDisposition(
        admissionMatches: Boolean,
        admissionEpoch: Long,
        deliverEpoch: Long?,
        terminalState: GestureProtectionController.State,
        releaseAdmission: () -> Unit,
    ): QueuedSampleDisposition {
        if (!admissionMatches || admissionEpoch == 0L || admissionEpoch != deliverEpoch) {
            return QueuedSampleDisposition.DROP
        }
        if (terminalState.epoch != admissionEpoch) return QueuedSampleDisposition.DROP
        return if (terminalState is GestureProtectionController.State.Closed ||
            terminalState is GestureProtectionController.State.Unavailable
        ) {
            releaseAdmission()
            QueuedSampleDisposition.RELEASE
        } else {
            QueuedSampleDisposition.DELIVER
        }
    }

    /**
     * Pure state derivation from all current conditions.
     * State.Attached alone never yields Active.
     *
     * @param hasTrustedGroupFocus Current attached fullscreen default-display host focus; unknown is false.
     * @return Product status without inferring focus from receiver readiness.
     */
    fun derive(
        preferenceOn: Boolean,
        hasPictureActivity: Boolean,
        activityResumed: Boolean,
        hasTrustedGroupFocus: Boolean,
        isKeyguardLocked: Boolean,
        isPanelExpanded: Boolean,
        isConfirmShowing: Boolean,
        isEntryReachable: Boolean,
        controllerState: GestureProtectionController.State,
        deliverEpoch: Long?,
        inputReady: Boolean,
        entryReady: Boolean,
        predecessorUnresolved: Boolean = false,
        hasFullscreenHost: Boolean = true,
        predecessorCleanupFailed: Boolean = false,
    ): ProductState {
        if (!preferenceOn) return ProductState.Off
        if (!hasPictureActivity) return ProductState.Paused(PausedReason.NotProjecting)
        if (predecessorCleanupFailed || hasCleanupFailure(controllerState)) {
            return ProductState.Unavailable(UnavailableReason.CleanupFailed)
        }
        if (controllerState is GestureProtectionController.State.Unavailable) {
            return ProductState.Unavailable(mapReason(controllerState.failure.reason))
        }

        if (isPanelExpanded) return ProductState.Paused(PausedReason.Panel)
        if (isConfirmShowing) return ProductState.Paused(PausedReason.Confirm)
        if (isKeyguardLocked) return ProductState.Paused(PausedReason.Keyguard)
        if (!activityResumed) return ProductState.Paused(PausedReason.NotResumed)
        if (!hasTrustedGroupFocus) return ProductState.Paused(PausedReason.NotFocused)
        if (!hasFullscreenHost) return ProductState.Unavailable(UnavailableReason.HostUnsupported)
        if (!isEntryReachable) return ProductState.Unavailable(UnavailableReason.EntryUnreachable)

        if (predecessorUnresolved || controllerState is GestureProtectionController.State.Closed &&
            !GestureActivationState.canRebind(controllerState)
        ) return ProductState.Paused(PausedReason.ReleasePending)

        return when (controllerState) {
            is GestureProtectionController.State.Starting -> ProductState.Starting
            is GestureProtectionController.State.Attached -> {
                if (deliverEpoch == null || deliverEpoch != controllerState.epoch || !inputReady || !entryReady) {
                    ProductState.Starting
                } else {
                    ProductState.Active
                }
            }
            is GestureProtectionController.State.Closed -> ProductState.Starting
            is GestureProtectionController.State.Unavailable ->
                ProductState.Unavailable(mapReason(controllerState.failure.reason))
        }
    }

    /**
     * Whether a start attempt may be admitted.
     * Never admits until the current and any predecessor epoch allow a new bind.
     *
     * @param hasTrustedGroupFocus Current attached fullscreen default-display host focus; unknown is false.
     * @param predecessorUnresolved Whether an exact prior controller still blocks a new bind.
     * @return Whether current admission conditions and prior retirement permit a start.
     */
    fun shouldAdmit(
        want: Boolean,
        hasPictureActivity: Boolean,
        activityResumed: Boolean,
        hasTrustedGroupFocus: Boolean,
        isKeyguardLocked: Boolean,
        isPanelExpanded: Boolean,
        isConfirmShowing: Boolean,
        isEntryReachable: Boolean,
        controllerState: GestureProtectionController.State,
        predecessorUnresolved: Boolean = false,
        retryAfterFailure: Boolean = false,
    ): Boolean {
        if (predecessorUnresolved) return false
        if (!want || !hasPictureActivity || !activityResumed || !hasTrustedGroupFocus) return false
        if (isKeyguardLocked || isPanelExpanded || isConfirmShowing || !isEntryReachable) return false
        if (hasCleanupFailure(controllerState)) return false
        if (!retryAfterFailure && controllerState is GestureProtectionController.State.Unavailable) return false
        return GestureActivationState.canRebind(controllerState)
    }

    private fun hasCleanupFailure(state: GestureProtectionController.State): Boolean {
        val (reason, cleanup) = when (state) {
            is GestureProtectionController.State.Closed -> state.reason to state.cleanup
            is GestureProtectionController.State.Unavailable -> state.failure.reason to state.cleanup
            else -> return false
        }
        return reason == GestureProtectionController.Reason.CLEANUP_FAILED || cleanup.issues.isNotEmpty() ||
            cleanup.rootState == HostRootLifetime.State.CLEANUP_FAILED ||
            (state is GestureProtectionController.State.Closed && cleanup.rootFailure != null)
    }

    fun mapReason(reason: GestureProtectionController.Reason): UnavailableReason =
        when (reason) {
            GestureProtectionController.Reason.PERMISSION_REQUIRED -> UnavailableReason.PermissionRequired
            GestureProtectionController.Reason.UNSUPPORTED_SDK -> UnavailableReason.UnsupportedSdk
            GestureProtectionController.Reason.UNSUPPORTED_CONTRACT -> UnavailableReason.ContractUnsupported
            GestureProtectionController.Reason.MANAGER_UNAVAILABLE -> UnavailableReason.ManagerUnavailable
            GestureProtectionController.Reason.WRONG_SHIZUKU_UID -> UnavailableReason.WrongShizukuUid
            GestureProtectionController.Reason.ROOT_FAILED,
            GestureProtectionController.Reason.OPEN_FAILED,
            GestureProtectionController.Reason.SESSION_UNAVAILABLE,
            GestureProtectionController.Reason.ARM_FAILED -> UnavailableReason.RootFailed
            GestureProtectionController.Reason.BINDING_LOST,
            GestureProtectionController.Reason.BINDING_FAILED,
            GestureProtectionController.Reason.RECONNECTED,
            GestureProtectionController.Reason.INVALID_PEER -> UnavailableReason.BindingLost
            GestureProtectionController.Reason.CLEANUP_FAILED -> UnavailableReason.CleanupFailed
            else -> UnavailableReason.Other
        }

    private fun isOrdinaryStop(state: GestureProtectionController.State.Closed): Boolean =
        state.reason == GestureProtectionController.Reason.STOPPED && !hasCleanupFailure(state) &&
            state.cleanup.rootFact != GestureProtectionController.RootFact.UNPROVED

    /** One MAIN-owned reconsideration for the exact epoch stopped by a foreground change. */
    class FocusReleaseRetry : AutoCloseable {
        private var stoppedEpoch: Long? = null
        private var covered = false

        /** Final coordinator closure makes future focus notifications inert. */
        var isClosed: Boolean = false
            private set

        /** Whether the host has resumed after its last explicit cover. */
        val permitsForeground: Boolean get() = !covered && !isClosed

        /** Whether a matching stopped epoch may still complete this retry. */
        val isWaiting: Boolean get() = stoppedEpoch != null

        /** Keeps the exact stop armed, but does not spend it under the dashboard. */
        fun onCovered(state: GestureProtectionController.State) {
            covered = true
            awaitRunningRetirement(state)
        }

        fun onResumed() {
            covered = false
        }

        /** @param epoch Running epoch explicitly stopped for loss of foreground eligibility. */
        fun awaitRetirement(epoch: Long) {
            if (!isClosed) stoppedEpoch = epoch
        }

        /** Keeps an existing foreground retry across repeated lifecycle callbacks. */
        fun awaitRunningRetirement(state: GestureProtectionController.State) {
            if (state is GestureProtectionController.State.Starting ||
                state is GestureProtectionController.State.Attached
            ) awaitRetirement(state.epoch)
        }

        /** Cancels deferred admission when another lifecycle or control operation supersedes it. */
        fun cancel() {
            stoppedEpoch = null
        }

        /**
         * @param state Current observation from the same controller, never a receiver-focus claim.
         * @param foregroundEligible Whether the same Activity can reconsider now, not while paused.
         * @return True once, only when the matching explicit stop permits a new bind.
         */
        fun consume(state: GestureProtectionController.State, foregroundEligible: Boolean = true): Boolean {
            val epoch = stoppedEpoch ?: return false
            if (state.epoch < epoch) return false
            if (state.epoch > epoch || state is GestureProtectionController.State.Unavailable) {
                cancel()
                return false
            }
            if (state !is GestureProtectionController.State.Closed) return false
            if (!isOrdinaryStop(state)) {
                cancel()
                return false
            }
            if (!permitsForeground || !foregroundEligible || !GestureActivationState.canRebind(state)) return false
            cancel()
            return true
        }

        /** Permanently retires this coordinator's deferred focus admission. */
        override fun close() {
            isClosed = true
            cancel()
        }
    }

    /** The exact controller observation source and epoch, without a controller or Activity reference. */
    class RootEpoch(val source: StateFlow<GestureProtectionController.State>, val epoch: Long) {
        fun inputGone(): Boolean = matches { GestureActivationState.rootInputGone(it) }

        fun canRebind(): Boolean = matches { GestureActivationState.canRebind(it) }

        fun cleanupFailed(): Boolean = matches { hasCleanupFailure(it) }

        private inline fun matches(predicate: (GestureProtectionController.State) -> Boolean): Boolean {
            val state = source.value
            return state.epoch == epoch && predicate(state)
        }
    }

    /** MAIN-owned slot for the single product root path, held from before start through safe rebind. */
    class RetirementHandoff {
        private var held: RootEpoch? = null

        /** Reserves the controller's next monotonic epoch before it can publish or schedule a root. */
        fun reserve(source: StateFlow<GestureProtectionController.State>): RootEpoch? {
            val state = source.value
            if (outstanding() != null || hasCleanupFailure(state) || !GestureActivationState.canRebind(state)) return null
            return RootEpoch(source, state.epoch + 1).also { held = it }
        }

        private fun outstanding(): RootEpoch? {
            val previous = held ?: return null
            if (!previous.canRebind()) return previous
            held = null
            return null
        }

        /** @return The exact other controller's epoch still blocking a new bind. */
        fun predecessor(source: StateFlow<GestureProtectionController.State>): RootEpoch? =
            outstanding()?.takeIf { it.source !== source }

        /** @return Root-only proof source for controls, independent of managed retirement or preference. */
        fun controlProof(source: StateFlow<GestureProtectionController.State>): RootEpoch =
            outstanding() ?: RootEpoch(source, source.value.epoch)

        fun controlsReleased(source: StateFlow<GestureProtectionController.State>): Boolean =
            controlProof(source).inputGone() && GestureActivationState.rootInputGone(source.value)
    }

    /**
     * @param actionMasked MotionEvent action without pointer-index bits.
     * @return True only for whole-gesture cancellation, not a canceled pointer-up.
     */
    fun isStreamCancel(actionMasked: Int): Boolean = actionMasked == MotionEvent.ACTION_CANCEL

    /** A transport cut blocks picture input without orphaning a phone control's real terminal. */
    enum class TouchFenceResult(val dispatchTouch: Boolean = false) {
        ADMIT(true),
        LOCAL_ONLY(true),
        REJECT_STALE_ADMISSION,
        REJECT_STALE_EPOCH,
        REJECT_GEOMETRY_MISMATCH,
        REJECT_DOWN_TIME_ORDER,
        REJECT_STRAY_STREAM,
    }

    /** Decision outcome from checking an incoming hover event against the fences. */
    enum class HoverFenceResult {
        ADMIT,
        REJECT_STALE_ADMISSION,
        REJECT_STALE_EPOCH,
        REJECT_GEOMETRY_MISMATCH,
        REJECT_CHANNEL_MISMATCH,
        REJECT_CHANNEL_CUT,
    }

    /**
     * Event fence guarding against stale epochs, geometry changes, and out-of-order down times.
     */
    class EventFence(
        var activeAdmissionToken: Long = 0L,
        var activeEpoch: Long = 0L,
        var activeGeometryGeneration: Long = 0L,
        var activeChannel: InputIdentity = InputIdentity(0L, -1L),
        var lastAdmittedDownTime: Long = -1L,
    ) {
        private var streamDownTime: Long? = null
        private var streamChannel: InputIdentity? = null

        /**
         * Checks whether an incoming pointer event is admitted.
         *
         * @param admissionToken Token bound to the root window session.
         * @param epoch Epoch of the active controller attachment.
         * @param geometryGeneration Generation stamp of current surface geometry.
         * @param channel UIBC identity captured when the root received the sample.
         * @param eventDownTime MotionEvent.downTime.
         * @param isActionDown True if MotionEvent.ACTION_DOWN.
         * @param isActionCancel True if MotionEvent.ACTION_CANCEL.
         * @param isActionUp True if MotionEvent.ACTION_UP.
         */
        fun checkTouch(
            admissionToken: Long,
            epoch: Long,
            geometryGeneration: Long,
            channel: InputIdentity,
            eventDownTime: Long,
            isActionDown: Boolean,
            isActionCancel: Boolean,
            isActionUp: Boolean,
        ): TouchFenceResult {
            if (admissionToken == 0L || admissionToken != activeAdmissionToken) {
                return TouchFenceResult.REJECT_STALE_ADMISSION
            }
            if (epoch == 0L || epoch != activeEpoch) {
                return TouchFenceResult.REJECT_STALE_EPOCH
            }
            if (geometryGeneration != activeGeometryGeneration) {
                return TouchFenceResult.REJECT_GEOMETRY_MISMATCH
            }
            if (isActionDown) {
                if (eventDownTime < lastAdmittedDownTime) {
                    return TouchFenceResult.REJECT_DOWN_TIME_ORDER
                }
                lastAdmittedDownTime = eventDownTime
                streamDownTime = eventDownTime
                // Receipt after a cut does not make a pre-cut or same-tick DOWN fresh.
                streamChannel = channel.takeIf { it == activeChannel && eventDownTime > it.cutUptimeMs }
            } else if (streamDownTime != eventDownTime) {
                return TouchFenceResult.REJECT_STRAY_STREAM
            }

            val picture = channel == activeChannel && streamChannel == activeChannel
            if (isActionCancel || isActionUp) resetStream()
            return if (picture) TouchFenceResult.ADMIT else TouchFenceResult.LOCAL_ONLY
        }

        /**
         * Checks whether an incoming hover event is admitted.
         * Hover events are independent of touch down streams.
         */
        fun checkHover(
            admissionToken: Long,
            epoch: Long,
            geometryGeneration: Long,
            channel: InputIdentity,
            firstSampleUptimeMs: Long,
        ): HoverFenceResult {
            if (admissionToken == 0L || admissionToken != activeAdmissionToken) {
                return HoverFenceResult.REJECT_STALE_ADMISSION
            }
            if (epoch == 0L || epoch != activeEpoch) {
                return HoverFenceResult.REJECT_STALE_EPOCH
            }
            if (geometryGeneration != activeGeometryGeneration) {
                return HoverFenceResult.REJECT_GEOMETRY_MISMATCH
            }
            if (channel != activeChannel) return HoverFenceResult.REJECT_CHANNEL_MISMATCH
            if (firstSampleUptimeMs <= channel.cutUptimeMs) return HoverFenceResult.REJECT_CHANNEL_CUT
            return HoverFenceResult.ADMIT
        }

        fun resetStream() {
            streamDownTime = null
            streamChannel = null
        }

        fun stampDownTimeFence(uptime: Long) {
            lastAdmittedDownTime = maxOf(lastAdmittedDownTime, uptime)
            resetStream()
        }

        fun updateGeometry(generation: Long) {
            activeGeometryGeneration = generation
            resetStream()
        }

        fun updateChannel(identity: InputIdentity) {
            // The saved DOWN identity cannot match again; keep local ownership through UP/CANCEL.
            activeChannel = identity
        }

        fun invalidateAdmission() {
            activeAdmissionToken = 0L
            activeEpoch = 0L
            resetStream()
        }
    }

}
