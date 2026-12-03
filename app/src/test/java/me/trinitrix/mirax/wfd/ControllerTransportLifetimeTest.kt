package me.trinitrix.mirax.wfd

import android.os.PowerManager
import com.google.common.truth.Truth.assertThat
import me.trinitrix.mirax.wfd.rtsp.MpegTsDepacketizer
import org.junit.After
import org.junit.Assert.assertThrows
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import java.net.SocketException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit.SECONDS
import java.util.concurrent.atomic.AtomicInteger
import me.trinitrix.mirax.session.VideoMode
import me.trinitrix.mirax.session.WfdAdvertiseCommand
import me.trinitrix.mirax.session.WfdOwner
import java.io.ByteArrayInputStream
import java.io.InputStream
import java.net.DatagramPacket
import java.net.InetAddress
import java.nio.charset.StandardCharsets

/** Actual Controller start/stop prefix and transport sequencers, with native operations replaced. */
class ControllerTransportLifetimeTest {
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
    private val submissions = mutableListOf<String>()
    private var audioStarts = 0
    private var audioStops = 0
    private var gen = sink.transportLifetime.currentGeneration

    @Before
    fun beginRealGenerationWithoutNativeDiscovery() {
        sink.bindingReporter = {}
        sink.bindRtspSocket = { (it as BindingTcpFixture).platform.bind() }
        sink.rtpAudioStart = { audioStarts++; submissions.add("audio") }
        sink.rtpAudioStop = { audioStops++; submissions.add("stop") }
        sink.rtpReaderRunner = { readers.add(it); submissions.add("reader") }
        sink.postPicturePrewarm = { prewarmTasks.add(it) }
        sink.launchPicturePrewarm = { _, _ -> }
        sink.transportLifetime.cancel {}
        gen = sink.transportLifetime.beginGeneration()
        audioStops = 0
        submissions.clear()
        prewarmTasks.clear()
    }

    @After
    fun retireAndRestoreOnlyNativeOperations() {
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
    fun rtspCancellationAfterValidDiagnostic_neverConnectsAndClosesPendingOnce() {
        val a = tcp()
        sink.bindingReporter = { sink.transportLifetime.cancel {} }
        assertThat(sink.dialAttempt("192.0.2.1", gen, 1, a)).isNull()
        assertThat(a.platform.events).doesNotContain("connect:3000")
        assertThat(a.closes).isEqualTo(1)
    }

    @Test
    fun rtpCancellationAfterValidDiagnostic_neverPublishesOrStartsAudioReader() {
        val a = udp()
        sink.rtpSocketFactory = { a }
        sink.bindingReporter = { sink.transportLifetime.cancel {} }
        assertThat(startRtp(gen)).isFalse()
        assertThat(sink.rtpSocket).isNull()
        assertThat(a.closes).isEqualTo(1)
        assertThat(audioStarts).isEqualTo(0)
        assertThat(readers).isEmpty()
    }

    @Test
    fun rtspReplacementAfterValidDiagnostic_oldAttemptCannotConnectOrOverwriteHandoff() {
        val a = tcp()
        val b = tcp()
        var bGen = gen
        sink.bindingReporter = {
            sink.bindingReporter = {}
            sink.transportLifetime.cancel {}
            bGen = sink.transportLifetime.beginGeneration()
            assertThat(sink.dialAttempt("192.0.2.2", bGen, 1, b)).isSameInstanceAs(b)
            assertThat(sink.handoffRtsp(b, bGen)).isTrue()
        }
        assertThat(sink.dialAttempt("192.0.2.1", gen, 1, a)).isNull()
        assertThat(a.platform.events).doesNotContain("connect:3000")
        assertThat(a.closes).isEqualTo(1)
        assertThat(b.closes).isEqualTo(0)
        assertThat(sink.handoffRtsp(b, bGen)).isTrue()
    }

    @Test
    fun rtpReplacementAfterValidDiagnostic_oldAttemptCannotOverwriteCurrentSocketOrSubmissions() {
        val a = udp()
        val b = udp()
        sink.rtpSocketFactory = { a }
        sink.bindingReporter = {
            sink.bindingReporter = {}
            sink.transportLifetime.cancel {}
            val bGen = sink.transportLifetime.beginGeneration()
            sink.rtpSocketFactory = { b }
            assertThat(startRtp(bGen)).isTrue()
        }
        assertThat(startRtp(gen)).isFalse()
        assertThat(sink.rtpSocket).isSameInstanceAs(b)
        assertThat(a.closes).isEqualTo(1)
        assertThat(b.closes).isEqualTo(0)
        assertThat(audioStarts).isEqualTo(1)
        assertThat(readers).hasSize(1)
    }

    @Test
    fun rtspCancellationDuringAdmittedConnect_closesRegisteredSocketOnceAndPreservesReplacement() {
        val a = tcp()
        val b = tcp()
        var bGen = gen
        a.onConnect = {
            sink.transportLifetime.cancel {}
            bGen = sink.transportLifetime.beginGeneration()
            assertThat(sink.dialAttempt("192.0.2.2", bGen, 1, b)).isSameInstanceAs(b)
            assertThat(sink.handoffRtsp(b, bGen)).isTrue()
        }
        val failure = assertThrows(SocketException::class.java) {
            sink.dialAttempt("192.0.2.1", gen, 1, a)
        }
        assertThat(failure.message).contains("closed during connect")
        assertThat(a.platform.events.count { it == "connect:3000" }).isEqualTo(1)
        assertThat(a.closes).isEqualTo(1)
        sink.retireRtsp(a)
        assertThat(a.closes).isEqualTo(1)
        assertThat(b.closes).isEqualTo(0)
        assertThat(sink.handoffRtsp(b, bGen)).isTrue()
    }

    @Test
    fun rtspCancellationBetweenReturnAndServe_oldHandoffCannotRepublishOrCloseB() {
        val a = tcp()
        val b = tcp()
        assertThat(sink.dialAttempt("192.0.2.1", gen, 1, a)).isSameInstanceAs(a)
        sink.transportLifetime.cancel {}
        val bGen = sink.transportLifetime.beginGeneration()
        assertThat(sink.dialAttempt("192.0.2.2", bGen, 1, b)).isSameInstanceAs(b)
        assertThat(sink.handoffRtsp(b, bGen)).isTrue()
        assertThat(sink.handoffRtsp(a, gen)).isFalse()
        sink.retireRtsp(a)
        assertThat(a.closes).isEqualTo(1)
        assertThat(b.closes).isEqualTo(0)
        assertThat(sink.handoffRtsp(b, bGen)).isTrue()
    }

    @Test
    fun rtpLateOldInitializationFailure_onlyClosesItsPendingSocket() {
        val a = udp()
        val b = udp()
        sink.rtpSocketFactory = { a }
        a.beforeBinding = {
            sink.transportLifetime.cancel {}
            val bGen = sink.transportLifetime.beginGeneration()
            sink.rtpSocketFactory = { b }
            assertThat(startRtp(bGen)).isTrue()
            throw SocketException("late old bind failure")
        }
        assertThat(startRtp(gen)).isFalse()
        assertThat(sink.rtpSocket).isSameInstanceAs(b)
        assertThat(a.closes).isEqualTo(1)
        assertThat(b.closes).isEqualTo(0)
        assertThat(audioStarts).isEqualTo(1)
        assertThat(readers).hasSize(1)
    }

    @Test
    fun rtpAudioSubmissionReentrantCancellation_doesNotLaunchOldReaderOrRetireB() {
        val a = udp()
        val b = udp()
        sink.rtpSocketFactory = { a }
        var first = true
        sink.rtpAudioStart = {
            audioStarts++
            if (first) {
                first = false
                sink.transportLifetime.cancel {}
                val bGen = sink.transportLifetime.beginGeneration()
                sink.rtpSocketFactory = { b }
                assertThat(startRtp(bGen)).isTrue()
            }
        }
        assertThat(startRtp(gen)).isFalse()
        assertThat(sink.rtpSocket).isSameInstanceAs(b)
        assertThat(a.closes).isEqualTo(1)
        assertThat(b.closes).isEqualTo(0)
        assertThat(audioStarts).isEqualTo(2)
        assertThat(readers).hasSize(1)
    }

    @Test
    fun rtpCloseCallbackCanAdmitReplacement_withoutLateSharedClearOrAudioStop() {
        val a = udp()
        val b = udp()
        sink.rtpSocketFactory = { a }
        assertThat(startRtp(gen)).isTrue()
        var stopsAfterB = -1
        a.onClose = {
            a.onClose = null
            sink.transportLifetime.cancel {}
            val bGen = sink.transportLifetime.beginGeneration()
            sink.rtpSocketFactory = { b }
            assertThat(startRtp(bGen)).isTrue()
            stopsAfterB = audioStops
        }
        sink.stopRtp()
        assertThat(sink.rtpSocket).isSameInstanceAs(b)
        assertThat(a.closes).isEqualTo(1)
        assertThat(b.closes).isEqualTo(0)
        assertThat(audioStops).isEqualTo(stopsAfterB)
        assertThat(audioStarts).isEqualTo(2)
        assertThat(readers).hasSize(2)
    }

    @Test
    fun rtpReaderSubmissionReentrantCancellation_staleReaderCannotReceiveAndBRemainsCurrent() {
        val a = udp()
        val b = udp()
        sink.rtpSocketFactory = { a }
        var first = true
        sink.rtpReaderRunner = { task ->
            readers.add(task)
            if (first) {
                first = false
                sink.transportLifetime.cancel {}
                val bGen = sink.transportLifetime.beginGeneration()
                sink.rtpSocketFactory = { b }
                assertThat(startRtp(bGen)).isTrue()
            }
        }
        assertThat(startRtp(gen)).isFalse()
        assertThat(sink.rtpSocket).isSameInstanceAs(b)
        assertThat(a.closes).isEqualTo(1)
        assertThat(b.closes).isEqualTo(0)
        assertThat(readers).hasSize(2)
        readers.first().run()
        assertThat(a.receives).isEqualTo(0)
    }

    @Test
    fun currentGeneration_startsInOriginalOrderAndRetiresEachAdmittedEndpointOnce() {
        val tcp = tcp()
        val udp = udp()
        sink.rtpSocketFactory = { udp }
        assertThat(sink.dialAttempt("192.0.2.1", gen, 1, tcp)).isSameInstanceAs(tcp)
        assertThat(sink.handoffRtsp(tcp, gen)).isTrue()
        assertThat(startRtp(gen)).isTrue()
        assertThat(udp.platform.events).containsExactly("reuse", "buffer:4194304", "port-bind", "address", "interface").inOrder()
        assertThat(submissions.takeLast(2)).containsExactly("audio", "reader").inOrder()
        val stopsBeforeCancel = audioStops
        sink.transportLifetime.cancel {}
        assertThat(tcp.closes).isEqualTo(1)
        assertThat(udp.closes).isEqualTo(1)
        assertThat(sink.rtpSocket).isNull()
        assertThat(audioStops).isEqualTo(stopsBeforeCancel + 1)
    }

    @Test
    fun rtpReconnect_cancelClearsAudioAndClosesOutputBeforeReplacementFactory() {
        val events = CopyOnWriteArrayList<String>()
        class RecordingOutput(val name: String) : PcmOutput {
            val written = CountDownLatch(1)
            val closed = CountDownLatch(1)

            override fun start(): Boolean = true

            override fun write(pcm: ByteArray, offset: Int, length: Int): Int {
                events.add("$name.write:${pcm[offset]}")
                written.countDown()
                return length
            }

            override fun close() {
                events.add("$name.close")
                closed.countDown()
            }
        }

        val a = RecordingOutput("A")
        val b = RecordingOutput("B")
        val factories = AtomicInteger()
        val player = LpcmAudioPlayer {
            val output = if (factories.getAndIncrement() == 0) a else b
            events.add("${output.name}.factory")
            output
        }
        sink.rtpAudioStart = player::start
        sink.rtpAudioStop = player::stop
        sink.rtpSocketFactory = ::udp

        try {
            assertThat(startRtp(gen)).isTrue()
            player.submit(ByteArray(4) { 1 })
            assertThat(a.written.await(2, SECONDS)).isTrue()
            assertThat(player.snapshot()).isNotNull()

            sink.transportLifetime.cancel {}
            assertThat(player.snapshot()).isNull()

            val bGen = sink.transportLifetime.beginGeneration()
            assertThat(startRtp(bGen)).isTrue()
            player.submit(ByteArray(4) { 2 })
            assertThat(b.written.await(2, SECONDS)).isTrue()

            sink.transportLifetime.cancel {}
            assertThat(a.closed.await(2, SECONDS)).isTrue()
            assertThat(b.closed.await(2, SECONDS)).isTrue()
            assertThat(events)
                .containsExactly("A.factory", "A.write:1", "A.close", "B.factory", "B.write:2", "B.close").inOrder()
        } finally {
            player.stop()
            a.closed.await(2, SECONDS)
            b.closed.await(2, SECONDS)
        }
    }

    @Test
    fun consecutiveAdmittedAttempts_recordOnlyTheirOwnSelectedMode() {
        val command = WfdAdvertiseCommand(
            owner = WfdOwner.HELPER,
            broadcastName = "Mirax attempt mode",
            modes = setOf(VideoMode(1920, 1200, 60), VideoMode(1920, 1080, 60)),
        )
        val selectedMode = VideoMode(1920, 1080, 60)

        // Attempt A: admitted RTSP control connection selects a format in its M3 reply, then EOF.
        val first = tcp()
        first.input = rtspInput(
            header = "SET_PARAMETER rtsp://localhost/wfd1.0 RTSP/1.0\r\n" +
                "CSeq: 3\r\n" +
                "Content-Type: text/parameters\r\n",
            body = "wfd_video_formats: 00 01 04 0080 000000000100 000000000000 000000000000 00 0000 0000 00 00\r\n",
        )
        val firstOutcome = serveAttempt(first, command, "192.0.2.9")
        assertThat(firstOutcome.reachedPlay).isFalse()
        assertThat(firstOutcome.selected).isEqualTo(selectedMode)

        // Attempt B: later admitted attempt closes with no selection; must not inherit A's mode.
        val second = tcp()
        val secondOutcome = serveAttempt(second, command, "192.0.2.10")
        assertThat(secondOutcome.reachedPlay).isFalse()
        assertThat(secondOutcome.selected).isNull()
    }

    @Test
    fun timeoutFallback_afterOwnerChange_preservesM3Preferred1920x1200At60() {
        val preferred = VideoMode(1920, 1200, 60)
        val worker = WfdAdvertiseCommand(
            owner = WfdOwner.HELPER,
            broadcastName = "Mirax timeout preferred",
            modes = setOf(VideoMode(2176, 1812, 60), preferred),
        )
        val current = worker.copy(owner = WfdOwner.SHIZUKU)
        val socket = m3Socket()

        val outcome = serveAttempt(socket, worker, "192.0.2.11", current to preferred)
        assertThat(outcome.reachedPlay).isFalse()
        assertThat(outcome.selected).isNull()

        val reply = socket.output.toString(StandardCharsets.US_ASCII.name())
        val videoFormatsLine = reply.split("\r\n").single { it.startsWith("wfd_video_formats:") }
        val fields = videoFormatsLine.substringAfter(":").trim().split(" ")
        val vesaMask = fields[5].toLong(16)
        assertThat(vesaMask and (1L shl 29)).isNotEqualTo(0L)
        assertThat(videoFormatsLine).endsWith(" 11 0780 04B0")

        val wfdxLine = reply.split("\r\n").single { it.startsWith("wfdx_video_formats:") }
        assertThat(wfdxLine).endsWith(" 11 0780 04B0")
    }

    @Test
    fun timeoutFallback_withoutMatchingExplicitPreferred_retainsFirstNonStandardFallback() {
        val custom = VideoMode(2176, 1812, 60)
        val command = WfdAdvertiseCommand(
            owner = WfdOwner.HELPER,
            broadcastName = "Mirax nonstandard fallback",
            modes = setOf(VideoMode(1920, 1080, 60), custom),
        )
        // This variant is added by the interactive remap, but is not in the captured command.
        val unadvertised = VideoMode(1920, 1080, 30)

        for (candidatePreferred in listOf(null, unadvertised)) {
            val socket = m3Socket()
            serveAttempt(socket, command, "192.0.2.12", command to candidatePreferred)

            val reply = socket.output.toString(StandardCharsets.US_ASCII.name())
            val videoFormatsLine = reply.split("\r\n").single { it.startsWith("wfd_video_formats:") }
            assertThat(videoFormatsLine).endsWith(" 11 0880 0714")
        }
    }

    @Test
    fun timeoutFallback_withDifferentAdvertisement_ignoresSnapshotPreference() {
        val preferred = VideoMode(1920, 1200, 60)
        val worker = WfdAdvertiseCommand(
            owner = WfdOwner.HELPER,
            broadcastName = "Mirax timeout preferred",
            modes = setOf(VideoMode(2176, 1812, 60), preferred),
        )
        for (current in listOf(worker.copy(broadcastName = "Mirax other"), worker.copy(modes = setOf(preferred)))) {
            val socket = m3Socket()
            serveAttempt(socket, worker, "192.0.2.12", current to preferred)

            val reply = socket.output.toString(StandardCharsets.US_ASCII.name())
            val videoFormatsLine = reply.split("\r\n").single { it.startsWith("wfd_video_formats:") }
            assertThat(videoFormatsLine).endsWith(" 11 0880 0714")
        }
    }

    /** Unknown owner pairing strings continue the legacy cold dial path; expired cancels retire cleanly. */
    @Test(timeout = 30_000)
    fun unknownPairingResult_staysColdWithoutPrewarmAndCancelledWindowClosesOnlyItsId() {
        val command = WfdAdvertiseCommand(
            owner = WfdOwner.HELPER,
            broadcastName = "Mirax paired prewarm",
            modes = setOf(VideoMode(1920, 1080, 60)),
        )
        assertThat(sink.pairingResult("???")).isEqualTo(SinkConnectionController.PairingResult.Cold)

        val id = "prewarm-test-window"
        var launches = 0
        var closedWindows = 0
        sink.launchPicturePrewarm = { launchedId, claim ->
            assertThat(launchedId).isEqualTo(id)
            assertThat(claim()).isTrue()
            launches++
        }
        val socket = tcp()
        socket.input = scriptedPrewarmInput {
            assertThat(socket.isClosed).isFalse()
            assertThat(prewarmTasks).hasSize(1)
            prewarmTasks.removeFirst().run()
            assertThat(launches).isEqualTo(1)
            assertThat(sink.bindPicturePrewarm(id) { closedWindows++ }).isTrue()

            val otherId = "$id-other"
            assertThat(sink.bindPicturePrewarm(otherId) { fail("duplicate must not claim") }).isFalse()
            sink.releasePicturePrewarm(otherId)
            assertThat(sink.closePicturePrewarm(otherId, beforePlayOnly = true)).isFalse()
            assertThat(sink.isPicturePrewarmLive(id)).isTrue()
            assertThat(closedWindows).isEqualTo(0)

            sink.transportLifetime.cancel {}
            assertThat(sink.isPicturePrewarmLive(id)).isFalse()
            assertThat(sink.bindPicturePrewarm(id) { fail("expired must not claim") }).isFalse()
            assertThat(sink.closePicturePrewarm(id, beforePlayOnly = true)).isFalse()
        }
        assertThat(sink.dialAttempt("192.0.2.20", gen, 1, socket)).isSameInstanceAs(socket)
        assertThat(prewarmTasks).isEmpty()
        val outcome = sink.serve(
            socket,
            command,
            gen,
            null,
            SinkConnectionController.PicturePrewarmPermit(socket, gen, id),
        )
        assertThat(outcome.reachedPlay).isFalse()
        assertThat(outcome.selected).isNull()
        assertThat(prewarmTasks).hasSize(1)
        prewarmTasks.removeFirst().run()
        assertThat(closedWindows).isEqualTo(1)
        assertThat(socket.closes).isEqualTo(1)
    }

    /** Cold fallback keeps the pre-PLAY window cold and stays on the legacy dial path. */
    @Test(timeout = 30_000)
    fun coldServe_neverQueuesPrewarmRequest() {
        val command = WfdAdvertiseCommand(
            owner = WfdOwner.HELPER,
            broadcastName = "Mirax cold dial",
            modes = setOf(VideoMode(1920, 1080, 60)),
        )
        assertThat(sink.pairingResult("UNPAIRED")).isEqualTo(SinkConnectionController.PairingResult.Cold)

        var launches = 0
        sink.launchPicturePrewarm = { _, _ -> launches++ }

        val socket = tcp()
        socket.input = ByteArrayInputStream(ByteArray(0))
        assertThat(sink.dialAttempt("192.0.2.30", gen, 1, socket)).isSameInstanceAs(socket)
        sink.serve(socket, command, gen, null)
        assertThat(prewarmTasks).isEmpty()
        assertThat(launches).isEqualTo(0)
    }

    @Test
    fun oldRtpCloseReplacementDoesNotResetNewDecoderState() {
        val a = udp()
        val b = udp()
        val originalMarker = sink.decoder.lastTouchElapsedRealtimeMs
        val marker = 123_456L
        var callbackCount = 0
        var bGen = -1
        try {
            sink.rtpSocketFactory = { a }
            assertThat(startRtp(gen)).isTrue()
            a.onClose = {
                callbackCount++
                assertThat(sink.transportLifetime.currentGeneration).isEqualTo(gen)
                assertThat(sink.rtpSocket).isNull()
                a.onClose = null
                sink.transportLifetime.cancel {}
                bGen = sink.transportLifetime.beginGeneration()
                sink.rtpSocketFactory = { b }
                assertThat(startRtp(bGen)).isTrue()
                sink.decoder.lastTouchElapsedRealtimeMs = marker
            }

            serveAttempt(tcp(), WfdAdvertiseCommand(WfdOwner.HELPER, "Mirax stale RTP close", setOf(VideoMode(1920, 1080, 60))), "192.0.2.40")

            assertThat(callbackCount).isEqualTo(1)
            assertThat(bGen).isNotEqualTo(gen)
            assertThat(sink.transportLifetime.currentGeneration).isEqualTo(bGen)
            assertThat(sink.rtpSocket).isSameInstanceAs(b)
            assertThat(b.isClosed).isFalse()
            assertThat(b.closes).isEqualTo(0)
            assertThat(sink.decoder.lastTouchElapsedRealtimeMs).isEqualTo(marker)
        } finally {
            a.onClose = null
            sink.decoder.lastTouchElapsedRealtimeMs = originalMarker
        }
    }

    @Test
    fun rtpReceiveWrapper_reusedAcrossReadsWithFullLengthReset() {
        val shortPayload = byteArrayOf(1, 2, 3, 4, 5)
        val longPayload = ByteArray(100) { (it and 0xFF).toByte() }
        val receivedPackets = mutableListOf<DatagramPacket>()
        val preLengths = mutableListOf<Int>()
        val postLengths = mutableListOf<Int>()
        var closed = false
        val fake = object : P2pDatagrams by udp() {
            var calls = 0
            override val isClosed: Boolean get() = closed
            override fun receive(packet: DatagramPacket) {
                preLengths.add(packet.length)
                receivedPackets.add(packet)
                val payload = if (calls++ == 0) shortPayload else longPayload
                val bytes = packet.data
                System.arraycopy(payload, 0, bytes, 0, payload.size)
                packet.address = InetAddress.getByAddress(byteArrayOf(192.toByte(), 0.toByte(), 2.toByte(), 1))
                packet.port = 5000
                // Simulate DatagramSocket.receive clamping length to the datagram.
                packet.length = payload.size
                postLengths.add(packet.length)
                if (calls >= 2) closed = true
            }
            override fun close() { closed = true }
        }
        sink.rtpSocketFactory = { fake }
        sink.pumpElapsedMs = { fake.calls * 80L }
        assertThat(startRtp(gen)).isTrue()
        assertThat(readers).hasSize(1)
        readers.single().run()
        assertThat(sink.playbackDebugStats()).isEqualTo(PlaybackDebugStats(1L, 0L, 0L, null))
        assertThat(receivedPackets).hasSize(2)
        assertThat(preLengths).containsExactly(64 * 1024, 64 * 1024)
        assertThat(postLengths).containsExactly(shortPayload.size, longPayload.size)
        assertThat(receivedPackets[0]).isSameInstanceAs(receivedPackets[1])
        assertThat(fake.calls).isEqualTo(2)

        sink.stopRtp(gen)
        assertThat(sink.playbackDebugStats()).isNull()
        sink.rtpSocketFactory = { udp() }
        assertThat(startRtp(gen)).isTrue()
        assertThat(sink.playbackDebugStats()).isEqualTo(PlaybackDebugStats(0L, 0L, 0L, null))
    }

    @Test
    fun thermalGuardWarnsAtSevereAndEndsAtCriticalOrHigher() {
        assertThat(PlaybackThermalAction.forStatus(PowerManager.THERMAL_STATUS_MODERATE))
            .isEqualTo(PlaybackThermalAction.NONE)
        assertThat(PlaybackThermalAction.forStatus(PowerManager.THERMAL_STATUS_SEVERE))
            .isEqualTo(PlaybackThermalAction.WARN)
        assertThat(PlaybackThermalAction.forStatus(PowerManager.THERMAL_STATUS_CRITICAL))
            .isEqualTo(PlaybackThermalAction.END)
        assertThat(PlaybackThermalAction.forStatus(PowerManager.THERMAL_STATUS_EMERGENCY))
            .isEqualTo(PlaybackThermalAction.END)
    }

    @Test
    fun rtpLateReceiveAfterReplacement_stalePacketCannotFeedRtcpOrOverwriteB() {
        val sourceA = InetAddress.getByAddress(byteArrayOf(192.toByte(), 0.toByte(), 2.toByte(), 1))
        val rtpA = ByteArray(12).apply {
            this[0] = 0x80.toByte()
            this[1] = 33
            this[2] = 0
            this[3] = 7
        }
        val innerA = udp()
        val b = udp()
        var first = true
        val a = object : P2pDatagrams by innerA {
            override fun receive(packet: DatagramPacket) {
                if (first) {
                    first = false
                    sink.transportLifetime.cancel {}
                    val bGen = sink.transportLifetime.beginGeneration()
                    sink.rtpSocketFactory = { b }
                    assertThat(startRtp(bGen)).isTrue()
                }
                System.arraycopy(rtpA, 0, packet.data, 0, rtpA.size)
                packet.address = sourceA
                packet.port = 5000
                packet.length = rtpA.size
            }
        }
        sink.rtpSocketFactory = { a }
        assertThat(startRtp(gen)).isTrue()
        assertThat(readers).hasSize(1)
        readers.first().run()
        assertThat(sink.rtpSocket).isSameInstanceAs(b)
        assertThat(b.isClosed).isFalse()
        assertThat(b.closes).isEqualTo(0)
        assertThat(innerA.closes).isEqualTo(1)
        assertThat(sink.rtcpChannel.stats.remoteAddress).isNull()
    }

    @Test
    fun rtpSameGenerationLateReceiveAfterReplacement_stalePacketCannotFeedRtcpOrOverwriteB() {
        val sourceA = InetAddress.getByAddress(byteArrayOf(192.toByte(), 0.toByte(), 2.toByte(), 1))
        val rtpA = ByteArray(12).apply {
            this[0] = 0x80.toByte()
            this[1] = 33
            this[2] = 0
            this[3] = 7
        }
        val innerA = udp()
        val b = udp()
        var first = true
        val a = object : P2pDatagrams by innerA {
            override fun receive(packet: DatagramPacket) {
                if (first) {
                    first = false
                    sink.rtpSocketFactory = { b }
                    assertThat(startRtp(gen)).isTrue()
                }
                System.arraycopy(rtpA, 0, packet.data, 0, rtpA.size)
                packet.address = sourceA
                packet.port = 5000
                packet.length = rtpA.size
            }
        }
        sink.rtpSocketFactory = { a }
        assertThat(startRtp(gen)).isTrue()
        assertThat(readers).hasSize(1)
        readers.first().run()
        assertThat(sink.transportLifetime.currentGeneration).isEqualTo(gen)
        assertThat(sink.rtpSocket).isSameInstanceAs(b)
        assertThat(b.isClosed).isFalse()
        assertThat(b.closes).isEqualTo(0)
        assertThat(innerA.closes).isEqualTo(1)
        assertThat(sink.rtcpChannel.stats.remoteAddress).isNull()
    }

    /**
     * The shared cancel prefix must return while one RTSP worker is parked inside
     * a synchronous owner read. Contract is narrowly scoped: retirement, socket
     * close, RTP detach, generation advance. It does not join the parked worker
     * and does not interrupt the underlying owner call.
     */
    @Test(timeout = 10_000)
    fun stopWhileOwnerReadParked_retiresAttemptWithoutJoiningOwnerThread() {
        val ownerEntered = CountDownLatch(1)
        val serveDone = CountDownLatch(1)
        var now = 0L
        var ownerCalls = 0
        sink.rtspSessionClockMs = { now }
        sink.pumpElapsedMs = { now }
        sink.ownerGroupState = {
            ownerCalls++
            ownerEntered.countDown()
            Thread.sleep(5_000L)
            "UP 192.0.2.1"
        }
        val socket = tcp().apply {
            var reads = 0
            input = object : InputStream() {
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
                    now += 50L
                    return -1
                }
            }
        }
        var worker: Thread? = null
        try {
            assertThat(sink.dialAttempt("192.0.2.1", gen, 1, socket)).isSameInstanceAs(socket)
            worker = Thread({
                try {
                    sink.serve(socket, WfdAdvertiseCommand(WfdOwner.HELPER, "Mirax owner stop", setOf(VideoMode(1920, 1080, 60))), gen, null)
                } finally {
                    serveDone.countDown()
                }
            }, "mirax-owner-stop-serve").apply { isDaemon = true; start() }
            check(ownerEntered.await(5, SECONDS)) { "serve did not enter owner read" }

            val cancelDone = CountDownLatch(1)
            val deadlineMs = 1_000L
            Thread({
                sink.transportLifetime.cancel {}
                cancelDone.countDown()
            }, "mirax-owner-stop-request").apply { isDaemon = true; start() }
            assertThat(cancelDone.await(deadlineMs, java.util.concurrent.TimeUnit.MILLISECONDS)).isTrue()
            assertThat(ownerCalls).isEqualTo(1)
            assertThat(socket.closes).isEqualTo(1)
            assertThat(sink.transportLifetime.currentGeneration).isNotEqualTo(gen)
            assertThat(sink.rtpSocket).isNull()
            assertThat(serveDone.count).isEqualTo(1L)
        } finally {
            sink.transportLifetime.cancel {}
            worker?.join(6_000)
            assertThat(worker?.isAlive).isNotEqualTo(true)
        }
    }

    private fun serveAttempt(
        socket: BindingTcpFixture,
        command: WfdAdvertiseCommand,
        host: String,
        advertisementSnapshot: Pair<WfdAdvertiseCommand, VideoMode?>? = null,
    ) = run {
        assertThat(sink.dialAttempt(host, gen, 1, socket)).isSameInstanceAs(socket)
        sink.serve(socket, command, gen, advertisementSnapshot)
    }

    private fun m3Socket(): BindingTcpFixture = tcp().apply {
        input = rtspInput(
            header = "GET_PARAMETER rtsp://localhost/wfd1.0 RTSP/1.0\r\n" +
                "CSeq: 2\r\n" +
                "Content-Type: text/parameters\r\n",
            body = "wfd_video_formats\r\n" +
                "wfd_audio_codecs\r\n" +
                "wfd_client_rtp_ports\r\n" +
                "microsoft_custom_video_formats\r\n",
        )
    }

    /** Dispatches queued work while the socket is admitted, before reporting EOF. */
    private fun scriptedPrewarmInput(onFirstRead: () -> Unit): InputStream = object : InputStream() {
        private var firstRead = true

        override fun read(): Int {
            if (firstRead) {
                firstRead = false
                onFirstRead()
            }
            return -1
        }
    }

    private fun rtspInput(header: String, body: String): ByteArrayInputStream {
        val message = header + "Content-Length: ${body.length}\r\n\r\n" + body
        return ByteArrayInputStream(message.toByteArray(StandardCharsets.US_ASCII))
    }

    private fun startRtp(generation: Int): Boolean =
        sink.startRtp(19000, MpegTsDepacketizer(), generation, 101L, -1L)

    private fun tcp(): BindingTcpFixture = BindingTcpFixture(BindingPlatformFixture.unknown())

    private fun udp(): BindingUdpFixture =
        BindingUdpFixture(BindingPlatformFixture.unknown().apply { isTcp = false })
}
