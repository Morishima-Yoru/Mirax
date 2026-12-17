package me.trinitrix.mirax.wfd

import com.google.common.truth.Truth.assertThat
import org.junit.Test

class PlaybackTelemetryTest {
    @Test
    fun countersAccumulateIndependentlyAndKeepTheWorstPesLag() {
        val telemetry = PlaybackTelemetry()
        telemetry.recordEviction(audio = false)
        telemetry.recordEviction(audio = false)
        telemetry.recordEviction(audio = true)
        telemetry.recordPlayoutDepthMs(40L)
        telemetry.recordPesCompletion(unbounded = true, completionMs = 30L)
        telemetry.recordPesCompletion(unbounded = false, completionMs = 5L)
        telemetry.recordPesCompletion(unbounded = true, completionMs = 12L)
        telemetry.recordBitrateCap(16_000_000L, "poor_loss")
        telemetry.recordIdrReason("soft_stall")

        assertThat(telemetry.videoEvictions).isEqualTo(2L)
        assertThat(telemetry.audioEvictions).isEqualTo(1L)
        assertThat(telemetry.playoutDepthMs).isEqualTo(40L)
        assertThat(telemetry.unboundedVideoPes).isEqualTo(2L)
        assertThat(telemetry.maxPesCompletionMs).isEqualTo(30L)
        assertThat(telemetry.bitrateCapTargetBps).isEqualTo(16_000_000L)
        assertThat(telemetry.bitrateCapReason).isEqualTo("poor_loss")
        assertThat(telemetry.lastIdrReason).isEqualTo("soft_stall")
    }
}
