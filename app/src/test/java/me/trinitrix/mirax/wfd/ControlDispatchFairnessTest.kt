package me.trinitrix.mirax.wfd

import android.net.LocalSocket
import android.net.LocalSocketAddress
import com.google.common.truth.Truth.assertThat
import me.trinitrix.mirax.session.VideoMode
import me.trinitrix.mirax.session.WfdAdvertiseCommand
import me.trinitrix.mirax.session.WfdOwner
import org.junit.After
import org.junit.Before
import org.junit.Test
import java.io.InputStream
import java.io.OutputStream
import java.io.Reader
import java.net.SocketTimeoutException
import java.nio.charset.StandardCharsets
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * PLY-015: bounded control service and owner wait.
 *
 * The pump must service expired exchanges and payable control after a bounded
 * inbound message batch and on every read-timeout event, without waiting for
 * an idle socket, and must poll the owner only after that control work and at
 * most at the existing timeout cadence. Every fixture budget is finite; no
 * assertion claims a device latency or a source-speed improvement.
 */
class ControlDispatchFairnessTest {
    private val sink = SinkConnectionController
    private val oldBinder = sink.bindRtspSocket
    private val oldReporter = sink.bindingReporter
    private val oldOwnerGroup = sink.ownerGroupState
    private val oldSessionClock = sink.rtspSessionClockMs
    private val oldPumpClock = sink.pumpElapsedMs
    private var gen = sink.transportLifetime.currentGeneration
    private val command = WfdAdvertiseCommand(
        owner = WfdOwner.HELPER,
        broadcastName = "Mirax dispatch fairness",
        modes = setOf(VideoMode(1920, 1080, 60)),
    )

    @Before
    fun prepareGeneration() {
        sink.bindingReporter = {}
        sink.bindRtspSocket = { (it as BindingTcpFixture).platform.bind() }
        sink.transportLifetime.cancel {}
        gen = sink.transportLifetime.beginGeneration()
    }

    @After
    fun restoreOperations() {
        sink.transportLifetime.cancel {}
        sink.bindRtspSocket = oldBinder
        sink.bindingReporter = oldReporter
        sink.ownerGroupState = oldOwnerGroup
        sink.rtspSessionClockMs = oldSessionClock
        sink.pumpElapsedMs = oldPumpClock
    }

    /**
     * Continuous inbound, no idle socket: one SETUP trigger is left unanswered
     * and its exchange deadline passes while 200 more messages keep arriving.
     * The old pump checked the deadline only in the read-timeout branch, so it
     * drained the whole script first.
     */
    @Test
    fun continuousInbound_servicesExpiredExchangeWithoutIdleSocket() {
        var now = 0L
        var ownerPolls = 0
        sink.rtspSessionClockMs = { now }
        sink.pumpElapsedMs = { now }
        sink.ownerGroupState = {
            ownerPolls++
            "UP 192.0.2.1"
        }
        val socket = tcp()
        val entries = mutableListOf(utf8(setupTrigger(1)))
        repeat(200) { entries.add(utf8(getParameter(it + 2))) }
        val stream = ScriptedInbound(entries, onData = { now += 5_000L })
        socket.input = stream

        serveAttempt(socket)

        assertThat(stream.consumed).isAtMost(8)
        assertThat(replies(socket)).isAtMost(8)
        // The tick that sees the deadline breaks before polling the owner.
        assertThat(ownerPolls).isAtMost(1)
    }

    /**
     * Read-timeout path: expiry and control must be serviced before the owner
     * poll in the same tick. The old order polled the owner first.
     */
    @Test
    fun readTimeoutPath_servicesExpiredExchangeBeforeOwnerPoll() {
        var now = 0L
        var ownerPolls = 0
        sink.rtspSessionClockMs = { now }
        sink.pumpElapsedMs = { now }
        sink.ownerGroupState = {
            ownerPolls++
            "UP 192.0.2.1"
        }
        val socket = tcp()
        socket.input = ScriptedInbound(
            listOf(utf8(setupTrigger(1)), TIMEOUT),
            onTimeout = { now += 5_000L },
        )

        serveAttempt(socket)

        assertThat(ownerPolls).isEqualTo(0)
        assertThat(replies(socket)).isEqualTo(1)
    }

    /** Buffered messages keep being serviced: no extra drops, no reordering. */
    @Test
    fun bufferedMessages_areServicedInOrderWithoutExtraDrops() {
        sink.rtspSessionClockMs = { 0L }
        sink.pumpElapsedMs = { 0L }
        sink.ownerGroupState = { "UP 192.0.2.1" }
        val socket = tcp()
        val entries = mutableListOf<ByteArray>()
        repeat(20) { entries.add(utf8(getParameter(it + 1))) }
        socket.input = ScriptedInbound(entries)

        serveAttempt(socket)

        val replyCseqs = replyCseqs(socket)
        assertThat(replyCseqs).hasSize(20)
        assertThat(replyCseqs).isInOrder()
    }

    /** No arbitrary poll-rate increase: owner polls stay at the timeout cadence. */
    @Test
    fun ownerPollNeverExceedsExistingTimeoutCadence() {
        var now = 0L
        var ownerPolls = 0
        sink.rtspSessionClockMs = { now }
        sink.pumpElapsedMs = { now }
        sink.ownerGroupState = {
            ownerPolls++
            "UP 192.0.2.1"
        }
        val socket = tcp()
        val entries = mutableListOf<ByteArray>()
        repeat(100) { entries.add(utf8(getParameter(it + 1))) }
        socket.input = ScriptedInbound(entries, onData = { now += 10L })

        serveAttempt(socket)

        // 100 reads advance 10 ms each: 1000 ms / 50 ms cadence, plus the first tick.
        assertThat(ownerPolls).isAtMost(21)
        assertThat(ownerPolls).isAtLeast(1)
    }

    /** A stale owner answer must not break the replacement connection. */
    @Test
    fun staleOwnerAnswerCannotAffectReplacementConnection() {
        var now = 0L
        var ownerPolls = 0
        sink.rtspSessionClockMs = { now }
        sink.pumpElapsedMs = { now }
        sink.ownerGroupState = {
            ownerPolls++
            if (ownerPolls == 1) "DOWN" else "UP 192.0.2.1"
        }

        val first = tcp()
        first.input = ScriptedInbound(
            listOf(utf8(getParameter(1)), TIMEOUT),
            onTimeout = { now += 50L },
        )
        serveAttempt(first)
        assertThat(first.closed).isTrue()

        gen = sink.transportLifetime.beginGeneration()
        val second = tcp()
        val replacements = mutableListOf<ByteArray>()
        repeat(3) { replacements.add(utf8(getParameter(it + 1))) }
        second.input = ScriptedInbound(replacements)
        assertThat(sink.dialAttempt("192.0.2.1", gen, 1, second)).isSameInstanceAs(second)
        sink.serve(second, command, gen, null)

        assertThat(replyCseqs(second)).hasSize(3)
    }

    /**
     * Stale owner completion must not clear the replacement pump output.
     * Old serve parks synchronously inside the first owner poll; the
     * replacement dial+serve publishes [SinkConnectionController.playOutput]
     * while old is still parked, then old resumes with its late UP reply and
     * exits on the next tick. Only the old finally is expected RED: the exact
     * replacement output must remain published after old cleanup.
     */
    @Test
    fun lateOwnerReplyAfterReplacementDoesNotClearPlayOutput() {
        var now = 0L
        sink.rtspSessionClockMs = { now }
        sink.pumpElapsedMs = { now }
        var ownerPolls = 0
        val oldEnteredOwner = CountDownLatch(1)
        val releaseOldOwner = CountDownLatch(1)
        val replacementEnteredRead = CountDownLatch(1)
        val releaseReplacementEof = CountDownLatch(1)
        sink.ownerGroupState = {
            ownerPolls++
            if (ownerPolls == 1) {
                oldEnteredOwner.countDown()
                check(releaseOldOwner.await(5, TimeUnit.SECONDS)) { "old owner poll did not release" }
            }
            "UP 192.0.2.1"
        }
        var oldWorker: Thread? = null
        var replacementWorker: Thread? = null
        val oldDone = CountDownLatch(1)
        val replacementDone = CountDownLatch(1)
        try {
            val old = tcp()
            old.input = ScriptedInbound(
                listOf(TIMEOUT),
                onTimeout = { now += 50L },
            )
            assertThat(sink.dialAttempt("192.0.2.1", gen, 1, old)).isSameInstanceAs(old)
            oldWorker = Thread({
                try {
                    sink.serve(old, command, gen, null)
                } finally {
                    oldDone.countDown()
                }
            }, "mirax-stale-owner-old").apply { isDaemon = true; start() }
            check(oldEnteredOwner.await(10, TimeUnit.SECONDS)) { "old serve did not reach owner poll" }

            sink.transportLifetime.cancel {}
            val replacementGen = sink.transportLifetime.beginGeneration()
            val replacement = tcp()
            val replacementOutput: OutputStream = replacement.getOutputStream()
            replacement.input = object : InputStream() {
                override fun read(): Int {
                    val one = ByteArray(1)
                    return read(one, 0, 1)
                }

                override fun read(buf: ByteArray, off: Int, len: Int): Int {
                    if (currentPlayOutput() === replacementOutput) {
                        replacementEnteredRead.countDown()
                    }
                    releaseReplacementEof.await(10, TimeUnit.SECONDS)
                    return -1
                }
            }
            assertThat(sink.dialAttempt("192.0.2.1", replacementGen, 1, replacement)).isSameInstanceAs(replacement)
            replacementWorker = Thread({
                try {
                    sink.serve(replacement, command, replacementGen, null)
                } finally {
                    replacementDone.countDown()
                }
            }, "mirax-stale-owner-replacement").apply { isDaemon = true; start() }
            check(replacementEnteredRead.await(10, TimeUnit.SECONDS)) { "replacement serve did not park after publication" }
            assertThat(currentPlayOutput()).isSameInstanceAs(replacementOutput)
            releaseOldOwner.countDown()
            check(oldDone.await(5, TimeUnit.SECONDS)) { "old serve did not finish" }
            assertThat(currentPlayOutput()).isSameInstanceAs(replacementOutput)
        } finally {
            releaseOldOwner.countDown()
            releaseReplacementEof.countDown()
            oldWorker?.join(5_000)
            replacementWorker?.join(5_000)
        }
    }

    /** A blocked helper connection must not bypass the total request budget. */
    @Test
    fun helperBlockedConnect_exitsWithinRequestDeadline() {
        val connectEntered = CountDownLatch(1)
        val releaseConnect = CountDownLatch(1)
        val callerDone = CountDownLatch(1)
        val result = AtomicReference<String?>()
        val failure = AtomicReference<Throwable>()
        val connectTimeout = AtomicInteger()
        val socket = object : LocalSocket() {
            private var allocated = false
            private var closed = false

            override fun getOutputStream(): OutputStream {
                allocated = true
                return object : OutputStream() {
                    override fun write(value: Int): Unit = throw AssertionError("native write forbidden")
                    override fun write(buffer: ByteArray, offset: Int, length: Int): Unit =
                        throw AssertionError("native write forbidden")
                    override fun flush(): Unit = throw AssertionError("flush forbidden")
                }
            }

            override fun setSoTimeout(timeout: Int) {
                check(allocated) { "setSoTimeout preceded descriptor allocation" }
                connectTimeout.set(timeout)
            }

            override fun connect(address: LocalSocketAddress?) {
                connectEntered.countDown()
                val installed = connectTimeout.get()
                assertThat(installed).isGreaterThan(0)
                assertThat(installed).isAtMost(250)
                releaseConnect.await(installed.toLong(), TimeUnit.MILLISECONDS)
                throw SocketTimeoutException("fixture connect timeout")
            }

            override fun close() {
                closed = true
            }

            fun isClosedForTest(): Boolean = closed
        }
        var worker: Thread? = null
        // Test-only scheduling allowance; this is not a measured latency guarantee.
        val testWatchdogMs = 1_500L
        try {
            worker = Thread({
                try {
                    result.set(
                        WfdOwnerBridge.exchangeHelper(
                            "GROUP",
                            readAll = false,
                            socketFactory = { socket },
                        ),
                    )
                } catch (error: Throwable) {
                    failure.set(error)
                } finally {
                    callerDone.countDown()
                }
            }, "mirax-helper-blocked-connect").apply { isDaemon = true; start() }
            check(connectEntered.await(5, TimeUnit.SECONDS)) {
                "helper exchange did not enter connect"
            }
            assertThat(callerDone.await(testWatchdogMs, TimeUnit.MILLISECONDS)).isTrue()
            assertThat(failure.get()).isNull()
            assertThat(result.get()).isNull()
            assertThat(releaseConnect.count).isEqualTo(1L)
            assertThat(socket.isClosedForTest()).isTrue()
        } finally {
            releaseConnect.countDown()
            worker?.join(5_000)
            assertThat(worker?.isAlive).isNotEqualTo(true)
        }
    }

    /** The real helper request must exit even when one logical socket read never returns. */
    @Test(timeout = 10_000)
    fun helperSingleLineRequest_withNeverReturningReadExitsAndCloses() {
        val scenario = HelperBlockedReply(readAll = false)
        val result = WfdOwnerBridge.exchangeHelper(
            "GROUP",
            readAll = false,
            socketFactory = scenario.socketFactory(),
            requestClockNanos = scenario.requestClock(),
            descriptorWriter = scenario.descriptorWriter(),
        )

        assertThat(result).isNull()
        assertThat(scenario.readCalls).isEqualTo(1)
        assertThat(scenario.timeouts).containsExactly(250, 250, 250).inOrder()
        assertThat(scenario.closed).isTrue()
        assertThat(scenario.writeCalls).isAtLeast(1)
        assertThat(scenario.requestNanosCalls).isAtLeast(1)
    }

    /** The real multi-line request must exit even when one logical socket read never returns. */
    @Test(timeout = 10_000)
    fun helperMultilineRequest_withNeverReturningReadExitsAndCloses() {
        val scenario = HelperBlockedReply(readAll = true)
        val result = WfdOwnerBridge.exchangeHelper(
            "WM_SIZE",
            readAll = true,
            socketFactory = scenario.socketFactory(),
            requestClockNanos = scenario.requestClock(),
            descriptorWriter = scenario.descriptorWriter(),
        )

        assertThat(result).isNull()
        assertThat(scenario.readCalls).isEqualTo(1)
        assertThat(scenario.timeouts).containsExactly(250, 250, 250).inOrder()
        assertThat(scenario.closed).isTrue()
        assertThat(scenario.writeCalls).isAtLeast(1)
        assertThat(scenario.requestNanosCalls).isAtLeast(1)
    }

    private fun currentPlayOutput(): OutputStream? {
        val field = SinkConnectionController::class.java.getDeclaredField("playOutput").apply { isAccessible = true }
        @Suppress("UNCHECKED_CAST")
        return (field.get(sink) as AtomicReference<OutputStream?>).get()
    }

    /** Helper that never replies: bounded exit, no permanently blocked caller. */
    @Test
    fun helperWithoutReply_exitsWithinReplyDeadline() {
        var now = 0L
        val reader = DeadlineReader(payload = "WM_SIZE 1920x1200 60Hz", charsPerRead = 0, advance = { now += 300L })

        val reply = WfdOwnerBridge.readHelperReply(reader) { now }

        assertThat(reply).isNull()
        assertThat(reader.reads).isAtMost(5)
    }

    /** Helper that keeps dripping a partial reply: bounded exit, never "complete". */
    @Test
    fun helperPartialReply_exitsWithinReplyDeadline() {
        var now = 0L
        val reader = DeadlineReader(payload = "WM_SIZE 1920x1200 60Hz", charsPerRead = 4, advance = { now += 300L })

        val reply = WfdOwnerBridge.readHelperReply(reader) { now }

        assertThat(reply).isNull()
        assertThat(reader.reads).isAtMost(5)
    }

    /** Reject a single-line GROUP reply completed after the reply deadline. */
    @Test
    fun helperGroupSingleLineReplyAfterDeadline_isRejected() {
        var now = 0L
        val reader = DeadlineReader(payload = "owner reply\n", charsPerRead = 2, advance = { now += 200L })

        val reply = WfdOwnerBridge.readHelperReply(reader, readAll = false) { now }

        assertThat(reply).isNull()
    }

    /** Preserve the first line and EOF behavior for timely GROUP replies. */
    @Test
    fun helperGroupTimelySingleLineReply_preservesTerminatorsAndEof() {
        val cases = listOf(
            "owner\rignored" to "owner",
            "owner\nignored" to "owner",
            "owner\r\nignored" to "owner",
            "owner" to "owner",
            "" to null,
        )
        for ((payload, expected) in cases) {
            var now = 0L
            val reader = DeadlineReader(payload, charsPerRead = 2, advance = { now += 10L })
            val reply = WfdOwnerBridge.readHelperReply(reader, readAll = false) { now }
            assertThat(reply).isEqualTo(expected)
        }
    }

    /** A complete helper reply still returns its text. */
    @Test
    fun helperCompleteReply_returnsText() {
        val reader = DeadlineReader(payload = "WM_SIZE 1920x1200 60Hz", charsPerRead = 4, advance = {})

        val reply = WfdOwnerBridge.readHelperReply(reader) { 0L }

        assertThat(reply).isEqualTo("WM_SIZE 1920x1200 60Hz")
    }

    @Test
    fun lateOwnerDownAfterSameWorkerHandoff_keepsServingNextCseq() {
        val previousOwner = WfdOwnerBridge.replaceOwner(WfdOwner.HELPER)
        val ownerReplies = mutableListOf<String?>()
        val socket = tcp()
        try {
            var now = 0L
            sink.rtspSessionClockMs = { now }
            sink.pumpElapsedMs = { now }
            sink.ownerGroupState = {
                assertThat(sink.transportLifetime.currentGeneration).isEqualTo(gen)
                assertThat(sink.handoffRtsp(socket, gen)).isTrue()
                WfdOwnerBridge.replaceOwner(WfdOwner.SHIZUKU)
                WfdOwnerBridge.replaceOwner(WfdOwner.HELPER)
                ownerReplies.add("DOWN")
                "DOWN"
            }
            socket.input = ScriptedInbound(
                listOf(utf8(getParameter(1)), TIMEOUT, utf8(getParameter(2))),
                onTimeout = { now += 50L },
            )

            serveAttempt(socket)

            assertThat(sink.transportLifetime.currentGeneration).isEqualTo(gen)
            assertThat(ownerReplies).containsExactly("DOWN")
            assertThat(replyCseqs(socket)).containsExactly(1, 2).inOrder()
            assertThat(socket.closes).isEqualTo(1)
        } finally {
            WfdOwnerBridge.replaceOwner(previousOwner)
        }
    }

    @Test
    fun currentOwnerDownOrNull_stopsBeforeNextCseq() {
        for (ownerState in listOf("DOWN", null)) {
            var now = 0L
            val ownerReplies = mutableListOf<String?>()
            sink.rtspSessionClockMs = { now }
            sink.pumpElapsedMs = { now }
            sink.ownerGroupState = {
                ownerReplies.add(ownerState)
                ownerState
            }
            gen = sink.transportLifetime.beginGeneration()
            val socket = tcp()
            socket.input = ScriptedInbound(
                listOf(utf8(getParameter(1)), TIMEOUT, utf8(getParameter(2))),
                onTimeout = { now += 50L },
            )

            serveAttempt(socket)

            assertThat(sink.transportLifetime.currentGeneration).isEqualTo(gen)
            assertThat(ownerReplies).containsExactly(ownerState)
            assertThat(replyCseqs(socket)).containsExactly(1)
            assertThat(socket.closes).isEqualTo(1)
        }
    }

    private fun serveAttempt(socket: BindingTcpFixture) = run {
        assertThat(sink.dialAttempt("192.0.2.1", gen, 1, socket)).isSameInstanceAs(socket)
        sink.serve(socket, command, gen, null)
    }

    private fun tcp(): BindingTcpFixture =
        BindingTcpFixture(BindingPlatformFixture.unknown().apply { isTcp = true })

    private fun utf8(text: String): ByteArray = text.toByteArray(StandardCharsets.US_ASCII)

    private fun replies(socket: BindingTcpFixture): Int =
        Regex("RTSP/1.0 200 OK").findAll(wire(socket)).count()

    /** CSeq of every reply block, in wire order (outgoing sink requests excluded). */
    private fun replyCseqs(socket: BindingTcpFixture): List<Int> =
        Regex("RTSP/1.0 200 OK\\r\\nCSeq: [0-9]+")
            .findAll(wire(socket))
            .map { it.value.substringAfter("CSeq: ").trim().toInt() }
            .toList()

    private fun wire(socket: BindingTcpFixture): String =
        socket.output.toString(StandardCharsets.US_ASCII.name())

    /**
     * Inbound GET_PARAMETER: reply only. Inbound OPTIONS would make the sink send
     * its own OPTIONS request and refresh the single transaction slot, which
     * would hide the starvation this ticket fixes.
     */
    private fun getParameter(cseq: Int): String {
        val body = "wfd_video_formats\r\n"
        return "GET_PARAMETER rtsp://localhost/wfd1.0 RTSP/1.0\r\n" +
            "CSeq: $cseq\r\n" +
            "Content-Type: text/parameters\r\n" +
            "Content-Length: ${body.toByteArray(StandardCharsets.US_ASCII).size}\r\n\r\n" +
            body
    }

    /** SET_PARAMETER that makes the sink send SETUP: one outstanding transaction. */
    private fun setupTrigger(cseq: Int): String {
        val body = "wfd_trigger_method: SETUP\r\n"
        return "SET_PARAMETER rtsp://localhost/wfd1.0 RTSP/1.0\r\n" +
            "CSeq: $cseq\r\n" +
            "Content-Type: text/parameters\r\n" +
            "Content-Length: ${body.toByteArray(StandardCharsets.US_ASCII).size}\r\n\r\n" +
            body
    }

    /** Finite inbound script: data entries, [TIMEOUT] markers, then EOF. */
    private class ScriptedInbound(
        private val entries: List<ByteArray>,
        private val onData: () -> Unit = {},
        private val onTimeout: () -> Unit = {},
    ) : InputStream() {
        var consumed = 0
            private set
        var timeouts = 0
            private set

        override fun read(): Int = throw SocketTimeoutException("scripted timeout")

        override fun read(buf: ByteArray, off: Int, len: Int): Int {
            val entry = entries.getOrNull(consumed) ?: return -1
            consumed++
            if (entry === TIMEOUT) {
                timeouts++
                onTimeout()
                throw SocketTimeoutException("scripted timeout")
            }
            onData()
            val take = minOf(entry.size, len)
            System.arraycopy(entry, 0, buf, off, take)
            return take
        }
    }

    /**
     * Helper reply stand-in: returns [charsPerRead] chars per read and advances
     * the fake clock before answering. `charsPerRead = 0` models a helper that
     * sends nothing and only times out; a finite payload models a complete reply.
     */
    private class DeadlineReader(
        private val payload: String,
        private val charsPerRead: Int,
        private val advance: () -> Unit,
    ) : Reader() {
        var reads = 0
            private set
        private var offset = 0

        override fun close() {}

        override fun read(cbuf: CharArray, off: Int, len: Int): Int {
            advance()
            if (offset >= payload.length) {
                return -1
            }
            if (charsPerRead <= 0) {
                throw SocketTimeoutException("scripted helper timeout")
            }
            reads++
            val take = minOf(charsPerRead, len, payload.length - offset)
            payload.toCharArray(cbuf, off, offset, offset + take)
            offset += take
            return take
        }
    }

    /** One socket read consumes its configured wait; the request clock advances without real sleeps. */
    private class HelperBlockedReply(readAll: Boolean) {
        var requestNanosCalls = 0
            private set
        private var nowNanos = 0L
        val timeouts = mutableListOf<Int>()
        var readCalls = 0
            private set
        var writeCalls = 0
            private set
        var closed = false
            private set
        val socket = object : LocalSocket() {
            override fun getOutputStream(): OutputStream = object : OutputStream() {
                override fun write(value: Int): Unit = throw AssertionError("native write forbidden")
                override fun write(buffer: ByteArray, offset: Int, length: Int): Unit =
                    throw AssertionError("native write forbidden")
            }

            override fun getInputStream(): InputStream = object : InputStream() {
                override fun read(): Int {
                    readCalls++
                    nowNanos += TimeUnit.MILLISECONDS.toNanos(1_000L)
                    throw SocketTimeoutException("fixture read timeout")
                }

                override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
                    readCalls++
                    nowNanos += TimeUnit.MILLISECONDS.toNanos(1_000L)
                    throw SocketTimeoutException("fixture read timeout")
                }
            }

            override fun getFileDescriptor(): java.io.FileDescriptor = java.io.FileDescriptor()

            override fun setSoTimeout(timeout: Int) {
                timeouts.add(timeout)
            }

            override fun connect(address: LocalSocketAddress?) {
                check(timeouts.isNotEmpty()) { "connect preceded send timeout" }
            }

            override fun close() {
                closed = true
            }
        }

        fun socketFactory(): () -> LocalSocket = { socket }

        fun descriptorWriter(): (java.io.FileDescriptor, ByteArray, Int, Int) -> Int = { _, _, _, len ->
            writeCalls++
            len
        }

        fun requestClock(): () -> Long = {
            requestNanosCalls++
            nowNanos
        }
    }

    private companion object {
        val TIMEOUT = ByteArray(0)
    }
}
