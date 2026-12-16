package me.trinitrix.mirax.ui.home

import me.trinitrix.mirax.session.ConnectionRun

/**
 * Transient detail selection, independent of the pane and the list order.
 * @property key Identity of the selected attempt, without the log or configuration.
 * @property expanded Whether to show all standard modes for this attempt.
 */
internal data class HistorySelection(val key: String, val expanded: Boolean = false) {
    /** @return The same attempt in [runs], or null if lost or ambiguous. */
    fun resolve(runs: List<ConnectionRun>): ConnectionRun? = runs.singleOrNull { key(it) == key }

    /** The first three entries stay above the toggle in either layout. */
    data class Modes(val preview: String, val moreCount: Int, val extra: String)

    /** @return The visible text and toggle count for a newline-separated [formatted] mode list. */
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
        /** @return Stable identity of the displayed [run], including its end time. */
        fun key(run: ConnectionRun): String =
            "${run.startedAtEpochMs}:${run.endedAtEpochMs}:${run.succeeded}:${run.remoteHost}"
    }
}
