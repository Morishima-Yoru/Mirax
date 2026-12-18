package me.trinitrix.mirax.wfd

import java.util.Locale

/** Receiver AVC policy for the negotiated Microsoft latency role. */
internal enum class PlaybackLatencyRole(
    val avcPendingLimit: Int,
    val drainPollMs: Long,
    val useLowLatencyCodecHints: Boolean,
) {
    LOW(12, 1L, true),
    NORMAL(24, 2L, true),
    HIGH(24, 4L, false);

    val wireValue: String = name.lowercase(Locale.ROOT)

    companion object {
        /** @return The exact role token, ignoring casing and surrounding whitespace. */
        fun fromWire(value: String): PlaybackLatencyRole? {
            val token = value.trim().lowercase(Locale.ROOT)
            return entries.firstOrNull { it.wireValue == token }
        }
    }
}
