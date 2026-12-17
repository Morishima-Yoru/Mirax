package me.trinitrix.mirax.wfd

import java.util.concurrent.atomic.AtomicLong

/**
 * Lock-free snapshot of playback diagnostics shared by the RTP reader, demux,
 * RTSP feedback and the decoder's periodic stats line.
 *
 * Writers publish volatile fields and atomic counters from their pipeline threads;
 * the decoder reads them once per stats interval, so nothing here blocks on the hot path.
 */
class PlaybackTelemetry {
    private val videoEvictionCount = AtomicLong()
    private val audioEvictionCount = AtomicLong()
    private val unboundedVideoPesCount = AtomicLong()
    private val maxPesCompletionMsValue = AtomicLong()

    val videoEvictions: Long get() = videoEvictionCount.get()

    val audioEvictions: Long get() = audioEvictionCount.get()

    @Volatile
    var playoutDepthMs: Long = 0L

    val unboundedVideoPes: Long get() = unboundedVideoPesCount.get()

    val maxPesCompletionMs: Long get() = maxPesCompletionMsValue.get()

    @Volatile
    var bitrateCapTargetBps: Long = 0L

    @Volatile
    var bitrateCapReason: String = "none"

    @Volatile
    var lastIdrReason: String = "none"

    @Volatile
    var idrToKeyframeMs: Long = 0L

    /** Record one playout queue eviction on the reader thread. */
    fun recordEviction(audio: Boolean) {
        if (audio) audioEvictionCount.incrementAndGet() else videoEvictionCount.incrementAndGet()
    }

    /** Publish the current pacer depth in milliseconds. */
    fun recordPlayoutDepthMs(depthMs: Long) {
        playoutDepthMs = depthMs
    }

    /**
     * Record one completed video PES.
     *
     * @param unbounded Whether the PES declared length 0 and waited for the next PUSI.
     * @param completionMs Arrival-to-completion lag for that PES.
     */
    fun recordPesCompletion(unbounded: Boolean, completionMs: Long) {
        if (unbounded) unboundedVideoPesCount.incrementAndGet()
        maxPesCompletionMsValue.accumulateAndGet(completionMs) { current, candidate ->
            maxOf(current, candidate)
        }
    }

    /** Record the last runtime bitrate cap request sent to the source. */
    fun recordBitrateCap(targetBps: Long, reason: String) {
        bitrateCapTargetBps = targetBps
        bitrateCapReason = reason
    }

    /** Record why the sink last requested an IDR. */
    fun recordIdrReason(reason: String) {
        lastIdrReason = reason
    }

    /** Record the latest IDR request to accepted keyframe latency. */
    fun recordIdrToKeyframeMs(latencyMs: Long) {
        idrToKeyframeMs = latencyMs
    }

    /** Clear per-PLAY diagnostics before a new media route starts. */
    fun reset() {
        videoEvictionCount.set(0L)
        audioEvictionCount.set(0L)
        unboundedVideoPesCount.set(0L)
        maxPesCompletionMsValue.set(0L)
        playoutDepthMs = 0L
        bitrateCapTargetBps = 0L
        bitrateCapReason = "none"
        lastIdrReason = "none"
        idrToKeyframeMs = 0L
    }
}
