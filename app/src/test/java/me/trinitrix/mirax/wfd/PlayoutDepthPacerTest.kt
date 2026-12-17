package me.trinitrix.mirax.wfd

import com.google.common.truth.Truth.assertThat
import me.trinitrix.mirax.wfd.rtsp.RtcpReporter
import org.junit.Test

class PlayoutDepthPacerTest {
    @Test
    fun freshCommittedReportsStepBothDepthsAndRejectStaleOrForeignFeedback() {
        val pacer = PlayoutDepthPacer()
        val now = 10_000_000_000L
        fun report(
            ordinal: Long,
            ageNanos: Long = 0,
            loss: Int = 2,
            jitter: UInt = 720u,
            complete: Boolean = true,
            epoch: Long = 1,
        ) = RtcpReporter.Feedback(epoch, ordinal, now - ageNanos, complete, jitter, loss)

        // Incomplete or poor/clean reports without a committed interval cannot move depth.
        assertThat(pacer.onCommitted(report(1, loss = 13, complete = false), now, 1)).isFalse()
        assertThat(pacer.depthNanos).isEqualTo(0L)

        // Poor loss or jitter adds one 20 ms step immediately; duplicate/cap do not.
        assertThat(pacer.onCommitted(report(2, loss = 13), now, 1)).isTrue()
        assertThat(pacer.depthMs).isEqualTo(20L)
        assertThat(pacer.onCommitted(report(2, loss = 13), now, 1)).isFalse()
        assertThat(pacer.onCommitted(report(3, jitter = 1_800u), now, 1)).isTrue()
        assertThat(pacer.onCommitted(report(4, loss = 13), now, 1)).isTrue()
        assertThat(pacer.onCommitted(report(5, jitter = 1_799u, loss = 13), now, 1)).isTrue()
        assertThat(pacer.depthNanos).isEqualTo(80_000_000L)
        assertThat(pacer.onCommitted(report(6, loss = 13), now, 1)).isFalse()
        assertThat(pacer.depthMs).isEqualTo(80L)

        // Stale reports are ignored before consuming their ordinal or moving depth;
        // future snapshot times and foreign source epochs are refused too.
        val stale = report(7, loss = 2, jitter = 720u, ageNanos = 1_000_000_001L)
        assertThat(pacer.onCommitted(stale, now, 1)).isFalse()
        assertThat(pacer.depthMs).isEqualTo(80L)
        assertThat(pacer.onCommitted(report(7, loss = 2, jitter = 720u, ageNanos = -1L), now, 1)).isFalse()
        // Future snapshot time is stale too.
        assertThat(pacer.onCommitted(report(7, loss = 2, jitter = 720u), now - 1L, 1)).isFalse()
        assertThat(pacer.depthMs).isEqualTo(80L)
        // A negative age timestamp and a foreign source epoch are both refused.
        assertThat(pacer.onCommitted(report(7, loss = 13, epoch = 2), now, 1)).isFalse()
        assertThat(pacer.depthMs).isEqualTo(80L)

        // Three consecutive clean complete fresh intervals retreat one step.
        assertThat(pacer.onCommitted(report(7, loss = 2, jitter = 720u), now, 1)).isFalse()
        assertThat(pacer.onCommitted(report(8, loss = 2, jitter = 720u), now, 1)).isFalse()
        assertThat(pacer.onCommitted(report(9, loss = 2, jitter = 720u), now, 1)).isTrue()
        assertThat(pacer.depthMs).isEqualTo(60L)

        // Incomplete interval breaks the clean streak even when loss/jitter look clean.
        assertThat(pacer.onCommitted(report(10, loss = 2, jitter = 720u), now, 1)).isFalse()
        assertThat(pacer.onCommitted(report(11, loss = 2, jitter = 720u, complete = false), now, 1)).isFalse()
        assertThat(pacer.depthMs).isEqualTo(60L)
        assertThat(pacer.onCommitted(report(12, loss = 2, jitter = 720u), now, 1)).isFalse()
        assertThat(pacer.onCommitted(report(13, loss = 2, jitter = 720u), now, 1)).isFalse()
        assertThat(pacer.onCommitted(report(14, loss = 2, jitter = 720u), now, 1)).isTrue()
        assertThat(pacer.depthMs).isEqualTo(40L)

        // Ordinal gap (15 missing) also resets the clean streak before counting the new report.
        assertThat(pacer.onCommitted(report(16, loss = 2, jitter = 720u), now, 1)).isFalse()
        assertThat(pacer.onCommitted(report(17, loss = 2, jitter = 720u), now, 1)).isFalse()
        assertThat(pacer.depthMs).isEqualTo(40L)
        assertThat(pacer.onCommitted(report(18, loss = 2, jitter = 720u), now, 1)).isTrue()
        assertThat(pacer.depthMs).isEqualTo(20L)

        // Neutral loss/jitter (not poor, not clean) resets the clean streak.
        assertThat(pacer.onCommitted(report(19, loss = 2, jitter = 720u), now, 1)).isFalse()
        assertThat(pacer.onCommitted(report(20, loss = 3, jitter = 720u), now, 1)).isFalse()
        assertThat(pacer.depthMs).isEqualTo(20L)
        assertThat(pacer.onCommitted(report(21, loss = 2, jitter = 720u), now, 1)).isFalse()
        assertThat(pacer.onCommitted(report(22, loss = 2, jitter = 720u), now, 1)).isFalse()
        assertThat(pacer.depthMs).isEqualTo(20L)
        assertThat(pacer.onCommitted(report(23, loss = 2, jitter = 720u), now, 1)).isTrue()
        assertThat(pacer.depthNanos).isEqualTo(0L)

        // Clean intervals never drive depth below zero.
        assertThat(pacer.onCommitted(report(24, loss = 2, jitter = 720u), now, 1)).isFalse()
        assertThat(pacer.onCommitted(report(25, loss = 2, jitter = 720u), now, 1)).isFalse()
        assertThat(pacer.onCommitted(report(26, loss = 2, jitter = 720u), now, 1)).isFalse()
        assertThat(pacer.depthNanos).isEqualTo(0L)

        // Source replacement resets both track depths; the new epoch starts fresh.
        assertThat(pacer.onCommitted(report(27, loss = 13, jitter = 1_800u), now, 1)).isTrue()
        assertThat(pacer.depthMs).isEqualTo(20L)
        assertThat(pacer.onCommitted(report(1, loss = 2, jitter = 720u, epoch = 2), now, 2)).isTrue()
        assertThat(pacer.depthMs).isEqualTo(0L)
        assertThat(pacer.onCommitted(report(2, loss = 13, epoch = 2), now, 2)).isTrue()
        assertThat(pacer.depthMs).isEqualTo(20L)
        // A report from the old source epoch is refused after replacement.
        assertThat(pacer.onCommitted(report(28, loss = 13, epoch = 1), now, 2)).isFalse()
        assertThat(pacer.depthMs).isEqualTo(20L)
        // Reset discards source/ordinal state and the depth.
        pacer.reset()
        assertThat(pacer.depthMs).isEqualTo(0L)
        assertThat(pacer.onCommitted(report(2, loss = 13, epoch = 2), now, 2)).isTrue()
        assertThat(pacer.depthMs).isEqualTo(20L)
    }
}
