package me.trinitrix.mirax.wfd.rtsp

import com.google.common.truth.Truth.assertThat
import me.trinitrix.mirax.session.VideoMode
import org.junit.Test

/**
 * Verdict rules for one real-host Windows E2E run, shared live and offline (#138).
 *
 * Seam under test: [WindowsE2eVerdict] over a saved run record. Each case pins one
 * rule from the E2E guide (negotiation, picture, disconnect, independence)
 * against a hand-built observation set. No host, device or connection here.
 */
class WindowsE2eVerdictTest {
    private val offer = setOf(VideoMode(1920, 1080, 60), VideoMode(1280, 720, 60))
    private val query = setOf("wfd_video_formats")

    private fun base(): WindowsE2eRun = WindowsE2eRun(
        m3Query = query,
        offer = offer,
        m4Selection = VideoMode(1920, 1080, 60),
        streamMode = VideoMode(1920, 1080, 60),
        preferredMode = VideoMode(1920, 1080, 60),
        dropObserved = true,
    )

    @Test
    fun negotiation_standardPreferred_matchPasses() {
        assertThat(WindowsE2eVerdict.negotiation(base())).isEqualTo(WindowsE2eOutcome.PASS)
    }

    @Test
    fun negotiation_wrongRefreshRate_failsSpecifiedMode() {
        val run = base().copy(
            m4Selection = VideoMode(1920, 1080, 30),
            streamMode = VideoMode(1920, 1080, 30),
        )

        assertThat(WindowsE2eVerdict.negotiation(run)).isEqualTo(WindowsE2eOutcome.FAIL)
    }

    @Test
    fun negotiation_streamContradictsSelection_fails() {
        val run = base().copy(streamMode = VideoMode(1280, 720, 60))

        assertThat(WindowsE2eVerdict.negotiation(run)).isEqualTo(WindowsE2eOutcome.FAIL)
    }

    @Test
    fun negotiation_missingStream_isUnknown() {
        val run = base().copy(streamMode = null)

        assertThat(WindowsE2eVerdict.negotiation(run)).isEqualTo(WindowsE2eOutcome.UNKNOWN)
    }

    @Test
    fun negotiation_customUnsupported_waivesOnlyThatMode() {
        val run = base().copy(
            customRequested = VideoMode(2176, 1812, 60),
            customOffered = false,
        )

        assertThat(WindowsE2eVerdict.customMode(run)).isEqualTo(WindowsE2eOutcome.WAIVED)
        assertThat(WindowsE2eVerdict.negotiation(run)).isEqualTo(WindowsE2eOutcome.PASS)
    }

    @Test
    fun negotiation_customMissingEvidence_isUnknown() {
        val run = base().copy(customRequested = VideoMode(2176, 1812, 60))

        assertThat(WindowsE2eVerdict.customMode(run)).isEqualTo(WindowsE2eOutcome.UNKNOWN)
        assertThat(WindowsE2eVerdict.customMode(run.copy(m3Query = null, customOffered = false)))
            .isEqualTo(WindowsE2eOutcome.UNKNOWN)
    }

    @Test
    fun negotiation_customSupportedButNotSelected_fails() {
        val run = base().copy(
            m3Query = query + "microsoft_custom_video_formats",
            customRequested = VideoMode(2176, 1812, 60),
            customOffered = true,
        )

        assertThat(WindowsE2eVerdict.customMode(run)).isEqualTo(WindowsE2eOutcome.FAIL)
    }

    @Test
    fun picture_progressAndGeometry_judgedSeparately() {
        val progressing = base().copy(markerAdvanced = true, cornersIntact = false)

        assertThat(WindowsE2eVerdict.pictureProgress(progressing)).isEqualTo(WindowsE2eOutcome.PASS)
        assertThat(WindowsE2eVerdict.pictureGeometry(progressing)).isEqualTo(WindowsE2eOutcome.FAIL)
    }

    @Test
    fun disconnect_pathsJudgedSeparately_withInputStop() {
        val stopped = DisconnectPath(projectionStopped = true, inputStopped = true, sinkReady = true)
        val lingering = stopped.copy(inputStopped = false)
        val unobserved = stopped.copy(projectionStopped = null)

        assertThat(WindowsE2eVerdict.windowsEnd(base().copy(windowsEnd = stopped))).isEqualTo(WindowsE2eOutcome.PASS)
        assertThat(WindowsE2eVerdict.windowsEnd(base().copy(windowsEnd = lingering))).isEqualTo(WindowsE2eOutcome.FAIL)
        assertThat(WindowsE2eVerdict.windowsEnd(base().copy(windowsEnd = unobserved))).isEqualTo(WindowsE2eOutcome.UNKNOWN)
        assertThat(WindowsE2eVerdict.windowsEnd(base())).isEqualTo(WindowsE2eOutcome.NOT_RUN)
        assertThat(WindowsE2eVerdict.panelEnd(base().copy(panelEnd = stopped))).isEqualTo(WindowsE2eOutcome.PASS)
    }

    @Test
    fun dropWatch_unwatched_isUnknown_dropIsGlobalFail() {
        assertThat(WindowsE2eVerdict.dropWatch(base().copy(dropObserved = false))).isEqualTo(WindowsE2eOutcome.UNKNOWN)
        assertThat(WindowsE2eVerdict.dropWatch(base())).isEqualTo(WindowsE2eOutcome.PASS)
        assertThat(WindowsE2eVerdict.dropWatch(base().copy(unexpectedDrop = true))).isEqualTo(WindowsE2eOutcome.FAIL)
    }

    @Test
    fun input_matchesTypeAndRegion_separatelyFromEcho() {
        val base = base().copy(
            touchStimulus = TouchStimulus(PointerKind.TOUCH, "center", sentEpochMs = 1000),
            nativeContacts = listOf(NativeContact(PointerKind.TOUCH, "center", observedEpochMs = 1200)),
            echoAdvanced = false,
        )

        assertThat(WindowsE2eVerdict.inputDelivery(base)).isEqualTo(WindowsE2eOutcome.PASS)
        assertThat(WindowsE2eVerdict.inputEcho(base)).isEqualTo(WindowsE2eOutcome.FAIL)
    }

    @Test
    fun input_wrongTypeOrRegion_failsDelivery() {
        val base = base().copy(
            touchStimulus = TouchStimulus(PointerKind.PEN, "top-left", sentEpochMs = 1000),
            nativeContacts = listOf(NativeContact(PointerKind.TOUCH, "top-left", observedEpochMs = 1200)),
        )

        assertThat(WindowsE2eVerdict.inputDelivery(base)).isEqualTo(WindowsE2eOutcome.FAIL)
        assertThat(WindowsE2eVerdict.inputEcho(base)).isEqualTo(WindowsE2eOutcome.NOT_RUN)
    }

    @Test
    fun probeSummary_parsesObserverLine() {
        val parsed = ProbeSummary.parse(
            "SUMMARY downs=3 maxConcurrent=1 distinctIds=1 penDowns=1 " +
                "penMaxConcurrent=1 penDistinctIds=1 touchPenConcurrent=False " +
                "confirmedMaxConcurrent=1 confirmedTouchPenConcurrent=False",
        )

        assertThat(parsed).isEqualTo(ProbeSummary(3, 1, 1, false, 1, false))
        assertThat(ProbeSummary.parse("WINDOW-READY hwnd=0x1")).isNull()
        assertThat(ProbeSummary.parse("SUMMARY downs=99999999999999999999 maxConcurrent=1")).isNull()
    }

    @Test
    fun audio_judgedOnlyWhenLpcmNegotiated() {
        assertThat(WindowsE2eVerdict.audioSequence(base())).isEqualTo(WindowsE2eOutcome.NOT_RUN)
        assertThat(WindowsE2eVerdict.audioSequence(base().copy(lpcmNegotiated = true)))
            .isEqualTo(WindowsE2eOutcome.UNKNOWN)
        assertThat(WindowsE2eVerdict.audioSequence(base().copy(lpcmNegotiated = true, audioSequence = true)))
            .isEqualTo(WindowsE2eOutcome.PASS)
    }

    @Test
    fun replay_savedRecord_recomputesSameVerdicts() {
        val run = base().copy(
            m4Selection = VideoMode(1920, 1080, 30),
            streamMode = VideoMode(1920, 1080, 30),
            markerAdvanced = true,
            cornersIntact = null,
            touchStimulus = TouchStimulus(PointerKind.TOUCH, "center", sentEpochMs = 1000),
            nativeContacts = listOf(NativeContact(PointerKind.TOUCH, "center", observedEpochMs = 1200)),
            echoAdvanced = true,
        )
        val live = WindowsE2eVerdict.all(run)

        val replayed = WindowsE2eVerdict.decodeRun(WindowsE2eVerdict.encodeRun(run)).getOrThrow()

        assertThat(replayed).isEqualTo(run)
        assertThat(WindowsE2eVerdict.all(replayed)).isEqualTo(live)
        assertThat(live["negotiation"]).isEqualTo(WindowsE2eOutcome.FAIL)
        assertThat(live["pictureProgress"]).isEqualTo(WindowsE2eOutcome.PASS)
        assertThat(live["pictureGeometry"]).isEqualTo(WindowsE2eOutcome.UNKNOWN)
        assertThat(live["inputEcho"]).isEqualTo(WindowsE2eOutcome.PASS)
    }

    @Test
    fun replay_rejectsUnknownRuleVersion() {
        val tampered = WindowsE2eVerdict.encodeRun(base()).replace(
            "\"ruleVersion\":${WindowsE2eVerdict.RULE_VERSION}",
            "\"ruleVersion\":${WindowsE2eVerdict.RULE_VERSION + 1}",
        )

        assertThat(WindowsE2eVerdict.decodeRun(tampered).isFailure).isTrue()
        assertThat(WindowsE2eVerdict.decodeRun("not json").isFailure).isTrue()
    }
}
