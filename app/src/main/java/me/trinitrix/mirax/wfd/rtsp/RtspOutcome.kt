package me.trinitrix.mirax.wfd.rtsp

import me.trinitrix.mirax.session.VideoMode
import me.trinitrix.mirax.wfd.PlaybackLatencyRole

/** Immutable source UIBC capability and enable state carried by effects. */
internal data class RtspUibcState(
    val port: Int = -1,
    val hidType: Int? = null,
    val desktopHidTypes: Set<Int> = emptySet(),
    val enabled: Boolean = false,
) {
    companion object {
        val NONE = RtspUibcState()
    }
}

/** Why the sink session can no longer exchange RTSP messages. */
internal enum class RtspEndReason { TEARDOWN, ERROR }

/** Ordered domain consequences of one sink RTSP transition. */
internal sealed interface RtspEffect {
    /** Applied video mode changed (pre-play M4 selection or accepted bound mode). */
    data class ModeSelected(val mode: VideoMode) : RtspEffect

    /** Source audio mute state changed. */
    data class AudioMuteChanged(val muted: Boolean) : RtspEffect

    /** Applied receiver latency role changed. */
    data class LatencyRoleChanged(val role: PlaybackLatencyRole) : RtspEffect

    /** Source UIBC capability or enable state changed. */
    data class UibcChanged(val endpoint: RtspUibcState) : RtspEffect

    /** The source accepted PLAY; media admission can start with these ports and mode. */
    data class PlaybackStarted(
        val mode: VideoMode?,
        val localRtpPort: Int,
        val localRtcpPort: Int,
        val sourceRtcpPort: Int,
        val latencyRole: PlaybackLatencyRole,
    ) : RtspEffect

    /** The active PLAY session was paused by the source. */
    data object PlaybackPaused : RtspEffect

    /** The session reached TEARDOWN or ERROR; no further exchange is expected. */
    data class SessionEnded(val reason: RtspEndReason, val failure: RtspFailure?) : RtspEffect
}

/**
 * One RTSP transition: wire replies in flush order and ordered domain effects
 * applied after a successful flush.
 *
 * Iterating this value yields [replies] so exchange callers can observe wire
 * output without reading session fields. [effects] carries domain transitions
 * and [acceptedMode] is the selection accepted by this message alone.
 */
internal class RtspOutcome(
    val replies: List<String>,
    val effects: List<RtspEffect> = emptyList(),
    val acceptedMode: VideoMode? = null,
) : List<String> by replies

/** Decision for decoder-bound runtime AVC geometry/fps adoption. */
internal data class RtspModeDecision(
    val accepted: Boolean,
    val effect: RtspEffect.ModeSelected? = null,
)

/**
 * Immutable protocol view for diagnostics and protocol tests.
 *
 * The playback pump consumes [RtspOutcome.effects] only and never reads this
 * view. Mutable state remains private to [RtspSinkSession].
 */
internal data class RtspSessionSnapshot(
    val state: String,
    val selectedMode: VideoMode?,
    val formatChosen: Boolean,
    val latencyMode: String,
    val uibcPort: Int,
    val uibcHidType: Int?,
    val uibcDesktopHidTypes: Set<Int>,
    val uibcEnabled: Boolean,
    val rtcpServerPort: Int,
    val audioMuted: Boolean,
    val terminalFailure: RtspFailure?,
)
