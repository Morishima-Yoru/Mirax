package me.trinitrix.mirax.wfd

import com.google.common.truth.Truth.assertThat
import org.junit.After
import org.junit.Test
import java.net.DatagramPacket
import java.net.SocketException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import org.junit.Assert.assertTrue
import java.io.Closeable

/** Baselines the production reader with typed images and no native socket or bitmap. */
class MicrosoftCursorChannelTest {
    private data class ImageToken(val name: String)
    private data class Delivery(val image: ImageToken?, val hotspotX: Int, val hotspotY: Int) {
        constructor(shape: CursorShape<ImageToken>?) : this(shape?.image, shape?.hotspotX ?: 0, shape?.hotspotY ?: 0)
    }
    private data class Posted(val task: Runnable, val delayMs: Long)

    private val token = ImageToken("decoded-cursor")
    private val decodedInputs = LinkedBlockingQueue<ByteArray>()
    private val decodedLengths = LinkedBlockingQueue<Int>()
    private val posts = LinkedBlockingQueue<Posted>()
    private val endpoint = FakeDatagrams()
    private var factoryCalls = 0
    private val channel = CursorChannel(
        images = object : CursorImages<ImageToken> {
            override fun probe(bytes: ByteArray): CursorBounds = CursorBounds(32, 32, true)

            override fun decode(bytes: ByteArray, length: Int, imageType: Int): DecodedCursor<ImageToken> {
                decodedInputs.add(bytes.copyOf())
                decodedLengths.add(length)
                return DecodedCursor(token, 32, 32, 4_096)
            }
        },
        post = { task, delayMs -> posts.add(Posted(task, delayMs)) },
        nowMs = { 2_000L },
    )

    /** Releases the fake blocked receive without touching any native endpoint. */
    @After
    fun closeFakeEndpoint() {
        if (factoryCalls == 0) return
        channel.close()
        assertThat(endpoint.released.await(2, TimeUnit.SECONDS)).isTrue()
        assertThat(endpoint.isClosed).isTrue()
    }

    /** Exercises Start/Continue through the real reader and deferred non-null callback. */
    @Test
    fun readerAssemblesShapeAndPostsTypedImageWithHotspot() {
        // Matches the parser's synthetic signature fixture, not a native-decodable PNG.
        val encoded = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A)
        val deliveries = mutableListOf<Delivery>()
        val positions = mutableListOf<Pair<Int, Int>>()
        channel.onBitmap = { shape -> deliveries.add(Delivery(shape)) }
        channel.onPosition = { _, x, y -> positions.add(x to y) }
        endpoint.enqueue(shapeStart(encoded.size, encoded.copyOfRange(0, 4)))
        endpoint.enqueue(shapeContinue(encoded.size, 4, encoded.copyOfRange(4, encoded.size)))

        openFakeEndpoint()
        val positionPost = nextPost()
        val imagePost = nextPost()
        assertThat(endpoint.blocked.await(2, TimeUnit.SECONDS)).isTrue()
        assertThat(deliveries).isEmpty()
        assertThat(positions).isEmpty()
        assertThat(decodedInputs.poll(2, TimeUnit.SECONDS)).isEqualTo(encoded)
        assertThat(decodedLengths.poll(2, TimeUnit.SECONDS)).isEqualTo(encoded.size)
        assertThat(endpoint.receiveCapacities.take()).isEqualTo(64 * 1024)
        assertThat(endpoint.receiveCapacities.take()).isEqualTo(64 * 1024)

        positionPost.task.run()
        imagePost.task.run()
        assertThat(positions).containsExactly(12 to 10)
        assertThat(deliveries).containsExactly(Delivery(token, 18, 15))
    }

    /** Exercises a position packet through the same reader without image decoding. */
    @Test
    fun readerPostsPositionWithoutDecodingImage() {
        val positions = mutableListOf<Pair<Int, Int>>()
        val statuses = LinkedBlockingQueue<String>()
        channel.onPosition = { _, x, y -> positions.add(x to y) }
        channel.onStatus = { statuses.add(it) }
        endpoint.enqueue(packet(MicrosoftCursorPackets.MSG_POSITION, 4).apply {
            putShort(13)
            putShort(10)
        }.array())

        openFakeEndpoint()
        val positionPost = nextPost()
        assertThat(endpoint.blocked.await(2, TimeUnit.SECONDS)).isTrue()
        assertThat(positions).isEmpty()
        positionPost.task.run()
        while (posts.isNotEmpty()) nextPost().task.run()
        assertThat(statuses.poll(2, TimeUnit.SECONDS)).isEqualTo("hardware cursor UDP on 19002")
        assertThat(positions).containsExactly(13 to 10)
        assertThat(decodedInputs).isEmpty()
        assertThat(decodedLengths).isEmpty()
    }

    @Test
    fun firstBitmapSeedsLatestDetachedPosition_thenEveryMoveIsDeliveredInOrder(): Unit = Rig().use { r ->
        r.channel.onPosition = null
        r.channel.onBitmap = null
        r.start()
        r.send(start(9, image(1)), position(3, 4), position(-5, -7))
        assertThat(r.decodes.get()).isEqualTo(0)

        val events = mutableListOf<Triple<Long, Int, Int>>()
        r.channel.onPosition = { epoch, x, y -> events.add(Triple(epoch, x, y)) }
        r.channel.onBitmap = { shape ->
            if (shape != null) events.add(Triple(shape.epoch, shape.position.x, shape.position.y))
        }
        r.tick()
        r.send(position(11, 12), position(13, 14))
        r.runReady()
        val epoch = events.first().first
        assertThat(events).containsExactly(
            Triple(epoch, -5, -7), Triple(epoch, 11, 12), Triple(epoch, 13, 14),
        ).inOrder()

        r.channel.close()
        r.awaitRetired()
        r.endpoint = r.newEndpoint()
        r.start()
        events.clear()
        r.send(start(9, image(2), x = 20))
        r.runReady()
        val newEpoch = events.first().first
        assertThat(newEpoch).isNotEqualTo(epoch)
        assertThat(events).containsExactly(Triple(newEpoch, 20, 10), Triple(newEpoch, 20, 10))
    }

    /** Records lazy factory use without constructing a socket or querying interfaces. */
    private fun openFakeEndpoint() {
        assertThat(factoryCalls).isEqualTo(0)
        channel.open {
            factoryCalls++
            endpoint
        }
        assertThat(endpoint.blocked.await(2, TimeUnit.SECONDS)).isTrue()
        assertThat(factoryCalls).isEqualTo(1)
    }

    /** Returns a deferred callback and verifies the existing immediate enqueue delay. */
    private fun nextPost(): Posted {
        val posted = checkNotNull(posts.poll(2, TimeUnit.SECONDS)) { "Reader did not post callback" }
        assertThat(posted.delayMs).isEqualTo(0L)
        return posted
    }

    /** Builds the same positive RTP-prefixed envelope as the existing parser tests. */
    private fun packet(type: Int, payloadSize: Int): ByteBuffer =
        ByteBuffer.allocate(12 + 3 + payloadSize).order(ByteOrder.BIG_ENDIAN).apply {
            position(12)
            put(type.toByte())
            putShort((3 + payloadSize).toShort())
        }

    /** Builds a position packet with signed wire coordinates. */
    private fun position(x: Int, y: Int): ByteArray = packet(MicrosoftCursorPackets.MSG_POSITION, 4).apply {
        putShort(x.toShort())
        putShort(y.toShort())
    }.array()

    /** Builds a positive Start using the existing parser fixture's header values. */
    private fun shapeStart(total: Int, chunk: ByteArray): ByteArray =
        packet(MicrosoftCursorPackets.MSG_SHAPE_START, 15 + chunk.size).apply {
            putInt(total)
            putShort(0x1234)
            putShort(12)
            putShort(10)
            put(MicrosoftCursorPackets.IMAGE_COLOR_PNG.toByte())
            putShort(18)
            putShort(15)
            put(chunk)
        }.array()

    /** Builds the matching Continue with the parser's unsigned-width wire fields. */
    private fun shapeContinue(total: Int, offset: Int, chunk: ByteArray): ByteArray =
        packet(MicrosoftCursorPackets.MSG_SHAPE_CONTINUE, 10 + chunk.size).apply {
            putInt(total)
            putShort(0x1234)
            putInt(offset)
            put(chunk)
        }.array()

    @Test
    fun completedDuplicateDoesNotDecodeAgain() = Rig().use { r ->
        r.start()
        val bytes = image(1)
        r.send(start(bytes.size, bytes.copyOfRange(0, 4)), continuation(bytes.size, 4, bytes.copyOfRange(4, bytes.size)))
        r.runReady()
        repeat(3) { r.send(continuation(bytes.size, 4, bytes.copyOfRange(4, bytes.size))) }
        r.send(start(bytes.size, bytes))
        r.tick()
        assertThat(r.decodes.get()).isEqualTo(1)
        assertThat(r.deliveries.filter { it.image != null }).hasSize(1)
    }

    @Test
    fun invalidProbeNeverFullyDecodes() {
        for (bounds in listOf(CursorBounds(65, 1, true), CursorBounds(0, 32, true), CursorBounds(32, 32, false))) {
            Rig().use { r ->
                r.bounds = bounds
                r.start()
                r.send(start(9, image(1)))
                assertThat(r.decodes.get()).isEqualTo(0)
                assertThat(r.probes.get()).isEqualTo(1)
            }
        }
    }

    @Test
    fun malformedChunkIsNotClippedIntoSuccess() = Rig().use { r ->
        r.start()
        r.send(start(8, image(1)))
        r.runReady()
        assertThat(r.allocations).isEmpty()
        assertThat(r.decodes.get()).isEqualTo(0)
        assertThat(r.deliveries.filter { it.image != null }).isEmpty()
    }

    @Test
    fun hugeOrUnsupportedStartDoesNotReachAllocator() {
        for (total in listOf(0, 65_537, Int.MAX_VALUE, Int.MIN_VALUE, -1)) {
            Rig().use { r ->
                r.start()
                r.send(start(total, byteArrayOf(1)))
                assertThat(r.allocations).isEmpty()
                assertThat(r.coverageAllocations).isEmpty()
                assertThat(r.decodes.get()).isEqualTo(0)
            }
        }
        Rig().use { r ->
            r.start()
            r.send(start(9, image(1), type = 99))
            assertThat(r.allocations).isEmpty()
        }
    }

    @Test
    fun queuedImagePositionAndHideNeverReadReplacementListeners() = Rig().use { r ->
        r.start()
        r.send(start(9, image(1)))
        val replacement = CopyOnWriteArrayList<Delivery>()
        val positions = CopyOnWriteArrayList<Pair<Int, Int>>()
        r.channel.close()
        r.channel.onBitmap = { shape -> replacement.add(Delivery(shape)) }
        r.channel.onPosition = { _, x, y -> positions.add(x to y) }
        r.runReady()
        assertThat(replacement).isEmpty()
        assertThat(positions).isEmpty()
    }

    @Test
    fun outOfOrderAndIdenticalOverlapsComplete(): Unit = Rig().use { r ->
        val bytes = image(2)
        r.start()
        r.send(start(bytes.size, bytes.copyOfRange(0, 2)))
        r.send(continuation(bytes.size, 6, bytes.copyOfRange(6, bytes.size)))
        r.send(start(bytes.size, bytes.copyOfRange(0, 2)))
        r.send(continuation(bytes.size, 1, bytes.copyOfRange(1, 7)))
        r.runReady()
        assertThat(r.deliveries.filter { it.image != null }).hasSize(1)
        assertThat(r.trace).containsExactly("probe", "decode").inOrder()
        assertThat(r.lengths).containsExactly(bytes.size)
    }

    @Test
    fun conflictingOverlapAndMismatchedTotalInvalidateAssembly() {
        for (bad in listOf(continuation(9, 0, byteArrayOf(7)), continuation(10, 4, byteArrayOf(1)), continuation(9, Int.MAX_VALUE, byteArrayOf(1)))) {
            Rig().use { r ->
                val bytes = image(1)
                r.start()
                r.send(start(9, bytes.copyOfRange(0, 4)), bad, continuation(9, 4, bytes.copyOfRange(4, 9)))
                assertThat(r.decodes.get()).isEqualTo(0)
                r.send(start(9, bytes))
                r.runReady()
                assertThat(r.deliveries.filter { it.image != null }).hasSize(1)
            }
        }
    }

    @Test
    fun foreignContinueDoesNotCorruptActiveAssembly() = Rig().use { r ->
        val bytes = image(1)
        r.start()
        r.send(start(9, bytes.copyOfRange(0, 4)), continuation(9, 4, byteArrayOf(2), id = 99), continuation(9, 4, bytes.copyOfRange(4, 9)))
        r.runReady()
        assertThat(r.decodes.get()).isEqualTo(1)
    }

    @Test
    fun attemptBudgetCountsDuplicateStartsAndContinuations() {
        for (useStart in listOf(false, true)) {
            Rig().use { r ->
                val bytes = image(1)
                r.start()
                val first = start(9, bytes.copyOfRange(0, 4))
                r.send(first)
                repeat(255) { r.endpoint.offer(if (useStart) first else continuation(9, 0, bytes.copyOfRange(0, 4))) }
                r.endpoint.sync()
                r.send(continuation(9, 4, bytes.copyOfRange(4, 9)))
                assertThat(r.decodes.get()).isEqualTo(0)
                r.send(start(9, bytes))
                assertThat(r.decodes.get()).isEqualTo(1)
            }
        }
    }

    @Test
    fun attempt256CanCompleteAndCap65536IsAccepted() = Rig().use { r ->
        val bytes = image(1)
        r.start()
        r.send(start(9, bytes.copyOfRange(0, 4)))
        repeat(254) { r.endpoint.offer(continuation(9, 0, bytes.copyOfRange(0, 4))) }
        r.send(continuation(9, 4, bytes.copyOfRange(4, 9)))
        r.runReady()
        val large = ByteArray(65_536) { 1 }.also { System.arraycopy(bytes, 0, it, 0, bytes.size) }
        r.send(start(large.size, large.copyOfRange(0, 32)), continuation(large.size, 32, large.copyOfRange(32, large.size)))
        r.runReady()
        assertThat(r.decodes.get()).isEqualTo(2)
        assertThat(r.allocations.maxOrNull()).isEqualTo(65_536)
    }

    @Test
    fun duplicateDoesNotExtendDeadlineAtZeroOrWrappedClock() {
        for (initial in listOf(0L, Long.MAX_VALUE - 500)) {
            Rig().use { r ->
                val bytes = image(1)
                r.clock.set(initial)
                r.start()
                val first = start(9, bytes.copyOfRange(0, 4))
                r.send(first)
                r.clock.set(initial + 999L)
                r.send(first)
                r.clock.set(initial + 1_000L)
                r.tick()
                r.send(continuation(9, 4, bytes.copyOfRange(4, 9)))
                assertThat(r.decodes.get()).isEqualTo(0)
            }
        }
    }

    @Test
    fun sameIdSamePrefixDifferentTailAndHotspotReplace() = Rig().use { r ->
        r.start()
        val first = image(1)
        r.send(start(9, first.copyOfRange(0, 4)), continuation(9, 4, first.copyOfRange(4, 9)))
        r.runReady()
        val next = image(2)
        r.send(start(9, next.copyOfRange(0, 4)), continuation(9, 4, next.copyOfRange(4, 9)))
        r.runReady()
        r.send(start(9, next, hotspotX = 17))
        r.runReady()
        r.send(start(9, next, hotspotX = 17, x = 99))
        r.tick()
        r.runReady()
        assertThat(r.decodes.get()).isEqualTo(3)
        assertThat(r.deliveries.filter { it.image != null }.map { it.hotspotX }).containsExactly(18, 18, 17).inOrder()
        assertThat(r.positions).contains(99 to 10)
    }

    @Test
    fun indistinguishableActiveStartWithConflictingTailIsRejected() = Rig().use { r ->
        r.start()
        val bytes = image(1)
        r.send(start(9, bytes.copyOfRange(0, 4)), continuation(9, 7, bytes.copyOfRange(7, 9)))
        r.send(start(9, bytes.copyOfRange(0, 4)), continuation(9, 7, byteArrayOf(0x0A, 2)), continuation(9, 4, bytes.copyOfRange(4, 7)))
        assertThat(r.decodes.get()).isEqualTo(0)
    }

    @Test
    fun signatureHotspotAndReturnedMetadataAreValidated() {
        Rig().use { r ->
            r.start()
            r.send(start(9, ByteArray(9)))
            assertThat(r.probes.get()).isEqualTo(0)
            assertThat(r.decodes.get()).isEqualTo(0)
        }
        for (hotspot in listOf(32, 65_535)) {
            Rig().use { r ->
                r.start()
                r.send(start(9, image(1), hotspotX = hotspot))
                assertThat(r.decodes.get()).isEqualTo(0)
            }
        }
        for (metadata in listOf(Triple(65, 32, 4_096), Triple(32, 0, 4_096), Triple(16, 32, 4_096), Triple(32, 32, 32_769), Triple(32, 32, -1))) {
            Rig().use { r ->
                r.metadata = metadata
                r.start()
                r.send(start(9, image(1)))
                r.runReady()
                assertThat(r.deliveries.filter { it.image != null }).isEmpty()
            }
        }
        Rig().use { r ->
            r.metadata = Triple(32, 32, 32_768)
            r.start()
            r.send(start(9, image(1)))
            r.runReady()
            assertThat(r.deliveries.filter { it.image != null }).hasSize(1)
        }
    }

    @Test
    fun failedProbeOrDecodeIsTerminalForExactCurrentIdentity() {
        for (failure in listOf("probe-null", "probe-throw", "decode-null", "decode-throw")) {
            Rig().use { r ->
                r.failure = failure
                r.start()
                r.send(start(9, image(1)))
                repeat(3) { r.send(start(9, image(1))); r.tick() }
                assertThat(r.probes.get()).isEqualTo(1)
                assertThat(r.decodes.get()).isAtMost(1)
                r.runReady()
                assertThat(r.deliveries.filter { it.image != null }).isEmpty()
            }
        }
    }

    @Test
    fun disabledAllocatesNothingAndInvalidShapeKeepsLastCursor() = Rig().use { r ->
        r.start()
        r.send(start(9, image(1)))
        r.runReady()
        r.send(start(9, image(2), hotspotX = 32))
        r.runReady()
        assertThat(r.deliveries.map { it.image != null }).containsExactly(true)
        val allocations = r.allocations.size
        val decodes = r.decodes.get()
        r.send(start(0, byteArrayOf(), type = MicrosoftCursorPackets.IMAGE_DISABLED))
        r.runReady()
        assertThat(r.allocations).hasSize(allocations)
        assertThat(r.decodes.get()).isEqualTo(decodes)
        assertThat(r.deliveries.last().image).isNull()
    }

    @Test
    fun pendingUiAllowsOnlyOneDecodeAndLatestReadyCandidate() = Rig().use { r ->
        r.channel.onPosition = null
        r.channel.onStatus = null
        r.start()
        repeat(20) { r.send(start(9, image(it))) }
        assertThat(r.decodes.get()).isEqualTo(1)
        assertThat(r.posts.count { it.delayMs == 0L }).isEqualTo(1)
        r.runReady()
        r.tick()
        r.runReady()
        assertThat(r.decodes.get()).isEqualTo(2)
        assertThat(r.deliveries.filter { it.image != null }.last().image?.name).endsWith(":19")
    }

    @Test
    fun inflightCallbackRemainsBusyAndCloseDoesNotHoldItsLock() = Rig().use { r ->
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        r.channel.onBitmap = { shape ->
            if (shape != null) {
                entered.countDown()
                assertTrue("test callback cleanup", release.await(4, TimeUnit.SECONDS))
                r.deliveries.add(Delivery(shape))
            }
        }
        r.start()
        r.send(start(9, image(1)))
        val ui = Thread { r.runReady() }.also { it.start() }
        try {
            assertTrue("callback entered", entered.await(2, TimeUnit.SECONDS))
            repeat(10) { r.send(start(9, image(it + 2))) }
            assertThat(r.decodes.get()).isEqualTo(1)
            val closed = CountDownLatch(1)
            val caller = Thread { r.channel.close(); closed.countDown() }.also { it.start() }
            assertTrue("close must not wait for UI callback", closed.await(2, TimeUnit.SECONDS))
            caller.join(2_000)
        } finally {
            release.countDown()
            ui.join(3_000)
        }
        assertThat(ui.isAlive).isFalse()
    }

    @Test
    fun initialShapeWaitsForListenerAndReplacementRejectsQueuedWork() = Rig().use { r ->
        r.channel.onBitmap = null
        r.start()
        r.send(start(9, image(1)))
        assertThat(r.decodes.get()).isEqualTo(0)
        r.channel.onBitmap = { shape -> r.deliveries.add(Delivery(shape)) }
        r.tick()
        val replacement = CopyOnWriteArrayList<Delivery>()
        r.channel.onBitmap = { shape -> replacement.add(Delivery(shape)) }
        r.runReady()
        assertThat(replacement).isEmpty()
        r.send(start(9, image(2)))
        r.runReady()
        assertThat(replacement.filter { it.image != null }).hasSize(1)
    }

    @Test
    fun rejectedPostDoesNotRetryDuplicateOrKeepUiBusy() = Rig().use { r ->
        r.acceptPost = false
        r.start()
        r.send(start(9, image(1)))
        repeat(5) { r.send(start(9, image(1))); r.tick() }
        assertThat(r.decodes.get()).isEqualTo(1)
        assertThat(r.posts).isEmpty()
        r.acceptPost = true
        r.send(start(9, image(2)))
        r.runReady()
        assertThat(r.deliveries.filter { it.image != null }).hasSize(1)
    }

    @Test
    fun boundedErrorsAndStatusRevisionDoNotLeakToNewListener() = Rig().use { r ->
        r.start()
        repeat(50) { r.endpoint.offer(start(8, image(1))) }
        r.endpoint.sync()
        val replacement = CopyOnWriteArrayList<String>()
        r.channel.onStatus = { replacement.add(it) }
        r.runReady()
        assertThat(replacement).isEmpty()
        assertThat(r.statuses.size).isAtMost(3)
    }

    @Test
    fun stubbornDecodeQuarantinesUntilLateCleanupAndExplicitOpen() = Rig().use { r ->
        r.decodeGate = CountDownLatch(1)
        r.start()
        r.endpoint.offer(start(9, image(1)))
        assertTrue("decode entered", r.decodeEntered.await(2, TimeUnit.SECONDS))
        r.channel.close()
        r.open()
        assertThat(r.factories.get()).isEqualTo(1)
        r.runWatchdog()
        r.runReady()
        assertThat(r.statuses.any { it.contains("quarantin") }).isTrue()
        r.decodeGate?.countDown()
        r.awaitRetired()
        r.runReady()
        assertThat(r.deliveries.filter { it.image != null }).isEmpty()
        r.endpoint = r.newEndpoint()
        r.start()
        r.send(start(9, image(2)))
        r.runReady()
        assertThat(r.factories.get()).isEqualTo(2)
        assertThat(r.deliveries.filter { it.image != null }).hasSize(1)
    }

    @Test
    fun stubbornReceiveOrClosePreventsReplacementWithoutWorkerGrowth() {
        for (blockClose in listOf(false, true)) {
            Rig().use { r ->
                if (blockClose) r.endpoint.closeGate = CountDownLatch(1) else r.endpoint.receiveGate = CountDownLatch(1)
                r.open()
                assertTrue("receive entered", r.endpoint.entered.await(2, TimeUnit.SECONDS))
                val returned = CountDownLatch(1)
                val caller = Thread { r.channel.close(); returned.countDown() }.also { it.start() }
                try {
                    assertTrue("close caller returns", returned.await(2, TimeUnit.SECONDS))
                    repeat(3) { r.channel.close(); r.open() }
                    assertThat(r.factories.get()).isEqualTo(1)
                    r.runWatchdog()
                    r.runReady()
                    assertThat(r.statuses.any { it.contains("quarantin") }).isTrue()
                    assertTrue("retirement worker reaches native close", r.endpoint.closeEntered.await(2, TimeUnit.SECONDS))
                    assertThat(r.endpoint.closeCalls.get()).isEqualTo(1)
                } finally {
                    r.endpoint.release()
                    caller.join(3_000)
                }
                r.awaitRetired()
            }
        }
    }

    @Test
    fun stubbornFactoryCannotReviveCancelledStartOrCreateB() = Rig().use { r ->
        r.factoryGate = CountDownLatch(1)
        val returned = CountDownLatch(1)
        val caller = Thread { r.open(); returned.countDown() }.also { it.start() }
        try {
            assertTrue("factory entered", r.factoryEntered.await(2, TimeUnit.SECONDS))
            assertTrue("open caller returns", returned.await(2, TimeUnit.SECONDS))
            r.channel.close()
            r.open()
            assertThat(r.factories.get()).isEqualTo(1)
            r.runWatchdog()
            r.runReady()
            assertThat(r.statuses.any { it.contains("quarantin") }).isTrue()
        } finally {
            r.factoryGate?.countDown()
            caller.join(3_000)
        }
        r.awaitRetired()
        assertThat(r.endpoint.closeCalls.get()).isEqualTo(1)
        assertThat(r.deliveries.filter { it.image != null }).isEmpty()
    }

    @Test
    fun closeFailureKeepsOwnershipUnknownAndRefusesB() = Rig().use { r ->
        r.endpoint.failClose = true
        r.start()
        r.channel.close()
        assertTrue("close attempted", r.endpoint.closeEntered.await(2, TimeUnit.SECONDS))
        r.open()
        assertThat(r.factories.get()).isEqualTo(1)
        r.runWatchdog()
        r.runReady()
        r.awaitStatus("quarantin")
        assertThat(r.statuses.any { it.contains("quarantin") }).isTrue()
    }

    @Test
    fun oldEpochCallbacksCannotOverwriteNewSession() = Rig().use { r ->
        r.start()
        r.send(start(9, image(1)))
        r.channel.close()
        val newer = CopyOnWriteArrayList<Delivery>()
        val positions = CopyOnWriteArrayList<Pair<Int, Int>>()
        val statuses = CopyOnWriteArrayList<String>()
        r.channel.onBitmap = { shape -> newer.add(Delivery(shape)) }
        r.channel.onPosition = { _, x, y -> positions.add(x to y) }
        r.awaitRetired()
        r.channel.onStatus = { statuses.add(it); r.statuses.add(it) }
        assertThat(newer).isEmpty()
        assertThat(positions).isEmpty()
        r.endpoint = r.newEndpoint()
        r.start()
        r.send(start(9, image(2), x = 77))
        r.runReady()
        assertThat(newer.filter { it.image != null }).hasSize(1)
        assertThat(newer.filter { it.image != null }.single().image?.name).endsWith(":2")
        assertThat(positions).containsExactly(77 to 10)
        assertThat(statuses.none { it.contains("first") && it.contains("epoch=1") }).isTrue()
    }

    @Test
    fun oldCursorCloseHandle_preservesReplacementEndpointAndStatus() = Rig().use { r ->
        val aEndpoint = r.endpoint
        val aHandle = requireNotNull(r.open())
        assertThat(aHandle).isNotNull()
        r.endpoint.sync()
        r.channel.close()
        r.awaitRetired()
        assertThat(aEndpoint.closeCalls.get()).isEqualTo(1)

        val bStatuses = CopyOnWriteArrayList<String>()
        r.endpoint = r.newEndpoint()
        val bHandle = requireNotNull(r.open { bStatuses.add(it) })
        r.endpoint.sync()
        r.runReady()

        aHandle.close()
        assertThat(aEndpoint.closeCalls.get()).isEqualTo(1)
        assertThat(r.endpoint.closeCalls.get()).isEqualTo(0)
        assertThat(r.channel.onStatus).isNotNull()

        r.send(packet(1, 4).apply { putShort(77); putShort(10) }.array())
        r.runReady()
        assertThat(r.positions).containsExactly(77 to 10)
        assertThat(bStatuses.any { it.contains("hardware cursor UDP on") }).isTrue()

        bHandle.close()
        assertThat(r.channel.onStatus).isNull()
        bHandle.close()
        assertThat(r.channel.onStatus).isNull()
    }

    @Test
    fun oldInflightFinallyCannotResetNewSessionOrInvokeNewListener() = Rig().use { r ->
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        r.channel.onBitmap = { shape ->
            if (shape != null) {
                entered.countDown()
                assertTrue("release old callback", release.await(5, TimeUnit.SECONDS))
            }
        }
        r.start()
        r.send(start(9, image(1)))
        val ui = Thread { r.runReady() }.also { it.start() }
        val newer = CopyOnWriteArrayList<Delivery>()
        try {
            assertTrue("old callback entered", entered.await(2, TimeUnit.SECONDS))
            r.channel.close()
            r.awaitRetired()
            r.channel.onBitmap = { shape -> newer.add(Delivery(shape)) }
            r.endpoint = r.newEndpoint()
            r.start()
            r.send(start(9, image(2)))
            assertThat(r.decodes.get()).isEqualTo(1)
        } finally {
            release.countDown()
            ui.join(3_000)
        }
        assertThat(ui.isAlive).isFalse()
        r.runReady()
        r.tick()
        r.runReady()
        assertThat(newer.filter { it.image != null }).hasSize(1)
        assertThat(newer.filter { it.image != null }.single().image?.name).endsWith(":2")
    }

    @Test
    fun statusRemovalDoesNotCancelCurrentCloseHide() = Rig().use { r ->
        r.start()
        r.send(start(9, image(1)))
        r.runReady()
        r.channel.close()
        r.channel.onStatus = null
        r.runReady()
        assertThat(r.deliveries.map { it.image != null }).containsExactly(true, false).inOrder()
    }

    @Test
    fun maskedPngAndActualHotspotEdgesAreAccepted() {
        for (edge in listOf(32 to 16, 64 to 64)) {
            Rig().use { r ->
                r.bounds = CursorBounds(edge.first, edge.second, true)
                r.metadata = Triple(edge.first, edge.second, 32_768)
                val shapes = mutableListOf<CursorShape<ImageToken>>()
                r.channel.onBitmap = { shape -> if (shape != null) shapes.add(shape) }
                r.start()
                r.send(start(9, image(1), type = 3, hotspotX = edge.first - 1, hotspotY = edge.second - 1))
                r.runReady()
                r.send(start(9, image(1), type = 2, hotspotX = edge.first - 1, hotspotY = edge.second - 1))
                r.runReady()
                assertThat(shapes.map { it.imageType }).containsExactly(3, 2).inOrder()
                assertThat(shapes.last().hotspotY).isEqualTo(edge.second - 1)
                assertThat(r.decodes.get()).isEqualTo(2)
            }
        }
        Rig().use { r ->
            r.start()
            r.send(start(9, image(1), hotspotY = 32))
            assertThat(r.decodes.get()).isEqualTo(0)
        }
    }

    @Test
    fun thrownPostClearsPayloadAndDoesNotCauseDuplicateDecodeStorm() = Rig().use { r ->
        r.throwPost = true
        r.start()
        r.send(start(9, image(1)))
        repeat(5) { r.send(start(9, image(1))); r.tick() }
        assertThat(r.decodes.get()).isEqualTo(1)
        r.throwPost = false
        r.send(start(9, image(2)))
        r.runReady()
        assertThat(r.deliveries.filter { it.image != null }).hasSize(1)
    }

    @Test
    fun throwingFactoryReportsFailureAndKeepsUnconfirmedOwnershipQuarantined() = Rig().use { r ->
        r.factoryFailure = true
        r.open()
        r.awaitStatus("failed")
        r.open()
        assertThat(r.factories.get()).isEqualTo(1)
        assertThat(r.statuses.any { it.contains("quarantin") }).isTrue()
    }

    @Test
    fun initiallyAbsentListenerReceivesReadyShapeExactlyOnce() = Rig().use { r ->
        r.channel.onBitmap = null
        r.start()
        r.send(start(9, image(1)))
        r.tick()
        assertThat(r.decodes.get()).isEqualTo(0)
        r.channel.onBitmap = { shape -> r.deliveries.add(Delivery(shape)) }
        r.tick()
        r.runReady()
        repeat(3) { r.send(start(9, image(1))); r.tick(); r.runReady() }
        assertThat(r.decodes.get()).isEqualTo(1)
        assertThat(r.deliveries.filter { it.image != null }).hasSize(1)
    }

    @Test
    fun differentValidActiveStartReplacesOnlyItsAssembly(): Unit = Rig().use { r ->
        val bytes = image(1)
        r.start()
        r.send(start(9, bytes.copyOfRange(0, 4)))
        r.send(start(9, bytes.copyOfRange(0, 4), hotspotX = 17))
        r.send(continuation(9, 4, bytes.copyOfRange(4, 9)))
        r.runReady()
        assertThat(r.deliveries.filter { it.image != null }).hasSize(1)
        assertThat(r.deliveries.last().hotspotX).isEqualTo(17)
        assertThat(r.allocations).containsExactly(9, 9)
    }

    @Test
    fun malformedPacketInvalidatesActiveAssemblyUntilNewStart() = Rig().use { r ->
        val bytes = image(1)
        r.start()
        r.send(start(9, bytes.copyOfRange(0, 4)), continuation(9, 8, byteArrayOf(1, 2)), continuation(9, 4, bytes.copyOfRange(4, 9)))
        assertThat(r.decodes.get()).isEqualTo(0)
        r.send(start(9, bytes))
        r.runReady()
        assertThat(r.deliveries.filter { it.image != null }).hasSize(1)
    }

    @Test
    fun positionRevisionIsIndependentOfBitmapAndStatusListeners(): Unit = Rig().use { r ->
        r.start()
        r.send(packet(1, 4).apply { putShort(1); putShort(2) }.array())
        val newer = CopyOnWriteArrayList<Pair<Int, Int>>()
        r.channel.onPosition = { _, x, y -> newer.add(x to y) }
        r.runReady()
        assertThat(newer).isEmpty()
        r.send(packet(1, 4).apply { putShort(3); putShort(4) }.array())
        r.channel.onStatus = null
        r.channel.onBitmap = null
        r.runReady()
        assertThat(newer).containsExactly(3 to 4)
    }

    @Test
    fun replacedBitmapConsumerRecoversSameShapeInFreshPost(): Unit = assertQueuedConsumerRecovery(false)

    @Test
    fun detachedAndReattachedBitmapConsumerRecoversSameShapeInFreshPost(): Unit = assertQueuedConsumerRecovery(true)

    @Test
    fun consumerChangeDuringProbeRecoversSameShape(): Unit = assertInFlightConsumerRecovery(true)

    @Test
    fun consumerChangeDuringDecodeRecoversSameShape(): Unit = assertInFlightConsumerRecovery(false)

    @Test
    fun newConsumerMayRetryFailedCurrentIdentityWithoutWireRetryStorm(): Unit {
        for (failure in listOf("probe-null", "probe-throw", "decode-null", "decode-throw", "post-false")) {
            Rig().use { r ->
                r.channel.onPosition = null
                r.channel.onStatus = null
                r.failure = failure
                r.acceptPost = failure != "post-false"
                r.start()
                r.send(start(9, image(1)))
                val probes = r.probes.get()
                val decodes = r.decodes.get()
                repeat(3) { r.send(start(9, image(1))); r.tick(); r.runReady() }
                assertThat(r.probes.get()).isEqualTo(probes)
                assertThat(r.decodes.get()).isEqualTo(decodes)
                val replacement = CopyOnWriteArrayList<Delivery>()
                r.failure = ""
                r.acceptPost = true
                r.channel.onBitmap = { shape -> replacement.add(Delivery(shape)) }
                assertFreshCurrentImage(r, replacement)
            }
        }
    }

    /** Runs the old queued closure alone before asking for current-consumer work. */
    private fun assertQueuedConsumerRecovery(detachFirst: Boolean) {
        Rig().use { r ->
            r.channel.onPosition = null
            r.channel.onStatus = null
            r.start()
            r.send(start(9, image(1)))
            assertThat(r.posts).hasSize(1)
            val old = r.posts.poll(2, TimeUnit.SECONDS)
            assertThat(old).isNotNull()
            if (old == null) return
            val replacement = CopyOnWriteArrayList<Delivery>()
            if (detachFirst) r.channel.onBitmap = null
            r.channel.onBitmap = { shape -> replacement.add(Delivery(shape)) }
            old.task.run()
            assertThat(replacement).isEmpty()
            assertThat(r.deliveries).isEmpty()
            assertFreshCurrentImage(r, replacement, old)
        }
    }

    /** Changes the real consumer while a typed platform image operation is blocked. */
    private fun assertInFlightConsumerRecovery(blockProbe: Boolean) {
        Rig().use { r ->
            r.channel.onPosition = null
            r.channel.onStatus = null
            val release = CountDownLatch(1)
            if (blockProbe) r.probeGate = release else r.decodeGate = release
            val replacement = CopyOnWriteArrayList<Delivery>()
            r.start()
            try {
                r.endpoint.offer(start(9, image(1)))
                val entered = if (blockProbe) r.probeEntered else r.decodeEntered
                assertTrue("real image operation entered", entered.await(2, TimeUnit.SECONDS))
                assertThat(r.posts).isEmpty()
                r.channel.onBitmap = null
                r.channel.onBitmap = { shape -> replacement.add(Delivery(shape)) }
            } finally {
                release.countDown()
            }
            r.endpoint.sync()
            assertThat(replacement).isEmpty()
            assertThat(r.deliveries).isEmpty()
            assertFreshCurrentImage(r, replacement)
        }
    }

    /** Tests payload/ownership, not whether an implementation reuses pixels or decodes again. */
    private fun assertFreshCurrentImage(r: Rig, replacement: List<Delivery>, old: Posted? = null) {
        r.send(start(9, image(1)))
        r.tick()
        assertThat(replacement).isEmpty()
        assertThat(r.posts).hasSize(1)
        val fresh = r.posts.poll(2, TimeUnit.SECONDS)
        assertThat(fresh).isNotNull()
        if (fresh == null) return
        assertThat(fresh.delayMs).isEqualTo(0L)
        if (old != null) assertThat(fresh.task).isNotSameInstanceAs(old.task)
        fresh.task.run()
        assertThat(replacement).hasSize(1)
        assertThat(replacement.single().image?.name).endsWith(":1")
        assertThat(replacement.single().hotspotX).isEqualTo(18)
        assertThat(replacement.single().hotspotY).isEqualTo(15)
        val probes = r.probes.get()
        val decodes = r.decodes.get()
        repeat(5) { r.send(start(9, image(1))); r.tick(); r.runReady() }
        assertThat(replacement).hasSize(1)
        assertThat(r.probes.get()).isEqualTo(probes)
        assertThat(r.decodes.get()).isEqualTo(decodes)
    }

    @Test
    fun confirmedLocalInitializationCleanupAllowsLaterExplicitOpen(): Unit = Rig().use { r ->
        val initializerFailure = IllegalStateException("controlled local initializer failure")
        val oldEndpoint = r.endpoint
        r.initializeEndpoint = { throw initializerFailure }
        r.open()
        val failure = observedInitializationFailure(r, initializerFailure)
        assertThat(failure.cleanupConfirmed).isTrue()
        assertThat(oldEndpoint.closeCalls.get()).isEqualTo(1)
        r.awaitRetired()
        assertThat(r.factories.get()).isEqualTo(1)
        r.initializeEndpoint = { }
        r.endpoint = r.newEndpoint()
        r.start()
        r.send(start(9, image(2), x = 77))
        r.runReady()
        assertThat(r.factories.get()).isEqualTo(2)
        assertThat(oldEndpoint.closeCalls.get()).isEqualTo(1)
        assertThat(r.deliveries.filter { it.image != null }).hasSize(1)
        assertThat(r.deliveries.filter { it.image != null }.single().image?.name).endsWith(":2")
        assertThat(r.positions).containsExactly(77 to 10)
        val beforeImages = r.deliveries.toList()
        val beforePositions = r.positions.toList()
        val beforeStatuses = r.statuses.toList()
        r.runWatchdog()
        r.runReady()
        assertThat(r.deliveries).containsExactlyElementsIn(beforeImages).inOrder()
        assertThat(r.positions).containsExactlyElementsIn(beforePositions).inOrder()
        assertThat(r.statuses).containsExactlyElementsIn(beforeStatuses).inOrder()
    }

    @Test
    fun failedLocalInitializationCleanupRetainsCausesAndQuarantine(): Unit = Rig().use { r ->
        val initializerFailure = IllegalStateException("controlled local initializer failure")
        r.endpoint.failClose = true
        r.initializeEndpoint = { throw initializerFailure }
        r.open()
        val failure = observedInitializationFailure(r, initializerFailure)
        assertThat(failure.cleanupConfirmed).isFalse()
        assertThat(initializerFailure.suppressed).hasLength(1)
        assertThat(initializerFailure.suppressed.single()).isInstanceOf(SocketException::class.java)
        assertThat(initializerFailure.suppressed.single().message).isEqualTo("controlled close ownership failure")
        r.awaitStatus("failed")
        r.open()
        r.channel.close()
        r.runWatchdog()
        r.runReady()
        assertThat(r.factories.get()).isEqualTo(1)
        assertThat(r.endpoint.closeCalls.get()).isEqualTo(1)
        assertThat(r.statuses.any { it.contains("quarantin") }).isTrue()
        assertThat(r.statuses.none { it.contains("retired") }).isTrue()
    }

    @Test
    fun blockedLocalCleanupOnlyAllowsNewExplicitOpenAfterLateRetirement(): Unit = Rig().use { r ->
        val initializerFailure = IllegalStateException("controlled local initializer failure")
        val release = CountDownLatch(1)
        val oldEndpoint = r.endpoint
        oldEndpoint.closeGate = release
        r.initializeEndpoint = { throw initializerFailure }
        r.open()
        try {
            assertTrue("local cleanup entered", oldEndpoint.closeEntered.await(2, TimeUnit.SECONDS))
            assertThat(r.initializationFailures).isEmpty()
            r.channel.close()
            repeat(3) { r.open(); r.channel.close() }
            r.runWatchdog()
            r.runReady()
            assertThat(r.factories.get()).isEqualTo(1)
            assertThat(oldEndpoint.closeCalls.get()).isEqualTo(1)
            assertThat(r.statuses.any { it.contains("quarantin") }).isTrue()
            assertThat(r.statuses.none { it.contains("retired") }).isTrue()
        } finally {
            release.countDown()
        }
        val failure = observedInitializationFailure(r, initializerFailure)
        assertThat(failure.cleanupConfirmed).isTrue()
        r.awaitRetired()
        assertThat(r.factories.get()).isEqualTo(1)
        assertThat(oldEndpoint.closeCalls.get()).isEqualTo(1)
        r.initializeEndpoint = { }
        r.endpoint = r.newEndpoint()
        r.start()
        r.send(start(9, image(2), x = 78))
        r.runReady()
        assertThat(r.factories.get()).isEqualTo(2)
        assertThat(r.positions).containsExactly(78 to 10)
        assertThat(r.deliveries.filter { it.image != null }).hasSize(1)
        assertThat(oldEndpoint.closeCalls.get()).isEqualTo(1)
    }

    /** Observes the outcome thrown by the same helper used by the actual socket adapter. */
    private fun observedInitializationFailure(r: Rig, cause: Exception): CursorInitializationFailure {
        val failure = r.initializationFailures.poll(2, TimeUnit.SECONDS)
        assertThat(failure).isInstanceOf(CursorInitializationFailure::class.java)
        val typed = failure as CursorInitializationFailure
        assertThat(typed.cause).isSameInstanceAs(cause)
        return typed
    }

    /** Controlled signature-only bytes for typed ports, not native PNG validation. */
    private fun image(tail: Int): ByteArray = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A, tail.toByte())

    /** Builds a protocol-positive Start unless a test explicitly overrides a field. */
    private fun start(total: Int, chunk: ByteArray, id: Int = 0x1234, type: Int = 3, hotspotX: Int = 18, x: Int = 12, hotspotY: Int = 15): ByteArray =
        packet(2, 15 + chunk.size).apply {
            putInt(total); putShort(id.toShort()); putShort(x.toShort()); putShort(10)
            put(type.toByte()); putShort(hotspotX.toShort()); putShort(hotspotY.toShort()); put(chunk)
        }.array()

    /** Builds a protocol-positive Continue unless explicitly malformed. */
    private fun continuation(total: Int, offset: Int, chunk: ByteArray, id: Int = 0x1234): ByteArray =
        packet(3, 10 + chunk.size).apply {
            putInt(total); putShort(id.toShort()); putInt(offset); put(chunk)
        }.array()

    /** Actual owner plus deterministic platform ports; no parallel assembly model. */
    private class Rig : AutoCloseable {
        val clock = AtomicLong(0)
        val posts = LinkedBlockingQueue<Posted>()
        val wake = LinkedBlockingQueue<Unit>()
        val deliveries = CopyOnWriteArrayList<Delivery>()
        val positions = CopyOnWriteArrayList<Pair<Int, Int>>()
        val statuses = CopyOnWriteArrayList<String>()
        val allocations = CopyOnWriteArrayList<Int>()
        val coverageAllocations = CopyOnWriteArrayList<Int>()
        val lengths = CopyOnWriteArrayList<Int>()
        val trace = CopyOnWriteArrayList<String>()
        val probes = AtomicInteger()
        val decodes = AtomicInteger()
        val factories = AtomicInteger()
        val factoryEntered = CountDownLatch(1)
        val decodeEntered = CountDownLatch(1)
        val probeEntered = CountDownLatch(1)
        var bounds: CursorBounds? = CursorBounds(32, 32, true)
        var metadata = Triple(32, 32, 4_096)
        var failure = ""
        @Volatile var acceptPost = true
        @Volatile var throwPost = false
        @Volatile var decodeGate: CountDownLatch? = null
        @Volatile var probeGate: CountDownLatch? = null
        @Volatile var factoryGate: CountDownLatch? = null
        @Volatile var factoryFailure = false
        @Volatile var initializeEndpoint: (() -> Unit)? = null
        val initializationFailures = LinkedBlockingQueue<Exception>()
        private val endpoints = CopyOnWriteArrayList<ScriptedDatagrams>()
        var endpoint = newEndpoint()
        val channel = CursorChannel(
            images = object : CursorImages<ImageToken> {
                override fun probe(bytes: ByteArray): CursorBounds? {
                    probes.incrementAndGet(); trace.add("probe")
                    probeEntered.countDown()
                    probeGate?.let { assertTrue("release probe in finally", it.await(5, TimeUnit.SECONDS)) }
                    if (failure == "probe-throw") throw IllegalArgumentException("controlled probe failure")
                    return if (failure == "probe-null") null else bounds
                }
                override fun decode(bytes: ByteArray, length: Int, imageType: Int): DecodedCursor<ImageToken>? {
                    val count = decodes.incrementAndGet(); lengths.add(length); trace.add("decode")
                    decodeEntered.countDown()
                    decodeGate?.let { assertTrue("release decode in finally", it.await(5, TimeUnit.SECONDS)) }
                    if (failure == "decode-throw") throw IllegalArgumentException("controlled decode failure")
                    return if (failure == "decode-null") null else DecodedCursor(ImageToken("$count:${bytes.last().toInt() and 255}"), metadata.first, metadata.second, metadata.third)
                }
            },
            post = { task, delay ->
                if (throwPost) throw IllegalStateException("controlled post failure")
                if (acceptPost) { posts.add(Posted(task, delay)); wake.offer(Unit); true } else false
            },
            nowMs = { clock.get() },
            allocateBytes = { size -> allocations.add(size); require(size in 1..65_536); ByteArray(size) },
            allocateCoverage = { size -> coverageAllocations.add(size); require(size in 1..65_536); BooleanArray(size) },
        ).apply {
            onBitmap = { shape -> deliveries.add(Delivery(shape)) }
            onPosition = { _, x, y -> positions.add(x to y) }
            onStatus = { statuses.add(it) }
        }

        fun newEndpoint(): ScriptedDatagrams = ScriptedDatagrams().also { endpoints.add(it) }
        fun open(onStatus: ((String) -> Unit)? = null): Closeable? {
            val selected = endpoint
            return channel.open(onStatus) {
                factories.incrementAndGet(); factoryEntered.countDown()
                factoryGate?.let { assertTrue("release factory in finally", it.await(5, TimeUnit.SECONDS)) }
                if (factoryFailure) throw IllegalStateException("controlled factory ownership failure")
                val initialize = initializeEndpoint
                if (initialize == null) selected else {
                    try {
                        CursorInitializationFailure.initialize(selected, initializeEndpoint = initialize)
                    } catch (err: Exception) {
                        initializationFailures.offer(err)
                        throw err
                    }
                }
            }
        }
        fun start() { open(); endpoint.sync() }
        fun send(vararg packets: ByteArray) { packets.forEach { endpoint.offer(it) }; endpoint.sync() }
        fun tick() { endpoint.events.offer(ReceiveEvent.Timeout); endpoint.sync() }
        fun runReady() {
            var iterations = 0
            while (posts.any { it.delayMs == 0L }) {
                assertTrue("bounded test drain", iterations++ < 1_000)
                val next = posts.first { it.delayMs == 0L }
                if (posts.remove(next)) next.task.run()
            }
        }
        fun runWatchdog() {
            val next = posts.firstOrNull { it.delayMs == 250L }
            assertThat(next).isNotNull()
            if (next != null && posts.remove(next)) next.task.run()
        }
        fun awaitRetired() = awaitStatus("retired")
        fun awaitStatus(fragment: String) {
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3)
            while (statuses.none { it.contains(fragment) } && System.nanoTime() - deadline < 0) {
                runReady()
                if (statuses.none { it.contains(fragment) }) wake.poll(100, TimeUnit.MILLISECONDS)
            }
            assertThat(statuses.any { it.contains(fragment) }).isTrue()
        }
        override fun close() {
            probeGate?.countDown(); decodeGate?.countDown(); factoryGate?.countDown()
            endpoints.forEach { it.release() }
            channel.close()
        }
    }

    private sealed interface ReceiveEvent {
        data class Data(val bytes: ByteArray) : ReceiveEvent
        data class Barrier(val latch: CountDownLatch) : ReceiveEvent
        data object Timeout : ReceiveEvent
        data object Closed : ReceiveEvent
    }

    /** Scripted endpoint with independently stubborn receive/close, never a native socket. */
    private class ScriptedDatagrams : CursorDatagrams {
        val events = LinkedBlockingQueue<ReceiveEvent>()
        val entered = CountDownLatch(1)
        val closeEntered = CountDownLatch(1)
        val closeCalls = AtomicInteger()
        @Volatile var receiveGate: CountDownLatch? = null
        @Volatile var closeGate: CountDownLatch? = null
        @Volatile var failClose = false
        @Volatile override var isClosed = false
            private set
        fun offer(bytes: ByteArray) { events.offer(ReceiveEvent.Data(bytes)) }
        fun sync() {
            val latch = CountDownLatch(1)
            events.offer(ReceiveEvent.Barrier(latch))
            assertTrue("actual reader must reach barrier", latch.await(2, TimeUnit.SECONDS))
        }
        override fun receive(packet: DatagramPacket) {
            entered.countDown()
            receiveGate?.let { assertTrue("release receive in finally", it.await(5, TimeUnit.SECONDS)) }
            while (true) {
                when (val event = events.take()) {
                    is ReceiveEvent.Data -> {
                        check(event.bytes.size <= packet.length)
                        System.arraycopy(event.bytes, 0, packet.data, packet.offset, event.bytes.size)
                        packet.length = event.bytes.size
                        return
                    }
                    is ReceiveEvent.Barrier -> event.latch.countDown()
                    ReceiveEvent.Timeout -> throw java.net.SocketTimeoutException("controlled reader tick")
                    ReceiveEvent.Closed -> throw SocketException("controlled endpoint closed")
                }
            }
        }
        override fun close() {
            closeCalls.incrementAndGet(); closeEntered.countDown()
            closeGate?.let { assertTrue("release close in finally", it.await(5, TimeUnit.SECONDS)) }
            if (failClose) throw SocketException("controlled close ownership failure")
            isClosed = true
            events.offer(ReceiveEvent.Closed)
        }
        fun release() { receiveGate?.countDown(); closeGate?.countDown(); events.offer(ReceiveEvent.Closed) }
    }

    /** In-memory datagrams; no native socket, address resolution or Android discovery. */
    private class FakeDatagrams : CursorDatagrams {
        private val incoming = LinkedBlockingQueue<ByteArray>()
        val receiveCapacities = LinkedBlockingQueue<Int>()
        val blocked = CountDownLatch(1)
        val released = CountDownLatch(1)

        @Volatile
        override var isClosed: Boolean = false
            private set

        /** Supplies a datagram to the actual production receive loop. */
        fun enqueue(bytes: ByteArray) {
            incoming.add(bytes)
        }

        override fun receive(packet: DatagramPacket) {
            receiveCapacities.add(packet.length)
            if (incoming.isEmpty()) {
                blocked.countDown()
            }
            val bytes = incoming.take()
            if (isClosed) {
                released.countDown()
                throw SocketException("fake endpoint closed")
            }
            check(bytes.size <= packet.length)
            System.arraycopy(bytes, 0, packet.data, packet.offset, bytes.size)
            packet.length = bytes.size
        }

        override fun close() {
            isClosed = true
            incoming.offer(ByteArray(0))
        }
    }
}
