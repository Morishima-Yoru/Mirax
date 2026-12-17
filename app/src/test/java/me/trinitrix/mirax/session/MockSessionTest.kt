package me.trinitrix.mirax.session

import com.google.common.truth.Truth.assertThat
import me.trinitrix.mirax.data.history.TestConnectionHistory
import org.junit.Before
import org.junit.Test

/**
 * Behaviour tests for generic connection presentation and its exit path (issue #137).
 *
 * Seam under test: [MiraxSession.presentConnection]. Assert that a named or
 * unknown source with a requested mode reaches the connected picture through
 * the generic negotiation path, that invalid evidence is refused, and that
 * the exit path returns to idle without mutating user settings. Admission
 * refusal and UI presentation are covered at their own debug and device
 * seams, not here.
 */
class MockSessionTest {
    @Before
    fun resetProcessShizukuFlag() {
        MiraxSession.shizukuAskedThisProcess = false
    }

    private fun freshSession(): MiraxSession = MiraxSession(SessionSettings(), TestConnectionHistory())

    @Test
    fun presentConnection_accepts_namedSource_and_requestedMode() {
        val session = freshSession()
        session.report(PrivilegeReport())
        check(session.snapshot().phase == ScreenPhase.FROZEN) { "Fixture must be idle" }

        val presented = session.presentConnection(
            offeredModes = setOf(VideoMode(1920, 1080, 60)),
            selectedMode = VideoMode(1920, 1080, 60),
            sourceName = "Staging Source",
        )

        assertThat(presented).isTrue()
        val snapshot = session.snapshot()
        assertThat(snapshot.phase).isEqualTo(ScreenPhase.CONNECTED)
        assertThat(snapshot.showPicture).isTrue()
        assertThat(snapshot.selectedMode).isEqualTo(VideoMode(1920, 1080, 60))
        assertThat(snapshot.sourceDeviceName).isEqualTo("Staging Source")
        assertThat(snapshot.handleResolutionText).isEqualTo("1920×1080")
        assertThat(snapshot.handleRefreshRateHz).isEqualTo(60)
    }

    @Test
    fun presentConnection_accepts_unknownSource() {
        val session = freshSession()
        session.report(PrivilegeReport())

        val presented = session.presentConnection(
            offeredModes = setOf(VideoMode(1280, 720, 30)),
            selectedMode = VideoMode(1280, 720, 30),
            sourceName = null,
        )

        assertThat(presented).isTrue()
        val snapshot = session.snapshot()
        assertThat(snapshot.phase).isEqualTo(ScreenPhase.CONNECTED)
        assertThat(snapshot.showPicture).isTrue()
        assertThat(snapshot.selectedMode).isEqualTo(VideoMode(1280, 720, 30))
        assertThat(snapshot.sourceDeviceName).isNull()
    }

    @Test
    fun presentConnection_rejects_modeOutsideOffer() {
        val session = freshSession()
        session.report(PrivilegeReport())

        val presented = session.presentConnection(
            offeredModes = setOf(VideoMode(1920, 1080, 60)),
            selectedMode = VideoMode(1280, 720, 30),
            sourceName = "Staging Source",
        )

        assertThat(presented).isFalse()
        val snapshot = session.snapshot()
        assertThat(snapshot.phase).isEqualTo(ScreenPhase.FROZEN)
        assertThat(snapshot.showPicture).isFalse()
        assertThat(snapshot.selectedMode).isNull()
        assertThat(snapshot.sourceDeviceName).isNull()
    }

    @Test
    fun presentedExit_returnsToIdle_withoutChangingSettings() {
        val session = MiraxSession(
            SessionSettings(touchEnabled = false, pictureScale = PictureScale.CENTER_CROP),
            TestConnectionHistory(),
        )
        session.report(PrivilegeReport())
        val before = session.exportSettings()
        check(
            session.presentConnection(
                offeredModes = setOf(VideoMode(1280, 720, 30)),
                selectedMode = VideoMode(1280, 720, 30),
                sourceName = "Staging Source",
            ),
        ) { "Fixture must be projecting" }

        session.handle(SessionAction.ConnectionEnded)

        val idle = session.snapshot()
        assertThat(idle.phase).isEqualTo(ScreenPhase.FROZEN)
        assertThat(idle.showPicture).isFalse()
        assertThat(idle.selectedMode).isNull()
        assertThat(idle.sourceDeviceName).isNull()
        assertThat(session.exportSettings()).isEqualTo(before)

        check(
            session.presentConnection(
                offeredModes = setOf(VideoMode(1920, 1080, 60)),
                selectedMode = VideoMode(1920, 1080, 60),
                sourceName = null,
            ),
        ) { "Fixture must replay from the same start" }
        val replayed = session.snapshot()
        assertThat(replayed.phase).isEqualTo(ScreenPhase.CONNECTED)
        assertThat(replayed.selectedMode).isEqualTo(VideoMode(1920, 1080, 60))
        assertThat(replayed.sourceDeviceName).isNull()
        assertThat(replayed.controlPanelExpanded).isFalse()
        assertThat(session.exportSettings()).isEqualTo(before)
    }
}
