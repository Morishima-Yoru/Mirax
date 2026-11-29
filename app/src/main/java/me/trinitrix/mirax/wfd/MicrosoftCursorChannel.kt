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
    private const val MAX_CURSOR_EDGE: Int = 64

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

            override fun decode(bytes: ByteArray, length: Int): DecodedCursor<Bitmap>? {
                val options = BitmapFactory.Options().apply {
                    inScaled = false
                    inPreferredConfig = Bitmap.Config.ARGB_8888
                }
                val bitmap = BitmapFactory.decodeByteArray(bytes, 0, length, options) ?: return null
                return DecodedCursor(bitmap, bitmap.width, bitmap.height, bitmap.allocationByteCount)
            }
        },
        post = { task, delayMs -> mainHandler.postDelayed(task, delayMs) },
        nowMs = { SystemClock.elapsedRealtime() },
    )

    var onPosition: ((x: Int, y: Int) -> Unit)?
        get() = channel.onPosition
        set(value) { channel.onPosition = value }

    var onBitmap: ((bitmap: Bitmap?, hotspotX: Int, hotspotY: Int) -> Unit)?
        get() = channel.onBitmap
        set(value) { channel.onBitmap = value }

    var onStatus: ((String) -> Unit)?
        get() = channel.onStatus
        set(value) { channel.onStatus = value }

    /** Returns the existing hardware-cursor capability advertisement. */
    fun capabilityValue(): String {
        // Must not start with bare "none" — that token alone means unsupported.
        // ABNF: xor-support SP x-max SP y-max SP port (port is 4HEXDIG).
        val edge = MAX_CURSOR_EDGE.toString(16).padStart(4, '0')
        val portHex = UDP_PORT.toString(16).padStart(4, '0')
        return "full 0x$edge 0x$edge $portHex"
    }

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
