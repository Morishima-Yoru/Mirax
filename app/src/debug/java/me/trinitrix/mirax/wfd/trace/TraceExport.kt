package me.trinitrix.mirax.wfd.trace

import android.util.Log
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.io.IOException
import java.net.InetSocketAddress
import java.nio.ByteBuffer
import java.nio.channels.SelectionKey
import java.nio.channels.Selector
import java.nio.channels.SocketChannel
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import java.util.zip.CRC32

/** Bounded debug-only numeric stream; one export per process at a time. */
object TraceExport {
    private const val TAG = "TraceExport"
    private const val PORT = 38479
    private const val RECORD = 1
    private const val FIN = 2
    private val guard: Any = Any()
    private var active: ExportRun? = null

    /** Starts only for an armed owner and a host-generated 128-bit hex token. */
    @JvmStatic
    fun begin(sessionId: Long, generation: Long, token: String): Boolean {
        val key = decodeToken(token) ?: return false
        synchronized(guard) {
            if (active != null || !TraceBridge.recorder.beginExport(sessionId, generation)) {
                return false
            }
            val run = ExportRun(sessionId, generation)
            active = run
            Thread({
                try {
                    SocketTraceTransport.connect(PORT).use { transport ->
                        if (!stream(TraceBridge.recorder, run, key, transport)) {
                            Log.e(TAG, "Trace export incomplete")
                        }
                    }
                } catch (error: Exception) {
                    Log.e(TAG, "Trace export incomplete", error)
                } finally {
                    TraceBridge.recorder.disableIfOwned(sessionId, generation)
                    TraceBridge.recorder.endExport(sessionId, generation)
                    synchronized(guard) {
                        if (active === run) active = null
                    }
                }
            }, "mirax-trace-export").start()
            return true
        }
    }

    /** Signals an owner-checked end; the worker drains before clean FIN. */
    internal fun ended(sessionId: Long, generation: Long) {
        synchronized(guard) {
            active?.takeIf { it.sessionId == sessionId && it.generation == generation }?.finished = true
        }
    }

    /** Testable protocol over a fake transport; never call on a receiver callback. */
    internal fun stream(
        recorder: ReceiverTraceRecorder,
        run: ExportRun,
        key: ByteArray,
        transport: TraceTransport,
    ): Boolean {
        val challenge = ByteArray(16)
        SecureRandom().nextBytes(challenge)
        transport.write(challenge)
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(key, "HmacSHA256"))
        val expected = transport.readFully(32)
        if (!MessageDigest.isEqual(mac.doFinal(challenge), expected)) {
            return false
        }
        val header = ByteArrayOutputStream().also { bytes ->
            DataOutputStream(bytes).use { output ->
                output.writeBytes("MXTR")
                output.writeInt(2)
                output.writeLong(run.sessionId)
                output.writeLong(run.generation)
            }
        }.toByteArray()
        transport.write(withCrc(header))
        var ordinal = 0L
        while (true) {
            val batch = recorder.drainExport(run.sessionId, run.generation) ?: return false
            if (batch.droppedCount != 0L || batch.firstOrdinal != ordinal ||
                batch.nextOrdinal != ordinal + batch.events.size
            ) return false
            for (event in batch.events) {
                if (event.sessionId != run.sessionId || event.generation != run.generation) {
                    return false
                }
                val bytes = ByteArrayOutputStream()
                DataOutputStream(bytes).use { output ->
                    output.writeByte(RECORD)
                    output.writeLong(ordinal++)
                    output.writeLong(event.sessionId)
                    output.writeLong(event.generation)
                    output.writeLong(event.stage.ordinal.toLong())
                    output.writeLong(event.reason.ordinal.toLong())
                    output.writeLong(event.monoNanos)
                    output.writeLong(event.pesSequence)
                    output.writeLong(event.rtpSequence.toLong())
                    output.writeLong(event.outputPtsUs ?: -1L)
                    output.writeLong(event.queueDepth.toLong())
                    output.writeLong(event.rtpTimestamp)
                    output.writeLong(event.packetBytes.toLong())
                    output.writeLong(event.sourcePts90k ?: -1L)
                    output.writeLong(event.firstRtpSequence.toLong())
                    output.writeLong(event.lastRtpSequence.toLong())
                    output.writeLong(event.queueAgeNanos)
                    output.writeLong(event.inputPtsUs ?: -1L)
                    output.writeLong(event.codecGeneration)
                    output.writeLong(event.bufferFlags.toLong())
                    output.writeLong(event.bufferSize.toLong())
                    output.writeLong(if (event.renderRequested) 1L else 0L)
                    output.writeLong(event.pesHealthFlags.toLong())
                }
                transport.write(withCrc(bytes.toByteArray()))
            }
            if (run.finished && !batch.enabled) {
                val bytes = ByteArrayOutputStream()
                DataOutputStream(bytes).use { output ->
                    output.writeByte(FIN)
                    output.writeLong(ordinal)
                    output.writeLong(batch.droppedCount)
                }
                transport.write(withCrc(bytes.toByteArray()))
                return true
            }
            if (!batch.enabled && !run.finished) {
                Thread.sleep(10L)
                if (!run.finished) return false
            }
            if (batch.events.isEmpty()) {
                Thread.sleep(10L)
                continue
            }
        }
    }

    private fun withCrc(bytes: ByteArray): ByteArray {
        val crc = CRC32().apply { update(bytes) }
        return bytes + ByteBuffer.allocate(4).putInt(crc.value.toInt()).array()
    }

    private fun decodeToken(value: String): ByteArray? {
        if (value.length != 32 || !value.all { it in '0'..'9' || it in 'a'..'f' }) return null
        return ByteArray(16) { index -> value.substring(index * 2, index * 2 + 2).toInt(16).toByte() }
    }
}

/** Export owner lifetime, distinct from recorder session lifetime. */
internal class ExportRun(val sessionId: Long, val generation: Long) {
    @Volatile var finished: Boolean = false
}

/** Deadline-bounded transport seam for offline fake-host tests. */
internal interface TraceTransport {
    fun readFully(count: Int): ByteArray
    fun write(bytes: ByteArray)
}

/** Nonblocking loopback channel with finite connect, read, and write deadlines. */
internal class SocketTraceTransport private constructor(
    private val channel: SocketChannel,
    private val selector: Selector,
) : TraceTransport, AutoCloseable {
    companion object {
        fun connect(port: Int): SocketTraceTransport {
            val channel = SocketChannel.open()
            val selector = Selector.open()
            try {
                channel.configureBlocking(false)
                val connected = channel.connect(InetSocketAddress("127.0.0.1", port))
                val transport = SocketTraceTransport(channel, selector)
                if (!connected) {
                    transport.await(SelectionKey.OP_CONNECT)
                    if (!channel.finishConnect()) throw IOException("trace connect incomplete")
                }
                return transport
            } catch (error: Exception) {
                channel.close()
                selector.close()
                throw error
            }
        }
    }

    override fun write(bytes: ByteArray) {
        val buffer = ByteBuffer.wrap(bytes)
        val deadline = System.nanoTime() + 2_000_000_000L
        while (buffer.hasRemaining()) {
            if (channel.write(buffer) == 0) await(SelectionKey.OP_WRITE, deadline)
        }
    }

    override fun readFully(count: Int): ByteArray {
        val buffer = ByteBuffer.allocate(count)
        val deadline = System.nanoTime() + 2_000_000_000L
        while (buffer.hasRemaining()) {
            when (channel.read(buffer)) {
                -1 -> throw IOException("trace host closed")
                0 -> await(SelectionKey.OP_READ, deadline)
            }
        }
        return buffer.array()
    }

    private fun await(operation: Int, deadline: Long = System.nanoTime() + 2_000_000_000L) {
        val remaining = (deadline - System.nanoTime()) / 1_000_000L
        if (remaining <= 0 || channel.register(selector, operation).let {
                selector.select(remaining.coerceAtLeast(1L)) == 0
            }
        ) throw IOException("trace socket timeout")
        selector.selectedKeys().clear()
    }

    override fun close() {
        channel.close()
        selector.close()
    }
}
