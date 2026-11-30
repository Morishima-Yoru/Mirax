package me.trinitrix.mirax.gesture

import com.google.common.truth.Truth.assertThat
import org.junit.Test

/** Tests the production UID/flag predicate only, not Android Binder transport or service lifetime. */
class GestureLeaseDestroyPolicyTest {
    @Test
    fun shellOnewayDestroyNeedsNoDescriptorHistoryAndRejectsOtherSenders() {
        assertThat(GestureLeaseUserService.permitsStockDestroy(2_000, 0x1)).isTrue()
        assertThat(GestureLeaseUserService.permitsStockDestroy(2_000, 0x101)).isTrue()
        assertThat(GestureLeaseUserService.permitsStockDestroy(2_000, 0)).isFalse()
        assertThat(GestureLeaseUserService.permitsStockDestroy(2_000, 0x100)).isFalse()

        listOf(0, 1_000, 10_123, 20_456, -1).forEach { callerUid ->
            assertThat(GestureLeaseUserService.permitsStockDestroy(callerUid, 0x1)).isFalse()
            assertThat(GestureLeaseUserService.permitsStockDestroy(callerUid, 0x101)).isFalse()
            assertThat(GestureLeaseUserService.permitsStockDestroy(callerUid, 0)).isFalse()
        }
    }
}
