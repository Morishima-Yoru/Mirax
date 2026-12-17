package me.trinitrix.mirax.wfd

/**
 * Lock-free snapshot of playback diagnostics shared by the RTP reader, demux,
 * RTSP feedback and the decoder's periodic stats line.
 *
 * Writers only store volatile scalars; the decoder reads them once per stats
 * interval, so nothing here allocates or blocks on the decoder hot path.
 */
class PlaybackTelemetry {
    @Volatile
    var videoEvictions: Long = 0L

    @Volatile
    var audioEvictions: Long = 0L

    @Volatile
    var playoutDepthMs: Long = 0L

    @Volatile
    var unboundedVideoPes: Long = 0L

    @Volatile
    var maxPesCompletionMs: Long = 0L

    @Volatile
    var bitrateCapTargetBps: Long = 0L

    @Volatile
    var bitrateCapReason: String = "none"

    @Volatile
    var lastIdrReason: String = "none"

    /** Record one playout queue eviction on the reader thread. */
    fun recordEviction(audio: Boolean) {
        if (audio) audioEvictions++ else videoEvictions++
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
        if (unbounded) unboundedVideoPes++
        if (completionMs > maxPesCompletionMs) maxPesCompletionMs = completionMs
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
}
