package me.trinitrix.mirax.wfd

import android.media.MediaCodec
import android.media.MediaCodecList
import android.media.MediaFormat
import android.os.Handler
import android.os.Looper
import android.view.Surface
import java.nio.ByteBuffer

/** Output target owned by the caller, not by the decoder. */
internal interface AvcSurface {
    val isValid: Boolean
}

internal data class AndroidAvcSurface(val surface: Surface) : AvcSurface {
    override val isValid: Boolean get() = surface.isValid
}

/** AVC discovery, independent of allocating and configuring a codec instance. */
internal interface AvcCodecFactory {
    fun candidates(): Sequence<AvcCandidate>
    fun createByName(name: String): AvcCodec
    fun createByMime(): AvcCodec
}

internal data class AvcCandidate(
    val name: String,
    val isHardwareAccelerated: Boolean,
    val supports: (width: Int, height: Int, fps: Int) -> Boolean,
)

/** The native codec operations used by the synchronous input and output paths. */
internal interface AvcCodec {
    val name: String
    fun configure(surface: AvcSurface, width: Int, height: Int, fps: Int, phase: H264LowLatencyConfigurePolicy.Phase)
    fun start()
    fun stop()
    fun release()
    fun setOutputSurface(surface: AvcSurface)
    fun dequeueInputBuffer(timeoutUs: Long): Int
    fun getInputBuffer(index: Int): ByteBuffer?
    fun queueInputBuffer(index: Int, size: Int, presentationTimeUs: Long, flags: Int)
    fun dequeueOutputBuffer(info: AvcOutputInfo, timeoutUs: Long): Int
    fun releaseOutputBuffer(index: Int, render: Boolean)
    /** Release with an explicit display timestamp in System.nanoTime, or immediate render when 0. */
    fun releaseOutputBufferAt(index: Int, renderTimestampNanos: Long) = releaseOutputBuffer(index, true)
    fun setFrameRenderedListener(listener: ((presentationTimeUs: Long) -> Unit)?)
}

internal class AvcOutputInfo(var presentationTimeUs: Long = 0, var flags: Int = 0)

internal object AndroidAvcCodecFactory : AvcCodecFactory {
    private const val MIME = MediaFormat.MIMETYPE_VIDEO_AVC

    override fun candidates(): Sequence<AvcCandidate> =
        MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos.asSequence()
            .filter { !it.isEncoder && it.supportedTypes.any { type -> type.equals(MIME, ignoreCase = true) } }
            .map { info ->
                AvcCandidate(info.name, info.isHardwareAccelerated) { width, height, fps ->
                    info.getCapabilitiesForType(MIME).videoCapabilities
                        ?.areSizeAndRateSupported(width, height, fps.toDouble()) == true
                }
            }

    override fun createByName(name: String): AvcCodec = AndroidAvcCodec(MediaCodec.createByCodecName(name))
    override fun createByMime(): AvcCodec = AndroidAvcCodec(MediaCodec.createDecoderByType(MIME))
}

private class AndroidAvcCodec(private val codec: MediaCodec) : AvcCodec {
    private val bufferInfo = MediaCodec.BufferInfo()
    override val name: String = codec.name

    override fun configure(
        surface: AvcSurface,
        width: Int,
        height: Int,
        fps: Int,
        phase: H264LowLatencyConfigurePolicy.Phase,
    ) {
        val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height)
        // A larger max input size was rejected on the MTK target.
        format.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 2_000_000)
        if (H264LowLatencyConfigurePolicy.usesAndroidLowLatency(phase)) {
            format.setInteger(MediaFormat.KEY_LOW_LATENCY, 1)
        }
        if (H264LowLatencyConfigurePolicy.usesVendorLowLatency(phase)) {
            format.setInteger(H264LowLatencyConfigurePolicy.VENDOR_LOW_LATENCY_KEY, 1)
        }
        format.setInteger(MediaFormat.KEY_PRIORITY, 0)
        format.setInteger(MediaFormat.KEY_FRAME_RATE, fps)
        codec.configure(format, (surface as AndroidAvcSurface).surface, null, 0)
    }

    override fun start() = codec.start()
    override fun stop() = codec.stop()
    override fun release() = codec.release()
    override fun setOutputSurface(surface: AvcSurface) = codec.setOutputSurface((surface as AndroidAvcSurface).surface)
    override fun dequeueInputBuffer(timeoutUs: Long): Int = codec.dequeueInputBuffer(timeoutUs)
    override fun getInputBuffer(index: Int): ByteBuffer? = codec.getInputBuffer(index)
    override fun queueInputBuffer(index: Int, size: Int, presentationTimeUs: Long, flags: Int) =
        codec.queueInputBuffer(index, 0, size, presentationTimeUs, flags)

    override fun dequeueOutputBuffer(info: AvcOutputInfo, timeoutUs: Long): Int {
        val index = codec.dequeueOutputBuffer(bufferInfo, timeoutUs)
        if (index >= 0) {
            info.presentationTimeUs = bufferInfo.presentationTimeUs
            info.flags = bufferInfo.flags
        }
        return index
    }

    override fun releaseOutputBuffer(index: Int, render: Boolean) = codec.releaseOutputBuffer(index, render)

    override fun releaseOutputBufferAt(index: Int, renderTimestampNanos: Long) =
        codec.releaseOutputBuffer(index, renderTimestampNanos)

    override fun setFrameRenderedListener(listener: ((presentationTimeUs: Long) -> Unit)?) {
        if (listener == null) {
            codec.setOnFrameRenderedListener(null, null)
        } else {
            codec.setOnFrameRenderedListener({ _, pts, _ -> listener(pts) }, Handler(Looper.getMainLooper()))
        }
    }
}
