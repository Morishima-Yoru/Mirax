package me.trinitrix.mirax.wfd

import android.content.Context
import android.net.wifi.WifiManager
import android.os.PowerManager
import android.util.Log
import java.io.Closeable
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import me.trinitrix.mirax.MiraxApp
import me.trinitrix.mirax.session.VideoMode
import me.trinitrix.mirax.wfd.rtsp.MpegTsDepacketizer
import me.trinitrix.mirax.wfd.rtsp.RtcpChannel
import me.trinitrix.mirax.wfd.rtsp.RtcpReporter

/** Thermal policy for PLAY; no action changes the negotiated mode. */
internal enum class PlaybackThermalAction {
    NONE, WARN, END;

    companion object {
        /** @return The action for the current Android thermal [status]. */
        fun forStatus(status: Int): PlaybackThermalAction = when {
            status >= PowerManager.THERMAL_STATUS_CRITICAL -> END
            status >= PowerManager.THERMAL_STATUS_SEVERE -> WARN
            else -> NONE
        }
    }
}

/** Production [PlaybackSocket] wrapping one connected control socket. */
internal class AndroidPlaybackSocket(private val socket: Socket) : PlaybackSocket {
    override val remoteAddress: InetAddress? get() = socket.inetAddress
    override val input get() = socket.getInputStream()
    override val output get() = socket.getOutputStream()

    override var tcpNoDelay: Boolean
        get() = socket.tcpNoDelay
        set(value) {
            socket.tcpNoDelay = value
        }

    override var soTimeoutMs: Int
        get() = socket.soTimeout
        set(value) {
            socket.soTimeout = value
        }

    override val isClosed: Boolean get() = socket.isClosed
    override fun close() = socket.close()
}

/** Production [PlaybackUdpSocket] wrapping one bound RTP receive socket. */
internal class AndroidPlaybackUdpSocket(private val socket: DatagramSocket) : PlaybackUdpSocket {
    override val receiveBufferSize: Int get() = socket.receiveBufferSize

    override var soTimeoutMs: Int
        get() = socket.soTimeout
        set(value) {
            socket.soTimeout = value
        }

    override val isClosed: Boolean get() = socket.isClosed

    override fun allocateBuffer(size: Int): PlaybackBuffer {
        val bytes = ByteArray(size)
        return PlaybackBuffer(bytes, DatagramPacket(bytes, bytes.size))
    }

    override fun receive(buffer: PlaybackBuffer): PlaybackReceived {
        val packet = buffer.datagram
        packet.length = buffer.bytes.size
        socket.receive(packet)
        return PlaybackReceived(packet.length, packet.address, packet.port, packet)
    }

    override fun close() = socket.close()
}

/** Production [PlaybackRtcp] wrapping [RtcpChannel]. */
internal class AndroidPlaybackRtcp(private val channel: RtcpChannel) : PlaybackRtcp {
    override fun latestFeedback(): RtcpReporter.Feedback? = channel.stats?.latestFeedback

    override fun onRtp(packet: ByteArray, length: Int, from: InetAddress, arrivalNanos: Long) {
        channel.onRtp(packet, length, from, arrivalNanos)
    }

    override fun close() = channel.stop()
}

/** Production [PlaybackNetwork] binding RTP/RTCP on the P2P route. */
internal class AndroidPlaybackNetwork(private val context: Context?) : PlaybackNetwork {
    override fun openRtp(port: Int): PlaybackUdpSocket? {
        val socket = DatagramSocket(null)
        try {
            socket.reuseAddress = true
            socket.receiveBufferSize = 4 * 1024 * 1024
            socket.bind(InetSocketAddress(P2pNetworkBinder.localP2pAddress(), port))
            if (!P2pNetworkBinder.bind(context, socket)) {
                closeQuietly(socket)
                return null
            }
            return AndroidPlaybackUdpSocket(socket)
        } catch (err: Exception) {
            closeQuietly(socket)
            throw err
        }
    }

    override fun openRtcp(localPort: Int, remotePort: Int): PlaybackRtcp? {
        val channel = RtcpChannel()
        if (!channel.start(localPort, remotePort, context)) return null
        return AndroidPlaybackRtcp(channel)
    }

    private fun closeQuietly(closeable: Closeable?) {
        try {
            closeable?.close()
        } catch (_: Exception) {
        }
    }
}

/** Production [PlaybackDecoder] delegating to the shared [H264SurfaceDecoder]. */
internal class AndroidPlaybackDecoder(private val decoder: H264SurfaceDecoder) : PlaybackDecoder {
    override val monitor: Any get() = decoder
    override val inputFps: Int get() = decoder.inputFps

    override fun setTimestampedVsyncEnabled(enabled: Boolean) {
        decoder.setTimestampedVsyncEnabled(enabled)
    }

    override fun setFormat(
        width: Int,
        height: Int,
        fps: Int,
        role: PlaybackLatencyRole?,
        resolveRuntimeMode: ((Int, Int) -> VideoMode?)?,
        allowedModeUpdate: (VideoMode) -> Boolean,
    ) {
        decoder.setFormat(width, height, fps, role, resolveRuntimeMode, allowedModeUpdate)
    }

    override fun updateLatencyRole(role: PlaybackLatencyRole) = decoder.updateLatencyRole(role)
    override fun submitAccessUnit(au: ByteArray, pts90k: Long?) = decoder.submitAccessUnit(au, pts90k)
    override fun reset() = decoder.reset()
    override fun onVideoDiscontinuity() = decoder.onVideoDiscontinuity()
    override fun pendingRecoveryRequest(): H264SurfaceDecoder.RecoveryRequest? = decoder.pendingRecoveryRequest()
    override fun markIdrRequested(request: H264SurfaceDecoder.RecoveryRequest?) = decoder.markIdrRequested(request)
    override fun setPresentationClock(clock: PresentationClock?) = decoder.setPresentationClock(clock)
}

/** Production [PlaybackAudio] delegating to the shared [LpcmAudioPlayer]. */
internal class AndroidPlaybackAudio(private val player: LpcmAudioPlayer) : PlaybackAudio {
    override val monitor: Any get() = player

    override fun start(onAccepted: PcmObserver?) {
        player.start(onAccepted)
    }

    override fun sessionId(): Long? = player.snapshot()?.sessionId
    override fun setMuted(muted: Boolean) = player.setMuted(muted)

    override fun submit(
        sample: MpegTsDepacketizer.Sample,
        sessionId: Long?,
        source: String,
        clock: PresentationClock,
    ) {
        submitAudioSample(player, sample, sessionId, source, clock)
    }

    override fun stop() = player.stop()
}

/** Production [PlaybackUibc] delegating to the shared UIBC touch channel. */
internal object AndroidPlaybackUibc : PlaybackUibc {
    override var onStatus: ((String) -> Unit)?
        get() = UibcTouchChannel.onStatus
        set(value) {
            UibcTouchChannel.onStatus = value
        }

    override fun admitEndpoint(
        endpoint: UibcTouchChannel.Endpoint,
        sourceEnable: Boolean,
        authorized: Boolean,
        physicalSize: WfdDisplaySize,
    ): Boolean = UibcTouchChannel.admitEndpoint(endpoint, sourceEnable, authorized, physicalSize)

    override fun withdrawEndpoint() = UibcTouchChannel.withdrawEndpoint()
    override fun setPictureSize(width: Int, height: Int) = UibcTouchChannel.setPictureSize(width, height)
    override fun close() = UibcTouchChannel.close()
}

/** Production [PlaybackCursor] delegating to [MicrosoftCursorChannel]. */
internal class AndroidPlaybackCursor(private val context: Context?) : PlaybackCursor {
    override var onStatus: ((String) -> Unit)?
        get() = MicrosoftCursorChannel.onStatus
        set(value) {
            MicrosoftCursorChannel.onStatus = value
        }

    override fun open() = MicrosoftCursorChannel.open(context)
    override fun close() = MicrosoftCursorChannel.close()
}

/** Production session projection reader for the PLAY runtime. */
internal object AndroidPlaybackPreferences : PlaybackPreferences {
    override fun showPicture(): Boolean = MiraxApp.instance.session.snapshot().showPicture

    override fun timestampedVsyncEnabled(): Boolean = try {
        MiraxApp.instance.session.snapshot().timestampedVsyncEnabled
    } catch (err: Exception) {
        Log.w("MiraxSink", "timestamped vsync preference unavailable", err)
        false
    }
}

/** Production [PlaybackPower] owning the low-latency Wi-Fi lock and thermal listener. */
internal class AndroidPlaybackPower(private val context: Context?) : PlaybackPower {
    private var closed = false
    private var wifiLock: WifiManager.WifiLock? = null
    private var removeThermalListener: (() -> Unit)? = null
    private var lastAction = PlaybackThermalAction.NONE

    @Volatile
    override var mustEnd: Boolean = false
        private set

    @Synchronized
    override fun start() {
        val ctx = context ?: return
        if (closed) return
        try {
            val manager = ctx.getSystemService(PowerManager::class.java)
            if (manager == null) {
                Log.w(TAG, "PLAY thermal service unavailable")
            } else {
                val listener = PowerManager.OnThermalStatusChangedListener { status ->
                    onThermalStatus(status)
                }
                removeThermalListener = { manager.removeThermalStatusListener(listener) }
                manager.addThermalStatusListener(ctx.mainExecutor, listener)
            }
        } catch (err: RuntimeException) {
            Log.w(TAG, "PLAY thermal listener registration failed", err)
        }
        try {
            val manager = ctx.getSystemService(WifiManager::class.java)
            if (manager == null) {
                Log.w(TAG, "PLAY Wi-Fi service unavailable")
            } else {
                val lock = manager.createWifiLock(WifiManager.WIFI_MODE_FULL_LOW_LATENCY, "Mirax:PLAY")
                wifiLock = lock
                lock.setReferenceCounted(false)
                lock.acquire()
                Log.i(TAG, "PLAY Wi-Fi low-latency lock acquired")
            }
        } catch (err: RuntimeException) {
            Log.w(TAG, "PLAY Wi-Fi low-latency lock acquisition failed", err)
        }
    }

    private fun onThermalStatus(status: Int) {
        val action = PlaybackThermalAction.forStatus(status)
        val notify = synchronized(this) {
            if (closed || mustEnd) return
            val changed = lastAction != action
            lastAction = action
            if (action == PlaybackThermalAction.END) mustEnd = true
            changed && action != PlaybackThermalAction.NONE
        }
        if (notify) Log.w(TAG, "PLAY thermal status=$status action=$action")
    }

    @Synchronized
    override fun close() {
        if (closed) return
        closed = true
        try {
            removeThermalListener?.invoke()
        } catch (err: RuntimeException) {
            Log.w(TAG, "PLAY thermal listener removal failed", err)
        } finally {
            removeThermalListener = null
            try {
                wifiLock?.takeIf { it.isHeld }?.release()
            } catch (err: RuntimeException) {
                Log.w(TAG, "PLAY Wi-Fi lock release failed", err)
            } finally {
                wifiLock = null
            }
        }
    }

    internal class Factory(private val context: Context?) : PlaybackPowerFactory {
        override fun create(): PlaybackPower = AndroidPlaybackPower(context)
    }

    private companion object {
        const val TAG = "MiraxSink"
    }
}
