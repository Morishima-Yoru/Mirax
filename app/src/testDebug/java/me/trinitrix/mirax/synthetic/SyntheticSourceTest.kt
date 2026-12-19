package me.trinitrix.mirax.synthetic

import com.google.common.truth.Truth.assertThat
import java.io.ByteArrayInputStream
import java.io.DataInputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.Socket
import java.nio.ByteBuffer
import me.trinitrix.mirax.session.VideoMode
import me.trinitrix.mirax.wfd.UibcPackets
import me.trinitrix.mirax.wfd.rtsp.MpegTsDepacketizer
import me.trinitrix.mirax.wfd.rtsp.RtspMessageBuffer
import me.trinitrix.mirax.wfd.rtsp.RtspSinkSession
import me.trinitrix.mirax.wfd.rtsp.WfdCapabilityTable
import org.junit.Test
import org.junit.Assert.assertThrows

/** Verifies the source wire script without Android UI or a codec. */
class SyntheticSourceTest {
    /** Real sink RTSP reaches PLAY and M15; its demux reconstructs successive finite PES units. */
    @Test(timeout = 10_000)
    fun loopbackNegotiatesAndStreamsSuccessiveAccessUnits() {
        val address = InetAddress.getByName(SyntheticSource.ADDRESS)
        val unit = ByteArray(2_000) { index -> index.toByte() }
        val mode = VideoMode(320, 240, 24)
        val session = RtspSinkSession(WfdCapabilityTable(setOf(mode), mode, "Mirax", touchEnabled = true))
        DatagramSocket(0, address).use { udp ->
            udp.soTimeout = 5_000
            SyntheticSource(unit, listenPort = 0, rtpPort = udp.localPort).use { source ->
                Socket(address, source.controlPort).use { control ->
                    control.soTimeout = 5_000
                    val input = control.getInputStream()
                    val output = control.getOutputStream()
                    val buffer = RtspMessageBuffer()
                    val chunk = ByteArray(8192)
                    while (!session.snapshot.uibcEnabled) {
                        val message = buffer.next()
                        if (message == null) {
                            val count = input.read(chunk)
                            check(count >= 0) { "Source closed RTSP before M15" }
                            check(buffer.append(chunk, count)) { "RTSP message exceeded buffer bound" }
                        } else {
                            for (response in session.handle(message) + session.requestUibcEnable()) {
                                output.write(response.toByteArray(Charsets.US_ASCII))
                            }
                            output.flush()
                        }
                    }
                    assertThat(session.snapshot.state).isEqualTo("PLAYING")
                    assertThat(session.snapshot.selectedMode).isEqualTo(mode)
                    assertThat(session.snapshot.rtcpServerPort).isEqualTo(source.rtcpServerPort)
                    assertThat(session.snapshot.uibcHidType).isEqualTo(UibcPackets.HID_SINGLE_TOUCH)
                    val demux = MpegTsDepacketizer()
                    var nextSequence = 0
                    for (pts in listOf(0, 90_000 / SyntheticRtp.FRAME_RATE)) {
                        var complete: ByteArray?
                        do {
                            val packet = DatagramPacket(ByteArray(1500), 1500)
                            udp.receive(packet)
                            val header = ByteBuffer.wrap(packet.data)
                            assertThat(header.short.toInt() and 0xFFFF).isEqualTo(0x8021)
                            assertThat(header.short.toInt() and 0xFFFF).isEqualTo(nextSequence++)
                            assertThat(header.int).isEqualTo(pts)
                            assertThat(header.int).isNotEqualTo(0)
                            assertThat((packet.length - 12) % 188).isEqualTo(0)
                            demux.pushRtp(packet.data, packet.length)
                            complete = demux.poll()
                        } while (complete == null)
                        assertThat(complete).isEqualTo(unit)
                    }
                }
                source.awaitDisconnect()
            }
        }
    }

    /** Reads consecutive reports with both padding lengths and rejects a false total length. */
    @Test
    fun hidcReadsFramesAtTcpBoundaries() {
        val descriptor = UibcPackets.hidcPacket(2, 1, byteArrayOf(3))
        val report = UibcPackets.hidcPacket(2, 0, byteArrayOf(4, 5))
        DataInputStream(ByteArrayInputStream(descriptor + report)).use { input ->
            val first = checkNotNull(SyntheticHidcReport.read(input))
            val second = checkNotNull(SyntheticHidcReport.read(input))
            assertThat(first.hidType).isEqualTo(2)
            assertThat(first.usage).isEqualTo(1)
            assertThat(first.payload).isEqualTo(byteArrayOf(3))
            assertThat(second.hidType).isEqualTo(2)
            assertThat(second.usage).isEqualTo(0)
            assertThat(second.payload).isEqualTo(byteArrayOf(4, 5))
            assertThat(SyntheticHidcReport.read(input)).isNull()
        }
        descriptor[3] = 9
        assertThrows(IllegalStateException::class.java) {
            SyntheticHidcReport.read(DataInputStream(ByteArrayInputStream(descriptor)))
        }
    }
}
