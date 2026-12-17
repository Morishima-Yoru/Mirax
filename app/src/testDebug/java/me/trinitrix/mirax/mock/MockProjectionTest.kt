package me.trinitrix.mirax.mock

import com.google.common.truth.Truth.assertThat
import me.trinitrix.mirax.session.VideoMode
import org.junit.Test

/** Wire round-trips for the debug-only mock scenario seam (issue #137). */
class MockProjectionTest {
    @Test
    fun scenario_roundTrip_preservesNameModeAndPanel() {
        val scenario = MockProjection.Scenario(
            name = "Lab Source",
            mode = VideoMode(1280, 720, 30),
            panelExpanded = false,
        )

        assertThat(MockProjection.Scenario.fromWire(scenario.toWire())).isEqualTo(scenario)
    }

    @Test
    fun scenario_roundTrip_preservesSeparatorsInName() {
        val scenario = MockProjection.Scenario(name = "Lab; Source\nEast")

        assertThat(MockProjection.Scenario.fromWire(scenario.toWire())).isEqualTo(scenario)
    }

    @Test
    fun scenario_roundTrip_preservesUnknownSource() {
        val scenario = MockProjection.Scenario(name = null)

        val parsed = MockProjection.Scenario.fromWire(scenario.toWire())

        assertThat(parsed).isEqualTo(scenario)
        assertThat(checkNotNull(parsed).name).isNull()
    }

    @Test
    fun scenario_rejects_malformedWire() {
        assertThat(MockProjection.Scenario.fromWire(null)).isNull()
        assertThat(MockProjection.Scenario.fromWire("only-name")).isNull()
        assertThat(MockProjection.Scenario.fromWire("v0;n;1920;1080;60;expanded")).isNull()
        assertThat(MockProjection.Scenario.fromWire("v1;n;0;1080;60;expanded")).isNull()
        assertThat(MockProjection.Scenario.fromWire("v1;n;1920;1080;60;open")).isNull()
        assertThat(MockProjection.Scenario.fromWire("v1;n;1920;1080;fast;expanded")).isNull()
    }

    @Test
    fun defaults_matchLegacyMockEntry() {
        assertThat(MockProjection.DEFAULT_NAME).isEqualTo("Mock Device")
        assertThat(MockProjection.defaultMode).isEqualTo(VideoMode(1920, 1080, 60))
        assertThat(MockProjection.Scenario().panelExpanded).isTrue()
    }

    @Test
    fun builtinScenarios_coverRequiredVariants() {
        val scenarios = MockProjection.builtinScenarios()

        assertThat(scenarios).hasSize(4)
        assertThat(scenarios.map { it.name }).containsAtLeast(
            MockProjection.DEFAULT_NAME,
            "Lab Source",
            null,
        )
        assertThat(scenarios.map { it.mode }).containsAtLeast(
            VideoMode(1920, 1080, 60),
            VideoMode(1280, 720, 30),
        )
        assertThat(scenarios.map { it.panelExpanded }).containsAtLeast(true, false)
    }
}
