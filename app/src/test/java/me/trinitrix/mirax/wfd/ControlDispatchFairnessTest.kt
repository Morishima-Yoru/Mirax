package me.trinitrix.mirax.wfd

import com.google.common.truth.Truth.assertThat
import me.trinitrix.mirax.session.VideoMode
import me.trinitrix.mirax.session.WfdAdvertiseCommand
import me.trinitrix.mirax.session.WfdOwner
import org.junit.After
import org.junit.Before
import org.junit.Test
import java.io.InputStream
import java.io.Reader
import java.net.SocketTimeoutException
import java.nio.charset.StandardCharsets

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

    /** A complete helper reply still returns its text. */
    @Test
    fun helperCompleteReply_returnsText() {
        val reader = DeadlineReader(payload = "WM_SIZE 1920x1200 60Hz", charsPerRead = 4, advance = {})

        val reply = WfdOwnerBridge.readHelperReply(reader) { 0L }

        assertThat(reply).isEqualTo("WM_SIZE 1920x1200 60Hz")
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

    private companion object {
        val TIMEOUT = ByteArray(0)
    }
}
