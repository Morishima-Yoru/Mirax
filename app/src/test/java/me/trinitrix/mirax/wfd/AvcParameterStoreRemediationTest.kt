package me.trinitrix.mirax.wfd

import com.google.common.truth.Truth.assertThat
import me.trinitrix.mirax.wfd.rtsp.SpsParser
import org.junit.Test

/**
 * Counterexamples for the PLY-013 initial review: resource accounting of
 * unresolved PPS, stale binding isolation, dependent PPS revalidation, merged
 * CSD size, and parser value ranges.
 *
 * Store entry points take a NAL body without the Annex B start code; access
 * units passed to `resolveAndPin` keep their start codes.
 */
class AvcParameterStoreRemediationTest {

    private fun padded(nal: ByteArray, size: Int): ByteArray {
        val out = ByteArray(size)
        System.arraycopy(nal, 0, out, 0, nal.size)
        return out
    }

    private fun addSps(store: AvcParameterStore, sps: ByteArray): Boolean {
        val nal = AvcTestBytes.body(sps)
        return store.onSps(nal, 0, nal.size) != null
    }

    private fun addPps(store: AvcParameterStore, pps: ByteArray): Boolean {
        val nal = AvcTestBytes.body(pps)
        return store.onPps(nal, 0, nal.size)
    }

    private fun picture(ppsId: Int): ByteArray = AvcTestBytes.slice(ppsId)

    /** N2: a PPS awaiting a missing SPS is still retained data and must be budgeted. */
    @Test
    fun orphanPps_countsAgainstBudget_rejectsPastCap() {
        val store = AvcParameterStore()
        var rejected = false
        for (ppsId in 0 until 6) {
            val orphan = padded(AvcTestBytes.pps(ppsId, 5), 1_900_000)
            if (!addPps(store, orphan)) {
                rejected = true
            }
            assertThat(store.memoryBytes).isAtMost(AvcParameterStore.MAX_MEMORY_BYTES.toLong())
        }
        assertThat(rejected).isTrue()
    }

    /** N3: a new PPS for a known id pointing at a missing SPS must not borrow the old pair. */
    @Test
    fun sameIdPpsPointingAtMissingSps_doesNotBorrowOldBinding() {
        val store = AvcParameterStore()
        assertThat(addSps(store, AvcTestBytes.sps(0))).isTrue()
        assertThat(addPps(store, AvcTestBytes.pps(0, 0))).isTrue()
        assertThat(store.resolveAndPin(picture(0))).isNotNull()

        addPps(store, AvcTestBytes.pps(0, 3)) // SPS 3 never arrives

        assertThat(store.resolveAndPin(picture(0))).isNull()
    }

    /** N4: an unreadable SPS id isolates new bindings but never breaks in-flight pins. */
    @Test
    fun unreadableSpsId_isolatesNewBindings_keepsPinnedVersionUsable() {
        val store = AvcParameterStore()
        assertThat(addSps(store, AvcTestBytes.sps(0))).isTrue()
        assertThat(addPps(store, AvcTestBytes.pps(0, 0))).isTrue()
        val inFlight = store.resolveAndPin(picture(0))
        assertThat(inFlight).isNotNull()

        val unreadable = byteArrayOf(0x67, 0x42, 0x00)
        assertThat(store.onSps(unreadable, 0, unreadable.size)).isNull()

        // Contract §2: no silent reuse of the old global state for a new picture.
        assertThat(store.resolveAndPin(picture(0))).isNull()
        // The already-bound picture keeps its own versions and releases cleanly.
        inFlight?.unpin(store)
        assertThat(store.memoryBytes).isGreaterThan(0L)

        // One valid resend ends the bounded isolation without resending all ids.
        val validBody = AvcTestBytes.body(AvcTestBytes.sps(0))
        val off = 3
        val backing = ByteArray(off + validBody.size + 2)
        System.arraycopy(validBody, 0, backing, off, validBody.size)
        backing[0] = 0x5A.toByte()
        backing[backing.size - 1] = 0xA5.toByte()
        val parsesBeforePrefix = store.spsParseCount
        assertThat(store.onSps(backing, off, 5)).isNull()
        assertThat(store.spsParseCount).isEqualTo(parsesBeforePrefix + 1)
        assertThat(store.resolveAndPin(picture(0))).isNull()

        val versionsBeforeResend = store.versionCount
        val bytesBeforeResend = store.memoryBytes
        assertThat(store.onSps(backing, off, validBody.size)).isNotNull()
        assertThat(store.spsParseCount).isEqualTo(parsesBeforePrefix + 1)
        assertThat(store.versionCount).isEqualTo(versionsBeforeResend)
        assertThat(store.memoryBytes).isEqualTo(bytesBeforeResend)
        val recovered = store.resolveAndPin(picture(0))
        assertThat(recovered).isNotNull()
        recovered?.unpin(store)
    }

    /** N4: a resent usable pair alone must restore service without resending all ids. */
    @Test
    fun unreadableSpsId_recoversFromResentUsedPair() {
        val store = AvcParameterStore()
        val sps = AvcTestBytes.sps(0)
        val pps = AvcTestBytes.pps(0, 0)
        assertThat(addSps(store, sps)).isTrue()
        assertThat(addPps(store, pps)).isTrue()

        val unreadable = byteArrayOf(0x67, 0x42, 0x00)
        store.onSps(unreadable, 0, unreadable.size)

        assertThat(addSps(store, sps)).isTrue()
        assertThat(addPps(store, pps)).isTrue()
        val recovered = store.resolveAndPin(picture(0))
        assertThat(recovered).isNotNull()
        recovered?.unpin(store)
    }

    /** N10: FMO map units must match the referenced SPS picture size. */
    @Test
    fun fmoMapUnitsMismatchingSpsSize_isRejected() {
        val store = AvcParameterStore()
        assertThat(addSps(store, AvcTestBytes.sps(0, widthMbs = 1, heightMbs = 1))).isTrue()
        addPps(store, AvcTestBytes.pps(0, 0, fmoMapUnits = 4))

        assertThat(store.resolveAndPin(picture(0))).isNull()
    }

    /** N6: an SPS update must revalidate the PPS that depend on it. */
    @Test
    fun spsUpdate_revalidatesDependentPps() {
        val store = AvcParameterStore()
        assertThat(addSps(store, AvcTestBytes.sps(0, widthMbs = 1, heightMbs = 1))).isTrue()
        assertThat(addPps(store, AvcTestBytes.pps(0, 0, fmoMapUnits = 1))).isTrue()
        assertThat(store.resolveAndPin(picture(0))).isNotNull()

        assertThat(addSps(store, AvcTestBytes.sps(0, widthMbs = 2, heightMbs = 1))).isTrue()

        assertThat(store.resolveAndPin(picture(0))).isNull()
    }

    /** N9: the merged CSD is one codec buffer and must fit the 2 MB NAL limit. */
    @Test
    fun combinedCsdOverLimit_isRejectedBeforeBinding() {
        val store = AvcParameterStore()
        assertThat(addSps(store, padded(AvcTestBytes.sps(0), 1_400_000))).isTrue()
        assertThat(addPps(store, padded(AvcTestBytes.pps(0, 0), 700_000))).isFalse()

        assertThat(store.resolveAndPin(picture(0))).isNull()
    }

    /** N10: scaling list delta_scale is an se(v) limited to [-128, 127]. */
    @Test
    fun scalingListDeltaOutsideSyntaxRange_isRejected() {
        val tooLarge = AvcTestBytes.body(AvcTestBytes.highSpsWithScalingDelta(200))
        assertThat(SpsParser.parseSps(tooLarge, 0, tooLarge.size)).isNull()

        val maxAllowed = AvcTestBytes.body(AvcTestBytes.highSpsWithScalingDelta(127))
        assertThat(SpsParser.parseSps(maxAllowed, 0, maxAllowed.size)).isNotNull()

        val minAllowed = AvcTestBytes.body(AvcTestBytes.highSpsWithScalingDelta(-128))
        assertThat(SpsParser.parseSps(minAllowed, 0, minAllowed.size)).isNotNull()
    }

    /** N5: a legal `00 00 03` past the old 64-byte window must not reject the AU. */
    @Test
    fun slicePrefixEpbBeyondOldWindow_isAccepted() {
        val store = AvcParameterStore()
        assertThat(addSps(store, AvcTestBytes.sps(0))).isTrue()
        assertThat(addPps(store, AvcTestBytes.pps(0, 0))).isTrue()

        val slice = AvcTestBytes.wrap(AvcTestBytes.sliceWithPrefixEpbTail(0))
        val sliceNal = AvcTestBytes.body(slice)
        assertThat(SpsParser.parseSliceHeader(sliceNal, 0, sliceNal.size)).isNotNull()
        assertThat(store.resolveAndPin(slice)).isNotNull()
    }

    /** Byte-identical PPS resends with the same SPS must not pay a full parse each time. */
    @Test
    fun duplicatePps_reusesValidationWithoutFullParse() {
        val store = AvcParameterStore()
        val sps = AvcTestBytes.sps(0, widthMbs = 1, heightMbs = 1)
        val ppsBody = AvcTestBytes.body(AvcTestBytes.pps(0, 0, fmoMapUnits = 1))
        val off = 2
        val backing = ByteArray(off + ppsBody.size + 1)
        System.arraycopy(ppsBody, 0, backing, off, ppsBody.size)
        backing[0] = 0x5A.toByte()
        backing[backing.size - 1] = 0xA5.toByte()
        assertThat(addSps(store, sps)).isTrue()
        assertThat(store.onPps(backing, off, ppsBody.size)).isTrue()
        val parsesAfterInstall = store.ppsParseCount
        val versionsAfterInstall = store.versionCount
        val bytesAfterInstall = store.memoryBytes
        val boundBefore = store.resolveAndPin(picture(0))
        assertThat(boundBefore).isNotNull()
        val csdBefore = requireNotNull(boundBefore).consolidatedCsd()
        requireNotNull(boundBefore).unpin(store)

        repeat(32) { assertThat(store.onPps(backing, off, ppsBody.size)).isTrue() }
        backing.fill(0x11.toByte())

        assertThat(store.ppsParseCount).isEqualTo(parsesAfterInstall)
        assertThat(store.versionCount).isEqualTo(versionsAfterInstall)
        assertThat(store.memoryBytes).isEqualTo(bytesAfterInstall)
        val boundAfter = store.resolveAndPin(picture(0))
        assertThat(boundAfter).isNotNull()
        val csdAfter = requireNotNull(boundAfter).consolidatedCsd()
        assertThat(csdAfter).isEqualTo(csdBefore)
        val spsBody = AvcTestBytes.body(sps)
        val ppsStart = 4 + spsBody.size + 4
        assertThat(csdAfter.size).isEqualTo(ppsStart + ppsBody.size)
        assertThat(csdAfter.copyOfRange(ppsStart, ppsStart + ppsBody.size)).isEqualTo(ppsBody)
        requireNotNull(boundAfter).unpin(store)
    }

    /** Re-announcing the identical PPS after the same SPS id changes still fully revalidates. */
    @Test
    fun identicalPpsAfterSpsUpdate_revalidatesAndRejectsOnFmoMismatch() {
        val store = AvcParameterStore()
        val pps = AvcTestBytes.pps(0, 0, fmoMapUnits = 2)
        assertThat(addSps(store, AvcTestBytes.sps(0, widthMbs = 2, heightMbs = 1))).isTrue()
        assertThat(addPps(store, pps)).isTrue()
        assertThat(store.resolveAndPin(picture(0))).isNotNull()

        assertThat(addSps(store, AvcTestBytes.sps(0, widthMbs = 1, heightMbs = 1))).isTrue()

        val parsesBefore = store.ppsParseCount
        assertThat(addPps(store, pps)).isFalse()
        assertThat(store.ppsParseCount).isEqualTo(parsesBefore + 1)
        assertThat(store.resolveAndPin(picture(0))).isNull()
    }

    /** N11: every SPS id 0..31 and PPS id 0..255 is addressable. */
    @Test
    fun fullIdRange_isAccepted() {
        val store = AvcParameterStore()
        for (id in 0 until AvcParameterStore.MAX_SPS_COUNT) {
            assertThat(addSps(store, AvcTestBytes.sps(id))).isTrue()
        }
        for (id in 0 until AvcParameterStore.MAX_PPS_COUNT) {
            assertThat(addPps(store, AvcTestBytes.pps(id, id % AvcParameterStore.MAX_SPS_COUNT)))
                .isTrue()
        }
        assertThat(store.versionCount).isEqualTo(
            AvcParameterStore.MAX_SPS_COUNT + AvcParameterStore.MAX_PPS_COUNT,
        )
    }

    /** Pending PPS from a borrowed slice keeps exact length, then reuses an equal duplicate. */
    @Test
    fun pendingPpsBorrowedSlice_distinguishesLength_reusesEqualDuplicate() {
        val store = AvcParameterStore()
        val body = AvcTestBytes.body(AvcTestBytes.pps(0, 5))
        val off = 3
        val trailer = 0x7F.toByte()
        val backing = ByteArray(off + body.size + 1)
        System.arraycopy(body, 0, backing, off, body.size)
        backing[backing.size - 1] = trailer
        assertThat(store.onPps(backing, off, body.size + 1)).isTrue()
        assertThat(store.onPps(backing, off, body.size)).isTrue()

        val duplicateBacking = backing.copyOf()
        assertThat(store.onPps(duplicateBacking, off, body.size)).isTrue()
        backing.fill(0x11.toByte())
        duplicateBacking.fill(0x22.toByte())

        assertThat(addSps(store, AvcTestBytes.sps(5))).isTrue()
        val spsBody = AvcTestBytes.body(AvcTestBytes.sps(5))
        val bound = store.resolveAndPin(picture(0))
        assertThat(bound).isNotNull()
        val csd = requireNotNull(bound).consolidatedCsd()
        val ppsStart = 4 + spsBody.size + 4
        assertThat(csd.size).isEqualTo(ppsStart + body.size)
        assertThat(csd.copyOfRange(ppsStart, ppsStart + body.size)).isEqualTo(body)
        requireNotNull(bound).unpin(store)
    }
}
