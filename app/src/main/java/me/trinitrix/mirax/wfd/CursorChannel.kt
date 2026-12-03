package me.trinitrix.mirax.wfd

import android.util.Log
import java.io.Closeable
import java.net.DatagramPacket
import java.net.SocketTimeoutException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/** Image bounds reported by the platform decoder. */
internal data class CursorBounds(val width: Int, val height: Int, val isPng: Boolean)

/** Decoded image with platform-reported allocation metadata, not total native memory. */
internal data class DecodedCursor<ImageT>(val image: ImageT, val width: Int, val height: Int, val allocationBytes: Int)

/** One bounded image and the same-epoch point captured at its queue position. */
internal data class CursorShape<ImageT>(
    val image: ImageT,
    val hotspotX: Int,
    val hotspotY: Int,
    val imageType: Int,
    val epoch: Long,
    val position: MicrosoftCursorPackets.Message.Position,
)

/** Direct platform image operations. */
internal interface CursorImages<ImageT> {
    /** Probes encoded bytes without allocating decoded pixels. */
    fun probe(bytes: ByteArray): CursorBounds?

    /**
     * Decodes the supplied PNG using the wire image type, or rejects it.
     * @param bytes Encoded PNG bytes after bounds validation.
     * @param length Byte count forwarded to the native decoder.
     * @param imageType Wire image type (color or masked color).
     * @return Decoded image and allocation metadata, or null on rejection.
     */
    fun decode(bytes: ByteArray, length: Int, imageType: Int): DecodedCursor<ImageT>?
}

/** Datagram operations used by the real reader and typed, socket-free test endpoints. */
internal interface CursorDatagrams {
    val isClosed: Boolean
    /** Receives one datagram, or throws SocketTimeoutException for a reader tick. */
    fun receive(packet: DatagramPacket)
    /** Releases a blocked receive; no hard native completion time is assumed. */
    fun close()
}

/**
 * Initialization failure with a trusted acknowledgement of local endpoint cleanup.
 * @param cleanupConfirmed True only after the owned endpoint's close returned normally.
 */
internal class CursorInitializationFailure private constructor(
    initializerFailure: Exception,
    val cleanupConfirmed: Boolean,
) : Exception("Cursor initialization failed", initializerFailure) {
    companion object {
        /**
         * Initializes an owned endpoint, closing it once if initialization fails.
         * @param endpoint Endpoint whose local cleanup this helper owns until success.
         * @param initializeEndpoint Platform initialization using that endpoint.
         * @param bindEndpoint Native binding operation, absent only for existing socket-free fixtures.
         * @param onBinding Owner receipt before publication or receive.
         * @return The same endpoint after successful initialization.
         * @throws CursorInitializationFailure Preserves the initializer cause and suppressed cleanup cause.
         */
        fun initialize(
            endpoint: CursorDatagrams,
            bindEndpoint: (() -> P2pBindingResult)? = null,
            onBinding: (P2pBindingResult) -> Unit = {},
            initializeEndpoint: () -> Unit,
        ): CursorDatagrams {
            try {
                initializeEndpoint()
                bindEndpoint?.invoke()?.let {
                    onBinding(it)
                    it.requireUsable()
                }
                return endpoint
            } catch (err: Exception) {
                var cleanupConfirmed = false
                try {
                    endpoint.close()
                    cleanupConfirmed = true
                } catch (closeError: Exception) {
                    if (closeError !== err) err.addSuppressed(closeError)
                }
                throw CursorInitializationFailure(err, cleanupConfirmed)
            }
        }
    }
}

/**
 * Owns one physical cursor session, its bounded assembly/cache and UI delivery.
 * @param images Direct platform image operations.
 * @param post Main Handler delegation, including the retirement observation watchdog.
 * @param nowMs Monotonic clock; subtraction also handles a zero origin and signed wrap.
 * @param allocateBytes Original array allocation site, observable without huge JVM allocations.
 * @param allocateCoverage Original coverage allocation site.
 */
internal class CursorChannel<ImageT>(
    private val images: CursorImages<ImageT>,
    private val post: (task: Runnable, delayMs: Long) -> Boolean,
    private val nowMs: () -> Long,
    private val allocateBytes: (Int) -> ByteArray = { ByteArray(it) },
    private val allocateCoverage: (Int) -> BooleanArray = { BooleanArray(it) },
) {
    companion object {
        private const val TAG = "MiraxCursor"
        private const val ATTEMPT_LIMIT = 256
        private const val ASSEMBLY_MS = 1_000L
        private const val RETIRE_MS = 250L
        const val MAX_CURSOR_EDGE = 64
        const val MAX_ALLOCATION_BYTES = 32_768
        private val pngSignature = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A)
    }

    private enum class Rejection {
        MALFORMED, ATTEMPTS, DEADLINE, CONFLICT, TOTAL, SIGNATURE, BOUNDS,
        DECODE, ALLOCATION, POST, CALLBACK, RECEIVE, FACTORY, RETIRE, REOPEN,
    }

    private data class ShapeKey(val id: Int, val type: Int, val total: Int, val hx: Int, val hy: Int)
    private class Assembly(val key: ShapeKey, val bytes: ByteArray, val filled: BooleanArray, val prefix: Int, val started: Long) {
        var attempts = 1
        var covered = 0
    }
    private class Completed(val key: ShapeKey, val bytes: ByteArray) {
        var attempted = false
    }
    private inner class Session(val epoch: Long, val life: Long, val startStatusRevision: Long) {
        @Volatile var cancelled = false
        @Volatile var endpoint: CursorDatagrams? = null
        val initialized = CountDownLatch(1)
        val readerDone = CountDownLatch(1)
        val closerDone = CountDownLatch(1)
        var retirementStarted = false
        var retirementLife = life
        var retirementStatusRevision = startStatusRevision
        var closeFailed = false
        var assembly: Assembly? = null
        var completed: Completed? = null
        var latestPosition: MicrosoftCursorPackets.Message.Position? = null
        var firstPacket = true
        val reported = mutableSetOf<Rejection>()
    }
    private data class ImageWork(val epoch: Long, val life: Long, val listener: Long, val imageRevision: Long, val hide: Boolean)
    private data class Outcome(val position: MicrosoftCursorPackets.Message.Position? = null, val hide: Boolean = false, val rejection: Rejection? = null)
    private data class StatusToken(val life: Long, val listener: Long)
    private data class DecodeAdmission(val completed: Completed, val token: ImageWork, val statusRevision: Long)

    private val gate = ReentrantLock()
    private var physical: Session? = null
    private var current: Session? = null
    private var nextEpoch = 0L
    private var lifecycle = 0L
    private var bitmapRevision = 0L
    private var positionRevision = 0L
    private var statusRevision = 0L
    private var imageRevision = 0L
    private var bitmapListener: ((CursorShape<ImageT>?) -> Unit)? = null
    private var positionListener: ((Long, Int, Int) -> Unit)? = null
    private var statusListener: ((String) -> Unit)? = null
    private var work: ImageWork? = null
    private var pendingImage: CursorShape<ImageT>? = null
    private var inFlight = false
    private var desiredHide: ImageWork? = null
    private var needsClear = false
    private var postFailureLogged = false

    var onBitmap: ((shape: CursorShape<ImageT>?) -> Unit)?
        get() = gate.withLock { bitmapListener }
        set(value) = gate.withLock {
            bitmapRevision++
            bitmapListener = value
            pendingImage = null
            desiredHide = null
            // A local consumer generation may render the retained wire identity once again.
            current?.completed?.attempted = false
        }

    var onPosition: ((epoch: Long, x: Int, y: Int) -> Unit)?
        get() = gate.withLock { positionListener }
        set(value) = gate.withLock { positionRevision++; positionListener = value }

    var onStatus: ((String) -> Unit)?
        get() = gate.withLock { statusListener }
        set(value) = gate.withLock { statusRevision++; statusListener = value }

    /** Starts initialization off the caller, only after all previous physical work is confirmed done. */
    fun open(
        onStatus: ((String) -> Unit)? = null,
        createDatagrams: ((P2pBindingResult) -> Unit) -> CursorDatagrams,
    ): Closeable? {
        var refused: Session? = null
        val session = gate.withLock {
            if (physical != null) {
                refused = physical
                null
            } else {
                lifecycle++
                if (onStatus != null) {
                    statusListener = onStatus
                    statusRevision++
                }
                Session(++nextEpoch, lifecycle, statusRevision).also { physical = it; current = it }
            }
        }
        if (session == null) {
            refused?.let { report(it, Rejection.REOPEN, "open refused: physical ownership unconfirmed") }
            return null
        }
        if (gate.withLock { needsClear }) requestHide(session)
        try {
            Thread({ readSession(session, createDatagrams) }, "mirax-cursor-${session.epoch}").apply {
                isDaemon = true
                start()
            }
        } catch (err: Exception) {
            session.initialized.countDown()
            session.readerDone.countDown()
            retire(session, Rejection.FACTORY, err)
        }
        return Closeable { retire(session, clearOwnedStatus = true) }
    }

    /** Invalidates immediately; neither native close nor a join runs on the caller. */
    fun close() {
        val session = gate.withLock { physical } ?: return
        retire(session)
    }

    private fun readSession(session: Session, factory: ((P2pBindingResult) -> Unit) -> CursorDatagrams) {
        var failure: Exception? = null
        var failureReason: Rejection? = null
        try {
            session.endpoint = factory { binding ->
                val token = gate.withLock {
                    if (current === session && !session.cancelled) StatusToken(session.life, statusRevision) else null
                }
                val message = "${if (token == null) "old-history " else ""}binding CURSOR epoch=${session.epoch}: ${binding.diagnostic()}"
                Log.i(TAG, message)
                token?.let { emitStatus(it, message) }
            }
            session.initialized.countDown()
            val buffer = ByteArray(65_536)
            while (isCurrent(session)) {
                val endpoint = session.endpoint ?: break
                if (endpoint.isClosed) break
                try {
                    val packet = DatagramPacket(buffer, buffer.size)
                    endpoint.receive(packet)
                    if (!isCurrent(session)) break
                    if (session.firstPacket) {
                        session.firstPacket = false
                        emitStatus(StatusToken(session.life, gate.withLock { statusRevision }), "hardware cursor UDP on ${MicrosoftCursorChannel.UDP_PORT}")
                    }
                    acceptPacket(session, buffer, packet.length)
                } catch (_: SocketTimeoutException) {
                    if (isCurrent(session)) tick(session)
                }
            }
        } catch (err: Exception) {
            if (session.initialized.count > 0) {
                // Only explicit successful local cleanup acknowledges absent endpoint ownership.
                if (err !is CursorInitializationFailure || !err.cleanupConfirmed) {
                    gate.withLock { session.closeFailed = true }
                }
                failure = err
                failureReason = Rejection.FACTORY
            } else if (isCurrent(session)) {
                failure = err
                failureReason = Rejection.RECEIVE
            }
        } finally {
            session.initialized.countDown()
            gate.withLock { session.assembly = null; session.completed = null }
            session.readerDone.countDown()
            retire(session, failureReason, failure)
            confirmRetired(session)
        }
    }

    private fun isCurrent(session: Session): Boolean = gate.withLock { current === session && !session.cancelled }

    private fun retire(
        session: Session,
        failureReason: Rejection? = null,
        failure: Exception? = null,
        clearOwnedStatus: Boolean = false,
    ) {
        val startRetirement = gate.withLock {
            if (clearOwnedStatus && nextEpoch == session.epoch &&
                statusRevision == session.startStatusRevision) {
                statusListener = null
                statusRevision++
            }
            if (physical !== session || session.retirementStarted) false else {
                session.retirementStarted = true
                session.cancelled = true
                session.latestPosition = null
                if (current === session) current = null
                lifecycle++
                session.retirementLife = lifecycle
                session.retirementStatusRevision = statusRevision
                pendingImage = null
                true
            }
        }
        failureReason?.let {
            val unknown = gate.withLock { session.closeFailed }
            report(session, it, if (it == Rejection.FACTORY && unknown) "quarantine: initialization failed with ownership unknown" else "reader failed", failure)
        }
        if (!startRetirement) return
        requestHide(session)
        val watchdog = Runnable {
            val unresolved = gate.withLock { physical === session }
            if (unresolved) report(session, Rejection.RETIRE, "quarantine: retirement unconfirmed at observation watchdog")
        }
        if (!enqueue(watchdog, RETIRE_MS)) report(session, Rejection.POST, "retirement watchdog post rejected")
        try {
            Thread({
                try {
                    session.initialized.await()
                    session.endpoint?.close()
                } catch (err: Exception) {
                    gate.withLock { session.closeFailed = true }
                    report(session, Rejection.RETIRE, "quarantine: close ownership unknown", err)
                } finally {
                    session.closerDone.countDown()
                    confirmRetired(session)
                }
            }, "mirax-cursor-retire-${session.epoch}").apply { isDaemon = true; start() }
        } catch (err: Exception) {
            gate.withLock { session.closeFailed = true }
            report(session, Rejection.RETIRE, "quarantine: retirement worker unavailable", err)
        }
    }

    private fun confirmRetired(session: Session) {
        val token = gate.withLock {
            if (physical !== session || session.closeFailed || session.initialized.count != 0L || session.readerDone.count != 0L || session.closerDone.count != 0L) null else {
                physical = null
                StatusToken(session.retirementLife, session.retirementStatusRevision)
            }
        } ?: return
        emitStatus(token, "hardware cursor retired epoch=${session.epoch}")
    }

    private fun acceptPacket(session: Session, packet: ByteArray, length: Int) {
        val message = MicrosoftCursorPackets.parse(packet, length)
        val outcome = gate.withLock {
            if (current !== session || session.cancelled) return
            val expired = expireLocked(session)
            val result = when (message) {
                null -> { session.assembly = null; Outcome(rejection = Rejection.MALFORMED) }
                is MicrosoftCursorPackets.Message.Position -> Outcome(position = message)
                is MicrosoftCursorPackets.Message.ShapeStart -> startLocked(session, message)
                is MicrosoftCursorPackets.Message.ShapeContinue -> continueLocked(session, message)
            }
            if (expired && result.rejection == null) result.copy(rejection = Rejection.DEADLINE) else result
        }
        outcome.rejection?.let { report(session, it, "shape rejected: $it") }
        outcome.position?.let { queuePosition(session, it) }
        if (outcome.hide) requestHide(session)
        tick(session)
    }

    private fun startLocked(session: Session, message: MicrosoftCursorPackets.Message.ShapeStart): Outcome {
        val position = MicrosoftCursorPackets.Message.Position(message.x, message.y)
        if (message.imageType == MicrosoftCursorPackets.IMAGE_DISABLED) {
            session.assembly = null
            session.completed = null
            return Outcome(position, hide = true)
        }
        val key = ShapeKey(message.imageId, message.imageType, message.totalImageBytes, message.hotspotX, message.hotspotY)
        val duplicate = sameActiveStartLocked(session, key, message.imageChunk)
        val assembly = if (duplicate) {
            val active = session.assembly ?: return Outcome(position, rejection = Rejection.MALFORMED)
            active.attempts++
            if (active.attempts > ATTEMPT_LIMIT) {
                session.assembly = null
                return Outcome(position, rejection = Rejection.ATTEMPTS)
            }
            active
        } else {
            session.assembly = null
            Assembly(key, allocateBytes(key.total), allocateCoverage(key.total), message.imageChunk.size, nowMs()).also { session.assembly = it }
        }
        if (!copyLocked(assembly, 0, message.imageChunk)) {
            session.assembly = null
            return Outcome(position, rejection = Rejection.CONFLICT)
        }
        completeLocked(session, assembly)
        return Outcome(position)
    }

    private fun sameActiveStartLocked(session: Session, key: ShapeKey, chunk: ByteArray): Boolean {
        val active = session.assembly ?: return false
        return active.key == key && active.prefix == chunk.size && chunk.indices.all { active.bytes[it] == chunk[it] }
    }

    private fun continueLocked(session: Session, message: MicrosoftCursorPackets.Message.ShapeContinue): Outcome {
        val assembly = session.assembly ?: return Outcome()
        if (assembly.key.id != message.imageId) return Outcome()
        assembly.attempts++
        val failure = when {
            assembly.attempts > ATTEMPT_LIMIT -> Rejection.ATTEMPTS
            assembly.key.total != message.totalImageBytes -> Rejection.TOTAL
            !copyLocked(assembly, message.payloadOffset, message.imageChunk) -> Rejection.CONFLICT
            else -> null
        }
        if (failure != null) {
            session.assembly = null
            return Outcome(rejection = failure)
        }
        completeLocked(session, assembly)
        return Outcome()
    }

    private fun copyLocked(assembly: Assembly, offset: Int, chunk: ByteArray): Boolean {
        if (offset < 0 || offset > assembly.key.total || chunk.isEmpty() || chunk.size > assembly.key.total - offset) return false
        for (index in chunk.indices) {
            val target = offset + index
            if (assembly.filled[target]) {
                if (assembly.bytes[target] != chunk[index]) return false
            } else {
                assembly.bytes[target] = chunk[index]
                assembly.filled[target] = true
                assembly.covered++
            }
        }
        return true
    }

    private fun completeLocked(session: Session, assembly: Assembly) {
        if (assembly.covered != assembly.key.total) return
        session.assembly = null
        val previous = session.completed
        // shortcut: indistinguishable active Start generations reject conflicting tails; a wire generation marker is required to distinguish them.
        if (previous != null && previous.key == assembly.key && previous.bytes.contentEquals(assembly.bytes)) return
        session.completed = Completed(assembly.key, assembly.bytes)
    }

    private fun expireLocked(session: Session): Boolean {
        val assembly = session.assembly ?: return false
        if (nowMs() - assembly.started < ASSEMBLY_MS) return false
        session.assembly = null
        return true
    }

    private fun tick(session: Session) {
        val expired = gate.withLock { current === session && !session.cancelled && expireLocked(session) }
        if (expired) report(session, Rejection.DEADLINE, "assembly deadline expired")
        val admission = gate.withLock {
            if (current !== session || session.cancelled || work != null || bitmapListener == null) return
            val completed = session.completed ?: return
            if (completed.attempted) return
            completed.attempted = true
            DecodeAdmission(completed, ImageWork(session.epoch, lifecycle, bitmapRevision, imageRevision, false), statusRevision)
        }
        val completed = admission.completed
        val key = completed.key
        if (completed.bytes.size < pngSignature.size || pngSignature.indices.any { completed.bytes[it] != pngSignature[it] }) {
            report(session, Rejection.SIGNATURE, "PNG signature rejected", statusOverride = admission.statusRevision)
            return
        }
        val decoded = try {
            if (!isCurrent(session)) return
            val bounds = images.probe(completed.bytes)
            if (bounds == null || !bounds.isPng || !validBounds(bounds.width, bounds.height, key)) {
                report(session, Rejection.BOUNDS, "PNG bounds or hotspot rejected", statusOverride = admission.statusRevision)
                return
            }
            if (!gate.withLock { validWorkLocked(admission.token) && work == null }) return
            val image = images.decode(completed.bytes, key.total, key.type)
            if (image == null) {
                report(session, Rejection.DECODE, "PNG decode rejected", statusOverride = admission.statusRevision)
                return
            }
            if (!validBounds(image.width, image.height, key) || image.width != bounds.width || image.height != bounds.height) {
                report(session, Rejection.BOUNDS, "decoded bounds rejected", statusOverride = admission.statusRevision)
                return
            }
            if (image.allocationBytes !in 1..MAX_ALLOCATION_BYTES) {
                report(session, Rejection.ALLOCATION, "decoded allocation rejected", statusOverride = admission.statusRevision)
                return
            }
            image
        } catch (err: Exception) {
            report(session, Rejection.DECODE, "PNG probe/decode failed", err, admission.statusRevision)
            return
        }
        val admitted = gate.withLock {
            val position = session.latestPosition
            if (!validWorkLocked(admission.token) || work != null || position == null) false else {
                pendingImage = CursorShape(decoded.image, key.hx, key.hy, key.type, session.epoch, position)
                work = admission.token
                true
            }
        }
        if (admitted) postImage(admission.token)
    }

    private fun validBounds(width: Int, height: Int, key: ShapeKey): Boolean =
        width in 1..MAX_CURSOR_EDGE && height in 1..MAX_CURSOR_EDGE &&
            key.hx in 0 until width && key.hy in 0 until height

    private fun requestHide(session: Session) {
        val token = gate.withLock {
            if (physical !== session && current !== session) return
            imageRevision++
            pendingImage = null
            desiredHide = if (bitmapListener == null) null else ImageWork(session.epoch, lifecycle, bitmapRevision, imageRevision, true)
            takeHideLocked()
        }
        token?.let { postImage(it) }
    }

    private fun takeHideLocked(): ImageWork? {
        if (work != null) return null
        val token = desiredHide ?: return null
        desiredHide = null
        if (!validWorkLocked(token)) return null
        work = token
        return token
    }

    private fun validWorkLocked(token: ImageWork): Boolean =
        token.life == lifecycle && token.listener == bitmapRevision && token.imageRevision == imageRevision &&
            (token.hide || (current?.epoch == token.epoch && current?.cancelled == false))

    private fun postImage(token: ImageWork) {
        // The queued closure retains only this owner and scalar tokens, never image/encoded/listener payloads.
        if (enqueue(Runnable { deliver(token) }, 0L)) return
        val session = gate.withLock {
            if (work === token && !inFlight) { work = null; pendingImage = null }
            physical?.takeIf { it.epoch == token.epoch }
        }
        session?.let { report(it, Rejection.POST, "image delivery post rejected") }
    }

    private fun deliver(token: ImageWork) {
        var payload: CursorShape<ImageT>? = null
        val callback = gate.withLock {
            if (work !== token) return
            if (!validWorkLocked(token)) null else {
                payload = pendingImage
                if (!token.hide && payload == null) null else {
                    pendingImage = null
                    inFlight = true
                    if (!token.hide) needsClear = true
                    bitmapListener
                }
            }
        }
        var delivered = false
        try {
            if (callback != null) {
                callback.invoke(payload)
                delivered = true
            }
        } catch (err: Exception) {
            gate.withLock { physical?.takeIf { it.epoch == token.epoch } }?.let { report(it, Rejection.CALLBACK, "image callback failed", err) }
        } finally {
            val next = gate.withLock {
                if (work !== token) null else {
                    if (delivered && validWorkLocked(token)) needsClear = !token.hide
                    work = null
                    pendingImage = null
                    inFlight = false
                    takeHideLocked()
                }
            }
            next?.let { postImage(it) }
        }
    }

    private fun queuePosition(session: Session, position: MicrosoftCursorPackets.Message.Position) {
        val revision = gate.withLock {
            if (current !== session || session.cancelled) return
            session.latestPosition = position
            if (positionListener == null) return
            positionRevision
        }
        val epoch = session.epoch
        val life = session.life
        if (!enqueue(Runnable {
            val listener = gate.withLock { if (lifecycle == life && current?.epoch == epoch && positionRevision == revision) positionListener else null }
            try { listener?.invoke(epoch, position.x, position.y) } catch (err: Exception) {
                gate.withLock { current?.takeIf { it.epoch == epoch } }?.let { report(it, Rejection.CALLBACK, "position callback failed", err) }
            }
        }, 0L)) report(session, Rejection.POST, "position post rejected")
    }

    private fun report(session: Session, reason: Rejection, detail: String, error: Exception? = null, statusOverride: Long? = null) {
        val token = gate.withLock {
            if (!session.reported.add(reason)) return
            when {
                current === session -> StatusToken(session.life, statusOverride ?: statusRevision)
                physical === session -> StatusToken(session.retirementLife, statusOverride ?: session.retirementStatusRevision)
                else -> null
            }
        }
        val message = "hardware cursor epoch=${session.epoch} $detail"
        Log.w(TAG, message, error)
        token?.let { emitStatus(it, message) }
    }

    private fun emitStatus(token: StatusToken, message: String) {
        if (!gate.withLock { lifecycle == token.life && statusRevision == token.listener && statusListener != null }) return
        if (!enqueue(Runnable {
            val listener = gate.withLock { if (lifecycle == token.life && statusRevision == token.listener) statusListener else null }
            try { listener?.invoke(message) } catch (err: Exception) { Log.w(TAG, "cursor status callback failed", err) }
        }, 0L)) Log.w(TAG, "cursor status post rejected")
    }

    private fun enqueue(task: Runnable, delayMs: Long): Boolean = try {
        post(task, delayMs)
    } catch (err: Exception) {
        val first = gate.withLock {
            if (postFailureLogged) false else { postFailureLogged = true; true }
        }
        if (first) Log.w(TAG, "cursor post failed", err)
        false
    }
}
