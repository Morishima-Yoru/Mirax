package me.trinitrix.mirax.wfd.rtsp

import android.util.Log
import com.google.gson.Gson
import com.google.gson.JsonParser
import me.trinitrix.mirax.session.VideoMode

/**
 * One functional verdict for a real-host Tier 2 observation set.
 */
enum class Tier2Outcome {
    PASS,
    FAIL,
    UNKNOWN,
    WAIVED,
    NOT_RUN,
}

/**
 * Raw observations bound to one Tier 2 run, usable live and offline.
 *
 * @param m3Query parameter names the host asked for in M3, or null when
 * the M3 exchange was not captured.
 * @param offer modes the sink advertised for this connection.
 * @param m4Selection mode the host selected in M4, or null when absent.
 * @param streamMode actual stream mode observed at the sink, or null.
 * @param preferredMode requested standard mode for this run.
 * @param customRequested requested Microsoft custom mode, or null.
 * @param customOffered whether the host negotiation showed custom support,
 * or null when the custom evidence is missing.
 * @param markerAdvanced whether this run's advancing marker moved.
 * @param cornersIntact whether all four corner marks are complete and oriented.
 * @param windowsEnd observed Windows-initiated stop, or null when unrun.
 * @param panelEnd observed panel end-and-confirm, or null when unrun.
 * @param dropObserved whether the drop watch ran for this run.
 * @param unexpectedDrop whether the projection dropped before any end action.
 * @param probeSummary parsed `SUMMARY` line from the Windows pointer observer, or null.
 * @param nativeContacts native Windows contacts with type, or null when unobserved.
 * @param echoAdvanced whether a new input marker returned to the phone, or null.
 * @param touchStimulus the ADB stimulus sent at the phone, or null when none.
 * @param lpcmNegotiated whether this session negotiated LPCM audio.
 * @param audioSequence the sound/silence/sound verdict at the software
 * playback output, or null when unobserved.
 */
data class Tier2Run(
    val m3Query: Set<String>?,
    val offer: Set<VideoMode>,
    val m4Selection: VideoMode?,
    val streamMode: VideoMode?,
    val preferredMode: VideoMode,
    val customRequested: VideoMode? = null,
    val customOffered: Boolean? = null,
    val markerAdvanced: Boolean? = null,
    val cornersIntact: Boolean? = null,
    val windowsEnd: DisconnectPath? = null,
    val panelEnd: DisconnectPath? = null,
    val dropObserved: Boolean = false,
    val unexpectedDrop: Boolean = false,
    val probeSummary: ProbeSummary? = null,
    val nativeContacts: List<NativeContact>? = null,
    val echoAdvanced: Boolean? = null,
    val touchStimulus: TouchStimulus? = null,
    val lpcmNegotiated: Boolean = false,
    val audioSequence: Boolean? = null,
)

/**
 * One observed intentional disconnect path.
 *
 * @param projectionStopped whether projection stopped after the action.
 * @param inputStopped whether input stopped after the action.
 * @param sinkReady whether the sink can accept a new projection.
 */
data class DisconnectPath(
    val projectionStopped: Boolean?,
    val inputStopped: Boolean?,
    val sinkReady: Boolean?,
)

/**
 * One parsed `SUMMARY` line from `MultiTouchProbe.exe`.
 *
 * Legacy counts come first; the `confirmed` counters are the verified
 * evidence. Prefer the confirmed counters over the legacy ones.
 *
 * @param downs legacy touch DOWN count.
 * @param maxConcurrent legacy peak concurrent touches.
 * @param penDowns legacy pen DOWN count.
 * @param touchPenConcurrent legacy touch/pen overlap flag.
 * @param confirmedMaxConcurrent verified peak concurrent touches.
 * @param confirmedTouchPenConcurrent verified touch/pen overlap flag.
 */
data class ProbeSummary(
    val downs: Int,
    val maxConcurrent: Int,
    val penDowns: Int,
    val touchPenConcurrent: Boolean,
    val confirmedMaxConcurrent: Int,
    val confirmedTouchPenConcurrent: Boolean,
) {
    companion object {
        private val SUMMARY_PATTERN = Regex(
            """SUMMARY downs=(\d+) maxConcurrent=(\d+) distinctIds=\d+ penDowns=(\d+) """ +
                """penMaxConcurrent=\d+ penDistinctIds=\d+ touchPenConcurrent=(True|False) """ +
                """confirmedMaxConcurrent=(\d+) confirmedTouchPenConcurrent=(True|False)""",
        )

        /**
         * Parse one `SUMMARY` line.
         *
         * @param line raw observer line.
         * @return the summary, or null when the line is not a SUMMARY line
         * or a counter overflows an Int.
         */
        fun parse(line: String): ProbeSummary? {
            val match = SUMMARY_PATTERN.find(line) ?: return null
            val counters = listOf(1, 2, 3, 5).map { match.groupValues[it].toIntOrNull() ?: return null }
            return ProbeSummary(
                downs = counters[0],
                maxConcurrent = counters[1],
                penDowns = counters[2],
                touchPenConcurrent = match.groupValues[4] == "True",
                confirmedMaxConcurrent = counters[3],
                confirmedTouchPenConcurrent = match.groupValues[6] == "True",
            )
        }
    }
}

/** Native pointer type observed at the Windows host. */
enum class PointerKind {
    TOUCH,
    PEN,
}

/**
 * One native Windows contact attributed to this run.
 *
 * @param kind observed pointer type.
 * @param region relative target region on the pattern, e.g. `top-left`.
 * @param observedEpochMs host clock when the contact was observed.
 */
data class NativeContact(
    val kind: PointerKind,
    val region: String,
    val observedEpochMs: Long,
)

/**
 * One ADB-simulated stimulus sent at the phone.
 *
 * @param kind finger or stylus contact the test injected.
 * @param region relative target region on the pattern.
 * @param sentEpochMs phone clock when the stimulus was sent.
 * @param echoEpochMs phone clock when the echo marker was observed, or null.
 */
data class TouchStimulus(
    val kind: PointerKind,
    val region: String,
    val sentEpochMs: Long,
    val echoEpochMs: Long? = null,
)

/**
 * Shared Tier 2 verdict rules for one saved run record (#138).
 *
 * The live harness and the offline replay call the same functions over the
 * same record shape, so a disputed verdict is recomputed without another
 * connection. Missing evidence yields UNKNOWN, never a pass or a waiver.
 */
object Tier2Verdict {
    /**
     * Judge the standard preferred-mode negotiation.
     *
     * @param run bound observations for this run.
     * @return PASS when offer, M4 selection and stream all match the
     * preferred width, height and refresh rate; FAIL on any contradiction;
     * UNKNOWN when the selection or stream is missing.
     */
    fun negotiation(run: Tier2Run): Tier2Outcome {
        val selected = run.m4Selection ?: return Tier2Outcome.UNKNOWN
        val stream = run.streamMode ?: return Tier2Outcome.UNKNOWN
        if (run.preferredMode !in run.offer) return Tier2Outcome.FAIL
        if (selected != run.preferredMode) return Tier2Outcome.FAIL
        if (stream != selected) return Tier2Outcome.FAIL
        return Tier2Outcome.PASS
    }

    /**
     * Judge the requested Microsoft custom mode, if any.
     *
     * @param run bound observations for this run.
     * @return WAIVED only when a complete captured M3 shows no custom
     * support; FAIL when supported and correctly offered but not selected,
     * or when the stream contradicts the custom selection; UNKNOWN when
     * the custom evidence is missing. NOT_RUN when no custom mode was
     * requested for this run.
     */
    fun customMode(run: Tier2Run): Tier2Outcome {
        val requested = run.customRequested ?: return Tier2Outcome.NOT_RUN
        val query = run.m3Query ?: return Tier2Outcome.UNKNOWN
        val offered = run.customOffered ?: return Tier2Outcome.UNKNOWN
        if ("microsoft_custom_video_formats" !in query || !offered) {
            return Tier2Outcome.WAIVED
        }
        val selected = run.m4Selection ?: return Tier2Outcome.UNKNOWN
        val stream = run.streamMode ?: return Tier2Outcome.UNKNOWN
        if (selected != requested) return Tier2Outcome.FAIL
        if (stream != selected) return Tier2Outcome.FAIL
        return Tier2Outcome.PASS
    }

    /**
     * Judge this run's advancing picture marker.
     *
     * @param run bound observations for this run.
     * @return PASS when the marker moved; FAIL when it stayed stale;
     * UNKNOWN when the observation is missing.
     */
    fun pictureProgress(run: Tier2Run): Tier2Outcome = when (run.markerAdvanced) {
        true -> Tier2Outcome.PASS
        false -> Tier2Outcome.FAIL
        null -> Tier2Outcome.UNKNOWN
    }

    /**
     * Judge proportional-mode corner completeness and orientation.
     *
     * @param run bound observations for this run.
     * @return PASS when all four corner marks are intact and oriented;
     * FAIL on crop or misorientation; UNKNOWN when unobserved.
     */
    fun pictureGeometry(run: Tier2Run): Tier2Outcome = when (run.cornersIntact) {
        true -> Tier2Outcome.PASS
        false -> Tier2Outcome.FAIL
        null -> Tier2Outcome.UNKNOWN
    }

    /**
     * Judge the Windows-initiated stop path.
     *
     * @param run bound observations for this run.
     * @return PASS when the action stopped projection and input and the
     * sink is ready again; FAIL when anything kept running; UNKNOWN when
     * the stop state was not observed. NOT_RUN when this path did not run.
     */
    fun windowsEnd(run: Tier2Run): Tier2Outcome = disconnectPath(run.windowsEnd)

    /**
     * Judge the panel end-and-confirm path.
     *
     * @param run bound observations for this run.
     * @return PASS when the action stopped projection and input and the
     * sink is ready again; FAIL when anything kept running; UNKNOWN when
     * the stop state was not observed. NOT_RUN when this path did not run.
     */
    fun panelEnd(run: Tier2Run): Tier2Outcome = disconnectPath(run.panelEnd)

    private fun disconnectPath(path: DisconnectPath?): Tier2Outcome {
        if (path == null) return Tier2Outcome.NOT_RUN
        val stopped = path.projectionStopped ?: return Tier2Outcome.UNKNOWN
        val inputStopped = path.inputStopped ?: return Tier2Outcome.UNKNOWN
        val ready = path.sinkReady ?: return Tier2Outcome.UNKNOWN
        if (!stopped || !inputStopped || !ready) return Tier2Outcome.FAIL
        return Tier2Outcome.PASS
    }

    /**
     * Judge whether the run ended in an unexpected drop.
     *
     * @param run bound observations for this run.
     * @return FAIL when the projection dropped before any end action; PASS
     * when the watch ran clean; UNKNOWN when the watch did not run. A FAIL
     * here is GLOBAL FAIL for the entire run.
     */
    fun dropWatch(run: Tier2Run): Tier2Outcome {
        if (!run.dropObserved) return Tier2Outcome.UNKNOWN
        return if (run.unexpectedDrop) Tier2Outcome.FAIL else Tier2Outcome.PASS
    }

    /**
     * Judge native event delivery for one ADB stimulus.
     *
     * @param run bound observations for this run.
     * @return PASS when a native contact matches the stimulus type and
     * region; FAIL when contacts exist but none match; UNKNOWN when the
     * stimulus or the contact list is missing. NOT_RUN when no stimulus
     * was sent.
     */
    fun inputDelivery(run: Tier2Run): Tier2Outcome {
        val stimulus = run.touchStimulus ?: return Tier2Outcome.NOT_RUN
        val contacts = run.nativeContacts ?: return Tier2Outcome.UNKNOWN
        if (contacts.any { it.kind == stimulus.kind && it.region == stimulus.region }) {
            return Tier2Outcome.PASS
        }
        return Tier2Outcome.FAIL
    }

    /**
     * Judge the returning input marker on the phone.
     *
     * @param run bound observations for this run.
     * @return PASS when a new marker followed delivery; FAIL when delivery
     * passed but no marker returned; UNKNOWN when the echo was unobserved.
     * NOT_RUN when no stimulus was sent.
     */
    fun inputEcho(run: Tier2Run): Tier2Outcome {
        if (run.touchStimulus == null) return Tier2Outcome.NOT_RUN
        if (inputDelivery(run) != Tier2Outcome.PASS) return Tier2Outcome.NOT_RUN
        return when (run.echoAdvanced) {
            true -> Tier2Outcome.PASS
            false -> Tier2Outcome.FAIL
            null -> Tier2Outcome.UNKNOWN
        }
    }

    /**
     * Judge the known sound/silence/sound sequence at the software output.
     *
     * @param run bound observations for this run.
     * @return PASS when the PCM accepted by `AudioTrack` matches the
     * sequence; FAIL on mismatch; UNKNOWN when unobserved. NOT_RUN when
     * this session did not negotiate LPCM.
     */
    fun audioSequence(run: Tier2Run): Tier2Outcome {
        if (!run.lpcmNegotiated) return Tier2Outcome.NOT_RUN
        return when (run.audioSequence) {
            true -> Tier2Outcome.PASS
            false -> Tier2Outcome.FAIL
            null -> Tier2Outcome.UNKNOWN
        }
    }

    /** Rule set version bound to every verdict record. */
    const val RULE_VERSION = 1

    /**
     * Serialize one run record for the evidence directory.
     *
     * @param run bound observations for this run.
     * @return stable JSON carrying the record plus [RULE_VERSION].
     */
    fun encodeRun(run: Tier2Run): String = Gson().toJson(
        mapOf("ruleVersion" to RULE_VERSION, "run" to run),
    )

    /**
     * Decode one run record written by [encodeRun].
     *
     * @param json record text from the evidence directory.
     * @return success with the run, or failure preserving the cause. A
     * version mismatch or malformed text never reuses old verdicts.
     */
    fun decodeRun(json: String): Result<Tier2Run> = runCatching {
        val root = JsonParser.parseString(json).asJsonObject
        if (!root.has("ruleVersion") || root.get("ruleVersion").asInt != RULE_VERSION) {
            throw IllegalArgumentException("Unsupported Tier2 rule version")
        }
        Gson().fromJson(root.getAsJsonObject("run"), Tier2Run::class.java)
    }.onFailure { err ->
        Log.w(TAG, "Tier2 run record rejected", err)
    }

    /**
     * Recompute every verdict for one saved record.
     *
     * @param run bound observations for this run.
     * @return verdicts in a stable case order.
     */
    fun all(run: Tier2Run): Map<String, Tier2Outcome> = linkedMapOf(
        "negotiation" to negotiation(run),
        "customMode" to customMode(run),
        "pictureProgress" to pictureProgress(run),
        "pictureGeometry" to pictureGeometry(run),
        "inputDelivery" to inputDelivery(run),
        "inputEcho" to inputEcho(run),
        "audioSequence" to audioSequence(run),
        "windowsEnd" to windowsEnd(run),
        "panelEnd" to panelEnd(run),
        "dropWatch" to dropWatch(run),
    )

    private const val TAG = "Tier2Verdict"
}
