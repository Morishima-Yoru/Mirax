package me.trinitrix.mirax.debug

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.util.Log
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import me.trinitrix.mirax.MiraxApp
import me.trinitrix.mirax.SessionHost
import me.trinitrix.mirax.host.SessionPlatformBinding
import me.trinitrix.mirax.mock.MockProjection
import me.trinitrix.mirax.session.MiraxSession
import me.trinitrix.mirax.session.PrivilegeReport
import me.trinitrix.mirax.session.SessionSnapshot

/**
 * Debug-only adb verification command receiver (ADR 0012).
 *
 * Declared exported only by `src/debug/AndroidManifest.xml`; the release
 * manifest never registers this class or its actions. Every command writes a
 * deterministic `result ...` line under [DebugCommand.TAG]. Commands that need
 * a fresh privilege probe run it on a worker thread so the main thread never
 * waits on the helper exchange.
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
            DebugCommand.Command.ShizukuRequest, DebugCommand.Command.Status ->
                executeFreshProbeCommand(appContext, command)
        }
    }

    private fun executeMock(context: Context, command: DebugCommand.Command.Mock) {
        val presented = MockProjection.present(context, command.scenario)
        val status = if (presented) "accepted" else "rejected"
        Log.i(DebugCommand.TAG, "result command=${command.wireName} status=$status scenario=${command.scenario.toWire()}")
    }

    private fun executeFreshProbeCommand(context: Context, command: DebugCommand.Command) {
        // goAsync returns null only when onReceive is invoked directly by tests.
        val pending: BroadcastReceiver.PendingResult? = goAsync()
        val mainHandler = Handler(Looper.getMainLooper())
        inFlight.incrementAndGet()
        probeScope.launch {
            val report = SessionPlatformBinding.platform.probePrivilegeFresh(context)
            mainHandler.post {
                try {
                    completeFreshProbeCommand(context, command, report)
                } finally {
                    pending?.finish()
                    inFlight.decrementAndGet()
                }
            }
        }
    }

    private fun completeFreshProbeCommand(
        context: Context,
        command: DebugCommand.Command,
        report: PrivilegeReport,
    ) {
        val session = MiraxApp.instance.session
        val rejected = DebugCommand.rejectionReason(context, command, session.snapshot())
        if (rejected != null) {
            Log.i(DebugCommand.TAG, "result command=${command.wireName} status=rejected reason=$rejected")
            return
        }
        session.report(report)
        val snapshot = SessionHost.commit(context)
        when (command) {
            DebugCommand.Command.ShizukuRequest -> logShizukuRequest(context, report, snapshot)
            DebugCommand.Command.Status -> Log.i(
                DebugCommand.TAG,
                "result command=${DebugCommand.COMMAND_STATUS} status=accepted " +
                    DebugCommand.formatStatus(report, snapshot),
            )
            is DebugCommand.Command.Mock -> Unit
        }
    }

    private fun logShizukuRequest(
        context: Context,
        report: PrivilegeReport,
        snapshot: SessionSnapshot,
    ) {
        when {
            !report.shizukuServiceRunning -> Log.i(
                DebugCommand.TAG,
                "result command=${DebugCommand.COMMAND_SHIZUKU_REQUEST} status=rejected reason=shizuku-not-running",
            )
            report.shizukuAuthorized -> Log.i(
                DebugCommand.TAG,
                "result command=${DebugCommand.COMMAND_SHIZUKU_REQUEST} status=already-authorized owner=${snapshot.wfdOwner}",
            )
            else -> {
                SessionPlatformBinding.platform.requestShizukuPermission(context)
                Log.i(
                    DebugCommand.TAG,
                    "result command=${DebugCommand.COMMAND_SHIZUKU_REQUEST} status=requested owner=${snapshot.wfdOwner}",
                )
            }
        }
    }

    internal companion object {
        private val probeScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

        /** Test seam: number of fresh-probe commands currently in flight. */
        internal val inFlight = AtomicInteger(0)
    }
}
