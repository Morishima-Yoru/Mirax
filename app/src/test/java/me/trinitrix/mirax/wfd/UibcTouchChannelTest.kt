package me.trinitrix.mirax.wfd

import com.google.common.truth.Truth.assertThat
import me.trinitrix.mirax.session.PictureContactState
import me.trinitrix.mirax.session.VideoMode
import me.trinitrix.mirax.wfd.rtsp.RtspSinkSession
import me.trinitrix.mirax.wfd.rtsp.WfdCapabilityTable
import me.trinitrix.mirax.wfd.rtsp.WfdVideoFormatCodec
import org.junit.After
import org.junit.Before
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.IOException
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketAddress
import java.net.SocketTimeoutException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

class UibcTouchChannelTest {
    private var previousRunner: ((Runnable) -> Unit)? = null
    private var previousBindSocket: ((Socket) -> P2pBindingResult)? = null

    /** Keeps fixture connections independent of host NIC and Android service discovery. */
    @Before
    fun isolateLoopbackBinding() {
        previousBindSocket = UibcTouchChannel.bindSocket
        UibcTouchChannel.bindSocket = { P2pBindingResult.FallbackUnknown(emptyList()) }
    }

    /** Keeps each formed group in one task without merging later touch or pen samples. */
    @Test
    fun formedContactGroupsUseOneTaskEachAndPreserveOrderedSamples() {
        val writes = LinkedBlockingQueue<Runnable>()
        previousRunner = UibcTouchChannel.writeRunner
        UibcTouchChannel.writeRunner = { writes.add(it) }
        loopbackServer().use { listening ->
            listening.soTimeout = 3_000
            UibcTouchChannel.open("127.0.0.1", listening.localPort, UibcPackets.HID_SINGLE_TOUCH)
            listening.accept().use { socket ->
                socket.soTimeout = 2_000
                UibcTouchChannel.setPictureSize(1920, 1080)
                val descriptorWrite = writes.poll(2, TimeUnit.SECONDS)
                assertThat(descriptorWrite).isNotNull()
                assertThat(UibcTouchChannel.canForwardInput()).isTrue()
                descriptorWrite.run()
                while (writes.isNotEmpty()) { writes.remove().run() }
                val input = DataInputStream(socket.getInputStream())
                readPacket(input)
                assertTypeTwoContactGroup(input, emptyList())
                assertTypeTwoPenReport(input, UibcPenContact(0, 0, false, false))

                val ownership = PictureContactState(UibcPackets.MAX_CONTACTS)
                repeat(UibcPackets.MAX_CONTACTS + 1) { ownership.touchDown(it, insidePicture = true) }
                assertThat(ownership.touchSlot(UibcPackets.MAX_CONTACTS)).isNull()
                val contacts = List(UibcPackets.MAX_CONTACTS) { slot ->
                    UibcContact(slot, 100 + slot, 200 + slot, tip = true)
                }.reversed()
                UibcTouchChannel.submit(contacts)
                assertThat(writes.size).isEqualTo(1)
                val move = contacts.map { it.copy(x = it.x + 1) }
                val nextMove = contacts.map { it.copy(y = it.y + 2) }
                val pen = UibcPenContact(30, 40, true, true, pressure = 500)
                val hover = pen.copy(tip = false, pressure = 0)
                UibcTouchChannel.submit(move)
                UibcTouchChannel.submitPen(pen)
                UibcTouchChannel.submit(nextMove)
                UibcTouchChannel.submitPen(pen)
                UibcTouchChannel.submitPen(hover)
                UibcTouchChannel.submitPen(hover)
                val up = nextMove.map { it.copy(tip = false) }
                UibcTouchChannel.submit(up)
                UibcTouchChannel.submitPen(hover.copy(inRange = false))
                UibcTouchChannel.submit(emptyList())
                assertThat(writes.size).isEqualTo(10)
                socket.soTimeout = 200
                assertNoDataWithinTimeout(socket)
                socket.soTimeout = 2_000
                while (writes.isNotEmpty()) { writes.remove().run() }
                assertTypeTwoContactGroup(input, contacts)
                assertTypeTwoContactGroup(input, move)
                assertTypeTwoPenReport(input, pen)
                assertTypeTwoContactGroup(input, nextMove)
                assertTypeTwoPenReport(input, pen)
                assertTypeTwoPenReport(input, hover)
                assertTypeTwoPenReport(input, hover)
                assertTypeTwoContactGroup(input, up)
                assertTypeTwoPenReport(input, hover.copy(inRange = false))
                assertTypeTwoContactGroup(input, emptyList())
                assertNoDataWithinTimeout(socket)
            }
        }
    }

    /** Descriptor clears and disable releases remain separate touch and pen barriers. */
    @Test
    fun descriptorClearAndDisableKeepSeparateGroupAndPenTasks() {
        val writes = LinkedBlockingQueue<Runnable>()
        previousRunner = UibcTouchChannel.writeRunner
        UibcTouchChannel.writeRunner = { writes.add(it) }
        loopbackServer().use { listening ->
            listening.soTimeout = 3_000
            UibcTouchChannel.open("127.0.0.1", listening.localPort, UibcPackets.HID_SINGLE_TOUCH)
            listening.accept().use { socket ->
                socket.soTimeout = 2_000
                UibcTouchChannel.setPictureSize(1920, 1080)
                val descriptorWrite = writes.poll(2, TimeUnit.SECONDS)
                assertThat(descriptorWrite).isNotNull()
                assertThat(UibcTouchChannel.canForwardInput()).isTrue()
                assertThat(writes.size + 1).isEqualTo(3)
                descriptorWrite.run()
                while (writes.isNotEmpty()) { writes.remove().run() }
                val input = DataInputStream(socket.getInputStream())
                val descriptor = UibcPackets.hidcPacket(
                    UibcPackets.HID_SINGLE_TOUCH, UibcPackets.USAGE_REPORT_DESCRIPTOR,
                    UibcPackets.digitizerDescriptor(1920, 1080, UibcPackets.HID_SINGLE_TOUCH),
                )
                assertThat(readPacket(input)).isEqualTo(descriptor)
                assertTypeTwoContactGroup(input, emptyList())
                assertTypeTwoPenReport(input, UibcPenContact(0, 0, false, false))
                val contacts = listOf(UibcContact(0, 100, 200, true))
                val pen = UibcPenContact(30, 40, true, true, pressure = 500)
                UibcTouchChannel.submit(contacts)
                UibcTouchChannel.submitPen(pen)
                val generation = UibcTouchChannel.inputGeneration()
                UibcTouchChannel.setEnabled(false)
                UibcTouchChannel.setEnabled(true)
                assertThat(UibcTouchChannel.inputGeneration()).isGreaterThan(generation)
                assertThat(writes.size).isEqualTo(7)
                while (writes.isNotEmpty()) { writes.remove().run() }
                // The two old-epoch input tasks are discarded, not replayed before the releases.
                assertTypeTwoContactGroup(input, contacts.map { it.copy(tip = false) })
                assertTypeTwoPenReport(input, pen.copy(tip = false, inRange = false, pressure = 0))
                assertThat(readPacket(input)).isEqualTo(descriptor)
                assertTypeTwoContactGroup(input, emptyList())
                assertTypeTwoPenReport(input, UibcPenContact(0, 0, false, false))
                assertNoDataWithinTimeout(socket)
            }
        }
    }

    /** Neither queued writes nor delayed submissions may cross a socket replacement. */
    @Test
    fun rapidCloseReopenRejectsStaleDigitizerWork() {
        val writes = LinkedBlockingQueue<Runnable>()
        previousRunner = UibcTouchChannel.writeRunner
        UibcTouchChannel.writeRunner = { writes.add(it) }
        loopbackServer().use { listening ->
            listening.soTimeout = 3_000
            UibcTouchChannel.open("127.0.0.1", listening.localPort, UibcPackets.HID_SINGLE_TOUCH)
            listening.accept().use { oldSocket ->
                oldSocket.soTimeout = 2_000
                UibcTouchChannel.setPictureSize(1920, 1080)
                val descriptorWrite = writes.poll(2, TimeUnit.SECONDS)
                assertThat(descriptorWrite).isNotNull()
                assertThat(UibcTouchChannel.canForwardInput()).isTrue()
                descriptorWrite.run()
                while (writes.isNotEmpty()) { writes.remove().run() }
                val oldInput = DataInputStream(oldSocket.getInputStream())
                repeat(UibcPackets.MAX_CONTACTS + 2) { readPacket(oldInput) }
                UibcTouchChannel.submit(listOf(UibcContact(0, 10, 20, true)))
                assertThat(writes.size).isEqualTo(1)
                val generation = UibcTouchChannel.inputGeneration()
                UibcTouchChannel.close()
                val staleWrites = mutableListOf<Runnable>()
                while (writes.isNotEmpty()) { staleWrites.add(writes.remove()) }
                UibcTouchChannel.open("127.0.0.1", listening.localPort, UibcPackets.HID_SINGLE_TOUCH)
                listening.accept().use { newSocket ->
                    newSocket.soTimeout = 2_000
                    UibcTouchChannel.setPictureSize(1920, 1080)
                    val newDescriptorWrite = writes.poll(2, TimeUnit.SECONDS)
                    assertThat(newDescriptorWrite).isNotNull()
                    assertThat(UibcTouchChannel.canForwardInput()).isTrue()
                    staleWrites.forEach { it.run() }
                    newDescriptorWrite.run()
                    val replacementGeneration = UibcTouchChannel.inputGeneration()
                    assertThat(replacementGeneration).isGreaterThan(generation)
                    val fresh = listOf(UibcContact(1, 30, 40, true))
                    val pen = UibcPenContact(30, 40, tip = false, inRange = true)
                    assertThat(UibcTouchChannel.submit(fresh, generation)).isFalse()
                    assertThat(UibcTouchChannel.submitPen(pen, generation)).isFalse()
                    assertThat(UibcTouchChannel.submit(fresh, replacementGeneration)).isTrue()
                    assertThat(UibcTouchChannel.submitPen(pen, replacementGeneration)).isTrue()
                    UibcTouchChannel.releaseCovered(setOf(1), releasePen = true, generation = generation)
                    UibcTouchChannel.liftAll(generation)
                    while (writes.isNotEmpty()) { writes.remove().run() }
                    val input = DataInputStream(newSocket.getInputStream())
                    assertThat(readPacket(input)).isEqualTo(
                        UibcPackets.hidcPacket(
                            UibcPackets.HID_SINGLE_TOUCH, UibcPackets.USAGE_REPORT_DESCRIPTOR,
                            UibcPackets.digitizerDescriptor(1920, 1080, UibcPackets.HID_SINGLE_TOUCH),
                        ),
                    )
                    assertTypeTwoContactGroup(input, emptyList())
                    assertTypeTwoPenReport(input, UibcPenContact(0, 0, false, false))
                    assertTypeTwoContactGroup(input, fresh)
                    assertTypeTwoPenReport(input, pen)
                    newSocket.soTimeout = 200
                    assertNoDataWithinTimeout(newSocket)
                    assertThat(oldInput.read()).isEqualTo(-1)
                }
            }
        }
    }

    /** A peer reset fails the channel and invalidates queued groups through the public runner. */
    @Test
    fun groupedWriteFailureEndsInputAndInvalidatesQueuedSamples() {
        val writes = LinkedBlockingQueue<Runnable>()
        previousRunner = UibcTouchChannel.writeRunner
        UibcTouchChannel.writeRunner = { writes.add(it) }
        loopbackServer().use { listening ->
            listening.soTimeout = 3_000
            UibcTouchChannel.open("127.0.0.1", listening.localPort, UibcPackets.HID_SINGLE_TOUCH)
            listening.accept().use { socket ->
                socket.soTimeout = 2_000
                UibcTouchChannel.setPictureSize(1920, 1080)
                val descriptorWrite = writes.poll(2, TimeUnit.SECONDS)
                assertThat(descriptorWrite).isNotNull()
                assertThat(UibcTouchChannel.canForwardInput()).isTrue()
                descriptorWrite.run()
                while (writes.isNotEmpty()) { writes.remove().run() }
                val input = DataInputStream(socket.getInputStream())
                repeat(UibcPackets.MAX_CONTACTS + 2) { readPacket(input) }
                val generation = UibcTouchChannel.inputGeneration()
                val ownership = PictureContactState(UibcPackets.MAX_CONTACTS, generation)
                ownership.touchDown(0, insidePicture = true)
                val contacts = List(UibcPackets.MAX_CONTACTS) { UibcContact(it, 10, 20, true) }
                UibcTouchChannel.submit(contacts)
                assertThat(writes.size).isEqualTo(1)
                UibcTouchChannel.submit(contacts.map { it.copy(x = 30) })
                UibcTouchChannel.submitPen(UibcPenContact(30, 40, true, true, pressure = 500))
                socket.setSoLinger(true, 0)
                socket.close()
                while (writes.isNotEmpty()) { writes.remove().run() }
                repeat(64) { index ->
                    if (UibcTouchChannel.canForwardInput()) {
                        UibcTouchChannel.submit(contacts.map { it.copy(x = 40 + index) })
                        while (writes.isNotEmpty()) { writes.remove().run() }
                    }
                }
                assertThat(UibcTouchChannel.canForwardInput()).isFalse()
                assertThat(UibcTouchChannel.inputGeneration()).isGreaterThan(generation)
                assertThat(ownership.observeInputGeneration(UibcTouchChannel.inputGeneration())).isTrue()
                assertThat(ownership.touchMove(0, true, 10f, 20f)).isNull()
                UibcTouchChannel.submit(contacts)
                assertThat(writes).isEmpty()
            }
        }
    }

    /** Partial grouped-write prefix before IOException closes channel, ends input, and drops queued writes. */
    @Test
    fun partialPrefixFailureOnGroupedWriteEndsInputAndDropsQueuedSamples() {
        val writes = LinkedBlockingQueue<Runnable>()
        val previousSocketFactory = UibcTouchChannel.socketFactory
        val previousOpenRunner = UibcTouchChannel.openRunner
        val previousWriteRunner = UibcTouchChannel.writeRunner
        val previousBind = UibcTouchChannel.bindSocket

        val setupOutput = ByteArrayOutputStream()
        val partialOutput = ByteArrayOutputStream()
        val attemptedAfterSetup = mutableListOf<ByteArray>()
        var failWithPartialPrefix = false

        val fakeOutput = object : OutputStream() {
            override fun write(b: Int) {
                if (failWithPartialPrefix) {
                    throw IOException("unexpected single-byte write")
                }
                setupOutput.write(b)
            }

            override fun write(b: ByteArray, off: Int, len: Int) {
                if (!failWithPartialPrefix) {
                    setupOutput.write(b, off, len)
                    return
                }
                attemptedAfterSetup.add(b.copyOfRange(off, off + len))
                val prefixLen = (len / 2).coerceIn(1, len - 1)
                partialOutput.write(b, off, prefixLen)
                throw IOException("simulated peer reset after partial prefix")
            }
        }

        var socketBound = false
        var socketConnected = false
        var socketClosed = false
        var closeCalls = 0
        val fakeSocket = object : Socket() {
            override fun bind(bindpoint: SocketAddress?) {
                socketBound = true
            }

            override fun connect(endpoint: SocketAddress?, timeout: Int) {
                socketConnected = true
            }

            override fun setTcpNoDelay(on: Boolean) = Unit
            override fun isBound(): Boolean = socketBound
            override fun isConnected(): Boolean = socketConnected
            override fun isClosed(): Boolean = socketClosed
            override fun getOutputStream(): OutputStream = fakeOutput
            override fun close() {
                socketClosed = true
                closeCalls++
            }
        }

        try {
            UibcTouchChannel.socketFactory = { fakeSocket }
            UibcTouchChannel.openRunner = { it.run() }
            UibcTouchChannel.writeRunner = { writes.add(it) }
            UibcTouchChannel.bindSocket = { P2pBindingResult.FallbackUnknown(emptyList()) }

            UibcTouchChannel.open("192.0.2.1", 50000, UibcPackets.HID_SINGLE_TOUCH)
            UibcTouchChannel.setPictureSize(1920, 1080)

            // Drain real descriptor + initial empty touch group + initial pen writes before arming failure.
            assertThat(writes.size).isEqualTo(3)
            while (writes.isNotEmpty()) {
                writes.remove().run()
            }
            assertThat(UibcTouchChannel.canForwardInput()).isTrue()

            val setupStream = DataInputStream(ByteArrayInputStream(setupOutput.toByteArray()))
            assertThat(readPacket(setupStream)).isEqualTo(
                UibcPackets.hidcPacket(
                    UibcPackets.HID_SINGLE_TOUCH,
                    UibcPackets.USAGE_REPORT_DESCRIPTOR,
                    UibcPackets.digitizerDescriptor(1920, 1080, UibcPackets.HID_SINGLE_TOUCH),
                ),
            )
            assertTypeTwoContactGroup(setupStream, emptyList())
            assertTypeTwoPenReport(setupStream, UibcPenContact(0, 0, tip = false, inRange = false))
            assertThat(setupStream.available()).isEqualTo(0)

            val generation = UibcTouchChannel.inputGeneration()
            val ownership = PictureContactState(UibcPackets.MAX_CONTACTS, generation)
            ownership.touchDown(0, insidePicture = true)
            assertThat(ownership.touchMove(0, true, 10f, 20f)).isEqualTo(0)

            val contacts = List(UibcPackets.MAX_CONTACTS) { UibcContact(it, 10 + it, 20 + it, tip = true) }
            val queuedTouch = contacts.map { it.copy(x = 30) }
            val queuedPen = UibcPenContact(30, 40, tip = true, inRange = true, pressure = 500)

            UibcTouchChannel.submit(contacts)
            assertThat(writes.size).isEqualTo(1)
            UibcTouchChannel.submit(queuedTouch)
            UibcTouchChannel.submitPen(queuedPen)
            assertThat(writes.size).isEqualTo(3)

            // Arm partial-prefix failure before draining queued grouped, touch, and pen tasks.
            failWithPartialPrefix = true
            while (writes.isNotEmpty()) {
                writes.remove().run()
            }

            // Exactly one grouped write was attempted; only a strictly nonempty proper prefix reached output.
            assertThat(attemptedAfterSetup).hasSize(1)
            val attemptedGroup = attemptedAfterSetup.single()
            val writtenPrefix = partialOutput.toByteArray()
            assertThat(writtenPrefix.size).isGreaterThan(0)
            assertThat(writtenPrefix.size).isLessThan(attemptedGroup.size)
            assertThat(writtenPrefix.toList())
                .isEqualTo(attemptedGroup.copyOfRange(0, writtenPrefix.size).toList())

            // Confirm the single attempted write carried the complete type-2 group of MAX_CONTACTS reports.
            val attemptedStream = DataInputStream(ByteArrayInputStream(attemptedGroup))
            assertTypeTwoContactGroup(attemptedStream, contacts)
            assertThat(attemptedStream.available()).isEqualTo(0)

            assertThat(UibcTouchChannel.canForwardInput()).isFalse()
            assertThat(UibcTouchChannel.inputGeneration()).isGreaterThan(generation)
            assertThat(socketClosed).isTrue()
            assertThat(closeCalls).isGreaterThan(0)
            assertThat(ownership.observeInputGeneration(UibcTouchChannel.inputGeneration())).isTrue()
            assertThat(ownership.hasContacts()).isFalse()
            assertThat(ownership.touchMove(0, true, 10f, 20f)).isNull()

            // Post-failure submissions must enqueue nothing.
            UibcTouchChannel.submit(contacts)
            UibcTouchChannel.submitPen(queuedPen)
            assertThat(writes).isEmpty()
        } finally {
            UibcTouchChannel.close()
            fakeSocket.close()
            UibcTouchChannel.socketFactory = previousSocketFactory
            UibcTouchChannel.openRunner = previousOpenRunner
            UibcTouchChannel.writeRunner = previousWriteRunner
            UibcTouchChannel.bindSocket = previousBind
        }
    }

    /** Verifies all-slot wire shape and disable releases; Windows delivery is tested separately. */
    @Test
    fun independentTouchCollectionsKeepEveryAllocatedSlotAndDisableReleases() {
        previousRunner = UibcTouchChannel.writeRunner
        UibcTouchChannel.writeRunner = { it.run() }
        loopbackServer().use { listening ->
            listening.soTimeout = 3_000
            UibcTouchChannel.open("127.0.0.1", listening.localPort, UibcPackets.HID_SINGLE_TOUCH)
            listening.accept().use { socket ->
                socket.soTimeout = 2_000
                val input = DataInputStream(socket.getInputStream())
                UibcTouchChannel.setPictureSize(1920, 1080)
                val descriptor = readPacket(input)
                assertThat(descriptor[5].toInt()).isEqualTo(UibcPackets.HID_SINGLE_TOUCH)
                assertThat(descriptor[6].toInt()).isEqualTo(UibcPackets.USAGE_REPORT_DESCRIPTOR)
                val descriptorSize = ((descriptor[7].toInt() and 0xFF) shl 8) or (descriptor[8].toInt() and 0xFF)
                assertThat(descriptorSize).isEqualTo(135 * UibcPackets.MAX_CONTACTS + 102)
                repeat(UibcPackets.MAX_CONTACTS) { slot ->
                    assertThat(descriptor[9 + slot * 135 + 7].toInt() and 0xFF).isEqualTo(slot + 1)
                }
                val penReportId = UibcPackets.MAX_CONTACTS + 1
                assertThat(descriptor[9 + UibcPackets.MAX_CONTACTS * 135 + 7].toInt() and 0xFF).isEqualTo(penReportId)
                repeat(UibcPackets.MAX_CONTACTS) { slot ->
                    val initial = readPacket(input)
                    assertThat(initial[9].toInt() and 0xFF).isEqualTo(slot + 1)
                    assertThat(initial[10].toInt()).isEqualTo(0)
                    assertThat(initial[18].toInt()).isEqualTo(0)
                }
                val initialPen = readPacket(input)
                assertThat(initialPen[9].toInt() and 0xFF).isEqualTo(penReportId)
                assertThat(initialPen[10].toInt()).isEqualTo(0)
                val contacts = List(UibcPackets.MAX_CONTACTS) { slot ->
                    UibcContact(slot, 100 + slot, 200 + slot, tip = true)
                }
                UibcTouchChannel.submit(contacts)
                repeat(UibcPackets.MAX_CONTACTS) { slot ->
                    val packet = readPacket(input)
                    val scanTime = (packet[16].toInt() and 0xFF) or ((packet[17].toInt() and 0xFF) shl 8)
                    val expected = UibcPackets.touchReport(listOf(contacts[slot].copy(id = 0)), 1, scanTime)
                    expected[0] = (slot + 1).toByte()
                    assertThat(packet).isEqualTo(UibcPackets.hidcPacket(2, UibcPackets.USAGE_INPUT_REPORT, expected))
                }
                val pen = UibcPenContact(500, 600, tip = true, inRange = true, pressure = 2000)
                UibcTouchChannel.submitPen(pen)
                val expectedPen = UibcPackets.penReport(pen).apply { this[0] = penReportId.toByte() }
                assertThat(readPacket(input)).isEqualTo(UibcPackets.hidcPacket(2, UibcPackets.USAGE_INPUT_REPORT, expectedPen))
                UibcTouchChannel.setEnabled(false)
                repeat(UibcPackets.MAX_CONTACTS) { slot ->
                    val released = readPacket(input)
                    assertThat(released[9].toInt() and 0xFF).isEqualTo(slot + 1)
                    // The terminal contact remains counted with Tip cleared, not an empty frame.
                    assertThat(released[10].toInt()).isEqualTo(0x06)
                    assertThat(released[18].toInt()).isEqualTo(1)
                }
                val releasedPen = readPacket(input)
                assertThat(releasedPen[9].toInt() and 0xFF).isEqualTo(penReportId)
                assertThat(releasedPen[10].toInt()).isEqualTo(0)
                assertThat(releasedPen[15].toInt()).isEqualTo(0)
                assertThat(releasedPen[16].toInt()).isEqualTo(0)
                UibcTouchChannel.submit(contacts)
                UibcTouchChannel.submitPen(pen)
                socket.soTimeout = 200
                assertNoDataWithinTimeout(socket)
            }
        }
    }

    @Test
    fun coveredFingerAndPenReleaseWithoutEndingOtherTouch() {
        previousRunner = UibcTouchChannel.writeRunner
        UibcTouchChannel.writeRunner = { it.run() }
        loopbackServer().use { listening ->
            listening.soTimeout = 3_000
            UibcTouchChannel.open("127.0.0.1", listening.localPort, UibcPackets.HID_SINGLE_TOUCH)
            listening.accept().use { socket ->
                socket.soTimeout = 2_000
                val input = DataInputStream(socket.getInputStream())
                UibcTouchChannel.setPictureSize(1920, 1080)
                readPacket(input)
                repeat(UibcPackets.MAX_CONTACTS + 1) { readPacket(input) }
                val contacts = listOf(UibcContact(0, 100, 200, true), UibcContact(1, 300, 400, true))
                val generation = UibcTouchChannel.inputGeneration()
                val pictureContacts = PictureContactState(UibcPackets.MAX_CONTACTS, generation)
                pictureContacts.touchDown(1, insidePicture = true)
                pictureContacts.touchDown(2, insidePicture = true)
                pictureContacts.touchMove(1, true, 100f, 200f)
                pictureContacts.touchMove(2, true, 300f, 400f)
                pictureContacts.penDown(3, insidePicture = true)
                pictureContacts.penMove(3, true, 110f, 220f)
                UibcTouchChannel.submit(contacts, generation)
                repeat(UibcPackets.MAX_CONTACTS) { readPacket(input) }
                UibcTouchChannel.submitPen(UibcPenContact(110, 220, true, true, pressure = 800), generation)
                readPacket(input)

                val covered = pictureContacts.endCovered { x, y -> x < 150f && y < 250f }
                assertThat(pictureContacts.touchSlot(2)).isEqualTo(1)
                UibcTouchChannel.releaseCovered(covered.touchSlots, covered.pen, generation)

                val ended = readPacket(input)
                assertThat(ended[9].toInt() and 0xFF).isEqualTo(1)
                assertThat(ended[10].toInt()).isEqualTo(0x06)
                assertThat(ended[18].toInt()).isEqualTo(1)
                val remaining = readPacket(input)
                assertThat(remaining[9].toInt() and 0xFF).isEqualTo(2)
                assertThat(remaining[10].toInt()).isEqualTo(0x07)
                repeat(UibcPackets.MAX_CONTACTS - 2) { readPacket(input) }
                val pen = readPacket(input)
                assertThat(pen[9].toInt() and 0xFF).isEqualTo(UibcPackets.MAX_CONTACTS + 1)
                assertThat(pen[10].toInt()).isEqualTo(0)

                UibcTouchChannel.submit(contacts.drop(1))
                val noLongerDown = readPacket(input)
                assertThat(noLongerDown[10].toInt()).isEqualTo(0)
                val stillDown = readPacket(input)
                assertThat(stillDown[10].toInt()).isEqualTo(0x07)
                repeat(UibcPackets.MAX_CONTACTS - 2) { readPacket(input) }
            }
        }
    }

    @Test
    fun pictureExitAfterPenUpClearsTheRemainingHoverOnTheWire() {
        previousRunner = UibcTouchChannel.writeRunner
        UibcTouchChannel.writeRunner = { it.run() }
        loopbackServer().use { listening ->
            listening.soTimeout = 3_000
            UibcTouchChannel.open("127.0.0.1", listening.localPort, UibcPackets.HID_SINGLE_TOUCH)
            listening.accept().use { socket ->
                socket.soTimeout = 2_000
                val input = DataInputStream(socket.getInputStream())
                UibcTouchChannel.setPictureSize(1920, 1080)
                readPacket(input)
                repeat(UibcPackets.MAX_CONTACTS + 1) { readPacket(input) }

                val pictureContacts = PictureContactState(UibcPackets.MAX_CONTACTS)
                pictureContacts.penDown(9, insidePicture = true)
                UibcTouchChannel.submitPen(UibcPenContact(40, 50, tip = true, inRange = true))
                readPacket(input)
                UibcTouchChannel.submitPen(UibcPenContact(40, 50, tip = false, inRange = true))
                assertThat(readPacket(input)[10].toInt() and 0x20).isEqualTo(0x20)
                pictureContacts.penUp(9)
                pictureContacts.finishGesture()

                assertThat(pictureContacts.hasPenHover()).isTrue()
                if (pictureContacts.hasContacts() || pictureContacts.hasPenHover()) {
                    UibcTouchChannel.liftAll()
                }
                pictureContacts.endAll()
                assertThat(readPacket(input)[10].toInt()).isEqualTo(0)
            }
        }
    }

    @Test
    fun quickDisableThenEnableWritesOldContactReleasesBeforeNewDescriptor() {
        val queuedWrites = LinkedBlockingQueue<Runnable>()
        previousRunner = UibcTouchChannel.writeRunner
        UibcTouchChannel.writeRunner = { queuedWrites.add(it) }
        loopbackServer().use { listening ->
            listening.soTimeout = 3_000
            UibcTouchChannel.open("127.0.0.1", listening.localPort, UibcPackets.HID_SINGLE_TOUCH)
            listening.accept().use { socket ->
                socket.soTimeout = 2_000
                val input = DataInputStream(socket.getInputStream())
                UibcTouchChannel.setPictureSize(1920, 1080)
                val descriptorWrite = queuedWrites.poll(2, TimeUnit.SECONDS)
                assertThat(descriptorWrite).isNotNull()
                assertThat(UibcTouchChannel.canForwardInput()).isTrue()
                descriptorWrite.run()
                while (queuedWrites.isNotEmpty()) { queuedWrites.remove().run() }
                readPacket(input)
                repeat(UibcPackets.MAX_CONTACTS + 1) { readPacket(input) }

                UibcTouchChannel.submit(listOf(UibcContact(0, 100, 200, tip = true)))
                while (queuedWrites.isNotEmpty()) { queuedWrites.remove().run() }
                repeat(UibcPackets.MAX_CONTACTS) { readPacket(input) }
                UibcTouchChannel.submitPen(UibcPenContact(100, 200, tip = true, inRange = true, pressure = 800))
                queuedWrites.poll(2, TimeUnit.SECONDS).run()
                readPacket(input)

                UibcTouchChannel.setEnabled(false)
                UibcTouchChannel.setEnabled(true)
                while (queuedWrites.isNotEmpty()) {
                    queuedWrites.remove().run()
                }

                val releasedTouch = readPacket(input)
                assertThat(releasedTouch[6].toInt()).isEqualTo(UibcPackets.USAGE_INPUT_REPORT)
                assertThat(releasedTouch[9].toInt()).isEqualTo(1)
                assertThat(releasedTouch[10].toInt()).isEqualTo(0x06)
                assertThat(releasedTouch[18].toInt()).isEqualTo(1)
                repeat(UibcPackets.MAX_CONTACTS - 1) { readPacket(input) }
                val releasedPen = readPacket(input)
                assertThat(releasedPen[10].toInt()).isEqualTo(0)
            }
        }
    }

    @Test
    fun inputGenerationChangesAcrossEnableCyclesAndNewSockets() {
        val before = UibcTouchChannel.inputGeneration()
        loopbackServer().use { listening ->
            listening.soTimeout = 3_000
            UibcTouchChannel.open("127.0.0.1", listening.localPort, UibcPackets.HID_SINGLE_TOUCH)
            listening.accept().use {
                val opened = UibcTouchChannel.inputGeneration()
                assertThat(opened).isGreaterThan(before)
                UibcTouchChannel.setEnabled(false)
                val disabled = UibcTouchChannel.inputGeneration()
                assertThat(disabled).isGreaterThan(opened)
                UibcTouchChannel.setEnabled(true)
                val reenabled = UibcTouchChannel.inputGeneration()
                assertThat(reenabled).isGreaterThan(disabled)
                UibcTouchChannel.setPictureSize(1920, 1080)
                val resized = UibcTouchChannel.inputGeneration()
                assertThat(resized).isGreaterThan(reenabled)
                UibcTouchChannel.setHidDevices(UibcPackets.HID_MULTI_TOUCH)
                assertThat(UibcTouchChannel.inputGeneration()).isGreaterThan(resized)
            }
        }
        val enabled = UibcTouchChannel.inputGeneration()
        UibcTouchChannel.close()
        assertThat(UibcTouchChannel.inputGeneration()).isGreaterThan(enabled)
        assertThat(UibcTouchChannel.canForwardInput()).isFalse()
    }

    @Test
    fun rejectedDialReportsFailureAndNextSessionCanOpenOneNewSocket() {
        val port = loopbackServer().use { it.localPort }
        val failed = CountDownLatch(1)
        val statuses = LinkedBlockingQueue<String>()
        UibcTouchChannel.onStatus = { line ->
            statuses.add(line)
            if (line.startsWith("UIBC dial 127.0.0.1:$port failed:")) {
                failed.countDown()
            }
        }
        try {
            UibcTouchChannel.open("127.0.0.1", port, UibcPackets.HID_SINGLE_TOUCH)
            assertThat(failed.await(3, TimeUnit.SECONDS)).isTrue()
            assertThat(UibcTouchChannel.canForwardInput()).isFalse()
            assertThat(statuses).doesNotContain("UIBC connected to 127.0.0.1:$port")
            loopbackServer().use { listening ->
                listening.soTimeout = 3_000
                UibcTouchChannel.open("127.0.0.1", listening.localPort, UibcPackets.HID_SINGLE_TOUCH)
                listening.accept().use { socket ->
                    socket.soTimeout = 2_000
                    assertThat(UibcTouchChannel.canForwardInput()).isFalse()
                    UibcTouchChannel.setPictureSize(1920, 1080)
                    val descriptor = readPacket(DataInputStream(socket.getInputStream()))
                    assertThat(descriptor[6].toInt()).isEqualTo(UibcPackets.USAGE_REPORT_DESCRIPTOR)
                    assertThat(UibcTouchChannel.canForwardInput()).isTrue()
                }
            }
        } finally {
            UibcTouchChannel.onStatus = null
        }
    }

    @Test
    fun queuedDescriptorAllowsTouchReportBeforeWriterRuns() {
        val writes = LinkedBlockingQueue<Runnable>()
        previousRunner = UibcTouchChannel.writeRunner
        UibcTouchChannel.writeRunner = { writes.add(it) }
        loopbackServer().use { listening ->
            listening.soTimeout = 3_000
            UibcTouchChannel.open("127.0.0.1", listening.localPort, UibcPackets.HID_MULTI_TOUCH)
            assertThat(UibcTouchChannel.touchSlotLimit()).isEqualTo(10)
            listening.accept().use { socket ->
                socket.soTimeout = 2_000
                UibcTouchChannel.setPictureSize(1920, 1080)
                val descriptorWrite = writes.poll(2, TimeUnit.SECONDS)
                assertThat(descriptorWrite).isNotNull()
                val contacts = listOf(UibcContact(id = 0, x = 10, y = 20, tip = true))
                val pen = UibcPenContact(x = 30, y = 40, tip = true, inRange = true, pressure = 500)
                UibcTouchChannel.submit(contacts)
                UibcTouchChannel.submitPen(pen)
                descriptorWrite.run()
                writes.poll(2, TimeUnit.SECONDS).run()
                writes.poll(2, TimeUnit.SECONDS).run()
                writes.poll(2, TimeUnit.SECONDS).run()
                val input = DataInputStream(socket.getInputStream())
                assertThat(readPacket(input)).isEqualTo(
                    UibcPackets.hidcPacket(
                        UibcPackets.HID_MULTI_TOUCH,
                        UibcPackets.USAGE_REPORT_DESCRIPTOR,
                        UibcPackets.touchDescriptor(1920, 1080, UibcPackets.maxContacts(UibcPackets.HID_MULTI_TOUCH)),
                    ),
                )
                assertTouchReport(input, emptyList())
                assertTouchReport(input, contacts)
                assertThat(readPacket(input)).isEqualTo(
                    UibcPackets.hidcPacket(
                        UibcPackets.HID_MULTI_TOUCH,
                        UibcPackets.USAGE_INPUT_REPORT,
                        UibcPackets.penReport(pen),
                    ),
                )
            }
        }
    }

    @After
    fun restoreWriter() {
        previousRunner?.let { UibcTouchChannel.writeRunner = it }
        UibcTouchChannel.close()
        previousBindSocket?.let { UibcTouchChannel.bindSocket = it }
    }

    @Test
    fun contactReportIsWrittenOffTheCallerThread() {
        val server = loopbackServer()
        server.soTimeout = 3_000
        val caller = Thread.currentThread()
        val writers = mutableListOf<Thread>()
        previousRunner = UibcTouchChannel.writeRunner
        UibcTouchChannel.writeRunner = { runnable ->
            val worker = Thread({
                writers.add(Thread.currentThread())
                runnable.run()
            }, "test-uibc-write")
            worker.start()
            worker.join()
        }
        server.use { listening ->
            UibcTouchChannel.open(
                "127.0.0.1",
                listening.localPort,
                UibcPackets.HID_MULTI_TOUCH,
            )
            val client = listening.accept()
            client.use { socket ->
                socket.soTimeout = 2_000
                UibcTouchChannel.setPictureSize(1920, 1080)
                UibcTouchChannel.submit(
                    listOf(UibcContact(id = 0, x = 10, y = 20, tip = true)),
                )
                val first = ByteArray(64)
                val read = socket.getInputStream().read(first)
                assertThat(read).isGreaterThan(0)
            }
        }
        assertThat(writers).isNotEmpty()
        assertThat(writers).containsNoneIn(listOf(caller))
    }

    @Test
    fun penReportIsWrittenOffTheCallerThread() {
        val server = loopbackServer()
        server.soTimeout = 3_000
        val caller = Thread.currentThread()
        val writers = mutableListOf<Thread>()
        previousRunner = UibcTouchChannel.writeRunner
        UibcTouchChannel.writeRunner = { runnable ->
            val worker = Thread({
                writers.add(Thread.currentThread())
                runnable.run()
            }, "test-uibc-pen-write")
            worker.start()
            worker.join()
        }
        server.use { listening ->
            UibcTouchChannel.open(
                "127.0.0.1",
                listening.localPort,
                UibcPackets.HID_MULTI_TOUCH,
            )
            val client = listening.accept()
            client.use { socket ->
                socket.soTimeout = 2_000
                UibcTouchChannel.setPictureSize(1920, 1080)
                UibcTouchChannel.submitPen(
                    UibcPenContact(x = 10, y = 20, tip = true, inRange = true, pressure = 100),
                )
                val first = ByteArray(64)
                val read = socket.getInputStream().read(first)
                assertThat(read).isGreaterThan(0)
            }
        }
        assertThat(writers).isNotEmpty()
        assertThat(writers).containsNoneIn(listOf(caller))
    }

    @Test
    fun typeTwoPreservesRepeatedPenSamplesAndKeepsFirstFingerWorking() {
        previousRunner = UibcTouchChannel.writeRunner
        UibcTouchChannel.writeRunner = { runnable -> runnable.run() }
        loopbackServer().use { listening ->
            listening.soTimeout = 3_000
            UibcTouchChannel.open("127.0.0.1", listening.localPort, UibcPackets.HID_SINGLE_TOUCH)
            listening.accept().use { socket ->
                socket.soTimeout = 2_000
                UibcTouchChannel.setPictureSize(1920, 1080)
                val input = DataInputStream(socket.getInputStream())
                assertThat(readPacket(input)).isEqualTo(
                    UibcPackets.hidcPacket(
                        UibcPackets.HID_SINGLE_TOUCH,
                        UibcPackets.USAGE_REPORT_DESCRIPTOR,
                        UibcPackets.digitizerDescriptor(1920, 1080, UibcPackets.HID_SINGLE_TOUCH),
                    ),
                )
                assertTypeTwoTouchReports(input, emptyList())
                assertTypeTwoPenReport(input, UibcPenContact(0, 0, tip = false, inRange = false))
                val pen = UibcPenContact(30, 40, tip = true, inRange = true)
                UibcTouchChannel.submitPen(pen)
                assertTypeTwoPenReport(input, pen)
                UibcTouchChannel.submitPen(pen)
                assertTypeTwoPenReport(input, pen)
                val hover = pen.copy(tip = false)
                repeat(2) {
                    UibcTouchChannel.submitPen(hover)
                    assertTypeTwoPenReport(input, hover)
                }
                val outOfRange = hover.copy(inRange = false)
                UibcTouchChannel.submitPen(outOfRange)
                assertTypeTwoPenReport(input, outOfRange)
                UibcTouchChannel.submitPen(outOfRange)
                socket.soTimeout = 200
                assertNoDataWithinTimeout(socket)
                socket.soTimeout = 2_000
                val finger = listOf(UibcContact(0, 10, 20, tip = true))
                UibcTouchChannel.submit(finger)
                assertTypeTwoTouchReports(input, finger)
            }
        }
    }

    @Test
    fun disablingActiveChannelLiftsTouchAndPenBeforeStoppingWrites() {
        previousRunner = UibcTouchChannel.writeRunner
        UibcTouchChannel.writeRunner = { runnable -> runnable.run() }
        loopbackServer().use { listening ->
            listening.soTimeout = 3_000
            UibcTouchChannel.open("127.0.0.1", listening.localPort, UibcPackets.HID_MULTI_TOUCH)
            listening.accept().use { socket ->
                socket.soTimeout = 2_000
                UibcTouchChannel.setPictureSize(1920, 1080)
                val input = DataInputStream(socket.getInputStream())
                assertThat(readPacket(input)).isEqualTo(
                    UibcPackets.hidcPacket(
                        UibcPackets.HID_MULTI_TOUCH,
                        UibcPackets.USAGE_REPORT_DESCRIPTOR,
                        UibcPackets.touchDescriptor(1920, 1080, 10),
                    ),
                )
                assertTouchReport(input, emptyList())
                val finger = listOf(UibcContact(0, 10, 20, tip = true))
                val pen = UibcPenContact(30, 40, tip = true, inRange = true, pressure = 500)
                UibcTouchChannel.submit(finger)
                UibcTouchChannel.submitPen(pen)
                assertTouchReport(input, finger)
                assertThat(readPacket(input)).isEqualTo(
                    UibcPackets.hidcPacket(
                        UibcPackets.HID_MULTI_TOUCH,
                        UibcPackets.USAGE_INPUT_REPORT,
                        UibcPackets.penReport(pen),
                    ),
                )
                UibcTouchChannel.setEnabled(false)
                assertTouchReport(input, finger.map { it.copy(tip = false) })
                assertThat(readPacket(input)).isEqualTo(
                    UibcPackets.hidcPacket(
                        UibcPackets.HID_MULTI_TOUCH,
                        UibcPackets.USAGE_INPUT_REPORT,
                        UibcPackets.penReport(pen.copy(tip = false, inRange = false, pressure = 0)),
                    ),
                )
                UibcTouchChannel.submit(finger)
                UibcTouchChannel.submitPen(pen)
                assertNoDataWithinTimeout(socket)
            }
        }
    }

    @Test
    fun liftAll_liftsBothTouchAndPen() {
        previousRunner = UibcTouchChannel.writeRunner
        UibcTouchChannel.writeRunner = { runnable -> runnable.run() }
        loopbackServer().use { listening ->
            listening.soTimeout = 3_000
            UibcTouchChannel.open("127.0.0.1", listening.localPort, UibcPackets.HID_MULTI_TOUCH)
            listening.accept().use { socket ->
                socket.soTimeout = 2_000
                UibcTouchChannel.setPictureSize(1920, 1080)
                val input = DataInputStream(socket.getInputStream())
                assertThat(readPacket(input)).isEqualTo(
                    UibcPackets.hidcPacket(
                        UibcPackets.HID_MULTI_TOUCH,
                        UibcPackets.USAGE_REPORT_DESCRIPTOR,
                        UibcPackets.touchDescriptor(1920, 1080, 10),
                    ),
                )
                assertTouchReport(input, emptyList())

                val finger = listOf(UibcContact(id = 0, x = 10, y = 20, tip = true))
                val pen = UibcPenContact(x = 30, y = 40, tip = true, inRange = true, pressure = 500)
                UibcTouchChannel.submit(finger)
                UibcTouchChannel.submitPen(pen)
                assertTouchReport(input, finger)
                assertThat(readPacket(input)).isEqualTo(
                    UibcPackets.hidcPacket(
                        UibcPackets.HID_MULTI_TOUCH,
                        UibcPackets.USAGE_INPUT_REPORT,
                        UibcPackets.penReport(pen),
                    ),
                )

                val hover = pen.copy(tip = false, inRange = true, pressure = 0)
                UibcTouchChannel.submitPen(hover)
                assertThat(readPacket(input)).isEqualTo(
                    UibcPackets.hidcPacket(
                        UibcPackets.HID_MULTI_TOUCH,
                        UibcPackets.USAGE_INPUT_REPORT,
                        UibcPackets.penReport(hover),
                    ),
                )
                val movedFinger = finger.map { it.copy(x = 15) }
                UibcTouchChannel.submit(movedFinger)
                assertTouchReport(input, movedFinger)
                UibcTouchChannel.submitPen(pen)
                assertThat(readPacket(input)).isEqualTo(
                    UibcPackets.hidcPacket(
                        UibcPackets.HID_MULTI_TOUCH,
                        UibcPackets.USAGE_INPUT_REPORT,
                        UibcPackets.penReport(pen),
                    ),
                )

                UibcTouchChannel.liftAll()
                assertTouchReport(input, movedFinger.map { it.copy(tip = false) })
                assertThat(readPacket(input)).isEqualTo(
                    UibcPackets.hidcPacket(
                        UibcPackets.HID_MULTI_TOUCH,
                        UibcPackets.USAGE_INPUT_REPORT,
                        UibcPackets.penReport(pen.copy(tip = false, inRange = false, pressure = 0)),
                    ),
                )
                UibcTouchChannel.liftAll()
                assertNoDataWithinTimeout(socket)
            }
        }
    }

    @Test
    fun sameSocketQueuesDescriptorsBeforeMixedInputAndKeepsReleasesAcrossDisable() {
        val writes = LinkedBlockingQueue<Runnable>()
        previousRunner = UibcTouchChannel.writeRunner
        UibcTouchChannel.writeRunner = { writes.add(it) }
        val touch = UibcPackets.HID_MULTI_TOUCH
        val keyboard = UibcPackets.HID_KEYBOARD
        val mouse = UibcPackets.HID_MOUSE
        val physical = WfdDisplaySize.fromPixels(2400, 1600, 254f, 254f)
        val mode = UibcPackets.ContactMaximumMode.INPUT_REPORT
        loopbackServer().use { listening ->
            listening.soTimeout = 3_000
            UibcTouchChannel.open("127.0.0.1", listening.localPort, touch,
                desktopHidTypes = setOf(keyboard, mouse), physicalSize = physical)
            listening.accept().use { socket ->
                socket.soTimeout = 2_000
                UibcTouchChannel.setContactMaximumMode(mode)
                UibcTouchChannel.setPictureSize(1920, 1200)
                val firstWrite = writes.poll(2, TimeUnit.SECONDS) ?: error("descriptor not queued")
                val generation = UibcTouchChannel.inputGeneration()
                assertThat(UibcTouchChannel.canForwardInput(keyboard)).isTrue()
                assertThat(UibcTouchChannel.canForwardInput(mouse)).isTrue()
                assertThat(UibcTouchChannel.submitKey(0xE1, true, generation)).isTrue()
                assertThat(UibcTouchChannel.submitKey(0x04, true, generation)).isTrue()
                val pressed = UibcMouseInput(7, -300, 640, -2, 3)
                assertThat(UibcTouchChannel.submitMouse(pressed, generation)).isTrue()
                val contacts = List(10) { UibcContact(it, 100 + it, 200, tip = true) }
                UibcTouchChannel.submit(contacts)

                firstWrite.run()
                while (writes.isNotEmpty()) writes.remove().run()
                val input = DataInputStream(socket.getInputStream())
                fun expect(type: Int, usage: Int, payload: ByteArray) {
                    assertThat(readPacket(input)).isEqualTo(UibcPackets.hidcPacket(type, usage, payload))
                }
                fun initialReports() {
                    expect(touch, 1, UibcPackets.digitizerDescriptor(1920, 1200, touch, mode, physical))
                    expect(keyboard, 1, UibcPackets.keyboardDescriptor())
                    expect(mouse, 1, UibcPackets.mouseDescriptor())
                    expect(keyboard, 0, ByteArray(8))
                    expect(mouse, 0, ByteArray(7))
                    expect(touch, 0, byteArrayOf(3, 10))
                    assertTouchReport(input, emptyList())
                }
                initialReports()
                expect(keyboard, 0, byteArrayOf(2, 0, 0, 0, 0, 0, 0, 0))
                expect(keyboard, 0, byteArrayOf(2, 0, 4, 0, 0, 0, 0, 0))
                expect(mouse, 0, UibcPackets.mouseReport(7, -300, 640, -2, 3))
                assertTouchReport(input, contacts)

                // Focus loss queues clear reports. A source disable before they run must not lose them.
                UibcTouchChannel.releaseDesktopInput(generation)
                assertThat(writes.size).isEqualTo(2)
                UibcTouchChannel.setEnabled(false)
                val queuedAfterDisable = writes.size
                UibcTouchChannel.setPictureSize(1200, 1920)
                UibcTouchChannel.setPictureSize(1920, 1200)
                assertThat(writes).hasSize(queuedAfterDisable)
                assertThat(UibcTouchChannel.submitKey(4, true, generation)).isFalse()
                assertThat(UibcTouchChannel.submitMouse(pressed, generation)).isFalse()
                UibcTouchChannel.setEnabled(true)
                assertThat(UibcTouchChannel.submitKey(4, true, generation)).isFalse()
                assertThat(UibcTouchChannel.submitMouse(pressed, generation)).isFalse()
                while (writes.isNotEmpty()) writes.remove().run()
                assertTouchReport(input, contacts.map { it.copy(tip = false) })
                expect(keyboard, 0, ByteArray(8))
                expect(mouse, 0, ByteArray(7))
                initialReports()
            }
        }
    }

    @Test
    fun focusLossDropsQueuedDesktopInputButKeepsNeutralReportsAndTouch() {
        val writes = LinkedBlockingQueue<Runnable>()
        previousRunner = UibcTouchChannel.writeRunner
        UibcTouchChannel.writeRunner = { writes.add(it) }
        val touch = UibcPackets.HID_MULTI_TOUCH
        val keyboard = UibcPackets.HID_KEYBOARD
        val mouse = UibcPackets.HID_MOUSE
        loopbackServer().use { listening ->
            listening.soTimeout = 3_000
            UibcTouchChannel.open("127.0.0.1", listening.localPort, touch, desktopHidTypes = setOf(keyboard, mouse))
            listening.accept().use { socket ->
                socket.soTimeout = 2_000
                UibcTouchChannel.setPictureSize(1920, 1200)
                val first = writes.poll(2, TimeUnit.SECONDS) ?: error("descriptor not queued")
                val generation = UibcTouchChannel.inputGeneration()
                val input = DataInputStream(socket.getInputStream())
                fun drain() {
                    while (writes.isNotEmpty()) writes.remove().run()
                }
                fun expect(type: Int, payload: ByteArray, usage: Int = UibcPackets.USAGE_INPUT_REPORT) {
                    assertThat(readPacket(input)).isEqualTo(UibcPackets.hidcPacket(type, usage, payload))
                }

                assertThat(UibcTouchChannel.submitKey(4, true, generation)).isTrue()
                assertThat(UibcTouchChannel.submitMouse(UibcMouseInput(1), generation)).isTrue()
                first.run()
                drain()
                val descriptor = UibcPackets.USAGE_REPORT_DESCRIPTOR
                expect(touch, UibcPackets.digitizerDescriptor(1920, 1200, touch), descriptor)
                expect(keyboard, UibcPackets.keyboardDescriptor(), descriptor)
                expect(mouse, UibcPackets.mouseDescriptor(), descriptor)
                expect(keyboard, ByteArray(8))
                expect(mouse, ByteArray(7))
                assertTouchReport(input, emptyList())
                expect(keyboard, UibcPackets.keyboardReport(setOf(4)))
                expect(mouse, UibcPackets.mouseReport(buttons = 1))

                assertThat(UibcTouchChannel.submitKey(4, false, generation)).isTrue()
                assertThat(UibcTouchChannel.submitKey(5, true, generation)).isTrue()
                assertThat(UibcTouchChannel.submitMouse(UibcMouseInput(2), generation)).isTrue()
                assertThat(UibcTouchChannel.submitMouse(UibcMouseInput(0, dx = 12, wheel = 1), generation)).isTrue()
                val finger = listOf(UibcContact(0, 10, 20, tip = true))
                UibcTouchChannel.submit(finger)
                UibcTouchChannel.releaseDesktopInput(generation)
                drain()

                expect(keyboard, ByteArray(8))
                assertTouchReport(input, finger)
                expect(keyboard, ByteArray(8))
                expect(mouse, ByteArray(7))
                assertThat(UibcTouchChannel.submitMouse(UibcMouseInput(0, dx = 24), generation)).isTrue()
                drain()
                expect(mouse, UibcPackets.mouseReport(dx = 24))
            }
        }
    }

    @Test
    fun hidUsesSelectedAxesSeparatelyFromEdidInBothOrientations() {
        previousRunner = UibcTouchChannel.writeRunner
        UibcTouchChannel.writeRunner = { it.run() }
        val portrait = VideoMode(1280, 1920, 60)
        val landscape = VideoMode(1920, 1280, 60)
        val portraitSize = WfdDisplaySize.fromPixels(2000, 2800, 254f, 254f)
        val landscapeSize = WfdDisplaySize.fromPixels(2800, 2000, 254f, 254f)
        for (selectLandscape in listOf(true, false)) {
            val preferred = if (selectLandscape) portrait else landscape
            val selected = if (selectLandscape) landscape else portrait
            val panel = if (selectLandscape) portraitSize else landscapeSize
            val selectedSize = if (selectLandscape) landscapeSize else portraitSize
            val caps = WfdCapabilityTable(setOf(portrait, landscape), preferred, "Mirax", touchEnabled = true, displaySize = panel)
            val edid = caps.valueFor("wfd_display_edid").substringAfter(' ').chunked(2).map { it.toInt(16) }
            assertThat(edid.subList(21, 23)).containsExactly(panel.widthMm / 10, panel.heightMm / 10).inOrder()
            val session = RtspSinkSession(caps)
            val choice = WfdVideoFormatCodec.encodeCustomFormats(setOf(selected))
            loopbackServer().use { listening ->
                listening.soTimeout = 3_000
                session.handle(
                    "SET_PARAMETER rtsp://localhost/wfd1.0 RTSP/1.0\r\nCSeq: 3\r\n\r\n" +
                        "microsoft_custom_video_formats: $choice\r\n" +
                        "wfd_uibc_capability: input_category_list=HIDC; hidc_cap_list=MultiTouch/USB; port=${listening.localPort}\r\n" +
                        "wfd_uibc_setting: enable\r\n",
                )
                val mode = requireNotNull(session.selectedMode)
                assertThat(mode).isEqualTo(selected)
                UibcTouchChannel.open(
                    "127.0.0.1", session.uibcPort, session.uibcHidType, enabled = session.uibcEnabled, physicalSize = panel,
                )
                listening.accept().use { socket ->
                    socket.soTimeout = 2_000
                    UibcTouchChannel.setPictureSize(mode.width, mode.height)
                    val input = DataInputStream(socket.getInputStream())
                    val type = UibcPackets.HID_MULTI_TOUCH
                    val expected = UibcPackets.digitizerDescriptor(selected.width, selected.height, type, physicalSize = selectedSize)
                    assertThat(readPacket(input)).isEqualTo(UibcPackets.hidcPacket(type, UibcPackets.USAGE_REPORT_DESCRIPTOR, expected))
                    assertTouchReport(input, emptyList())
                }
            }
        }
    }

    @Test
    fun disableBeforeFirstDescriptorDoesNotWriteReportsToAnUninitializedSocket() {
        val writes = LinkedBlockingQueue<Runnable>()
        previousRunner = UibcTouchChannel.writeRunner
        UibcTouchChannel.writeRunner = { writes.add(it) }
        val touch = UibcPackets.HID_MULTI_TOUCH
        val keyboard = UibcPackets.HID_KEYBOARD
        loopbackServer().use { listening ->
            listening.soTimeout = 3_000
            UibcTouchChannel.open("127.0.0.1", listening.localPort, touch, desktopHidTypes = setOf(keyboard))
            listening.accept().use { socket ->
                socket.soTimeout = 200
                UibcTouchChannel.setPictureSize(1920, 1200)
                val first = writes.poll(2, TimeUnit.SECONDS) ?: error("descriptor not queued")
                val generation = UibcTouchChannel.inputGeneration()
                assertThat(UibcTouchChannel.submit(listOf(UibcContact(0, 10, 20, tip = true)), generation)).isTrue()
                UibcTouchChannel.releaseCovered(setOf(0), releasePen = false, generation = generation)
                assertThat(UibcTouchChannel.submitKey(4, true, generation)).isTrue()
                assertThat(UibcTouchChannel.submitMouse(UibcMouseInput(1), generation)).isFalse()
                UibcTouchChannel.setEnabled(false)
                first.run()
                while (writes.isNotEmpty()) writes.remove().run()
                assertNoDataWithinTimeout(socket)

                UibcTouchChannel.setEnabled(true)
                while (writes.isNotEmpty()) writes.remove().run()
                val input = DataInputStream(socket.getInputStream())
                assertThat(readPacket(input)).isEqualTo(
                    UibcPackets.hidcPacket(touch, 1, UibcPackets.digitizerDescriptor(1920, 1200, touch)),
                )
                assertThat(readPacket(input)).isEqualTo(UibcPackets.hidcPacket(keyboard, 1, UibcPackets.keyboardDescriptor()))
                assertThat(readPacket(input)).isEqualTo(UibcPackets.hidcPacket(keyboard, 0, ByteArray(8)))
                assertTouchReport(input, emptyList())
            }
        }
    }

    @Test
    fun newTcpConnectionResendsDescriptorBeforeTouchReport() {
        previousRunner = UibcTouchChannel.writeRunner
        UibcTouchChannel.writeRunner = { runnable -> runnable.run() }
        loopbackServer().use { listening ->
            listening.soTimeout = 3_000
            repeat(2) { connection ->
                UibcTouchChannel.open("127.0.0.1", listening.localPort, UibcPackets.HID_MULTI_TOUCH)
                listening.accept().use { socket ->
                    socket.soTimeout = 2_000
                    UibcTouchChannel.setPictureSize(1920, 1080)
                    val input = DataInputStream(socket.getInputStream())
                    assertThat(readPacket(input)).isEqualTo(
                        UibcPackets.hidcPacket(
                            UibcPackets.HID_MULTI_TOUCH,
                            UibcPackets.USAGE_REPORT_DESCRIPTOR,
                            UibcPackets.touchDescriptor(1920, 1080, UibcPackets.maxContacts(UibcPackets.HID_MULTI_TOUCH)),
                        ),
                    )
                    assertTouchReport(input, emptyList())
                    if (connection == 1) {
                        val contact = listOf(UibcContact(id = 0, x = 10, y = 20, tip = true))
                        UibcTouchChannel.submit(contact)
                        assertTouchReport(input, contact)
                    }
                }
            }
        }
    }

    @Test
    fun disabledOpenWritesNothingUntilEnabledAndReusesOneTcpConnection() {
        val server = loopbackServer()
        server.soTimeout = 3_000
        previousRunner = UibcTouchChannel.writeRunner
        UibcTouchChannel.writeRunner = { runnable -> runnable.run() }
        val connected = java.util.concurrent.CountDownLatch(1)
        UibcTouchChannel.onStatus = { line ->
            if (line.startsWith("UIBC connected")) connected.countDown()
        }
        try {
            server.use { listening ->
                UibcTouchChannel.open(
                    "127.0.0.1",
                    listening.localPort,
                    UibcPackets.HID_MULTI_TOUCH,
                    enabled = false,
                )
                listening.accept().use { socket ->
                    socket.soTimeout = 2_000
                    assertThat(connected.await(3, java.util.concurrent.TimeUnit.SECONDS)).isTrue()
                    assertThat(UibcTouchChannel.canForwardInput()).isFalse()
                    UibcTouchChannel.setPictureSize(1920, 1080)
                    // Disabled: no descriptor, no clear frame, no reports.
                    assertNoDataWithinTimeout(socket)

                    UibcTouchChannel.setEnabled(true)
                    val input = DataInputStream(socket.getInputStream())
                    assertThat(readPacket(input)).isEqualTo(
                        UibcPackets.hidcPacket(
                            UibcPackets.HID_MULTI_TOUCH,
                            UibcPackets.USAGE_REPORT_DESCRIPTOR,
                            UibcPackets.touchDescriptor(1920, 1080, UibcPackets.maxContacts(UibcPackets.HID_MULTI_TOUCH)),
                        ),
                    )
                    assertTouchReport(input, emptyList())
                    assertThat(UibcTouchChannel.canForwardInput()).isTrue()

                    // Redundant enable is a no-op: no second descriptor.
                    UibcTouchChannel.setEnabled(true)
                    assertNoDataWithinTimeout(socket)

                    val contact = listOf(UibcContact(id = 0, x = 10, y = 20, tip = true))
                    UibcTouchChannel.submit(contact)
                    assertTouchReport(input, contact)

                    // Disable lifts live state, stops new writes, and keeps TCP open.
                    UibcTouchChannel.setEnabled(false)
                    assertThat(UibcTouchChannel.canForwardInput()).isFalse()
                    assertTouchReport(input, contact.map { it.copy(tip = false) })
                    UibcTouchChannel.submit(contact)
                    UibcTouchChannel.submitPen(
                        UibcPenContact(x = 30, y = 40, tip = true, inRange = true, pressure = 100),
                    )
                    assertNoDataWithinTimeout(socket)

                    // Re-enable resends the descriptor and clear frame on the
                    // same socket; a fresh contact is permitted again.
                    UibcTouchChannel.setEnabled(true)
                    assertThat(readPacket(input)).isEqualTo(
                        UibcPackets.hidcPacket(
                            UibcPackets.HID_MULTI_TOUCH,
                            UibcPackets.USAGE_REPORT_DESCRIPTOR,
                            UibcPackets.touchDescriptor(1920, 1080, UibcPackets.maxContacts(UibcPackets.HID_MULTI_TOUCH)),
                        ),
                    )
                    assertTouchReport(input, emptyList())
                    assertThat(UibcTouchChannel.canForwardInput()).isTrue()
                    UibcTouchChannel.submit(contact)
                    assertTouchReport(input, contact)
                }
            }
        } finally {
            UibcTouchChannel.onStatus = null
        }
    }

    @Test
    fun reportWriteFailureEndsInputOnTheSameConnection() {
        previousRunner = UibcTouchChannel.writeRunner
        UibcTouchChannel.writeRunner = { runnable -> runnable.run() }
        loopbackServer().use { listening ->
            listening.soTimeout = 3_000
            UibcTouchChannel.open("127.0.0.1", listening.localPort, UibcPackets.HID_MULTI_TOUCH)
            listening.accept().use { socket ->
                socket.soTimeout = 2_000
                UibcTouchChannel.setPictureSize(1920, 1080)
                val input = DataInputStream(socket.getInputStream())
                readPacket(input)
                assertTouchReport(input, emptyList())
                assertThat(UibcTouchChannel.canForwardInput()).isTrue()
                val generation = UibcTouchChannel.inputGeneration()
                val pictureContacts = PictureContactState(UibcPackets.MAX_CONTACTS, generation)
                pictureContacts.touchDown(0, insidePicture = true)

                socket.setSoLinger(true, 0)
                socket.close()
                repeat(64) { index ->
                    if (UibcTouchChannel.canForwardInput()) {
                        UibcTouchChannel.submit(listOf(UibcContact(0, index, 20, tip = true)))
                    }
                }
                assertThat(UibcTouchChannel.canForwardInput()).isFalse()
                assertThat(UibcTouchChannel.inputGeneration()).isGreaterThan(generation)
                assertThat(pictureContacts.observeInputGeneration(UibcTouchChannel.inputGeneration())).isTrue()
                assertThat(pictureContacts.touchMove(0, true, 10f, 20f)).isNull()
                UibcTouchChannel.setEnabled(false)
                UibcTouchChannel.setEnabled(true)
                assertThat(UibcTouchChannel.canForwardInput()).isFalse()
            }
        }
    }

    @Test
    fun descriptorWriteFailureInvalidatesDescriptorSent() {
        val server = loopbackServer()
        server.soTimeout = 3_000
        previousRunner = UibcTouchChannel.writeRunner
        UibcTouchChannel.writeRunner = { runnable -> runnable.run() }
        server.use { listening ->
            UibcTouchChannel.open("127.0.0.1", listening.localPort, UibcPackets.HID_MULTI_TOUCH)
            val client = listening.accept()
            client.use { socket ->
                socket.soTimeout = 2_000
                UibcTouchChannel.setPictureSize(1920, 1080)
                val input = DataInputStream(socket.getInputStream())
                // First descriptor succeeds.
                assertThat(readPacket(input)).isEqualTo(
                    UibcPackets.hidcPacket(
                        UibcPackets.HID_MULTI_TOUCH,
                        UibcPackets.USAGE_REPORT_DESCRIPTOR,
                        UibcPackets.touchDescriptor(1920, 1080, UibcPackets.maxContacts(UibcPackets.HID_MULTI_TOUCH)),
                    ),
                )
                assertTouchReport(input, emptyList())
                // Close the client so the next write fails.
                socket.close()
                // Trigger a descriptor re-send via picture-size change.
                UibcTouchChannel.setPictureSize(1280, 720)
                // The channel should have invalidated descriptorSent; verify by
                // reopening and confirming a fresh descriptor is sent on the new socket.
                UibcTouchChannel.close()
                UibcTouchChannel.open("127.0.0.1", listening.localPort, UibcPackets.HID_MULTI_TOUCH)
                val client2 = listening.accept()
                client2.use { socket2 ->
                    socket2.soTimeout = 2_000
                    UibcTouchChannel.setPictureSize(1920, 1080)
                    val input2 = DataInputStream(socket2.getInputStream())
                    assertThat(readPacket(input2)).isEqualTo(
                        UibcPackets.hidcPacket(
                            UibcPackets.HID_MULTI_TOUCH,
                            UibcPackets.USAGE_REPORT_DESCRIPTOR,
                            UibcPackets.touchDescriptor(1920, 1080, UibcPackets.maxContacts(UibcPackets.HID_MULTI_TOUCH)),
                        ),
                    )
                }
            }
        }
    }

    @Test
    fun setHidTypePropagatesAndResendsDescriptor() {
        val server = loopbackServer()
        server.soTimeout = 3_000
        previousRunner = UibcTouchChannel.writeRunner
        UibcTouchChannel.writeRunner = { runnable -> runnable.run() }
        server.use { listening ->
            UibcTouchChannel.open("127.0.0.1", listening.localPort, UibcPackets.HID_MULTI_TOUCH)
            val client = listening.accept()
            client.use { socket ->
                socket.soTimeout = 2_000
                UibcTouchChannel.setPictureSize(1920, 1080)
                val input = DataInputStream(socket.getInputStream())
                // Initial multi-touch descriptor.
                assertThat(readPacket(input)).isEqualTo(
                    UibcPackets.hidcPacket(
                        UibcPackets.HID_MULTI_TOUCH,
                        UibcPackets.USAGE_REPORT_DESCRIPTOR,
                        UibcPackets.touchDescriptor(1920, 1080, UibcPackets.maxContacts(UibcPackets.HID_MULTI_TOUCH)),
                    ),
                )
                assertTouchReport(input, emptyList())
                // Mid-session type change to independent type-2 collections.
                UibcTouchChannel.setHidDevices(UibcPackets.HID_SINGLE_TOUCH)
                // Descriptor re-sent with every type-2 collection initialized.
                assertThat(readPacket(input)).isEqualTo(
                    UibcPackets.hidcPacket(
                        UibcPackets.HID_SINGLE_TOUCH,
                        UibcPackets.USAGE_REPORT_DESCRIPTOR,
                        UibcPackets.digitizerDescriptor(1920, 1080, UibcPackets.HID_SINGLE_TOUCH),
                    ),
                )
                assertTypeTwoTouchReports(input, emptyList())
                assertTypeTwoPenReport(input, UibcPenContact(0, 0, tip = false, inRange = false))
                // Redundant setHidType is a no-op.
                UibcTouchChannel.setHidDevices(UibcPackets.HID_SINGLE_TOUCH)
                assertNoDataWithinTimeout(socket)
            }
        }
    }

    @Test
    fun samePortHidChangeDropsQueuedActiveDigitizerInputButKeepsLifts() =
        assertSamePortHidChangeKeepsLifts(disable = false)

    @Test
    fun samePortHidChangeAndDisableDropsQueuedActiveDigitizerInputButKeepsLifts() =
        assertSamePortHidChangeKeepsLifts(disable = true)

    private fun assertSamePortHidChangeKeepsLifts(disable: Boolean) {
        val writes = LinkedBlockingQueue<Runnable>()
        previousRunner = UibcTouchChannel.writeRunner
        UibcTouchChannel.writeRunner = { writes.add(it) }
        val touch = UibcPackets.HID_MULTI_TOUCH
        val keyboard = UibcPackets.HID_KEYBOARD
        loopbackServer().use { listening ->
            listening.soTimeout = 3_000
            UibcTouchChannel.open("127.0.0.1", listening.localPort, touch)
            listening.accept().use { socket ->
                socket.soTimeout = 2_000
                UibcTouchChannel.setPictureSize(1920, 1080)
                val descriptor = writes.poll(2, TimeUnit.SECONDS) ?: error("descriptor not queued")
                assertThat(UibcTouchChannel.canForwardInput()).isTrue()
                descriptor.run()
                while (writes.isNotEmpty()) writes.remove().run()
                val input = DataInputStream(socket.getInputStream())
                readPacket(input)
                assertTouchReport(input, emptyList())

                val generation = UibcTouchChannel.inputGeneration()
                val first = UibcContact(0, 10, 20, tip = true)
                val second = UibcContact(1, 30, 40, tip = true)
                val pen = UibcPenContact(50, 60, tip = true, inRange = true, pressure = 800)
                assertThat(UibcTouchChannel.submit(listOf(first, second), generation)).isTrue()
                assertThat(UibcTouchChannel.submitPen(pen, generation)).isTrue()
                while (writes.isNotEmpty()) writes.remove().run()
                assertTouchReport(input, listOf(first, second))
                assertThat(readPacket(input)).isEqualTo(UibcPackets.hidcPacket(touch, 0, UibcPackets.penReport(pen)))

                assertThat(UibcTouchChannel.submit(listOf(first.copy(x = 11), second), generation)).isTrue()
                assertThat(UibcTouchChannel.submitPen(pen.copy(x = 51), generation)).isTrue()
                val hover = pen.copy(x = 52, tip = false, pressure = 0)
                assertThat(UibcTouchChannel.submitPen(hover, generation)).isTrue()
                UibcTouchChannel.releaseCovered(setOf(first.id), releasePen = false, generation = generation)
                assertThat(UibcTouchChannel.submit(listOf(second), generation)).isTrue()
                if (disable) UibcTouchChannel.setEnabled(false)
                UibcTouchChannel.setHidDevices(null, setOf(keyboard))
                assertThat(UibcTouchChannel.inputGeneration()).isGreaterThan(generation)
                while (writes.isNotEmpty()) writes.remove().run()

                assertTouchReport(input, listOf(first.copy(x = 11, tip = false)))
                assertTouchReport(input, listOf(second.copy(tip = false)))
                assertThat(readPacket(input)).isEqualTo(
                    UibcPackets.hidcPacket(touch, 0, UibcPackets.penReport(hover.copy(inRange = false))),
                )
                if (disable) {
                    assertThat(UibcTouchChannel.canForwardInput(keyboard)).isFalse()
                } else {
                    assertThat(readPacket(input)).isEqualTo(UibcPackets.hidcPacket(keyboard, 1, UibcPackets.keyboardDescriptor()))
                    assertThat(readPacket(input)).isEqualTo(UibcPackets.hidcPacket(keyboard, 0, UibcPackets.keyboardReport(emptySet())))
                }
                socket.soTimeout = 200
                assertNoDataWithinTimeout(socket)
            }
        }
    }

    /** Binds only a numeric IPv4 loopback address and an ephemeral fixture-owned port. */
    private fun loopbackServer(): ServerSocket =
        ServerSocket(0, 0, InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1)))

    /** Compares every HIDC byte with the builders using the group's transmitted scan time. */
    private fun assertTypeTwoContactGroup(input: DataInputStream, contacts: List<UibcContact>) {
        val packets = List(UibcPackets.MAX_CONTACTS) { readPacket(input) }
        val scanTime = (packets[0][16].toInt() and 0xFF) or ((packets[0][17].toInt() and 0xFF) shl 8)
        val expected = UibcPackets.touchReports(contacts, UibcPackets.HID_SINGLE_TOUCH, scanTime).map {
            UibcPackets.hidcPacket(UibcPackets.HID_SINGLE_TOUCH, UibcPackets.USAGE_INPUT_REPORT, it)
        }
        // Literal type-2 framing: 9-byte HIDC header "00 01 00 14 01 02 00 00 0A",
        // 11-byte report body, and zero pad byte 19 for the 20-byte frame.
        val first = packets[0]
        val header = byteArrayOf(0x00, 0x01, 0x00, 0x14, 0x01, 0x02, 0x00, 0x00, 0x0A.toByte())
        assertThat(first.size).isEqualTo(20)
        assertThat(first.copyOfRange(0, 9)).isEqualTo(header)
        assertThat(first.size).isEqualTo(expected[0].size)
        assertThat(first[19]).isEqualTo(0)
        assertThat(packets.flatMap { it.toList() }).isEqualTo(expected.flatMap { it.toList() })
    }

    /** Checks each independent touch report using the transmitted frame timestamp. */
    private fun assertTypeTwoTouchReports(input: DataInputStream, contacts: List<UibcContact>) {
        repeat(UibcPackets.MAX_CONTACTS) { slot ->
            val packet = readPacket(input)
            val scanTime = (packet[16].toInt() and 0xFF) or ((packet[17].toInt() and 0xFF) shl 8)
            val expected = UibcPackets.touchReport(contacts.filter { it.id == slot }.map { it.copy(id = 0) }, 1, scanTime)
                .apply { this[0] = (slot + 1).toByte() }
            assertThat(packet).isEqualTo(UibcPackets.hidcPacket(UibcPackets.HID_SINGLE_TOUCH, UibcPackets.USAGE_INPUT_REPORT, expected))
        }
    }

    /** Checks pen framing and the report ID reserved after all finger IDs. */
    private fun assertTypeTwoPenReport(input: DataInputStream, pen: UibcPenContact) {
        assertThat(readPacket(input)).isEqualTo(
            UibcPackets.hidcPacket(
                UibcPackets.HID_SINGLE_TOUCH, UibcPackets.USAGE_INPUT_REPORT,
                UibcPackets.penReport(pen, UibcPackets.HID_SINGLE_TOUCH),
            ),
        )
    }

    private fun assertNoDataWithinTimeout(socket: Socket) {
        try {
            val read = socket.getInputStream().read()
            if (read == -1) {
                throw AssertionError("channel closed the TCP socket")
            }
            throw AssertionError("unexpected UIBC byte written: $read")
        } catch (_: SocketTimeoutException) {
        }
    }

    private fun assertTouchReport(
        input: DataInputStream,
        contacts: List<UibcContact>,
        maxContacts: Int = UibcPackets.maxContacts(UibcPackets.HID_MULTI_TOUCH),
        hidType: Int = UibcPackets.HID_MULTI_TOUCH,
    ) {
        val packet = readPacket(input)
        val scanTimeOffset = 9 + 1 + maxContacts * 6
        val scanTime = (packet[scanTimeOffset].toInt() and 0xFF) or
                ((packet[scanTimeOffset + 1].toInt() and 0xFF) shl 8)
        assertThat(packet).isEqualTo(
            UibcPackets.hidcPacket(
                hidType,
                UibcPackets.USAGE_INPUT_REPORT,
                UibcPackets.touchReport(contacts, maxContacts, scanTime),
            ),
        )
    }

    private fun readPacket(input: DataInputStream): ByteArray {
        val header = ByteArray(4)
        input.readFully(header)
        val size = ((header[2].toInt() and 0xFF) shl 8) or (header[3].toInt() and 0xFF)
        val packet = ByteArray(size)
        header.copyInto(packet)
        input.readFully(packet, 4, size - 4)
        return packet
    }
}
