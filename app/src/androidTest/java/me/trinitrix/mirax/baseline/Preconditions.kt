package me.trinitrix.mirax.baseline

import android.util.Log
import org.junit.Assume.assumeTrue

/** Records explicit not-run preconditions; a skipped case is never a pass. */
object Preconditions {
    private const val LOG_TAG = "MiraxPrecondition"

    /**
     * Skips the case through JUnit assumptions when [condition] is false.
     * @param condition Precondition required to run the case.
     * @param reason Human-readable precondition failure reason.
     */
    fun require(condition: Boolean, reason: String) {
        if (condition) return
        Log.i(LOG_TAG, "MiraxPrecondition result=NOT_RUN reason=$reason")
        try {
            DeviceBaseline.record("not-run")
        } catch (failure: Throwable) {
            Log.w(LOG_TAG, "Baseline not-run record failed", failure)
        }
        assumeTrue(reason, false)
    }
}
