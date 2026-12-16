package me.trinitrix.mirax.host

import android.net.LocalSocket
import android.net.LocalSocketAddress
import android.os.Binder
import android.os.IBinder
import android.os.Parcel
import android.os.SystemClock
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import android.util.Log
import me.trinitrix.mirax.helper.Helper
import me.trinitrix.mirax.helper.HelperCommandChannel
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.nio.ByteBuffer
import java.nio.channels.SocketChannel
import java.nio.charset.StandardCharsets
import java.security.SecureRandom
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

/**
 * A refused or missing helper endpoint; no command was sent.
 * @param cause original connect failure
 */
internal class HelperUnavailableException(cause: IOException) : IOException("Helper is not listening", cause)

/** Exchanges one newline-delimited command over authenticated root Unix or the shell Binder. */
object HelperClient {
    private const val TAG = "MiraxHelperClient"
    @OptIn(ExperimentalCoroutinesApi::class)
    private val helperScope = CoroutineScope(SupervisorJob() + Dispatchers.IO.limitedParallelism(8))
    private val nonceRandom by lazy { SecureRandom() }

    /**
     * @param command command without the trailing newline
     * @param readAll whether the response may contain multiple lines
     * @param timeoutMs maximum wait for the entire exchange
     * @return the response from the helper
     * @throws IOException if the exchange fails or expires
     */
    @Throws(IOException::class)
    fun exchange(
        command: String,
        readAll: Boolean = false,
        timeoutMs: Int = Helper.COMMAND_TIMEOUT_MS,
    ): String {
        return exchangeBounded(command, readAll, timeoutMs, maxSingleLineBytes = null)
    }

    /**
     * Bounded single-line variant of [exchange]: caps the first response line in bytes.
     *
     * @param command command without the trailing newline
     * @param timeoutMs maximum wait for the entire exchange
     * @param maxSingleLineBytes maximum bytes accepted before the line terminator,
     *     counting raw UTF-8 bytes and excluding the terminator; null keeps legacy behavior
     * @return the response from the helper
     * @throws IOException if the exchange fails, expires, or exceeds the bound
     */
    @Throws(IOException::class)
    fun exchangeBounded(
        command: String,
        timeoutMs: Int = Helper.COMMAND_TIMEOUT_MS,
        maxSingleLineBytes: Int?,
    ): String {
        return exchangeBounded(command, false, timeoutMs, maxSingleLineBytes)
    }

    @Throws(IOException::class)
    private fun exchangeBounded(
        command: String,
        readAll: Boolean,
        timeoutMs: Int,
        maxSingleLineBytes: Int?,
    ): String {
        if (maxSingleLineBytes != null) require(maxSingleLineBytes > 0) { "Bound must be positive" }
        require(timeoutMs > 0) { "Helper timeout must be positive" }
        val deadline = SystemClock.elapsedRealtime() + timeoutMs
        val label = command.substringBefore('\t').substringBefore(' ')
        val frame = "$command\n".toByteArray(StandardCharsets.UTF_8)
        if (command.isEmpty() || '\n' in command || frame.size > Helper.MAX_COMMAND_BYTES + 1) {
            throw IOException("Invalid helper command frame")
        }
        try {
            val unixMissing = LocalSocket().use { socket ->
                val watchdog = helperScope.async {
                    withTimeout(remaining(deadline, "Unix connect").toLong()) {
                        awaitCancellation()
                    }
                }
                watchdog.invokeOnCompletion {
                    if (it is TimeoutCancellationException) {
                        try {
                            socket.close()
                        } catch (err: IOException) {
                            Log.w(TAG, "closing timed-out exchange failed", err)
                        }
                    }
                }
                try {
                    try {
                        socket.connect(LocalSocketAddress(Helper.SOCKET_NAME))
                    } catch (err: IOException) {
                        // LocalSocket JNI throws IOException(strerror), without a typed errno.
                        if (err.message == Os.strerror(OsConstants.ENOENT) ||
                            err.message == Os.strerror(OsConstants.ECONNREFUSED)
                        ) return@use err
                        throw err
                    }
                    val uid = socket.peerCredentials.uid
                    if (uid != 0) throw SecurityException("unexpected Unix helper UID $uid")
                    socket.soTimeout = remaining(deadline, "Unix command")
                    socket.outputStream.write(frame)
                    socket.outputStream.flush()
                    return readReply(socket.inputStream, uid, label, readAll, maxSingleLineBytes, deadline)
                } finally {
                    watchdog.cancel()
                }
            }
            SocketChannel.open().use { wake ->
                // Native synchronous Binder calls cannot be interrupted; keep both the caller's
                // wait and the number of outstanding workers bounded even on a stalled peer.
                val call = helperScope.async {
                    exchangeBinder(wake, unixMissing, frame, label, readAll, maxSingleLineBytes, deadline)
                }
                try {
                    return call.await(deadline, "Binder exchange")
                } finally {
                    call.cancel()
                }
            }
        } catch (err: HelperUnavailableException) {
            throw err
        } catch (err: CancellationException) {
            Thread.currentThread().interrupt()
            throw IOException("Helper exchange failed or timed out: $label", err)
        } catch (err: Exception) {
            if (err is InterruptedException) Thread.currentThread().interrupt()
            throw IOException("Helper exchange failed or timed out: $label", err)
        }
    }

    private fun exchangeBinder(
        wake: SocketChannel,
        unixMissing: IOException,
        frame: ByteArray,
        label: String,
        readAll: Boolean,
        maxSingleLineBytes: Int?,
        deadline: Long,
    ): String {
        val tcp = wake.socket()
        try {
            tcp.connect(HelperCommandChannel.WAKE_ADDRESS, remaining(deadline, "TCP wake connect"))
        } catch (err: ConnectException) {
            if ((err.cause as? ErrnoException)?.errno == OsConstants.ECONNREFUSED ||
                (err.cause == null && err.message == Os.strerror(OsConstants.ECONNREFUSED))
            ) {
                remaining(deadline, "TCP wake connect")
                err.addSuppressed(unixMissing)
                throw HelperUnavailableException(err)
            }
            throw err
        }
        val nonce = ByteArray(16).also(nonceRandom::nextBytes).toHexString()
        val registry = HelperCommandRendezvousProvider.registry
        val offer = registry.register(nonce, deadline, SystemClock.elapsedRealtime())
            ?: throw IOException("Helper command rendezvous full or expired")
        val id = HelperCommandChannel.nonceId(nonce)
        val started = SystemClock.elapsedRealtime()
        try {
            Log.d(TAG, "register nonce_id=$id")
            tcp.getOutputStream().write("$nonce\n".toByteArray(StandardCharsets.US_ASCII))
            val (uid, endpoint) = offer.await(deadline, "Binder rendezvous")
            if (!HelperCommandChannel.isPublisherUid(uid) || endpoint is Binder) {
                throw SecurityException("unverified command Binder")
            }
            wake.configureBlocking(false)
            val received = wake.read(ByteBuffer.allocate(1))
            if (received < 0 || !endpoint.isBinderAlive) throw EOFException("Helper transport dropped before command")
            if (received != 0) throw IOException("Unexpected TCP wake response")
            wake.configureBlocking(true)
            Log.d(TAG, "handoff nonce_id=$id publisher_uid=$uid elapsed_ms=${SystemClock.elapsedRealtime() - started}")
            remaining(deadline, "Binder command")
            val bytes = transact(endpoint, nonce, deadline, frame)
            tcp.soTimeout = remaining(deadline, "TCP wake EOF")
            if (tcp.getInputStream().read() != -1) throw IOException("Unexpected TCP wake response")
            Log.d(TAG, "reply nonce_id=$id binder_reply_bytes=${bytes.size} tcp_reply_bytes=0")
            return readReply(bytes.inputStream(), uid, label, readAll, maxSingleLineBytes, deadline)
        } finally {
            registry.cancel(nonce)
        }
    }

    private fun transact(endpoint: IBinder, nonce: String, deadline: Long, frame: ByteArray): ByteArray {
        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        try {
            data.writeInterfaceToken(HelperCommandChannel.DESCRIPTOR)
            data.writeString(nonce)
            data.writeLong(deadline)
            data.writeByteArray(frame)
            if (!endpoint.transact(HelperCommandChannel.TRANSACTION_EXCHANGE, data, reply, 0)) {
                throw IOException("Helper Binder transaction not handled")
            }
            reply.readException()
            val bytes = reply.createByteArray() ?: throw IOException("Missing helper Binder response")
            reply.enforceNoDataAvail()
            return bytes
        } finally {
            data.recycle()
            reply.recycle()
        }
    }

    private fun readReply(
        input: InputStream,
        publisherUid: Int,
        label: String,
        readAll: Boolean,
        maxSingleLineBytes: Int?,
        deadline: Long,
    ): String {
        val response = if (readAll) input.reader(StandardCharsets.UTF_8).readText()
            else readBoundedLine(input, maxSingleLineBytes ?: Int.MAX_VALUE, label)
        remaining(deadline, "Helper reply")
        if (response.isEmpty()) throw EOFException("Empty helper response to $label")
        if (label == "UID" && (if (readAll) response.removeSuffix("\n") else response) != publisherUid.toString()) {
            throw SecurityException("Helper UID response does not match authenticated UID")
        }
        return response
    }

    private fun remaining(deadline: Long, step: String): Int {
        val left = deadline - SystemClock.elapsedRealtime()
        if (left <= 0) throw SocketTimeoutException("$step deadline")
        return left.toInt()
    }

    private fun <T> Deferred<T>.await(deadline: Long, step: String): T = try {
        runBlocking { withTimeout(remaining(deadline, step).toLong()) { await() } }
    } catch (err: TimeoutCancellationException) {
        throw SocketTimeoutException("$step deadline").apply { initCause(err) }
    }

    private fun <T> CompletableFuture<T>.await(deadline: Long, step: String): T = try {
        get(remaining(deadline, step).toLong(), TimeUnit.MILLISECONDS)
    } catch (err: ExecutionException) {
        throw err.cause ?: err
    } catch (err: TimeoutException) {
        throw SocketTimeoutException("$step deadline").apply { initCause(err) }
    }

    /**
     * Reads one `\n`-terminated line capped at `maxBytes` raw bytes.
     *
     * Stops at the first `\n` and strips one trailing `\r`; a missing terminator
     * or a line longer than the bound fails closed without decoding the excess.
     *
     * @param input helper response stream
     * @param maxBytes maximum raw UTF-8 bytes accepted before the terminator
     * @param command command label for diagnostics
     * @return decoded line without the terminator
     * @throws IOException when the line is missing, truncated, or oversized
     */
    @Throws(IOException::class)
    internal fun readBoundedLine(input: InputStream, maxBytes: Int, command: String): String {
        val frame = ByteArrayOutputStream()
        while (true) {
            val value = input.read()
            if (value == -1) throw IOException("Helper truncated response to $command")
            if (value == '\n'.code) break
            if (frame.size() >= maxBytes) throw IOException("Helper response exceeded limit for $command")
            frame.write(value)
        }
        var line = frame.toString(StandardCharsets.UTF_8.name())
        if (line.endsWith("\r")) line = line.substring(0, line.length - 1)
        return line
    }
}
