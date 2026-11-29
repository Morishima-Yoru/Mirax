package me.trinitrix.mirax.wfd

import android.graphics.SurfaceTexture
import android.view.Surface
import com.google.common.truth.Truth.assertThat
import me.trinitrix.mirax.wfd.H264CodecSelector.Candidate
import org.junit.Test
import java.io.IOException

/**
 * Shared scenario and contract assertion for PLY-003 platform creation failure.
 *
 * Verifies that when the first enumerated MTK hardware decoder fails at the platform
 * creation boundary, the decoder attempts the next viable hardware candidate
 * before falling back to MIME.
 */
object PlatformCreationFailureScenario {
    const val MTK_AVC = "OMX.MTK.VIDEO.DECODER.AVC"
    const val NEXT_HARDWARE_AVC = "test.hardware.avc"

    /**
     * Asserts the creation request contract:
     * When MTK creation fails, next viable hardware must be requested before MIME fallback (null).
     *
     * @param driver Execution block driving a decoder's public lifecycle while recording attempted names.
     */
    fun assertNextHardwareBeforeMime(driver: (recordAttempt: (String?) -> Unit) -> Unit) {
        val attempted = mutableListOf<String?>()
        driver { name -> attempted.add(name) }
        assertThat(attempted.distinct().take(2))
            .containsExactly(MTK_AVC, NEXT_HARDWARE_AVC)
            .inOrder()
    }
}

/**
 * Validates PLY-003 platform-create-failure integrated fallback policy:
 * When the first enumerated hardware decoder fails creation at the platform boundary,
 * the decoder attempts the next viable hardware candidate before falling back to MIME.
 */
class H264DecoderPlatformFailureTest {

    private val mtk = PlatformCreationFailureScenario.MTK_AVC
    private val nextHw = PlatformCreationFailureScenario.NEXT_HARDWARE_AVC

    private fun createValidSurface(): Surface = object : Surface(SurfaceTexture(0)) {
        override fun isValid(): Boolean = true
    }

    private fun loadFixture(name: String = "baseline_id0_16x16.h264"): ByteArray {
        val stream = javaClass.getResourceAsStream("/avc/$name")
            ?: error("Fixture not found: /avc/$name")
        return stream.use { it.readBytes() }
    }

    @Test
    fun mtkCreationFailure_advancesToNextViableHardwareBeforeMime() {
        val fixture = loadFixture()
        val spsPpsAu = fixture.copyOfRange(0, 35)
        val idrAu = fixture.copyOfRange(35, 224)

        PlatformCreationFailureScenario.assertNextHardwareBeforeMime { recordAttempt ->
            val candidates = listOf(
                Candidate(mtk, hardware = true, modeSupported = true),
                Candidate(nextHw, hardware = true, modeSupported = true),
            )

            val decoder = H264SurfaceDecoder(
                requestUptimeMillis = { 10_000L },
                createCodecInput = { name ->
                    recordAttempt(name)
                    if (name == mtk) {
                        throw IOException("Platform failed to create $mtk")
                    }
                    H264DecoderCodecInputSeamTest.TestAvcCodecInput(name ?: "mime")
                },
                candidateQuery = { _, _, _ -> candidates },
            )

            try {
                decoder.setFormat(16, 16, 30)
                decoder.attachSurface(createValidSurface())
                decoder.submitAccessUnit(spsPpsAu, traceSessionId = 1L, traceGeneration = 1L, pesSequence = 1L)
                decoder.submitAccessUnit(idrAu, traceSessionId = 1L, traceGeneration = 1L, pesSequence = 2L)
            } finally {
                decoder.reset()
            }
        }
    }

    @Test
    fun nonMtkFirstCreationFailure_advancesToMtkInPlatformOrderBeforeMime() {
        val attempted = mutableListOf<String?>()
        val candidates = listOf(
            Candidate(nextHw, hardware = true, modeSupported = true),
            Candidate(mtk, hardware = true, modeSupported = true),
        )
        val decoder = H264SurfaceDecoder(
            requestUptimeMillis = { 10_000L },
            createCodecInput = { name ->
                attempted.add(name)
                if (name == nextHw) {
                    throw IOException("Platform failed to create $nextHw")
                }
                H264DecoderCodecInputSeamTest.TestAvcCodecInput(name ?: "mime")
            },
            candidateQuery = { _, _, _ -> candidates },
        )
        val fixture = loadFixture()

        try {
            decoder.setFormat(16, 16, 30)
            decoder.attachSurface(createValidSurface())
            decoder.submitAccessUnit(fixture.copyOfRange(0, 35), 1L, 1L, 1L)
            decoder.submitAccessUnit(fixture.copyOfRange(35, 224), 1L, 1L, 2L)
            assertThat(attempted).containsExactly(nextHw, mtk).inOrder()
        } finally {
            decoder.reset()
        }
    }

    @Test
    fun allHardwareCreationFailure_fallsBackToMimeInPlatformOrder() {
        val attempted = mutableListOf<String?>()
        val candidates = listOf(
            Candidate(nextHw, hardware = true, modeSupported = true),
            Candidate(mtk, hardware = true, modeSupported = true),
        )

        val decoder = H264SurfaceDecoder(
            requestUptimeMillis = { 10_000L },
            createCodecInput = { name ->
                attempted.add(name)
                if (name != null) {
                    throw IOException("Platform failed to create $name")
                }
                H264DecoderCodecInputSeamTest.TestAvcCodecInput("mime")
            },
            candidateQuery = { _, _, _ -> candidates },
        )

        val fixture = loadFixture()
        val spsPpsAu = fixture.copyOfRange(0, 35)
        val idrAu = fixture.copyOfRange(35, 224)

        try {
            decoder.setFormat(16, 16, 30)
            decoder.attachSurface(createValidSurface())
            decoder.submitAccessUnit(spsPpsAu, traceSessionId = 1L, traceGeneration = 1L, pesSequence = 1L)
            decoder.submitAccessUnit(idrAu, traceSessionId = 1L, traceGeneration = 1L, pesSequence = 2L)

            // When all hardware candidates fail, it falls back to MIME fallback (null)
            assertThat(attempted).containsExactly(nextHw, mtk, null).inOrder()
        } finally {
            decoder.reset()
        }
    }

    @Test
    fun allCreationFailure_retainsPendingUntilReset() {
        val attempted = mutableListOf<String?>()
        val candidates = listOf(
            Candidate(mtk, hardware = true, modeSupported = true),
        )

        val decoder = H264SurfaceDecoder(
            requestUptimeMillis = { 10_000L },
            createCodecInput = { name ->
                attempted.add(name)
                throw IOException("Total platform creation failure for ${name ?: "mime"}")
            },
            candidateQuery = { _, _, _ -> candidates },
        )

        val fixture = loadFixture()
        val spsPpsAu = fixture.copyOfRange(0, 35)
        val idrAu = fixture.copyOfRange(35, 224)

        try {
            decoder.setFormat(16, 16, 30)
            decoder.attachSurface(createValidSurface())
            decoder.submitAccessUnit(spsPpsAu, traceSessionId = 1L, traceGeneration = 1L, pesSequence = 1L)
            assertThat(attempted).containsExactly(mtk, null).inOrder()
            attempted.clear()

            decoder.submitAccessUnit(idrAu, traceSessionId = 1L, traceGeneration = 1L, pesSequence = 2L)
            assertThat(attempted).containsExactly(mtk, null).inOrder()
            // When all creation attempts fail, pending access unit is retained until reset
            assertThat(decoder.pendingFrames).isEqualTo(1)
        } finally {
            decoder.reset()
        }
        assertThat(decoder.pendingFrames).isEqualTo(0)
    }
}
