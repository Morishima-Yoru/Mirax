package me.trinitrix.mirax.session

import com.google.common.truth.Truth.assertThat
import org.junit.Test

/**
 * Behaviour tests for the ActiveConnectionState deep module (issue #1).
 *
 * Seam under test: [ActiveConnectionState] — feed connection events, assert
 * phase progression from NONE through NEGOTIATING, OFFER_FROZEN, PLAYING to ENDED.
 * Assert that illegal transitions are swallowed internally and end in ENDED.
 * The Mirax session is NOT a second seam here — the test drives the module
 * directly through its public interface.
 */
class ActiveConnectionStateTest {

    private fun freshState() = ActiveConnectionState()

    private fun setupPlayingState(state: ActiveConnectionState) {
        state.onPrePlayProgress()
        state.freezeOffer(
            offeredModes = setOf(VideoMode(1920, 1080, 60)),
            preferredMode = VideoMode(1920, 1080, 60),
            touchEnabled = true,
        )
        state.onPlayStarted()
    }

    @Test
    fun initialPhaseIsNone() {
        val state = freshState()
        assertThat(state.phase).isEqualTo(ConnectionPhase.NONE)
    }

    @Test
    fun negotiationStartMovesToNegotiating() {
        val state = freshState()
        state.onPrePlayProgress()
        assertThat(state.phase).isEqualTo(ConnectionPhase.NEGOTIATING)
    }

    @Test
    fun freezeOfferMovesToOfferFrozen() {
        val state = freshState()
        state.onPrePlayProgress()
        state.freezeOffer(
            offeredModes = setOf(VideoMode(1920, 1080, 60), VideoMode(1280, 720, 60)),
            preferredMode = VideoMode(1920, 1080, 60),
            touchEnabled = true,
        )
        assertThat(state.phase).isEqualTo(ConnectionPhase.OFFER_FROZEN)
    }

    @Test
    fun freezeOfferWithNullPreferredMode() {
        val state = freshState()
        state.onPrePlayProgress()
        state.freezeOffer(
            offeredModes = setOf(VideoMode(1920, 1080, 60)),
            preferredMode = null,
            touchEnabled = false,
        )
        assertThat(state.phase).isEqualTo(ConnectionPhase.OFFER_FROZEN)
    }

    @Test
    fun playStartedMovesToPlaying() {
        val state = freshState()
        state.onPrePlayProgress()
        state.freezeOffer(
            offeredModes = setOf(VideoMode(1920, 1080, 60)),
            preferredMode = VideoMode(1920, 1080, 60),
            touchEnabled = true,
        )
        state.onPlayStarted()
        assertThat(state.phase).isEqualTo(ConnectionPhase.PLAYING)
    }

    @Test
    fun connectionEndedMovesToEnded() {
        val state = freshState()
        state.onPrePlayProgress()
        state.freezeOffer(
            offeredModes = setOf(VideoMode(1920, 1080, 60)),
            preferredMode = VideoMode(1920, 1080, 60),
            touchEnabled = true,
        )
        state.onPlayStarted()
        state.onConnectionEnded()
        assertThat(state.phase).isEqualTo(ConnectionPhase.ENDED)
    }

    @Test
    fun onPlayStartedWithoutNegotiationIsAllowedAndMovesToPlaying() {
        val state = freshState()
        state.onPlayStarted()
        assertThat(state.phase).isEqualTo(ConnectionPhase.PLAYING)
    }

    @Test
    fun illegalTransitionFromEndedIsNoOp() {
        val state = freshState()
        state.onPrePlayProgress()
        state.freezeOffer(
            offeredModes = setOf(VideoMode(1920, 1080, 60)),
            preferredMode = VideoMode(1920, 1080, 60),
            touchEnabled = true,
        )
        state.onPlayStarted()
        state.onConnectionEnded()
        // Calling freezeOffer again after ENDED should be no-op
        state.freezeOffer(
            offeredModes = setOf(VideoMode(1920, 1080, 60)),
            preferredMode = VideoMode(1920, 1080, 60),
            touchEnabled = true,
        )
        assertThat(state.phase).isEqualTo(ConnectionPhase.ENDED)
    }

    @Test
    fun multipleOnConnectionEndedCallsAreIdempotent() {
        val state = freshState()
        state.onPrePlayProgress()
        state.freezeOffer(
            offeredModes = setOf(VideoMode(1920, 1080, 60)),
            preferredMode = VideoMode(1920, 1080, 60),
            touchEnabled = true,
        )
        state.onPlayStarted()
        state.onConnectionEnded()
        state.onConnectionEnded() // second call
        assertThat(state.phase).isEqualTo(ConnectionPhase.ENDED)
    }

    @Test
    fun freezeOfferWithEmptyOfferedModesStillMovesToOfferFrozen() {
        val state = freshState()
        state.onPrePlayProgress()
        state.freezeOffer(
            offeredModes = emptySet(),
            preferredMode = null,
            touchEnabled = true,
        )
        assertThat(state.phase).isEqualTo(ConnectionPhase.OFFER_FROZEN)
    }

    @Test
    fun onPrePlayProgressCalledTwiceDoesNotRegressPhase() {
        val state = freshState()
        state.onPrePlayProgress()
        assertThat(state.phase).isEqualTo(ConnectionPhase.NEGOTIATING)
        // Second call should not change phase
        state.onPrePlayProgress()
        assertThat(state.phase).isEqualTo(ConnectionPhase.NEGOTIATING)
    }

    @Test
    fun frozenOffer_isTypedAndRejectsSelectionOutsideOffer() {
        val state = freshState()
        val selected = VideoMode(1600, 1000, 60)
        val offered = VideoMode(1280, 960, 60)
        state.onPrePlayProgress()
        state.freezeOffer(offeredModes = setOf(offered, selected), preferredMode = selected, touchEnabled = false)
        val offer = requireNotNull(state.connectionOffer)

        assertThat(offer.preferredMode).isEqualTo(selected)
        assertThat(offer.modes).containsExactly(selected, offered).inOrder()
        state.onSourceSelectedMode(VideoMode(640, 480, 60))
        assertThat(state.selectedMode).isNull()
        state.onSourceSelectedMode(selected)
        assertThat(state.selectedMode).isEqualTo(selected)
    }

    @Test
    fun selectionWithoutFrozenOffer_isAcceptedWithoutCreatingOne() {
        val state = freshState()
        val selected = VideoMode(1600, 1000, 60)
        state.onPrePlayProgress()
        state.onSourceSelectedMode(selected)

        assertThat(state.connectionOffer).isNull()
        assertThat(state.selectedMode).isEqualTo(selected)
    }

    @Test
    fun backWhenNotPlayingLeavesPanelClosed() {
        val state = freshState()
        state.onSystemBack()
        assertThat(state.controlPanelExpandedState).isFalse()
    }

    @Test
    fun backWhenPanelClosedDoesNotExpandIt() {
        val state = freshState()
        setupPlayingState(state)
        state.onSystemBack()
        assertThat(state.controlPanelExpandedState).isFalse()
        assertThat(state.isConnected).isTrue()
    }

    @Test
    fun backWhenPanelExpandedClosesItWithoutEndingConnection() {
        val state = freshState()
        setupPlayingState(state)
        state.setControlPanelExpanded(true)
        state.onSystemBack()
        assertThat(state.controlPanelExpandedState).isFalse()
        assertThat(state.isConnected).isTrue()
    }

    @Test
    fun connectionEndResetsControlPanelExpanded() {
        val state = freshState()
        setupPlayingState(state)
        state.setControlPanelExpanded(true)
        state.onConnectionEnded()
        assertThat(state.controlPanelExpandedState).isFalse()
        assertThat(state.phase).isEqualTo(ConnectionPhase.ENDED)
    }
}