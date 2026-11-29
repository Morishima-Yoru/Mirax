package me.trinitrix.mirax.wfd

import com.google.common.truth.Truth.assertThat
import me.trinitrix.mirax.wfd.H264CodecSelector.Candidate
import org.junit.Test

/** JVM checks for creation-time AVC selection order; never proves a real OMX exists. */
class H264CodecSelectorTest {
    private val mtk = "OMX.MTK.VIDEO.DECODER.AVC"

    @Test
    fun nonMtkHardwareBeforeMtk_isSelectedInPlatformOrder() {
        val picked = H264CodecSelector.select(
            listOf(
                Candidate("c2.aaa.avc.decoder", hardware = true, modeSupported = true),
                Candidate(mtk, hardware = true, modeSupported = true),
            ),
        )
        assertThat(picked?.name).isEqualTo("c2.aaa.avc.decoder")
    }

    @Test
    fun mtkUnsupportedMode_fallsToFirstViableHardwareInPlatformOrder() {
        val input = listOf(
            Candidate("c2.zzz.avc.decoder", hardware = true, modeSupported = true),
            Candidate(mtk, hardware = true, modeSupported = false),
            Candidate("c2.bbb.avc.decoder", hardware = true, modeSupported = true),
        )
        repeat(3) {
            assertThat(H264CodecSelector.select(input)?.name).isEqualTo("c2.zzz.avc.decoder")
            assertThat(H264CodecSelector.select(input.reversed())?.name).isEqualTo("c2.bbb.avc.decoder")
        }
    }

    @Test
    fun softwareOrUnknownHardwareFlag_isNeverSelectedAsHardware() {
        val picked = H264CodecSelector.select(
            listOf(
                Candidate("c2.android.avc.decoder", hardware = false, modeSupported = true),
                Candidate("OMX.vendor.guess.avc", hardware = null, modeSupported = true),
            ),
        )
        assertThat(picked).isNull()
    }

    @Test
    fun missingPerformancePoint_doesNotRejectCompatibleHardware() {
        val picked = H264CodecSelector.select(
            listOf(Candidate(mtk, hardware = true, modeSupported = true, performancePointCovered = null)),
        )
        assertThat(picked?.name).isEqualTo(mtk)
        assertThat(H264CodecSelector.label(null)).isEqualTo("unknown")
    }

    @Test
    fun ranked_keepsEveryViableHardwareInPlatformOrderIncludingMtkSlot() {
        val input = listOf(
            Candidate("c2.zzz.avc.decoder", hardware = true, modeSupported = true),
            Candidate(mtk, hardware = true, modeSupported = true),
            Candidate("c2.bbb.avc.decoder", hardware = true, modeSupported = true),
        )
        assertThat(H264CodecSelector.ranked(input))
            .containsExactlyElementsIn(input).inOrder()
    }

    @Test
    fun ranked_reversedPlatformEnumerationRemainsReversed() {
        val input = listOf(
            Candidate("c2.zzz.avc.decoder", hardware = true, modeSupported = true),
            Candidate(mtk, hardware = true, modeSupported = true),
            Candidate("c2.bbb.avc.decoder", hardware = true, modeSupported = true),
        ).reversed()
        assertThat(H264CodecSelector.ranked(input))
            .containsExactlyElementsIn(input).inOrder()
    }

    @Test
    fun performancePointCoverage_doesNotRejectOrPrioritizeHardware() {
        val input = listOf(
            Candidate("c2.zzz.avc.decoder", true, true, performancePointCovered = null),
            Candidate("c2.bbb.avc.decoder", true, true, performancePointCovered = false),
            Candidate(mtk, true, true, performancePointCovered = true),
        )
        assertThat(H264CodecSelector.ranked(input))
            .containsExactlyElementsIn(input).inOrder()
        assertThat(H264CodecSelector.ranked(input.reversed()))
            .containsExactlyElementsIn(input.reversed()).inOrder()
        assertThat(H264CodecSelector.label(null)).isEqualTo("unknown")
        assertThat(H264CodecSelector.label(false)).isEqualTo("false")
    }

    @Test
    fun ranked_dropsUnsupportedUnknownAndSoftwareCandidates() {
        val input = listOf(
            Candidate(mtk, hardware = true, modeSupported = false),
            Candidate("c2.unknown.hw.avc", hardware = null, modeSupported = true),
            Candidate("c2.unknown.mode.avc", hardware = true, modeSupported = null),
            Candidate("c2.android.avc.decoder", hardware = false, modeSupported = true),
        )
        assertThat(H264CodecSelector.ranked(input)).isEmpty()
    }

    @Test
    fun attemptOrder_listsEveryViableHardwareThenTheMimeFallback() {
        val input = listOf(
            Candidate("c2.zzz.avc.decoder", hardware = true, modeSupported = true),
            Candidate(mtk, hardware = true, modeSupported = true),
            Candidate("c2.android.avc.decoder", hardware = false, modeSupported = true),
        )
        assertThat(H264CodecSelector.attemptOrder(input))
            .containsExactly("c2.zzz.avc.decoder", mtk, null).inOrder()
        assertThat(H264CodecSelector.attemptOrder(emptyList())).containsExactly(null as String?)
    }

    @Test
    fun firstCreated_skipsCreateFailureToNextRankedHardwareThenMime() {
        val order = H264CodecSelector.attemptOrder(
            listOf(
                Candidate(mtk, hardware = true, modeSupported = true),
                Candidate("c2.bbb.avc.decoder", hardware = true, modeSupported = true),
            ),
        )
        val attempted = ArrayList<String?>()
        val failed = ArrayList<String?>()
        val created = H264CodecSelector.firstCreated(
            order = order,
            create = { name ->
                attempted += name
                if (name == mtk) throw java.io.IOException("cannot be created") else "codec:$name"
            },
            onFail = { name, _ -> failed += name },
        )

        assertThat(attempted).containsExactly(mtk, "c2.bbb.avc.decoder").inOrder()
        assertThat(failed).containsExactly(mtk)
        assertThat(created?.componentName).isEqualTo("c2.bbb.avc.decoder")
        assertThat(created?.value).isEqualTo("codec:c2.bbb.avc.decoder")
    }

    @Test
    fun firstCreated_reachesMimeFallbackOnlyWhenAllHardwareFailAndLabelsItNull() {
        val order = H264CodecSelector.attemptOrder(
            listOf(Candidate(mtk, hardware = true, modeSupported = true)),
        )
        val created = H264CodecSelector.firstCreated(
            order = order,
            create = { name ->
                if (name != null) throw IllegalStateException("cannot be created") else "codec:mime"
            },
            onFail = { _, _ -> },
        )

        assertThat(created?.value).isEqualTo("codec:mime")
        assertThat(created?.componentName).isNull()
    }

    @Test
    fun firstCreated_returnsNullWhenEvenMimeCannotBeCreated() {
        val created = H264CodecSelector.firstCreated(
            order = H264CodecSelector.attemptOrder(emptyList()),
            create = { throw java.io.IOException("no decoder") },
            onFail = { _, _ -> },
        )
        assertThat(created).isNull()
    }

    @Test
    fun modeCandidates_queriesOncePerModeThenAgainAfterModeChangeOrInvalidate() {
        var calls = 0
        var announced = 0
        val cache = H264CodecSelector.ModeCandidates(onQueried = { announced++ }) { width, _, fps ->
            calls++
            listOf(Candidate("c2.$width.$fps", hardware = true, modeSupported = true))
        }

        val first = cache.forMode(1920, 1200, 60)
        assertThat(cache.forMode(1920, 1200, 60)).isSameInstanceAs(first)
        assertThat(calls).isEqualTo(1)
        assertThat(announced).isEqualTo(1)

        cache.forMode(1920, 1200, 30)
        assertThat(calls).isEqualTo(2)

        cache.invalidate()
        cache.forMode(1920, 1200, 30)
        assertThat(calls).isEqualTo(3)
        assertThat(announced).isEqualTo(3)
    }

    @Test
    fun summarize_isBoundedAndKeepsTriState() {
        val many = (1..10).map { Candidate("c2.$it", hardware = true, modeSupported = null) }
        val line = H264CodecSelector.summarize(many)
        assertThat(line).contains("c2.1:hw=true/mode=unknown/perf=unknown")
        assertThat(line).contains("+2more")
        assertThat(line).doesNotContain("c2.9:")
    }
}
