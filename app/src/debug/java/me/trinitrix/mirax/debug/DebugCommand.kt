package me.trinitrix.mirax.debug

import android.content.Context
import android.content.pm.ApplicationInfo
import me.trinitrix.mirax.mock.MockProjection
import me.trinitrix.mirax.session.PrivilegeReport
import me.trinitrix.mirax.session.ScreenPhase
import me.trinitrix.mirax.session.SessionSnapshot

/**
 * Allowlisted debug-only verification commands triggered over adb (ADR 0012).
 *
 * One exported debug receiver accepts [ACTION] with an allowlisted
 * [EXTRA_COMMAND] and keeps the legacy mock projection action working.
 * Mutating commands re-check the debuggable flag and idle session at execution
 * time; unknown or malformed commands are rejected without touching the live
 * session. New verification-only triggers must be added to [Command] and
 * [parse] so the surface stays an explicit allowlist.
 */
internal object DebugCommand {
    /** Canonical adb command action exposed only by the debug build. */
    const val ACTION = "me.trinitrix.mirax.debug.COMMAND"

    /** String extra naming the allowlisted command. */
    const val EXTRA_COMMAND = "command"

    /** Optional scenario wire extra for [COMMAND_MOCK]. */
    const val EXTRA_SCENARIO = "scenario"

    /** Logcat tag carrying deterministic `result ...` lines for every command. */
    const val TAG = "MiraxDebugCmd"

    const val COMMAND_MOCK = "mock"
    const val COMMAND_SHIZUKU_REQUEST = "shizuku-request"
    const val COMMAND_STATUS = "status"

    /** One allowlisted verification command. */
    sealed interface Command {
        val wireName: String

        data class Mock(val scenario: MockProjection.Scenario) : Command {
            override val wireName: String get() = COMMAND_MOCK
        }

        data object ShizukuRequest : Command {
            override val wireName: String get() = COMMAND_SHIZUKU_REQUEST
        }

        data object Status : Command {
            override val wireName: String get() = COMMAND_STATUS
        }
    }

    /**
     * Parse one adb broadcast into an allowlisted command.
     *
     * @param action intent action; canonical [ACTION] or the legacy mock action.
     * @param command command string extra for [ACTION].
     * @param scenarioWire optional scenario wire extra for [COMMAND_MOCK].
     * @param legacyScenarioWire scenario wire extra for the legacy mock action.
     * @return the command, or null when the action, name or payload is rejected.
     */
    fun parse(
        action: String?,
        command: String?,
        scenarioWire: String?,
        legacyScenarioWire: String?,
    ): Command? {
        if (action == MockProjection.ACTION) {
            val scenario = MockProjection.Scenario.fromWire(legacyScenarioWire) ?: return null
            return Command.Mock(scenario)
        }
        if (action != ACTION) return null
        return when (command) {
            COMMAND_MOCK -> {
                if (scenarioWire == null) {
                    Command.Mock(MockProjection.Scenario())
                } else {
                    MockProjection.Scenario.fromWire(scenarioWire)?.let(Command::Mock)
                }
            }
            COMMAND_SHIZUKU_REQUEST -> Command.ShizukuRequest
            COMMAND_STATUS -> Command.Status
            else -> null
        }
    }

    /** @return true when the process is a debuggable build. */
    fun isDebuggable(context: Context): Boolean =
        (context.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0

    /**
     * Idle receiver state shared by the mutating commands.
     *
     * @param snapshot current session state.
     * @return true when no broadcast, negotiation or picture is active.
     */
    fun isIdle(snapshot: SessionSnapshot): Boolean {
        if (snapshot.advertisingEnabled || snapshot.showPicture) return false
        return snapshot.phase == ScreenPhase.READY || snapshot.phase == ScreenPhase.FROZEN
    }

    /**
     * Admission decision evaluated at execution time.
     *
     * @param context context used to check the debuggable flag.
     * @param command parsed allowlisted command.
     * @param snapshot current session state.
     * @return null when allowed, otherwise a stable rejection reason.
     */
    fun rejectionReason(context: Context, command: Command, snapshot: SessionSnapshot): String? {
        if (!isDebuggable(context)) return "not-debuggable"
        return when (command) {
            Command.Status -> null
            is Command.Mock -> if (MockProjection.canStart(context, snapshot)) null else "busy"
            Command.ShizukuRequest -> if (isIdle(snapshot)) null else "busy"
        }
    }

    /**
     * Stable key=value line for the status command.
     *
     * @param report fresh privilege probe.
     * @param snapshot session snapshot after applying the probe.
     * @return deterministic status fields.
     */
    fun formatStatus(report: PrivilegeReport, snapshot: SessionSnapshot): String = listOf(
        "owner=${snapshot.wfdOwner}",
        "phase=${snapshot.phase}",
        "helper=${report.helperRunning}",
        "shizukuRunning=${report.shizukuServiceRunning}",
        "shizukuAuthorized=${report.shizukuAuthorized}",
        "rootAvailable=${report.rootAvailable}",
        "advertising=${snapshot.advertisingEnabled}",
        "picture=${snapshot.showPicture}",
    ).joinToString(" ")
}
