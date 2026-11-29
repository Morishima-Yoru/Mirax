package me.trinitrix.mirax.wfd.trace

import com.google.common.truth.Truth.assertThat
import org.junit.Test

/** JVM checks that PES health annotates without counting as a drop. */
class TracePesHealthTest {
    private fun endOwn(sessionId: Long, generation: Long) {
        assertThat(TraceBridge.endSession(sessionId, generation)).isTrue()
    }

    @Test
    fun pesHealth_annotatesWithoutDrop() {
        val mask = TracePesHealth.CONTINUITY_ANOMALY or
            TracePesHealth.BOUNDARY_GAP or
            TracePesHealth.TRANSPORT_ERROR or
            TracePesHealth.TRUNCATED
        val generation = TraceBridge.arm(5001L)
        try {
            TraceBridge.onPesAssembled(
                5001L,
                generation,
                11L,
                0L,
                null,
                TraceEvent.UNKNOWN_RTP,
                TraceEvent.UNKNOWN_RTP,
                mask,
            )
            val snapshot = TraceBridge.snapshotForTests()
            assertThat(snapshot.events).hasSize(1)
            val event = snapshot.events.single()
            assertThat(event.stage).isEqualTo(TraceStage.PES_ASSEMBLED)
            assertThat(event.reason).isEqualTo(TraceReason.NONE)
            assertThat(event.pesHealthFlags).isEqualTo(15)
        } finally {
            endOwn(5001L, generation)
        }
    }
}
