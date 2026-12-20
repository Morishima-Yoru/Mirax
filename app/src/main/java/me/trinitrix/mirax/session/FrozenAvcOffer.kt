package me.trinitrix.mirax.session

import me.trinitrix.mirax.wfd.rtsp.WfdVideoFormatCodec

/**
 * Immutable M3 offer frozen for one connection: ordered modes and preferred hint.
 *
 * Prepared once when the connection offer freezes; the same value crosses the
 * session snapshot, controller and capability table without casts or a Set adapter.
 */
class FrozenAvcOffer private constructor(
    val modes: Set<VideoMode>,
    val preferredMode: VideoMode?,
) {
    val size: Int get() = modes.size
    val isEmpty: Boolean get() = modes.isEmpty()

    operator fun contains(mode: VideoMode): Boolean = mode in modes

    override fun equals(other: Any?): Boolean =
        other is FrozenAvcOffer && other.modes == modes && other.preferredMode == preferredMode

    override fun hashCode(): Int = 31 * modes.hashCode() + (preferredMode?.hashCode() ?: 0)

    override fun toString(): String = "FrozenAvcOffer(modes=$modes, preferredMode=$preferredMode)"

    companion object {
        private const val INTERACTIVE_REFRESH_HZ = 30
        private const val MAX_WIRE_FIELD = 0xFFFF

        /** Prepares one frozen offer from settings; the only place offer modes are widened. */
        fun prepare(offeredModes: Set<VideoMode>, preferred: VideoMode?, touchEnabled: Boolean): FrozenAvcOffer {
            val base = offeredModes.filter(::isOfferable)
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
