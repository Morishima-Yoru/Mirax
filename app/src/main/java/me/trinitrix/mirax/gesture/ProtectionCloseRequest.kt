package me.trinitrix.mirax.gesture

/**
 * One MAIN-owned control preparation, completed at most once for its closing epoch.
 *
 * @param epoch Controller epoch whose root must stop receiving input.
 * @param onComplete Receives this request and its final control-readiness outcome.
 */
internal class ProtectionCloseRequest(
    val epoch: Long,
    private val onComplete: (ProtectionCloseRequest, Outcome) -> Unit,
) : Runnable {
    /** UI completion only; no outcome certifies native FD or renderer reclamation. */
    enum class Outcome { RELEASED, UNPROVEN, CANCELLED }

    /** Whether this operation already delivered its single completion. */
    var isComplete: Boolean = false
        private set

    /**
     * Consumes one observation from the controller that owns this request.
     *
     * Only [Outcome.RELEASED] certifies that this epoch retired its own root input. A state from
     * another epoch is ignored rather than accepted as proof, so the caller's bounded wait still
     * ends with [Outcome.UNPROVEN] instead of opening controls on a stale or newer root.
     *
     * @param state Current observation from the controller that owns this request.
     */
    fun observe(state: GestureProtectionController.State) {
        if (isComplete || state.epoch != epoch) return
        if (GestureProtectionController.rootInputGone(state)) {
            complete(Outcome.RELEASED)
            return
        }
        val cleanup = when (state) {
            is GestureProtectionController.State.Closed -> state.cleanup
            is GestureProtectionController.State.Unavailable -> state.cleanup
            else -> return
        }
        if (cleanup.rootFact == GestureProtectionController.RootFact.UNPROVED ||
            cleanup.rootState == HostRootLifetime.State.CLEANUP_FAILED || cleanup.rootFailure != null
        ) {
            complete(Outcome.UNPROVEN)
        }
    }

    /** Ends the UI wait without claiming that a timed-out root was reclaimed. */
    override fun run() = complete(Outcome.UNPROVEN)

    /** Cancels only this UI operation; a late root observation cannot reopen controls. */
    fun cancel() = complete(Outcome.CANCELLED)

    /** @param outcome Final result; repeated or re-entrant completion has no effect. */
    private fun complete(outcome: Outcome) {
        if (isComplete) return
        isComplete = true
        onComplete(this, outcome)
    }

    companion object {
        /** Bounds a responsive MAIN's UI wait, not the independent native-cleanup oracle. */
        const val UI_WAIT_TIMEOUT_MS = 3500L
    }
}
