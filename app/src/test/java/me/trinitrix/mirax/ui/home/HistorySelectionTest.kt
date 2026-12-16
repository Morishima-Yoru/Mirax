package me.trinitrix.mirax.ui.home

import com.google.common.truth.Truth.assertThat
import me.trinitrix.mirax.session.ConnectionRun
import org.junit.Test

/** Selection follows the displayed attempt, never the current row index. */
class HistorySelectionTest {
    private val run = ConnectionRun(true, 100, 150, "", emptyList(), emptyList(), "original")

    @Test
    fun changedList_resolvesOnlyTheSameUnambiguousAttempt() {
        val other = run.copy(endedAtEpochMs = 151, log = "another attempt")
        val selection = HistorySelection(HistorySelection.key(run))
        assertThat(selection.resolve(listOf(other, run))).isEqualTo(run)
        assertThat(selection.resolve(listOf(other))).isNull()
        assertThat(selection.resolve(listOf(run, run.copy(log = "ambiguous")))).isNull()
        assertThat(selection.resolve(emptyList())).isNull()
    }

    @Test
    fun standardModes_showThreeThenTheRemainingEntriesOnlyForTheExpandedRun() {
        val modes = "A\nB\nC\nD\nE"
        val selected = HistorySelection(HistorySelection.key(run))
        val collapsed = selected.modes(modes)
        assertThat(collapsed.preview).isEqualTo("A\nB\nC")
        assertThat(collapsed.moreCount).isEqualTo(2)
        assertThat(collapsed.extra).isEmpty()

        val restored = HistorySelection(selected.key, expanded = true)
        assertThat(restored.modes(modes).extra).isEqualTo("D\nE")
        assertThat(restored.modes("A\nB\nC").moreCount).isEqualTo(0)
        assertThat(HistorySelection(HistorySelection.key(run.copy(endedAtEpochMs = 151))).modes(modes).extra).isEmpty()
    }
}
