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

    companion object {
        // The supported header and alignment use at most 319 RBSP bits; leave room for escapes.
        private const val IDR_PREFIX_BYTES = 64

        /**
         * @param accessUnit A complete Annex B AVC access unit.
         * @return The observed sample, or null when no sample can be attributed.
         */
        fun parse(accessUnit: ByteArray): AvcSample? {
            if (accessUnit.size > 0xffff) return null // A bounded PES has a 16-bit length.
            return try {
                val spsById = mutableMapOf<Int, Pair<SpsSize, BitReader>?>()
                val ppsById = mutableMapOf<Int, Pair<Int, BitReader>?>()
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
                                sample = spsReader.readSample(sps, ppsId)
                            } else {
                                if (firstMb <= lastFirstMb || ppsId != first.ppsId) return null
                                val sps = spsById[first.spsId]?.first ?: return null
                                val pps = activePps ?: return null
                                val tail = accessUnit.hasRbspTail(prefixEnd, end)
                                if (reader.readIdrHeader(sps, pps, tail) != idrIdentity) return null
                            }
                            lastFirstMb = firstMb
                        }
                        6, 9, 10, 11, 12 -> check((header and 0x60) == 0)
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

        /** Reads the raw VUI and derives a rate only for unambiguous fixed timing. */
        private fun BitReader.readSample(sps: SpsSize, ppsId: Int): AvcSample {
            var tick: Long? = null
            var scale: Long? = null
            var fixed: Boolean? = null
            var picStruct: Boolean? = null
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
                if (nalHrd || vclHrd) u(1)
                picStruct = flag()
                if (flag()) {
                    u(1)
                    repeat(4) { ue(16) }
                    val reorder = ue(16)
                    check(ue(16) >= reorder)
                }
            }
            finishRbsp()
            val period = tick?.times(2L) // A frame uses two VUI ticks in the supported progressive form.
            val hz = if (sps.progressive && fixed == true && picStruct == false &&
                period != null && period > 0 && scale != null && scale > 0 && scale % period == 0L
            ) {
                (scale / period).toInt()
            } else {
                null
            }
            return AvcSample(
                sps.size.width, sps.size.height, sps.id, ppsId, sps.progressive, tick, scale, fixed, picStruct, hz,
            )
        }

        /** Skips one optional HRD block to reach pic_struct_present_flag. */
        private fun BitReader.readHrd(): Boolean {
            if (!flag()) return false
            val count = ue(31) + 1
            u(8)
            repeat(count) {
                ue(0xffff_fffeL)
                ue(0xffff_fffeL)
                u(1)
            }
            u(20)
            return true
        }
    }
}
