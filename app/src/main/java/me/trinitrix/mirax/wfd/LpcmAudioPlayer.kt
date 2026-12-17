package me.trinitrix.mirax.wfd

import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.media.AudioTimestamp
import android.util.Log
import java.util.ArrayDeque
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.yield
import me.trinitrix.mirax.wfd.rtsp.MpegTsDepacketizer

/** Observes accepted PCM on the playback worker. Do not mutate or retain the borrowed buffer. */
internal typealias PcmObserver = (pcm: ByteArray, offset: Int, length: Int) -> Unit

/**
 * Sends stereo 48 kHz PCM16 through one physical owner and one latest requested session.
 *
 * @param onFailure background diagnostic observer; never invoked under the lifecycle lock.
 * @param nowNanos monotonic clock for elapsed no-progress time.
 * @param waitForRetry cancellable backpressure wait, normally one millisecond.
 * @param createOutput factory invoked only after confirmed retirement of the previous owner.
 */
internal class LpcmAudioPlayer(
    private val onFailure: (Failure) -> Unit = {},
    private val nowNanos: () -> Long = System::nanoTime,
    private val waitForRetry: suspend () -> Unit = { delay(1) },
    private val createOutput: () -> PcmOutput = { AndroidPcmOutput() },
) {
    /** Identifies a rejected operation without changing any connection state. */
    data class Failure(
        val sessionId: Long,
        val reason: FailureReason,
        val detail: String,
        val cause: Exception? = null,
        val ownerSessionId: Long = sessionId,
    )

    /** Distinguishes data errors, native failures and unconfirmed ownership. */
    enum class FailureReason {
        INVALID_INPUT, FACTORY_FAILED, START_REJECTED, START_FAILED,
        INVALID_WRITE, WRITE_FAILED, NO_PROGRESS,
        INIT_TIMEOUT, WRITER_TIMEOUT, CLOSE_TIMEOUT, CLOSE_FAILED, OWNER_UNAVAILABLE,
    }

    /** Holds only this request's queue; a rejected request cannot be revived by late cleanup. */
    private class Session(val id: Long, val blockedBy: Long?, val onAccepted: PcmObserver? = null) {
        val frames = ArrayDeque<AudioBlock>()
        val ready = Channel<Unit>(Channel.CONFLATED)
        val diagnostics = AudioDiagnosticState(id)
        var presentationClock: PresentationClock? = null
        var source: String? = null

        /** Discards the actual queue, not just its notification. */
        fun cancel() = synchronized(this) {
            presentationClock?.audioStopped()
            presentationClock = null
            frames.clear()
            ready.cancel()
        }
    }

    /** Retains separately supervised native workers until their actual completion. */
    private class Owner(val session: Session) {
        var initialization: Deferred<Initialization>? = null
        var writer: Job? = null
        var closing: Deferred<Exception?>? = null
        var initialized: Initialization? = null
        var initObserved = false
        var writerObserved = false
        var closeObserved = false
        var closeFailed = false
        var quarantined = false
        var muteApplied: Boolean? = null
    }

    /** Keeps a known output even when start fails, so it still has one cleanup owner. */
    private data class Initialization(val output: PcmOutput?, val failure: Failure?)

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val wakeup = Channel<Unit>(Channel.CONFLATED)
    @Volatile private var desired: Session? = null
    private var owner: Owner? = null
    private var nextSessionId = 0L
    /** Latest requested mute; applied to the owned output on the lifecycle path only. */
    @Volatile private var muted = false

    init {
        scope.launch {
            for (signal in wakeup) {
                while (reconcile()) { /* Drain only the latest desired state. */ }
            }
        }
    }

    /** Requests playback and publishes its bounded queue before asynchronous initialization. */
    fun start(onAccepted: PcmObserver? = null) {
        synchronized(this) {
            desired?.cancel()
            desired = Session(++nextSessionId, owner?.takeIf { it.quarantined }?.session?.id, onAccepted)
            owner?.writer?.cancel()
            wakeup.trySend(Unit)
        }
    }
    /**
     * Queues aligned PCM in 10 ms blocks with the existing 12-block overflow policy.
     *
     * @param pcm 48 kHz stereo PCM16 in little-endian byte order.
     * @param sourcePts90k Nullable native 33-bit 90 kHz PES PTS for the first frame.
     * @param expectedSessionId Rejects stale callers after restart; null accepts the current session.
     * @param source Source identity label; a replacement invalidates clock associations.
     * @param presentationClock Shared PLAY clock; a session accepts one clock for its lifetime.
     */
    fun submit(
        pcm: ByteArray,
        sourcePts90k: Long? = null,
        expectedSessionId: Long? = null,
        source: String? = null,
        presentationClock: PresentationClock? = null,
    ) {
        if (pcm.isEmpty()) return
        val session = desired ?: return
        if (pcm.size % PCM_FRAME_BYTES != 0) {
            scope.launch { report(Failure(session.id, FailureReason.INVALID_INPUT, "Unaligned PCM: ${pcm.size} bytes")) }
            return
        }
        if (expectedSessionId != null && expectedSessionId != session.id) return
        var dropped = false
        for (offset in pcm.indices step PCM_BLOCK_BYTES) {
            val bytes = if (pcm.size <= PCM_BLOCK_BYTES) pcm else
                pcm.copyOfRange(offset, minOf(offset + PCM_BLOCK_BYTES, pcm.size))
            synchronized(session) {
                if (desired !== session) return
                if (presentationClock != null) {
                    if (session.presentationClock == null) session.presentationClock = presentationClock
                    if (session.presentationClock !== presentationClock) return
                }
                val clock = session.presentationClock
                if (session.source != null && session.source != source) {
                    clock?.reset(AudioObservationReason.SOURCE_CHANGED)
                }
                session.source = source
                if (session.frames.size == MAX_BUFFERED_FRAMES) {
                    session.frames.removeFirst()
                    session.diagnostics.dropped()
                    clock?.reset(AudioObservationReason.SOURCE_DISCONTINUITY)
                    dropped = true
                }
                val pts = sourcePts90k?.takeIf { it in 0 until PTS_LIMIT }
                val block = AudioBlock(bytes, nowNanos(), pts, offset / PCM_FRAME_BYTES, source)
                val ticket = clock?.submitAudio(block.sourceTicks8, bytes.size / PCM_FRAME_BYTES)
                session.frames.addLast(if (ticket == null) block else block.copy(playoutEpoch = ticket))
                session.diagnostics.enqueued(pts, source)
                session.ready.trySend(Unit)
            }
        }
        if (dropped) Log.w(TAG, "Audio queue overflow; dropping stale samples")
    }

    /** @return current real-queue accounting and cached observations, with no native I/O. */
    fun snapshot(): AudioDiagnosticSnapshot? {
        val session = desired ?: return null
        return synchronized(session) {
            if (desired !== session) null else session.diagnostics.snapshot(session.frames, nowNanos())
        }
    }

    /** Cancels this request without waiting for initialization, writing or native cleanup. */
    fun stop() {
        synchronized(this) {
            desired?.cancel()
            desired = null
            owner?.writer?.cancel()
            wakeup.trySend(Unit)
        }
    }

    /**
     * Requests mute on the owned output; survives replacement since the value is kept.
     *
     * @param value true silences playback on the next owned write boundary.
     */
    fun setMuted(value: Boolean) {
        muted = value
        val session = desired ?: return
        synchronized(session) {
            if (desired === session) session.diagnostics.setMuted(value)
        }
        scope.launch { applyMuteToOwned(value) }
    }

    /** Applies one requested value on the single reconcile-adjacent path, coalescing stale values. */
    private suspend fun applyMuteToOwned(value: Boolean) {
        if (value != muted) return
        val current = synchronized(this) { owner } ?: return
        val output = current.initialized?.output ?: return
        if (value != muted) return
        if (current.quarantined || desired !== current.session) return
        synchronized(this) {
            if (current.muteApplied == value) return
            current.muteApplied = value
        }
        try {
            output.setMuted(value)
        } catch (err: Exception) {
            Log.w(TAG, "Audio setMuted failed", err)
        }
    }
    /** @return true when the serialized lifecycle can immediately advance again. */
    private suspend fun reconcile(): Boolean {
        val blocked = synchronized(this) {
            desired?.takeIf { it.blockedBy != null || owner?.quarantined == true }?.also {
                it.cancel()
                desired = null
            }
        }
        if (blocked != null) {
            report(
                Failure(
                    blocked.id, FailureReason.OWNER_UNAVAILABLE, "Previous output is unconfirmed",
                    ownerSessionId = blocked.blockedBy ?: owner?.session?.id ?: blocked.id,
                ),
            )
            return true
        }
        val current = synchronized(this) {
            owner ?: desired?.let { Owner(it).also { next -> owner = next } }
        } ?: return false
        val init = current.initialization ?: scope.async { initialize(current.session) }.also {
            current.initialization = it
            it.invokeOnCompletion { wakeup.trySend(Unit) }
        }
        val initDone = observe(current, init, FailureReason.INIT_TIMEOUT, current.initObserved)
        current.initObserved = true
        if (!initDone) return false
        val initialized = current.initialized ?: init.await().also {
            current.initialized = it
            it.failure?.let { failure ->
                discard(current.session)
                report(failure)
                if (it.output == null) quarantine(current)
            }
        }
        val output = initialized.output ?: return false
        synchronized(current.session) {
            if (desired === current.session) {
                current.session.diagnostics.outputInitialized()
                current.session.diagnostics.setMuted(muted)
            }
        }
        if (initialized.failure == null && !current.quarantined && desired === current.session) {
            if (current.muteApplied != muted) {
                current.muteApplied = muted
                try {
                    output.setMuted(muted)
                } catch (err: Exception) {
                    Log.w(TAG, "Audio setMuted failed", err)
                }
            }
        }
        if (initialized.failure == null && !current.quarantined && desired === current.session && current.writer == null) {
            val writer = scope.launch(start = CoroutineStart.LAZY) { play(output, current.session) }
            synchronized(this) {
                current.writer = writer
                if (desired !== current.session) writer.cancel()
            }
            writer.invokeOnCompletion { wakeup.trySend(Unit) }
            writer.start()
        }
        val writer = current.writer
        if (writer != null && !writer.isCompleted && desired === current.session && !current.quarantined) return false
        discard(current.session)
        writer?.cancel()
        if (writer != null) {
            val writerDone = observe(current, writer, FailureReason.WRITER_TIMEOUT, current.writerObserved)
            current.writerObserved = true
            if (!writerDone) return false
        }
        if (current.closeFailed) return false
        val close = current.closing ?: scope.async {
            try {
                output.close()
                null
            } catch (err: Exception) {
                err
            }
        }.also {
            current.closing = it
            it.invokeOnCompletion { wakeup.trySend(Unit) }
        }
        val closeDone = observe(current, close, FailureReason.CLOSE_TIMEOUT, current.closeObserved)
        current.closeObserved = true
        if (!closeDone) return false
        val closeFailure = close.await()
        if (closeFailure != null) {
            current.closeFailed = true
            quarantine(current)
            report(Failure(current.session.id, FailureReason.CLOSE_FAILED, "Output close failed", closeFailure))
            return true
        }
        synchronized(this) { if (owner === current) owner = null }
        return true
    }

    /** @return initialization result, retaining the original failure and any known output. */
    private fun initialize(session: Session): Initialization {
        val output = try {
            createOutput()
        } catch (err: Exception) {
            return Initialization(null, Failure(session.id, FailureReason.FACTORY_FAILED, "Output factory failed", err))
        }
        return try {
            if (output.start()) Initialization(output, null) else
                Initialization(output, Failure(session.id, FailureReason.START_REJECTED, "Output start returned false"))
        } catch (err: Exception) {
            Initialization(output, Failure(session.id, FailureReason.START_FAILED, "Output start failed", err))
        }
    }

    /**
     * Bounds observation, not the separately supervised native operation itself.
     *
     * @return true only after the retained worker has fully exited.
     */
    private suspend fun observe(current: Owner, worker: Job, reason: FailureReason, observed: Boolean): Boolean {
        if (worker.isCompleted) return true
        if (observed) return false
        if (withTimeoutOrNull(STAGE_WAIT_MS) { worker.join(); true } == true) return true
        quarantine(current)
        report(Failure(current.session.id, reason, "${reason.name}: completion unconfirmed after $STAGE_WAIT_MS ms"))
        return false
    }

    /** Rejects the waiting request; late completion may clean only the retained owner. */
    private fun quarantine(current: Owner) {
        val rejected = synchronized(this) {
            current.quarantined = true
            desired?.also {
                it.cancel()
                desired = null
                current.writer?.cancel()
            }
        }
        if (rejected != null && rejected !== current.session) {
            report(
                Failure(
                    rejected.id, FailureReason.OWNER_UNAVAILABLE, "Previous output is unconfirmed",
                    ownerSessionId = current.session.id,
                ),
            )
        }
    }

    /** Discards only this session, never a replacement's pending PCM. */
    private fun discard(session: Session) {
        synchronized(this) {
            session.cancel()
            if (desired === session) desired = null
        }
    }
    /** Writes exact positive prefixes; the lifecycle alone owns close after writer completion. */
    private suspend fun play(output: PcmOutput, session: Session) {
        try {
            for (signal in session.ready) {
                while (true) {
                    val block = synchronized(session) {
                        if (desired !== session) null else session.frames.pollFirst()?.also {
                            session.diagnostics.inFlightBytes = it.pcm.size
                        }
                    } ?: break
                    val step = synchronized(session) {
                        session.presentationClock?.takeAudioCorrection(
                            block.playoutEpoch, block.sourceTicks8, block.pcm.size / PCM_FRAME_BYTES,
                        ) ?: 0
                    }
                    if (step > 0) {
                        val silence = block.copy(pcm = ByteArray(step * PCM_FRAME_BYTES), sourcePts90k = null)
                        if (!writeBlock(output, session, silence, step)) return
                    }
                    if (!writeBlock(output, session, block, minOf(step, 0))) return
                }
            }
        } catch (err: CancellationException) {
            throw err
        } catch (err: Exception) {
            discard(session)
            report(Failure(session.id, FailureReason.WRITE_FAILED, "PCM write failed", err))
        }
    }

    /** Writes one real or inserted block with the same partial-write and cancellation rules. */
    private suspend fun writeBlock(output: PcmOutput, session: Session, block: AudioBlock, step: Int): Boolean {
        val played = if (step < 0) block.copy(
            pcm = block.pcm.copyOfRange(-step * PCM_FRAME_BYTES, block.pcm.size),
            sourceFrameOffset = block.sourceFrameOffset - step,
        ) else block
        val pcm = played.pcm
        synchronized(session) {
            if (desired !== session) return false
            session.diagnostics.inFlightBytes = pcm.size
        }
        var offset = 0
        var zeros = 0
        var zeroSince: Long? = null
        while (offset < pcm.size) {
            currentCoroutineContext().ensureActive()
            val remaining = pcm.size - offset
            val startedAt = nowNanos()
            val written = output.write(pcm, offset, remaining)
            val returnedAt = nowNanos()
            if (written < 0 || written > remaining || written % PCM_FRAME_BYTES != 0) {
                discard(session)
                report(Failure(session.id, FailureReason.INVALID_WRITE, "Invalid write result: $written for $remaining bytes"))
                return false
            }
            synchronized(session) {
                if (desired === session) {
                    val firstFrame = session.diagnostics.acceptedFrames
                    session.diagnostics.written(played, offset + written, written, startedAt, returnedAt)
                    if (written > 0) {
                        val frames = written / PCM_FRAME_BYTES
                        session.presentationClock?.audioWritten(
                            played.playoutEpoch,
                            played.sourceTicks8?.plus(offset / PCM_FRAME_BYTES * PresentationClock.PCM_FRAME_TICKS8),
                            firstFrame,
                            frames,
                            if (step > 0) frames else if (offset == 0) step else 0,
                        )
                    }
                }
            }
            if (written > 0 && desired === session) {
                try {
                    session.onAccepted?.invoke(pcm, offset, written)
                } catch (err: Exception) {
                    Log.w(TAG, "PCM acceptance observer failed", err)
                }
            }
            observeClock(output, session, returnedAt)
            if (written == 0) {
                val now = nowNanos()
                val since = zeroSince ?: now.also { zeroSince = it }
                zeros++
                if (zeros >= MAX_ZERO_WRITES || now - since >= NO_PROGRESS_NANOS) {
                    discard(session)
                    val underrun = try {
                        (output.observeClock() as? PcmClockObservation.Sample)?.underrunCount
                    } catch (_: Exception) {
                        null
                    }
                    val detail = if (underrun != null) {
                        "PCM output made no progress (underruns=$underrun)"
                    } else {
                        "PCM output made no progress"
                    }
                    report(Failure(session.id, FailureReason.NO_PROGRESS, detail))
                    return false
                }
                waitForRetry()
            } else {
                offset += written
                zeros = 0
                zeroSince = null
                yield()
            }
        }
        return true
    }

    /** Observes only on the retained writer, so close cannot race a clock call. */
    private fun observeClock(output: PcmOutput, session: Session, now: Long) {
        val revision = synchronized(session) {
            if (desired !== session) return
            val previous = session.diagnostics.clock
            session.diagnostics.prepareObservation(now) ?: run {
                if (session.diagnostics.clock !== previous) session.presentationClock?.reset(AudioObservationReason.BACKWARD_TIME)
                return
            }
        }
        val observation = try {
            output.observeClock()
        } catch (err: Exception) {
            Log.w(TAG, "Audio clock observation failed", err)
            PcmClockObservation.Unavailable(AudioObservationReason.OBSERVATION_FAILED)
        }
        val observedAt = nowNanos()
        synchronized(session) {
            if (desired === session && session.diagnostics.revision == revision) {
                session.diagnostics.observed(observation, observedAt)
                session.presentationClock?.audioObserved(session.diagnostics.clock, observation)
            }
        }
    }

    /** Logs and forwards diagnostics outside lifecycle locks on a background worker. */
    private fun report(failure: Failure) {
        Log.w(TAG, "Audio session=${failure.sessionId} owner=${failure.ownerSessionId} ${failure.reason}: ${failure.detail}", failure.cause)
        try {
            onFailure(failure)
        } catch (err: Exception) {
            Log.e(TAG, "Audio failure observer failed", err)
        }
    }

    internal companion object {
        private const val TAG = "MiraxAudio"
        private const val PCM_FRAME_BYTES = 4
        // Keep each PCM block at most 10 ms so the bounded queue cannot exceed 120 ms.
        private const val PCM_BLOCK_BYTES = 1_920
        private const val MAX_BUFFERED_FRAMES = 12
        private const val PTS_LIMIT = 1L shl 33
        const val PCM_CAPACITY_MS = MAX_BUFFERED_FRAMES * 10L
        private const val STAGE_WAIT_MS = 120L
        private const val MAX_ZERO_WRITES = 120
        private const val NO_PROGRESS_NANOS = 120_000_000L
    }
}

/** Android audio-output seam for playing PCM and observing playback during tests. */
internal interface PcmOutput {
    /** @return true if the output started successfully. */
    fun start(): Boolean

    /**
     * Writes PCM cooperatively without blocking; zero indicates temporary backpressure.
     *
     * @param pcm 48 kHz stereo PCM16 samples.
     * @param offset first byte to play.
     * @param length number of bytes to play.
     * @return number of PCM bytes accepted, or an error code.
     */
    fun write(pcm: ByteArray, offset: Int, length: Int): Int

    /** @return optional estimated presented/committed pair; legacy outputs remain unavailable. */
    fun observeClock(): PcmClockObservation = PcmClockObservation.Unavailable(AudioObservationReason.UNSUPPORTED)

    /** Applies volume mute on the owned track; fakes may ignore. */
    fun setMuted(muted: Boolean) {}

    /** Releases the output after playback or cancellation. */
    fun close()
}
/** Streams PCM to the device's media audio track. */
internal class AndroidPcmOutput(
    private val audioFocus: AudioFocusOwner = SystemAudioFocusOwner,
) : PcmOutput {
    private var track: AudioTrack? = null
    private var localReleaseFailure: Exception? = null
    private var muted = false

    /**
     * Computes a 2x playback buffer without overflowing Int.
     *
     * @param minBufferSize platform minimum in bytes, already validated positive.
     * @return doubled size clamped to Int.MAX_VALUE.
     */
    internal fun doubledBufferSize(minBufferSize: Int): Int =
        minOf(minBufferSize.toLong() * 2, Int.MAX_VALUE.toLong()).toInt()

    /** @return true if the device's audio track is playing. */
    override fun start(): Boolean {
        val minBufferSize = AudioTrack.getMinBufferSize(
            48_000, AudioFormat.CHANNEL_OUT_STEREO, AudioFormat.ENCODING_PCM_16BIT,
        )
        check(minBufferSize > 0) { "AudioTrack buffer size unavailable: $minBufferSize" }
        val next = AudioTrack.Builder()
            .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).build())
            .setAudioFormat(
                AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(48_000)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO)
                    .build(),
            )
            .setBufferSizeInBytes(doubledBufferSize(minBufferSize))
            .setTransferMode(AudioTrack.MODE_STREAM)
            .build()
        try {
            check(next.state == AudioTrack.STATE_INITIALIZED) { "AudioTrack failed to initialize" }
            applyMute(next, muted)
            next.play()
            audioFocus.request()
        } catch (err: Exception) {
            try {
                next.release()
            } catch (cleanup: Exception) {
                localReleaseFailure = cleanup
                err.addSuppressed(cleanup)
            }
            throw err
        }
        track = next
        return true
    }

    /**
     * Writes PCM through AudioTrack.
     *
     * @param pcm 48 kHz stereo PCM16 samples.
     * @param offset first byte to play.
     * @param length number of bytes to play.
     * @return number of bytes accepted by Android, or an AudioTrack error code.
     */
    override fun write(pcm: ByteArray, offset: Int, length: Int): Int =
        track?.write(pcm, offset, length, AudioTrack.WRITE_NON_BLOCKING) ?: AudioTrack.ERROR_INVALID_OPERATION

    /** @return an optional sampled route and MONOTONIC estimated presented/committed pair. */
    override fun observeClock(): PcmClockObservation {
        val current = track ?: return PcmClockObservation.Unavailable(AudioObservationReason.TIMESTAMP_UNAVAILABLE)
        val beforeRoute = current.routedDevice?.id
        val timestamp = AudioTimestamp()
        val underruns = try {
            current.underrunCount
        } catch (_: Exception) {
            null
        }
        if (!current.getTimestamp(timestamp)) {
            return PcmClockObservation.Unavailable(AudioObservationReason.TIMESTAMP_UNAVAILABLE)
        }
        val afterRoute = current.routedDevice?.id
        if (beforeRoute != afterRoute) return PcmClockObservation.Unavailable(AudioObservationReason.ROUTE_CHANGED)
        return PcmClockObservation.Sample(
            framePosition32 = timestamp.framePosition,
            nanoTime = timestamp.nanoTime,
            route = afterRoute?.let { "AudioDeviceInfo.id=$it" },
            underrunCount = underruns,
        )
    }

    /** Silences or restores only the owned track volume. */
    override fun setMuted(muted: Boolean) {
        this.muted = muted
        track?.let { applyMute(it, muted) }
    }

    private fun applyMute(track: AudioTrack, muted: Boolean) {
        val volume = if (muted) 0f else 1f
        track.setVolume(volume)
    }

    /** Pauses, discards buffered audio, and releases the track. */
    override fun close() {
        try {
            audioFocus.abandon()
        } catch (err: Exception) {
            Log.w(TAG, "Audio focus abandon failed", err)
        }
        localReleaseFailure?.let { throw it }
        val current = track ?: return
        track = null
        var failure: Exception? = null
        try {
            current.pause()
            current.flush()
        } catch (err: Exception) {
            failure = err
        }
        try {
            current.release()
        } catch (err: Exception) {
            val previous = failure
            if (previous == null) failure = err else previous.addSuppressed(err)
        }
        failure?.let { throw it }
    }

    private companion object {
        const val TAG = "MiraxAudio"
    }
}

/** Minimal AudioFocus seam so unit tests inject a fake without a Context. */
internal interface AudioFocusOwner {
    fun request()
    fun abandon()
}

/** No-op until a Context seam is provided; real request needs AudioManager. */
internal object SystemAudioFocusOwner : AudioFocusOwner {
    /** Held only to build one focus request when a manager becomes available. */
    @Volatile var audioManager: AudioManager? = null
    private var focusRequest: AudioFocusRequest? = null

    override fun request() {
        val manager = audioManager ?: return
        val request = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
            .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).build())
            .build()
        focusRequest = request
        manager.requestAudioFocus(request)
    }

    override fun abandon() {
        val manager = audioManager
        val request = focusRequest
        focusRequest = null
        if (manager != null && request != null) {
            manager.abandonAudioFocusRequest(request)
        }
    }
}

/** Hands a demux sample's exact bytes and nullable source PTS to the playback owner. */
internal fun submitAudioSample(
    player: LpcmAudioPlayer,
    sample: MpegTsDepacketizer.Sample,
    sessionId: Long? = null,
    source: String? = null,
    presentationClock: PresentationClock? = null,
) {
    player.submit(sample.bytes, sample.pts90kHz, sessionId, source, presentationClock)
}
