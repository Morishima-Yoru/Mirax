package me.trinitrix.mirax.ui.projection

import com.google.common.truth.Truth.assertThat
import me.trinitrix.mirax.gesture.PictureGestureProtection.ProductState
import me.trinitrix.mirax.gesture.PictureGestureProtection.PausedReason
import me.trinitrix.mirax.gesture.PictureGestureProtection.UnavailableReason
import me.trinitrix.mirax.session.ControlPanelEntry
import me.trinitrix.mirax.session.ScreenPhase
import me.trinitrix.mirax.session.SessionSnapshot
import me.trinitrix.mirax.session.TileState
import me.trinitrix.mirax.session.VideoMode
import me.trinitrix.mirax.session.WfdOwner
import me.trinitrix.mirax.session.WidgetStatus
import org.junit.Test

/** Verifies the single projection-presentation interlock and its derived input decisions. */
class ProjectionPresentationTest {
    private fun snapshot(
        showPicture: Boolean = true,
        touchEnabled: Boolean = true,
        panelExpanded: Boolean = false,
        preventGestureExit: Boolean = true,
        hasMode: Boolean = true,
    ) = SessionSnapshot(
        phase = ScreenPhase.CONNECTED,
        wfdOwner = WfdOwner.HELPER,
        tileState = TileState.CONNECTED,
        widgetStatus = WidgetStatus.CONNECTED,
        advertisingEnabled = true,
        shouldRequestShizukuPermission = false,
        canReadWmSize = true,
        selectedMode = if (hasMode) VideoMode(1920, 1080, 60) else null,
        showPicture = showPicture,
        touchEnabled = touchEnabled,
        controlPanelExpanded = panelExpanded,
        preventGestureExit = preventGestureExit,
    )

    private fun facts(
        panelExpanded: Boolean = false,
        preventGestureExit: Boolean = true,
        panelOpenPending: Boolean = false,
        confirmDialogPending: Boolean = false,
        state: ProductState? = ProductState.Starting,
        controlsReleased: Boolean = true,
        showPicture: Boolean = true,
    ) = PresentationFacts(
        showPicture = showPicture,
        panelExpanded = panelExpanded,
        preventGestureExit = preventGestureExit,
        panelOpenPending = panelOpenPending,
        confirmDialogPending = confirmDialogPending,
        protectionState = state,
        controlsReleased = controlsReleased,
    )

    @Test
    fun evaluate_ownsWaitingInterlockAndPanelSurface() {
        val presentation = ProjectionPresentation()

        val reacquiring = presentation.evaluate(facts())
        assertThat(reacquiring.presentation).isEqualTo(PicturePresentation.WAITING)
        assertThat(reacquiring.waiting).isTrue()
        assertThat(reacquiring.waitingChanged).isTrue()
        assertThat(reacquiring.panelSurface).isEqualTo(PanelSurface.WAITING_COVER)
        assertThat(presentation.isWaiting).isTrue()
        assertThat(presentation.evaluate(facts()).waitingChanged).isFalse()

        val expandedSettled = presentation.evaluate(facts(panelExpanded = true, state = ProductState.Starting))
        assertThat(expandedSettled.presentation).isEqualTo(PicturePresentation.READY)
        assertThat(expandedSettled.waitingChanged).isTrue()
        assertThat(expandedSettled.panelSurface).isEqualTo(PanelSurface.VISIBLE)

        val opening = presentation.evaluate(facts(panelExpanded = true, panelOpenPending = true, state = ProductState.Active))
        assertThat(opening.presentation).isEqualTo(PicturePresentation.WAITING)
        assertThat(opening.transitionPending).isTrue()
        assertThat(opening.panelSurface).isEqualTo(PanelSurface.WAITING_COVER)

        val releasePending = presentation.evaluate(facts(panelExpanded = true, state = ProductState.Active, controlsReleased = false))
        assertThat(releasePending.transitionPending).isTrue()
        assertThat(releasePending.panelSurface).isEqualTo(PanelSurface.WAITING_COVER)

        val collapsedOff = presentation.evaluate(facts(preventGestureExit = false, state = ProductState.Active))
        assertThat(collapsedOff.presentation).isEqualTo(PicturePresentation.READY)
        assertThat(collapsedOff.panelSurface).isEqualTo(PanelSurface.HIDDEN)

        val holdPending = presentation.evaluate(
            facts(panelExpanded = true, preventGestureExit = false, state = null, controlsReleased = false),
        )
        assertThat(holdPending.presentation).isEqualTo(PicturePresentation.READY)
        assertThat(holdPending.panelSurface).isEqualTo(PanelSurface.HOLD_PENDING)
    }

    @Test
    fun inputGates_deriveFromWaitingPanelAndSessionFacts() {
        val presentation = ProjectionPresentation()
        val open = snapshot()
        val waitingSnapshot = snapshot(hasMode = true)

        assertThat(presentation.pictureInputAllowed(open, hasAppliedFrame = true, channelAcceptsInput = true)).isTrue()
        assertThat(presentation.desktopInputAllowed(
            open, hasAppliedFrame = true, channelAcceptsInput = true, windowFocused = true, panelVisible = false,
        )).isTrue()

        presentation.evaluate(facts(state = ProductState.Starting))
        assertThat(presentation.pictureInputAllowed(open, hasAppliedFrame = true, channelAcceptsInput = true)).isFalse()
        assertThat(presentation.desktopInputAllowed(
            open, hasAppliedFrame = true, channelAcceptsInput = true, windowFocused = true, panelVisible = false,
        )).isFalse()
        assertThat(presentation.pointerBlocked(panelVisible = false)).isTrue()
        assertThat(presentation.gestureExclusionActive(
            showPicture = true, windowFocused = true, panelVisible = false,
        )).isFalse()

        presentation.evaluate(facts(state = ProductState.Active))
        assertThat(presentation.isWaiting).isFalse()
        assertThat(presentation.pictureInputAllowed(waitingSnapshot, hasAppliedFrame = true, channelAcceptsInput = true)).isTrue()
        assertThat(presentation.desktopInputAllowed(
            open, hasAppliedFrame = true, channelAcceptsInput = true, windowFocused = true, panelVisible = true,
        )).isFalse()
        assertThat(presentation.pointerBlocked(panelVisible = true)).isTrue()
        assertThat(presentation.gestureExclusionActive(
            showPicture = true, windowFocused = true, panelVisible = false,
        )).isTrue()
        assertThat(presentation.gestureExclusionActive(
            showPicture = true, windowFocused = true, panelVisible = null,
        )).isFalse()
    }

    @Test
    fun predicatesAndSystemBars_areOwnedByPresentationModule() {
        assertThat(ProjectionPresentation.entryOperable(
            ControlPanelEntry.VOLUME_KEYS, volumeKeysSupported = true, handleUsable = false, confirmationBound = true,
        )).isTrue()
        assertThat(ProjectionPresentation.entryOperable(
            ControlPanelEntry.FLOATING_BUTTON, volumeKeysSupported = true, handleUsable = true, confirmationBound = false,
        )).isFalse()
        assertThat(ProjectionPresentation.systemBarsForProtection(ProductState.Active)).isTrue()
        assertThat(ProjectionPresentation.systemBarsForProtection(ProductState.Paused(PausedReason.Panel))).isFalse()
        assertThat(ProjectionPresentation.admitsInteractivePicture(ProductState.Starting)).isFalse()
        assertThat(ProjectionPresentation.admitsInteractivePicture(
            ProductState.Unavailable(UnavailableReason.CleanupFailed),
        )).isTrue()
        assertThat(ProjectionPresentation.canceledPointerUp(
            android.view.MotionEvent.ACTION_POINTER_UP, android.view.MotionEvent.FLAG_CANCELED,
        )).isTrue()
        assertThat(ProjectionPresentation.cancelsArmedHandleBeforeSplit(android.view.MotionEvent.ACTION_POINTER_DOWN)).isTrue()
        assertThat(ProjectionPresentation.fullscreenHost(
            attached = true, displayId = 0, inMultiWindowMode = false, inPictureInPictureMode = false,
            currentWidth = 800, currentHeight = 1280, maximumWidth = 800, maximumHeight = 1280,
        )).isTrue()
    }
}
