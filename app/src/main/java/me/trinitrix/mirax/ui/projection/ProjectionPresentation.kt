package me.trinitrix.mirax.ui.projection

import android.view.Display
import android.view.MotionEvent
import me.trinitrix.mirax.gesture.PictureGestureProtection
import me.trinitrix.mirax.session.ControlPanelEntry
import me.trinitrix.mirax.session.SessionSnapshot

/** In-App picture presentation while protection reacquires; panel/session ownership unchanged. */
internal enum class PicturePresentation { READY, WAITING }

/** Surface action decided by the presentation interlock for the host to render. */
internal enum class PanelSurface { WAITING_COVER, HIDDEN, HOLD_PENDING, VISIBLE }

/**
 * Facts sampled for one presentation interlock decision. `protectionState == null`
 * means the protection coordinator has not been initialized yet.
 */
internal data class PresentationFacts(
    val showPicture: Boolean,
    val panelExpanded: Boolean,
    val preventGestureExit: Boolean,
    val panelOpenPending: Boolean,
    val confirmDialogPending: Boolean,
    val protectionState: PictureGestureProtection.ProductState?,
    val controlsReleased: Boolean,
)

/** Decision returned to the hosts; they render or forward events, never re-derive policy. */
internal data class PresentationDecision(
    val presentation: PicturePresentation,
    val waiting: Boolean,
    val waitingChanged: Boolean,
    val panelSurface: PanelSurface,
    val transitionPending: Boolean,
)

/**
 * Deep projection-presentation interlock module.
 *
 * Owns the single derivation of the waiting cover/picture presentation, the panel
 * surface action, input/desktop admission, pointer blocking, gesture exclusion,
 * system bars, entry reachability and the viewport/pointer predicate rules.
 * Callers sample facts and render the returned decisions.
 */
internal class ProjectionPresentation {
    private var waiting = false

    /** Last waiting interlock applied to input admission and the cover. */
    val isWaiting: Boolean get() = waiting

    /**
     * Evaluates the waiting interlock from facts and updates [isWaiting].
     * The host renders [PresentationDecision.panelSurface] and drops held contacts on change.
     */
    fun evaluate(facts: PresentationFacts): PresentationDecision {
        val transitionPending = transitionPending(
            panelExpanded = facts.panelExpanded,
            panelOpenPending = facts.panelOpenPending,
            confirmDialogPending = facts.confirmDialogPending,
            coordinatorInitialized = facts.protectionState != null,
            controlsReleased = facts.controlsReleased,
        )
        val presentation = picturePresentation(
            showPicture = facts.showPicture,
            panelExpanded = facts.panelExpanded,
            preventGestureExit = facts.preventGestureExit,
            coordinatorInitialized = facts.protectionState != null,
            transitionPending = transitionPending,
            state = facts.protectionState ?: PictureGestureProtection.ProductState.Starting,
        )
        val waitingNow = presentation == PicturePresentation.WAITING
        val changed = waitingNow != waiting
        waiting = waitingNow
        val panelSurface = when {
            waitingNow -> PanelSurface.WAITING_COVER
            !facts.panelExpanded -> PanelSurface.HIDDEN
            facts.panelOpenPending || !facts.controlsReleased -> PanelSurface.HOLD_PENDING
            else -> PanelSurface.VISIBLE
        }
        return PresentationDecision(presentation, waitingNow, changed, panelSurface, transitionPending)
    }

    /** Picture-contact gate combining the waiting interlock with sampled session/frame facts. */
    fun pictureInputAllowed(
        snapshot: SessionSnapshot,
        hasAppliedFrame: Boolean,
        channelAcceptsInput: Boolean,
    ): Boolean = snapshot.touchEnabled && snapshot.showPicture && snapshot.selectedMode != null &&
        !snapshot.controlPanelExpanded && hasAppliedFrame && channelAcceptsInput && !waiting

    /** Desktop (mouse/keyboard) gate adding window focus and panel visibility facts. */
    fun desktopInputAllowed(
        snapshot: SessionSnapshot,
        hasAppliedFrame: Boolean,
        channelAcceptsInput: Boolean,
        windowFocused: Boolean,
        panelVisible: Boolean,
    ): Boolean = windowFocused && !panelVisible && !waiting && !snapshot.controlPanelExpanded &&
        snapshot.selectedMode != null && hasAppliedFrame && snapshot.touchEnabled && snapshot.showPicture

    /** @return Whether the visible panel or waiting cover blocks pointer samples. */
    fun pointerBlocked(panelVisible: Boolean): Boolean = panelVisible || waiting

    /** @return Whether the focused, unobstructed picture owns edge-gesture exclusion. */
    fun gestureExclusionActive(showPicture: Boolean, windowFocused: Boolean, panelVisible: Boolean?): Boolean =
        windowFocused && showPicture && panelVisible == false && !waiting

    companion object {
        /** @return Whether a pending panel/dialog release keeps the interlock waiting. */
        fun transitionPending(
            panelExpanded: Boolean,
            panelOpenPending: Boolean,
            confirmDialogPending: Boolean,
            coordinatorInitialized: Boolean,
            controlsReleased: Boolean,
        ): Boolean = panelOpenPending || confirmDialogPending ||
            (panelExpanded && coordinatorInitialized && !controlsReleased)

        /**
         * Whether collapse must show a visibly distinct waiting surface instead of the usable picture.
         * PGE On + projecting + release still pending must WAIT, even if the logical panel is
         * already expanded but not yet shown; after controls own the surface, the expanded panel
         * keeps its normal rendering. Off and known Unavailable keep the ADR0006 fallback and
         * never trap. CleanupFailed is a distinct unsettled terminal, never forwarded as settled.
         */
        fun picturePresentation(
            showPicture: Boolean,
            panelExpanded: Boolean,
            preventGestureExit: Boolean,
            coordinatorInitialized: Boolean,
            transitionPending: Boolean,
            state: PictureGestureProtection.ProductState,
        ): PicturePresentation {
            if (!showPicture) return PicturePresentation.READY
            if (!preventGestureExit) return PicturePresentation.READY
            if (state is PictureGestureProtection.ProductState.Unavailable &&
                state.reason == PictureGestureProtection.UnavailableReason.CleanupFailed
            ) return PicturePresentation.WAITING
            if (!coordinatorInitialized) return PicturePresentation.WAITING
            if (transitionPending) return PicturePresentation.WAITING
            if (panelExpanded) return PicturePresentation.READY
            return if (admitsInteractivePicture(state)) PicturePresentation.READY else PicturePresentation.WAITING
        }

        /** @return Whether in-App picture may accept fresh input; Starting/Paused wait, Off/Unavailable keep ADR0006. */
        fun admitsInteractivePicture(state: PictureGestureProtection.ProductState): Boolean = when (state) {
            PictureGestureProtection.ProductState.Active, PictureGestureProtection.ProductState.Off,
            is PictureGestureProtection.ProductState.Unavailable -> true
            PictureGestureProtection.ProductState.Starting, is PictureGestureProtection.ProductState.Paused -> false
        }

        /** @return Whether the selected source and the shared confirmation route are wired. */
        fun entryOperable(
            entry: ControlPanelEntry,
            volumeKeysSupported: Boolean,
            handleUsable: Boolean,
            confirmationBound: Boolean,
        ): Boolean = confirmationBound && when (entry) {
            ControlPanelEntry.VOLUME_KEYS -> volumeKeysSupported
            ControlPanelEntry.FLOATING_BUTTON -> handleUsable
        }

        /** @return Whether cancellation applies to one lifted pointer rather than the whole stream. */
        fun canceledPointerUp(actionMasked: Int, flags: Int): Boolean =
            actionMasked == MotionEvent.ACTION_POINTER_UP && (flags and MotionEvent.FLAG_CANCELED) != 0

        /** @return Whether an armed handle must cancel before splitting can hide the extra pointer. */
        fun cancelsArmedHandleBeforeSplit(actionMasked: Int): Boolean =
            actionMasked == MotionEvent.ACTION_POINTER_DOWN

        /** @return Whether bars must stay visible because gesture protection is Active. */
        fun systemBarsForProtection(state: PictureGestureProtection.ProductState?): Boolean =
            state == PictureGestureProtection.ProductState.Active

        /**
         * Whether the measured host bounds and mode match the full default-display root.
         *
         * Public MAIN metadata is a gate, not proof of when the OS commits a windowing transition.
         */
        fun fullscreenHost(
            attached: Boolean,
            displayId: Int,
            inMultiWindowMode: Boolean,
            inPictureInPictureMode: Boolean,
            currentWidth: Int,
            currentHeight: Int,
            maximumWidth: Int,
            maximumHeight: Int,
        ): Boolean {
            if (!attached) return false
            if (displayId != Display.DEFAULT_DISPLAY) return false
            if (inMultiWindowMode || inPictureInPictureMode) return false
            if (currentWidth <= 0 || currentHeight <= 0) return false
            if (maximumWidth <= 0 || maximumHeight <= 0) return false
            return currentWidth == maximumWidth && currentHeight == maximumHeight
        }
    }
}

/** @return Whether the selected source and the shared confirmation route are wired. */
internal fun isSelectedEntryOperable(
    entry: ControlPanelEntry,
    volumeKeysSupported: Boolean,
    handleUsable: Boolean,
    confirmationBound: Boolean,
): Boolean = ProjectionPresentation.entryOperable(entry, volumeKeysSupported, handleUsable, confirmationBound)

/** Compatibility delegate for existing protocol tests; policy lives in [ProjectionPresentation]. */
internal fun picturePresentation(
    showPicture: Boolean,
    panelExpanded: Boolean,
    preventGestureExit: Boolean,
    coordinatorInitialized: Boolean,
    transitionPending: Boolean,
    state: PictureGestureProtection.ProductState,
): PicturePresentation = ProjectionPresentation.picturePresentation(
    showPicture, panelExpanded, preventGestureExit, coordinatorInitialized, transitionPending, state,
)

/** Compatibility delegate for existing gesture tests; policy lives in [ProjectionPresentation]. */
internal fun admitsInteractivePicture(state: PictureGestureProtection.ProductState): Boolean =
    ProjectionPresentation.admitsInteractivePicture(state)

/** Compatibility delegate for existing pointer tests; policy lives in [ProjectionPresentation]. */
internal fun isCanceledPointerUp(actionMasked: Int, flags: Int): Boolean =
    ProjectionPresentation.canceledPointerUp(actionMasked, flags)

/** Compatibility delegate for existing pointer tests; policy lives in [ProjectionPresentation]. */
internal fun cancelsArmedHandleBeforeSplit(actionMasked: Int): Boolean =
    ProjectionPresentation.cancelsArmedHandleBeforeSplit(actionMasked)

/** Compatibility delegate for existing viewport tests; policy lives in [ProjectionPresentation]. */
internal fun isFullscreenHost(
    attached: Boolean,
    displayId: Int,
    inMultiWindowMode: Boolean,
    inPictureInPictureMode: Boolean,
    currentWidth: Int,
    currentHeight: Int,
    maximumWidth: Int,
    maximumHeight: Int,
): Boolean = ProjectionPresentation.fullscreenHost(
    attached, displayId, inMultiWindowMode, inPictureInPictureMode,
    currentWidth, currentHeight, maximumWidth, maximumHeight,
)
