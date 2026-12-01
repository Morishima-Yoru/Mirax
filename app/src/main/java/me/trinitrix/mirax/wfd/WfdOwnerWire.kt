package me.trinitrix.mirax.wfd

import me.trinitrix.mirax.session.VideoMode

/**
 * Wire encoding helpers shared by privileged WFD owners.
 *
 * Breaks the adapter to bridge reverse dependency: adapters encode here
 * instead of calling back into [WfdOwnerBridge].
 */
internal object WfdOwnerWire {
    /**
     * Encode modes for the owner wire format (ASCII; not the UI × glyph).
     *
     * @param modes modes to encode
     * @return comma-separated `WIDTHxHEIGHT@REFRESH` in stable width, height, refresh order
     */
    fun encodeModes(modes: Collection<VideoMode>): String {
        return modes
            .sortedWith(compareBy({ it.width }, { it.height }, { it.refreshHz }))
            .joinToString(",") { "${it.width}x${it.height}@${it.refreshHz}" }
    }

    /**
     * Sanitize a broadcast name for the tab-separated helper wire.
     *
     * @param name untrusted broadcast name
     * @return name with tab and newline replaced by spaces
     */
    fun sanitizeName(name: String): String = name.replace('\t', ' ').replace('\n', ' ')
}
