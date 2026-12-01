package me.trinitrix.mirax.wfd

import android.graphics.SurfaceTexture
import android.media.MediaCodec
import android.media.MediaFormat
import android.os.Handler
import android.view.Surface
import com.google.common.truth.Truth.assertThat
import me.trinitrix.mirax.wfd.rtsp.SpsParser
import org.junit.Test

/** JVM regressions for session-owned decoder state across a real reset. */
class H264DecoderSessionResetTest {
    private val inter = byteArrayOf(0, 0, 0, 1, 0x41, 0)

    @Test
    fun spsDiagnostics_reportsChangesAndFirstSpsAfterReset() {
        val decoder = H264SurfaceDecoder { 10_000L }
        val statuses = mutableListOf<String>()
        decoder.onStatus = { if (it.startsWith("stream sps ")) statuses.add(it) }
        val changedLevel = AvcTestBytes.sps(0, levelIdc = 11)

        decoder.submitAccessUnit(AvcTestBytes.sps(0))
        decoder.submitAccessUnit(AvcTestBytes.sps(0, widthMbs = 2))
        repeat(2) { decoder.submitAccessUnit(changedLevel) }
        val expected = listOf("stream sps profile_idc=66 level_idc=10", "stream sps profile_idc=66 level_idc=11")
        assertThat(statuses).containsExactlyElementsIn(expected).inOrder()

        decoder.reset()
        decoder.submitAccessUnit(changedLevel)
        assertThat(statuses).containsExactlyElementsIn(expected + expected.last()).inOrder()
    }

    @Test
    fun reset_allowsNewSessionIdrWhilePreservingIntraSessionCooldownAndCallbacks() {
        var uptimeMs = 10_000L
        var requests = 0
        var formats = 0
        val decoder = H264SurfaceDecoder { uptimeMs }
        decoder.onNeedKeyframe = { requests++ }
        decoder.onFormat = { _, _, _ -> formats++ }

        decoder.setFormat(1920, 1080, 60)
        decoder.submitAccessUnit(inter)
        assertThat(requests).isEqualTo(1)
        uptimeMs += 499L
        decoder.submitAccessUnit(inter)
        assertThat(requests).isEqualTo(1)

        decoder.reset()
        decoder.setFormat(1920, 1080, 60)
        decoder.submitAccessUnit(inter)
        assertThat(requests).isEqualTo(2)
        assertThat(formats).isEqualTo(2)
        decoder.submitAccessUnit(inter)
        assertThat(requests).isEqualTo(2)
        uptimeMs += 4_000L
        decoder.submitAccessUnit(inter)
        assertThat(requests).isEqualTo(3)
    }

    @Test
    fun reset_clearsSessionMetricsWithoutDroppingConfigurationOrGeneration() {
        val decoder = H264SurfaceDecoder { 10_000L }
        val onFormat: (Int, Int, Int) -> Unit = { _, _, _ -> }
        val onNeedKeyframe: () -> Unit = { }
        decoder.onFormat = onFormat
        decoder.onNeedKeyframe = onNeedKeyframe
        decoder.setFormat(1920, 1080, 30)
        decoder.lastTouchElapsedRealtimeMs = 123L
        setLong(decoder, "codecGeneration", 7L)
        for (field in listOf(
            "lastIdrRequestElapsedMs", "lastFrameElapsedRealtimeMs", "lastSubmitToFrameMs",
            "lastStatsMs", "lastTouchLagLogMs", "lastSubmitLagLogMs", "lastPresentGapLogMs",
            "rateWindowStartMs", "rateWindowFrames", "rateWindowBytes", "lastNonZeroRateElapsedMs",
        )) {
            setLong(decoder, field, 123L)
        }
        setInt(decoder, "currentFps", 45)
        setLong(decoder, "currentBitrateKbps", 8_000L)
        setFloat(decoder, "smoothedFps", 45f)
        setFloat(decoder, "smoothedBitrateKbps", 8_000f)
        setInt(decoder, "submitTimesHead", 119)
        setInt(decoder, "submitTimesCount", 120)

        repeat(2) {
            decoder.reset()
            assertThat(intField(decoder, "submitTimesHead")).isEqualTo(0)
            assertThat(intField(decoder, "submitTimesCount")).isEqualTo(0)
            val stats = decoder.getDebugStats()
            assertThat(stats.currentFps).isEqualTo(0)
            assertThat(stats.currentBitrateKbps).isEqualTo(0L)
            assertThat(stats.submitToFrameMs).isEqualTo(0L)
            assertThat(decoder.lastFrameElapsedRealtimeMs).isEqualTo(0L)
            assertThat(decoder.lastTouchElapsedRealtimeMs).isEqualTo(0L)
            for (field in listOf(
                "lastIdrRequestElapsedMs", "lastStatsMs", "lastTouchLagLogMs",
                "lastSubmitLagLogMs", "lastPresentGapLogMs", "rateWindowStartMs",
                "rateWindowFrames", "rateWindowBytes", "lastNonZeroRateElapsedMs",
            )) {
                assertThat(longField(decoder, field)).isEqualTo(0L)
            }
            assertThat(intField(decoder, "currentFps")).isEqualTo(0)
            assertThat(floatField(decoder, "smoothedFps")).isEqualTo(0f)
            assertThat(floatField(decoder, "smoothedBitrateKbps")).isEqualTo(0f)
            assertThat(longField(decoder, "codecGeneration")).isEqualTo(7L)
            assertThat(decoder.inputFps).isEqualTo(30)
            assertThat(decoder.onFormat).isSameInstanceAs(onFormat)
            assertThat(decoder.onNeedKeyframe).isSameInstanceAs(onNeedKeyframe)
        }
    }

    @Test
    fun outputFormatChanged_appliesNewInLimitSizeOnce() {
        val scripted = ArrayDeque<Int>()
        val delegate = H264DecoderCodecInputSeamTest.TestAvcCodecInput()
        val codec = object : AvcCodecInput by delegate {
            override fun dequeueOutputBuffer(info: MediaCodec.BufferInfo, timeoutUs: Long): Int {
                // Drain thread uses blocking timeout; script serves submit path only.
                if (timeoutUs != 0L) {
                    return -1
                }
                val next = scripted.removeFirstOrNull() ?: return -1
                info.offset = 0
                info.size = 4
                info.presentationTimeUs = 0L
                info.flags = 0
                return next
            }
        }
        val decoder = H264SurfaceDecoder(
            requestUptimeMillis = { 10_000L },
            createCodecInput = { codec },
        )
        val formats = mutableListOf<Triple<Int, Int, Int>>()
        decoder.onFormat = { w, h, fps -> formats.add(Triple(w, h, fps)) }
        val surface = object : Surface(SurfaceTexture(0)) {
            override fun isValid(): Boolean = true
        }
        try {
            decoder.setFormat(1920, 1080, 60)
            decoder.attachSurface(surface)
            val fixture = javaClass.getResourceAsStream("/avc/baseline_id0_16x16.h264")!!.use { it.readBytes() }
            decoder.submitAccessUnit(fixture.copyOfRange(0, 35), traceSessionId = 1L, traceGeneration = 1L, pesSequence = 1L)
            decoder.submitAccessUnit(fixture.copyOfRange(35, 224), traceSessionId = 1L, traceGeneration = 1L, pesSequence = 2L)
            formats.clear()
            // Validated 48x32 SPS arrives mid-stream; the codec reports the size change next.
            decoder.submitAccessUnit(AvcTestBytes.au(AvcTestBytes.sps(0, widthMbs = 3, heightMbs = 2), AvcTestBytes.pps(0, 0)))
            scripted.addAll(listOf(MediaCodec.INFO_OUTPUT_FORMAT_CHANGED, -1))
            decoder.submitAccessUnit(fixture.copyOfRange(35, 224), traceSessionId = 1L, traceGeneration = 1L, pesSequence = 3L)
            assertThat(formats).containsExactly(Triple(48, 32, 60)).inOrder()
            assertThat(decoder.inputWidth).isEqualTo(48)
            assertThat(decoder.inputHeight).isEqualTo(32)
            // Same SPS again: no second generation for an unchanged size.
            scripted.addAll(listOf(MediaCodec.INFO_OUTPUT_FORMAT_CHANGED, -1))
            decoder.submitAccessUnit(fixture.copyOfRange(35, 224), traceSessionId = 1L, traceGeneration = 1L, pesSequence = 4L)
            assertThat(formats).hasSize(1)
            assertThat(SpsParser.parseSps(AvcTestBytes.body(AvcTestBytes.sps(0, widthMbs = 3, heightMbs = 2)), 0, AvcTestBytes.body(AvcTestBytes.sps(0, widthMbs = 3, heightMbs = 2)).size)!!.width).isEqualTo(48)
        } finally {
            decoder.reset()
            surface.release()
        }
    }

    @Test
    fun outputFormatChanged_rejectsOverLimitSizeWithoutPublishing() {
        val scripted = ArrayDeque<Int>()
        val delegate = H264DecoderCodecInputSeamTest.TestAvcCodecInput()
        val codec = object : AvcCodecInput by delegate {
            override fun dequeueOutputBuffer(info: MediaCodec.BufferInfo, timeoutUs: Long): Int {
                // Drain thread uses blocking timeout; script serves submit path only.
                if (timeoutUs != 0L) {
                    return -1
                }
                val next = scripted.removeFirstOrNull() ?: return -1
                info.offset = 0
                info.size = 4
                info.presentationTimeUs = 0L
                info.flags = 0
                return next
            }
        }
        val decoder = H264SurfaceDecoder(
            requestUptimeMillis = { 10_000L },
            createCodecInput = { codec },
        )
        val formats = mutableListOf<Triple<Int, Int, Int>>()
        decoder.onFormat = { w, h, fps -> formats.add(Triple(w, h, fps)) }
        val surface = object : Surface(SurfaceTexture(0)) {
            override fun isValid(): Boolean = true
        }
        try {
            decoder.setFormat(1920, 1080, 60)
            decoder.attachSurface(surface)
            val fixture = javaClass.getResourceAsStream("/avc/baseline_id0_16x16.h264")!!.use { it.readBytes() }
            decoder.submitAccessUnit(fixture.copyOfRange(0, 35), traceSessionId = 1L, traceGeneration = 1L, pesSequence = 1L)
            decoder.submitAccessUnit(fixture.copyOfRange(35, 224), traceSessionId = 1L, traceGeneration = 1L, pesSequence = 2L)
            formats.clear()
            // 4096x2304@60 exceeds the Level 5.1 macroblock rate; must not publish.
            decoder.submitAccessUnit(AvcTestBytes.au(AvcTestBytes.sps(0, widthMbs = 256, heightMbs = 144, levelIdc = 51), AvcTestBytes.pps(0, 0)))
            scripted.addAll(listOf(MediaCodec.INFO_OUTPUT_FORMAT_CHANGED, -1))
            decoder.submitAccessUnit(fixture.copyOfRange(35, 224), traceSessionId = 1L, traceGeneration = 1L, pesSequence = 3L)
            assertThat(formats).isEmpty()
            assertThat(decoder.inputWidth).isEqualTo(1920)
            assertThat(decoder.inputHeight).isEqualTo(1080)
        } finally {
            decoder.reset()
            surface.release()
        }
    }

    private fun setLong(decoder: H264SurfaceDecoder, name: String, value: Long) {
        H264SurfaceDecoder::class.java.getDeclaredField(name).apply {
            isAccessible = true
            setLong(decoder, value)
        }
    }

    private fun setInt(decoder: H264SurfaceDecoder, name: String, value: Int) {
        H264SurfaceDecoder::class.java.getDeclaredField(name).apply {
            isAccessible = true
            setInt(decoder, value)
        }
    }

    private fun setFloat(decoder: H264SurfaceDecoder, name: String, value: Float) {
        H264SurfaceDecoder::class.java.getDeclaredField(name).apply {
            isAccessible = true
            setFloat(decoder, value)
        }
    }

    private fun longField(decoder: H264SurfaceDecoder, name: String): Long =
        H264SurfaceDecoder::class.java.getDeclaredField(name).apply { isAccessible = true }.getLong(decoder)

    private fun intField(decoder: H264SurfaceDecoder, name: String): Int =
        H264SurfaceDecoder::class.java.getDeclaredField(name).apply { isAccessible = true }.getInt(decoder)

    private fun floatField(decoder: H264SurfaceDecoder, name: String): Float =
        H264SurfaceDecoder::class.java.getDeclaredField(name).apply { isAccessible = true }.getFloat(decoder)
}
