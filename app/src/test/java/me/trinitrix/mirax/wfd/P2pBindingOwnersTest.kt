package me.trinitrix.mirax.wfd

import com.google.common.truth.Truth.assertThat
import me.trinitrix.mirax.wfd.rtsp.MpegTsDepacketizer
import me.trinitrix.mirax.wfd.rtsp.RtcpChannel
import org.junit.After
import org.junit.Assert.assertThrows
import org.junit.Before
import org.junit.Test
import java.net.SocketException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/** Real owner attempts/initialization, with only their native operations replaced. */
class P2pBindingOwnersTest {
    private val sink = SinkConnectionController
    private val oldRtpFactory = sink.rtpSocketFactory
    private val oldAudio = sink.rtpAudioStart
    private val oldAudioStop = sink.rtpAudioStop
    private var activeGeneration = sink.transportLifetime.currentGeneration
    private val oldRtpRunner = sink.rtpReaderRunner
    private val oldRtspBinder = sink.bindRtspSocket
    private val oldReporter = sink.bindingReporter
    private val oldUibcFactory = UibcTouchChannel.socketFactory
    private val oldUibcRunner = UibcTouchChannel.openRunner
    private val oldUibcBinder = UibcTouchChannel.bindSocket
    private val oldUibcWrite = UibcTouchChannel.writeRunner
    private val oldUibcStatus = UibcTouchChannel.onStatus
    private val lines = CopyOnWriteArrayList<String>()
    private val readers = mutableListOf<Runnable>()
    private var audioStarts = 0

    @Before
    fun isolateNativeOperations() {
        sink.bindingReporter = { lines.add(it) }
        sink.rtpAudioStart = { audioStarts++ }
        sink.rtpAudioStop = {}
        sink.transportLifetime.cancel {}
        activeGeneration = sink.transportLifetime.beginGeneration()
        sink.rtpReaderRunner = { readers.add(it) }
        UibcTouchChannel.openRunner = { it.run() }
        UibcTouchChannel.writeRunner = { it.run() }
        UibcTouchChannel.onStatus = { lines.add(it) }
    }

    @After
    fun restoreNativeOperations() {
        sink.transportLifetime.cancel {}
        UibcTouchChannel.close()
        sink.rtpSocketFactory = oldRtpFactory
        sink.rtpAudioStart = oldAudio
        sink.rtpAudioStop = oldAudioStop
        sink.rtpReaderRunner = oldRtpRunner
        sink.bindRtspSocket = oldRtspBinder
        sink.bindingReporter = oldReporter
        UibcTouchChannel.socketFactory = oldUibcFactory
        UibcTouchChannel.openRunner = oldUibcRunner
        UibcTouchChannel.bindSocket = oldUibcBinder
        UibcTouchChannel.writeRunner = oldUibcWrite
        UibcTouchChannel.onStatus = oldUibcStatus
    }

    @Test
    fun rtspUnknownMetadata_stillUsesOriginalBoundedConnect() {
        val native = BindingPlatformFixture.unknown()
        val socket = BindingTcpFixture(native)
        sink.bindRtspSocket = { native.bind() }
        assertThat(sink.dialAttempt("192.0.2.1", activeGeneration, 3, socket)).isSameInstanceAs(socket)
        assertThat(native.events).containsExactly("address", "interface", "connect:3000").inOrder()
        assertThat(socket.closes).isEqualTo(0)
        assertThat(lines.single()).contains("RTSP pre-session generation=$activeGeneration attempt=3")
        assertThat(lines.single()).contains("fallback-unknown")
    }

    @Test
    fun rtspInvokedBindFailure_closesOnlyAttemptBeforeConnect() {
        val cause = SocketException("local denied")
        val native = BindingPlatformFixture.failure(cause)
        val socket = BindingTcpFixture(native)
        sink.bindRtspSocket = { native.bind() }
        val failure = assertThrows(IllegalStateException::class.java) {
            sink.dialAttempt("192.0.2.1", activeGeneration, 4, socket)
        }
        assertThat(failure.cause).isSameInstanceAs(cause)
        assertThat(native.events).doesNotContain("connect:3000")
        assertThat(socket.closes).isEqualTo(1)
        assertThat(lines.single()).contains("failure")
    }

    @Test
    fun rtspConnectFailure_keepsOriginalCauseAndClosesAttempt() {
        val native = BindingPlatformFixture()
        val socket = BindingTcpFixture(native).apply { connectFailure = SocketException("connect refused") }
        sink.bindRtspSocket = { native.bind() }
        val failure = assertThrows(SocketException::class.java) {
            sink.dialAttempt("192.0.2.1", activeGeneration, 5, socket)
        }
        assertThat(failure).isSameInstanceAs(socket.connectFailure)
        assertThat(socket.closes).isEqualTo(1)
    }

    @Test
    fun rtpInvokedBindFailure_closesPendingNoPublicationAudioOrReader() {
        val native = BindingPlatformFixture.deviceFailure(SocketException("device denied")).apply { isTcp = false }
        val socket = BindingUdpFixture(native)
        sink.rtpSocketFactory = { socket }
        assertThat(sink.startRtp(19000, MpegTsDepacketizer(), activeGeneration, 11L, -1L)).isFalse()
        assertThat(sink.rtpSocket).isNull()
        assertThat(socket.closes).isEqualTo(1)
        assertThat(audioStarts).isEqualTo(0)
        assertThat(readers).isEmpty()
        assertThat(socket.receives).isEqualTo(0)
        assertThat(lines.single()).contains("RTP session=11 generation=$activeGeneration")
        assertThat(lines.single()).contains("failure")
    }

    @Test
    fun rtpUnknownMetadata_transfersAfterPortAndBindingBeforeAudioReader() {
        val native = BindingPlatformFixture.unknown().apply { isTcp = false }
        val socket = BindingUdpFixture(native)
        sink.rtpSocketFactory = { socket }
        sink.rtpAudioStart = { native.events.add("audio"); audioStarts++ }
        sink.rtpReaderRunner = { native.events.add("reader"); readers.add(it) }
        assertThat(sink.startRtp(19000, MpegTsDepacketizer(), activeGeneration, 12L, -1L)).isTrue()
        assertThat(sink.rtpSocket).isSameInstanceAs(socket)
        assertThat(native.events).containsExactly("reuse", "buffer:4194304", "port-bind", "address", "interface", "audio", "reader").inOrder()
        assertThat(socket.closes).isEqualTo(0)
        assertThat(lines).hasSize(1)
        assertThat(lines.single()).contains("fallback-unknown")
        sink.stopRtp()
        assertThat(socket.closes).isEqualTo(1)
    }

    @Test
    fun rtpStaleGeneration_cannotPublishOrStartAudioReader() {
        val native = BindingPlatformFixture.unknown().apply { isTcp = false }
        val socket = BindingUdpFixture(native)
        sink.rtpSocketFactory = { socket }
        assertThat(sink.startRtp(19000, MpegTsDepacketizer(), -1, 13L, -1L)).isFalse()
        assertThat(sink.rtpSocket).isNull()
        assertThat(audioStarts).isEqualTo(0)
        assertThat(readers).isEmpty()
        assertThat(socket.closes).isEqualTo(1)
    }

    @Test
    fun rtcpInvokedBindFailure_isUnavailableAndNeverReadsOrSends() {
        val native = BindingPlatformFixture.deviceFailure(SocketException("device denied")).apply { isTcp = false }
        val socket = BindingUdpFixture(native)
        val channel = RtcpChannel()
        channel.socketFactory = { socket }
        channel.readerRunner = { readers.add(it) }
        channel.onStatus = { lines.add(it) }
        try {
            assertThat(channel.start(19001, 19001, null)).isFalse()
            assertThat(socket.closes).isEqualTo(1)
            assertThat(readers).isEmpty()
            assertThat(socket.receives).isEqualTo(0)
            assertThat(socket.reports).isEqualTo(0)
            assertThat(lines.any { it.contains("RTCP feedback unavailable") }).isTrue()
            assertThat(lines.count { it.contains("binding RTCP") }).isEqualTo(1)
        } finally { channel.stop() }
    }

    @Test
    fun rtcpUnknownMetadata_keepsOriginalPortOrderAndFeedbackOwner() {
        val native = BindingPlatformFixture.unknown().apply { isTcp = false }
        val socket = BindingUdpFixture(native)
        val channel = RtcpChannel()
        channel.socketFactory = { socket }
        channel.readerRunner = { readers.add(it) }
        channel.onStatus = { lines.add(it) }
        try {
            assertThat(channel.start(19001, 19001, null)).isTrue()
            assertThat(native.events).containsExactly("reuse", "buffer:65536", "timeout:500", "port-bind", "address", "interface").inOrder()
            assertThat(readers).hasSize(1)
            assertThat(socket.closes).isEqualTo(0)
            assertThat(lines.count { it.contains("binding RTCP") }).isEqualTo(1)
            readers.single().run()
            assertThat(socket.receives).isEqualTo(1)
            assertThat(socket.reports).isEqualTo(1)
        } finally { channel.stop() }
        assertThat(socket.closes).isEqualTo(1)
    }

    @Test
    fun rtcpOptionFailure_closesUntransferredSocket() {
        val socket = BindingUdpFixture(BindingPlatformFixture()).apply { failOption = SocketException("options denied") }
        val channel = RtcpChannel()
        channel.socketFactory = { socket }
        channel.readerRunner = { readers.add(it) }
        try {
            assertThat(channel.start(19001, 19001, null)).isFalse()
            assertThat(socket.closes).isEqualTo(1)
            assertThat(readers).isEmpty()
        } finally { channel.stop() }
    }

    @Test
    fun uibcInvokedBindFailure_isDisplayOnlyWithoutConnectOrDescriptor() {
        val native = BindingPlatformFixture.deviceFailure(SocketException("device denied"))
        val socket = BindingTcpFixture(native)
        UibcTouchChannel.socketFactory = { socket }
        UibcTouchChannel.bindSocket = { native.bind() }
        UibcTouchChannel.open("192.0.2.1", 50000, UibcPackets.HID_SINGLE_TOUCH)
        UibcTouchChannel.setPictureSize(1920, 1200)
        assertThat(socket.closes).isEqualTo(1)
        assertThat(native.events).doesNotContain("connect:3000")
        assertThat(socket.output.size()).isEqualTo(0)
        assertThat(UibcTouchChannel.canForwardInput()).isFalse()
        assertThat(lines.any { it.contains("display-only") }).isTrue()
        assertThat(lines.count { it.contains("binding UIBC") }).isEqualTo(1)
    }

    @Test
    fun uibcUnknownMetadata_keepsPreboundPortConnectDescriptorOrder() {
        val native = BindingPlatformFixture.unknown()
        val socket = BindingTcpFixture(native)
        UibcTouchChannel.socketFactory = { socket }
        UibcTouchChannel.bindSocket = { native.bind() }
        UibcTouchChannel.open("192.0.2.1", 50000, UibcPackets.HID_SINGLE_TOUCH)
        UibcTouchChannel.setPictureSize(1920, 1200)
        assertThat(native.events).containsAtLeast("port-bind", "address", "interface", "tcp-no-delay", "connect:3000", "output").inOrder()
        assertThat(socket.output.size()).isGreaterThan(0)
        assertThat(UibcTouchChannel.canForwardInput()).isTrue()
        assertThat(socket.closes).isEqualTo(0)
        assertThat(lines.count { it.contains("binding UIBC") }).isEqualTo(1)
    }

    @Test
    fun uibcOldBindingCompletion_neverClosesOrPublishesOverNewOwner() {
        val tasks = mutableListOf<Runnable>()
        val first = BindingTcpFixture(BindingPlatformFixture.unknown())
        val second = BindingTcpFixture(BindingPlatformFixture.unknown())
        UibcTouchChannel.openRunner = { tasks.add(it) }
        UibcTouchChannel.socketFactory = { first }
        UibcTouchChannel.bindSocket = {
            UibcTouchChannel.socketFactory = { second }
            UibcTouchChannel.bindSocket = { second.platform.bind() }
            UibcTouchChannel.open("192.0.2.2", 50000, UibcPackets.HID_SINGLE_TOUCH)
            tasks[1].run()
            first.platform.bind()
        }
        UibcTouchChannel.open("192.0.2.1", 50000, UibcPackets.HID_SINGLE_TOUCH)
        tasks[0].run()
        UibcTouchChannel.setPictureSize(1920, 1200)
        assertThat(first.closes).isEqualTo(1)
        assertThat(first.platform.events).doesNotContain("connect:3000")
        assertThat(second.closes).isEqualTo(0)
        assertThat(UibcTouchChannel.canForwardInput()).isTrue()
        assertThat(lines.filter { it.contains("binding UIBC") }.all { it.contains("epoch=") }).isTrue()
    }

    @Test
    fun uibcOldCloseHandle_preservesReplacementAndAllowsCurrentClose() {
        val a = BindingTcpFixture(BindingPlatformFixture.unknown())
        val b = BindingTcpFixture(BindingPlatformFixture.unknown())
        val sockets = listOf(a, b)
        var index = 0
        UibcTouchChannel.socketFactory = { sockets[index++] }
        UibcTouchChannel.bindSocket = { socket ->
            (socket as BindingTcpFixture).platform.bind()
        }
        val aHandle = UibcTouchChannel.open("192.0.2.1", 50000, UibcPackets.HID_SINGLE_TOUCH)
        val bHandle = UibcTouchChannel.open("192.0.2.2", 50000, UibcPackets.HID_SINGLE_TOUCH)
        UibcTouchChannel.setPictureSize(1920, 1200)
        val generation = UibcTouchChannel.inputGeneration()
        assertThat(UibcTouchChannel.canForwardInput()).isTrue()
        val before = b.output.size()

        aHandle.close()

        assertThat(a.closes).isEqualTo(1)
        assertThat(b.closes).isEqualTo(0)
        assertThat(UibcTouchChannel.canForwardInput()).isTrue()
        assertThat(UibcTouchChannel.inputGeneration()).isEqualTo(generation)
        UibcTouchChannel.submit(listOf(UibcContact(0, 10, 20, true)))
        assertThat(b.output.size()).isGreaterThan(before)

        bHandle.close()
        bHandle.close()
        assertThat(b.closes).isEqualTo(1)
        assertThat(UibcTouchChannel.canForwardInput()).isFalse()
    }

    @Test
    fun cursorInvokedBindFailure_usesConfirmedInitializerCleanupAndOwnerRetirement() {
        val native = BindingPlatformFixture.deviceFailure(SocketException("device denied")).apply { isTcp = false; isBound = true }
        val endpoint = BindingCursorFixture(native)
        val posts = LinkedBlockingQueue<Runnable>()
        val statuses = CopyOnWriteArrayList<String>()
        val owner = cursor(posts)
        val outcomes = CopyOnWriteArrayList<P2pBindingResult>()
        owner.onStatus = { statuses.add(it) }
        try {
            owner.open { observer ->
                CursorInitializationFailure.initialize(endpoint, bindEndpoint = { native.bind() }, onBinding = {
                    outcomes.add(it)
                    observer(it)
                }) {}
            }
            assertThat(endpoint.receiveOrClose.await(2, TimeUnit.SECONDS)).isTrue()
            assertThat(endpoint.receives).isEqualTo(0)
            assertThat(endpoint.closes).isEqualTo(1)
            drainUntilRetired(posts, statuses)
            assertThat(outcomes).hasSize(1)
            assertThat(outcomes.single()).isInstanceOf(P2pBindingResult.Failure::class.java)
            assertThat(statuses.any { it.contains("reader failed") }).isTrue()
            assertThat(statuses.any { it.contains("retired epoch=") }).isTrue()
        } finally {
            owner.close()
            endpoint.closed.await(2, TimeUnit.SECONDS)
        }
    }

    @Test
    fun cursorUnknownMetadata_publishesOnlyAfterBindingAndKeepsExistingRetirement() {
        val native = BindingPlatformFixture.unknown().apply { isTcp = false; isBound = true }
        val endpoint = BindingCursorFixture(native)
        val posts = LinkedBlockingQueue<Runnable>()
        val statuses = CopyOnWriteArrayList<String>()
        val owner = cursor(posts)
        owner.onStatus = { statuses.add(it) }
        try {
            owner.open { observer ->
                CursorInitializationFailure.initialize(endpoint, bindEndpoint = { native.bind() }, onBinding = observer) {}
            }
            assertThat(endpoint.receiveOrClose.await(2, TimeUnit.SECONDS)).isTrue()
            assertThat(endpoint.receives).isEqualTo(1)
            assertThat(native.events).containsExactly("address", "interface", "cursor-receive").inOrder()
            while (true) { (posts.poll() ?: break).run() }
            assertThat(statuses.count { it.contains("binding CURSOR") }).isEqualTo(1)
            assertThat(statuses.single { it.contains("binding CURSOR") }).contains("fallback-unknown")
        } finally {
            owner.close()
            assertThat(endpoint.closed.await(2, TimeUnit.SECONDS)).isTrue()
            drainUntilRetired(posts, statuses)
        }
    }

    @Test
    fun rtspStalePreSessionGeneration_doesNotConnect() {
        val native = BindingPlatformFixture.unknown()
        val socket = BindingTcpFixture(native)
        sink.bindRtspSocket = { native.bind() }
        assertThat(sink.dialAttempt("192.0.2.1", -1, 1, socket)).isNull()
        assertThat(native.events).doesNotContain("connect:3000")
        assertThat(socket.closes).isEqualTo(1)
        assertThat(lines.all { it.contains("old-history") }).isTrue()
    }

    @Test
    fun rtcpLateStop_onlyDetachesStartEpoch() {
        val first = BindingUdpFixture(BindingPlatformFixture.unknown().apply { isTcp = false })
        val second = BindingUdpFixture(BindingPlatformFixture.unknown().apply { isTcp = false })
        val channel = RtcpChannel()
        var current = first
        var bEpoch: Long? = null
        channel.socketFactory = { current }
        channel.readerRunner = { task ->
            readers.add(task)
            if (bEpoch == null && current === first) {
                current = second
                bEpoch = channel.startOwned(19001, 19001, null)
            }
        }
        channel.onStatus = { lines.add(it) }
        try {
            val aEpoch = channel.startOwned(19001, 19001, null)
            assertThat(aEpoch).isNotNull()
            assertThat(bEpoch).isNotNull()
            assertThat(aEpoch).isNotEqualTo(bEpoch)
            assertThat(first.closes).isEqualTo(1)
            assertThat(second.closes).isEqualTo(0)
            assertThat(readers).hasSize(2)
            val liveReporter = channel.stats
            channel.stop(aEpoch!!)
            assertThat(second.closes).isEqualTo(0)
            assertThat(channel.stats).isSameInstanceAs(liveReporter)
            channel.stop(bEpoch!!)
            assertThat(second.closes).isEqualTo(1)
        } finally {
            channel.stop()
        }
    }

    @Test
    fun rtcpCancelledReservation_closesOnlyDetachedSocket() {
        val first = BindingUdpFixture(BindingPlatformFixture.unknown().apply { isTcp = false })
        val second = BindingUdpFixture(BindingPlatformFixture.unknown().apply { isTcp = false })
        val channel = RtcpChannel()
        var factoryCalls = 0
        var reserved: RtcpChannel.StartReservation? = null
        var bEpoch: Long? = null
        var liveReporter: me.trinitrix.mirax.wfd.rtsp.RtcpReporter? = null
        channel.socketFactory = {
            factoryCalls++
            if (reserved == null) first else second
        }
        channel.readerRunner = { readers.add(it) }
        channel.onStatus = { lines.add(it) }
        first.onClose = {
            first.onClose = null
            channel.detachForCancel()?.close()
            bEpoch = channel.startOwned(19001, 19001, null)
            liveReporter = channel.stats
        }
        try {
            val aEpoch = channel.startOwned(19001, 19001, null)
            assertThat(aEpoch).isNotNull()
            assertThat(first.closes).isEqualTo(0)
            assertThat(factoryCalls).isEqualTo(1)
            reserved = channel.reserveStart(19001, 19001)
            val oldReservation = reserved
            assertThat(oldReservation).isNotNull()
            assertThat(oldReservation.displaced).isSameInstanceAs(first)
            assertThat(first.closes).isEqualTo(0)
            val readersBeforeFinish = readers.size
            val factoryBeforeFinish = factoryCalls
            val stale = channel.startReserved(oldReservation, null)
            assertThat(stale).isNull()
            assertThat(bEpoch).isNotNull()
            assertThat(bEpoch).isNotEqualTo(aEpoch)
            assertThat(first.closes).isEqualTo(1)
            assertThat(second.closes).isEqualTo(0)
            assertThat(factoryCalls).isEqualTo(factoryBeforeFinish + 1)
            assertThat(channel.stats).isSameInstanceAs(liveReporter)
            assertThat(readers).hasSize(readersBeforeFinish + 1)
        } finally {
            channel.stop()
        }
        assertThat(second.closes).isEqualTo(1)
    }

    @Test
    fun rtcpPendingStartAfterSameGenerationDrop_doesNotPublish() {
        val native = BindingPlatformFixture.unknown()
        val rtsp = BindingTcpFixture(native)
        sink.bindRtspSocket = { native.bind() }
        assertThat(sink.dialAttempt("192.0.2.1", activeGeneration, 1, rtsp)).isSameInstanceAs(rtsp)
        assertThat(sink.handoffRtsp(rtsp, activeGeneration)).isTrue()

        val candidate = BindingUdpFixture(BindingPlatformFixture.unknown().apply { isTcp = false })
        val oldFactory = sink.rtcpChannel.socketFactory
        val oldReaderRunner = sink.rtcpChannel.readerRunner
        val readersBefore = readers.size
        candidate.beforeBinding = {
            assertThat(sink.handoffRtsp(rtsp, activeGeneration)).isTrue()
            sink.dropActiveConnection()
            assertThat(sink.handoffRtsp(rtsp, activeGeneration)).isFalse()
            assertThat(rtsp.closes).isEqualTo(1)
            assertThat(sink.transportLifetime.currentGeneration).isEqualTo(activeGeneration)
        }
        try {
            sink.rtcpChannel.socketFactory = { candidate }
            sink.rtcpChannel.readerRunner = { readers.add(it) }
            val reservation = sink.rtcpChannel.reserveStart(19001, 19001)
            val epoch = sink.rtcpChannel.startReserved(reservation, null)

            assertThat(epoch).isNull()
            assertThat(rtsp.closes).isEqualTo(1)
            assertThat(sink.transportLifetime.currentGeneration).isEqualTo(activeGeneration)
            assertThat(candidate.closes).isEqualTo(1)
            assertThat(readers).hasSize(readersBefore)
        } finally {
            sink.rtcpChannel.socketFactory = oldFactory
            sink.rtcpChannel.readerRunner = oldReaderRunner
            sink.rtcpChannel.stop()
        }
    }

    @Test
    fun rtcpOldFailure_cannotDisableOrCloseNewFeedbackOwner() {
        val first = BindingUdpFixture(BindingPlatformFixture.deviceFailure(SocketException("old denied")).apply { isTcp = false })
        val second = BindingUdpFixture(BindingPlatformFixture.unknown().apply { isTcp = false })
        val channel = RtcpChannel()
        channel.socketFactory = { first }
        channel.readerRunner = { readers.add(it) }
        channel.onStatus = { lines.add(it) }
        first.beforeBinding = {
            channel.socketFactory = { second }
            assertThat(channel.start(19001, 19001, null)).isTrue()
        }
        try {
            assertThat(channel.start(19001, 19001, null)).isFalse()
            assertThat(first.closes).isEqualTo(1)
            assertThat(second.closes).isEqualTo(0)
            assertThat(readers).hasSize(1)
            assertThat(lines.none { it.contains("feedback unavailable") && !it.contains("old-history") }).isTrue()
        } finally { channel.stop() }
        assertThat(second.closes).isEqualTo(1)
    }

    @Test
    fun cursorBindingAfterCancellation_neverReceivesOrEmitsNewOwnerStatus() {
        val native = BindingPlatformFixture.unknown().apply { isTcp = false; isBound = true }
        val endpoint = BindingCursorFixture(native)
        val posts = LinkedBlockingQueue<Runnable>()
        val statuses = CopyOnWriteArrayList<String>()
        val owner = cursor(posts)
        owner.onStatus = { statuses.add(it) }
        try {
            owner.open { observer ->
                CursorInitializationFailure.initialize(endpoint, bindEndpoint = {
                    owner.close()
                    native.bind()
                }, onBinding = observer) {}
            }
            assertThat(endpoint.closed.await(2, TimeUnit.SECONDS)).isTrue()
            drainUntilRetired(posts, statuses)
            assertThat(endpoint.receives).isEqualTo(0)
            assertThat(endpoint.closes).isEqualTo(1)
            assertThat(statuses.none { it.contains("binding CURSOR") }).isTrue()
        } finally { owner.close() }
    }

    private fun cursor(posts: LinkedBlockingQueue<Runnable>): CursorChannel<String> = CursorChannel(
        images = object : CursorImages<String> {
            override fun probe(bytes: ByteArray): CursorBounds? = null
            override fun decode(bytes: ByteArray, length: Int, imageType: Int): DecodedCursor<String>? = null
        },
        post = { task, _ -> posts.add(task) },
        nowMs = { 2000L },
    )

    private fun drainUntilRetired(posts: LinkedBlockingQueue<Runnable>, statuses: List<String>) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
        while (statuses.none { it.contains("retired epoch=") } && System.nanoTime() < deadline) {
            posts.poll(20, TimeUnit.MILLISECONDS)?.run()
        }
    }
}
