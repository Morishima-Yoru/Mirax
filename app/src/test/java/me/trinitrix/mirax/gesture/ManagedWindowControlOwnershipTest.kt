package me.trinitrix.mirax.gesture

import com.google.common.truth.Truth.assertThat
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertThrows
import org.junit.Test

/** Actual bridge ownership policy tests, not Android Looper/Binder/SurfaceControl transport proof. */
class ManagedWindowControlOwnershipTest {
    private data class Root(val name: String)

    @Test
    fun onlyOneExactRootPinCanReleaseAndForeignEqualValuesAreNotOwners() {
        val ownership = ManagedWindowControlOwnership<Root>()
        val own = Root("R1")
        var releases = 0
        assertThat(ownership.releaseAfterDispatch(own) { releases++ }).isFalse()
        assertThat(ownership.pin(own)).isTrue()
        assertThat(ownership.pin(own)).isFalse()
        assertThat(ownership.pin(Root("foreign"))).isFalse()
        assertThat(ownership.releaseAfterDispatch(Root("R1")) { releases++ }).isFalse()
        assertThat(ownership.releaseAfterDispatch(own) { releases++ }).isTrue()
        assertThat(releases).isEqualTo(1)
    }

    @Test
    fun sharedAfterDispatchOperationReleasesForNormalAndExceptionalCompletion() {
        val ownership = ManagedWindowControlOwnership<Root>()
        val own = Root("R1")
        ownership.pin(own)
        var releases = 0
        assertThat(ownership.releaseAfterDispatch(own) { releases++ }).isTrue()
        val original = IllegalStateException("original dispatch failure")
        val caught = assertThrows(IllegalStateException::class.java) {
            try {
                throw original
            } finally {
                // Both real Observer completion methods invoke this same production policy operation.
                assertThat(ownership.releaseAfterDispatch(own) { releases++ }).isTrue()
            }
        }
        assertThat(caught).isSameInstanceAs(original)
        assertThat(releases).isEqualTo(2)
    }

    @Test
    fun releaseRunsOutsideOwnershipLockAndCloseRetainsLateQueuedOwnRoot() {
        val ownership = ManagedWindowControlOwnership<Root>()
        val own = Root("R1")
        ownership.pin(own)
        val worker = Executors.newSingleThreadExecutor()
        var releases = 0
        try {
            assertThat(ownership.releaseAfterDispatch(own) {
                // This would time out if release held the pin lock across native cleanup.
                worker.submit { ownership.close() }.get(5, TimeUnit.SECONDS)
                releases++
            }).isTrue()
            assertThat(ownership.pin(Root("replacement"))).isFalse()
            assertThat(ownership.releaseAfterDispatch(Root("foreign")) { releases++ }).isFalse()
            assertThat(ownership.releaseAfterDispatch(own) { releases++ }).isTrue()
            assertThat(releases).isEqualTo(2)
        } finally {
            worker.shutdownNow()
        }
    }

    @Test
    fun closeBeforePinIsTerminalAndCannotAcquireAQueuedForeignRoot() {
        val ownership = ManagedWindowControlOwnership<Root>()
        val candidate = Root("R1")
        ownership.close()
        ownership.close()
        assertThat(ownership.pin(candidate)).isFalse()
        assertThat(ownership.releaseAfterDispatch(candidate) { error("unowned release") }).isFalse()
    }

    @Test
    fun releaseFailureRetainsItsOriginalCauseAndCannotReplaceTheRoot() {
        val ownership = ManagedWindowControlOwnership<Root>()
        val own = Root("R1")
        ownership.pin(own)
        val original = IllegalStateException("native release failure")
        val caught = assertThrows(IllegalStateException::class.java) {
            ownership.releaseAfterDispatch(own) { throw original }
        }
        assertThat(caught).isSameInstanceAs(original)
        ownership.close()
        assertThat(ownership.pin(Root("replacement"))).isFalse()
        assertThat(ownership.releaseAfterDispatch(own) {}).isTrue()
    }
}
