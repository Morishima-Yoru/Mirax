package me.trinitrix.mirax.gesture

import com.google.common.truth.Truth.assertThat
import org.junit.Test

/** Exercises actual callback policy predicates only, not Binder dispatch or Parcel decoding. */
class OwnedWindowSessionCallbackPolicyTest {
    @Test
    fun onlyPinnedSystemOnewayAnimatorTransactionIsAccepted() {
        assertThat(OwnedWindowSessionCallback.DESCRIPTOR).isEqualTo("android.view.IWindowSessionCallback")
        listOf(1, 37).forEach { code ->
            val animator = GesturePlatformContract.Animator(code)
            assertThat(OwnedWindowSessionCallback.permitsAnimatorCallback(animator, 1_000, code, 1)).isTrue()
            assertThat(OwnedWindowSessionCallback.permitsAnimatorCallback(animator, 1_000, code, 0x101)).isTrue()
            assertThat(OwnedWindowSessionCallback.permitsAnimatorCallback(animator, 1_000, code, 0)).isFalse()
            assertThat(OwnedWindowSessionCallback.permitsAnimatorCallback(animator, 1_000, code + 1, 1)).isFalse()
            listOf(0, 2_000, 10_123).forEach { uid ->
                assertThat(OwnedWindowSessionCallback.permitsAnimatorCallback(animator, uid, code, 1)).isFalse()
            }
        }
    }

    @Test
    fun descriptorAllowsOnlySystemOrRegisteredGWithSynchronousFlag() {
        assertThat(OwnedWindowSessionCallback.permitsDescriptorQuery(1_000, 0, 0, 10_123, 300)).isTrue()
        assertThat(OwnedWindowSessionCallback.permitsDescriptorQuery(10_123, 300, 0, 10_123, 300)).isTrue()
        assertThat(OwnedWindowSessionCallback.permitsDescriptorQuery(10_123, 301, 0, 10_123, 300)).isFalse()
        assertThat(OwnedWindowSessionCallback.permitsDescriptorQuery(10_124, 300, 0, 10_123, 300)).isFalse()
        assertThat(OwnedWindowSessionCallback.permitsDescriptorQuery(2_000, 300, 0, 10_123, 300)).isFalse()
        assertThat(OwnedWindowSessionCallback.permitsDescriptorQuery(1_000, 100, 1, 10_123, 300)).isFalse()
    }

    @Test
    fun knownPayloadRequiresExactlyOneFloat() {
        assertThat(OwnedWindowSessionCallback.acceptsPayloadSize(4)).isTrue()
        listOf(-1, 0, 3, 5, 8).forEach { size ->
            assertThat(OwnedWindowSessionCallback.acceptsPayloadSize(size)).isFalse()
        }
    }

    @Test
    fun knownScaleDataMustBeFiniteAndNonNegative() {
        listOf(0f, 0.5f, 1f, 20f).forEach { scale ->
            assertThat(OwnedWindowSessionCallback.acceptsScale(scale)).isTrue()
        }
        listOf(-1f, Float.NaN, Float.POSITIVE_INFINITY, Float.NEGATIVE_INFINITY).forEach { scale ->
            assertThat(OwnedWindowSessionCallback.acceptsScale(scale)).isFalse()
        }
    }
}
