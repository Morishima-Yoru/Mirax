package me.trinitrix.mirax.gesture

import com.google.common.truth.Truth.assertThat
import org.junit.Assert.assertThrows
import org.junit.Test

/** Tests the pure disable-lease lifecycle only, not IStatusBarService transport. */
class StatusBarDisableLeaseTest {
    private class RecordingCalls : StatusBarDisableCalls {
        val disable1 = mutableListOf<Int>()
        val disable2 = mutableListOf<Int>()
        var failDisable1: Exception? = null
        var failDisable2: Exception? = null
        var onDisable2: (() -> Unit)? = null

        override fun setDisable1(mask: Int) {
            disable1.add(mask)
            failDisable1?.let { throw it }
        }

        override fun setDisable2(mask: Int) {
            disable2.add(mask)
            onDisable2?.invoke()
            failDisable2?.let { throw it }
        }
    }

    @Test
    fun masksContainExpectedBitsAndExcludeBack() {
        val expected1 = listOf(0x00010000, 0x00020000, 0x00040000, 0x00100000, 0x00200000, 0x00800000, 0x01000000, 0x02000000)
        expected1.forEach { assertThat(StatusBarDisableLease.DISABLE1_MASK and it).isEqualTo(it) }
        assertThat(StatusBarDisableLease.DISABLE1_MASK).isEqualTo(0x03B70000)
        assertThat(StatusBarDisableLease.DISABLE1_MASK and StatusBarDisableLease.DISABLE_BACK).isEqualTo(0)

        val expected2 = listOf(0x01, 0x02, 0x04, 0x10)
        expected2.forEach { assertThat(StatusBarDisableLease.DISABLE2_MASK and it).isEqualTo(it) }
        assertThat(StatusBarDisableLease.DISABLE2_MASK).isEqualTo(0x00000017)
    }

    @Test
    fun applySetsBothMasksOnce() {
        val calls = RecordingCalls()
        val lease = StatusBarDisableLease(calls)

        assertThat(lease.apply()).isTrue()
        assertThat(lease.apply()).isTrue()
        assertThat(calls.disable1).containsExactly(StatusBarDisableLease.DISABLE1_MASK)
        assertThat(calls.disable2).containsExactly(StatusBarDisableLease.DISABLE2_MASK)
    }

    @Test
    fun disable2FailureRollsBackDisable1AndRethrows() {
        val calls = RecordingCalls().apply { failDisable2 = Exception("disable2 down") }
        val lease = StatusBarDisableLease(calls)

        assertThrows(Exception::class.java) { lease.apply() }
        assertThat(calls.disable1).containsExactly(StatusBarDisableLease.DISABLE1_MASK, 0)
        assertThat(calls.disable2).containsExactly(StatusBarDisableLease.DISABLE2_MASK)
    }

    @Test
    fun closeBeforeApplyIsNoop() {
        val calls = RecordingCalls()
        val lease = StatusBarDisableLease(calls)

        lease.close()
        assertThat(lease.apply()).isFalse()
        assertThat(calls.disable1).isEmpty()
        assertThat(calls.disable2).isEmpty()
    }

    @Test
    fun closeRacedDuringApplyClearsImmediately() {
        val calls = RecordingCalls()
        val lease = StatusBarDisableLease(calls)
        calls.onDisable2 = { lease.close() }

        assertThat(lease.apply()).isFalse()
        assertThat(calls.disable1).containsExactly(StatusBarDisableLease.DISABLE1_MASK, 0)
        assertThat(calls.disable2).containsExactly(StatusBarDisableLease.DISABLE2_MASK, 0)
    }

    @Test
    fun clearIsIdempotentAndAttemptsBothCalls() {
        val calls = RecordingCalls()
        val lease = StatusBarDisableLease(calls)
        assertThat(lease.apply()).isTrue()

        calls.failDisable1 = Exception("disable1 clear down")
        lease.clear()
        lease.clear()
        assertThat(calls.disable1).containsExactly(StatusBarDisableLease.DISABLE1_MASK, 0)
        assertThat(calls.disable2).containsExactly(StatusBarDisableLease.DISABLE2_MASK, 0)
    }
}
