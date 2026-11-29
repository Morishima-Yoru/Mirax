package me.trinitrix.mirax.wfd

import com.google.common.truth.Truth.assertThat
import org.junit.Test

/**
 * Drain-loop cadence.
 *
 * Before this change the output drain thread slept a fixed 2 ms on every pass, so an
 * idle decoder still re-took the decoder monitor 500 times a second. That monitor is
 * also held for every received access unit, so an idle poll competed with the receive
 * path on each submitted frame. An idle pass must now wait the full interval, while a
 * pass that produced output or moved parked AUs must drain again immediately.
 */
class H264DecoderDrainCadenceTest {

    @Test
    fun idlePassWaitsFullIntervalInsteadOfPollingAgainImmediately() {
        val decoder = H264SurfaceDecoder(requestUptimeMillis = { 1_000L })
        assertThat(decoder.drainSleepMs(progressed = false)).isEqualTo(2L)
    }

    @Test
    fun productivePassDrainsAgainImmediately() {
        val decoder = H264SurfaceDecoder(requestUptimeMillis = { 1_000L })
        assertThat(decoder.drainSleepMs(progressed = true)).isEqualTo(0L)
    }

    @Test
    fun cadenceIsIndependentOfRequestClock() {
        val a = H264SurfaceDecoder(requestUptimeMillis = { 0L })
        val b = H264SurfaceDecoder(requestUptimeMillis = { Long.MAX_VALUE / 2 })
        assertThat(a.drainSleepMs(false)).isEqualTo(b.drainSleepMs(false))
        assertThat(a.drainSleepMs(true)).isEqualTo(b.drainSleepMs(true))
    }
}
