package me.trinitrix.mirax.session

import com.google.common.truth.Truth.assertThat
import org.junit.Test

/**
 * Debug pins the Shizuku request policy to never ask so UI suites and the
 * adb-shell Helper debug workflow avoid the permission dialog (ADR 0012).
 */
class ShizukuRequestDefaultsTest {
    @Test
    fun debugDefault_neverRequestsShizukuPermission() {
        assertThat(ShizukuRequestDefaults.POLICY).isEqualTo(ShizukuRequestPolicy.DEBUG)
        assertThat(ShizukuRequestDefaults.POLICY.requestsPermission).isFalse()
    }
}
