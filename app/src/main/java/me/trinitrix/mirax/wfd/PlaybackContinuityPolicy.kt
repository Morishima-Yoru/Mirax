package me.trinitrix.mirax.wfd

import me.trinitrix.mirax.wfd.rtsp.WfdRtpReader

/**
 * Single rule table for RTP gaps, media damage and playout evictions.
 * Preserves the proven recovery choices while keeping the classification out of the pump.
 */
internal object PlaybackContinuityPolicy {
    /** Effects requested by one reader continuity event. */
    internal data class Action(
        val videoEviction: Boolean = false,
        val audioEviction: Boolean = false,
        val videoRecovery: Boolean = false,
        val sourceChange: Boolean = false,
    )

    /** @return The ordered effects for one reader event. */
    fun actionFor(event: WfdRtpReader.Event): Action = when (event) {
        WfdRtpReader.Event.VIDEO_EVICTED -> Action(videoEviction = true, videoRecovery = true)
        WfdRtpReader.Event.AUDIO_EVICTED -> Action(audioEviction = true)
        WfdRtpReader.Event.RTP_GAP,
        WfdRtpReader.Event.MEDIA_DAMAGE,
        WfdRtpReader.Event.VIDEO_DAMAGE -> Action(videoRecovery = true)
        WfdRtpReader.Event.SOURCE_CHANGED -> Action(sourceChange = true)
        WfdRtpReader.Event.AUDIO_DAMAGE -> Action()
    }

    /** @return True when an arrival gap is large enough and not throttled for logging. */
    fun shouldLogRtpGap(gapMs: Long, sinceLastLogMs: Long): Boolean =
        gapMs >= 80L && sinceLastLogMs >= 200L
}
