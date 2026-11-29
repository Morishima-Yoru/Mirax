package me.trinitrix.mirax.wfd

import com.google.common.truth.Truth.assertThat
import me.trinitrix.mirax.wfd.trace.TracePesHealth
import org.junit.Test

/** JVM checks for the controller PES health flag mapping. */
class PesHealthFlagsControllerTest {
    @Test
    fun healthySignals_mapToZero() {
        assertThat(pesHealthFlagsForSample(0, false, false, false)).isEqualTo(0)
        assertThat(pesHealthFlagsForSample(-1, false, false, false)).isEqualTo(0)
    }

    @Test
    fun eachSignal_setsItsOwnBit() {
        assertThat(pesHealthFlagsForSample(1, false, false, false))
            .isEqualTo(TracePesHealth.CONTINUITY_ANOMALY)
        assertThat(pesHealthFlagsForSample(0, true, false, false))
            .isEqualTo(TracePesHealth.BOUNDARY_GAP)
        assertThat(pesHealthFlagsForSample(0, false, true, false))
            .isEqualTo(TracePesHealth.TRANSPORT_ERROR)
        assertThat(pesHealthFlagsForSample(0, false, false, true))
            .isEqualTo(TracePesHealth.TRUNCATED)
    }

    @Test
    fun allSignals_combineToFullMask() {
        val flags = pesHealthFlagsForSample(3, true, true, true)
        val expected = TracePesHealth.CONTINUITY_ANOMALY or
            TracePesHealth.BOUNDARY_GAP or
            TracePesHealth.TRANSPORT_ERROR or
            TracePesHealth.TRUNCATED
        assertThat(flags).isEqualTo(expected)
        assertThat(flags).isEqualTo(15)
    }
}
