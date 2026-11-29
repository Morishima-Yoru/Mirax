package me.trinitrix.mirax.wfd

import com.google.common.truth.Truth.assertThat
import me.trinitrix.mirax.wfd.rtsp.MpegTsDepacketizer
import org.junit.After
import org.junit.Before
import org.junit.Test
import java.net.BindException

/**
 * RTP startup must not report PLAY when the receiver never binds.
 *
 * Playback must be reported only after the receiver binds. A failed startup
 * returns false and publishes no receiver.
 */
class SinkRtpStartupTest {
    private val sink = SinkConnectionController
    private val oldFactory = sink.rtpSocketFactory
    private val oldAudioStop = sink.rtpAudioStop
    private val endpoint = BindingUdpFixture(BindingPlatformFixture.unknown().apply { isTcp = false })
    private var activeGeneration = sink.transportLifetime.currentGeneration

    /** Uses native-operation replacements, not a host wildcard-port probe. */
    @Before
    fun prepareGeneration() {
        sink.rtpAudioStop = {}
        sink.transportLifetime.cancel {}
        activeGeneration = sink.transportLifetime.beginGeneration()
        sink.rtpSocketFactory = { endpoint }
    }

    @After
    fun restoreOperations() {
        sink.transportLifetime.cancel {}
        sink.rtpSocketFactory = oldFactory
        sink.rtpAudioStop = oldAudioStop
    }

    private fun invokeStartRtp(port: Int): Boolean =
        sink.startRtp(port, MpegTsDepacketizer(), activeGeneration, -1L, -1L)

    private fun publishedRtpSocket(): P2pDatagrams? = SinkConnectionController.rtpSocket

    @Test
    fun invalidPort_reportsFailureAndPublishesNoReceiver() {
        val result = invokeStartRtp(-1)
        assertThat(result).isEqualTo(false)
        assertThat(publishedRtpSocket()).isNull()
    }

    @Test
    fun occupiedPort_reportsFailureAndPublishesNoReceiver() {
        endpoint.bindFailure = BindException("fixture address already in use")
        val result = invokeStartRtp(19000)
        assertThat(result).isEqualTo(false)
        assertThat(publishedRtpSocket()).isNull()
    }
}
