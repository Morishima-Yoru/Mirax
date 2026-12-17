package me.trinitrix.mirax.wfd.rtsp

import android.os.SystemClock
import com.google.gson.Gson
import com.google.gson.JsonObject
import me.trinitrix.mirax.wfd.PcmObserver
import java.net.DatagramPacket
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sqrt

/** Reduces accepted stereo PCM16 to runs of 20 ms windows on the single playback worker. */
internal class PcmEvidence private constructor(private val port: Int, private val ssrc: ByteArray) {
    @Volatile private var sourceSeen = false
    private val runs = mutableListOf<Run>()
    private val left = ChannelPower()
    private val right = ChannelPower()
    private var partial = 0
    private var shift = 0
    private var frames = 0
    private var attached = false
    private var valid = true
    private var truncated = false
    @Volatile private var sealed = false

    /** @return A synchronous observer for a single playback, or null if ownership is ambiguous. */
    fun observer(isCurrent: () -> Boolean): PcmObserver? {
        synchronized(runs) {
            if (sealed) return null
            if (attached) {
                invalidate()
                return null
            }
            attached = true
        }
        return { pcm, offset, length ->
            if (!sealed) {
                try {
                    accept(pcm, offset, length, isCurrent)
                } catch (error: Exception) {
                    invalidate()
                    throw error
                }
            }
        }
    }

    /** Only the SETUP sender may feed the observed demux, even when a local port is reused. */
    fun observeSource(packet: DatagramPacket) {
        if (sealed) return
        if (packet.port != port || packet.length < 12 || ssrc.indices.any { packet.data[packet.offset + 8 + it] != ssrc[it] }) {
            invalidate()
        } else if (!sourceSeen) {
            sourceSeen = true
        }
    }

    /** A second sender could have contributed to a partial PES; do not credit this recording. */
    fun invalidate() = synchronized(runs) {
        if (!sealed) {
            valid = false
            sealed = true
        }
    }

    /** Consume exactly the accepted range, carrying at most one incomplete stereo frame across writes. */
    private fun accept(pcm: ByteArray, offset: Int, length: Int, isCurrent: () -> Boolean) {
        val now = SystemClock.elapsedRealtimeNanos()
        if (!sourceSeen || !isCurrent()) return invalidate()
        for (i in offset until offset + length) {
            partial = partial or ((pcm[i].toInt() and 255) shl shift)
            shift += 8
            if (shift < 32) continue
            left.add(partial.toShort().toDouble())
            right.add((partial shr 16).toDouble())
            partial = 0
            shift = 0
            if (++frames == WINDOW) {
                if (!isCurrent()) return invalidate()
                publish(now)
                frames = 0
                left.clear()
                right.clear()
            }
        }
    }

    /** Classify outside the lock; a terminal racing the reduction always closes publication. */
    private fun publish(now: Long) {
        val low = minOf(left.rms(), right.rms())
        val high = maxOf(left.rms(), right.rms())
        val a = minOf(left.a.power(left.energy), right.a.power(right.energy))
        val b = minOf(left.b.power(left.energy), right.b.power(right.energy))
        val kind = when {
            high <= 4 -> "QUIET"
            low < 32 -> "OTHER"
            a >= 800 -> "A"
            b >= 800 -> "B"
            else -> "OTHER"
        }
        val power = maxOf(a, b)
        synchronized(runs) {
            if (sealed) return
            val last = runs.lastOrNull()
            if (last != null && last.kind == kind) {
                last.windows++
                last.maxGapNs = maxOf(last.maxGapNs, now - last.lastBootNs)
                last.lastBootNs = now
                last.minRms = minOf(last.minRms, low)
                last.maxRms = maxOf(last.maxRms, high)
                last.minPowerPermille = minOf(last.minPowerPermille, power)
            } else if (runs.size == MAX_RUNS) {
                truncated = true
                sealed = true
            } else {
                runs.add(Run(kind, now, now, 1, low, high, power))
            }
        }
    }

    /** Discard the partial window without waiting for the audio output. */
    fun seal() = synchronized(runs) { sealed = true }

    /** @return Only the sealed scalar observations. */
    fun toJson() = JsonObject().apply {
        check(sealed)
        addProperty("valid", attached && sourceSeen && valid)
        addProperty("truncated", truncated)
        add("runs", Gson().toJsonTree(runs))
    }

    /** Extrema over consecutive windows of the same kind, not stored audio. */
    private class Run(
        val kind: String,
        val firstBootNs: Long,
        var lastBootNs: Long,
        var windows: Int,
        var minRms: Int,
        var maxRms: Int,
        var minPowerPermille: Int,
        var maxGapNs: Long = 0,
    )

    /** Analyze the two channels independently so one silent side cannot pass. */
    private class ChannelPower {
        val a = Bin(750)
        val b = Bin(1250)
        var energy = 0.0

        fun add(value: Double) {
            energy += value * value
            a.add(value)
            b.add(value)
        }

        fun rms(): Int = sqrt(energy / WINDOW).roundToInt()

        fun clear() {
            energy = 0.0
            a.clear()
            b.clear()
        }
    }

    /** Goertzel bin at an integral number of cycles per window. */
    private class Bin(hz: Int) {
        private val coefficient = 2 * cos(2 * Math.PI * hz / 48_000)
        private var x = 0.0
        private var y = 0.0

        fun add(value: Double) {
            val next = value + coefficient * x - y
            y = x
            x = next
        }

        /** @return Fraction of the channel energy at this frequency in thousandths. */
        fun power(energy: Double): Int = if (energy == 0.0) 0 else
            (2000 * (x * x + y * y - coefficient * x * y) / (WINDOW * energy)).roundToInt().coerceIn(0, 1000)

        fun clear() {
            x = 0.0
            y = 0.0
        }
    }

    companion object {
        private const val WINDOW = 960
        private const val MAX_RUNS = 96
        private val TRANSPORT = Regex(
            "RTP/AVP/UDP;unicast;client_port=[0-9]{1,5}-[0-9]{1,5};server_port=([0-9]{1,5})-[0-9]{1,5};" +
                "ssrc=([0-9a-f]{8})(?:;rtcp-fb-ssrc=[0-9a-f]{8})?",
            RegexOption.IGNORE_CASE,
        )

        /** @return An in-memory binding only for an unambiguous Windows SETUP transport. */
        fun fromTransport(transport: String?): PcmEvidence? {
            val match = TRANSPORT.matchEntire(transport ?: return null) ?: return null
            val port = match.groupValues[1].toInt().takeIf { it in 1..65535 } ?: return null
            return PcmEvidence(port, match.groupValues[2].hexToByteArray())
        }
    }
}
