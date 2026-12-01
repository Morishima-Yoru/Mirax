package me.trinitrix.mirax.wfd

import android.content.ComponentName
import android.content.Context
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.net.LocalSocket
import android.net.LocalSocketAddress
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.system.ErrnoException
import android.system.Os
import android.util.Log
import me.trinitrix.mirax.SessionHost
import me.trinitrix.mirax.helper.Helper
import me.trinitrix.mirax.session.SessionAction
import me.trinitrix.mirax.session.VideoMode
import me.trinitrix.mirax.session.WfdAdvertiseCommand
import me.trinitrix.mirax.session.WfdOwner
import me.trinitrix.mirax.shell.IMiraxShellService
import me.trinitrix.mirax.shell.MiraxShellUserService
import rikka.shizuku.Shizuku
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStreamReader
import java.io.Reader
import java.net.SocketTimeoutException
import java.nio.charset.StandardCharsets
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * Host adapter between the app process and the privileged WFD owner.
 *
 * Owners, in priority order used by the session:
 * - [WfdOwner.SHIZUKU]: shell-UID user-service binder.
 * - [WfdOwner.HELPER]: local-socket helper, root when available or manual ADB shell otherwise.
 *
 * Advertise hand-off alone is not enough for the UI: the bridge watches until
 * the owner reports listening (or times out) and feeds
 * [SessionAction.BeaconListening] / [SessionAction.BeaconFailed].
 */
object WfdOwnerBridge {
    private const val TAG = "MiraxWfdBridge"
    private const val USER_SERVICE_VERSION = 4
    private const val ARM_POLL_MS = 250L
    private const val ARM_TIMEOUT_MS = 4_000L
    /**
     * PLY-015 budget: per-read wait for a helper reply. Previously the helper
     * exchange read without any timeout, so a helper that never answered (or
     * kept dripping a partial reply) parked the RTSP pump and its deadline
     * checks forever. Below the existing 4 s arm timeout and the 5 s RTSP
     * exchange deadline, so one unresponsive owner query cannot consume them.
     */
    private const val OWNER_READ_TIMEOUT_MS = 250
    /** PLY-015 budget: whole helper request, not just a single read. */
    internal const val OWNER_REPLY_DEADLINE_MS = 1_000L

    private val mainHandler = Handler(Looper.getMainLooper())
    /** PLY-015 clock seam for the bounded helper reply deadline; production unchanged. */
    internal var ownerClockMs: () -> Long = { SystemClock.elapsedRealtime() }
    internal data class OwnerBinding(
        val owner: WfdOwner,
        val service: IMiraxShellService?,
        val readGeneration: Long,
    )

    private val lastCommand = AtomicReference<WfdAdvertiseCommand?>(null)
    private val ownerBinding = AtomicReference(OwnerBinding(WfdOwner.NONE, null, 0L))
    // PLY-015 AC8: one outstanding SHIZUKU query max. Per-call daemon thread,
    // never pooled; stale worker self-clears via CAS, generation change clears.
    private val shizukuQueryWorker = AtomicReference<Thread?>(null)
    // PLY-015 AC8 seams: 250 ms wait per attempt, 1,000 ms total request deadline.
    internal var groupReadTimeoutMs: Long = OWNER_READ_TIMEOUT_MS.toLong()
    internal var groupReadQuantumNanos: (attemptIndex: Int) -> Long = {
        TimeUnit.MILLISECONDS.toNanos(groupReadTimeoutMs)
    }
    private val armWatchGeneration = AtomicInteger(0)
    private var boundArgs: Shizuku.UserServiceArgs? = null
    private var pendingShizukuCommand: WfdAdvertiseCommand? = null
    private var appContext: Context? = null

    private fun updateService(service: IMiraxShellService?) {
        ownerBinding.updateAndGet {
            it.copy(service = service, readGeneration = it.readGeneration + 1)
        }
        // PLY-015 AC8: service death/disconnect releases any stuck in-flight query.
        shizukuQueryWorker.set(null)
    }

    internal fun replaceOwner(owner: WfdOwner): WfdOwner {
        val previous = ownerBinding.getAndUpdate {
            if (it.owner == owner) it
            else it.copy(owner = owner, readGeneration = it.readGeneration + 1)
        }.owner
        // PLY-015 AC8: only a real owner change releases the outstanding query.
        if (previous != owner) shizukuQueryWorker.set(null)
        return previous
    }

    /**
     * Current read generation, sampled before each bounded owner query.
     *
     * @return the current owner/service read generation.
     */
    internal fun groupReadGeneration(): Long = ownerBinding.get().readGeneration

    /**
     * Test-only: replace the current binding snapshot.
     *
     * Args:
     *     owner: Owner to publish for the test.
     *     service: Service to publish for the test.
     *
     * Returns:
     *     the previous binding snapshot.
     */
    internal fun setBindingForTest(owner: WfdOwner, service: IMiraxShellService?): OwnerBinding {
        val previous = ownerBinding.get()
        ownerBinding.set(OwnerBinding(owner, service, previous.readGeneration + 1))
        shizukuQueryWorker.set(null)
        return previous
    }

    /**
     * Test-only: restore a binding snapshot taken by [setBindingForTest].
     *
     * Args:
     *     binding: Snapshot to restore.
     */
    internal fun restoreBindingForTest(binding: OwnerBinding) {
        ownerBinding.set(binding)
        shizukuQueryWorker.set(null)
    }

    private val userServiceConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
            if (binder == null || !binder.pingBinder()) {
                Log.w(TAG, "Shizuku user-service binder missing")
                return
            }
            val service = IMiraxShellService.Stub.asInterface(binder)
            updateService(service)
            Log.i(TAG, "Shizuku user-service connected")
            val pending = pendingShizukuCommand
            pendingShizukuCommand = null
            if (pending != null) {
                if (dispatchShizuku(service, pending)) {
                    lastCommand.set(pending)
                    watchArm(pending.owner)
                } else {
                    lastCommand.compareAndSet(pending, null)
                    reportArmResult(listening = false)
                }
            }
            // Pending work such as the one-time wm size read can run now.
            appContext?.let { ctx -> mainHandler.post { SessionHost.commit(ctx) } }
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            Log.w(TAG, "Shizuku user-service disconnected")
            updateService(null)
            boundArgs = null
            // The new service process has not advertised anything yet.
            lastCommand.set(null)
            cancelArmWatch()
            appContext?.let { ctx -> mainHandler.post { SessionHost.commit(ctx) } }
        }
    }

    /**
     * Keep the Shizuku user-service bound exactly while Shizuku owns WFD.
     *
     * Args:
     *     context: Any context; the application context is kept.
     *     owner: Current WFD owner from the session.
     */
    fun syncOwner(context: Context, owner: WfdOwner) {
        appContext = context.applicationContext
        val previous = replaceOwner(owner)
        if (owner == WfdOwner.SHIZUKU) {
            ensureShizukuBound(context.applicationContext)
        } else if (previous == WfdOwner.SHIZUKU || boundArgs != null) {
            unbindShizukuQuietly()
        }
    }

    /**
     * Sync the session's desired advertise state to the current owner.
     *
     * Args:
     *     context: Application context (package name for the user-service).
     *     command: Desired advertise command, or null to stop.
     *
     * Returns:
     *     false when an advertise request could not be handed to an owner.
     *     Stop requests and no-ops return true.
     */
    fun sync(context: Context, command: WfdAdvertiseCommand?): Boolean {
        appContext = context.applicationContext
        if (lastCommand.get() == command) {
            return true
        }
        if (command == null) {
            cancelArmWatch()
            stopAdvertising()
            lastCommand.set(null)
            return true
        }
        val applied = when (command.owner) {
            WfdOwner.HELPER -> sendHelperAdvertise(command)
            WfdOwner.SHIZUKU -> {
                sendHelperQuietly("STOP_ADVERTISE")
                advertiseViaShizuku(context.applicationContext, command)
            }
            WfdOwner.NONE -> {
                cancelArmWatch()
                stopAdvertising()
                true
            }
        }
        if (!applied) {
            cancelArmWatch()
            return false
        }
        lastCommand.set(command)
        watchArm(command.owner)
        return true
    }

    /**
     * Current P2P group state from the owner: `DOWN`, `PENDING`, or `UP <source>`.
     * Safe to call off the main thread.
     *
     * PLY-015 AC8: the SHIZUKU path bounds each synchronous Binder call with the
     * same frozen budgets as the helper path: one 250 ms wait per attempt and a
     * 1,000 ms total request deadline. One outstanding query max; a slow query
     * never parks the caller past the deadline. Returns null on timeout so the
     * existing non-Up pump path terminates.
     */
    fun groupState(): String? {
        val binding = ownerBinding.get()
        return when (binding.owner) {
            WfdOwner.SHIZUKU -> queryShizukuBounded(binding) { it.groupState() }
            WfdOwner.HELPER -> exchangeHelper("GROUP")
            WfdOwner.NONE -> null
        }
    }

    /**
     * Runs one synchronous Binder getter on a per-call daemon thread and waits
     * at most the frozen helper budget (250 ms per wait, 1,000 ms total).
     *
     * Exit: timeout or worker failure/interrupt returns null; only release the
     * in-flight slot via CAS on the thread this call created. No pool, no join
     * on teardown; the thread exits when Binder returns. A stuck worker remains
     * registered until it returns or the binding changes (owner/service change).
     */
    internal fun <T> queryShizukuBounded(
        binding: OwnerBinding,
        requestClockNanos: () -> Long = System::nanoTime,
        workerFactory: (Runnable) -> Thread = { task ->
            Thread(task, "mirax-shizuku-query").apply { isDaemon = true }
        },
        query: (IMiraxShellService) -> T?,
    ): T? {
        val service = binding.service ?: return null
        val startedAtNanos = requestClockNanos()
        val deadlineNanos = startedAtNanos + TimeUnit.MILLISECONDS.toNanos(OWNER_REPLY_DEADLINE_MS)
        val answer = AtomicReference<ResultBox<T>>()
        val done = Object()
        val worker = workerFactory {
            try {
                val value = query(service)
                answer.compareAndSet(null, ResultBox(value))
            } catch (err: Exception) {
                Log.d(TAG, "query via Shizuku failed", err)
                answer.compareAndSet(null, ResultBox(null))
            } finally {
                synchronized(done) { done.notifyAll() }
                shizukuQueryWorker.compareAndSet(Thread.currentThread(), null)
            }
        }
        if (!shizukuQueryWorker.compareAndSet(null, worker)) return null
        try {
            worker.start()
        } catch (err: Exception) {
            shizukuQueryWorker.compareAndSet(worker, null)
            Log.d(TAG, "Shizuku query worker start failed", err)
            return null
        }
        var attempt = 0
        while (true) {
            val remainingNanos = deadlineNanos - requestClockNanos()
            if (remainingNanos <= 0) return null
            val quantumNanos = groupReadQuantumNanos(attempt)
                .coerceAtMost(remainingNanos)
                .coerceAtLeast(1L)
            val waitMs = (quantumNanos + 999_999L) / 1_000_000L
            attempt++
            synchronized(done) {
                if (answer.get() == null) {
                    try {
                        done.wait(waitMs)
                    } catch (_: InterruptedException) {
                        Thread.currentThread().interrupt()
                        return null
                    }
                }
            }
            val boxed = answer.get()
            if (boxed != null) {
                shizukuQueryWorker.compareAndSet(worker, null)
                return boxed.value
            }
            if (requestClockNanos() - startedAtNanos >= TimeUnit.MILLISECONDS.toNanos(OWNER_REPLY_DEADLINE_MS)) {
                return null
            }
        }
    }

    private class ResultBox<T>(val value: T?)

    /** End the current connection's P2P group; the owner keeps advertising. */
    fun endSession() {
        val binding = ownerBinding.get()
        when (binding.owner) {
            WfdOwner.SHIZUKU -> try {
                binding.service?.endSession()
            } catch (err: Exception) {
                Log.w(TAG, "endSession via Shizuku failed", err)
            }
            WfdOwner.HELPER -> sendHelperQuietly("END")
            WfdOwner.NONE -> Unit
        }
    }

    /**
     * Forget all paired devices by deleting all persistent groups.
     * The next connection will require WPS pairing again.
     */
    fun forgetAllPairings() {
        val binding = ownerBinding.get()
        when (binding.owner) {
            WfdOwner.SHIZUKU -> try {
                binding.service?.forgetAllPairings()
            } catch (err: Exception) {
                Log.w(TAG, "forgetAllPairings via Shizuku failed", err)
            }
            WfdOwner.HELPER -> sendHelperQuietly("FORGET_PAIRINGS")
            WfdOwner.NONE -> Unit
        }
    }

    /**
     * Get current pairing state: UNPAIRED, PAIRING, or PAIRED.
     */
    fun pairingState(): String {
        val binding = ownerBinding.get()
        return when (binding.owner) {
            WfdOwner.SHIZUKU -> try {
                binding.service?.pairingState ?: "UNPAIRED"
            } catch (err: Exception) {
                Log.d(TAG, "pairingState via Shizuku failed", err)
                "UNPAIRED"
            }
            WfdOwner.HELPER -> when (val state = exchangeHelper("PAIRING_STATE")) {
                "UNPAIRED", "PAIRING", "PAIRED" -> state
                else -> "UNPAIRED"
            }
            WfdOwner.NONE -> "UNPAIRED"
        }
    }

    /**
     * Run `wm size` inside the owner process.
     *
     * Args:
     *     displayId: Display to query, or null for plain `wm size`.
     *
     * Returns:
     *     The command output, or null when no owner can answer yet.
     */
    fun wmSize(displayId: Int?): String? {
        val id = displayId ?: -1
        val binding = ownerBinding.get()
        return when (binding.owner) {
            WfdOwner.SHIZUKU -> try {
                binding.service?.wmSize(id)
            } catch (err: Exception) {
                Log.w(TAG, "wm size via Shizuku failed", err)
                null
            }
            WfdOwner.HELPER -> exchangeHelper(if (displayId == null) "WM_SIZE" else "WM_SIZE $displayId", readAll = true)
            WfdOwner.NONE -> null
        }
    }

    private fun stopAdvertising() {
        pendingShizukuCommand = null
        sendHelperQuietly("STOP_ADVERTISE")
        try {
            ownerBinding.get().service?.stopAdvertise()
        } catch (err: Exception) {
            Log.w(TAG, "Shizuku stopAdvertise failed", err)
        }
    }

    private fun watchArm(owner: WfdOwner) {
        val generation = armWatchGeneration.incrementAndGet()
        pollArm(generation, owner, System.currentTimeMillis() + ARM_TIMEOUT_MS)
    }

    private fun pollArm(generation: Int, owner: WfdOwner, deadlineMs: Long) {
        mainHandler.postDelayed(
            {
                if (armWatchGeneration.get() != generation) {
                    return@postDelayed
                }
                if (ownerListening(owner)) {
                    reportArmResult(listening = true)
                    return@postDelayed
                }
                if (System.currentTimeMillis() >= deadlineMs) {
                    Log.e(TAG, "arm timed out for $owner")
                    reportArmResult(listening = false)
                    return@postDelayed
                }
                pollArm(generation, owner, deadlineMs)
            },
            ARM_POLL_MS,
        )
    }

    private fun ownerListening(owner: WfdOwner): Boolean {
        return when (owner) {
            WfdOwner.SHIZUKU -> try {
                ownerBinding.get().service?.isListening == true
            } catch (err: Exception) {
                Log.d(TAG, "isListening via Shizuku failed", err)
                false
            }
            WfdOwner.HELPER -> exchangeHelper("LISTENING") == "YES"
            WfdOwner.NONE -> false
        }
    }

    private fun cancelArmWatch() {
        armWatchGeneration.incrementAndGet()
    }

    private fun reportArmResult(listening: Boolean) {
        cancelArmWatch()
        val ctx = appContext ?: return
        val action =
            if (listening) {
                SessionAction.BeaconListening
            } else {
                SessionAction.BeaconFailed
            }
        mainHandler.post {
            SessionHost.dispatchConnectionEvent(ctx, action)
        }
    }

    /**
     * @return true when the advertise request was handed to a ready owner
     */
    private fun advertiseViaShizuku(context: Context, command: WfdAdvertiseCommand): Boolean {
        if (!shizukuReady()) {
            Log.w(TAG, "Shizuku not ready for advertise")
            return false
        }
        val service = ownerBinding.get().service
        if (service != null) {
            return dispatchShizuku(service, command)
        }
        pendingShizukuCommand = command
        ensureShizukuBound(context)
        // Bind is async; the pending command is applied in onServiceConnected.
        return boundArgs != null
    }

    private fun ensureShizukuBound(context: Context) {
        if (boundArgs != null || !shizukuReady()) {
            return
        }
        try {
            val args = Shizuku.UserServiceArgs(
                ComponentName(context.packageName, MiraxShellUserService::class.java.name),
            )
                .daemon(false)
                .processNameSuffix("wfd")
                .version(USER_SERVICE_VERSION)
            Shizuku.bindUserService(args, userServiceConnection)
            boundArgs = args
        } catch (err: Exception) {
            Log.w(TAG, "bindUserService failed", err)
        }
    }

    private fun dispatchShizuku(service: IMiraxShellService, command: WfdAdvertiseCommand): Boolean {
        return try {
            service.advertise(command.broadcastName, encodeModes(command.modes))
            true
        } catch (err: Exception) {
            Log.w(TAG, "Shizuku advertise failed", err)
            false
        }
    }

    private fun sendHelperAdvertise(command: WfdAdvertiseCommand): Boolean {
        val line = "ADVERTISE\t${sanitizeName(command.broadcastName)}\t${encodeModes(command.modes)}"
        return exchangeHelper(line) != null
    }

    private fun sendHelperQuietly(command: String) {
        exchangeHelper(command)
    }

    internal fun exchangeHelper(
        command: String,
        readAll: Boolean = false,
        socketFactory: () -> LocalSocket = { LocalSocket() },
        requestClockNanos: () -> Long = System::nanoTime,
        descriptorWriter: (java.io.FileDescriptor, ByteArray, Int, Int) -> Int = { fd, data, off, len -> Os.write(fd, data, off, len) },
    ): String? {
        val startedAtNanos = requestClockNanos()
        val deadlineNanos = startedAtNanos + TimeUnit.MILLISECONDS.toNanos(OWNER_REPLY_DEADLINE_MS)
        fun remainingTimeoutMs(): Int {
            val remainingNanos = deadlineNanos - requestClockNanos()
            if (remainingNanos <= 0) throw SocketTimeoutException("Helper request deadline expired")
            return ((remainingNanos + 999_999L) / 1_000_000L)
                .coerceAtMost(OWNER_READ_TIMEOUT_MS.toLong()).toInt()
        }
        return try {
            socketFactory().use { socket ->
                // Allocate the FD before connect so its send timeout also bounds the kernel connect wait.
                socket.outputStream
                socket.setSoTimeout(remainingTimeoutMs())
                socket.connect(LocalSocketAddress(Helper.SOCKET_NAME))
                val descriptor = socket.fileDescriptor
                    ?: throw IOException("Helper socket descriptor unavailable")
                val body = "$command\n".toByteArray(StandardCharsets.UTF_8)
                var offset = 0
                while (offset < body.size) {
                    socket.setSoTimeout(remainingTimeoutMs())
                    val written = try {
                        descriptorWriter(descriptor, body, offset, body.size - offset)
                    } catch (err: ErrnoException) {
                        throw IOException("Helper command write failed", err)
                    }
                    if (written <= 0) throw IOException("Helper command write made no progress")
                    offset += written
                }
                val input = object : FilterInputStream(socket.inputStream) {
                    override fun read(): Int {
                        socket.setSoTimeout(remainingTimeoutMs())
                        return super.read()
                    }

                    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
                        socket.setSoTimeout(remainingTimeoutMs())
                        return super.read(buffer, offset, length)
                    }
                }
                val reply = input.use {
                    if (requestClockNanos() - startedAtNanos >= TimeUnit.MILLISECONDS.toNanos(OWNER_REPLY_DEADLINE_MS)) {
                        throw SocketTimeoutException("Helper request deadline expired")
                    }
                    InputStreamReader(it, StandardCharsets.UTF_8).use { reader ->
                        readHelperReply(reader, readAll = readAll, clock = {
                            TimeUnit.NANOSECONDS.toMillis(requestClockNanos() - startedAtNanos)
                        })
                    }
                }
                if (requestClockNanos() - startedAtNanos >= TimeUnit.MILLISECONDS.toNanos(OWNER_REPLY_DEADLINE_MS)) {
                    throw SocketTimeoutException("Helper request deadline expired")
                }
                reply
            }
        } catch (err: Exception) {
            Log.d(TAG, "helper exchange failed: $command", err)
            null
        }
    }

    /**
     * Reads the first line or the full helper reply.
     *
     * Checks [OWNER_REPLY_DEADLINE_MS] between reads and rejects a late single
     * line before returning it. An in-flight socket read is still subject to
     * [OWNER_READ_TIMEOUT_MS], not the total reply deadline.
     */
    internal fun readHelperReply(
        reader: Reader,
        readAll: Boolean = true,
        clock: () -> Long = ownerClockMs,
    ): String? {
        val startedAt = clock()
        val sb = StringBuilder()
        if (!readAll) {
            val lineReader = reader.buffered()
            while (clock() - startedAt < OWNER_REPLY_DEADLINE_MS) {
                val next = lineReader.read()
                if (clock() - startedAt >= OWNER_REPLY_DEADLINE_MS) return null
                when (next) {
                    -1 -> return sb.takeIf { it.isNotEmpty() }?.toString()
                    '\n'.code, '\r'.code -> return sb.toString()
                    else -> sb.append(next.toChar())
                }
            }
            return null
        }

        val buf = CharArray(256)
        while (true) {
            if (clock() - startedAt >= OWNER_REPLY_DEADLINE_MS) {
                return null
            }
            val n = try {
                reader.read(buf)
            } catch (err: Exception) {
                Log.d(TAG, "helper reply read ended", err)
                return null
            }
            if (n < 0) {
                return sb.toString()
            }
            sb.append(buf, 0, n)
        }
    }

    private fun unbindShizukuQuietly() {
        pendingShizukuCommand = null
        val args = boundArgs
        boundArgs = null
        updateService(null)
        lastCommand.set(null)
        if (args != null) {
            try {
                Shizuku.unbindUserService(args, userServiceConnection, true)
            } catch (err: Exception) {
                Log.d(TAG, "unbindUserService failed", err)
            }
        }
    }

    private fun shizukuReady(): Boolean {
        return try {
            Shizuku.pingBinder() &&
                Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
        } catch (err: Exception) {
            false
        }
    }

    private fun sanitizeName(name: String): String = name.replace('\t', ' ').replace('\n', ' ')

    /**
     * Encode modes for the owner wire format (ASCII; not the UI × glyph).
     */
    fun encodeModes(modes: Set<VideoMode>): String {
        return modes
            .sortedWith(compareBy({ it.width }, { it.height }, { it.refreshHz }))
            .joinToString(",") { "${it.width}x${it.height}@${it.refreshHz}" }
    }
}
