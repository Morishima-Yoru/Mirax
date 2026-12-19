package me.trinitrix.mirax.debug

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import me.trinitrix.mirax.MiraxApp
import me.trinitrix.mirax.SessionHost
import me.trinitrix.mirax.host.SessionPlatformBinding
import me.trinitrix.mirax.mock.MockProjection

/**
 * Debug-only adb verification command receiver (ADR 0012).
 *
 * Declared exported only by `src/debug/AndroidManifest.xml`; the release
 * manifest never registers this class or its actions. Every command writes a
 * deterministic `result ...` line under [DebugCommand.TAG].
 */
class DebugCommandReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val command = DebugCommand.parse(
            action = intent.action,
            command = intent.getStringExtra(DebugCommand.EXTRA_COMMAND),
            scenarioWire = intent.getStringExtra(DebugCommand.EXTRA_SCENARIO),
            legacyScenarioWire = intent.getStringExtra(MockProjection.EXTRA_SCENARIOS),
        )
        if (command == null) {
            Log.i(DebugCommand.TAG, "result command=unknown status=rejected reason=malformed action=${intent.action}")
            return
        }
        val appContext = context.applicationContext ?: context
        val snapshot = MiraxApp.instance.session.snapshot()
        val rejected = DebugCommand.rejectionReason(appContext, command, snapshot)
        if (rejected != null) {
            Log.i(DebugCommand.TAG, "result command=${command.wireName} status=rejected reason=$rejected")
            return
        }
        when (command) {
            is DebugCommand.Command.Mock -> executeMock(appContext, command)
            DebugCommand.Command.ShizukuRequest -> executeShizukuRequest(appContext)
            DebugCommand.Command.Status -> executeStatus(appContext)
        }
    }

    private fun executeMock(context: Context, command: DebugCommand.Command.Mock) {
        val presented = MockProjection.present(context, command.scenario)
        val status = if (presented) "accepted" else "rejected"
        Log.i(DebugCommand.TAG, "result command=${command.wireName} status=$status scenario=${command.scenario.toWire()}")
    }

    private fun executeShizukuRequest(context: Context) {
        val platform = SessionPlatformBinding.platform
        val report = platform.probePrivilege(context)
        val session = MiraxApp.instance.session
        session.report(report)
        SessionHost.commit(context)
        when {
            !report.shizukuServiceRunning -> Log.i(
                DebugCommand.TAG,
                "result command=${DebugCommand.COMMAND_SHIZUKU_REQUEST} status=rejected reason=shizuku-not-running",
            )
            report.shizukuAuthorized -> Log.i(
                DebugCommand.TAG,
                "result command=${DebugCommand.COMMAND_SHIZUKU_REQUEST} status=already-authorized owner=${session.snapshot().wfdOwner}",
            )
            else -> {
                platform.requestShizukuPermission(context)
                Log.i(
                    DebugCommand.TAG,
                    "result command=${DebugCommand.COMMAND_SHIZUKU_REQUEST} status=requested",
                )
            }
        }
    }

    private fun executeStatus(context: Context) {
        val platform = SessionPlatformBinding.platform
        val report = platform.probePrivilege(context)
        val session = MiraxApp.instance.session
        session.report(report)
        val snapshot = SessionHost.commit(context)
        Log.i(
            DebugCommand.TAG,
            "result command=${DebugCommand.COMMAND_STATUS} status=accepted ${DebugCommand.formatStatus(report, snapshot)}",
        )
    }
}
