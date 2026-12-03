package me.trinitrix.mirax.wfd

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import java.io.Closeable
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetSocketAddress

/**
 * [MS-WDHCE] hardware-cursor UDP side channel.
 *
 * Decouples pointer motion from Miracast video encode so UIBC-driven cursor
 * updates are not stuck behind sparse desktop frames.
 */
object MicrosoftCursorChannel {
    /** Keep off RTP+1 (19001) so RTCP receiver reports can use the WFD pair. */
    const val UDP_PORT: Int = 19_002
    private val mainHandler = Handler(Looper.getMainLooper())
    private val channel = CursorChannel<Bitmap>(
        images = object : CursorImages<Bitmap> {
            override fun probe(bytes: ByteArray): CursorBounds? {
                val options = BitmapFactory.Options().apply {
                    inJustDecodeBounds = true
                    inScaled = false
                }
                BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
                return CursorBounds(options.outWidth, options.outHeight, options.outMimeType == "image/png")
            }

            override fun decode(bytes: ByteArray, length: Int, imageType: Int): DecodedCursor<Bitmap>? {
                val masked = imageType == MicrosoftCursorPackets.IMAGE_MASKED_COLOR_PNG
                val options = BitmapFactory.Options().apply {
                    inScaled = false
                    inPreferredConfig = Bitmap.Config.ARGB_8888
                    inMutable = masked
                    inPremultiplied = !masked
                }
                val bitmap = BitmapFactory.decodeByteArray(bytes, 0, length, options) ?: return null
                val decoded = DecodedCursor(bitmap, bitmap.width, bitmap.height, bitmap.allocationByteCount)
                if (masked && decoded.width in 1..CursorChannel.MAX_CURSOR_EDGE &&
                    decoded.height in 1..CursorChannel.MAX_CURSOR_EDGE &&
                    decoded.allocationBytes in 1..CursorChannel.MAX_ALLOCATION_BYTES
                ) {
                    // shortcut: draw copy pixels only; full XOR needs access to the video pixels.
                    for (y in 0 until decoded.height) {
                        for (x in 0 until decoded.width) {
                            bitmap.setPixel(x, y, maskedCursorFallbackPixel(bitmap.getPixel(x, y)))
                        }
                    }
                    bitmap.setPremultiplied(true)
                }
                return decoded
            }
        },
        post = { task, delayMs -> mainHandler.postDelayed(task, delayMs) },
        nowMs = { SystemClock.elapsedRealtime() },
    )

    internal var onPosition: ((epoch: Long, x: Int, y: Int) -> Unit)?
        get() = channel.onPosition
        set(value) { channel.onPosition = value }

    internal var onBitmap: ((shape: CursorShape<Bitmap>?) -> Unit)?
        get() = channel.onBitmap
        set(value) { channel.onBitmap = value }

    var onStatus: ((String) -> Unit)?
        get() = channel.onStatus
        set(value) { channel.onStatus = value }

    /** @return Hardware cursor capability without claiming cross-surface XOR support. */
    fun capabilityValue(): String {
        // Bare "none" disables the channel; the extended form retains color PNG support.
        val edge = CursorChannel.MAX_CURSOR_EDGE.toString(16).padStart(4, '0')
        val portHex = UDP_PORT.toString(16).padStart(4, '0')
        return "none 0x$edge 0x$edge $portHex"
    }

    /**
     * Keeps copy pixels and omits pixels that require sampling the video surface.
     * @param argb Straight ARGB with the wire mask in alpha (0 = copy, 255 = XOR).
     * @return An opaque copy pixel or transparent fallback for XOR/invalid masks.
     */
    internal fun maskedCursorFallbackPixel(argb: Int): Int =
        if (argb ushr 24 == 0) argb or (0xFF shl 24) else 0

    /** Opens the existing UDP endpoint on the supplied Android context. */
    fun open(context: Context?, onStatus: ((String) -> Unit)? = null): Closeable? {
        return channel.open(onStatus) { onBinding ->
            val sock = DatagramSocket(null)
            val endpoint = object : CursorDatagrams {
                override val isClosed: Boolean
                    get() = sock.isClosed

                override fun receive(packet: DatagramPacket) {
                    sock.receive(packet)
                }

                override fun close() {
                    sock.close()
                }
            }
            CursorInitializationFailure.initialize(
                endpoint,
                bindEndpoint = { P2pNetworkBinder.bind(context, sock) },
                onBinding = onBinding,
            ) {
                sock.reuseAddress = true
                sock.receiveBufferSize = 64 * 1024
                sock.soTimeout = 50
                sock.bind(InetSocketAddress(UDP_PORT))
            }
        }
    }

    /** Delegates endpoint shutdown and the existing deferred hide callback. */
    fun close() {
        channel.close()
    }
}
