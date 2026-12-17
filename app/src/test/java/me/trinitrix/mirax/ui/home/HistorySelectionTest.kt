package me.trinitrix.mirax.ui.home

import com.google.common.truth.Truth.assertThat
import me.trinitrix.mirax.session.ConnectionRun
import org.junit.Test

/** Selection follows the displayed attempt, never the current row index. */
class HistorySelectionTest {
    private val run = ConnectionRun(true, 100, 150, "", emptyList(), emptyList(), "original")

    /** An old single-record anchor must not choose a replacement after a collision. */
    @Test
    fun changedList_resolvesOnlyTheSameUnambiguousAttempt() {
        val other = run.copy(endedAtEpochMs = 151, log = "another attempt")
        val selection = HistorySelection(HistorySelection.key(run))
        assertThat(selection.resolve(listOf(other, run))).isEqualTo(run)
        assertThat(selection.resolve(listOf(other))).isNull()
        val sameTime = run.copy(log = "different attempt")
        assertThat(selection.resolve(listOf(sameTime, run))).isSameInstanceAs(run)
        assertThat(selection.resolve(listOf(sameTime))).isNull()
        assertThat(selection.resolve(listOf(run, run.copy()))).isNull()
        assertThat(selection.resolve(emptyList())).isNull()
    }

    /** Storage preserves exact duplicates, including in a reordered history. */
    @Test
    fun duplicateRows_canOpenIndividually_withoutReusingAnOldSelectionAfterRemoval() {
        val duplicate = run.copy()
        val differentLog = run.copy(log = "different attempt")
        val rows = listOf(run, differentLog, duplicate)
        val keys = HistorySelection.keys(rows)
        assertThat(keys).containsNoDuplicates()
        val first = HistorySelection(keys.first())
        val last = HistorySelection(keys.last(), expanded = true)
        assertThat(first.resolve(rows)).isSameInstanceAs(run)
        assertThat(last.resolve(rows)).isSameInstanceAs(duplicate)
        assertThat(last.resolve(listOf(run.copy(endedAtEpochMs = 200)) + rows)).isSameInstanceAs(duplicate)
        assertThat(last.resolve(listOf(run, differentLog))).isNull()
        assertThat(HistorySelection(keys[1]).resolve(rows)).isSameInstanceAs(differentLog)
    }

    /** Two distinct log entries can have the same JVM hash and identical timestamps. */
    @Test
    fun reorderedRows_keepTheSelectedLogWhenTimestampsAndSourceMatch() {
        val first = run.copy(log = "Aa")
        val second = run.copy(log = "BB")
        val selected = HistorySelection(HistorySelection.keys(listOf(first, second)).first())
        assertThat(selected.resolve(listOf(second, first))?.log).isEqualTo("Aa")
    }

    /** Trimming an older entry must not close a surviving detail from the same timestamp. */
    @Test
    fun trimmingSameTimePeer_preservesOnlyTheSurvivingAttempt() {
        val expired = run.copy(log = "oldest")
        val keys = HistorySelection.keys(listOf(run, expired))
        val selected = HistorySelection(keys.first(), expanded = true)
        val updated = listOf(run.copy(startedAtEpochMs = 200, endedAtEpochMs = 250), run)
        assertThat(selected.resolve(updated)).isEqualTo(run)
        assertThat(HistorySelection(keys.last()).resolve(updated)).isNull()
    }

    /** The additional modes are local to the selected attempt. */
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
