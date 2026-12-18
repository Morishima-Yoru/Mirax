package me.trinitrix.mirax.wfd.rtsp

import android.content.Context
import android.os.SystemClock
import android.util.Log
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.SocketTimeoutException
import kotlin.math.abs
import kotlin.random.Random
import me.trinitrix.mirax.wfd.P2pNetworkBinder

/** Validated MP2T RTP header and the payload range, excluding padding. */
internal data class WfdRtpHeader(
    val sequence: Int,
    val timestamp: Int,
    val ssrc: Int,
    val marker: Boolean,
    val payloadOffset: Int,
    val payloadEnd: Int,
)

/** Returns the RTP v2/PT33 header, or null for malformed headers or empty payloads. */
internal fun parseWfdRtpHeader(packet: ByteArray, length: Int): WfdRtpHeader? {
    if (length < 12 || length > packet.size) return null
    val flags = packet[0].toInt() and 0xff
    val markerAndType = packet[1].toInt() and 0xff
    if (flags ushr 6 != 2 || (markerAndType and 0x7f) != 33) return null
    var payloadOffset = 12 + (flags and 0x0f) * 4
    if ((flags and 0x10) != 0) {
        if (length - payloadOffset < 4) return null
        payloadOffset += 4 + readUint16(packet, payloadOffset + 2) * 4
    }
    val payloadEnd = if ((flags and 0x20) != 0) {
        val padding = packet[length - 1].toInt() and 0xff
        if (padding == 0) return null
        length - padding
    } else {
        length
    }
    if (payloadEnd <= payloadOffset) return null
    return WfdRtpHeader(
        readUint16(packet, 2), readInt(packet, 4), readInt(packet, 8),
        (markerAndType and 0x80) != 0, payloadOffset, payloadEnd,
    )
}

private fun readUint16(buf: ByteArray, offset: Int): Int =
    ((buf[offset].toInt() and 0xff) shl 8) or (buf[offset + 1].toInt() and 0xff)

private fun readInt(buf: ByteArray, offset: Int): Int =
    (readUint16(buf, offset) shl 16) or readUint16(buf, offset + 2)

/** Builds RFC 3550 receiver reports from raw RTP arrivals and matching sender reports. */
class RtcpReporter(
    private val remoteRtcpPort: Int,
    private val localSsrc: Int = Random.nextInt(),
    private val clockNanos: () -> Long = SystemClock::elapsedRealtimeNanos,
) {
    /**
     * Receiver statistics from one successfully written RR, not a playout measurement.
     *
     * @param sourceEpoch Source activation within this reporter.
     * @param reportOrdinal Committed report number within this reporter.
     * @param snapshotTimeNanos Monotonic time when the wire bytes were captured.
     * @param hasCompleteInterval A prior report committed and the sequence range advanced.
     * @param fractionLost Unsigned wire fraction in 256ths, from 0 to 255.
     */
    data class Feedback(
        val sourceEpoch: Long,
        val reportOrdinal: Long,
        val snapshotTimeNanos: Long,
        val hasCompleteInterval: Boolean,
        val jitter90kHz: UInt,
        val fractionLost: Int,
    )

    /** Most recent committed report for the active source, if any. */
    @Volatile
    var latestFeedback: Feedback? = null
        private set

    private val lock = Any()
    private var active = true
    private var source: Source? = null
    private var sourceEpoch = 0L
    private var packetsReceived: Long = 0
    private var expectedPrior: Long = 0
    private var receivedPrior: Long = 0
    private var highestExtendedSeq = 0L
    private var baseSeq = -1
    private var lastRtpTimestamp = 0
    private var lastRtpArrivalNanos = 0L
    private var jitter = 0.0
    private var lastSr: SenderReport? = null
    private val pendingSrs = LinkedHashMap<Pair<InetAddress, Int>, SenderReport>()
    private var lastSendNanos: Long? = null
    private var sendInFlight = false
    private var rrSent: Long = 0
    private var srReceived: Long = 0

    /** A new identity is allocated for each source activation. */
    private class Source(val address: InetAddress, val ssrc: Int, val epoch: Long)

    /** Timing from an SR received from the active or a pre-RTP source. */
    private class SenderReport(val ntpMid: Int, val arrivalNanos: Long)

    /** Datagram and counters captured before the send. */
    private class Report(
        val packet: DatagramPacket,
        val source: Source,
        val expected: Long,
        val received: Long,
        val fraction: Int,
        val cumulativeLost: Long,
        val jitter90kHz: UInt,
        val srReceived: Long,
        val dlsrMs: Long,
        val snapshotTimeNanos: Long,
        val hasCompleteInterval: Boolean,
    )

    /** Retires this reporter with its socket and invalidates any in-flight snapshot. */
    internal fun deactivate() {
        synchronized(lock) {
            active = false
            source = null
            latestFeedback = null
            lastSr = null
            pendingSrs.clear()
        }
    }

    /** Counts a valid MP2T RTP datagram at its receive time and follows its sender. */
    fun onRtpPacket(
        packet: ByteArray,
        length: Int,
        from: InetAddress,
        arrivalNanos: Long = clockNanos(),
    ): Boolean {
        val header = parseWfdRtpHeader(packet, length) ?: return false
        val (seq, timestamp, ssrc) = header
        synchronized(lock) {
            if (!active) return false
            val current = source
            if (current == null || current.ssrc != ssrc || current.address != from) {
                source = Source(from, ssrc, ++sourceEpoch)
                latestFeedback = null
                packetsReceived = 0
                expectedPrior = 0
                receivedPrior = 0
                baseSeq = -1
                jitter = 0.0
                lastSendNanos = null
                lastSr = pendingSrs[from to ssrc]
                pendingSrs.clear()
            }
            if (baseSeq < 0) {
                baseSeq = seq
                highestExtendedSeq = seq.toLong()
            } else {
                val forward = (seq - highestExtendedSeq.toInt()) and 0xffff
                if (forward in 1..0x7fff) highestExtendedSeq += forward
            }
            if (packetsReceived > 0) {
                val arrivalDeltaTicks = (arrivalNanos - lastRtpArrivalNanos) * 9.0 / 100_000.0
                // Int subtraction gives the signed delta across the 32-bit RTP timestamp wrap.
                val timestampDelta = timestamp - lastRtpTimestamp
                jitter += (abs(arrivalDeltaTicks - timestampDelta) - jitter) / 16.0
            }
            lastRtpTimestamp = timestamp
            lastRtpArrivalNanos = arrivalNanos
            packetsReceived++
        }
        return true
    }

    /** Associates sender reports with the matching RTP address and SSRC. */
    fun onRtcpPacket(
        packet: ByteArray,
        length: Int,
        from: InetAddress,
        arrivalNanos: Long = clockNanos(),
    ) {
        val reports = parseSenderReports(packet, length) ?: return
        for ((ssrc, ntpMid) in reports) {
            val ordinal = synchronized(lock) {
                if (!active) return
                val current = source
                val senderReport = SenderReport(ntpMid, arrivalNanos)
                if (current == null) {
                    pendingSrs[from to ssrc] = senderReport
                    if (pendingSrs.size > MAX_PENDING_SOURCES) pendingSrs.remove(pendingSrs.keys.first())
                } else if (current.address == from && current.ssrc == ssrc) {
                    lastSr = senderReport
                } else {
                    return@synchronized null
                }
                ++srReceived
            }
            if (ordinal != null && (ordinal == 1L || ordinal % 20L == 0L)) {
                Log.i(TAG, "RTCP SR #$ordinal ntp_mid=0x${ntpMid.toUInt().toString(16)}")
            }
        }
    }

    /** Checks the full datagram framing and SR/RR lengths before returning any sender timing. */
    private fun parseSenderReports(packet: ByteArray, length: Int): List<Pair<Int, Int>>? {
        if (length !in 4..packet.size || length % 4 != 0) return null
        val reports = mutableListOf<Pair<Int, Int>>()
        var offset = 0
        while (offset < length) {
            val flags = packet[offset].toInt() and 0xff
            val type = packet[offset + 1].toInt() and 0xff
            val packetBytes = (readUint16(packet, offset + 2) + 1) * 4
            if (flags ushr 6 != 2 || type !in 192..223 || packetBytes > length - offset) return null
            if (offset == 0 && type != PT_SR && type != PT_RR) return null
            val end = offset + packetBytes
            val contentBytes = if ((flags and 0x20) != 0) {
                if (end != length) return null
                val padding = packet[end - 1].toInt() and 0xff
                if (padding == 0 || padding % 4 != 0 || padding > packetBytes - 4) return null
                packetBytes - padding
            } else {
                packetBytes
            }
            val reportBlockBytes = (flags and 0x1f) * 24
            when (type) {
                PT_SR -> {
                    if (contentBytes < 28 + reportBlockBytes) return null
                    reports += readInt(packet, offset + 4) to readInt(packet, offset + 10)
                }
                PT_RR -> if (contentBytes < 8 + reportBlockBytes) return null
            }
            offset = end
        }
        return reports
    }

    /**
     * Writes a paced receiver report. A stale write returns true without committing feedback.
     *
     * @param send Writes one datagram or throws on failure.
     * @param force Bypasses pacing, but not the single-write gate.
     * @return Whether the datagram was written.
     */
    fun maybeSend(send: (DatagramPacket) -> Unit, force: Boolean = false): Boolean {
        val report = synchronized(lock) {
            val current = source ?: return false
            val port = remoteRtcpPort
            if (port !in 1..65535) return false
            val now = clockNanos()
            val lastSend = lastSendNanos
            if (sendInFlight || (!force && lastSend != null && now - lastSend < SEND_INTERVAL_NANOS)) {
                return false
            }
            val snapshot = buildReceiverReportLocked(current, port, now)
            sendInFlight = true
            snapshot
        }
        return try {
            send(report.packet)
            val feedback = synchronized(lock) {
                if (source !== report.source) return@synchronized null
                expectedPrior = report.expected
                receivedPrior = report.received
                lastSendNanos = clockNanos()
                Feedback(
                    report.source.epoch, ++rrSent, report.snapshotTimeNanos,
                    report.hasCompleteInterval, report.jitter90kHz, report.fraction,
                ).also { latestFeedback = it }
            }
            val ordinal = feedback?.reportOrdinal
            if (ordinal != null && (ordinal == 1L || ordinal % 20L == 0L)) {
                Log.i(
                    TAG,
                    "RTCP RR #$ordinal to ${report.source.address.hostAddress}:${report.packet.port} " +
                        "frac=${report.fraction} lost=${report.cumulativeLost} " +
                        "jitter=${report.jitter90kHz} sr=${report.srReceived} dlsr_ms=${report.dlsrMs}",
                )
            }
            true
        } catch (err: Exception) {
            Log.w(TAG, "RTCP RR send failed: ${err.message}")
            false
        } finally {
            synchronized(lock) { sendInFlight = false }
        }
    }

    private fun buildReceiverReportLocked(current: Source, port: Int, nowNanos: Long): Report {
        val expected = highestExtendedSeq - baseSeq + 1
        val expectedInterval = expected - expectedPrior
        val receivedInterval = packetsReceived - receivedPrior
        val lostInterval = expectedInterval - receivedInterval
        val fraction = if (expectedInterval <= 0L || lostInterval <= 0L) {
            0
        } else {
            ((lostInterval shl 8) / expectedInterval).toInt().coerceIn(0, 255)
        }
        val cumulativeLost = (expected - packetsReceived).coerceIn(-0x800000L, 0x7fffffL)
        val senderReport = lastSr
        val delayNanos = senderReport?.let { (nowNanos - it.arrivalNanos).coerceAtLeast(0L) } ?: 0L
        val dlsr = ((delayNanos.coerceAtMost(MAX_DLSR_NANOS) * 65536L) / 1_000_000_000L).toInt()
        val wireJitter = jitter.toLong().coerceAtMost(0xffffffffL).toUInt()
        val out = ByteArray(RR_BYTES)
        out[0] = (0x80 or 1).toByte() // V=2, RC=1
        out[1] = PT_RR.toByte()
        out[2] = 0
        out[3] = 7 // length in 32-bit words minus one
        writeInt(out, 4, localSsrc)
        writeInt(out, 8, current.ssrc)
        out[12] = fraction.toByte()
        out[13] = ((cumulativeLost ushr 16) and 0xff).toByte()
        out[14] = ((cumulativeLost ushr 8) and 0xff).toByte()
        out[15] = (cumulativeLost and 0xff).toByte()
        writeInt(out, 16, highestExtendedSeq.toInt())
        writeInt(out, 20, wireJitter.toInt())
        writeInt(out, 24, senderReport?.ntpMid ?: 0)
        writeInt(out, 28, dlsr)
        return Report(
            DatagramPacket(out, out.size, current.address, port), current,
            expected, packetsReceived, fraction, cumulativeLost, wireJitter, srReceived, delayNanos / 1_000_000L,
            nowNanos, expectedPrior > 0 && expectedInterval > 0,
        )
    }

    companion object {
        private const val TAG = "MiraxRtcp"
        private const val PT_SR = 200
        private const val PT_RR = 201
        private const val RR_BYTES = 32
        private const val MAX_PENDING_SOURCES = 8
        private const val MAX_DLSR_NANOS = 65_536L * 1_000_000_000L - 1
        const val SEND_INTERVAL_MS = 500L
        private const val SEND_INTERVAL_NANOS = SEND_INTERVAL_MS * 1_000_000L

        private fun writeInt(buf: ByteArray, offset: Int, value: Int) {
            buf[offset] = ((value ushr 24) and 0xff).toByte()
            buf[offset + 1] = ((value ushr 16) and 0xff).toByte()
            buf[offset + 2] = ((value ushr 8) and 0xff).toByte()
            buf[offset + 3] = (value and 0xff).toByte()
        }
    }
}

/**
 * Owns the local RTCP UDP socket (RTP port + 1) and a send/receive loop.
 */
class RtcpChannel {
    /** The socket and report state are published and retired together. */
    private class Binding(val socket: DatagramSocket, val reporter: RtcpReporter) {
        val send: (DatagramPacket) -> Unit = socket::send
    }

    @Volatile
    private var active: Binding? = null

    /** Reporter for the current socket, or null when RTCP is unavailable. */
    val stats: RtcpReporter?
        get() = active?.reporter

    /**
     * Opens the optional RTCP route on Wi-Fi Direct.
     *
     * @return Whether the P2P route and receive loop were started.
     */
    @Synchronized
    fun start(localPort: Int, remotePort: Int, bindContext: Context?): Boolean {
        stop()
        if (remotePort !in 1..65535) return false
        var candidate: DatagramSocket? = null
        var started = false
        return try {
            val socket = DatagramSocket(null)
            candidate = socket
            socket.reuseAddress = true
            socket.receiveBufferSize = 64 * 1024
            socket.soTimeout = RtcpReporter.SEND_INTERVAL_MS.toInt()
            socket.bind(InetSocketAddress(P2pNetworkBinder.localP2pAddress(), localPort))
            if (!P2pNetworkBinder.bind(bindContext, socket)) {
                Log.w(TAG, "RTCP disabled: required P2P bind failed on $localPort")
                return false
            }
            val binding = Binding(socket, RtcpReporter(remotePort))
            active = binding
            Thread({ receiveRtcp(binding, localPort, remotePort) }, "mirax-rtcp")
                .apply { isDaemon = true }
                .start()
            started = true
            true
        } catch (err: Exception) {
            Log.e(TAG, "RTCP start failed on $localPort", err)
            false
        } finally {
            if (!started) {
                active?.reporter?.deactivate()
                active = null
                closeSocket(candidate)
            }
        }
    }

    /** Reads whole UDP datagrams and triggers paced reports even when RTP is idle. */
    private fun receiveRtcp(binding: Binding, localPort: Int, remotePort: Int) {
        val socket = binding.socket
        val buffer = ByteArray(64 * 1024)
        val packet = DatagramPacket(buffer, buffer.size)
        Log.i(TAG, "RTCP listening on $localPort to :$remotePort")
        while (active === binding && !socket.isClosed) {
            try {
                packet.length = buffer.size
                socket.receive(packet)
                binding.reporter.onRtcpPacket(buffer, packet.length, packet.address)
            } catch (_: SocketTimeoutException) {
                // Fall through to paced RR sends.
            } catch (err: Exception) {
                if (active !== binding || socket.isClosed) break
                Log.w(TAG, "RTCP packet receive failed", err)
            }
            binding.reporter.maybeSend(binding.send)
        }
    }

    /** Accounts for a raw RTP arrival before any reordering or demux. */
    fun onRtp(
        packet: ByteArray,
        length: Int,
        from: InetAddress,
        arrivalNanos: Long = SystemClock.elapsedRealtimeNanos(),
    ) {
        val binding = active ?: return
        if (binding.reporter.onRtpPacket(packet, length, from, arrivalNanos)) {
            binding.reporter.maybeSend(binding.send)
        }
    }

    /** Invalidates the report state before closing the socket. */
    @Synchronized
    fun stop() {
        val binding = active ?: return
        binding.reporter.deactivate()
        active = null
        closeSocket(binding.socket)
    }

    private fun closeSocket(socket: DatagramSocket?) {
        try {
            socket?.close()
        } catch (err: Exception) {
            Log.w(TAG, "RTCP socket close failed", err)
        }
    }

    companion object {
        private const val TAG = "MiraxRtcp"
    }
}
