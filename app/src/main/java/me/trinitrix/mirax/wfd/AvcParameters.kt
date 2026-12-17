package me.trinitrix.mirax.wfd

import java.io.ByteArrayOutputStream
import me.trinitrix.mirax.wfd.rtsp.SpsParser

/** PLAY-local Annex B parameter sets. Pictures keep the versions present at their first slice. */
internal class AvcParameters {
    data class Binding(val sps: ByteArray, val pps: ByteArray)

    data class Picture(
        val bytes: ByteArray,
        val idr: Boolean,
        val binding: Binding,
        val hasInlineConfig: Boolean,
        val spsInfo: SpsParser.Size?,
    )

    private class Parameter(
        val bytes: ByteArray,
        val spsId: Int,
        val spsHeader: SpsParser.Size?,
        var seenIn: Long,
        var start: Int,
    )

    private val sps = arrayOfNulls<Parameter>(32)
    private val pps = arrayOfNulls<Parameter>(256)
    private var unit = 0L

    fun clear() {
        sps.fill(null)
        pps.fill(null)
    }

    /** Store valid parameters independently; admit only an intact picture with one bound pair. */
    fun inspect(bytes: ByteArray): Picture? {
        unit++
        var spsStart = -1
        var ppsStart = -1
        var parameterCount = 0
        var binding: Binding? = null
        var bindingInfo: SpsParser.Size? = null
        var idr = false
        var invalid = false
        for (nal in nals(bytes)) {
            when (nal.type) {
                7, 8 -> {
                    parameterCount++
                    if (!remember(bytes, nal)) invalid = true
                }
                1, 5 -> {
                    val isIdr = nal.type == 5
                    val slice = slicePrefix(bytes, nal, isIdr)
                    val picturePps = slice?.let { pps.getOrNull(it.ue(255)) }
                    val pictureSps = picturePps?.let { sps[it.spsId] }
                    if (slice == null || picturePps == null || pictureSps == null ||
                        !readPictureIdentity(slice, pictureSps.spsHeader, isIdr)
                    ) {
                        invalid = true
                        continue
                    }
                    val sliceBinding = Binding(pictureSps.bytes, picturePps.bytes)
                    if (binding == null) {
                        binding = sliceBinding
                        bindingInfo = pictureSps.spsHeader
                        idr = isIdr
                        spsStart = if (pictureSps.seenIn == unit) pictureSps.start else -1
                        ppsStart = if (picturePps.seenIn == unit) picturePps.start else -1
                    } else if (sliceBinding != binding || idr != isIdr) {
                        invalid = true
                    }
                }
                2, 3, 4 -> invalid = true // Data partitions are outside the WFD AVC profiles.
            }
        }
        if (invalid || binding == null) return null
        // The inline pair can replace CSD only when its SPS precedes its PPS.
        val inline = spsStart >= 0 && ppsStart > spsStart
        // Do not pass partial, unrelated, or late parameter sets along with the bound picture.
        val picture = if (parameterCount == (if (inline) 2 else 0)) bytes else {
            val output = ByteArrayOutputStream()
            for (nal in nals(bytes)) {
                if (nal.type in 7..8 && !(inline && (nal.start == spsStart || nal.start == ppsStart))) continue
                output.write(bytes, nal.start, nal.next - nal.start)
            }
            output.toByteArray()
        }
        return Picture(picture, idr, binding, inline, bindingInfo)
    }

    private fun remember(bytes: ByteArray, nal: Nal): Boolean {
        if (nal.headerByte and 0xe0 !in 0x20..0x60 || nal.end - nal.header > MAX_PARAMETER_BYTES) return false
        val rbsp = rbsp(bytes, nal.header + 1, nal.end) ?: return false
        val bits = Bits(rbsp, rbspDataBits(rbsp))
        val id: Int
        val spsId: Int
        val spsHeader: SpsParser.Size?
        val table: Array<Parameter?>
        if (nal.type == 7) {
            if (bits.read(24) < 0 || rbsp[1].toInt() and 3 != 0) return false
            id = bits.ue(31)
            if (id < 0) return false
            spsHeader = SpsParser.parseNalStrict(bytes, nal.header, nal.end - nal.header) ?: return false
            spsId = id
            table = sps
        } else {
            id = bits.ue(255)
            spsId = bits.ue(31)
            if (id < 0 || spsId < 0 || !validPpsBody(bits)) return false
            spsHeader = null
            table = pps
        }
        val canonical = START_CODE + bytes.copyOfRange(nal.header, nal.end)
        val previous = table[id]
        if (previous != null && previous.bytes.contentEquals(canonical)) {
            previous.seenIn = unit
            previous.start = nal.start
        } else {
            table[id] = Parameter(canonical, spsId, spsHeader, unit, nal.start)
        }
        return true
    }

    private fun validPpsBody(bits: Bits): Boolean {
        // WFD uses constrained baseline/high: no slice groups, 8-bit 4:2:0.
        if (bits.read(2) < 0 || bits.ue(0) < 0 || bits.ue(31) < 0 || bits.ue(31) < 0 ||
            bits.read(1) < 0 || bits.read(2) !in 0..2 || !bits.seIn(-26..25) ||
            !bits.seIn(-26..25) || !bits.seIn(-12..12) || bits.read(3) < 0
        ) return false
        if (!bits.hasBits) return true
        val transform8x8 = bits.read(1)
        val scaling = bits.read(1)
        if (scaling < 0) return false
        if (scaling == 1) {
            repeat(6 + 2 * transform8x8) { list ->
                when (bits.read(1)) {
                    -1 -> return false
                    1 -> {
                        var next = 8
                        repeat(if (list < 6) 16 else 64) {
                            if (next != 0) {
                                val delta = bits.se()
                                if (delta !in -128..127) return false
                                next = (next + delta + 256) % 256
                            }
                        }
                    }
                }
            }
        }
        return bits.seIn(-12..12) && !bits.hasBits
    }

    private fun slicePrefix(bytes: ByteArray, nal: Nal, idr: Boolean): Bits? {
        if (nal.headerByte and 0x80 != 0 || (idr && nal.headerByte and 0x60 == 0)) return null
        val from = nal.header + 1
        val end = from + minOf(nal.end - from, SLICE_PREFIX_BYTES)
        val prefix = rbsp(bytes, from, end, nal.end) ?: return null
        val bits = Bits(prefix, if (end == nal.end) rbspDataBits(prefix) else prefix.size * 8)
        if (bits.ue(Int.MAX_VALUE) < 0) return null
        val type = bits.ue(9)
        if (type < 0 || (idr && type % 5 != 2 && type % 5 != 4)) return null
        return bits
    }

    private fun readPictureIdentity(bits: Bits, sps: SpsParser.Size?, idr: Boolean): Boolean {
        if (sps == null || (sps.separateColourPlane && bits.read(2) !in 0..2)) return false
        if (bits.read(sps.frameNumBits) < 0) return false
        if (!sps.frameMbsOnly) {
            val fieldPicture = bits.read(1)
            if (fieldPicture < 0 || (fieldPicture == 1 && bits.read(1) < 0)) return false
        }
        return !idr || bits.ue(65_535) >= 0
    }

    private fun rbspDataBits(rbsp: ByteArray): Int =
        rbsp.size * 8 - Integer.numberOfTrailingZeros(rbsp.last().toInt() and 0xff) - 1

    private class Bits(private val bytes: ByteArray, private val end: Int) {
        private var bit = 0
        val hasBits get() = bit < end

        fun read(count: Int): Int {
            if (bit + count > end) return -1
            var value = 0
            repeat(count) {
                value = (value shl 1) or (bytes[bit / 8].toInt() shr (7 - bit % 8) and 1)
                bit++
            }
            return value
        }

        fun ue(max: Int): Int {
            var zeros = 0
            while (true) {
                when (read(1)) {
                    1 -> break
                    -1 -> return -1
                    0 -> if (++zeros > 30) return -1
                }
            }
            val suffix = read(zeros)
            if (suffix < 0) return -1
            return ((1 shl zeros) - 1 + suffix).takeIf { it <= max } ?: -1
        }

        fun se(): Int {
            val code = ue(Int.MAX_VALUE)
            if (code < 0) return Int.MIN_VALUE
            return if (code % 2 == 0) -(code / 2) else code / 2 + 1
        }

        fun seIn(range: IntRange): Boolean = se() in range
    }

    private data class Nal(val start: Int, val header: Int, val end: Int, val next: Int, val headerByte: Int) {
        val type get() = headerByte and 0x1f
    }

    private fun nals(bytes: ByteArray): Sequence<Nal> = sequence {
        var start = findStart(bytes, 0)
        while (start < bytes.size) {
            val header = start + if (bytes[start + 2] == 1.toByte()) 3 else 4
            val next = findStart(bytes, header)
            if (header < next) {
                var end = next
                while (end > header + 1 && bytes[end - 1] == 0.toByte()) end--
                yield(Nal(start, header, end, next, bytes[header].toInt() and 0xff))
            }
            start = next
        }
    }

    private fun findStart(bytes: ByteArray, from: Int): Int {
        for (i in from until bytes.size - 2) {
            if (bytes[i] != 0.toByte() || bytes[i + 1] != 0.toByte()) continue
            val third = bytes[i + 2].toInt()
            if (third == 1 || (third == 0 && i + 3 < bytes.size && bytes[i + 3] == 1.toByte())) return i
        }
        return bytes.size
    }

    private fun rbsp(bytes: ByteArray, from: Int, end: Int, nalEnd: Int = end): ByteArray? {
        val result = ByteArray(end - from)
        var size = 0
        var zeros = 0
        for (i in from until end) {
            val value = bytes[i].toInt() and 0xff
            if (zeros == 2 && value <= 3) {
                if (value != 3 || i + 1 >= nalEnd || (bytes[i + 1].toInt() and 0xff) > 3) return null
                zeros = 0
                continue
            }
            result[size++] = bytes[i]
            zeros = if (value == 0) zeros + 1 else 0
        }
        return if (size == 0) null else result.copyOf(size)
    }

    private companion object {
        val START_CODE = byteArrayOf(0, 0, 0, 1)
        const val MAX_PARAMETER_BYTES = 16 * 1024
        const val SLICE_PREFIX_BYTES = 24
    }
}
