package me.trinitrix.mirax.wfd

import android.media.MediaCodec
import android.media.MediaFormat
import android.os.Handler
import android.view.Surface
import java.nio.ByteBuffer

/**
 * Strongly-typed observable abstraction for AVC codec input and lifecycle.
 *
 * Shares the identical submit/drain/generation/lifecycle path between production
 * Android MediaCodec and deterministic test doubles.
 */
internal interface AvcCodecInput {
    val name: String

    /**
     * Capacity of the most recently dequeued input buffer, or -1 when unknown.
     *
     * Callers use it to tell a transient "no buffer yet" from a buffer the
     * device will never grow; only the latter may drop the unit instead of
     * retrying forever.
     */
    val lastInputCapacityBytes: Int get() = -1

    fun configure(format: MediaFormat, surface: Surface)

    fun start()

    fun setOutputSurface(surface: Surface)

    fun queueInput(
        bytes: ByteArray,
        ptsUs: Long,
        flags: Int,
        traceSessionId: Long,
        traceGeneration: Long,
        pesSequence: Long,
        codecGeneration: Long,
    ): Boolean

    fun dequeueOutputBuffer(info: MediaCodec.BufferInfo, timeoutUs: Long): Int

    fun releaseOutputBuffer(index: Int, render: Boolean)

    fun setOnFrameRenderedListener(listener: MediaCodec.OnFrameRenderedListener?, handler: Handler?)

    fun stop()

    fun release()
}

/** Production wrapper delegating directly to Android's [MediaCodec]. */
internal class AndroidAvcCodecInput(private val codec: MediaCodec) : AvcCodecInput {
    override val name: String get() = codec.name

    override var lastInputCapacityBytes: Int = -1
        private set

    override fun configure(format: MediaFormat, surface: Surface) {
        codec.configure(format, surface, null, 0)
    }

    override fun start() {
        codec.start()
    }

    override fun setOutputSurface(surface: Surface) {
        codec.setOutputSurface(surface)
    }

    override fun queueInput(
        bytes: ByteArray,
        ptsUs: Long,
        flags: Int,
        traceSessionId: Long,
        traceGeneration: Long,
        pesSequence: Long,
        codecGeneration: Long,
    ): Boolean {
        var index = codec.dequeueInputBuffer(0)
        if (index < 0) {
            index = codec.dequeueInputBuffer(2_000)
        }
        if (index < 0) return false
        val buffer: ByteBuffer? = codec.getInputBuffer(index)
        if (buffer == null) {
            // Android contract: a dequeued index stays ours until it is returned.
            // Return it empty so the input ring is not silently drained. The
            // capacity stays unknown (-1): no buffer says nothing about the ring,
            // so the caller retries instead of dropping the unit.
            lastInputCapacityBytes = -1
            android.util.Log.e("AvcCodecInput", "getInputBuffer($index) returned null; returning index")
            codec.queueInputBuffer(index, 0, 0, 0L, 0)
            return false
        }
        if (buffer.capacity() < bytes.size) {
            // The ring will never grow, so retrying spins forever on the same unit.
            // Report the real capacity so the caller can drop the unit instead.
            lastInputCapacityBytes = buffer.capacity()
            android.util.Log.e(
                "AvcCodecInput",
                "Input buffer capacity ${buffer.capacity()} < sample size ${bytes.size}",
            )
            codec.queueInputBuffer(index, 0, 0, 0L, 0)
            return false
        }
        lastInputCapacityBytes = -1
        buffer.clear()
        buffer.put(bytes)
        codec.queueInputBuffer(index, 0, bytes.size, ptsUs, flags)
        return true
    }

    override fun dequeueOutputBuffer(info: MediaCodec.BufferInfo, timeoutUs: Long): Int =
        codec.dequeueOutputBuffer(info, timeoutUs)

    override fun releaseOutputBuffer(index: Int, render: Boolean) {
        codec.releaseOutputBuffer(index, render)
    }

    override fun setOnFrameRenderedListener(listener: MediaCodec.OnFrameRenderedListener?, handler: Handler?) {
        codec.setOnFrameRenderedListener(listener, handler)
    }

    override fun stop() {
        codec.stop()
    }

    override fun release() {
        codec.release()
    }

    companion object {
        fun create(name: String?): AvcCodecInput {
            val codec = if (name == null) {
                MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
            } else {
                MediaCodec.createByCodecName(name)
            }
            return AndroidAvcCodecInput(codec)
        }
    }
}
