package me.trinitrix.mirax.wfd.rtsp

import android.content.Context
import me.trinitrix.mirax.session.VideoMode

/** Negotiation observation is not available in release builds. */
@Suppress("UNUSED_PARAMETER")
internal fun openNegotiationTrace(context: Context?, sequence: Long): NegotiationTrace? = null

/** Inert type for the shared RTSP worker. */
@Suppress("UNUSED_PARAMETER")
internal class NegotiationTrace private constructor() {
    fun record(request: String, replies: List<String>, acceptedMode: VideoMode?) = Unit

    fun discard() = Unit

    fun finish() = Unit
}
