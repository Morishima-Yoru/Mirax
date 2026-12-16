package me.trinitrix.mirax.wfd.rtsp

import me.trinitrix.mirax.wfd.rtsp.SpsParser.BitReader
import me.trinitrix.mirax.wfd.rtsp.SpsParser.SpsSize

/** Scalar stream metadata from an AVC IDR and its active parameter sets. */
internal data class AvcSample(
    val width: Int,
    val height: Int,
    val spsId: Int,
    val ppsId: Int,
    val progressive: Boolean,
    val numUnitsInTick: Long?,
    val timeScale: Long?,
    val fixedFrameRate: Boolean?,
    val picStructPresent: Boolean?,
    val picStruct: Int?,
    val nominalHz: Int?,
) {
    /** A null bottomField denotes a frame; a non-null value identifies its field parity. */
    private data class IdrIdentity(
        val idrPicId: Int,
        val colourPlane: Int?,
        val bottomField: Boolean?,
        val poc: Int,
        val pocDelta: Int,
    )

    /** PPS fields that control the supported IDR slice header. */
    private data class SlicePps(
        val cabac: Boolean,
        val bottomFieldPocPresent: Boolean,
        val initialQp: Int,
        val deblockingPresent: Boolean,
    )

    /** Widths for buffering_period and pic_timing in one HRD syntax block. */
    private data class Hrd(
        val cpbCount: Int,
        val initialDelayBits: Int,
        val removalDelayBits: Int,
        val outputDelayBits: Int,
        val timeOffsetBits: Int,
    )

    companion object {
        // The supported header and alignment use at most 319 RBSP bits; leave room for escapes.
        private const val IDR_PREFIX_BYTES = 64

        /**
         * @param accessUnit A complete Annex B AVC access unit.
         * @return The observed sample, or null when no sample can be attributed.
         */
        fun parse(accessUnit: ByteArray): AvcSample? {
            if (accessUnit.size > MpegTsDepacketizer.MAX_AVC_OBSERVATION_BYTES) return null
            return try {
                val spsById = mutableMapOf<Int, Pair<SpsSize, BitReader>?>()
                val ppsById = mutableMapOf<Int, Pair<Int, BitReader>?>()
                val leadingSei = mutableListOf<IntRange>()
                var sample: AvcSample? = null
                var activePps: SlicePps? = null
                var idrIdentity: IdrIdentity? = null
                var lastFirstMb = -1
                var vclEnded = false
                var prefix = startCode(accessUnit, 0)
                if (prefix == accessUnit.size || (0 until prefix).any { accessUnit[it] != 0.toByte() }) return null
                while (prefix < accessUnit.size) {
                    val start = prefix + 3
                    prefix = startCode(accessUnit, start)
                    var end = prefix
                    while (end > start && accessUnit[end - 1] == 0.toByte()) end--
                    if (end <= start) return null
                    val header = accessUnit[start].toInt()
                    if ((header and 0x80) != 0) return null
                    val type = header and 0x1f
                    if (sample != null && type in 6..11) vclEnded = true
                    when (type) {
                        6 -> {
                            check((header and 0x60) == 0)
                            if (sample == null) leadingSei.add(start until end)
                        }
                        7 -> {
                            val reader = accessUnit.rbsp(start, end)
                            val sps = SpsParser.readSpsSize(reader)
                            if (sample?.spsId == sps.id) return null
                            spsById[sps.id] = if (sps.id in spsById) null else sps to reader
                        }
                        8 -> {
                            if ((header and 0x60) == 0) return null
                            val reader = accessUnit.rbsp(start, end)
                            reader.u(8)
                            val ppsId = reader.ue(255)
                            val spsId = reader.ue(31)
                            if (sample?.ppsId == ppsId) return null
                            ppsById[ppsId] = if (ppsId in ppsById) null else spsId to reader
                        }
                        in 1..5 -> {
                            if (vclEnded || type != 5 || (header and 0x60) == 0) return null
                            val first = sample
                            val prefixEnd = if (first == null) end else minOf(end, start + IDR_PREFIX_BYTES)
                            val reader = accessUnit.rbsp(start, prefixEnd)
                            reader.u(8)
                            val firstMb = reader.ue()
                            if (reader.ue(9) % 5 != 2) return null
                            val ppsId = reader.ue(255)
                            if (first == null) {
                                if (firstMb != 0) return null
                                val (spsId, ppsReader) = ppsById[ppsId] ?: return null
                                val (sps, spsReader) = spsById[spsId] ?: return null
                                val pps = ppsReader.readPpsTail(sps)
                                activePps = pps
                                idrIdentity = reader.readIdrHeader(sps, pps, hasRbspTail = false)
                                sample = spsReader.readSample(sps, ppsId, accessUnit, leadingSei)
                            } else {
                                if (firstMb <= lastFirstMb || ppsId != first.ppsId) return null
                                val sps = spsById[first.spsId]?.first ?: return null
                                val pps = activePps ?: return null
                                val tail = accessUnit.hasRbspTail(prefixEnd, end)
                                if (reader.readIdrHeader(sps, pps, tail) != idrIdentity) return null
                            }
                            lastFirstMb = firstMb
                        }
                        in 9..12 -> {
                            check((header and 0x60) == 0)
                            if (type != 12) leadingSei.clear()
                        }
                        else -> return null
                    }
                }
                sample
            } catch (_: IllegalStateException) {
                null
            }
        }

        /** Finds the three-byte suffix shared by both Annex B start codes. */
        private fun startCode(data: ByteArray, from: Int): Int {
            for (i in from until data.size - 2) {
                if (data[i] == 0.toByte() && data[i + 1] == 0.toByte() && data[i + 2] == 1.toByte()) return i
            }
            return data.size
        }

        private fun ByteArray.rbsp(start: Int, end: Int): BitReader =
            BitReader(SpsParser.ebspToRbsp(this, start, end - start, true))

        /** Finds a non-padding RBSP byte beyond the bounded continuation prefix without copying it. */
        private fun ByteArray.hasRbspTail(prefixEnd: Int, end: Int): Boolean {
            for (i in end - 1 downTo prefixEnd) {
                if (this[i] == 0.toByte()) continue
                if (this[i] != 3.toByte() || this[i - 1] != 0.toByte() || this[i - 2] != 0.toByte()) return true
            }
            return false
        }

        private fun BitReader.flag(): Boolean = u(1) == 1

        /** Validates the supported IDR header without decoding slice data. */
        private fun BitReader.readIdrHeader(sps: SpsSize, pps: SlicePps, hasRbspTail: Boolean): IdrIdentity {
            val colourPlane = if (sps.separateColourPlane) u(2).also { check(it < 3) } else null
            check(u(sps.frameNumBits) == 0)
            val bottomField = if (!sps.progressive && flag()) flag() else null
            val idrPicId = ue(65535)
            val poc = when {
                sps.pocLsbBits > 0 -> u(sps.pocLsbBits)
                sps.pocDeltaPresent -> se()
                else -> 0
            }
            val hasPoc = sps.pocLsbBits > 0 || sps.pocDeltaPresent
            val pocDelta = if (hasPoc && pps.bottomFieldPocPresent && bottomField == null) se() else 0
            u(2) // no_output_of_prior_pics_flag and long_term_reference_flag
            check(se() in (-sps.qpBdOffsetY - pps.initialQp)..(51 - pps.initialQp))
            if (pps.deblockingPresent && ue(2) != 1) {
                check(se() in -6..6)
                check(se() in -6..6)
            }
            if (pps.cabac) while (!byteAligned()) check(flag())
            check(hasRbspTail || moreRbspData())
            return IdrIdentity(idrPicId, colourPlane, bottomField, poc, pocDelta)
        }

        /** Reads the supported PPS syntax after its two IDs. */
        private fun BitReader.readPpsTail(sps: SpsSize): SlicePps {
            val cabac = flag()
            val bottomFieldPocPresent = flag()
            ue(0) // shortcut: no FMO, extend only for a sender that uses slice groups.
            ue(31)
            ue(31)
            u(1)
            check(u(2) < 3)
            val initialQpMinus26 = se()
            check(initialQpMinus26 in (-26 - sps.qpBdOffsetY)..25)
            check(se() in -26..25)
            check(se() in -12..12)
            val deblockingPresent = flag()
            u(1)
            check(!flag()) // shortcut: no redundant pictures, extend only for a sender that uses them.
            if (moreRbspData()) {
                u(1)
                check(!flag()) // shortcut: no PPS scaling matrix, extend only for a sender that uses one.
                check(se() in -12..12)
            }
            finishRbsp()
            return SlicePps(cabac, bottomFieldPocPresent, initialQpMinus26 + 26, deblockingPresent)
        }

        /** Reads active VUI and uses only picture timing bound to the same access unit. */
        private fun BitReader.readSample(
            sps: SpsSize,
            ppsId: Int,
            accessUnit: ByteArray,
            leadingSei: List<IntRange>,
        ): AvcSample {
            var tick: Long? = null
            var scale: Long? = null
            var fixed: Boolean? = null
            var picStructPresent: Boolean? = null
            var picStruct: Int? = null
            if (flag()) {
                if (flag()) {
                    val aspectRatio = u(8)
                    check(aspectRatio <= 16 || aspectRatio == 255)
                    if (aspectRatio == 255) u(32)
                }
                if (flag()) u(1)
                if (flag()) {
                    check(u(3) <= 5)
                    u(1)
                    if (flag()) u(24)
                }
                if (flag()) {
                    ue(5)
                    ue(5)
                }
                if (flag()) {
                    tick = u(32).toLong() and 0xffff_ffffL
                    scale = u(32).toLong() and 0xffff_ffffL
                    fixed = flag()
                }
                val nalHrd = readHrd()
                val vclHrd = readHrd()
                if (nalHrd != null || vclHrd != null) u(1)
                picStructPresent = flag()
                if (picStructPresent) picStruct = accessUnit.readSeiPicStruct(leadingSei, sps.id, nalHrd, vclHrd)
                if (flag()) {
                    u(1)
                    repeat(4) { ue(16) }
                    val reorder = ue(16)
                    check(ue(16) >= reorder)
                }
            }
            finishRbsp()
            val period = tick?.times(2L) // A frame uses two VUI ticks in the supported progressive form.
            val hz = if (sps.progressive && fixed == true && (picStructPresent == false || picStruct == 0) &&
                period != null && period > 0 && scale != null && scale > 0 && scale % period == 0L
            ) {
                (scale / period).toInt()
            } else {
                null
            }
            return AvcSample(
                sps.size.width, sps.size.height, sps.id, ppsId, sps.progressive, tick, scale, fixed,
                picStructPresent, picStruct, hz,
            )
        }

        /** Returns a single valid picture structure using the IDR's active SPS. */
        private fun ByteArray.readSeiPicStruct(
            leadingSei: List<IntRange>,
            spsId: Int,
            nalHrd: Hrd?,
            vclHrd: Hrd?,
        ): Int? {
            if (nalHrd != null && vclHrd != null &&
                (nalHrd.removalDelayBits != vclHrd.removalDelayBits ||
                    nalHrd.outputDelayBits != vclHrd.outputDelayBits || nalHrd.timeOffsetBits != vclHrd.timeOffsetBits)
            ) return null
            return try {
                var picStruct: Int? = null
                var bufferingPeriodSeen = false
                for (nal in leadingSei) {
                    val rbsp = SpsParser.ebspToRbsp(this, nal.first, nal.last - nal.first + 1, true)
                    check(rbsp.size >= 4 && rbsp.last() == 0x80.toByte())
                    var offset = 1
                    fun readExtendedByteValue(): Int {
                        var value = 0
                        do {
                            check(offset < rbsp.lastIndex)
                            val next = rbsp[offset++].toInt() and 0xff
                            value += next
                        } while (next == 0xff)
                        return value
                    }
                    while (offset < rbsp.lastIndex) {
                        val type = readExtendedByteValue()
                        val size = readExtendedByteValue()
                        check(size <= rbsp.lastIndex - offset)
                        if (type == 0 || type == 1) {
                            // A synthetic stop byte lets the shared reader check exact payload consumption.
                            val payload = BitReader(rbsp.copyOfRange(offset, offset + size + 1).apply {
                                this[size] = 0x80.toByte()
                            })
                            if (type == 0) {
                                check(!bufferingPeriodSeen && picStruct == null && payload.ue(31) == spsId)
                                for (hrd in listOfNotNull(nalHrd, vclHrd)) repeat(hrd.cpbCount) {
                                    check(payload.u(hrd.initialDelayBits) != 0)
                                    payload.u(hrd.initialDelayBits)
                                }
                                bufferingPeriodSeen = true
                            } else {
                                check(picStruct == null)
                                picStruct = payload.readPicTiming(nalHrd ?: vclHrd)
                            }
                            if (!payload.byteAligned()) {
                                check(payload.flag())
                                while (!payload.byteAligned()) check(!payload.flag())
                            }
                            payload.finishRbsp()
                        }
                        offset += size
                    }
                }
                picStruct
            } catch (_: IllegalStateException) {
                null
            }
        }

        /** Reads picture timing fields without retaining clock or delay values. */
        private fun BitReader.readPicTiming(hrd: Hrd?): Int {
            if (hrd != null) {
                u(hrd.removalDelayBits)
                u(hrd.outputDelayBits)
            }
            val picture = u(4)
            val clockCount = when (picture) {
                in 0..2 -> 1
                3, 4, 7 -> 2
                5, 6, 8 -> 3
                else -> error("reserved pic_struct")
            }
            repeat(clockCount) {
                if (flag()) readClockTimestamp(hrd?.timeOffsetBits ?: 24)
            }
            return picture
        }

        /** Checks the optional clock timestamp syntax, including its HRD-dependent offset. */
        private fun BitReader.readClockTimestamp(timeOffsetBits: Int) {
            check(u(2) < 3)
            u(1)
            check(u(5) <= 6)
            val fullTimestamp = flag()
            u(2)
            u(8)
            if (fullTimestamp || flag()) {
                check(u(6) < 60)
                if (fullTimestamp || flag()) {
                    check(u(6) < 60)
                    if (fullTimestamp || flag()) check(u(5) < 24)
                }
            }
            u(timeOffsetBits)
        }

        /** Reads one optional HRD block and retains only its delay and offset widths. */
        private fun BitReader.readHrd(): Hrd? {
            if (!flag()) return null
            val count = ue(31) + 1
            u(8)
            repeat(count) {
                ue(0xffff_fffeL)
                ue(0xffff_fffeL)
                u(1)
            }
            return Hrd(count, u(5) + 1, u(5) + 1, u(5) + 1, u(5))
        }
    }
}
