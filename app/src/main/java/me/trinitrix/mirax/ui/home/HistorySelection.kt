package me.trinitrix.mirax.ui.home

import com.google.gson.Gson
import java.util.UUID
import me.trinitrix.mirax.session.ConnectionRun

/**
 * Transient detail selection, independent of the pane and the list order.
 * @property key Identity of the selected attempt, without the log or configuration.
 * @property expanded Whether to show all standard modes for this attempt.
 */
internal data class HistorySelection(val key: String, val expanded: Boolean = false) {
    /**
     * @param runs Current attempts, not necessarily in their original order.
     * @return The selected occurrence or null if its identity is no longer valid.
     */
    fun resolve(runs: List<ConnectionRun>): ConnectionRun? = runs.getOrNull(keys(runs).indexOf(key))

    /**
     * @property preview First three entries, above the toggle in either layout.
     * @property moreCount Number of entries beyond the preview.
     * @property extra Remaining text while expanded, empty otherwise.
     */
    data class Modes(val preview: String, val moreCount: Int, val extra: String)

    /**
     * @param formatted Newline-separated standard modes.
     * @return Visible text and the number of entries controlled by the toggle.
     */
    fun modes(formatted: String): Modes {
        val rows = formatted.lines().filter { it.isNotBlank() }
        val preview = rows.take(3)
        return Modes(
            preview.joinToString("\n"),
            rows.size - preview.size,
            if (expanded) rows.drop(preview.size).joinToString("\n") else "",
        )
    }

    companion object {
        /**
         * @param runs Displayed attempts, newest first. Storage retains even exact duplicates.
         * @return One anchor per occurrence. A changed collision count invalidates old anchors.
         */
        fun keys(runs: List<ConnectionRun>): List<String> {
            val ids = runs.map(::key)
            val counts = ids.groupingBy { it }.eachCount()
            if (counts.size == ids.size) return ids
            val gson = Gson()
            val occurrences = mutableMapOf<String, Int>()
            return ids.mapIndexed { index, id ->
                val count = counts.getValue(id)
                if (count == 1) return@mapIndexed id
                // Fingerprint only collisions; never save the actual log or settings in an anchor.
                val contentId = UUID.nameUUIDFromBytes(gson.toJson(runs[index]).toByteArray())
                val group = "duplicate:$count:$contentId"
                val occurrence = occurrences.getOrDefault(group, 0) + 1
                occurrences[group] = occurrence
                "$occurrence:$group"
            }
        }

        /**
         * @param run Finished attempt.
         * @return Base identity before disambiguating repeated records.
         */
        fun key(run: ConnectionRun): String =
            "${run.startedAtEpochMs}:${run.endedAtEpochMs}:${run.succeeded}:${run.remoteHost}"
    }
}
