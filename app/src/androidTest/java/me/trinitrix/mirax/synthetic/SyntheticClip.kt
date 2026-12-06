package me.trinitrix.mirax.synthetic

import android.content.res.AssetManager
import android.media.MediaExtractor
import android.media.MediaFormat
import java.nio.ByteBuffer

/** Loads only the first independent AVC sample from the existing instrumentation asset. */
internal object SyntheticClip {
    /** @return an Annex-B access unit with SPS, PPS and IDR, not MP4 container bytes. */
    fun firstAccessUnit(assets: AssetManager): ByteArray {
        val extractor = MediaExtractor()
        try {
            assets.openFd("standby-spatial-320x240.mp4").use { asset ->
                extractor.setDataSource(asset.fileDescriptor, asset.startOffset, asset.length)
                val track = (0 until extractor.trackCount).first { index ->
                    extractor.getTrackFormat(index).getString(MediaFormat.KEY_MIME) == MediaFormat.MIMETYPE_VIDEO_AVC
                }
                val format = extractor.getTrackFormat(track)
                check(format.getInteger(MediaFormat.KEY_WIDTH) == 320 && format.getInteger(MediaFormat.KEY_HEIGHT) == 240)
                val sps = format.codecData("csd-0")
                val pps = format.codecData("csd-1")
                check(sps.getOrNull(4)?.toInt()?.and(0x1F) == 7 && pps.getOrNull(4)?.toInt()?.and(0x1F) == 8)
                extractor.selectTrack(track)
                val size = extractor.sampleSize
                check(size in 1L..65_527L && (extractor.sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC) != 0)
                val sample = ByteBuffer.allocate(size.toInt())
                check(extractor.readSampleData(sample, 0) == sample.capacity())
                val annexB = sample.toAnnexB()
                check((0 until annexB.size - 4).any { offset ->
                    annexB[offset] == 0.toByte() && annexB[offset + 1] == 0.toByte() &&
                        annexB[offset + 2] == 0.toByte() && annexB[offset + 3] == 1.toByte() &&
                        (annexB[offset + 4].toInt() and 0x1F) == 5
                }) { "AVC sample has no IDR NAL unit" }
                return sps + pps + annexB
            }
        } finally {
            extractor.release()
        }
    }

    private fun MediaFormat.codecData(key: String): ByteArray {
        val buffer = checkNotNull(getByteBuffer(key)).duplicate()
        return ByteArray(buffer.remaining()).also(buffer::get)
    }

    private fun ByteBuffer.toAnnexB(): ByteArray {
        position(0)
        // MPEG4Extractor normally replaces the asset's four-byte AVC lengths itself.
        if (getInt(0) != 1) {
            while (hasRemaining()) {
                val offset = position()
                check(remaining() >= Int.SIZE_BYTES)
                val size = int
                check(size in 1..remaining())
                putInt(offset, 1)
                position(position() + size)
            }
        }
        return array()
    }
}
