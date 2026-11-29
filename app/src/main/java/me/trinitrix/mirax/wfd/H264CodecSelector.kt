package me.trinitrix.mirax.wfd

import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaFormat
import android.util.Log

/**
 * Creation-time AVC decoder choice from OS-reported component capabilities.
 *
 * Only components whose OS hardware flag is true and which report support for
 * the negotiated size/rate are eligible. Missing performance points stay
 * unknown and never reject a component.
 */
object H264CodecSelector {
    private const val TAG = "MiraxH264"
    private const val SUMMARY_LIMIT = 8

    /**
     * OS-reported facts for one AVC decoder component.
     *
     * @param name Component name.
     * @param hardware OS hardware-accelerated flag, or null when unknown.
     * @param modeSupported Size/rate support for the negotiated mode, or null when unknown.
     * @param performancePointCovered Performance point coverage, or null when absent.
     */
    data class Candidate(
        val name: String,
        val hardware: Boolean?,
        val modeSupported: Boolean?,
        val performancePointCovered: Boolean? = null,
    )

    /**
     * Created handle plus the capability name that produced it.
     *
     * @param value Created codec or equivalent handle.
     * @param componentName Component name, or null when the MIME fallback produced it.
     */
    data class Created<T>(val value: T, val componentName: String?)

    /**
     * Every viable hardware component, preserving platform enumeration order.
     *
     * Software, unknown-hardware and unsupported-mode candidates are excluded;
     * a missing performance point is not a rejection.
     *
     * @param candidates Decoder components to consider.
     * @return Viable components in creation order; empty keeps the MIME fallback.
     */
    fun ranked(candidates: List<Candidate>): List<Candidate> =
        candidates
            .filter { it.hardware == true && it.modeSupported == true }

    /**
     * Picks the first [ranked] candidate.
     *
     * @param candidates Decoder components to consider.
     * @return Chosen hardware candidate, or null to keep the MIME fallback.
     */
    fun select(candidates: List<Candidate>): Candidate? = ranked(candidates).firstOrNull()

    /**
     * Names to create in order, ending with null for the existing MIME fallback.
     *
     * @param candidates Decoder components to consider.
     * @return Attempt list; the fallback is always last.
     */
    fun attemptOrder(candidates: List<Candidate>): List<String?> =
        ranked(candidates).map { it.name } + listOf(null)

    /**
     * Creates the first component that works, falling back to MIME only after all.
     *
     * A create failure is reported with its name and skipped; it never ends the
     * stream, and the fallback is never labelled as a capability match.
     *
     * @param order Names in attempt order; null means the MIME fallback.
     * @param create Instantiates one component; may throw.
     * @param onFail Receives each skipped name and the failure.
     * @return First created handle with its component name, or null when nothing could be created.
     */
    fun <T> firstCreated(
        order: List<String?>,
        create: (String?) -> T,
        onFail: (String?, Exception) -> Unit,
    ): Created<T>? {
        for (name in order) {
            try {
                return Created(create(name), name)
            } catch (err: Exception) {
                onFail(name, err)
            }
        }
        return null
    }

    /**
     * Formats a tri-state fact for logs.
     *
     * @param value Known value or null.
     * @return "true", "false" or "unknown".
     */
    fun label(value: Boolean?): String = value?.toString() ?: "unknown"

    /**
     * One bounded line describing why candidates were skipped.
     *
     * @param candidates OS-reported AVC decoder facts for the negotiated mode.
     * @return "name:hw=/mode=/perf=" list capped at [SUMMARY_LIMIT] entries.
     */
    fun summarize(candidates: List<Candidate>): String {
        val shown = candidates.take(SUMMARY_LIMIT).joinToString(",") {
            "${it.name}:hw=${label(it.hardware)}/mode=${label(it.modeSupported)}" +
                "/perf=${label(it.performancePointCovered)}"
        }
        val rest = candidates.size - SUMMARY_LIMIT
        return if (rest > 0) "$shown,+${rest}more" else shown
    }

    /**
     * Per-decoder cache of one mode's candidates.
     *
     * Full codec enumeration parses every capability, so a failed configure
     * retrying every 2ms must not repeat it. Keyed by mode; [invalidate] drops it.
     *
     * @param onQueried Receives the fresh list only when a real query happened.
     * @param query Enumeration used on a cache miss.
     */
    class ModeCandidates(
        private val onQueried: (List<Candidate>) -> Unit,
        private val query: (width: Int, height: Int, fps: Int) -> List<Candidate>,
    ) {
        private var key: Triple<Int, Int, Int>? = null
        private var value: List<Candidate> = emptyList()

        /**
         * Returns the candidates for one mode, enumerating only on a miss.
         *
         * @param width Negotiated width.
         * @param height Negotiated height.
         * @param fps Negotiated frame rate.
         * @return Cached candidates for that mode.
         */
        fun forMode(width: Int, height: Int, fps: Int): List<Candidate> {
            val wanted = Triple(width, height, fps)
            if (wanted == key) {
                return value
            }
            val fresh = query(width, height, fps)
            key = wanted
            value = fresh
            onQueried(fresh)
            return fresh
        }

        /** Drops the cached mode after a mode or session change. */
        fun invalidate() {
            key = null
            value = emptyList()
        }
    }

    /**
     * Lists AVC decoders with their capabilities for one mode.
     *
     * Diagnostic failure degrades to an empty list (unknown), never to a
     * broken playback session.
     *
     * @param width Negotiated width.
     * @param height Negotiated height.
     * @param fps Negotiated frame rate.
     * @return Candidates; empty when the platform list is unavailable.
     */
    fun query(width: Int, height: Int, fps: Int): List<Candidate> =
        try {
            MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos
                .filter { info ->
                    !info.isEncoder &&
                        info.supportedTypes.any {
                            it.equals(MediaFormat.MIMETYPE_VIDEO_AVC, ignoreCase = true)
                        }
                }
                .map { describe(it, width, height, fps) }
        } catch (err: Exception) {
            Log.w(TAG, "codec capability query failed; treating as unknown", err)
            emptyList()
        }

    /**
     * Reads OS facts for one component, mapping query failures to unknown.
     *
     * @param info Component info.
     * @param width Negotiated width.
     * @param height Negotiated height.
     * @param fps Negotiated frame rate.
     * @return Candidate facts.
     */
    fun describe(info: MediaCodecInfo, width: Int, height: Int, fps: Int): Candidate {
        val video = try {
            info.getCapabilitiesForType(MediaFormat.MIMETYPE_VIDEO_AVC).videoCapabilities
        } catch (err: Exception) {
            Log.w(TAG, "capabilities unavailable for ${info.name}", err)
            null
        }
        val points = video?.supportedPerformancePoints?.takeIf { it.isNotEmpty() }
        return Candidate(
            name = info.name,
            hardware = info.isHardwareAccelerated,
            modeSupported = video?.areSizeAndRateSupported(width, height, fps.toDouble()),
            performancePointCovered = points?.let { list ->
                val wanted = MediaCodecInfo.VideoCapabilities.PerformancePoint(width, height, fps)
                list.any { it.covers(wanted) }
            },
        )
    }
}
