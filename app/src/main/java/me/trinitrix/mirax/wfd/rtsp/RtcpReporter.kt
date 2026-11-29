package me.trinitrix.mirax.wfd.rtsp

import android.os.SystemClock
import android.util.Log
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.random.Random

/**
 * RFC 3550 receiver statistics for a single MPEG-TS RTP source.
 *
 * @param localSsrc SSRC written in outgoing receiver reports.
 * @param clockNanos Monotonic arrival clock shared by RTP, SR and report sends.
 */
class RtcpReporter(
    private val localSsrc: Int = Random.nextInt(),
    private val clockNanos: java.util.function.LongSupplier = java.util.function.LongSupplier { SystemClock.elapsedRealtimeNanos() },
) {
    @Volatile
    var remoteAddress: InetAddress? = null

    @Volatile
    var remoteRtcpPort: Int = -1

    private val lock = Any()
    private val sendInFlight = AtomicBoolean(false)
    private var sourceEpoch: Long = 0
    private var pendingSr: SenderReport? = null
    private var remoteSsrc: Int? = null
    private var packetsReceived: Long = 0
    private var expectedPrior: Long = 0
    private var receivedPrior: Long = 0
    private var highestSeq: Int = -1
    private var seqCycles: Long = 0
    private var baseSeq: Int = -1
    private var lastSrNtpMid: Int = 0
    private var lastSrArrivalNanos: Long? = null
    private var lastArrivalNanos: Long = -1L
    private var lastRtpTimestamp: Int = 0
    private var jitter: Double = 0.0
    private var lastSendNanos: Long? = null
    private var rrSent: Long = 0
    private var srReceived: Long = 0

    /** @return Current time in the reporter arrival-clock domain. */
    fun arrivalTimeNanos(): Long = clockNanos.asLong

    /**
     * Count a validated arrival before any payload reordering.
     * @return True for a structurally valid RTP packet, including duplicates.
     */
    fun onRtpPacket(packet: ByteArray, length: Int, arrivalNanos: Long = arrivalTimeNanos()): Boolean {
        if (arrivalNanos < 0 || length !in 12..packet.size ||
            (packet[0].toInt() and 0xc0) != 0x80
        ) {
            return false
        }
        var headerBytes = 12 + (packet[0].toInt() and 0x0f) * 4
        if (headerBytes > length) return false
        if ((packet[0].toInt() and 0x10) != 0) {
            if (headerBytes + 4 > length) return false
            headerBytes += 4 + unsignedShort(packet, headerBytes + 2) * 4
            if (headerBytes > length) return false
        }
        if ((packet[0].toInt() and 0x20) != 0) {
            val padding = packet[length - 1].toInt() and 0xff
            if (padding == 0 || padding > length - headerBytes) return false
        }
        val seq = unsignedShort(packet, 2)
        val timestamp = readInt(packet, 4)
        val ssrc = readInt(packet, 8)
        synchronized(lock) {
            if (remoteSsrc != ssrc) {
                remoteSsrc?.let { previous ->
                    Log.w(TAG, "RTP SSRC ${previous.toUInt()} → ${ssrc.toUInt()}; reset RR")
                }
                packetsReceived = 0
                expectedPrior = 0
                receivedPrior = 0
                seqCycles = 0
                baseSeq = -1
                highestSeq = -1
                val initialSr = pendingSr?.takeIf { it.ssrc == ssrc }
                pendingSr = null
                sourceEpoch++
                lastSrNtpMid = initialSr?.ntpMiddle ?: 0
                lastSrArrivalNanos = initialSr?.arrivalNanos
                lastArrivalNanos = -1L
                jitter = 0.0
                lastSendNanos = null
                rrSent = 0
                srReceived = if (initialSr == null) 0 else 1
                remoteSsrc = ssrc
            }
            if (baseSeq < 0) {
                baseSeq = seq
                highestSeq = seq
            } else {
                val delta = (seq - highestSeq) and 0xffff
                if (delta < 0x8000) {
                    if (seq < highestSeq) seqCycles += 0x10000
                    highestSeq = seq
                }
            }
            if (lastArrivalNanos >= 0) {
                // Subtract before conversion: absolute clock offsets cannot affect jitter.
                val previous = lastArrivalNanos
                val arrivalDelta = (arrivalNanos - previous).toDouble() * 90000.0 / 1_000_000_000.0
                val timestampDelta = timestamp - lastRtpTimestamp
                val deviation = kotlin.math.abs(arrivalDelta - timestampDelta.toDouble())
                jitter += (deviation - jitter) / 16.0
            }
            lastArrivalNanos = arrivalNanos
            lastRtpTimestamp = timestamp
            packetsReceived++
        }
        return true
    }

    /**
     * Validate the whole compound before retaining a noncurrent or current-source SR.
     * @return True only when all RTCP framing and known report lengths are valid.
     */
    fun onRtcpPacket(packet: ByteArray, length: Int, arrivalNanos: Long = arrivalTimeNanos()): Boolean {
        if (arrivalNanos < 0 || length !in 4..packet.size || length % 4 != 0) return false
        var offset = 0
        while (offset < length) {
            if (length - offset < 4 || (packet[offset].toInt() and 0xc0) != 0x80) return false
            val type = packet[offset + 1].toInt() and 0xff
            if (type !in 192..223) return false
            val packetBytes = (unsignedShort(packet, offset + 2) + 1) * 4
            if (packetBytes > length - offset) return false
            var contentBytes = packetBytes
            if ((packet[offset].toInt() and 0x20) != 0) {
                if (offset + packetBytes != length) return false
                val padding = packet[offset + packetBytes - 1].toInt() and 0xff
                if (padding == 0 || padding > packetBytes - 4) return false
                contentBytes -= padding
            }
            val count = packet[offset].toInt() and 0x1f
            if (type == PT_SR && (contentBytes < 28 + count * 24 || contentBytes % 4 != 0)) return false
            if (type == PT_RR && (contentBytes < 8 + count * 24 || contentBytes % 4 != 0)) return false
            offset += packetBytes
        }
        synchronized(lock) {
            offset = 0
            while (offset < length) {
                val packetBytes = (unsignedShort(packet, offset + 2) + 1) * 4
                if ((packet[offset + 1].toInt() and 0xff) == PT_SR) {
                    val ssrc = readInt(packet, offset + 4)
                    val ntpMiddle = readInt(packet, offset + 10)
                    if (remoteSsrc != ssrc) {
                        // shortcut: retain only the last noncurrent SR, expand for multistream reception.
                        pendingSr = SenderReport(ssrc, ntpMiddle, arrivalNanos)
                    } else if (ssrc == remoteSsrc) {
                        lastSrNtpMid = ntpMiddle
                        lastSrArrivalNanos = arrivalNanos
                        srReceived++
                        if (srReceived == 1L || srReceived % 20L == 0L) {
                            Log.i(TAG, "RTCP SR #$srReceived ntp_mid=0x${lastSrNtpMid.toUInt().toString(16)}")
                        }
                    }
                }
                offset += packetBytes
            }
        }
        return true
    }

    private fun unsignedShort(bytes: ByteArray, offset: Int): Int =
        ((bytes[offset].toInt() and 0xff) shl 8) or (bytes[offset + 1].toInt() and 0xff)

    private fun readInt(bytes: ByteArray, offset: Int): Int =
        (unsignedShort(bytes, offset) shl 16) or unsignedShort(bytes, offset + 2)

    /**
     * Send a receiver report when enough time has passed and a destination is known.
     *
     * Returns:
     *     true when a datagram was written.
     */
    fun maybeSend(socket: DatagramSocket, force: Boolean = false): Boolean {
        if (!sendInFlight.compareAndSet(false, true)) return false
        try {
            val dest = remoteAddress ?: return false
            val port = remoteRtcpPort
            if (port !in 1..65535) return false
            val now = arrivalTimeNanos()
            if (now < 0) return false
            val snapshot = synchronized(lock) {
                if (!force && lastSendNanos?.let { now - it < SEND_INTERVAL_MS * 1_000_000L } == true) {
                    return false
                }
                val report = buildReceiverReportLocked(now) ?: return false
                ReceiverReportSnapshot(report, sourceEpoch, seqCycles + highestSeq - baseSeq + 1, packetsReceived)
            }
            val report = snapshot.bytes
            socket.send(DatagramPacket(report, report.size, dest, port))
            synchronized(lock) {
                // An old send cannot consume arrivals or pacing from a replacement source epoch.
                if (sourceEpoch == snapshot.sourceEpoch) {
                    expectedPrior = snapshot.expected
                    receivedPrior = snapshot.received
                    lastSendNanos = now
                    rrSent++
                    if (rrSent == 1L || rrSent % 20L == 0L) {
                        val lost = (readInt(report, 12) shl 8) shr 8
                        val dlsrMs = readInt(report, 28).toUInt().toLong() * 1000L / 65536L
                        Log.i(
                            TAG,
                            "RTCP RR #$rrSent → ${dest.hostAddress}:$port " +
                                "frac=${report[12].toInt() and 0xff} lost=$lost " +
                                "jitter=${readInt(report, 20).toUInt()} sr=$srReceived dlsr_ms=$dlsrMs",
                        )
                    }
                }
            }
            return true
        } catch (err: Exception) {
            Log.w(TAG, "RTCP RR send failed", err)
            return false
        } finally {
            sendInFlight.set(false)
        }
    }

    /** The last validated SR whose SSRC differs from the current RTP source, if any. */
    private data class SenderReport(val ssrc: Int, val ntpMiddle: Int, val arrivalNanos: Long)

    /** Immutable ownership and counters belonging to the exact outgoing wire report. */
    private data class ReceiverReportSnapshot(
        val bytes: ByteArray,
        val sourceEpoch: Long,
        val expected: Long,
        val received: Long,
    )

    private fun buildReceiverReportLocked(nowNanos: Long): ByteArray? {
        if (baseSeq < 0 || packetsReceived == 0L) {
            return null
        }
        val extendedMax = seqCycles + highestSeq
        val expected = (extendedMax - baseSeq + 1).toLong()
        val expectedInterval = expected - expectedPrior
        val receivedInterval = packetsReceived - receivedPrior
        val lostInterval = expectedInterval - receivedInterval
        val fraction = if (expectedInterval <= 0L || lostInterval <= 0L) {
            0
        } else {
            ((lostInterval shl 8) / expectedInterval).toInt().coerceIn(0, 255)
        }
        val cumulativeLost = (expected - packetsReceived).coerceIn(-0x800000L, 0x7fffffL)
        val lsr = lastSrNtpMid
        val delayNanos = lastSrArrivalNanos?.let { (nowNanos - it).coerceAtLeast(0L) } ?: 0L
        val dlsr = ((delayNanos / 1_000_000_000L) * 65536L +
            (delayNanos % 1_000_000_000L) * 65536L / 1_000_000_000L).toInt()
        val reportedJitter = jitter.toLong().coerceIn(0L, 0xffffffffL)
        val out = ByteArray(RR_BYTES)
        out[0] = (0x80 or 1).toByte() // V=2, RC=1
        out[1] = PT_RR.toByte()
        out[2] = 0
        out[3] = 7 // length in 32-bit words minus one
        writeInt(out, 4, localSsrc)
        writeInt(out, 8, remoteSsrc ?: return null)
        out[12] = fraction.toByte()
        out[13] = ((cumulativeLost ushr 16) and 0xff).toByte()
        out[14] = ((cumulativeLost ushr 8) and 0xff).toByte()
        out[15] = (cumulativeLost and 0xff).toByte()
        writeInt(out, 16, extendedMax.toInt())
        writeInt(out, 20, reportedJitter.toInt())
        writeInt(out, 24, lsr)
        writeInt(out, 28, dlsr)
        return out
    }

    companion object {
        private const val TAG = "MiraxRtcp"
        private const val PT_SR = 200
        private const val PT_RR = 201
        private const val RR_BYTES = 32
        const val SEND_INTERVAL_MS = 500L

        private fun writeInt(buf: ByteArray, offset: Int, value: Int) {
            buf[offset] = ((value ushr 24) and 0xff).toByte()
            buf[offset + 1] = ((value ushr 16) and 0xff).toByte()
            buf[offset + 2] = ((value ushr 8) and 0xff).toByte()
            buf[offset + 3] = (value and 0xff).toByte()
        }
    }
}

/** Owns the negotiated RTCP socket and shares its monotonic clock with RTP arrivals. */
class RtcpChannel(
    private val clockNanos: java.util.function.LongSupplier = java.util.function.LongSupplier { SystemClock.elapsedRealtimeNanos() },
) {
    /** UDP operations needed by the real feedback reader, without fixture host sockets. */
    internal interface Datagrams : me.trinitrix.mirax.wfd.P2pDatagrams {
        fun maybeSend(reporter: RtcpReporter)
    }

    private class NativeDatagrams : me.trinitrix.mirax.wfd.NativeP2pDatagrams(), Datagrams {
        override fun maybeSend(reporter: RtcpReporter) { reporter.maybeSend(socket) }
    }

    var onStatus: ((String) -> Unit)? = null
    internal var socketFactory: () -> Datagrams = { NativeDatagrams() }
    internal var readerRunner: (Runnable) -> Unit = { task ->
        thread = Thread(task, "mirax-rtcp").apply { isDaemon = true; start() }
    }
    private val lifecycleGate = java.lang.Object()
    private val epoch = java.util.concurrent.atomic.AtomicLong(0L)
    private val running = AtomicBoolean(false)
    private var socket: Datagrams? = null
    private var thread: Thread? = null
    private var reporter: RtcpReporter = RtcpReporter(clockNanos = clockNanos)

    val stats: RtcpReporter
        get() = reporter

    internal class StartReservation internal constructor(
        val ownerEpoch: Long,
        val active: RtcpReporter,
        val displaced: Datagrams?,
        val localPort: Int,
        val remotePort: Int,
        val status: ((String) -> Unit)?,
    )

    fun start(localPort: Int, remotePort: Int, bindContext: android.content.Context?): Boolean =
        startOwned(localPort, remotePort, bindContext) != null

    internal fun startOwned(localPort: Int, remotePort: Int, bindContext: android.content.Context?): Long? {
        val reservation = reserveStart(localPort, remotePort)
        return startReserved(reservation, bindContext)
    }

    internal fun reserveStart(localPort: Int, remotePort: Int): StartReservation {
        val captured: ((String) -> Unit)?
        synchronized(lifecycleGate) {
            captured = onStatus
        }
        return reserveStart(localPort, remotePort, captured)
    }

    internal fun reserveStart(
        localPort: Int,
        remotePort: Int,
        status: ((String) -> Unit)?,
    ): StartReservation {
        synchronized(lifecycleGate) {
            val displaced = socket
            socket = null
            thread = null
            val active = RtcpReporter(clockNanos = clockNanos)
            active.remoteRtcpPort = remotePort
            reporter = active
            val ownerEpoch = epoch.incrementAndGet()
            running.set(true)
            return StartReservation(ownerEpoch, active, displaced, localPort, remotePort, status)
        }
    }

    internal fun invalidateUnpublishedStart() {
        synchronized(lifecycleGate) {
            if (running.get() && socket == null) {
                epoch.incrementAndGet()
                running.set(false)
            }
        }
    }

    internal fun startReserved(reservation: StartReservation, bindContext: android.content.Context?): Long? {
        val ownerEpoch = reservation.ownerEpoch
        val active = reservation.active
        val displaced = reservation.displaced
        val localPort = reservation.localPort
        val remotePort = reservation.remotePort
        val status = reservation.status
        try {
            displaced?.close()
        } catch (closeError: Exception) {
            Log.w(TAG, "RTCP displaced close failed epoch=$ownerEpoch", closeError)
        }
        if (epoch.get() != ownerEpoch) {
            return null
        }
        var pending: Datagrams? = null
        var owned: Datagrams? = null
        try {
            val sock = socketFactory()
            pending = sock
            owned = sock
            sock.reuseAddress = true
            sock.receiveBufferSize = 64 * 1024
            sock.soTimeout = 500
            sock.bind(java.net.InetSocketAddress(localPort))
            val binding = sock.bindNetwork(bindContext)
            val stale = epoch.get() != ownerEpoch
            val diagnostic = "${if (stale) "old-history " else ""}binding RTCP epoch=$ownerEpoch: ${binding.diagnostic()}"
            Log.i(TAG, diagnostic)
            status?.invoke(diagnostic)
            if (stale) {
                pending = null
                sock.close()
                return null
            }
            binding.requireUsable()
            val transferred = synchronized(lifecycleGate) {
                if (epoch.get() != ownerEpoch || !running.get()) false else {
                    socket = sock
                    pending = null
                    true
                }
            }
            if (!transferred) {
                pending = null
                sock.close()
                return null
            }
            readerRunner {
                val buf = ByteArray(2048)
                Log.i(TAG, "RTCP listening on $localPort → :$remotePort")
                while (running.get() && epoch.get() == ownerEpoch && !sock.isClosed) {
                    try {
                        val packet = DatagramPacket(buf, buf.size)
                        sock.receive(packet)
                        val arrivalNanos = active.arrivalTimeNanos()
                        val valid = active.onRtcpPacket(packet.data, packet.length, arrivalNanos)
                        // Prefer RTP source for RR dest; valid RTCP only fills if unknown.
                        if (valid && active.remoteAddress == null) {
                            active.remoteAddress = packet.address
                        }
                    } catch (_: java.net.SocketTimeoutException) {
                        // Fall through to paced RR sends.
                    } catch (err: Exception) {
                        if (sock.isClosed || !running.get()) {
                            break
                        }
                        Log.w(TAG, "RTCP packet receive failed", err)
                    }
                    if (epoch.get() == ownerEpoch) sock.maybeSend(active)
                }
            }
            return ownerEpoch
        } catch (err: Exception) {
            Log.e(TAG, "RTCP epoch=$ownerEpoch bind failed on $localPort", err)
            val failedCurrent = synchronized(lifecycleGate) {
                if (epoch.get() != ownerEpoch) false else {
                    running.set(false)
                    if (socket === owned) {
                        socket = null
                        pending = owned
                    }
                    true
                }
            }
            try {
                pending?.close()
            } catch (closeError: Exception) {
                Log.w(TAG, "RTCP pending close failed epoch=$ownerEpoch", closeError)
                if (closeError !== err) err.addSuppressed(closeError)
            }
            status?.invoke("${if (failedCurrent) "" else "old-history "}RTCP feedback unavailable epoch=$ownerEpoch: ${err.message}")
            return null
        }
    }

    /** @return Socket-arrival time in the same domain used for SR and RR. */
    fun arrivalTimeNanos(): Long = reporter.arrivalTimeNanos()

    /** Forward the captured socket arrival without resampling after logging or parsing. */
    fun onRtp(packet: ByteArray, length: Int, from: InetAddress, arrivalNanos: Long = arrivalTimeNanos()) {
        val active = reporter
        if (!active.onRtpPacket(packet, length, arrivalNanos)) return
        val prev = active.remoteAddress
        // Always track the live RTP peer — Phh P2P can disagree with the RTSP
        // peer string, and a stale RR dest starves Win11 bitrate modulation.
        if (prev == null || prev != from) {
            if (prev != null) {
                Log.w(
                    TAG,
                    "RTCP dest follow RTP ${prev.hostAddress} → ${from.hostAddress}",
                )
            }
            active.remoteAddress = from
        }
        socket?.let { it.maybeSend(active) }
    }

    fun stop() {
        stopLocked(expectedEpoch = null, forced = true)
    }

    fun stop(expectedEpoch: Long) {
        stopLocked(expectedEpoch = expectedEpoch, forced = false)
    }

    private fun stopLocked(expectedEpoch: Long?, forced: Boolean) {
        val owned = takeSocketLocked(expectedEpoch, forced) ?: return
        try {
            owned.close()
        } catch (err: Exception) {
            Log.w(TAG, "RTCP socket close failed", err)
        }
    }

    private fun takeSocketLocked(expectedEpoch: Long?, forced: Boolean): Datagrams? {
        val owned = synchronized(lifecycleGate) {
            if (!forced && (expectedEpoch == null || epoch.get() != expectedEpoch)) {
                null
            } else {
                epoch.incrementAndGet()
                running.set(false)
                val previous = socket
                socket = null
                thread = null
                reporter = RtcpReporter(clockNanos = clockNanos)
                previous
            }
        }
        return owned
    }

    internal fun detachForCancel(): Datagrams? = takeSocketLocked(expectedEpoch = null, forced = true)

    companion object {
        private const val TAG = "MiraxRtcp"
    }
}
