package me.trinitrix.mirax.mock

import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import java.net.URLDecoder
import java.net.URLEncoder
import me.trinitrix.mirax.MiraxApp
import me.trinitrix.mirax.SessionHost
import me.trinitrix.mirax.session.ScreenPhase
import me.trinitrix.mirax.session.SessionAction
import me.trinitrix.mirax.session.SessionSnapshot
import me.trinitrix.mirax.session.VideoMode
import me.trinitrix.mirax.ui.projection.PictureActivity

/**
 * Debug-only entry for replayable mock projection UI scenarios (issue #137).
 *
 * The settings entry and the test entry share this admission rule: the app
 * must be debuggable and the snapshot must be idle, with no advertising,
 * negotiation or projection. A scenario carries a named or unknown source, a
 * requested mode and the initial panel state into the real `PictureActivity`.
 * The main source set keeps no mock symbols: presentation reuses the generic
 * negotiation path, and no intent extra reaches the production UI.
 */
object MockProjection {
    const val ACTION = "me.trinitrix.mirax.mock.PROJECTION"
    const val EXTRA_SCENARIOS = "mirax_mock_scenarios"

    /** Default picture used when a scenario omits the mode. */
    val defaultMode = VideoMode(1920, 1080, 60)

    /** Default visible source name used when a scenario omits the name. */
    const val DEFAULT_NAME = "Mock Device"

    /** Wire format version for the scenario list. */
    private const val WIRE_VERSION = "v1"

    /**
     * One replayable UI scenario.
     *
     * @param name visible source name, or null for an unknown source.
     * @param mode requested picture mode.
     * @param panelExpanded whether the control panel starts expanded.
     */
    data class Scenario(
        val name: String? = DEFAULT_NAME,
        val mode: VideoMode = defaultMode,
        val panelExpanded: Boolean = true,
    ) {
        /**
         * Encode this scenario as one wire record.
         *
         * @return versioned record with the URL-encoded name, dimensions,
         * refresh rate and panel flag joined by semicolons.
         */
        fun toWire(): String = listOf(
            WIRE_VERSION,
            URLEncoder.encode(name ?: "", Charsets.UTF_8.name()),
            mode.width.toString(),
            mode.height.toString(),
            mode.refreshHz.toString(),
            if (panelExpanded) "expanded" else "collapsed",
        ).joinToString(";")

        companion object {
            /**
             * Decode one wire record.
             *
             * @param wire versioned record, or null when absent.
             * @return the scenario, or null when the wire text is malformed.
             */
            fun fromWire(wire: String?): Scenario? {
                val parts = wire?.split(";") ?: return null
                if (parts.size != 6 || parts[0] != WIRE_VERSION) return null
                val width = parts[2].toIntOrNull() ?: return null
                val height = parts[3].toIntOrNull() ?: return null
                val refreshHz = parts[4].toIntOrNull() ?: return null
                if (width <= 0 || height <= 0 || refreshHz <= 0) return null
                val panel = when (parts[5]) {
                    "expanded" -> true
                    "collapsed" -> false
                    else -> return null
                }
                return Scenario(
                    name = URLDecoder.decode(parts[1], Charsets.UTF_8.name()).ifEmpty { null },
                    mode = VideoMode(width, height, refreshHz),
                    panelExpanded = panel,
                )
            }
        }
    }

    /**
     * Decide whether the app may start a mock projection.
     *
     * @param context context used to check the debuggable flag.
     * @param snapshot current session state.
     * @return true only when the app is debuggable and idle.
     */
    fun canStart(context: Context, snapshot: SessionSnapshot): Boolean {
        if ((context.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) == 0) return false
        if (snapshot.advertisingEnabled || snapshot.showPicture) return false
        return snapshot.phase == ScreenPhase.READY || snapshot.phase == ScreenPhase.FROZEN
    }

    /**
     * Build the receiver intent for one scenario.
     *
     * @param context context used to scope the broadcast to this app.
     * @param scenario scenario to present.
     * @return explicit broadcast intent carrying the scenario wire record.
     */
    fun launchIntent(context: Context, scenario: Scenario): Intent =
        Intent(ACTION).setPackage(context.packageName).putExtra(EXTRA_SCENARIOS, scenario.toWire())

    /**
     * Present [scenario] on the real projection Activity.
     *
     * @param context context used for the session commit and Activity launch.
     * @param scenario scenario to present.
     * @return true when the scenario reached the connected picture; false
     * when admission refused, leaving the live session untouched. The caller
     * must already hold the main thread: the session, host commit and
     * Activity launch all run here.
     */
    fun present(context: Context, scenario: Scenario): Boolean {
        if (!presentSession(context, scenario)) return false
        val appContext = context.applicationContext ?: context
        appContext.startActivity(
            Intent(appContext, PictureActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
        )
        if (!scenario.panelExpanded) {
            val session = MiraxApp.instance.session
            session.handle(SessionAction.CollapseControlPanel)
            SessionHost.commit(appContext)
        }
        return true
    }

    /**
     * Drive the session to the connected picture without launching any UI.
     *
     * Tests use this before launching the real `PictureActivity` under their
     * own scenario; the receiver path uses [present] instead.
     *
     * @param context context used for the session commit.
     * @param scenario scenario to present.
     * @param offeredModes modes frozen as the M3 offer; defaults to the scenario mode.
     * @return true when the session reached the connected picture; false
     * when admission refused, leaving the live session untouched. Main
     * thread only.
     */
    fun presentSession(
        context: Context,
        scenario: Scenario,
        offeredModes: Set<VideoMode> = setOf(scenario.mode),
    ): Boolean {
        val appContext = context.applicationContext ?: context
        val session = MiraxApp.instance.session
        if (!canStart(appContext, session.snapshot())) return false
        val presented = session.presentConnection(
            offeredModes = offeredModes,
            selectedMode = scenario.mode,
            sourceName = scenario.name?.trim()?.ifEmpty { null },
        )
        if (!presented) return false
        // The panel always starts expanded at session entry, matching the
        // legacy mock path; the rule collapses it on the live Activity when
        // the scenario asks for a hidden panel.
        session.handle(SessionAction.ToggleControlPanel)
        SessionHost.commit(appContext)
        return session.snapshot().showPicture
    }

    /**
     * Built-in scenarios for the debug settings entry.
     *
     * @return the default, alternate-mode, unknown-source and collapsed
     * variants in a stable order.
     */
    fun builtinScenarios(): List<Scenario> = listOf(
        Scenario(),
        Scenario(name = "Lab Source", mode = VideoMode(1280, 720, 30)),
        Scenario(name = null, mode = VideoMode(1920, 1080, 30)),
        Scenario(name = DEFAULT_NAME, mode = defaultMode, panelExpanded = false),
    )
}
