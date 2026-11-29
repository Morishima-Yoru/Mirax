package me.trinitrix.mirax.wfd

import android.graphics.SurfaceTexture
import android.media.MediaCodec
import android.media.MediaFormat
import android.os.Handler
import android.view.Surface
import com.google.common.truth.Truth.assertThat
import me.trinitrix.mirax.wfd.rtsp.SpsParser
import org.junit.Test

/**
 * Material review 01 counterexamples (M1..M5, M7) for the PLY-013 final batch.
 *
 * Each test is written against the reviewed candidate as it stands, so a failing
 * assertion here reproduces a specific review finding. Fixtures are syntax-level
 * bitwriter output, never decodable video.
 */
class Material2RemediationTest {

    private class CapacityCodec : AvcCodecInput {
        override val name: String = "test.capacity"
        var failAll: Boolean = false
        var capacityOnFail: Int = -1
        var lastPesSequence: Long = -1L
        val queued = mutableListOf<Long>()

        override var lastInputCapacityBytes: Int = -1
            private set

        override fun configure(format: MediaFormat, surface: Surface) {}
        override fun start() {}
        override fun setOutputSurface(surface: Surface) {}

        override fun queueInput(
            bytes: ByteArray,
            ptsUs: Long,
            flags: Int,
            traceSessionId: Long,
            traceGeneration: Long,
            pesSequence: Long,
            codecGeneration: Long,
        ): Boolean {
            if (failAll) {
                lastInputCapacityBytes = capacityOnFail
                return false
            }
            lastInputCapacityBytes = -1
            queued.add(ptsUs)
            lastPesSequence = pesSequence
            return true
        }

        override fun dequeueOutputBuffer(info: MediaCodec.BufferInfo, timeoutUs: Long): Int = -1
        override fun releaseOutputBuffer(index: Int, render: Boolean) {}
        override fun setOnFrameRenderedListener(listener: MediaCodec.OnFrameRenderedListener?, handler: Handler?) {}
        override fun stop() {}
        override fun release() {}
    }

    private fun surface(): Surface = object : Surface(SurfaceTexture(0)) {
        override fun isValid(): Boolean = true
    }

    private fun awaitUntil(what: String, condition: () -> Boolean) {
        val deadline = System.nanoTime() + 5_000_000_000L
        while (System.nanoTime() < deadline) {
            if (condition()) return
            Thread.sleep(5L)
        }
        throw AssertionError("timed out waiting for $what")
    }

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

    private fun parsePps(pps: ByteArray): SpsParser.PpsInfo? {
        val nal = AvcTestBytes.body(pps)
        return SpsParser.parsePps(nal, 0, nal.size)
    }

    /** M1: a null buffer must not be charged as a permanent zero-capacity ring. */
    @Test
    fun unknownCapacity_keepsUnitPending_andPreservesPtsAndIdentity() {
        val codec = CapacityCodec()
        val decoder = H264SurfaceDecoder(
            requestUptimeMillis = { 10_000L },
            createCodecInput = { codec },
            elapsedRealtimeMillis = { 1_000L },
        )
        val output = surface()
        decoder.setFormat(16, 16, 30)
        decoder.attachSurface(output)

        codec.failAll = true
        codec.capacityOnFail = -1 // production sentinel for "no buffer at all"
        val au = AvcTestBytes.au(
            AvcTestBytes.sps(0),
            AvcTestBytes.pps(0, 0),
            AvcTestBytes.slice(0, 5),
        )
        decoder.submitAccessUnit(au, 900L, 1L, 42L)

        // Unknown capacity is a retry, not a ring the device can never grow.
        assertThat(decoder.pendingFrames).isEqualTo(1)
        assertThat(decoder.isAwaitingKeyframe).isFalse()

        codec.failAll = false
        awaitUntil("the pending unit to reach the codec") { codec.queued.size == 1 }
        assertThat(codec.queued[0]).isEqualTo(0L)
        assertThat(codec.lastPesSequence).isEqualTo(42L)
        assertThat(decoder.pendingFrames).isEqualTo(0)
    }

    /** M1b: a ring the device really reports as too small still drops the unit visibly. */
    @Test
    fun trueSmallCapacity_stillDropsUnitAndAsksForKeyframe() {
        val codec = CapacityCodec()
        var keyframeRequests = 0
        val decoder = H264SurfaceDecoder(
            requestUptimeMillis = { 10_000L },
            createCodecInput = { codec },
            elapsedRealtimeMillis = { 1_000L },
        )
        decoder.onNeedKeyframe = { keyframeRequests++ }
        decoder.setFormat(16, 16, 30)
        decoder.attachSurface(surface())

        codec.failAll = true
        codec.capacityOnFail = 8
        decoder.submitAccessUnit(
            AvcTestBytes.au(
                AvcTestBytes.sps(0),
                AvcTestBytes.pps(0, 0),
                AvcTestBytes.slice(0, 5),
            ),
        )

        assertThat(decoder.pendingFrames).isEqualTo(0)
        assertThat(decoder.isAwaitingKeyframe).isTrue()
        assertThat(keyframeRequests).isGreaterThan(0)
    }

    /** M2: an SPS update that makes the merged CSD exceed 2 MB must be isolated. */
    @Test
    fun spsUpdatePushingCombinedCsdOverLimit_isRejectedBeforeBinding() {
        val store = AvcParameterStore()
        assertThat(addSps(store, AvcTestBytes.sps(0))).isTrue()
        assertThat(addPps(store, padded(AvcTestBytes.pps(0, 0), 600_000))).isTrue()
        val initial = store.resolveAndPin(picture(0))
        assertThat(initial).isNotNull()
        initial?.unpin(store)

        // Still a syntactically valid SPS: only zero trailing_zero_8bits follows
        // rbsp_trailing_bits, and the 1x1 geometry is unchanged.
        val bigSps = padded(AvcTestBytes.sps(0), 1_500_000)
        assertThat(addSps(store, bigSps)).isTrue()

        // 1.5 MB + 0.6 MB cannot be one 2 MB codec input buffer.
        assertThat(store.resolveAndPin(picture(0))).isNull()
    }

    /** M2b: bytes after rbsp_trailing_bits must be zero, otherwise the NAL is junk. */
    @Test
    fun trailingNonZeroJunkAfterRbspTrailingBits_isRejected() {
        val base = AvcTestBytes.body(AvcTestBytes.sps(0))
        val junk = base + byteArrayOf(0x7F)
        assertThat(SpsParser.parseSps(junk, 0, junk.size)).isNull()

        val zeroTail = padded(base, base.size + 16)
        assertThat(SpsParser.parseSps(zeroTail, 0, zeroTail.size)).isNotNull()
    }

    /** M3: one legal SPS resend must not restore a sibling id that was never resent. */
    @Test
    fun unreadableSps_doesNotRestoreOtherIdUntilThatIdIsResent() {
        val store = AvcParameterStore()
        assertThat(addSps(store, AvcTestBytes.sps(0))).isTrue()
        assertThat(addPps(store, AvcTestBytes.pps(0, 0))).isTrue()
        assertThat(addSps(store, AvcTestBytes.sps(5))).isTrue()
        assertThat(addPps(store, AvcTestBytes.pps(5, 5))).isTrue()
        store.resolveAndPin(picture(0))?.unpin(store)
        store.resolveAndPin(picture(5))?.unpin(store)

        val unreadable = byteArrayOf(0x67, 0x42, 0x00)
        assertThat(store.onSps(unreadable, 0, unreadable.size)).isNull()

        assertThat(addSps(store, AvcTestBytes.sps(0))).isTrue()
        val idZero = store.resolveAndPin(picture(0))
        assertThat(idZero).isNotNull()
        idZero?.unpin(store)

        // SPS 5 was never resent after the unreadable event: borrowing it is stale.
        assertThat(store.resolveAndPin(picture(5))).isNull()

        assertThat(addSps(store, AvcTestBytes.sps(5))).isTrue()
        val idFive = store.resolveAndPin(picture(5))
        assertThat(idFive).isNotNull()
        idFive?.unpin(store)
    }

    /** M4: a same-id same-size update near the 8 MiB cap must reclaim before judging. */
    @Test
    fun nearCapSameIdSpsUpdate_reclaimsOldBytesFirst() {
        val store = AvcParameterStore()
        val size = 1_600_000
        assertThat(addSps(store, padded(AvcTestBytes.sps(0), size))).isTrue()
        assertThat(addPps(store, AvcTestBytes.pps(0, 0))).isTrue()
        for (id in 1 until 5) {
            assertThat(addSps(store, padded(AvcTestBytes.sps(id), size))).isTrue()
        }
        assertThat(store.memoryBytes).isAtMost(AvcParameterStore.MAX_MEMORY_BYTES.toLong())

        // Replacing the same id releases its old copy, so the cap still has room.
        assertThat(addSps(store, padded(AvcTestBytes.sps(0, widthMbs = 2, heightMbs = 2), size)))
            .isTrue()
        val bound = store.resolveAndPin(picture(0))
        assertThat(bound).isNotNull()
        bound?.unpin(store)
    }

    /** M4b: a pinned version cannot be reclaimed, so a near-cap update must still fail. */
    @Test
    fun pinnedVersionBytes_areNotReclaimable_soOverCapUpdateFails() {
        val store = AvcParameterStore()
        val size = 1_600_000
        assertThat(addSps(store, padded(AvcTestBytes.sps(0), size))).isTrue()
        assertThat(addPps(store, AvcTestBytes.pps(0, 0))).isTrue()
        val pinned = store.resolveAndPin(picture(0))
        assertThat(pinned).isNotNull()
        for (id in 1 until 5) {
            assertThat(addSps(store, padded(AvcTestBytes.sps(id), size))).isTrue()
        }

        // The old copy of id 0 is pinned, so replacing it needs 1.6 MB more than fits.
        assertThat(addSps(store, padded(AvcTestBytes.sps(0, widthMbs = 2, heightMbs = 2), size)))
            .isFalse()
        assertThat(store.resolveAndPin(picture(0))).isNull()

        // The in-flight picture keeps its own versions and releases cleanly.
        pinned?.unpin(store)
        assertThat(store.memoryBytes).isAtMost(AvcParameterStore.MAX_MEMORY_BYTES.toLong())
    }

    /** M4c: the same reclaim-first rule applies to the 336-version cap. */
    @Test
    fun nearVersionCapSameIdUpdate_reclaimsOldVersionFirst() {
        val store = AvcParameterStore()
        for (id in 0 until AvcParameterStore.MAX_SPS_COUNT) {
            assertThat(addSps(store, AvcTestBytes.sps(id))).isTrue()
        }
        for (id in 0 until AvcParameterStore.MAX_PPS_COUNT) {
            assertThat(addPps(store, AvcTestBytes.pps(id, id % AvcParameterStore.MAX_SPS_COUNT)))
                .isTrue()
        }

        val pins = mutableListOf<AvcParameterStore.ActiveConfig?>()
        pins += (0 until 24).map { store.resolveAndPin(picture(it)) }
        for (id in 0 until 24) {
            assertThat(addSps(store, AvcTestBytes.sps(id, widthMbs = 2, heightMbs = 2))).isTrue()
        }
        pins += (0 until 24).map { store.resolveAndPin(picture(it)) }
        for (id in 0 until 24) {
            assertThat(addSps(store, AvcTestBytes.sps(id, widthMbs = 3, heightMbs = 3))).isTrue()
        }
        assertThat(store.versionCount).isEqualTo(AvcParameterStore.MAX_ACTIVE_VERSIONS)

        // Replacing an unpinned current version does not grow the count.
        assertThat(addSps(store, AvcTestBytes.sps(31, widthMbs = 4, heightMbs = 4))).isTrue()
        assertThat(store.versionCount).isEqualTo(AvcParameterStore.MAX_ACTIVE_VERSIONS)

        pins.forEach { it?.unpin(store) }
    }

    /** M7: PPS syntax ranges from 7.4.2.2 that need no SPS context. */
    @Test
    fun ppsNumRefIdxAndChromaQpOffsets_areBounded() {
        assertThat(parsePps(AvcTestBytes.ppsWith(numRefIdxL0Minus1 = 32))).isNull()
        assertThat(parsePps(AvcTestBytes.ppsWith(numRefIdxL0Minus1 = 31))).isNotNull()
        assertThat(parsePps(AvcTestBytes.ppsWith(numRefIdxL1Minus1 = 32))).isNull()
        assertThat(parsePps(AvcTestBytes.ppsWith(numRefIdxL1Minus1 = 31))).isNotNull()

        assertThat(parsePps(AvcTestBytes.ppsWith(chromaQpIndexOffset = -13))).isNull()
        assertThat(parsePps(AvcTestBytes.ppsWith(chromaQpIndexOffset = -12))).isNotNull()
        assertThat(parsePps(AvcTestBytes.ppsWith(chromaQpIndexOffset = 12))).isNotNull()
        assertThat(parsePps(AvcTestBytes.ppsWith(chromaQpIndexOffset = 13))).isNull()

        assertThat(parsePps(AvcTestBytes.ppsWith(secondChromaQpIndexOffset = -13))).isNull()
        assertThat(parsePps(AvcTestBytes.ppsWith(secondChromaQpIndexOffset = 12))).isNotNull()
    }

    /** M7b: QP offsets are bounded by QpBdOffsetY, which only the SPS knows. */
    @Test
    fun ppsPicInitQpOffset_isBoundedAgainstSpsBitDepth() {
        val store = AvcParameterStore()
        assertThat(addSps(store, AvcTestBytes.sps(0))).isTrue() // 8-bit, QpBdOffsetY 0

        // -(26 + 0) is the 8-bit floor: -27 is out of range for this SPS.
        assertThat(addPps(store, AvcTestBytes.ppsWith(picInitQpMinus26 = -27))).isFalse()
        assertThat(addPps(store, AvcTestBytes.ppsWith(picInitQpMinus26 = -26))).isTrue()

        // 10-bit SPS widens the floor to -(26 + 12).
        val highStore = AvcParameterStore()
        assertThat(addSps(highStore, AvcTestBytes.highSpsWithBitDepth(2))).isTrue()
        assertThat(addPps(highStore, AvcTestBytes.ppsWith(picInitQpMinus26 = -38))).isTrue()

        val wideStore = AvcParameterStore()
        assertThat(addSps(wideStore, AvcTestBytes.highSpsWithBitDepth(2))).isTrue()
        assertThat(addPps(wideStore, AvcTestBytes.ppsWith(picInitQpMinus26 = -39))).isFalse()

        val qsStore = AvcParameterStore()
        assertThat(addSps(qsStore, AvcTestBytes.sps(0))).isTrue()
        assertThat(addPps(qsStore, AvcTestBytes.ppsWith(picInitQsMinus26 = -27))).isFalse()
        assertThat(addPps(qsStore, AvcTestBytes.ppsWith(picInitQsMinus26 = -26))).isTrue()
    }
}
