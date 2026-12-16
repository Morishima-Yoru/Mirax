package me.trinitrix.mirax.session

import com.google.common.truth.Truth.assertThat
import me.trinitrix.mirax.session.StandbyDestination as Page
import org.junit.Test

/** User-visible page pairs and Back destinations on either side of the breakpoint. */
class StandbyNavigationTest {
    /** A third navigation level moves Modes into the start pane, not beside Picture. */
    @Test
    fun rates_showOnlyTheirImmediateParent_andReturnToTheModeList() {
        val picture = StandbyNavigationState().navigateTo(Page.PICTURE)
        val modes = picture.navigateTo(Page.MODES)
        val rates = modes.navigateTo(Page.RATES)

        assertThat(rates.panes(599)).isEqualTo(StandbyPanes(Page.RATES))
        assertThat(rates.panes(600)).isEqualTo(StandbyPanes(Page.MODES, Page.RATES, true))
        assertThat(rates.stepUp()).isEqualTo(modes)
        assertThat(modes.panes(960)).isEqualTo(StandbyPanes(Page.PICTURE, Page.MODES, true))
        assertThat(modes.stepUp()).isEqualTo(picture)
    }

    /** Restoring an obsolete route must not reopen the transient scale dialog. */
    @Test
    fun restoringFormerScalePage_keepsThePicturePageAndHome_notASecondScreen() {
        val restored = StandbyNavigationState.restore("SCALE", "DASHBOARD")
        assertThat(restored.current).isEqualTo(Page.PICTURE)
        assertThat(restored.panes(600).end).isNull()
        assertThat(restored.stepUp()).isEqualTo(StandbyNavigationState().openHome(Page.DASHBOARD))
    }

    /** Only settings return to their origin; standalone pages return to Standby. */
    @Test
    fun appChildren_returnToTheSectionMenu_whileAboutAndHistoryLeaveToStandby() {
        val dashboard = StandbyNavigationState().openHome(Page.DASHBOARD)
        val app = dashboard.navigateTo(Page.APP)
        for (child in listOf(Page.LANGUAGE, Page.APPEARANCE)) {
            val selected = app.navigateTo(child)
            assertThat(selected.panes(600)).isEqualTo(StandbyPanes(Page.APP, child))
            assertThat(selected.stepUp()).isEqualTo(app)
            assertThat(selected.showsMenu()).isFalse()
        }
        for (section in listOf(Page.APP, Page.BROADCAST, Page.CONTROL, Page.PICTURE)) {
            val selected = dashboard.navigateTo(section)
            assertThat(selected.showsMenu()).isTrue()
            assertThat(selected.stepUp()).isEqualTo(dashboard)
        }
        for (standalone in listOf(Page.HISTORY, Page.ABOUT)) {
            assertThat(dashboard.navigateTo(standalone).stepUp()).isEqualTo(StandbyNavigationState())
        }
    }

    /** The log is a child of History, like Rates is a child of Modes. */
    @Test
    fun historyLog_pairsWithHistory_andReturnsToTheList() {
        val history = StandbyNavigationState().navigateTo(Page.HISTORY)
        val log = history.navigateTo(Page.HISTORY_LOG)

        assertThat(log.panes(599)).isEqualTo(StandbyPanes(Page.HISTORY_LOG))
        assertThat(log.panes(600)).isEqualTo(StandbyPanes(Page.HISTORY, Page.HISTORY_LOG, true))
        assertThat(log.stepUp()).isEqualTo(history)
        assertThat(log.showsMenu()).isFalse()
    }

    /** Opening a child must not resize the start pane at the breakpoint. */
    @Test
    fun wideSettingsAndHistory_reserveHalfBeforeOpeningDetails_notHomesOrAbout() {
        for (page in listOf(Page.PICTURE, Page.HISTORY, Page.BROADCAST, Page.CONTROL, Page.APP)) {
            val state = StandbyNavigationState(page)
            assertThat(state.panes(599)).isEqualTo(StandbyPanes(page))
            assertThat(state.panes(600)).isEqualTo(StandbyPanes(page, reserveEnd = true))
            assertThat(state.panes(960)).isEqualTo(state.panes(600))
        }
        for (page in listOf(Page.STANDBY, Page.DASHBOARD, Page.ABOUT)) {
            assertThat(StandbyNavigationState(page).panes(960)).isEqualTo(StandbyPanes(page))
        }
    }
}
