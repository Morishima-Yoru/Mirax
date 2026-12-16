package me.trinitrix.mirax.session

import me.trinitrix.mirax.wfd.rtsp.WfdVideoFormatCodec

/** Ordered, immutable M3 modes carried by the existing connection snapshot's set field. */
internal class FrozenAvcOffer private constructor(
    private val modes: Set<VideoMode>,
    val preferredMode: VideoMode?,
) : AbstractSet<VideoMode>() {
    override val size: Int get() = modes.size
    override fun contains(element: VideoMode): Boolean = element in modes
    override fun iterator(): Iterator<VideoMode> = modes.iterator()

    companion object {
        private const val INTERACTIVE_REFRESH_HZ = 30
        private const val MAX_WIRE_FIELD = 0xFFFF

        /** Reuses a snapshot's frozen offer; otherwise prepares a new one from settings. */
        fun prepare(modes: Set<VideoMode>, preferred: VideoMode?, touchEnabled: Boolean): FrozenAvcOffer {
            if (modes is FrozenAvcOffer) return modes
            val base = modes.filter(::isOfferable)
            val preferredMode = preferred?.takeIf { it in base }
            return FrozenAvcOffer(
                buildSet {
                    preferredMode?.let { add(it) }
                    addAll(base)
                    if (touchEnabled) base.mapNotNullTo(this, ::interactiveFallback)
                },
                preferredMode,
            )
        }

        /** Checks literal field sizes, AVC limits, and the opt-in bitmap's supported entries. */
        fun isOfferable(mode: VideoMode): Boolean =
            mode.width in 1..MAX_WIRE_FIELD && mode.height in 1..MAX_WIRE_FIELD &&
                mode.refreshHz in 1..MAX_WIRE_FIELD && H264Level51.fits(mode) &&
                (!MicrosoftVideoModes.contains(mode) || mode in MicrosoftVideoModes.catalog())

        private fun interactiveFallback(mode: VideoMode): VideoMode? {
            if (mode.refreshHz <= INTERACTIVE_REFRESH_HZ) return null
            val fallback = mode.copy(refreshHz = INTERACTIVE_REFRESH_HZ)
            // A refresh fallback cannot opt into a Microsoft sibling or invent a standard mode's literal.
            if (MicrosoftVideoModes.contains(mode) || MicrosoftVideoModes.contains(fallback)) return null
            if (WfdVideoFormatCodec.isStandardMode(mode) && !WfdVideoFormatCodec.isStandardMode(fallback)) return null
            return fallback
        }
    }
}
