package me.trinitrix.mirax.wfd.rtsp

import com.google.common.truth.Truth.assertThat
import me.trinitrix.mirax.session.VideoMode
import org.junit.Test

/**
 * Verdict rules for one real-host Tier 2 run, shared live and offline (#138).
 *
 * Seam under test: [Tier2Verdict] over a saved run record. Each case pins one
 * rule from the E2E guide (negotiation, picture, disconnect, independence)
 * against a hand-built observation set. No host, device or connection here.
 */
class Tier2VerdictTest {
    private val offer = setOf(VideoMode(1920, 1080, 60), VideoMode(1280, 720, 60))
    private val query = setOf("wfd_video_formats")

    private fun base(): Tier2Run = Tier2Run(
        m3Query = query,
        offer = offer,
        m4Selection = VideoMode(1920, 1080, 60),
        streamMode = VideoMode(1920, 1080, 60),
        preferredMode = VideoMode(1920, 1080, 60),
        dropObserved = true,
    )

    @Test
    fun negotiation_standardPreferred_matchPasses() {
        assertThat(Tier2Verdict.negotiation(base())).isEqualTo(Tier2Outcome.PASS)
    }

    @Test
    fun negotiation_wrongRefreshRate_failsSpecifiedMode() {
        val run = base().copy(
            m4Selection = VideoMode(1920, 1080, 30),
            streamMode = VideoMode(1920, 1080, 30),
        )

        assertThat(Tier2Verdict.negotiation(run)).isEqualTo(Tier2Outcome.FAIL)
    }

    @Test
    fun negotiation_streamContradictsSelection_fails() {
        val run = base().copy(streamMode = VideoMode(1280, 720, 60))

        assertThat(Tier2Verdict.negotiation(run)).isEqualTo(Tier2Outcome.FAIL)
    }

    @Test
    fun negotiation_missingStream_isUnknown() {
        val run = base().copy(streamMode = null)

        assertThat(Tier2Verdict.negotiation(run)).isEqualTo(Tier2Outcome.UNKNOWN)
    }

    @Test
    fun negotiation_customUnsupported_waivesOnlyThatMode() {
        val run = base().copy(
            customRequested = VideoMode(2176, 1812, 60),
            customOffered = false,
        )

        assertThat(Tier2Verdict.customMode(run)).isEqualTo(Tier2Outcome.WAIVED)
        assertThat(Tier2Verdict.negotiation(run)).isEqualTo(Tier2Outcome.PASS)
    }

    @Test
    fun negotiation_customMissingEvidence_isUnknown() {
        val run = base().copy(customRequested = VideoMode(2176, 1812, 60))

        assertThat(Tier2Verdict.customMode(run)).isEqualTo(Tier2Outcome.UNKNOWN)
        assertThat(Tier2Verdict.customMode(run.copy(m3Query = null, customOffered = false)))
            .isEqualTo(Tier2Outcome.UNKNOWN)
    }

    @Test
    fun negotiation_customSupportedButNotSelected_fails() {
        val run = base().copy(
            m3Query = query + "microsoft_custom_video_formats",
            customRequested = VideoMode(2176, 1812, 60),
            customOffered = true,
        )

        assertThat(Tier2Verdict.customMode(run)).isEqualTo(Tier2Outcome.FAIL)
    }

    @Test
    fun picture_progressAndGeometry_judgedSeparately() {
        val progressing = base().copy(markerAdvanced = true, cornersIntact = false)

        assertThat(Tier2Verdict.pictureProgress(progressing)).isEqualTo(Tier2Outcome.PASS)
        assertThat(Tier2Verdict.pictureGeometry(progressing)).isEqualTo(Tier2Outcome.FAIL)
    }

    @Test
    fun disconnect_pathsJudgedSeparately_withInputStop() {
        val stopped = DisconnectPath(projectionStopped = true, inputStopped = true, sinkReady = true)
        val lingering = stopped.copy(inputStopped = false)
        val unobserved = stopped.copy(projectionStopped = null)

        assertThat(Tier2Verdict.windowsEnd(base().copy(windowsEnd = stopped))).isEqualTo(Tier2Outcome.PASS)
        assertThat(Tier2Verdict.windowsEnd(base().copy(windowsEnd = lingering))).isEqualTo(Tier2Outcome.FAIL)
        assertThat(Tier2Verdict.windowsEnd(base().copy(windowsEnd = unobserved))).isEqualTo(Tier2Outcome.UNKNOWN)
        assertThat(Tier2Verdict.windowsEnd(base())).isEqualTo(Tier2Outcome.NOT_RUN)
        assertThat(Tier2Verdict.panelEnd(base().copy(panelEnd = stopped))).isEqualTo(Tier2Outcome.PASS)
    }

    @Test
    fun dropWatch_unwatched_isUnknown_dropIsGlobalFail() {
        assertThat(Tier2Verdict.dropWatch(base().copy(dropObserved = false))).isEqualTo(Tier2Outcome.UNKNOWN)
        assertThat(Tier2Verdict.dropWatch(base())).isEqualTo(Tier2Outcome.PASS)
        assertThat(Tier2Verdict.dropWatch(base().copy(unexpectedDrop = true))).isEqualTo(Tier2Outcome.FAIL)
    }

    @Test
    fun input_matchesTypeAndRegion_separatelyFromEcho() {
        val base = base().copy(
            touchStimulus = TouchStimulus(PointerKind.TOUCH, "center", sentEpochMs = 1000),
            nativeContacts = listOf(NativeContact(PointerKind.TOUCH, "center", observedEpochMs = 1200)),
            echoAdvanced = false,
        )

        assertThat(Tier2Verdict.inputDelivery(base)).isEqualTo(Tier2Outcome.PASS)
        assertThat(Tier2Verdict.inputEcho(base)).isEqualTo(Tier2Outcome.FAIL)
    }

    @Test
    fun input_wrongTypeOrRegion_failsDelivery() {
        val base = base().copy(
            touchStimulus = TouchStimulus(PointerKind.PEN, "top-left", sentEpochMs = 1000),
            nativeContacts = listOf(NativeContact(PointerKind.TOUCH, "top-left", observedEpochMs = 1200)),
        )

        assertThat(Tier2Verdict.inputDelivery(base)).isEqualTo(Tier2Outcome.FAIL)
        assertThat(Tier2Verdict.inputEcho(base)).isEqualTo(Tier2Outcome.NOT_RUN)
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
        assertThat(Tier2Verdict.audioSequence(base())).isEqualTo(Tier2Outcome.NOT_RUN)
        assertThat(Tier2Verdict.audioSequence(base().copy(lpcmNegotiated = true)))
            .isEqualTo(Tier2Outcome.UNKNOWN)
        assertThat(Tier2Verdict.audioSequence(base().copy(lpcmNegotiated = true, audioSequence = true)))
            .isEqualTo(Tier2Outcome.PASS)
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
        val live = Tier2Verdict.all(run)

        val replayed = Tier2Verdict.decodeRun(Tier2Verdict.encodeRun(run)).getOrThrow()

        assertThat(replayed).isEqualTo(run)
        assertThat(Tier2Verdict.all(replayed)).isEqualTo(live)
        assertThat(live["negotiation"]).isEqualTo(Tier2Outcome.FAIL)
        assertThat(live["pictureProgress"]).isEqualTo(Tier2Outcome.PASS)
        assertThat(live["pictureGeometry"]).isEqualTo(Tier2Outcome.UNKNOWN)
        assertThat(live["inputEcho"]).isEqualTo(Tier2Outcome.PASS)
    }

    @Test
    fun replay_rejectsUnknownRuleVersion() {
        val tampered = Tier2Verdict.encodeRun(base()).replace(
            "\"ruleVersion\":${Tier2Verdict.RULE_VERSION}",
            "\"ruleVersion\":${Tier2Verdict.RULE_VERSION + 1}",
        )

        assertThat(Tier2Verdict.decodeRun(tampered).isFailure).isTrue()
        assertThat(Tier2Verdict.decodeRun("not json").isFailure).isTrue()
    }
}
