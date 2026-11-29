package me.trinitrix.mirax.wfd

import com.google.common.truth.Truth.assertThat
import me.trinitrix.mirax.wfd.rtsp.SpsParser
import org.junit.Test

/**
 * Validates ITU-T H.264 syntax boundaries, EPB safety, FMO maps, and AvcParameterStore
 * memory/version lifecycle constraints according to ply013-contract.md v3.1.
 */
class H264ParameterLifecycleTest {

    @Test
    fun epbValidation_rejectsTruncatedAndInvalidSequences() {
        // Valid 0x00000300..03
        val validEpb = byteArrayOf(0, 0, 3, 0)
        val decoded = SpsParser.ebspToRbsp(validEpb, 0, validEpb.size)
        assertThat(decoded).isEqualTo(byteArrayOf(0, 0, 0))

        // Truncated at end: 0x000003 without following byte
        val truncated = byteArrayOf(0, 0, 3)
        var failed = false
        try {
            SpsParser.ebspToRbsp(truncated, 0, truncated.size)
        } catch (_: IllegalStateException) {
            failed = true
        }
        assertThat(failed).isTrue()

        // Invalid following byte: 0x00000304 (> 0x03)
        val invalidFollowing = byteArrayOf(0, 0, 3, 4)
        var invalidFailed = false
        try {
            SpsParser.ebspToRbsp(invalidFollowing, 0, invalidFollowing.size)
        } catch (_: IllegalStateException) {
            invalidFailed = true
        }
        assertThat(invalidFailed).isTrue()
    }

    @Test
    fun nalSizeCap_rejectsOver2MB() {
        val hugeNal = ByteArray(2_000_001)
        assertThat(SpsParser.parseSps(hugeNal, 0, hugeNal.size)).isNull()
        assertThat(SpsParser.parsePps(hugeNal, 0, hugeNal.size)).isNull()
        assertThat(SpsParser.parseAnnexB(hugeNal)).isNull()
    }

    @Test
    fun store_reclaimsUnpinnedVersions_underContinuousUpdates() {
        val store = AvcParameterStore()
        var lastBytes = 0

        // 400 distinct, individually valid SPS bodies with the same id.
        for (i in 0 until 400) {
            val nal = AvcTestBytes.body(AvcTestBytes.sps(0, widthMbs = 1 + (i % 300)))
            lastBytes = nal.size
            store.onSps(nal, 0, nal.size)
        }

        // Because unpinned old versions are reclaimed immediately, only one version remains.
        assertThat(store.versionCount).isEqualTo(1)
        assertThat(store.memoryBytes).isEqualTo(lastBytes.toLong())
    }

    @Test
    fun slicePpsInconsistency_withinSameAu_isRejected() {
        val store = AvcParameterStore()
        val fixture0 = javaClass.getResourceAsStream("/avc/baseline_id0_16x16.h264")!!.use { it.readBytes() }
        val fixture1 = javaClass.getResourceAsStream("/avc/baseline_id1_16x16.h264")!!.use { it.readBytes() }

        // Load SPS 0, PPS 0 and SPS 1, PPS 1
        store.onSps(fixture0, 0, 26)
        store.onPps(fixture0, 26, 9)
        store.onSps(fixture1, 0, 26)
        store.onPps(fixture1, 26, 9)

        val idrSlicePps0 = fixture0.copyOfRange(35, 224)
        val idrSlicePps1 = fixture1.copyOfRange(35, 224)

        // Concatenate two slices with different PPS IDs into one AU
        val mixedAu = ByteArray(idrSlicePps0.size + idrSlicePps1.size)
        System.arraycopy(idrSlicePps0, 0, mixedAu, 0, idrSlicePps0.size)
        System.arraycopy(idrSlicePps1, 0, mixedAu, idrSlicePps0.size, idrSlicePps1.size)

        // Must reject AU due to slice PPS inconsistency
        val config = store.resolveAndPin(mixedAu)
        assertThat(config).isNull()
    }
}
