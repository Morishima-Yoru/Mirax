package me.trinitrix.mirax.wfd

import com.google.common.truth.Truth.assertThat
import me.trinitrix.mirax.wfd.trace.TraceBridge
import org.junit.Test

/**
 * M6 trace split and M8 parse-economy observables for the PLY-013 final batch.
 *
 * M8 assertions use the store's own parse counters, so they prove how many full
 * syntax validations ran rather than how many NALs were seen.
 */
class Material2TraceAndParseTest {

    private fun decoder(): H264SurfaceDecoder {
        val decoder = H264SurfaceDecoder()
        decoder.setFormat(16, 16, 30)
        return decoder
    }

    /** M6: two slices with different PPS ids in one AU is a bitstream fault. */
    @Test
    fun multiSlicePpsMismatch_isTracedAsCorruptAu() {
        val session = 27_001L
        val generation = TraceBridge.arm(session)
        try {
            val decoder = decoder()
            decoder.submitAccessUnit(
                AvcTestBytes.au(AvcTestBytes.sps(0), AvcTestBytes.pps(0, 0)),
                session,
                generation,
                1L,
            )
            decoder.submitAccessUnit(
                AvcTestBytes.au(AvcTestBytes.slice(0), AvcTestBytes.slice(1)),
                session,
                generation,
                2L,
            )

            val events = TraceBridge.snapshotForTests().events
            assertThat(events.filter { it.reason == me.trinitrix.mirax.wfd.trace.TraceReason.CORRUPT_AU }
                .map { it.pesSequence }).containsExactly(2L)
            assertThat(events.filter {
                it.reason == me.trinitrix.mirax.wfd.trace.TraceReason.INVALID_CONFIG
            }).isEmpty()
        } finally {
            TraceBridge.endSession(session, generation)
        }
    }

    /** M6: a readable AU whose parameters are isolated is a config fault, not corruption. */
    @Test
    fun isolatedParameters_areTracedAsInvalidConfig_notCorruptAu() {
        val session = 27_002L
        val generation = TraceBridge.arm(session)
        try {
            val decoder = decoder()
            decoder.submitAccessUnit(
                AvcTestBytes.au(AvcTestBytes.sps(0), AvcTestBytes.pps(0, 0)),
                session,
                generation,
                1L,
            )
            val unreadable = AvcTestBytes.wrap(byteArrayOf(0x67, 0x42, 0x00))
            decoder.submitAccessUnit(unreadable, session, generation, 2L)
            // A real picture, not a sub-8-byte stub: the drop path ignores tiny units.
            decoder.submitAccessUnit(
                AvcTestBytes.wrap(AvcTestBytes.sliceWithPrefixEpbTail(0)),
                session,
                generation,
                3L,
            )

            val events = TraceBridge.snapshotForTests().events
            assertThat(events.filter {
                it.reason == me.trinitrix.mirax.wfd.trace.TraceReason.INVALID_CONFIG
            }.map { it.pesSequence }).containsExactly(2L, 3L)
            assertThat(events.filter {
                it.reason == me.trinitrix.mirax.wfd.trace.TraceReason.CORRUPT_AU
            }).isEmpty()
        } finally {
            TraceBridge.endSession(session, generation)
        }
    }

    /**
     * M8: one SPS NAL is parsed once, so noteSps must not parse it again.
     *
     * A byte-identical resend now reuses the already-validated version instead of
     * running the full syntax validation again (PLY-013 identical-resend reuse), so
     * six identical AUs cost one parse, not six.
     */
    @Test
    fun spsResentEveryAu_parsesOnceThenReusesValidatedVersion() {
        val decoder = decoder()
        val au = AvcTestBytes.au(
            AvcTestBytes.sps(0),
            AvcTestBytes.pps(0, 0),
            AvcTestBytes.slice(0),
        )
        repeat(6) { decoder.submitAccessUnit(au) }

        assertThat(decoder.parameterStoreSpsParses).isEqualTo(1)
    }

    /** M8: many pictures against one PPS reuse the cached validation. */
    @Test
    fun repeatedPicturesAgainstOnePps_doNotReparseThePps() {
        val decoder = decoder()
        decoder.submitAccessUnit(
            AvcTestBytes.au(AvcTestBytes.sps(0), AvcTestBytes.pps(0, 0), AvcTestBytes.slice(0)),
        )
        val spsParses = decoder.parameterStoreSpsParses
        val ppsParses = decoder.parameterStorePpsParses
        repeat(20) { decoder.submitAccessUnit(AvcTestBytes.slice(0)) }

        assertThat(decoder.parameterStoreSpsParses).isEqualTo(spsParses)
        assertThat(decoder.parameterStorePpsParses).isEqualTo(ppsParses)
    }

    /**
     * M8: a PPS ahead of its SPS is retained unparsed.
     *
     * SPS arrival publishes metadata only; the first picture that needs the waiting
     * PPS is what validates it, and only once.
     */
    @Test
    fun ppsBeforeSps_isRetainedUnparsed_andValidatedOnPromotion() {
        val store = AvcParameterStore()
        val pps = AvcTestBytes.body(AvcTestBytes.pps(0, 0))
        assertThat(store.onPps(pps, 0, pps.size)).isTrue()
        assertThat(store.ppsParseCount).isEqualTo(0)

        val sps = AvcTestBytes.body(AvcTestBytes.sps(0))
        assertThat(store.onSps(sps, 0, sps.size)).isNotNull()
        // Arrival alone must not parse the waiting PPS.
        assertThat(store.ppsParseCount).isEqualTo(0)

        val pinned = store.resolveAndPin(AvcTestBytes.slice(0))
        assertThat(pinned).isNotNull()
        // The picture's activation validated it once against this SPS version.
        assertThat(store.ppsParseCount).isEqualTo(1)
        pinned?.unpin(store)
    }

    /**
     * B: SPS arrivals publish metadata only; the waiting PPS parses once, at picture time.
     *
     * The decoder is the caller that decides when a picture is admitted, so this is
     * the end-to-end version of the store-level counterexample.
     */
    @Test
    fun spsUpdates_doNotParseWaitingPps_andPictureParsesItOnce() {
        val decoder = decoder()
        decoder.submitAccessUnit(AvcTestBytes.au(AvcTestBytes.pps(0, 0)))
        assertThat(decoder.parameterStorePpsParses).isEqualTo(0)
        assertThat(decoder.pendingFrames).isEqualTo(0)

        // Five SPS updates of the same id arrive before any picture.
        repeat(5) { i ->
            decoder.submitAccessUnit(
                AvcTestBytes.au(AvcTestBytes.sps(0, widthMbs = 1 + i, heightMbs = 1)),
            )
        }
        assertThat(decoder.pendingFrames).isEqualTo(0)
        assertThat(decoder.parameterStorePpsParses).isEqualTo(0)

        decoder.submitAccessUnit(AvcTestBytes.au(AvcTestBytes.sps(0, widthMbs = 3, heightMbs = 2)))
        assertThat(decoder.parameterStorePpsParses).isEqualTo(0)

        // The first picture needing the waiting PPS validates it exactly once.
        decoder.submitAccessUnit(AvcTestBytes.au(AvcTestBytes.slice(0)))
        assertThat(decoder.parameterStorePpsParses).isEqualTo(1)

        // A further picture against the same pair adds no parse.
        decoder.submitAccessUnit(AvcTestBytes.au(AvcTestBytes.slice(0)))
        assertThat(decoder.parameterStorePpsParses).isEqualTo(1)
    }
}
