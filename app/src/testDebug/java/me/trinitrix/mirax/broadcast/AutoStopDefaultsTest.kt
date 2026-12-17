package me.trinitrix.mirax.broadcast

import com.google.common.truth.Truth.assertThat
import org.junit.Test

/**
 * Debug pins the idle auto-stop fresh-install default to Off so long lab
 * sessions never expire mid-run.
 */
class AutoStopDefaultsTest {
    @Test
    fun debugDefault_disablesIdleAutoStop() {
        assertThat(AutoStopDefaults.DEFAULT_MINUTES).isEqualTo(0)
    }
}
