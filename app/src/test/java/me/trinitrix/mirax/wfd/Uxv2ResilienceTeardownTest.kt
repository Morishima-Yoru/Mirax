package me.trinitrix.mirax.wfd

import com.google.common.truth.Truth.assertThat
import me.trinitrix.mirax.session.SessionAction
import me.trinitrix.mirax.session.SessionSettings
import me.trinitrix.mirax.session.MiraxSession
import me.trinitrix.mirax.session.PrivilegeReport
import me.trinitrix.mirax.session.TestConnectionHistory
import me.trinitrix.mirax.session.VideoMode
import me.trinitrix.mirax.session.WfdAdvertiseCommand
import me.trinitrix.mirax.session.WfdOwner
import me.trinitrix.mirax.wfd.rtsp.MpegTsDepacketizer
import me.trinitrix.mirax.wfd.rtsp.RtspSinkSession
import me.trinitrix.mirax.wfd.rtsp.WfdCapabilityTable
import org.junit.After
import org.junit.Before
import org.junit.Test
import android.content.Context
import java.io.ByteArrayOutputStream
import java.net.DatagramPacket
import java.net.SocketAddress
import java.net.SocketException
import java.nio.charset.StandardCharsets

/**
 * Offline regressions for #105 resilience teardown lane.
 *
 * Covers local TEARDOWN guard, RTP rcvbuf readback, IDR retry latch with
 * throttled note, hard stall threshold, and disconnect reason logging.
 */
class Uxv2ResilienceTeardownTest {
    private val sink = SinkConnectionController
    private val oldBinder = sink.bindRtspSocket
    private val oldReporter = sink.bindingReporter
    private val oldFactory = sink.rtpSocketFactory
    private val oldAudioStart = sink.rtpAudioStart
    private val oldAudioStop = sink.rtpAudioStop
    private val oldReader = sink.rtpReaderRunner
    private val oldOwnerGroup = sink.ownerGroupState
    private val oldSessionClock = sink.rtspSessionClockMs
    private val oldPumpClock = sink.pumpElapsedMs
    private val oldPrewarmPost = sink.postPicturePrewarm
    private val oldPrewarmLaunch = sink.launchPicturePrewarm
    private val prewarmTasks = ArrayDeque<Runnable>()
    private val readers = mutableListOf<Runnable>()
    private var gen = sink.transportLifetime.currentGeneration
    private val command = WfdAdvertiseCommand(
        owner = WfdOwner.HELPER,
        broadcastName = "Mirax teardown",
        modes = setOf(VideoMode(1920, 1080, 60)),
    )

    @Before
    fun beginRealGenerationWithoutNativeDiscovery() {
        setEndedByUser(false)
        sink.bindingReporter = {}
        sink.bindRtspSocket = { (it as BindingTcpFixture).platform.bind() }
        sink.rtpAudioStart = {}
        sink.rtpAudioStop = {}
        sink.rtpReaderRunner = { readers.add(it) }
        sink.postPicturePrewarm = { prewarmTasks.add(it) }
        sink.launchPicturePrewarm = { _, _ -> }
        sink.transportLifetime.cancel {}
        gen = sink.transportLifetime.beginGeneration()
    }

    @After
    fun retireAndRestoreOnlyNativeOperations() {
        setEndedByUser(false)
        setIdrNeeded(false)
        sink.transportLifetime.cancel {}
        sink.bindRtspSocket = oldBinder
        sink.bindingReporter = oldReporter
        sink.rtpSocketFactory = oldFactory
        sink.rtpAudioStart = oldAudioStart
        sink.rtpAudioStop = oldAudioStop
        sink.rtpReaderRunner = oldReader
        sink.ownerGroupState = oldOwnerGroup
        sink.rtspSessionClockMs = oldSessionClock
        sink.pumpElapsedMs = oldPumpClock
        sink.postPicturePrewarm = oldPrewarmPost
        sink.launchPicturePrewarm = oldPrewarmLaunch
        prewarmTasks.clear()
    }

    @Test
    fun localTeardown_guardRequiresPlayingAndFreeWire() {
        val mode = VideoMode(1920, 1080, 60)
        val idle = RtspSinkSession(WfdCapabilityTable(setOf(mode), mode, "Mirax"))
        assertThat(idle.requestLocalTeardown()).isEmpty()

        val session = playingSession()
        val idr = session.requestIdr()
        assertThat(idr).isNotEmpty()
        assertThat(session.requestLocalTeardown()).isEmpty()
        session.handle("RTSP/1.0 200 OK\r\nCSeq: ${extractCSeq(idr)}\r\n\r\n")

        val teardown = session.requestLocalTeardown()
        assertThat(teardown).startsWith("TEARDOWN ")
        assertThat(teardown).contains("Session: 1\r\n")
        assertThat(session.requestLocalTeardown()).isEmpty()
    }

    @Test
    fun rtpRcvbuf_requests4MibAndToleratesClamp() {
        for ((reported, startOk) in listOf(4 * 1024 * 1024 to true, 212_992 to true)) {
            val native = BindingPlatformFixture.unknown().apply { isTcp = false }
            val socket = ClampedRcvbufFixture(native, reported)
            sink.rtpSocketFactory = { socket }
            assertThat(sink.startRtp(19000, MpegTsDepacketizer(), gen, 201L, -1L)).isEqualTo(startOk)
            assertThat(socket.requested).isEqualTo(4 * 1024 * 1024)
            assertThat(socket.readbacks).isAtLeast(1)
            assertThat(socket.closes).isEqualTo(0)
            assertThat(sink.rtpSocket).isSameInstanceAs(socket)
            sink.stopRtp()
        }
    }

    @Test
    fun rtpRcvbuf_setterFailure_reportsFailureWithoutPublish() {
        val native = BindingPlatformFixture.unknown().apply { isTcp = false }
        val socket = BindingUdpFixture(native).apply { failOption = SocketException("rcvbuf denied") }
        sink.rtpSocketFactory = { socket }
        assertThat(sink.startRtp(19000, MpegTsDepacketizer(), gen, 202L, -1L)).isFalse()
        assertThat(sink.rtpSocket).isNull()
        assertThat(socket.closes).isEqualTo(1)
        assertThat(readers).isEmpty()
    }

    @Test
    fun idrBusy_keepsLatchAndThrottlesNote() {
        var now = 0L
        sink.pumpElapsedMs = { now }
        sink.rtspSessionClockMs = { now }
        val session = playingSession()
        val owned = session.requestIdr()
        assertThat(owned).isNotEmpty()

        setIdrNeeded(true)
        val output = ByteArrayOutputStream()
        writeIdr(session, output)
        assertThat(output.size()).isEqualTo(0)
        assertThat(getIdrNeeded()).isTrue()
        assertThat(lastBusyNoteMs()).isEqualTo(0L)

        now += 500L
        writeIdr(session, output)
        assertThat(output.size()).isEqualTo(0)
        assertThat(lastBusyNoteMs()).isEqualTo(0L)

        now += 500L
        writeIdr(session, output)
        assertThat(output.size()).isEqualTo(0)
        assertThat(lastBusyNoteMs()).isEqualTo(1_000L)

        session.handle("RTSP/1.0 200 OK\r\nCSeq: ${extractCSeq(owned)}\r\n\r\n")
        writeIdr(session, output)
        assertThat(output.size()).isGreaterThan(0)
        assertThat(wireRequest(output)).contains("wfd_idr_request")
        assertThat(getIdrNeeded()).isFalse()
    }

    @Test
    fun hardStall_thresholdIs1500ms() {
        val field = H264SurfaceDecoder::class.java.getDeclaredField("OUTPUT_HARD_STALL_MS").apply {
            isAccessible = true
        }
        assertThat(field.getLong(null)).isEqualTo(1_500L)
    }

    @Test
    fun disconnectReason_loggedViaAppendConnectionLog() {
        val session = MiraxSession(SessionSettings(advertisingEnabled = true), TestConnectionHistory())
        session.report(PrivilegeReport(helperRunning = true))
        session.handle(SessionAction.BeaconListening)
        session.handle(SessionAction.BeginConnectionRun("192.0.2.1"))
        session.handle(SessionAction.AppendConnectionLog("I/MiraxSink: connection ended by user"))
        session.handle(SessionAction.FinishConnectionRun(succeeded = true))

        val userRun = session.snapshot().connectionRuns.single()
        assertThat(userRun.log).contains("connection ended by user")

        session.handle(SessionAction.BeginConnectionRun("192.0.2.1"))
        session.handle(SessionAction.AppendConnectionLog("I/MiraxSink: connection closed by source"))
        session.handle(SessionAction.FinishConnectionRun(succeeded = true))

        val sourceRun = session.snapshot().connectionRuns.first()
        assertThat(sourceRun.log).contains("connection closed by source")
    }

    @Test
    fun localTeardownTimeout_isBounded400ms() {
        assertThat(SinkConnectionController.LOCAL_TEARDOWN_TIMEOUT_MS).isEqualTo(400L)
    }

    @Test(timeout = 30_000)
    fun dropActiveConnection_withPumpSession_returnsWithoutRetire() {
        var now = 0L
        sink.rtspSessionClockMs = { now }
        sink.pumpElapsedMs = { now }
        val socket = tcp()
        socket.input = object : java.io.InputStream() {
            private var reads = 0
            override fun read(): Int {
                val one = ByteArray(1)
                return read(one, 0, 1)
            }
            override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
                reads++
                if (reads == 1) {
                    now += 50L
                    throw java.net.SocketTimeoutException("scripted timeout")
                }
                return -1
            }
        }
        assertThat(sink.dialAttempt("192.0.2.1", gen, 1, socket)).isSameInstanceAs(socket)
        val entered = java.util.concurrent.CountDownLatch(1)
        val release = java.util.concurrent.CountDownLatch(1)
        sink.ownerGroupState = {
            entered.countDown()
            check(release.await(10, java.util.concurrent.TimeUnit.SECONDS)) { "owner poll leaked" }
            "UP 192.0.2.1"
        }
        var worker: Thread? = null
        try {
            worker = Thread({
                sink.serve(socket, command, gen, null)
            }, "mirax-teardown-pump").apply { isDaemon = true; start() }
            check(entered.await(10, java.util.concurrent.TimeUnit.SECONDS)) { "pump did not park" }
            val before = socket.closes
            sink.dropActiveConnection()
            assertThat(socket.closes).isEqualTo(before)
        } finally {
            release.countDown()
            worker?.join(10_000)
            setEndedByUser(false)
        }
    }

    private fun playingSession(): RtspSinkSession {
        val mode = VideoMode(1920, 1080, 60)
        val session = RtspSinkSession(WfdCapabilityTable(setOf(mode), mode, "Mirax"))
        val options = session.handle(
            "OPTIONS * RTSP/1.0\r\nCSeq: 1\r\nRequire: org.wfa.wfd1.0\r\n\r\n",
        ).last()
        session.handle("RTSP/1.0 200 OK\r\nCSeq: ${extractCSeq(options)}\r\nPublic: org.wfa.wfd1.0\r\n\r\n")
        val setupBody = "wfd_trigger_method: SETUP\r\n"
        val setup = session.handle(
            "SET_PARAMETER rtsp://localhost/wfd1.0 RTSP/1.0\r\nCSeq: 2\r\n" +
                "Content-Type: text/parameters\r\nContent-Length: ${setupBody.length}\r\n\r\n$setupBody",
        ).last()
        val play = session.handle(
            "RTSP/1.0 200 OK\r\nCSeq: ${extractCSeq(setup)}\r\n" +
                "Session: 1;timeout=30\r\n" +
                "Transport: RTP/AVP/UDP;unicast;client_port=19000-19001;server_port=5000-5001\r\n\r\n",
        ).single()
        val startupIdr = session.handle("RTSP/1.0 200 OK\r\nCSeq: ${extractCSeq(play)}\r\nSession: 1\r\n\r\n").single()
        session.handle("RTSP/1.0 200 OK\r\nCSeq: ${extractCSeq(startupIdr)}\r\n\r\n")
        assertThat(session.state).isEqualTo("PLAYING")
        return session
    }

    private fun extractCSeq(message: String): String =
        Regex("CSeq: (\\d+)").find(message)?.groupValues?.get(1) ?: error("missing CSeq in $message")

    private fun tcp(): BindingTcpFixture = BindingTcpFixture(BindingPlatformFixture.unknown())

    private fun wireRequest(output: ByteArrayOutputStream): String =
        output.toString(StandardCharsets.US_ASCII.name())

    private fun setIdrNeeded(value: Boolean) {
        val field = SinkConnectionController::class.java.getDeclaredField("idrNeeded").apply { isAccessible = true }
        @Suppress("UNCHECKED_CAST")
        (field.get(sink) as java.util.concurrent.atomic.AtomicBoolean).set(value)
    }

    private fun setEndedByUser(value: Boolean) {
        val field = SinkConnectionController::class.java.getDeclaredField("endedByUser").apply { isAccessible = true }
        @Suppress("UNCHECKED_CAST")
        (field.get(sink) as java.util.concurrent.atomic.AtomicBoolean).set(value)
    }

    private fun getIdrNeeded(): Boolean {
        val field = SinkConnectionController::class.java.getDeclaredField("idrNeeded").apply { isAccessible = true }
        @Suppress("UNCHECKED_CAST")
        return (field.get(sink) as java.util.concurrent.atomic.AtomicBoolean).get()
    }

    private fun lastBusyNoteMs(): Long {
        val field = SinkConnectionController::class.java.getDeclaredField("lastIdrBusyNoteMs").apply { isAccessible = true }
        return field.getLong(sink)
    }

    private fun writeIdr(session: RtspSinkSession, output: ByteArrayOutputStream) {
        val method = SinkConnectionController::class.java.getDeclaredMethod(
            "writeIdrIfNeeded",
            RtspSinkSession::class.java,
            java.io.OutputStream::class.java,
        ).apply { isAccessible = true }
        method.invoke(sink, session, output)
    }

    private class ClampedRcvbufFixture(val platform: BindingPlatformFixture, private val clamped: Int) : P2pDatagrams {
        var requested: Int = -1
        var readbacks: Int = 0
        var closes = 0
        override var reuseAddress: Boolean = false
            set(value) { platform.events.add("reuse"); field = value }
        override var receiveBufferSize: Int = 0
            get() {
                readbacks++
                return clamped
            }
            set(value) {
                requested = value
                platform.events.add("buffer:$value")
                field = value
            }
        override var soTimeout: Int = 0
        override var isClosed: Boolean = false
        override fun bind(address: SocketAddress) {
            platform.events.add("port-bind")
            platform.isBound = true
        }
        override fun bindNetwork(context: Context?): P2pBindingResult = platform.bind()
        override fun receive(packet: DatagramPacket) {
            platform.events.add("receive")
            isClosed = true
        }
        override fun close() {
            platform.events.add("close")
            closes++
            isClosed = true
        }
    }
}
