package me.trinitrix.mirax.wfd

import com.google.common.truth.Truth.assertThat
import com.google.common.truth.Truth.assertWithMessage
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.DatagramPacket
import java.net.InetAddress
import java.net.SocketException
import me.trinitrix.mirax.session.FrozenAvcOffer
import me.trinitrix.mirax.session.SessionAction
import me.trinitrix.mirax.session.SinkAttemptSource
import me.trinitrix.mirax.session.VideoMode
import me.trinitrix.mirax.wfd.rtsp.MpegTsDepacketizer
import me.trinitrix.mirax.wfd.rtsp.NegotiationTrace
import me.trinitrix.mirax.wfd.rtsp.RtcpReporter
import me.trinitrix.mirax.wfd.rtsp.WfdRtpReader
import org.junit.Test

/** Verifies one PLAY driven end-to-end through fake platform adapters and ordered effects. */
class PlaybackRunTest {
    private val events = mutableListOf<String>()
    private val notes = mutableListOf<String>()

    private val mode = VideoMode(1600, 1000, 60)
    private val offer = PlaybackOffer(
        frozen = FrozenAvcOffer.prepare(setOf(mode), mode, touchEnabled = true),
        broadcastName = "Mirax",
        touchEnabled = true,
        maxVideoBitrateBps = 12_000_000L,
        displaySize = WfdDisplaySize.UNKNOWN,
    )
    private fun sourceRequest(method: String, cseq: Int, body: String): String {
        val length = body.toByteArray(Charsets.US_ASCII).size
        return "$method rtsp://localhost/wfd1.0 RTSP/1.0\r\nCSeq: $cseq\r\n" +
            "Content-Type: text/parameters\r\nContent-Length: $length\r\n\r\n$body"
    }

    private val exchange = listOf(
        sourceRequest("GET_PARAMETER", 1, "microsoft_custom_video_formats\r\n"),
        sourceRequest(
            "SET_PARAMETER",
            2,
            "microsoft_custom_video_formats: 0640 03E8 003C\r\n" +
                "wfd_trigger_method: SETUP\r\n",
        ),
        "RTSP/1.0 200 OK\r\nCSeq: 1\r\nSession: 12345678;timeout=30\r\n" +
            "Transport: RTP/AVP/UDP;unicast;client_port=19000-19001;server_port=5000-5001\r\n\r\n",
        "RTSP/1.0 200 OK\r\nCSeq: 2\r\nSession: 12345678\r\n\r\n",
    ).joinToString("")

    @Test
    fun playExchange_ordersAdmissionBeforePowerAndTeardownInModuleOrder() {
        val socket = FakeSocket(exchange.toByteArray(), events)
        val rtp = FakeUdpSocket(events)
        val rtcp = FakeRtcp(events)
        val decoder = FakeDecoder(events)
        val audio = FakeAudio(events)
        val uibc = FakeUibc(events)
        val cursor = FakeCursor(events)
        val power = FakePower(events)
        val host = FakeHost(events, notes)
        val adapters = PlaybackAdapters(
            telemetry = PlaybackTelemetry(),
            decoder = decoder,
            audio = audio,
            uibc = uibc,
            cursor = cursor,
            network = FakeNetwork(events, rtp, rtcp),
            preferences = FakePreferences,
            powerFactory = object : PlaybackPowerFactory {
                override fun create(): PlaybackPower = power
            },
        )
        val run = PlaybackRun(
            runToken = SinkRunToken(SinkAttemptSource(1, 1L), 7L),
            socket = socket,
            offerProvider = { offer },
            adapters = adapters,
            host = host,
            groupWatch = object : PlaybackGroupWatch {
                override fun poll(nowMs: Long): SinkGroupRelation? = null
            },
            signals = PlaybackSignals(onGroupDown = {}, onSuperseded = {}),
        )

        val result = run.execute()

        assertWithMessage(
            "notes=${notes.joinToString(" | ")}\nevents=${events.joinToString(" | ")}\nout=${socket.outputText()}",
        ).that(result.reachedPlay).isTrue()
        assertThat(result.selected).isEqualTo(mode)
        assertThat(result.touchEnabled).isTrue()
        assertThat(result.terminalFailure).isNull()
        assertThat(host.owned).isFalse()
        assertThat(rtp.port).isEqualTo(19000)
        assertThat(events).containsAtLeast(
            "session:SourceSelectedMode",
            "rtp.open:19000",
            "rtcp.open:19001->5001",
            "decoder.setTimestampedVsync",
            "decoder.setFormat:1600x1000@60",
            "decoder.setPresentationClock",
            "audio.start",
            "audio.setMuted:false",
            "cursor.open",
            "session:EnteredPlay",
            "power.start",
            "power.close",
            "rtp.close",
            "rtcp.close",
            "uibc.close",
            "cursor.close",
            "audio.stop",
            "decoder.reset",
            "decoder.clearPresentationClock",
            "socket.close",
        ).inOrder()
        assertThat(notes).containsAtLeast(
            "RTP listening on 19000 receiveBuffer=4194304",
            "playback started",
        ).inOrder()
        assertThat(socket.outputText()).contains("SETUP ")
        assertThat(socket.outputText()).contains("PLAY ")
        assertThat(socket.outputText()).contains("wfd_idr_request")
    }

    @Test
    fun requestIdrForTouch_withoutInstalledPlay_isIgnored() {
        val host = FakeHost(events, notes)
        val run = PlaybackRun(
            runToken = SinkRunToken(SinkAttemptSource(1, 1L), 8L),
            socket = FakeSocket(byteArrayOf(), events),
            offerProvider = { offer },
            adapters = PlaybackAdapters(
                telemetry = PlaybackTelemetry(),
                decoder = FakeDecoder(events),
                audio = FakeAudio(events),
                uibc = FakeUibc(events),
                cursor = FakeCursor(events),
                network = FakeNetwork(events, FakeUdpSocket(events), FakeRtcp(events)),
                preferences = FakePreferences,
                powerFactory = object : PlaybackPowerFactory {
                    override fun create(): PlaybackPower = FakePower(events)
                },
            ),
            host = host,
            groupWatch = object : PlaybackGroupWatch {
                override fun poll(nowMs: Long): SinkGroupRelation? = null
            },
            signals = PlaybackSignals(onGroupDown = {}, onSuperseded = {}),
        )
        assertThat(run.requestIdrForTouch()).isFalse()
        assertThat(run.onDecoderNeedKeyframe()).isFalse()
    }

    @Test
    fun failedReplyFlush_doesNotApplyEffectsOrStartPlayback() {
        val socket = FakeSocket(exchange.toByteArray(), events, failFlushAt = 2)
        val host = FakeHost(events, notes)
        val run = PlaybackRun(
            runToken = SinkRunToken(SinkAttemptSource(1, 1L), 9L),
            socket = socket,
            offerProvider = { offer },
            adapters = PlaybackAdapters(
                telemetry = PlaybackTelemetry(),
                decoder = FakeDecoder(events),
                audio = FakeAudio(events),
                uibc = FakeUibc(events),
                cursor = FakeCursor(events),
                network = FakeNetwork(events, FakeUdpSocket(events), FakeRtcp(events)),
                preferences = FakePreferences,
                powerFactory = object : PlaybackPowerFactory {
                    override fun create(): PlaybackPower = FakePower(events)
                },
            ),
            host = host,
            groupWatch = object : PlaybackGroupWatch {
                override fun poll(nowMs: Long): SinkGroupRelation? = null
            },
            signals = PlaybackSignals(onGroupDown = {}, onSuperseded = {}),
        )

        val result = run.execute()

        assertThat(result.reachedPlay).isFalse()
        assertThat(result.selected).isNull()
        assertThat(events).containsNoneOf("session:SourceSelectedMode", "session:EnteredPlay")
        assertThat(notes).contains("W:RTSP session ended")
    }

    private class FakeSocket(
        initial: ByteArray,
        private val events: MutableList<String>,
        failFlushAt: Int? = null,
    ) : PlaybackSocket {
        private val inputBytes = ByteArrayInputStream(initial)
        private val outputBytes = ByteArrayOutputStream()
        private var flushes = 0
        private val outputStream = object : OutputStream() {
            override fun write(byte: Int) {
                outputBytes.write(byte)
            }

            override fun write(bytes: ByteArray, offset: Int, length: Int) {
                outputBytes.write(bytes, offset, length)
            }

            override fun flush() {
                flushes++
                if (flushes == failFlushAt) throw IOException("flush failed")
                outputBytes.flush()
            }
        }
        override val remoteAddress: InetAddress? = InetAddress.getByName("192.0.2.10")
        override val input: InputStream get() = inputBytes
        override val output: OutputStream get() = outputStream
        override var tcpNoDelay: Boolean = false
        override var soTimeoutMs: Int = 0
        private var closed = false
        override val isClosed: Boolean get() = closed
        override fun close() {
            if (closed) return
            closed = true
            events += "socket.close"
        }

        fun outputText(): String = outputBytes.toString(Charsets.US_ASCII.name())
    }

    private class FakeUdpSocket(private val events: MutableList<String>) : PlaybackUdpSocket {
        override val receiveBufferSize: Int = 4 * 1024 * 1024
        override var soTimeoutMs: Int = 0
        @Volatile private var closed = false
        private val closedLatch = java.util.concurrent.CountDownLatch(1)
        override val isClosed: Boolean get() = closed
        val port: Int = 19000

        override fun allocateBuffer(size: Int): PlaybackBuffer {
            val bytes = ByteArray(size)
            return PlaybackBuffer(bytes, DatagramPacket(bytes, bytes.size))
        }

        override fun receive(buffer: PlaybackBuffer): PlaybackReceived {
            closedLatch.await()
            throw SocketException("closed")
        }

        override fun close() {
            if (closed) return
            closed = true
            events += "rtp.close"
            closedLatch.countDown()
        }
    }

    private class FakeRtcp(private val events: MutableList<String>) : PlaybackRtcp {
        override fun latestFeedback(): RtcpReporter.Feedback? = null
        override fun onRtp(packet: ByteArray, length: Int, from: InetAddress, arrivalNanos: Long) = Unit
        override fun close() {
            events += "rtcp.close"
        }
    }

    private class FakeNetwork(
        private val events: MutableList<String>,
        private val rtp: PlaybackUdpSocket,
        private val rtcp: PlaybackRtcp,
    ) : PlaybackNetwork {
        override fun openRtp(port: Int): PlaybackUdpSocket {
            events += "rtp.open:$port"
            return rtp
        }

        override fun openRtcp(localPort: Int, remotePort: Int): PlaybackRtcp {
            events += "rtcp.open:$localPort->$remotePort"
            return rtcp
        }
    }

    private class FakeDecoder(private val events: MutableList<String>) : PlaybackDecoder {
        override val monitor: Any = Any()
        override val inputFps: Int = 60

        override fun setTimestampedVsyncEnabled(enabled: Boolean) {
            events += "decoder.setTimestampedVsync"
        }

        override fun setFormat(
            width: Int,
            height: Int,
            fps: Int,
            role: PlaybackLatencyRole?,
            resolveRuntimeMode: ((Int, Int) -> VideoMode?)?,
            allowedModeUpdate: (VideoMode) -> Boolean,
        ) {
            events += "decoder.setFormat:${width}x${height}@$fps"
        }

        override fun updateLatencyRole(role: PlaybackLatencyRole) {
            events += "decoder.updateLatencyRole:${role.wireValue}"
        }

        override fun submitAccessUnit(au: ByteArray, pts90k: Long?) = Unit
        override fun reset() {
            events += "decoder.reset"
        }

        override fun onVideoDiscontinuity() {
            events += "decoder.discontinuity"
        }

        override fun pendingRecoveryRequest(): H264SurfaceDecoder.RecoveryRequest? = null
        override fun markIdrRequested(request: H264SurfaceDecoder.RecoveryRequest?) = Unit

        override fun setPresentationClock(clock: PresentationClock?) {
            events += if (clock == null) "decoder.clearPresentationClock" else "decoder.setPresentationClock"
        }
    }

    private class FakeAudio(private val events: MutableList<String>) : PlaybackAudio {
        override val monitor: Any = Any()

        override fun start(onAccepted: PcmObserver?) {
            events += "audio.start"
        }

        override fun sessionId(): Long = 42L
        override fun setMuted(muted: Boolean) {
            events += "audio.setMuted:$muted"
        }

        override fun submit(
            sample: MpegTsDepacketizer.Sample,
            sessionId: Long?,
            source: String,
            clock: PresentationClock,
        ) {
            events += "audio.submit"
        }

        override fun stop() {
            events += "audio.stop"
        }
    }

    private class FakeUibc(private val events: MutableList<String>) : PlaybackUibc {
        override var onStatus: ((String) -> Unit)? = null

        override fun admitEndpoint(
            endpoint: UibcTouchChannel.Endpoint,
            sourceEnable: Boolean,
            authorized: Boolean,
            physicalSize: WfdDisplaySize,
        ): Boolean {
            events += "uibc.admit"
            return true
        }

        override fun withdrawEndpoint() {
            events += "uibc.withdraw"
        }

        override fun setPictureSize(width: Int, height: Int) {
            events += "uibc.pictureSize:$width x $height"
        }

        override fun close() {
            events += "uibc.close"
        }
    }

    private class FakeCursor(private val events: MutableList<String>) : PlaybackCursor {
        override var onStatus: ((String) -> Unit)? = null
        override fun open() {
            events += "cursor.open"
        }

        override fun close() {
            events += "cursor.close"
        }
    }

    private object FakePreferences : PlaybackPreferences {
        override fun showPicture(): Boolean = true
        override fun timestampedVsyncEnabled(): Boolean = true
    }

    private class FakePower(private val events: MutableList<String>) : PlaybackPower {
        override val mustEnd: Boolean = false
        override fun start() {
            events += "power.start"
        }

        override fun close() {
            events += "power.close"
        }
    }

    private class FakeHost(
        private val events: MutableList<String>,
        private val notes: MutableList<String>,
    ) : PlaybackHost {
        @Volatile var owned: Boolean = true
        private var active: PlaybackRun? = null

        override fun ownsRun(token: SinkRunToken): Boolean = owned
        override fun isCurrentOwner(observation: OwnerGroupSnapshot?): Boolean = true
        override fun nowMs(): Long = 1_000L
        override fun nowNanos(): Long = 1_000_000_000L
        override fun stopSequence(): Long = 0L
        override fun postMain(block: () -> Unit): Boolean {
            block()
            return true
        }

        override fun postDelayed(delayMs: Long, block: () -> Unit): Boolean {
            block()
            return true
        }

        override fun claimActiveRun(run: PlaybackRun): PlaybackClaim {
            val previous = active
            active = run
            return PlaybackClaim.Accepted(previous)
        }

        override fun isActiveRun(run: PlaybackRun): Boolean = active === run
        override fun clearActiveRun(run: PlaybackRun): Boolean {
            if (active !== run) return false
            active = null
            owned = false
            return true
        }

        override fun anotherRunActive(run: PlaybackRun): Boolean = active != null && active !== run
        override fun admitPlay(token: SinkRunToken, bindMedia: () -> Boolean): Boolean {
            val bound = bindMedia()
            if (bound) events += "session:EnteredPlay"
            return bound
        }

        override fun dispatchRunAction(token: SinkRunToken, action: SessionAction): Boolean {
            events += "session:${action::class.simpleName}"
            return true
        }

        override fun openTrace(sequence: Long): NegotiationTrace? = null
        override fun note(token: SinkRunToken, line: String) {
            notes += line
        }

        override fun warn(token: SinkRunToken, line: String, error: Exception?) {
            notes += "W:$line"
        }
    }
}

/** Verifies the single continuity/gap policy table used by the RTP reader callbacks. */
class PlaybackContinuityPolicyTest {
    @Test
    fun evictionAndGapRules_areClassifiedOnce() {
        assertThat(PlaybackContinuityPolicy.actionFor(WfdRtpReader.Event.VIDEO_EVICTED))
            .isEqualTo(PlaybackContinuityPolicy.Action(videoEviction = true, videoRecovery = true))
        assertThat(PlaybackContinuityPolicy.actionFor(WfdRtpReader.Event.RTP_GAP))
            .isEqualTo(PlaybackContinuityPolicy.Action(videoRecovery = true))
        assertThat(PlaybackContinuityPolicy.actionFor(WfdRtpReader.Event.VIDEO_DAMAGE))
            .isEqualTo(PlaybackContinuityPolicy.Action(videoRecovery = true))
        assertThat(PlaybackContinuityPolicy.actionFor(WfdRtpReader.Event.MEDIA_DAMAGE))
            .isEqualTo(PlaybackContinuityPolicy.Action(videoRecovery = true))
        assertThat(PlaybackContinuityPolicy.actionFor(WfdRtpReader.Event.AUDIO_EVICTED))
            .isEqualTo(PlaybackContinuityPolicy.Action(audioEviction = true))
        assertThat(PlaybackContinuityPolicy.actionFor(WfdRtpReader.Event.AUDIO_DAMAGE))
            .isEqualTo(PlaybackContinuityPolicy.Action())
        assertThat(PlaybackContinuityPolicy.actionFor(WfdRtpReader.Event.SOURCE_CHANGED))
            .isEqualTo(PlaybackContinuityPolicy.Action(sourceChange = true))
        assertThat(PlaybackContinuityPolicy.shouldLogRtpGap(80, 200)).isTrue()
        assertThat(PlaybackContinuityPolicy.shouldLogRtpGap(79, 200)).isFalse()
        assertThat(PlaybackContinuityPolicy.shouldLogRtpGap(80, 199)).isFalse()
    }
}
