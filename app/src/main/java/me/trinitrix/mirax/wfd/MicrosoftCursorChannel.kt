package me.trinitrix.mirax.wfd

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetSocketAddress
import java.util.concurrent.atomic.AtomicBoolean

/**
 * [MS-WDHCE] hardware-cursor UDP side channel.
 *
 * Decouples pointer motion from Miracast video encode so UIBC-driven cursor
 * updates are not stuck behind sparse desktop frames.
 */
object MicrosoftCursorChannel {
    private const val TAG = "MiraxCursor"
    /** Keep off RTP+1 (19001) so RTCP receiver reports can use the WFD pair. */
    const val UDP_PORT: Int = 19_002
    private const val MAX_CURSOR_EDGE: Int = 64
    private const val TOUCH_CURSOR_LOG_INTERVAL_MS = 250L

    private const val MAX_ALLOCATION_BYTES = 32_768

    private val mainHandler = Handler(Looper.getMainLooper())
    private val running = AtomicBoolean(false)
    private var socket: DatagramSocket? = null
    private var thread: Thread? = null
    @Volatile private var sessionEpoch: Long = 0L
    private var shapeBuffer: ByteArray? = null
    private var shapeFilled: BooleanArray? = null
    private var shapeExpected: Int = 0
    private var shapeId: Int = -1
    private var lastHotspotX: Int = 0
    private var lastHotspotY: Int = 0
    private var lastImageType: Int = 0
    private var lastTouchCursorLogMs: Long = 0L
    internal var decodeImage: (bytes: ByteArray, length: Int, imageType: Int) -> android.graphics.Bitmap? =
        ::decodeCursorImage

    @Volatile
    var onPosition: ((x: Int, y: Int) -> Unit)? = null

    @Volatile
    var onBitmap: ((bitmap: Bitmap?, hotspotX: Int, hotspotY: Int) -> Unit)? = null

    @Volatile
    var onStatus: ((String) -> Unit)? = null

    /** @return Hardware cursor capability without claiming cross-surface XOR support. */
    fun capabilityValue(port: Int = UDP_PORT): String {
        // Bare "none" disables the channel; the extended form retains color PNG support.
        val edge = MAX_CURSOR_EDGE.toString(16).padStart(4, '0')
        val portHex = port.toString(16).padStart(4, '0')
        return "none 0x$edge 0x$edge $portHex"
    }

    /**
     * Keeps copy pixels and omits pixels that require sampling the video surface.
     * @param argb Straight ARGB with the wire mask in alpha (0 = copy, 255 = XOR).
     * @return An opaque copy pixel or transparent fallback for XOR/invalid masks.
     */
    internal fun maskedCursorFallbackPixel(argb: Int): Int =
        if (argb ushr 24 == 0) argb or (0xFF shl 24) else 0

    /** @return Current cursor session; stale position/bitmap/hide/detach callbacks compare against it. */
    fun cursorEpoch(): Long = sessionEpoch

    fun open(context: Context?) {
        if (!running.compareAndSet(false, true)) {
            return
        }
        sessionEpoch++
        try {
            val sock = DatagramSocket(null).apply {
                reuseAddress = true
                receiveBufferSize = 64 * 1024
                bind(InetSocketAddress(UDP_PORT))
            }
            P2pNetworkBinder.bind(context, sock)
            socket = sock
            thread = Thread({
                val buf = ByteArray(64 * 1024)
                var packets = 0L
                var parsed = 0L
                var lastStatsMs = 0L
                while (running.get() && !sock.isClosed) {
                    try {
                        val packet = DatagramPacket(buf, buf.size)
                        sock.receive(packet)
                        packets++
                        if (packets == 1L) {
                            onStatus?.invoke("hardware cursor UDP on $UDP_PORT")
                            Log.i(TAG, "first cursor packet from ${packet.address} len=${packet.length}")
                            logPacketHex(buf, packet.length, "first")
                        }
                        if (handlePacket(buf, packet.length)) {
                            parsed++
                        } else if (packets <= 5L) {
                            logPacketHex(buf, packet.length, "unparsed#$packets")
                        }
                        val now = SystemClock.uptimeMillis()
                        if (now - lastStatsMs >= 2_000L) {
                            lastStatsMs = now
                            Log.i(TAG, "stats pkts=$packets parsed=$parsed")
                        }
                    } catch (err: Exception) {
                        if (sock.isClosed || !running.get()) {
                            break
                        }
                        Log.w(TAG, "cursor packet receive failed", err)
                    }
                }
            }, "mirax-cursor").also {
                it.isDaemon = true
                it.start()
            }
            Log.i(TAG, "listening on $UDP_PORT")
        } catch (err: Exception) {
            running.set(false)
            Log.e(TAG, "cursor bind failed on $UDP_PORT", err)
            onStatus?.invoke("hardware cursor bind failed")
        }
    }

    fun close() {
        running.set(false)
        sessionEpoch++
        try {
            socket?.close()
        } catch (err: Exception) {
            Log.w(TAG, "cursor socket close failed", err)
        }
        socket = null
        thread = null
        resetShape()
        val retired = sessionEpoch
        mainHandler.post {
            if (retired == sessionEpoch) {
                onBitmap?.invoke(null, 0, 0)
            }
        }
    }

    private fun handlePacket(packet: ByteArray, length: Int): Boolean {
        val msg = MicrosoftCursorPackets.parse(packet, length) ?: return false
        val current = sessionEpoch
        when (msg) {
            is MicrosoftCursorPackets.Message.Position -> {
                mainHandler.post { if (current == sessionEpoch) onPosition?.invoke(msg.x, msg.y) }
            }
            is MicrosoftCursorPackets.Message.ShapeStart -> {
                if (msg.imageType == MicrosoftCursorPackets.IMAGE_DISABLED) {
                    resetShape()
                    mainHandler.post {
                        if (current == sessionEpoch) {
                            onBitmap?.invoke(null, 0, 0)
                            onPosition?.invoke(msg.x, msg.y)
                        }
                    }
                    return true
                }
                if (msg.totalImageBytes !in 1..MicrosoftCursorPackets.MAX_IMAGE_BYTES ||
                    (msg.imageType != MicrosoftCursorPackets.IMAGE_COLOR_PNG &&
                        msg.imageType != MicrosoftCursorPackets.IMAGE_MASKED_COLOR_PNG)
                ) {
                    return true
                }
                shapeId = msg.imageId
                shapeExpected = msg.totalImageBytes
                shapeBuffer = ByteArray(shapeExpected)
                shapeFilled = BooleanArray(shapeExpected)
                lastHotspotX = msg.hotspotX
                lastHotspotY = msg.hotspotY
                lastImageType = msg.imageType
                copyChunk(0, msg.totalImageBytes, msg.imageChunk)
                mainHandler.post { if (current == sessionEpoch) onPosition?.invoke(msg.x, msg.y) }
                maybeDecodeShape(current)
            }
            is MicrosoftCursorPackets.Message.ShapeContinue -> {
                if (msg.imageId != shapeId || msg.totalImageBytes != shapeExpected) {
                    return true
                }
                copyChunk(msg.payloadOffset, msg.totalImageBytes, msg.imageChunk)
                maybeDecodeShape(current)
            }
        }
        return true
    }

    private fun resetShape() {
        shapeBuffer = null
        shapeFilled = null
        shapeExpected = 0
        shapeId = -1
        lastImageType = 0
    }

    private fun copyChunk(offset: Int, total: Int, chunk: ByteArray) {
        val dest = shapeBuffer ?: return
        val filled = shapeFilled ?: return
        if (total != shapeExpected || total !in 1..MicrosoftCursorPackets.MAX_IMAGE_BYTES) {
            resetShape()
            return
        }
        if (chunk.isEmpty() || offset < 0 || offset >= dest.size || chunk.size > dest.size - offset) {
            return
        }
        for (index in chunk.indices) {
            val target = offset + index
            if (filled[target]) {
                // Conflicting overlap invalidates the assembly; identical bytes are harmless.
                if (dest[target] != chunk[index]) {
                    resetShape()
                    return
                }
            } else {
                dest[target] = chunk[index]
                filled[target] = true
            }
        }
    }

    private fun maybeDecodeShape(current: Long) {
        val buf = shapeBuffer ?: return
        val filled = shapeFilled ?: return
        if (shapeExpected <= 0 || shapeExpected > MicrosoftCursorPackets.MAX_IMAGE_BYTES || filled.any { !it }) {
            return
        }
        val bitmap = decodeImage(buf, shapeExpected, lastImageType) ?: return
        if (bitmap.width !in 1..MAX_CURSOR_EDGE || bitmap.height !in 1..MAX_CURSOR_EDGE ||
            bitmap.allocationByteCount !in 1..MAX_ALLOCATION_BYTES ||
            lastHotspotX !in 0 until bitmap.width || lastHotspotY !in 0 until bitmap.height
        ) {
            return
        }
        val hx = lastHotspotX
        val hy = lastHotspotY
        val id = shapeId
        mainHandler.post { if (current == sessionEpoch) onBitmap?.invoke(bitmap, hx, hy) }
        Log.i(TAG, "cursor shape ${bitmap.width}x${bitmap.height} id=$id")
    }

    private fun decodeCursorImage(bytes: ByteArray, length: Int, imageType: Int): Bitmap? {
        val masked = imageType == MicrosoftCursorPackets.IMAGE_MASKED_COLOR_PNG
        val options = BitmapFactory.Options().apply {
            inScaled = false
            inPreferredConfig = Bitmap.Config.ARGB_8888
            inMutable = masked
            inPremultiplied = !masked
        }
        val bitmap = try {
            BitmapFactory.decodeByteArray(bytes, 0, length, options)
        } catch (err: Exception) {
            Log.w(TAG, "cursor shape decode failed", err)
            null
        } ?: return null
        if (masked && bitmap.width in 1..MAX_CURSOR_EDGE &&
            bitmap.height in 1..MAX_CURSOR_EDGE &&
            bitmap.allocationByteCount in 1..MAX_ALLOCATION_BYTES
        ) {
            // shortcut: draw copy pixels only; full XOR needs access to the video pixels.
            for (y in 0 until bitmap.height) {
                for (x in 0 until bitmap.width) {
                    bitmap.setPixel(x, y, maskedCursorFallbackPixel(bitmap.getPixel(x, y)))
                }
            }
            bitmap.setPremultiplied(true)
        }
        return bitmap
    }

    private fun logPacketHex(packet: ByteArray, length: Int, label: String) {
        val n = minOf(length, 64)
        val hex = StringBuilder(n * 3)
        for (i in 0 until n) {
            if (i > 0) {
                hex.append(' ')
            }
            hex.append(String.format("%02x", packet[i].toInt() and 0xFF))
        }
        Log.i(TAG, "packet $label len=$length hex=$hex")
    }
}
