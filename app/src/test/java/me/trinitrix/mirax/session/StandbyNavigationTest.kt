package me.trinitrix.mirax.session

import com.google.common.truth.Truth.assertThat
import me.trinitrix.mirax.session.StandbyDestination as Page
import org.junit.Test

/** User-visible page pairs and Back destinations on either side of the breakpoint. */
class StandbyNavigationTest {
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

    @Test
    fun restoringFormerScalePage_keepsThePicturePageAndHome_notASecondScreen() {
        val restored = StandbyNavigationState.restore("SCALE", "DASHBOARD")
        assertThat(restored.current).isEqualTo(Page.PICTURE)
        assertThat(restored.panes(600).end).isNull()
        assertThat(restored.stepUp()).isEqualTo(StandbyNavigationState().openHome(Page.DASHBOARD))
    }

    @Test
    fun wideSettingsAndHistory_reserveHalfBeforeOpeningDetails_notHomesOrAbout() {
        for (page in listOf(Page.PICTURE, Page.HISTORY, Page.GENERAL, Page.ADVANCED)) {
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
