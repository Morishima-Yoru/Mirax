package me.trinitrix.mirax.wfd

import com.google.common.truth.Truth.assertThat
import org.junit.Test

class VsyncDeadlineTest {
    private val periodNanos = 16_666_667L
    private val lastVsyncNanos = 1_000_000_000L

    @Test
    fun predictsNextVsyncBeyondLead() {
        val deadline = nextVsyncDeadlineNanos(
            lastVsyncNanos = lastVsyncNanos,
            periodNanos = periodNanos,
            nowNanos = 1_005_000_000L,
            previousDeadlineNanos = 0L,
            leadNanos = 4_000_000L,
            maxStalePeriods = 4L,
        )
        assertThat(deadline).isEqualTo(lastVsyncNanos + periodNanos)
    }

    @Test
    fun advancesPastPreviousDeadlineSoTwoFramesNeverShareOneVsync() {
        val previous = lastVsyncNanos + periodNanos
        val deadline = nextVsyncDeadlineNanos(
            lastVsyncNanos = lastVsyncNanos,
            periodNanos = periodNanos,
            nowNanos = 1_010_000_000L,
            previousDeadlineNanos = previous,
            leadNanos = 4_000_000L,
            maxStalePeriods = 4L,
        )
        assertThat(deadline).isEqualTo(lastVsyncNanos + 2 * periodNanos)
    }

    @Test
    fun advancesWhenImminentVsyncFallsInsideSafetyLead() {
        val deadline = nextVsyncDeadlineNanos(
            lastVsyncNanos = lastVsyncNanos,
            periodNanos = periodNanos,
            nowNanos = lastVsyncNanos + periodNanos - 2_000_000L,
            previousDeadlineNanos = 0L,
            leadNanos = 4_000_000L,
            maxStalePeriods = 4L,
        )
        assertThat(deadline).isEqualTo(lastVsyncNanos + 2 * periodNanos)
    }

    @Test
    fun returnsNullWhenPeriodUnknownOrVsyncIsStale() {
        assertThat(
            nextVsyncDeadlineNanos(0L, periodNanos, lastVsyncNanos, 0L, 4_000_000L, 4L),
        ).isNull()
        assertThat(
            nextVsyncDeadlineNanos(lastVsyncNanos, 0L, lastVsyncNanos, 0L, 4_000_000L, 4L),
        ).isNull()
        assertThat(
            nextVsyncDeadlineNanos(
                lastVsyncNanos, periodNanos, lastVsyncNanos + 5 * periodNanos, 0L, 4_000_000L, 4L,
            ),
        ).isNull()
    }
}
