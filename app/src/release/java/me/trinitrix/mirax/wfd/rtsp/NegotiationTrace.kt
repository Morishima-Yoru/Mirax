package me.trinitrix.mirax.wfd.rtsp

import android.content.Context
import me.trinitrix.mirax.session.VideoMode
import me.trinitrix.mirax.wfd.PcmObserver
import java.net.DatagramPacket
import java.net.InetAddress

/** Negotiation observation is not available in release builds. */
@Suppress("UNUSED_PARAMETER")
internal fun openNegotiationTrace(context: Context?, sequence: Long): NegotiationTrace? = null

/** Inert type for the shared RTSP worker. */
@Suppress("UNUSED_PARAMETER")
internal class NegotiationTrace private constructor() {
    val streamEpoch: Int get() = 0

    fun observeState(state: String) = Unit

    fun beginExchange(request: String) = Unit

    fun packetEpoch(before: Int, peer: InetAddress?, packet: DatagramPacket): Int = 0

    fun avcObserver(isCurrent: () -> Boolean): MpegTsDepacketizer.AvcObserver? = null

    /** No PCM observer is installed for release playback. */
    fun pcmObserver(isCurrent: () -> Boolean): PcmObserver? = null

    fun record(request: String, replies: List<String>, acceptedMode: VideoMode?) = Unit

    fun discard() = Unit

    fun finish() = Unit
}
