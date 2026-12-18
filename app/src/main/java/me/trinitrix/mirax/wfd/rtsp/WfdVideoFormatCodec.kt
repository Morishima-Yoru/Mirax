package me.trinitrix.mirax.wfd.rtsp

import me.trinitrix.mirax.session.MicrosoftVideoModes
import me.trinitrix.mirax.session.VideoMode

/**
 * Encodes and decodes Wi-Fi Display standard bitmaps and Microsoft custom formats.
 *
 * Standard modes are a bit set (CEA / VESA / HH), not an ordered list. Custom sizes
 * are literal width, height, and refresh. Wire field order is not a fallback priority.
 * Heights that are not multiples of 16 remain legal.
 *
 * There is no in-memory latch that adds 720p/1080p after a pre-PLAY drop — the
 * advertised set is exactly the [modes] given for that connection.
 */
object WfdVideoFormatCodec {
    const val RTP_PORT: Int = 19000
    const val H264_LEVEL_51: String = "40"

    private const val CUSTOM = "microsoft_custom_video_formats"
    private const val MICROSOFT = "microsoft_video_formats"
    private const val WFD2 = "wfd2_video_formats"
    private val LEGACY_SELECTION_PRIORITY = listOf(
        setOf(CUSTOM), setOf(MICROSOFT), setOf("wfd_video_formats", "wfdx_video_formats"),
    )
    internal val videoSelectionFields = LEGACY_SELECTION_PRIORITY.flatten().toSet() + WFD2
    private val WIRE_SPACES = Regex("\\s+")
    private val WIRE_HEX = Regex("[0-9A-Fa-f]+")

    /**
     * CEA table shared by classic bitmaps (bits 0..16) and WFD2 bitmaps (bits 0..26).
     * Interlaced slots duplicate their progressive refresh so a sink only sets the
     * first matching slot per distinct mode.
     */
    private val CEA: Array<VideoMode> = arrayOf(
        VideoMode(640, 480, 60),
        VideoMode(720, 480, 60),
        VideoMode(720, 480, 60),
        VideoMode(720, 576, 50),
        VideoMode(720, 576, 50),
        VideoMode(1280, 720, 30),
        VideoMode(1280, 720, 60),
        VideoMode(1920, 1080, 30),
        VideoMode(1920, 1080, 60),
        VideoMode(1920, 1080, 60),
        VideoMode(1280, 720, 25),
        VideoMode(1280, 720, 50),
        VideoMode(1920, 1080, 25),
        VideoMode(1920, 1080, 50),
        VideoMode(1920, 1080, 50),
        VideoMode(1280, 720, 24),
        VideoMode(1920, 1080, 24),
    )

    /** WFD R2 Table 71 CEA entries at bits 0..26; bits 27..47 stay reserved/clear. */
    private val WFD2_CEA: Array<VideoMode> = CEA + arrayOf(
        VideoMode(3840, 2160, 24),
        VideoMode(3840, 2160, 25),
        VideoMode(3840, 2160, 30),
        VideoMode(3840, 2160, 50),
        VideoMode(3840, 2160, 60),
        VideoMode(4096, 2160, 24),
        VideoMode(4096, 2160, 25),
        VideoMode(4096, 2160, 30),
        VideoMode(4096, 2160, 50),
        VideoMode(4096, 2160, 60),
    )

    /** Classic Table 35 VESA entries at bits 0..29. */
    private val VESA: Array<VideoMode> = arrayOf(
        VideoMode(800, 600, 30), VideoMode(800, 600, 60),
        VideoMode(1024, 768, 30), VideoMode(1024, 768, 60),
        VideoMode(1152, 864, 30), VideoMode(1152, 864, 60),
        VideoMode(1280, 768, 30), VideoMode(1280, 768, 60),
        VideoMode(1280, 800, 30), VideoMode(1280, 800, 60),
        VideoMode(1360, 768, 30), VideoMode(1360, 768, 60),
        VideoMode(1366, 768, 30), VideoMode(1366, 768, 60),
        VideoMode(1280, 1024, 30), VideoMode(1280, 1024, 60),
        VideoMode(1400, 1050, 30), VideoMode(1400, 1050, 60),
        VideoMode(1440, 900, 30), VideoMode(1440, 900, 60),
        VideoMode(1600, 900, 30), VideoMode(1600, 900, 60),
        VideoMode(1600, 1200, 30), VideoMode(1600, 1200, 60),
        VideoMode(1680, 1024, 30), VideoMode(1680, 1024, 60),
        VideoMode(1680, 1050, 30), VideoMode(1680, 1050, 60),
        VideoMode(1920, 1200, 30), VideoMode(1920, 1200, 60),
    )

    /** WFD R2 Table 72 VESA entries at bits 0..33; bits 34..47 stay reserved/clear. */
    private val WFD2_VESA: Array<VideoMode> = VESA + arrayOf(
        VideoMode(2560, 1440, 30),
        VideoMode(2560, 1440, 60),
        VideoMode(2560, 1600, 30),
        VideoMode(2560, 1600, 60),
    )

    private val HH: Array<VideoMode> = arrayOf(
        VideoMode(800, 480, 30), VideoMode(800, 480, 60),
        VideoMode(854, 480, 30), VideoMode(854, 480, 60),
        VideoMode(864, 480, 30), VideoMode(864, 480, 60),
        VideoMode(640, 360, 30), VideoMode(640, 360, 60),
        VideoMode(960, 540, 30), VideoMode(960, 540, 60),
        VideoMode(848, 480, 30), VideoMode(848, 480, 60),
    )

    private val STANDARD_LOOKUP: Set<VideoMode> =
        (WFD2_CEA + WFD2_VESA + HH).toSet()

    fun isStandardMode(mode: VideoMode): Boolean = mode in STANDARD_LOOKUP

    /**
     * Identifies literal modes not represented by either fixed bitmap family.
     *
     * @param mode mode to classify
     * @return whether a literal custom-format entry is needed
     */
    fun isCustomMode(mode: VideoMode): Boolean = !isStandardMode(mode) && !MicrosoftVideoModes.contains(mode)

    fun hex4(value: Int): String {
        require(value in 0..0xFFFF) { "field out of range: $value" }
        return String.format("%04X", value)
    }

    /**
     * Encode custom modes as space-separated hex width height refresh, comma between modes.
     */
    fun encodeCustomFormats(modes: Collection<VideoMode>): String {
        val customs = modes.filter { isCustomMode(it) }
        if (customs.isEmpty()) {
            return "none"
        }
        return customs.joinToString(", ") { mode ->
            "${hex4(mode.width)} ${hex4(mode.height)} ${hex4(mode.refreshHz)}"
        }
    }

    /** Reads exactly one width, height and refresh from a source selection. */
    fun parseCustomResolution(value: String?): VideoMode? {
        val fields = value?.trim()?.split(WIRE_SPACES) ?: return null
        if (fields.size != 3) return null
        val width = wireHex(fields[0], 4)?.toInt() ?: return null
        val height = wireHex(fields[1], 4)?.toInt() ?: return null
        val refresh = wireHex(fields[2], 4)?.toInt() ?: return null
        return if (width > 0 && height > 0 && refresh > 0) VideoMode(width, height, refresh) else null
    }

    private fun wireHex(value: String, digits: Int): Long? =
        value.takeIf { it.length == digits && WIRE_HEX.matches(it) }?.toLongOrNull(16)

    fun ceaMask(modes: Collection<VideoMode>): Long = maskFor(modes, CEA)

    fun vesaMask(modes: Collection<VideoMode>): Long = maskFor(modes, VESA)

    fun hhMask(modes: Collection<VideoMode>): Long = maskFor(modes, HH)

    /** WFD R2 Table 71 48-bit mask; classic-only modes never set reserved bits. */
    fun wfd2CeaMask(modes: Collection<VideoMode>): Long = maskFor(modes, WFD2_CEA)

    /** WFD R2 Table 72 48-bit mask; classic-only modes never set reserved bits. */
    fun wfd2VesaMask(modes: Collection<VideoMode>): Long = maskFor(modes, WFD2_VESA)

    private fun maskFor(modes: Collection<VideoMode>, table: Array<VideoMode>): Long {
        var mask = 0L
        val wanted = modes.toSet().toMutableSet()
        for (i in table.indices) {
            val entry = table[i]
            if (entry in wanted) {
                mask = mask or (1L shl i)
                // One bit per distinct mode — duplicate table slots are not a priority order.
                wanted.remove(entry)
            }
        }
        return mask
    }

    fun encodeCeaHex(modes: Collection<VideoMode>): String = String.format("%08X", ceaMask(modes))

    fun encodeVesaHex(modes: Collection<VideoMode>): String = String.format("%08X", vesaMask(modes))

    fun encodeHhHex(modes: Collection<VideoMode>): String = String.format("%08X", hhMask(modes))

    fun encodeCeaHexWfdx(modes: Collection<VideoMode>): String =
        String.format("%010X", ceaMask(modes))

    fun encodeVesaHexWfdx(modes: Collection<VideoMode>): String =
        String.format("%010X", vesaMask(modes))

    /**
     * Classic [wfd_video_formats] value for the advertised set.
     *
     * [preferred] supplies max-hres/max-vres when present in [modes]; otherwise
     * preferred-display-mode-supported is cleared.
     */
    fun wfdVideoFormats(modes: Set<VideoMode>, preferred: VideoMode?): String {
        val cea = encodeCeaHex(modes)
        val vesa = encodeVesaHex(modes)
        val hh = encodeHhHex(modes)
        val pref = preferred?.takeIf { it in modes }
            ?: modes.firstOrNull { isCustomMode(it) }
        return if (pref != null) {
            "00 01 03 $H264_LEVEL_51 $cea $vesa $hh 00 0000 0000 11 ${hex4(pref.width)} ${hex4(pref.height)}"
        } else {
            "00 00 03 $H264_LEVEL_51 $cea $vesa $hh 00 0000 0000 00 0000 0000"
        }
    }

    fun wfdxVideoFormats(modes: Set<VideoMode>, preferred: VideoMode?): String {
        val cea = encodeCeaHexWfdx(modes)
        val vesa = encodeVesaHexWfdx(modes)
        val hh = String.format("%08X", hhMask(modes))
        val pref = preferred?.takeIf { it in modes }
            ?: modes.firstOrNull { isCustomMode(it) }
        return if (pref != null) {
            "0000 01 0003 00$H264_LEVEL_51 $cea $vesa $hh 00 0000 0000 11 ${hex4(pref.width)} ${hex4(pref.height)}"
        } else {
            "0000 00 0003 00$H264_LEVEL_51 $cea $vesa $hh 00 0000 0000 00 0000 0000"
        }
    }

    /** Encodes the two WFD R2.1 AVC tuples with three 48-bit mode masks each. */
    fun wfd2VideoFormats(modes: Set<VideoMode>): String {
        val fields = "%012X %012X %012X 00 0000 0000 00".format(
            wfd2CeaMask(modes), wfd2VesaMask(modes), hhMask(modes),
        )
        return "00 01 04 00$H264_LEVEL_51 $fields, 01 01 00$H264_LEVEL_51 $fields 00"
    }

    /** Resolves one request against the frozen M3 offer, independently of field order. */
    internal fun selectM4(fields: List<Pair<String, String>>, offered: Set<VideoMode>): VideoMode? {
        val wfd2 = fields.filter { it.first == WFD2 }.map { it.second }.distinct()
        if (wfd2.isEmpty()) {
            for (names in LEGACY_SELECTION_PRIORITY) {
                val choices = fields.filter { it.first in names }.mapNotNull { (name, value) ->
                    legacySelection(name, value)?.takeIf { it in offered }
                }.distinct()
                if (choices.isNotEmpty()) return choices.singleOrNull()
            }
            return null
        }

        val bitmap = wfd2.singleOrNull()?.let(::wfd2Selection) ?: return null
        val geometry = bitmap.toMutableSet()
        var hasMicrosoftGeometry = false
        for ((name, value) in fields) {
            if (name == WFD2) continue
            val mode = legacySelection(name, value, requireSingleMode = true) ?: return null
            geometry.add(mode)
            if (name == CUSTOM || name == MICROSOFT) hasMicrosoftGeometry = true
        }
        if (bitmap.isEmpty() && !hasMicrosoftGeometry) return null
        return geometry.singleOrNull()?.takeIf { it in offered }
    }

    private fun legacySelection(name: String, value: String, requireSingleMode: Boolean = false): VideoMode? =
        when (name) {
            CUSTOM -> parseCustomResolution(value)?.takeIf(::isCustomMode)
            MICROSOFT -> MicrosoftVideoModes.decodeSelection(value)
            else -> fromBitmapValue(value, requireSingleMode)
        }

    /** Zero masks leave geometry to Microsoft; null means invalid or conflicting WFD2 masks. */
    private fun wfd2Selection(value: String): Set<VideoMode>? {
        val fields = value.trim().split(WIRE_SPACES)
        if (fields.size !in 11..12 || fields[1] != "01" || fields[2] !in setOf("01", "04")) return null
        val level = wireHex(fields[3], 4) ?: return null
        if (level.countOneBits() != 1 || level > 0x40) return null
        if (wireHex(fields[0], 2) == null || wireHex(fields[7], 2) == null ||
            wireHex(fields[8], 4) == null || wireHex(fields[9], 4) == null || wireHex(fields[10], 2) == null ||
            (fields.size == 12 && wireHex(fields[11], 2) == null)
        ) return null
        val cea = wireHex(fields[4], 12) ?: return null
        val vesa = wireHex(fields[5], 12) ?: return null
        val hh = wireHex(fields[6], 12) ?: return null
        return wfd2BitmapModes(cea, vesa, hh)?.takeIf { it.size <= 1 }
    }

    private fun wfd2BitmapModes(cea: Long, vesa: Long, hh: Long): Set<VideoMode>? {
        val modes = mutableSetOf<VideoMode>()
        for ((mask, table) in listOf(cea to WFD2_CEA, vesa to WFD2_VESA, hh to HH)) {
            if (mask ushr table.size != 0L) return null
            table.forEachIndexed { index, mode ->
                if (mask and (1L shl index) != 0L) modes.add(mode)
            }
        }
        return modes
    }

    private fun bitmapModes(cea: Long, vesa: Long, hh: Long): Set<VideoMode>? {
        val modes = mutableSetOf<VideoMode>()
        for ((mask, table) in listOf(cea to CEA, vesa to VESA, hh to HH)) {
            if (mask ushr table.size != 0L) return null
            table.forEachIndexed { index, mode ->
                if (mask and (1L shl index) != 0L) modes.add(mode)
            }
        }
        return modes
    }

    fun clientRtpPorts(): String =
        "RTP/AVP/UDP;unicast $RTP_PORT 0 mode=play"

    fun audioCodecs(): String = "LPCM 00000002 00"

    /** Decodes a legacy bitmap; when corroborating WFD2 it must select a single geometry. */
    fun fromBitmapValue(value: String?, requireSingleMode: Boolean = false): VideoMode? {
        val masks = value?.trim()?.split(WIRE_SPACES)?.mapNotNull { token ->
            when (token.length) {
                8, 10, 12 -> wireHex(token, token.length)
                else -> null
            }
        } ?: return null
        if (requireSingleMode) {
            if (masks.size != 3) return null
            return bitmapModes(masks[0], masks[1], masks[2])?.singleOrNull()
        }
        val cea = best(masks.getOrElse(0) { 0L }, CEA)
        val vesa = best(masks.getOrElse(1) { 0L }, VESA)
        val hh = best(masks.getOrElse(2) { 0L }, HH)
        return prefer(prefer(cea, vesa), hh)
    }

    private fun prefer(current: VideoMode?, candidate: VideoMode?): VideoMode? {
        if (candidate == null) {
            return current
        }
        if (current == null) {
            return candidate
        }
        val currentPixels = current.width * current.height
        val candidatePixels = candidate.width * candidate.height
        if (candidatePixels > currentPixels) {
            return candidate
        }
        if (candidatePixels == currentPixels && candidate.refreshHz > current.refreshHz) {
            return candidate
        }
        return current
    }

    private fun best(mask: Long, table: Array<VideoMode>): VideoMode? {
        if (mask <= 0) {
            return null
        }
        var chosen: VideoMode? = null
        var pixels = -1
        val limit = minOf(table.size, 48)
        for (i in 0 until limit) {
            if ((mask and (1L shl i)) == 0L) {
                continue
            }
            val mode = table[i]
            val area = mode.width * mode.height
            if (chosen == null || area > pixels || (area == pixels && mode.refreshHz > chosen.refreshHz)) {
                chosen = mode
                pixels = area
            }
        }
        return chosen
    }
}
