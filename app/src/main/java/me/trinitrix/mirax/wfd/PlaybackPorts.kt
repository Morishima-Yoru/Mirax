package me.trinitrix.mirax.wfd

import java.io.Closeable
import java.io.InputStream
import java.io.OutputStream
import java.net.DatagramPacket
import java.net.InetAddress
import me.trinitrix.mirax.session.FrozenAvcOffer
import me.trinitrix.mirax.session.SessionAction
import me.trinitrix.mirax.session.VideoMode
import me.trinitrix.mirax.wfd.rtsp.MpegTsDepacketizer
import me.trinitrix.mirax.wfd.rtsp.NegotiationTrace
import me.trinitrix.mirax.wfd.rtsp.RtcpReporter
import me.trinitrix.mirax.wfd.rtsp.RtspFailure

/** Frozen M3 inputs for one per-PLAY runtime; the offer is already prepared. */
internal data class PlaybackOffer(
    val frozen: FrozenAvcOffer,
    val broadcastName: String,
    val touchEnabled: Boolean,
    val maxVideoBitrateBps: Long,
    val displaySize: WfdDisplaySize,
) {
    val modes: Set<VideoMode> get() = frozen.modes
    val preferred: VideoMode? get() = frozen.preferredMode
}

/** Run-local outcome of one RTSP/PLAY exchange. */
internal data class PlaybackResult(
    val reachedPlay: Boolean,
    val selected: VideoMode?,
    val touchEnabled: Boolean?,
    val terminalFailure: RtspFailure? = null,
)

/** One connected RTSP control socket seen through the PLAY seam. */
internal interface PlaybackSocket : Closeable {
    val remoteAddress: InetAddress?
    val input: InputStream
    val output: OutputStream
    var tcpNoDelay: Boolean
    var soTimeoutMs: Int
    val isClosed: Boolean
}

/** Reusable UDP receive storage owned by one PLAY receive thread. */
internal class PlaybackBuffer(
    val bytes: ByteArray,
    internal val datagram: DatagramPacket,
)

/** One received RTP datagram and its source identity. */
internal class PlaybackReceived(
    val length: Int,
    val address: InetAddress?,
    val port: Int,
    val packet: DatagramPacket,
)

/** One bound RTP receive socket. */
internal interface PlaybackUdpSocket : Closeable {
    val receiveBufferSize: Int
    var soTimeoutMs: Int
    val isClosed: Boolean

    fun allocateBuffer(size: Int): PlaybackBuffer

    /** @throws java.net.SocketTimeoutException when no datagram arrived within [soTimeoutMs]. */
    fun receive(buffer: PlaybackBuffer): PlaybackReceived
}

/** Optional RTCP route for one admitted PLAY. */
internal interface PlaybackRtcp : Closeable {
    fun latestFeedback(): RtcpReporter.Feedback?
    fun onRtp(packet: ByteArray, length: Int, from: InetAddress, arrivalNanos: Long)
}

/** Platform socket factory for RTP and RTCP. */
internal interface PlaybackNetwork {
    /** @return The bound RTP socket, or null when the P2P route rejected binding. */
    fun openRtp(port: Int): PlaybackUdpSocket?

    /** @return The started RTCP route, or null when unavailable. */
    fun openRtcp(localPort: Int, remotePort: Int): PlaybackRtcp?
}

/** Decoder operations used by one PLAY; [monitor] guards reset against media threads. */
internal interface PlaybackDecoder {
    val monitor: Any
    val inputFps: Int

    fun setTimestampedVsyncEnabled(enabled: Boolean)
    fun setFormat(
        width: Int,
        height: Int,
        fps: Int,
        role: PlaybackLatencyRole?,
        resolveRuntimeMode: ((Int, Int) -> VideoMode?)?,
        allowedModeUpdate: (VideoMode) -> Boolean,
    )

    fun updateLatencyRole(role: PlaybackLatencyRole)
    fun submitAccessUnit(au: ByteArray, pts90k: Long?)
    fun reset()
    fun onVideoDiscontinuity()
    fun pendingRecoveryRequest(): H264SurfaceDecoder.RecoveryRequest?
    fun markIdrRequested(request: H264SurfaceDecoder.RecoveryRequest?)
    fun setPresentationClock(clock: PresentationClock?)
}

/** Audio operations used by one PLAY; [monitor] guards lifecycle changes against the RTP thread. */
internal interface PlaybackAudio {
    val monitor: Any

    fun start(onAccepted: PcmObserver?)
    fun sessionId(): Long?
    fun setMuted(muted: Boolean)
    fun submit(sample: MpegTsDepacketizer.Sample, sessionId: Long?, source: String, clock: PresentationClock)
    fun stop()
}

/** UIBC endpoint operations used by one PLAY. */
internal interface PlaybackUibc {
    var onStatus: ((String) -> Unit)?

    fun admitEndpoint(
        endpoint: UibcTouchChannel.Endpoint,
        sourceEnable: Boolean,
        authorized: Boolean,
        physicalSize: WfdDisplaySize,
    ): Boolean

    fun withdrawEndpoint()
    fun setPictureSize(width: Int, height: Int)
    fun close()
}

/** Hardware cursor side channel used by one PLAY. */
internal interface PlaybackCursor {
    var onStatus: ((String) -> Unit)?
    fun open()
    fun close()
}

/** Session projections the PLAY runtime may read without touching settings storage. */
internal interface PlaybackPreferences {
    fun showPicture(): Boolean
    fun timestampedVsyncEnabled(): Boolean
}

/** Per-PLAY power policy handle. */
internal interface PlaybackPower : Closeable {
    val mustEnd: Boolean
    fun start()
}

/** Factory for one PLAY's power handle. */
internal interface PlaybackPowerFactory {
    fun create(): PlaybackPower
}

/** All platform adapters consumed by one PLAY runtime. */
internal class PlaybackAdapters(
    val telemetry: PlaybackTelemetry,
    val decoder: PlaybackDecoder,
    val audio: PlaybackAudio,
    val uibc: PlaybackUibc,
    val cursor: PlaybackCursor,
    val network: PlaybackNetwork,
    val preferences: PlaybackPreferences,
    val powerFactory: PlaybackPowerFactory,
)

/** Callbacks from the PLAY runtime back to the controller shell. */
internal data class PlaybackSignals(
    val onGroupDown: () -> Unit,
    val onSuperseded: () -> Unit,
)

/** Main-thread and session services supplied by the controller shell. */
internal interface PlaybackHost {
    /** True while [token] is both the current controller run and its open event-arbiter run. */
    fun ownsRun(token: SinkRunToken): Boolean

    /** True while [observation] still names the current group owner. */
    fun isCurrentOwner(observation: OwnerGroupSnapshot?): Boolean

    fun nowMs(): Long
    fun nowNanos(): Long
    fun stopSequence(): Long

    fun postMain(block: () -> Unit): Boolean
    fun postDelayed(delayMs: Long, block: () -> Unit): Boolean

    /** Atomically publishes [run] as the active client on main, returning the replaced run. */
    fun claimActiveRun(run: PlaybackRun): PlaybackClaim
    fun isActiveRun(run: PlaybackRun): Boolean
    fun clearActiveRun(run: PlaybackRun): Boolean
    fun anotherRunActive(run: PlaybackRun): Boolean

    fun admitPlay(token: SinkRunToken, bindMedia: () -> Boolean): Boolean
    fun dispatchRunAction(token: SinkRunToken, action: SessionAction): Boolean
    fun openTrace(sequence: Long): NegotiationTrace?
    fun note(token: SinkRunToken, line: String)
    fun warn(token: SinkRunToken, line: String, error: Exception? = null)
}

/** Result of claiming the controller's active client slot on main. */
internal sealed interface PlaybackClaim {
    data class Accepted(val previous: PlaybackRun?) : PlaybackClaim
    data object Rejected : PlaybackClaim
}

/** Nonblocking live-group watch for one pump. */
internal interface PlaybackGroupWatch {
    /** @return The relation once an observation is available; null while no new sample completed. */
    fun poll(nowMs: Long): SinkGroupRelation?
}
