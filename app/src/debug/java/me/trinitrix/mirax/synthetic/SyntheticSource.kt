package me.trinitrix.mirax.synthetic

import java.io.Closeable
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.nio.ByteBuffer
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import me.trinitrix.mirax.wfd.MicrosoftCursorChannel
import me.trinitrix.mirax.wfd.MicrosoftCursorPackets
import me.trinitrix.mirax.wfd.PrimarySinkBeacon
import me.trinitrix.mirax.wfd.rtsp.RtspMessageBuffer

/** Single-session IPv4 loopback source for synthetic E2E RTSP, RTP, RTCP, cursor and UIBC. */
internal class SyntheticSource(
    private val accessUnit: ByteArray,
    listenPort: Int = PrimarySinkBeacon.RTSP_CONTROL_PORT,
    private val rtpPort: Int = 19000,
) : Closeable {
    private val loopback = InetAddress.getByName(ADDRESS)
    private val uibcListener = ServerSocket()
    private val controlListener = ServerSocket()
    private val rtpSocket = DatagramSocket(null)
    private val rtcpSocket = DatagramSocket(null)
    private val closing = AtomicBoolean()
    private val controlPeer = AtomicReference<Socket?>()
    private val serving = FutureTask {
        controlListener.accept().use { peer ->
            controlPeer.set(peer)
            if (!closing.get()) serve(peer)
        }
    }
    private val worker = Thread(serving, "mirax-synthetic-source").apply { isDaemon = true }

    val controlPort: Int get() = controlListener.localPort
    val streamUrl: String get() = "rtsp://$ADDRESS:$controlPort/wfd1.0/streamid=0"
    val rtcpServerPort: Int get() = rtcpSocket.localPort

    init {
        try {
            uibcListener.listen(0)
            controlListener.listen(listenPort)
            rtpSocket.bind(InetSocketAddress(loopback, 0))
            rtcpSocket.bind(InetSocketAddress(loopback, 0))
            worker.start()
        } catch (err: Exception) {
            close()
            throw err
        }
    }

    /** @return the sink's UIBC TCP connection; the caller owns the accepted socket. */
    fun acceptUibc(): Socket = uibcListener.accept().apply { soTimeout = TIMEOUT_MS }

    /** Sends an SR after PLAY. @return the RR that echoes this SR's NTP midpoint. */
    fun exchangeRtcp(): DatagramPacket {
        val report = ByteBuffer.allocate(28)
            .put(0x80.toByte()).put(200.toByte()).putShort(6)
            .putInt(SyntheticRtp.SSRC).putLong(SR_NTP).array()
        rtcpSocket.send(DatagramPacket(report, report.size, loopback, rtpPort + 1))
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(TIMEOUT_MS.toLong())
        while (true) {
            val remainingMs = TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime())
            check(remainingMs > 0) { "No RTCP RR acknowledged the synthetic SR" }
            rtcpSocket.soTimeout = remainingMs.toInt()
            val reply = DatagramPacket(ByteArray(256), 256)
            rtcpSocket.receive(reply)
            // RRs sent before the SR have a zero LSR field.
            if (reply.length == 32 && ByteBuffer.wrap(reply.data).getInt(24) == (SR_NTP ushr 16).toInt()) return reply
        }
    }

    /** Sends an MS-WDHCE position datagram to the sink's loopback cursor port. */
    fun sendCursorPosition(x: Int, y: Int) {
        val header = MicrosoftCursorPackets.RTP_HEADER_BYTES
        val packet = ByteBuffer.allocate(header + 7)
            .put(0, 0x80.toByte()).put(1, 96).apply { position(header) }
            .put(MicrosoftCursorPackets.MSG_POSITION.toByte()).putShort(7)
            .putShort(x.toShort()).putShort(y.toShort()).array()
        rtpSocket.send(DatagramPacket(packet, packet.size, loopback, MicrosoftCursorChannel.UDP_PORT))
    }

    /** Surfaces script errors before a downstream readiness assertion times out. */
    fun checkServing() {
        if (serving.isDone) {
            serving.get()
            error("Synthetic RTSP peer disconnected before teardown")
        }
    }

    /** Waits for peer EOF after PLAY, not for local fixture shutdown. */
    fun awaitDisconnect() {
        serving.get(TIMEOUT_MS.toLong(), TimeUnit.MILLISECONDS)
    }

    override fun close() {
        if (!closing.compareAndSet(false, true)) return
        controlListener.close()
        uibcListener.close()
        rtpSocket.close()
        rtcpSocket.close()
        controlPeer.get()?.close()
        worker.join(TIMEOUT_MS.toLong())
        check(!worker.isAlive) { "Synthetic RTSP worker did not stop" }
    }

    private fun ServerSocket.listen(port: Int) {
        reuseAddress = true
        soTimeout = TIMEOUT_MS
        bind(InetSocketAddress(loopback, port))
    }

    private fun serve(peer: Socket) {
        peer.tcpNoDelay = true
        val rtsp = SyntheticRtsp(peer)
        val transport = "RTP/AVP/UDP;unicast;client_port=$rtpPort-${rtpPort + 1}"
        val parametersUrl = streamUrl.substringBeforeLast('/')
        val public = rtsp.request("OPTIONS *", "Require: org.wfa.wfd1.0\r\n").header("Public")
        check(public?.contains("org.wfa.wfd1.0") == true) { "M1 response missing WFD Public" }
        rtsp.reply(rtsp.expect("OPTIONS *"), "Public: org.wfa.wfd1.0, SETUP, PLAY, TEARDOWN, GET_PARAMETER, SET_PARAMETER\r\n")
        val caps = rtsp.request("GET_PARAMETER $parametersUrl", body =
            "wfd_video_formats\r\nwfd_audio_codecs\r\nwfd_client_rtp_ports\r\n" +
                "microsoft_custom_video_formats\r\nwfd_uibc_capability\r\n",
        ).body
        check(caps.contains("wfd_client_rtp_ports:") && caps.contains("input_category_list=HIDC")) {
            "M3 response missing RTP or HIDC capability: $caps"
        }
        rtsp.request("SET_PARAMETER $parametersUrl", body =
            "wfd_presentation_URL: $streamUrl none\r\n" +
                "microsoft_custom_video_formats: 0140 00F0 0018\r\n" +
                "wfd_client_rtp_ports: RTP/AVP/UDP;unicast $rtpPort 0 mode=play\r\n" +
                "wfd_uibc_capability: input_category_list=HIDC; hidc_cap_list=SingleTouch/USB; port=${uibcListener.localPort}\r\n",
        )
        rtsp.request("SET_PARAMETER $parametersUrl", body = "wfd_trigger_method: SETUP\r\n")
        val setup = rtsp.expect("SETUP $streamUrl")
        check(setup.header("Transport") == transport) { "Unexpected M6 Transport: ${setup.header("Transport")}" }
        val serverPorts = "server_port=${rtpSocket.localPort}-$rtcpServerPort"
        rtsp.reply(setup, "Session: $SESSION;timeout=30\r\nTransport: $transport;$serverPorts\r\n")
        val play = rtsp.expect("PLAY $streamUrl")
        check(play.header("Session") == SESSION) { "M7 must use the bare Session ID" }
        rtsp.reply(play, "Session: $SESSION\r\n")
        val idr = rtsp.expect("SET_PARAMETER $streamUrl")
        check(idr.body == IDR) { "Expected the initial IDR request after M7" }
        rtsp.reply(idr)
        stream(rtsp)
    }

    private fun stream(rtsp: SyntheticRtsp) {
        val mux = SyntheticRtp()
        val target = InetSocketAddress(loopback, rtpPort)
        val framePeriod = TimeUnit.SECONDS.toNanos(1) / SyntheticRtp.FRAME_RATE
        while (!closing.get()) {
            val nextFrame = System.nanoTime() + framePeriod
            // Repeat an independent IDR so late surface attachment still receives SPS/PPS and a keyframe.
            for (packet in mux.frame(accessUnit)) rtpSocket.send(DatagramPacket(packet, packet.size, target))
            while (System.nanoTime() < nextFrame) {
                val message = try {
                    rtsp.read(nextFrame) ?: return
                } catch (_: SocketTimeoutException) {
                    break
                }
                rtsp.checkSequence(message)
                when (message.startLine) {
                    "SET_PARAMETER $streamUrl RTSP/1.0" -> {
                        check(message.body == IDR || message.body == "wfd_uibc_setting: enable\r\n") {
                            "Unexpected streaming parameter: ${message.body}"
                        }
                        rtsp.reply(message)
                    }
                    "TEARDOWN $streamUrl RTSP/1.0" -> {
                        rtsp.reply(message)
                        return
                    }
                    else -> error("Unexpected streaming RTSP request: ${message.startLine}")
                }
            }
        }
    }

    private class SyntheticRtsp(private val peer: Socket) {
        private val input = peer.getInputStream()
        private val output = peer.getOutputStream()
        private val buffer = RtspMessageBuffer()
        private val chunk = ByteArray(8192)
        private var sourceCseq = 0
        private var sinkCseq = 0

        fun request(target: String, headers: String = "", body: String = ""): Message {
            val cseq = ++sourceCseq
            send("$target RTSP/1.0", cseq, headers, body)
            val response = readRequired()
            check(response.startLine == OK && response.cseq == cseq) { "Unexpected reply to $target: $response" }
            return response
        }

        fun expect(target: String): Message = readRequired().also { message ->
            check(message.startLine == "$target RTSP/1.0") { "Expected $target, got ${message.startLine}" }
            checkSequence(message)
        }

        fun checkSequence(message: Message) {
            check(message.cseq == ++sinkCseq) { "Expected sink CSeq $sinkCseq, got ${message.cseq}" }
        }

        fun reply(message: Message, headers: String = "") = send(OK, message.cseq, headers, "")

        fun read(deadlineNs: Long): Message? {
            while (true) {
                buffer.next()?.let { return Message(it) }
                val remainingNs = deadlineNs - System.nanoTime()
                if (remainingNs <= 0) throw SocketTimeoutException("Synthetic RTSP read deadline")
                peer.soTimeout = TimeUnit.NANOSECONDS.toMillis(remainingNs).toInt().coerceAtLeast(1)
                val count = input.read(chunk)
                if (count == -1) return null
                check(buffer.append(chunk, count)) { "Synthetic RTSP message exceeded buffer bound" }
            }
        }

        private fun readRequired(): Message = checkNotNull(
            read(System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(TIMEOUT_MS.toLong())),
        ) { "Synthetic RTSP peer disconnected during negotiation" }

        private fun send(startLine: String, cseq: Int, headers: String, body: String) {
            val payload = body.toByteArray(Charsets.US_ASCII)
            val header = buildString {
                append("$startLine\r\nCSeq: $cseq\r\n$headers")
                if (payload.isNotEmpty()) append("Content-Type: text/parameters\r\nContent-Length: ${payload.size}\r\n")
                append("\r\n")
            }
            output.write(header.toByteArray(Charsets.US_ASCII))
            output.write(payload)
            output.flush()
        }

        class Message(raw: String) {
            private val headers = raw.substringBefore("\r\n\r\n").split("\r\n")
            val startLine = headers.first()
            val cseq = checkNotNull(header("CSeq")?.toIntOrNull()) { "Missing RTSP CSeq: $startLine" }
            val body = raw.substringAfter("\r\n\r\n")

            fun header(name: String): String? = headers.firstOrNull { line ->
                line.substringBefore(':').equals(name, ignoreCase = true)
            }?.substringAfter(':')?.trim()
        }
    }

    companion object {
        const val ADDRESS = "127.0.0.1"
        private const val TIMEOUT_MS = 5000
        private const val SESSION = "12345678"
        private const val SR_NTP = 0x0123_4567_89AB_CDEFL
        private const val OK = "RTSP/1.0 200 OK"
        private const val IDR = "wfd_idr_request\r\n"
    }
}
