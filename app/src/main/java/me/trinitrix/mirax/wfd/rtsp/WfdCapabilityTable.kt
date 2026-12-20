package me.trinitrix.mirax.wfd.rtsp

import me.trinitrix.mirax.session.FrozenAvcOffer
import me.trinitrix.mirax.session.MicrosoftVideoModes
import me.trinitrix.mirax.session.StandardVideoModes
import me.trinitrix.mirax.session.VideoMode
import me.trinitrix.mirax.wfd.MicrosoftCursorChannel
import me.trinitrix.mirax.wfd.PlaybackLatencyRole

/**
 * Capability answers for one RTSP connection. Built from the frozen offer
 * for that connection — never latches extra 720p/1080p after a pre-PLAY drop.
 *
 * Always advertises UIBC HIDC; the local touch preference gates live input only. Does not open the UIBC socket.
 * Interactive refresh alternatives are prepared once by [FrozenAvcOffer.prepare]; the PLAY path
 * passes its existing frozen offer directly so no second prepare runs.
 */
class WfdCapabilityTable internal constructor(
    private val offer: FrozenAvcOffer,
    private val friendlyName: String,
    private val touchEnabled: Boolean = false,
    maxBitrateBps: Long = StandardVideoModes.BITRATE_CAP_BPS,
) {
    /** Builds a table from raw settings, preparing the offer once for tests and standalone callers. */
    constructor(
        modes: Set<VideoMode>,
        preferred: VideoMode?,
        friendlyName: String,
        touchEnabled: Boolean = false,
        maxBitrateBps: Long = StandardVideoModes.BITRATE_CAP_BPS,
    ) : this(FrozenAvcOffer.prepare(modes, preferred, touchEnabled), friendlyName, touchEnabled, maxBitrateBps)

    private val modes: Set<VideoMode> = offer.modes

    /**
     * Interactive (UIBC) sessions include the bitrate and latency fields in M3,
     * even when the source omitted those names.
     */
    val interactiveHints: Boolean
        get() = touchEnabled

    /** Advertised encoder ceiling, not a measured or guaranteed throughput. */
    val advertisedMaxBitrateBps: Long = if (touchEnabled) {
        maxBitrateBps.coerceIn(INTERACTIVE_BITRATE_FLOOR_BPS, StandardVideoModes.BITRATE_CAP_BPS)
    } else {
        maxBitrateBps.coerceAtLeast(1L)
    }

    internal val adaptiveBitrateFloorBps: Long =
        if (touchEnabled) INTERACTIVE_BITRATE_FLOOR_BPS else StandardVideoModes.BITRATE_FLOOR_BPS

    /** Checks M4 against the same modes used by [valueFor]. */
    internal fun selectVideoMode(fields: List<Pair<String, String>>): VideoMode? =
        WfdVideoFormatCodec.selectM4(fields, modes)

    /** @return whether [mode] belongs to the frozen offer advertised for this connection. */
    internal fun admitsFrozenMode(mode: VideoMode): Boolean = mode in modes

    fun valueFor(name: String): String {
        return when (name) {
            "wfd_video_formats" -> WfdVideoFormatCodec.wfdVideoFormats(modes, offer.preferredMode)
            "wfdx_video_formats" -> WfdVideoFormatCodec.wfdxVideoFormats(modes, offer.preferredMode)
            "wfd2_video_formats" -> WfdVideoFormatCodec.wfd2VideoFormats(modes)
            "microsoft_custom_video_formats" -> WfdVideoFormatCodec.encodeCustomFormats(modes)
            "microsoft_video_formats" -> MicrosoftVideoModes.encode(modes)
            "wfd_audio_codecs", "wfd2_audio_codecs" -> WfdVideoFormatCodec.audioCodecs()
            "wfd_client_rtp_ports" -> WfdVideoFormatCodec.clientRtpPorts()
            "wfd_display_edid" -> {
                val edidMode = offer.preferredMode
                    ?: modes.firstOrNull { WfdVideoFormatCodec.isCustomMode(it) }
                    ?: modes.maxByOrNull { it.width.toLong() * it.height }
                    ?: return "none"
                WfdEdid.parameterValue(edidMode, friendlyName.take(13).ifEmpty { "Mirax" })
            }
            "wfd_connector_type" -> "07"
            "wfd_uibc_capability" -> UIBC_HIDC
            "wfd_idr_request_capability" -> "1"
            "microsoft_diagnostics_capability",
            "microsoft_rtcp_capability",
            -> "supported"
            "microsoft_latency_management_capability" -> PlaybackLatencyRole.NORMAL.wireValue
            "microsoft_max_bitrate" -> advertisedMaxBitrateBps.toString()
            "microsoft_audio_mute" -> "supported"
            // MS-WDHCE: "none" or "xor-support x-max y-max port" — not the bare token "supported".
            "microsoft_cursor" ->
                if (ADVERTISE_HARDWARE_CURSOR) {
                    MicrosoftCursorChannel.capabilityValue()
                } else {
                    "none"
                }
            "intel_friendly_name" -> friendlyName.ifEmpty { "Mirax" }
            "intel_sink_manufacturer_name" -> "Mirax"
            "intel_sink_model_name" -> "Mirax"
            "intel_sink_device_URL" -> "none"
            "intel_sink_version" -> "product_ID=Mirax hw_version=1 sw_version=1"
            "microsoft_format_change_capability" -> "supported"
            "wfd_coupled_sink",
            "wfd_content_protection",
            "wfd_3d_video_formats",
            "wfd_presentation_URL",
            "microsoft_color_space_conversion",
            "microsoft_multiscreen_projection",
            "wfd2_rotation_capability",
            "wfd2_video_stream_control",
            -> "none"
            else -> "none"
        }
    }

    companion object {
        private const val INTERACTIVE_BITRATE_FLOOR_BPS = 12_000_000L

        /**
         * When true, advertise [MS-WDHCE] hardware cursor so Windows stops burning
         * the pointer into the H.264 stream (the main mouse-lag feel on local echo).
         */
        const val ADVERTISE_HARDWARE_CURSOR: Boolean = true

        private const val UIBC_HIDC: String =
            "input_category_list=HIDC; generic_cap_list=none; " +
                "hidc_cap_list=SingleTouch/USB, MultiTouch/USB; port=none"
    }
}
