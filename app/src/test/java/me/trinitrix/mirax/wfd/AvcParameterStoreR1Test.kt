package me.trinitrix.mirax.wfd

import android.graphics.SurfaceTexture
import android.media.MediaCodec
import android.media.MediaFormat
import android.os.Handler
import android.view.Surface
import com.google.common.truth.Truth.assertThat
import org.junit.Test

/**
 * Public behavioral counterexamples for R1: unknown-ID or corrupt PPS isolation.
 *
 * Verifies that unparsable or malformed PPS NAL units quarantine subsequent
 * pictures until the matching valid parameter set is resent, without
 * affecting already-pinned active configurations or leaking poison across reset.
 */
class AvcParameterStoreR1Test {

    private fun addSps(store: AvcParameterStore, sps: ByteArray): Boolean {
        val nal = AvcTestBytes.body(sps)
        return store.onSps(nal, 0, nal.size) != null
    }

    private fun addPps(store: AvcParameterStore, pps: ByteArray): Boolean {
        val nal = AvcTestBytes.body(pps)
        return store.onPps(nal, 0, nal.size)
    }

    private fun picture(ppsId: Int): ByteArray = AvcTestBytes.slice(ppsId)

    private class RecordingCodec : AvcCodecInput {
        override val name: String = "test.avc.decoder"
        val queued = mutableListOf<Pair<ByteArray, Int>>()

        override fun configure(format: MediaFormat, surface: Surface) {}
        override fun start() {}
        override fun setOutputSurface(surface: Surface) {}

        override var lastInputCapacityBytes: Int = -1
            private set

        override fun queueInput(
            bytes: ByteArray,
            ptsUs: Long,
            flags: Int,
            traceSessionId: Long,
            traceGeneration: Long,
            pesSequence: Long,
            codecGeneration: Long,
        ): Boolean {
            lastInputCapacityBytes = -1
            queued.add(bytes.copyOf() to flags)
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

    private fun newDecoder(codec: RecordingCodec, clock: java.util.function.LongSupplier): H264SurfaceDecoder =
        H264SurfaceDecoder(
            requestUptimeMillis = { clock.asLong },
            createCodecInput = { codec },
            elapsedRealtimeMillis = clock,
        )

    /**
     * Counterexample 1: corrupt PPS (08 C0 with nal_ref_idc=0) and truncated (68 00)
     * must quarantine new bindings, returning ConfigMissing instead of stale Pinned.
     */
    @Test
    fun corruptPps_quarantinesNewBindings_returnsConfigMissingInsteadOfStalePinned() {
        val store = AvcParameterStore()
        assertThat(addSps(store, AvcTestBytes.sps(0))).isTrue()
        assertThat(addPps(store, AvcTestBytes.pps(0, 0))).isTrue()
        assertThat(addSps(store, AvcTestBytes.sps(1))).isTrue()
        assertThat(addPps(store, AvcTestBytes.pps(1, 1))).isTrue()

        // Initially both 0 and 1 resolve cleanly.
        val init0 = store.resolve(picture(0))
        assertThat(init0).isInstanceOf(AvcParameterStore.ResolveResult.Pinned::class.java)
        (init0 as AvcParameterStore.ResolveResult.Pinned).config.unpin(store)

        val init1 = store.resolve(picture(1))
        assertThat(init1).isInstanceOf(AvcParameterStore.ResolveResult.Pinned::class.java)
        (init1 as AvcParameterStore.ResolveResult.Pinned).config.unpin(store)

        // 1a: Corrupt PPS with nal_ref_idc=0 (0x08, 0xC0)
        val bad08C0 = byteArrayOf(0x08, 0xC0.toByte())
        assertThat(store.onPps(bad08C0, 0, bad08C0.size)).isFalse()

        // Subsequent picture must return ConfigMissing instead of stale Pinned.
        assertThat(store.resolve(picture(0))).isEqualTo(AvcParameterStore.ResolveResult.ConfigMissing)
        assertThat(store.resolveAndPin(picture(0))).isNull()
        assertThat(store.resolve(picture(1))).isEqualTo(AvcParameterStore.ResolveResult.ConfigMissing)
        assertThat(store.resolveAndPin(picture(1))).isNull()

        // Recover both configurations
        assertThat(addPps(store, AvcTestBytes.pps(0, 0))).isTrue()
        assertThat(addPps(store, AvcTestBytes.pps(1, 1))).isTrue()
        val rec0 = store.resolve(picture(0))
        assertThat(rec0).isInstanceOf(AvcParameterStore.ResolveResult.Pinned::class.java)
        (rec0 as AvcParameterStore.ResolveResult.Pinned).config.unpin(store)

        // 1b: Truncated PPS (0x68, 0x00)
        val truncated6800 = byteArrayOf(0x68, 0x00)
        assertThat(store.onPps(truncated6800, 0, truncated6800.size)).isFalse()

        assertThat(store.resolve(picture(0))).isEqualTo(AvcParameterStore.ResolveResult.ConfigMissing)
        assertThat(store.resolveAndPin(picture(0))).isNull()
        assertThat(store.resolve(picture(1))).isEqualTo(AvcParameterStore.ResolveResult.ConfigMissing)
        assertThat(store.resolveAndPin(picture(1))).isNull()
    }

    /**
     * Counterexample 2: resending only valid PPS0 recovers 0, while 1 remains quarantined;
     * resending PPS1 recovers 1. No global boolean mis-clear.
     */
    @Test
    fun quarantinedPps_recoveringOneId_doesNotClearQuarantineOnOtherId() {
        val store = AvcParameterStore()
        assertThat(addSps(store, AvcTestBytes.sps(0))).isTrue()
        assertThat(addPps(store, AvcTestBytes.pps(0, 0))).isTrue()
        assertThat(addSps(store, AvcTestBytes.sps(1))).isTrue()
        assertThat(addPps(store, AvcTestBytes.pps(1, 1))).isTrue()

        // Corrupt PPS quarantines new bindings
        val bad08C0 = byteArrayOf(0x08, 0xC0.toByte())
        assertThat(store.onPps(bad08C0, 0, bad08C0.size)).isFalse()
        assertThat(store.resolve(picture(0))).isEqualTo(AvcParameterStore.ResolveResult.ConfigMissing)
        assertThat(store.resolve(picture(1))).isEqualTo(AvcParameterStore.ResolveResult.ConfigMissing)

        // Resend ONLY valid PPS0
        assertThat(addPps(store, AvcTestBytes.pps(0, 0))).isTrue()

        // PPS 0 recovers
        val rec0 = store.resolve(picture(0))
        assertThat(rec0).isInstanceOf(AvcParameterStore.ResolveResult.Pinned::class.java)
        (rec0 as AvcParameterStore.ResolveResult.Pinned).config.unpin(store)

        // PPS 1 is STILL quarantined
        assertThat(store.resolve(picture(1))).isEqualTo(AvcParameterStore.ResolveResult.ConfigMissing)
        assertThat(store.resolveAndPin(picture(1))).isNull()

        // Resend PPS 1 -> only now does PPS 1 recover
        assertThat(addPps(store, AvcTestBytes.pps(1, 1))).isTrue()
        val rec1 = store.resolve(picture(1))
        assertThat(rec1).isInstanceOf(AvcParameterStore.ResolveResult.Pinned::class.java)
        (rec1 as AvcParameterStore.ResolveResult.Pinned).config.unpin(store)
    }

    /**
     * Counterexample 3: already pinned pair retains exact CSD/accounting across corrupt PPS,
     * unpin does not double-subtract, and public decoder rejects missing config without
     * feeding stale CSD/IDR to codec or requesting keyframe on config-only reject.
     */
    @Test
    fun alreadyPinnedPair_retainsExactCsdAndAccounting_andDecoderObservesConfigRejection() {
        val store = AvcParameterStore()
        assertThat(addSps(store, AvcTestBytes.sps(0))).isTrue()
        assertThat(addPps(store, AvcTestBytes.pps(0, 0))).isTrue()

        // Pin before corruption
        val pinned = requireNotNull(store.resolveAndPin(picture(0)))
        val memBefore = store.memoryBytes

        // Corrupt PPS arrives
        val bad08C0 = byteArrayOf(0x08, 0xC0.toByte())
        assertThat(store.onPps(bad08C0, 0, bad08C0.size)).isFalse()

        // Pinned pair identity and bytes remain intact
        assertThat(pinned.sps.id).isEqualTo(0)
        assertThat(pinned.pps.id).isEqualTo(0)
        assertThat(pinned.pps.spsId).isEqualTo(0)
        assertThat(pinned.sps.rawNal).isEqualTo(AvcTestBytes.body(AvcTestBytes.sps(0)))
        assertThat(pinned.pps.rawNal).isEqualTo(AvcTestBytes.body(AvcTestBytes.pps(0, 0)))

        // Subsequent picture cannot bind
        assertThat(store.resolve(picture(0))).isEqualTo(AvcParameterStore.ResolveResult.ConfigMissing)

        // Unpin releases cleanly and does not double-decrement on repeated call
        pinned.unpin(store)
        assertThat(store.memoryBytes).isEqualTo(memBefore)
        pinned.unpin(store)
        assertThat(store.memoryBytes).isEqualTo(memBefore)

        // Decoder integration: public observable behavior
        val codec = RecordingCodec()
        var clock = 1_000L
        val decoder = newDecoder(codec) { clock }
        decoder.setFormat(16, 16, 30)
        decoder.attachSurface(surface())

        // Initial IDR establishes valid session
        val idrAu = AvcTestBytes.au(
            AvcTestBytes.sps(0),
            AvcTestBytes.pps(0, 0),
            AvcTestBytes.slice(0, 5),
        )
        decoder.submitAccessUnit(idrAu)
        assertThat(codec.queued).isNotEmpty()
        codec.queued.clear()

        clock += 5_000L
        var keyframeRequested = 0
        decoder.onNeedKeyframe = { keyframeRequested++ }

        // Standalone corrupt PPS rejected without advancing PTS or requesting keyframe
        val corruptAnnexB = byteArrayOf(0, 0, 0, 1, 0x08, 0xC0.toByte(), 0, 0, 0, 0)
        decoder.submitAccessUnit(corruptAnnexB)
        assertThat(codec.queued).isEmpty()
        assertThat(decoder.pendingFrames).isEqualTo(0)
        assertThat(keyframeRequested).isEqualTo(0)

        // Subsequent picture fails resolution: drops with INVALID_CONFIG, requests keyframe, no codec queue
        val nextPic = AvcTestBytes.au(AvcTestBytes.slice(0, 1), AvcTestBytes.slice(0, 1))
        decoder.submitAccessUnit(nextPic)
        assertThat(codec.queued).isEmpty()
        assertThat(keyframeRequested).isEqualTo(1)

        // Restoring valid config allows new picture to be queued to codec in one go
        decoder.submitAccessUnit(idrAu)
        assertThat(codec.queued).isNotEmpty()
    }

    /**
     * Counterexample 4: true reset (clear) does not borrow old parameters
     * and does not leave residual poisoning mask.
     */
    @Test
    fun trueReset_clearsParametersAndPoisonMask() {
        val store = AvcParameterStore()
        assertThat(addSps(store, AvcTestBytes.sps(0))).isTrue()
        assertThat(addPps(store, AvcTestBytes.pps(0, 0))).isTrue()
        assertThat(store.resolveAndPin(picture(0))).isNotNull()

        // Corrupt PPS quarantines
        val bad08C0 = byteArrayOf(0x08, 0xC0.toByte())
        assertThat(store.onPps(bad08C0, 0, bad08C0.size)).isFalse()
        assertThat(store.resolve(picture(0))).isEqualTo(AvcParameterStore.ResolveResult.ConfigMissing)

        // Clear store
        store.clear()

        // Parameters are not borrowed
        assertThat(store.resolve(picture(0))).isEqualTo(AvcParameterStore.ResolveResult.ConfigMissing)
        assertThat(store.resolveAndPin(picture(0))).isNull()
        assertThat(store.memoryBytes).isEqualTo(0L)

        // Adding fresh SPS and PPS succeeds without residual poisoning
        assertThat(addSps(store, AvcTestBytes.sps(0))).isTrue()
        assertThat(addPps(store, AvcTestBytes.pps(0, 0))).isTrue()
        val bound = store.resolve(picture(0))
        assertThat(bound).isInstanceOf(AvcParameterStore.ResolveResult.Pinned::class.java)
        (bound as AvcParameterStore.ResolveResult.Pinned).config.unpin(store)
    }
}
