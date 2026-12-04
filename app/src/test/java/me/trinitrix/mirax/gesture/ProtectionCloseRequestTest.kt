package me.trinitrix.mirax.gesture

import com.google.common.truth.Truth.assertThat
import kotlinx.coroutines.flow.MutableStateFlow
import me.trinitrix.mirax.gesture.PictureGestureProtection.ControlReleaseOutcome as Outcome
import me.trinitrix.mirax.gesture.internal.GestureActivationState
import me.trinitrix.mirax.gesture.internal.GestureProtectionController.Cleanup
import me.trinitrix.mirax.gesture.internal.GestureProtectionController.Failure
import me.trinitrix.mirax.gesture.internal.GestureProtectionController.Reason
import me.trinitrix.mirax.gesture.internal.GestureProtectionController.RootFact
import me.trinitrix.mirax.gesture.internal.GestureProtectionController.State
import me.trinitrix.mirax.gesture.internal.PictureGestureProtectionGate
import me.trinitrix.mirax.gesture.internal.ProtectionCloseRequest
import org.junit.Test

/**
 * Regression coverage for the actual request consumed by the product coordinator.
 *
 * Every verdict below comes from [GestureActivationState.rootInputGone] on real controller
 * states, never from a duplicated success model. Pending-flag and "controls opened" assertions use
 * callback-owned state only; they are not Activity instrumentation coverage.
 */
class ProtectionCloseRequestTest {

    /** Stand-in for the Activity's pending panel flag, reset by the failure/cancel callback. */
    private var panelPending = false

    /** Whether a callback allowed controls to open; only [Outcome.RELEASED] may set it. */
    private var controlsOpened = false

    private val outcomes = mutableListOf<Outcome>()

    private fun newRequest(epoch: Long): ProtectionCloseRequest {
        panelPending = true
        return ProtectionCloseRequest(epoch) { _, outcome ->
            outcomes.add(outcome)
            if (outcome == Outcome.RELEASED) {
                controlsOpened = true
            } else {
                panelPending = false
            }
        }
    }

    private fun closed(epoch: Long, reason: Reason, cleanup: Cleanup): State.Closed =
        State.Closed(epoch = epoch, reason = reason, cleanup = cleanup)

    private fun releasedCleanup(): Cleanup =
        Cleanup(rootFact = RootFact.OBSERVED, rootState = HostRootLifetime.State.CLOSED)

    @Test
    fun cleanupFailed_completesUnprovenWithoutOpeningControls() {
        val request = newRequest(epoch = 7L)
        val failed = closed(
            epoch = 7L,
            reason = Reason.STOPPED,
            cleanup = Cleanup(
                rootFact = RootFact.OBSERVED,
                rootState = HostRootLifetime.State.CLEANUP_FAILED,
            ),
        )

        request.observe(failed)

        assertThat(outcomes).containsExactly(Outcome.UNPROVEN)
        assertThat(request.isComplete).isTrue()
        assertThat(controlsOpened).isFalse()
        assertThat(panelPending).isFalse()
        assertThat(GestureActivationState.rootInputGone(failed)).isFalse()
    }

    @Test
    fun observedOpenRoot_releasesOnlyAfterRootClosed() {
        val request = newRequest(epoch = 3L)
        val stillAttached = closed(
            epoch = 3L,
            reason = Reason.STOPPED,
            cleanup = Cleanup(rootFact = RootFact.OBSERVED, rootState = HostRootLifetime.State.CLOSE_PENDING),
        )

        request.observe(stillAttached)

        assertThat(outcomes).isEmpty()
        assertThat(request.isComplete).isFalse()
        assertThat(controlsOpened).isFalse()

        request.observe(closed(epoch = 3L, reason = Reason.STOPPED, cleanup = releasedCleanup()))

        assertThat(outcomes).containsExactly(Outcome.RELEASED)
        assertThat(controlsOpened).isTrue()
    }

    @Test
    fun queuedRoot_isNotSuccessAndTimeoutEndsUnproven() {
        val request = newRequest(epoch = 4L)
        val queued = closed(
            epoch = 4L,
            reason = Reason.STOPPED,
            cleanup = Cleanup(rootFact = RootFact.QUEUED),
        )

        request.observe(queued)

        assertThat(outcomes).isEmpty()
        assertThat(GestureActivationState.rootInputGone(queued)).isFalse()

        request.run() // bounded UI wait expires; still not native proof

        assertThat(outcomes).containsExactly(Outcome.UNPROVEN)
        assertThat(controlsOpened).isFalse()
        assertThat(panelPending).isFalse()
    }

    @Test
    fun emptyCleanupWithUnknownRoot_isNotSuccess() {
        val request = newRequest(epoch = 5L)
        val unknown = closed(epoch = 5L, reason = Reason.STOPPED, cleanup = Cleanup())

        request.observe(unknown)
        request.observe(unknown)

        assertThat(outcomes).isEmpty()
        assertThat(controlsOpened).isFalse()

        request.run()

        assertThat(outcomes).containsExactly(Outcome.UNPROVEN)
    }

    @Test
    fun unprovedRootFact_completesUnproven() {
        val request = newRequest(epoch = 6L)

        request.observe(
            closed(epoch = 6L, reason = Reason.ROOT_FAILED, cleanup = Cleanup(rootFact = RootFact.UNPROVED)),
        )

        assertThat(outcomes).containsExactly(Outcome.UNPROVEN)
        assertThat(controlsOpened).isFalse()
        assertThat(panelPending).isFalse()
    }

    @Test
    fun rootFailure_completesUnproven() {
        val request = newRequest(epoch = 8L)
        val failure = IllegalStateException("root add rejected")

        request.observe(
            closed(
                epoch = 8L,
                reason = Reason.CLEANUP_FAILED,
                cleanup = Cleanup(rootFact = RootFact.OBSERVED, rootFailure = failure),
            ),
        )

        assertThat(outcomes).containsExactly(Outcome.UNPROVEN)
        assertThat(controlsOpened).isFalse()
    }

    @Test
    fun unavailableWithUnprovedRoot_completesUnproven() {
        val request = newRequest(epoch = 9L)

        request.observe(
            State.Unavailable(
                epoch = 9L,
                failure = Failure(reason = Reason.BINDING_LOST, detail = "peer died"),
                cleanup = Cleanup(rootFact = RootFact.UNPROVED),
            ),
        )

        assertThat(outcomes).containsExactly(Outcome.UNPROVEN)
        assertThat(controlsOpened).isFalse()
        assertThat(panelPending).isFalse()
    }

    @Test
    fun absentRoot_releasesWithoutARootHandle() {
        val request = newRequest(epoch = 10L)
        val absent = closed(
            epoch = 10L,
            reason = Reason.POST_REJECTED,
            cleanup = Cleanup(rootFact = RootFact.ABSENT, rootState = null),
        )

        request.observe(absent)

        assertThat(GestureActivationState.rootInputGone(absent)).isTrue()
        assertThat(outcomes).containsExactly(Outcome.RELEASED)
        assertThat(controlsOpened).isTrue()
    }

    @Test
    fun neverStartedEpochZero_releasesOnlyForNeverQueuedRoot() {
        val request = newRequest(epoch = 0L)

        request.observe(closed(epoch = 0L, reason = Reason.NOT_STARTED, cleanup = Cleanup()))

        assertThat(outcomes).containsExactly(Outcome.RELEASED)

        val queuedOutcomes = mutableListOf<Outcome>()
        ProtectionCloseRequest(epoch = 0L) { _, outcome -> queuedOutcomes.add(outcome) }.observe(
            closed(epoch = 0L, reason = Reason.NOT_STARTED, cleanup = Cleanup(rootFact = RootFact.QUEUED)),
        )

        assertThat(queuedOutcomes).isEmpty()
    }

    @Test
    fun timeoutThenLateProof_completesExactlyOnce() {
        val request = newRequest(epoch = 11L)

        request.run()
        request.observe(closed(epoch = 11L, reason = Reason.STOPPED, cleanup = releasedCleanup()))
        request.run()

        assertThat(outcomes).containsExactly(Outcome.UNPROVEN)
        assertThat(controlsOpened).isFalse()
        assertThat(request.isComplete).isTrue()
    }

    @Test
    fun cancelThenLateProofAndTimeout_completesExactlyOnce() {
        val request = newRequest(epoch = 12L)

        request.cancel()
        request.observe(closed(epoch = 12L, reason = Reason.STOPPED, cleanup = releasedCleanup()))
        request.run()

        assertThat(outcomes).containsExactly(Outcome.CANCELLED)
        assertThat(controlsOpened).isFalse()
        assertThat(panelPending).isFalse()
    }

    @Test
    fun olderEpochObservation_neverReleases() {
        val request = newRequest(epoch = 13L)

        request.observe(closed(epoch = 12L, reason = Reason.STOPPED, cleanup = releasedCleanup()))

        assertThat(outcomes).isEmpty()
        assertThat(controlsOpened).isFalse()

        request.run()

        assertThat(outcomes).containsExactly(Outcome.UNPROVEN)
    }

    @Test
    fun newerEpochObservation_neverReleases() {
        val request = newRequest(epoch = 14L)

        request.observe(closed(epoch = 15L, reason = Reason.STOPPED, cleanup = releasedCleanup()))

        assertThat(outcomes).isEmpty()
        assertThat(controlsOpened).isFalse()

        request.run()

        assertThat(outcomes).containsExactly(Outcome.UNPROVEN)
    }

    @Test
    fun sameEpochMismatchThenOwnProof_releasesOnce() {
        val request = newRequest(epoch = 16L)

        request.observe(closed(epoch = 17L, reason = Reason.STOPPED, cleanup = releasedCleanup()))
        request.observe(closed(epoch = 16L, reason = Reason.STOPPED, cleanup = releasedCleanup()))

        assertThat(outcomes).containsExactly(Outcome.RELEASED)
        assertThat(controlsOpened).isTrue()
    }

    @Test
    fun reentrantCompletionInsideCallback_isIgnored() {
        var request: ProtectionCloseRequest? = null
        val seen = mutableListOf<Outcome>()
        request = ProtectionCloseRequest(epoch = 18L) { completed, outcome ->
            seen.add(outcome)
            completed.observe(closed(epoch = 18L, reason = Reason.STOPPED, cleanup = releasedCleanup()))
            completed.run()
            completed.cancel()
        }

        request?.observe(closed(epoch = 18L, reason = Reason.STOPPED, cleanup = releasedCleanup()))

        assertThat(seen).containsExactly(Outcome.RELEASED)
    }

    @Test
    fun multipleRequests_completeIndependently() {
        val first = newRequest(epoch = 19L)
        val secondOutcomes = mutableListOf<Outcome>()
        val second = ProtectionCloseRequest(epoch = 20L) { _, outcome -> secondOutcomes.add(outcome) }

        second.observe(closed(epoch = 20L, reason = Reason.STOPPED, cleanup = releasedCleanup()))
        assertThat(outcomes).isEmpty()
        assertThat(secondOutcomes).containsExactly(Outcome.RELEASED)

        first.observe(closed(epoch = 19L, reason = Reason.STOPPED, cleanup = releasedCleanup()))
        assertThat(outcomes).containsExactly(Outcome.RELEASED)
    }

    /** A later action on the same lane cannot read the flag until the synchronous callback returns. */
    @Test
    fun sameLaneObservation_canLagCompletionDuringCallbackWork() {
        var clockMs = 0L
        var completedAtMs: Long? = null
        var sampledAtMs: Long? = null
        val request = ProtectionCloseRequest(epoch = 23L) { completed, outcome ->
            assertThat(completed.isComplete).isTrue()
            assertThat(outcome).isEqualTo(Outcome.RELEASED)
            completedAtMs = clockMs
            clockMs += 4_008L
        }
        val mainActions = ArrayDeque<() -> Unit>()
        mainActions.add { request.observe(closed(23L, Reason.STOPPED, releasedCleanup())) }
        mainActions.add {
            assertThat(request.isComplete).isTrue()
            sampledAtMs = clockMs
        }

        while (mainActions.isNotEmpty()) mainActions.removeFirst().invoke()

        assertThat(completedAtMs).isEqualTo(0L)
        assertThat(sampledAtMs).isEqualTo(4_008L)
    }

    @Test
    fun retryAfterFailure_commitsOnNextProvenEpoch() {
        val failed = newRequest(epoch = 21L)
        failed.observe(
            closed(
                epoch = 21L,
                reason = Reason.CLEANUP_FAILED,
                cleanup = Cleanup(rootFact = RootFact.OBSERVED, rootState = HostRootLifetime.State.CLEANUP_FAILED),
            ),
        )

        assertThat(outcomes).containsExactly(Outcome.UNPROVEN)
        assertThat(panelPending).isFalse()
        assertThat(controlsOpened).isFalse()

        val retry = newRequest(epoch = 22L)
        retry.observe(closed(epoch = 22L, reason = Reason.STOPPED, cleanup = releasedCleanup()))

        assertThat(outcomes).containsExactly(Outcome.UNPROVEN, Outcome.RELEASED)
        assertThat(controlsOpened).isTrue()
    }

    @Test
    fun successorOff_controlsWaitForPredecessorAndTimeoutNeverOpensThem() {
        val initial = closed(0L, Reason.NOT_STARTED, Cleanup())
        val previous = MutableStateFlow<State>(initial)
        val successorOff = MutableStateFlow<State>(initial)
        val handoff = PictureGestureProtectionGate.RetirementHandoff()
        val original = checkNotNull(handoff.reserve(previous))
        previous.value = closed(original.epoch, Reason.STOPPED, Cleanup(rootFact = RootFact.QUEUED))

        val proof = handoff.controlProof(successorOff)
        val request = newRequest(proof.epoch)
        assertThat(proof).isSameInstanceAs(original)
        request.observe(proof.source.value)
        successorOff.value = closed(original.epoch, Reason.STOPPED, releasedCleanup())
        assertThat(handoff.controlProof(successorOff)).isSameInstanceAs(original)
        assertThat(outcomes).isEmpty()

        request.run()
        assertThat(handoff.controlProof(successorOff)).isSameInstanceAs(original)
        previous.value = closed(original.epoch, Reason.STOPPED, releasedCleanup())
        request.observe(proof.source.value)
        assertThat(outcomes).containsExactly(Outcome.UNPROVEN)
        assertThat(controlsOpened).isFalse()

        successorOff.value = initial
        val rootOnly = handoff.controlProof(successorOff)
        assertThat(rootOnly).isSameInstanceAs(original)
        assertThat(handoff.controlsReleased(successorOff)).isTrue()
        assertThat(handoff.reserve(successorOff)).isNull()
        newRequest(rootOnly.epoch).observe(rootOnly.source.value)
        assertThat(outcomes).containsExactly(Outcome.UNPROVEN, Outcome.RELEASED)

        previous.value = closed(original.epoch, Reason.STOPPED, releasedCleanup().copy(managedRetirementProven = true))
        val local = handoff.controlProof(successorOff)
        assertThat(local.source).isSameInstanceAs(successorOff)
        assertThat(local.epoch).isEqualTo(0L)
        assertThat(handoff.reserve(successorOff)?.source).isSameInstanceAs(successorOff)
    }
}
