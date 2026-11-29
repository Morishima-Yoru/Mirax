package me.trinitrix.mirax.wfd

import com.google.common.truth.Truth.assertThat
import org.junit.Test

/**
 * Resource-accounting and promotion-timing counterexamples for the PLY-013 final batch.
 *
 * Every byte assertion recomputes the live owned-payload total from the sizes the
 * test actually submitted, so a double-counted or negative correction cannot be
 * hidden behind an `isAtMost(cap)` bound. Version assertions are exact for the same
 * reason: a bookkeeping drift must show up as a wrong count, not just a smaller one.
 */
class Material2AccountingTest {

    private fun padded(nal: ByteArray, size: Int): ByteArray {
        val out = ByteArray(size)
        System.arraycopy(nal, 0, out, 0, nal.size)
        return out
    }

    private fun body(nal: ByteArray): ByteArray = AvcTestBytes.body(nal)

    private fun addSps(store: AvcParameterStore, nal: ByteArray): Boolean {
        val b = body(nal)
        return store.onSps(b, 0, b.size) != null
    }

    private fun addPps(store: AvcParameterStore, nal: ByteArray): Boolean {
        val b = body(nal)
        return store.onPps(b, 0, b.size)
    }

    /** A: a same-id PPS replaced by an orphan must not release its bytes twice. */
    @Test
    fun currentPpsReplacedByOrphan_keepsExactLivePayload() {
        val store = AvcParameterStore()
        val sps = body(AvcTestBytes.sps(0))
        val pps = padded(body(AvcTestBytes.pps(0, 0)), 40_000)
        val orphan = padded(body(AvcTestBytes.pps(0, 5)), 60_000)
        assertThat(store.onSps(sps, 0, sps.size)).isNotNull()
        assertThat(store.onPps(pps, 0, pps.size)).isTrue()
        assertThat(store.memoryBytes).isEqualTo((sps.size + pps.size).toLong())

        // SPS 5 was never delivered, so this copy can only wait as pending data.
        assertThat(store.onPps(orphan, 0, orphan.size)).isTrue()

        assertThat(store.memoryBytes).isEqualTo((sps.size + orphan.size).toLong())
        assertThat(store.versionCount).isEqualTo(2)
    }

    /** A: repeated orphan replacement for one id must stay byte- and version-exact. */
    @Test
    fun orphanPpsReplacedTwice_keepsExactPayloadAndVersions() {
        val store = AvcParameterStore()
        val sps5 = body(AvcTestBytes.sps(5))
        val first = padded(body(AvcTestBytes.pps(0, 5)), 100_000)
        val second = padded(body(AvcTestBytes.pps(0, 5)), 120_000)

        assertThat(store.onPps(first, 0, first.size)).isTrue()
        assertThat(store.memoryBytes).isEqualTo(first.size.toLong())
        assertThat(store.versionCount).isEqualTo(1)

        assertThat(store.onPps(second, 0, second.size)).isTrue()
        assertThat(store.memoryBytes).isEqualTo(second.size.toLong())
        assertThat(store.versionCount).isEqualTo(1)

        // A late SPS makes the waiting copy usable; promotion stays exact.
        assertThat(store.onSps(sps5, 0, sps5.size)).isNotNull()
        val bound = store.resolveAndPin(AvcTestBytes.slice(0))
        assertThat(bound).isNotNull()
        assertThat(store.memoryBytes).isEqualTo((second.size + sps5.size).toLong())
        assertThat(store.versionCount).isEqualTo(2)
        bound?.unpin(store)
    }

    /** A: a rejected orphan hold must not touch pinned bytes, versions, or pins. */
    @Test
    fun rejectedOrphanHold_keepsPinnedStateIntact() {
        val store = AvcParameterStore()
        val sps0 = padded(body(AvcTestBytes.sps(0)), 1_500_000)
        val pps0 = padded(body(AvcTestBytes.pps(0, 0)), 400_000)
        assertThat(store.onSps(sps0, 0, sps0.size)).isNotNull()
        assertThat(store.onPps(pps0, 0, pps0.size)).isTrue()
        val pinned = store.resolveAndPin(AvcTestBytes.slice(0))
        assertThat(pinned).isNotNull()
        for (id in 1 until 5) {
            val nal = padded(body(AvcTestBytes.sps(id)), 1_500_000)
            assertThat(store.onSps(nal, 0, nal.size)).isNotNull()
        }
        val bytesBefore = store.memoryBytes
        val versionsBefore = store.versionCount
        assertThat(bytesBefore).isEqualTo(5L * 1_500_000L + 400_000L)

        // 7.9 MB + 0.6 MB cannot fit the 8 MiB store.
        val orphan = padded(body(AvcTestBytes.pps(5, 31)), 600_000)
        assertThat(store.onPps(orphan, 0, orphan.size)).isFalse()

        assertThat(store.memoryBytes).isEqualTo(bytesBefore)
        assertThat(store.versionCount).isEqualTo(versionsBefore)
        val again = store.resolveAndPin(AvcTestBytes.slice(0))
        assertThat(again).isNotNull()
        again?.unpin(store)
        pinned?.unpin(store)
        assertThat(store.memoryBytes).isEqualTo(bytesBefore)
    }

    /** A: promoting a waiting PPS charges its own copy once, never twice. */
    @Test
    fun pendingPpsPromotion_chargesPendingCopyOnce() {
        val store = AvcParameterStore()
        for (id in 0 until 5) {
            val nal = padded(body(AvcTestBytes.sps(id)), 1_500_000)
            assertThat(store.onSps(nal, 0, nal.size)).isNotNull()
        }
        val orphan = padded(body(AvcTestBytes.pps(0, 31)), 800_000)
        assertThat(addPps(store, orphan)).isTrue()
        assertThat(store.memoryBytes).isEqualTo(7_500_000L + 800_000L)

        val sps31 = body(AvcTestBytes.sps(31))
        assertThat(store.onSps(sps31, 0, sps31.size)).isNotNull()
        assertThat(store.memoryBytes).isEqualTo(7_500_000L + 800_000L + sps31.size)

        val bound = store.resolveAndPin(AvcTestBytes.slice(0))
        assertThat(bound).isNotNull()
        assertThat(store.memoryBytes).isEqualTo(7_500_000L + 800_000L + sps31.size)
        assertThat(store.versionCount).isEqualTo(7)
        bound?.unpin(store)
    }

    /** B: SPS arrival publishes metadata only; the waiting PPS parses once, at picture time. */
    @Test
    fun spsArrival_doesNotParseWaitingPps_andPictureParsesOnce() {
        val store = AvcParameterStore()
        val pps = body(AvcTestBytes.pps(0, 0))
        assertThat(store.onPps(pps, 0, pps.size)).isTrue()
        assertThat(store.ppsParseCount).isEqualTo(0)

        for (i in 0 until 4) {
            val sps = body(AvcTestBytes.sps(0, widthMbs = 1 + (i % 2)))
            assertThat(store.onSps(sps, 0, sps.size)).isNotNull()
            assertThat(store.ppsParseCount).isEqualTo(0)
        }
        val last = body(AvcTestBytes.sps(0, widthMbs = 3, heightMbs = 2))
        assertThat(store.onSps(last, 0, last.size)).isNotNull()
        assertThat(store.ppsParseCount).isEqualTo(0)

        val bound = store.resolveAndPin(AvcTestBytes.slice(0))
        assertThat(bound).isNotNull()
        assertThat(store.ppsParseCount).isEqualTo(1)
        // The merged CSD must carry the newest SPS, never an earlier version.
        assertThat(bound?.consolidatedCsd()?.size)
            .isEqualTo(4 + last.size + 4 + pps.size)

        val again = store.resolveAndPin(AvcTestBytes.slice(0))
        assertThat(again).isNotNull()
        assertThat(store.ppsParseCount).isEqualTo(1)
        again?.unpin(store)
        bound?.unpin(store)
    }

    /**
     * C: retired-but-pinned versions are tracked with typed lists, and releasing them
     * puts the payload back to exactly the live arrays that remain.
     */
    @Test
    fun pinnedRetiree_releasesExactlyOnUnpin() {
        val store = AvcParameterStore()
        val spsA = padded(body(AvcTestBytes.sps(0, widthMbs = 1)), 50_000)
        val ppsA = padded(body(AvcTestBytes.pps(0, 0)), 30_000)
        assertThat(store.onSps(spsA, 0, spsA.size)).isNotNull()
        assertThat(store.onPps(ppsA, 0, ppsA.size)).isTrue()
        val pinned = store.resolveAndPin(AvcTestBytes.slice(0))
        assertThat(pinned).isNotNull()
        val pinnedBytes = store.memoryBytes
        assertThat(pinnedBytes).isEqualTo(80_000L)

        // A newer SPS and a newer PPS retire both halves while they are still pinned.
        val spsB = padded(body(AvcTestBytes.sps(0, widthMbs = 2)), 60_000)
        val ppsB = padded(body(AvcTestBytes.pps(0, 0)), 40_000)
        assertThat(store.onSps(spsB, 0, spsB.size)).isNotNull()
        assertThat(store.onPps(ppsB, 0, ppsB.size)).isTrue()
        assertThat(store.memoryBytes).isEqualTo(80_000L + 60_000L + 40_000L)
        assertThat(store.versionCount).isEqualTo(4)

        // Dropping the old picture releases exactly the retired pair.
        pinned?.unpin(store)
        assertThat(store.memoryBytes).isEqualTo(60_000L + 40_000L)
        assertThat(store.versionCount).isEqualTo(2)

        // A second unpin of the same config cannot subtract the bytes twice.
        pinned?.unpin(store)
        assertThat(store.memoryBytes).isEqualTo(60_000L + 40_000L)
        assertThat(store.versionCount).isEqualTo(2)
    }
}
