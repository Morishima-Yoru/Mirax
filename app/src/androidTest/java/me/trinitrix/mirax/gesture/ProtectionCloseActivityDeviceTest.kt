package me.trinitrix.mirax.gesture

import android.app.KeyguardManager
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.os.SystemClock
import android.util.Log
import android.view.View
import androidx.appcompat.app.AlertDialog
import androidx.lifecycle.Lifecycle
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.google.common.truth.Truth.assertThat
import java.lang.reflect.Field
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.flow.MutableStateFlow
import me.trinitrix.mirax.MiraxApp
import me.trinitrix.mirax.ui.projection.PictureActivity
import me.trinitrix.mirax.SessionHost
import me.trinitrix.mirax.SessionPreferences
import me.trinitrix.mirax.gesture.GestureProtectionController.Cleanup
import me.trinitrix.mirax.gesture.GestureProtectionController.Reason
import me.trinitrix.mirax.gesture.GestureProtectionController.RootFact
import me.trinitrix.mirax.gesture.GestureProtectionController.State
import me.trinitrix.mirax.session.ScreenPhase
import me.trinitrix.mirax.session.SessionAction
import me.trinitrix.mirax.session.WfdOwner
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Integration checks for the real Activity -> [PictureGestureProtection] -> controller/MAIN Handler
 * close-request path, using the debug mock projection only to supply panel and dialog UI.
 *
 * The controller is never started, bound, armed or leased by this test: no H root, W/G connection,
 * lease or controller start happens, and no test-initiated Shizuku user-service binding or grant is
 * performed. Ordinary App startup may still query the permission, and the App process keeps its own
 * UID and package identity. Fault states are *injected observations* written into the dormant
 * controller's StateFlow so the real consumers (Activity pending flags, [ProtectionCloseRequest],
 * coordinator MAIN Handler) can be observed. An injected [RootFact] is therefore never native
 * cleanup, platform, Windows or input acceptance proof.
 */
@RunWith(AndroidJUnit4::class)
class ProtectionCloseActivityDeviceTest {

    /** One launched mock projection with the real coordinator/controller wired by the Activity. */
    private class Fixture(
        private val scenario: ActivityScenario<PictureActivity>,
        val activity: PictureActivity,
        val coordinator: PictureGestureProtection,
        val controller: GestureProtectionController,
        val mainHandler: Handler,
    ) {
        private val closed = AtomicBoolean(false)

        /** Closes the owned scenario at most once, so case and cleanup can both request it. */
        fun closeScenario() {
            if (closed.compareAndSet(false, true)) scenario.close()
        }

        /**
         * @param action Work that must observe or drive Activity/coordinator state on H MAIN.
         * @return The action's value, rethrown on the test thread.
         */
        fun <T> onMain(action: (PictureActivity) -> T): T {
            val result = AtomicReference<Result<T>?>(null)
            scenario.onActivity { current -> result.set(runCatching { action(current) }) }
            return checkNotNull(result.get()) { "MAIN action did not run" }.getOrThrow()
        }

        /** Moves the owned scenario to [state] through the ordinary framework lifecycle. */
        fun moveTo(state: Lifecycle.State) = scenario.moveToState(state)
    }

    /**
     * A CLEANUP_FAILED observation must not open the panel or retain a pending request; the same own
     * epoch that observed its root closed must still open the real panel on the next explicit try.
     */
    @Test(timeout = CASE_TIMEOUT_MS)
    fun cleanupFailedPanelStaysClosedUntilOwnEpochObservedClosed() {
        withMockPanel("panel-cleanup-failed") { fixture ->
            fixture.onMain { activity ->
                publish(fixture.controller, terminal(RootFact.OBSERVED, HostRootLifetime.State.CLEANUP_FAILED))
                activity.openControlPanelFromProtection()
                assertThat(panelPendingOf(activity)).isFalse()
                assertThat(pendingOf(fixture.coordinator)).isEmpty()
                assertThat(activity.currentSnapshot().controlPanelExpanded).isFalse()
                assertThat(panelRootOf(activity).visibility).isNotEqualTo(View.VISIBLE)
            }
            assertPanelState(fixture, PENDING_SETTLE_MS, expanded = false)

            fixture.onMain { activity ->
                publish(fixture.controller, terminal(RootFact.OBSERVED, HostRootLifetime.State.CLOSED))
                activity.openControlPanelFromProtection()
                assertThat(activity.currentSnapshot().controlPanelExpanded).isTrue()
                assertThat(panelRootOf(activity).visibility).isEqualTo(View.VISIBLE)
                assertThat(panelPendingOf(activity)).isFalse()
                assertThat(pendingOf(fixture.coordinator)).isEmpty()
            }
            Log.i(TAG, "case=panel-cleanup-failed first=unproven second=released auto_reopen=false rootFact=injected_observation")
        }
    }

    /**
     * An UNPROVED observation must not show the confirmation dialog; a root-input-gone observation for
     * the same injected epoch must show it, and dismissing it must not run the confirm callback.
     */
    @Test(timeout = CASE_TIMEOUT_MS)
    fun unprovedDialogStaysHiddenUntilRootInputGone() {
        withMockPanel("dialog-unproved") { fixture ->
            val confirmed = AtomicReference(false)
            fixture.onMain { activity ->
                publish(fixture.controller, terminal(RootFact.UNPROVED, null))
                activity.showEndConnectionConfirm { confirmed.set(true) }
                assertThat(confirmPendingOf(activity)).isFalse()
                assertThat(activity.isConfirmDialogShowing()).isFalse()
                assertThat(dialogOf(activity)).isNull()
                assertThat(pendingOf(fixture.coordinator)).isEmpty()
                assertThat(confirmed.get()).isFalse()
            }
            assertDialogHidden(fixture)

            fixture.onMain { activity ->
                publish(fixture.controller, terminal(RootFact.ABSENT, null))
                activity.showEndConnectionConfirm { confirmed.set(true) }
                assertThat(confirmPendingOf(activity)).isTrue()
                assertThat(activity.isConfirmDialogShowing()).isTrue()
                val dialog = checkNotNull(dialogOf(activity)) { "Actual confirmation dialog missing" }
                assertThat(dialog.isShowing).isTrue()
                assertThat(confirmed.get()).isFalse()
                assertThat(pendingOf(fixture.coordinator)).isEmpty()

                dialog.dismiss()
            }
            mainBarrier()
            fixture.onMain { activity ->
                assertThat(activity.isConfirmDialogShowing()).isFalse()
                assertThat(dialogOf(activity)).isNull()
                assertThat(confirmed.get()).isFalse()
            }
            Log.i(TAG, "case=dialog-unproved first=hidden second=shown confirm_callback=false rootFact=injected_observation")
        }
    }

    /**
     * While the observation still reports an open root, the UI wait must stay pending and be completed
     * only by the real 3500ms MAIN Handler timeout, which must not open any control.
     */
    @Test(timeout = CASE_TIMEOUT_MS)
    fun mainHandlerTimeoutEndsPanelWaitWithoutOpeningPanel() {
        withMockPanel("panel-timeout") { fixture ->
            val captured = AtomicReference<ProtectionCloseRequest?>(null)
            val queuedAt = fixture.onMain { activity ->
                publish(fixture.controller, terminal(RootFact.OBSERVED, HostRootLifetime.State.ATTACHED))
                activity.openControlPanelFromProtection()
                assertThat(panelPendingOf(activity)).isTrue()
                val request = checkNotNull(pendingOf(fixture.coordinator).singleOrNull()) {
                    "Panel close request was not queued"
                }
                assertThat(request.epoch).isEqualTo(INJECTED_EPOCH)
                assertThat(request.isComplete).isFalse()
                assertThat(fixture.mainHandler.hasCallbacks(request)).isTrue()
                assertThat(activity.currentSnapshot().controlPanelExpanded).isFalse()
                assertThat(panelRootOf(activity).visibility).isNotEqualTo(View.VISIBLE)
                captured.set(request)
                SystemClock.elapsedRealtime()
            }

            val request = checkNotNull(captured.get()) { "Panel close request was not captured" }
            val observedMs = awaitComplete(fixture, request, TIMEOUT_WAIT_MS, queuedAt)
            assertThat(observedMs).isAtLeast(TIMEOUT_LOWER_BOUND_MS)

            fixture.onMain { activity ->
                assertThat(request.isComplete).isTrue()
                assertThat(panelPendingOf(activity)).isFalse()
                assertThat(pendingOf(fixture.coordinator)).isEmpty()
                assertThat(fixture.mainHandler.hasCallbacks(request)).isFalse()
                assertThat(activity.currentSnapshot().controlPanelExpanded).isFalse()
                assertThat(panelRootOf(activity).visibility).isNotEqualTo(View.VISIBLE)

                val late = terminal(RootFact.ABSENT, null)
                publish(fixture.controller, late)
                request.observe(late)
                request.run()
                assertThat(request.isComplete).isTrue()
                assertThat(activity.currentSnapshot().controlPanelExpanded).isFalse()
                assertThat(panelRootOf(activity).visibility).isNotEqualTo(View.VISIBLE)
            }
            Log.i(TAG, "case=panel-timeout observedMs=$observedMs opened=false timer_removed=true late_proof_reopened=false")
        }
    }

    /** Pausing the projection during a pending panel wait must cancel it and drop its callback. */
    @Test(timeout = CASE_TIMEOUT_MS)
    fun pauseCancelsPendingPanelRequestAndHandlerCallback() {
        withMockPanel("panel-pause") { fixture ->
            val captured = AtomicReference<ProtectionCloseRequest?>(null)
            fixture.onMain { activity ->
                publish(fixture.controller, terminal(RootFact.OBSERVED, HostRootLifetime.State.ATTACHED))
                activity.openControlPanelFromProtection()
                val request = checkNotNull(pendingOf(fixture.coordinator).singleOrNull()) {
                    "Panel close request was not queued"
                }
                assertThat(panelPendingOf(activity)).isTrue()
                assertThat(fixture.mainHandler.hasCallbacks(request)).isTrue()
                captured.set(request)
            }

            fixture.moveTo(Lifecycle.State.STARTED)
            mainBarrier()
            val request = checkNotNull(captured.get()) { "Panel close request was not captured" }
            assertThat(request.isComplete).isTrue()
            assertThat(pendingOf(fixture.coordinator)).isEmpty()
            assertThat(fixture.mainHandler.hasCallbacks(request)).isFalse()

            fixture.moveTo(Lifecycle.State.RESUMED)
            fixture.onMain { activity ->
                assertThat(panelPendingOf(activity)).isFalse()
                assertThat(activity.currentSnapshot().controlPanelExpanded).isFalse()
                assertThat(panelRootOf(activity).visibility).isNotEqualTo(View.VISIBLE)
                val late = terminal(RootFact.ABSENT, null)
                publish(fixture.controller, late)
                request.observe(late)
                request.run()
                assertThat(activity.currentSnapshot().controlPanelExpanded).isFalse()
                assertThat(panelRootOf(activity).visibility).isNotEqualTo(View.VISIBLE)
            }
            Log.i(TAG, "case=panel-pause completed=cancelled opened=false timer_removed=true late_proof_reopened=false")
        }
    }

    /** Destroying the projection during a pending dialog wait must cancel it without showing a dialog. */
    @Test(timeout = CASE_TIMEOUT_MS)
    fun destroyCancelsPendingDialogRequestWithoutShowing() {
        withMockPanel("dialog-destroy") { fixture ->
            val confirmed = AtomicReference(false)
            val captured = AtomicReference<ProtectionCloseRequest?>(null)
            fixture.onMain { activity ->
                publish(fixture.controller, terminal(RootFact.OBSERVED, HostRootLifetime.State.ATTACHED))
                activity.showEndConnectionConfirm { confirmed.set(true) }
                val request = checkNotNull(pendingOf(fixture.coordinator).singleOrNull()) {
                    "Dialog close request was not queued"
                }
                assertThat(confirmPendingOf(activity)).isTrue()
                assertThat(dialogOf(activity)).isNull()
                assertThat(fixture.mainHandler.hasCallbacks(request)).isTrue()
                captured.set(request)
            }

            fixture.closeScenario()
            mainBarrier()
            val request = checkNotNull(captured.get()) { "Dialog close request was not captured" }
            assertThat(fixture.activity.isDestroyed).isTrue()
            assertThat(request.isComplete).isTrue()
            assertThat(pendingOf(fixture.coordinator)).isEmpty()
            assertThat(fixture.mainHandler.hasCallbacks(request)).isFalse()
            assertThat(confirmPendingOf(fixture.activity)).isFalse()
            assertThat(dialogOf(fixture.activity)).isNull()
            assertThat(confirmed.get()).isFalse()
            request.run()
            assertThat(fixture.activity.isConfirmDialogShowing()).isFalse()
            Log.i(TAG, "case=dialog-destroy completed=cancelled dialog_shown=false timer_removed=true")
        }
    }

    /** A proof the live collector observes before the timeout must open controls once, with no duplicate. */
    @Test(timeout = CASE_TIMEOUT_MS)
    fun releasedBeforeTimeoutOpensPanelOnceWithoutDuplicate() {
        withMockPanel("panel-released") { fixture ->
            val captured = AtomicReference<ProtectionCloseRequest?>(null)
            fixture.onMain { activity ->
                publish(fixture.controller, terminal(RootFact.OBSERVED, HostRootLifetime.State.ATTACHED))
                activity.openControlPanelFromProtection()
                val request = checkNotNull(pendingOf(fixture.coordinator).singleOrNull()) {
                    "Panel close request was not queued"
                }
                assertThat(request.isComplete).isFalse()
                assertThat(panelPendingOf(activity)).isTrue()
                assertThat(fixture.mainHandler.hasCallbacks(request)).isTrue()
                captured.set(request)
            }

            val request = checkNotNull(captured.get()) { "Panel close request was not captured" }
            val rawMainObservedAt = AtomicReference<Long?>(null)
            val probeDeadline = AtomicReference<Long?>(null)
            val probeError = AtomicReference<String?>(null)
            val completeAfterPublish = AtomicReference(false)
            val rawMainProbe = object : Runnable {
                override fun run() {
                    val now = SystemClock.elapsedRealtime()
                    if (request.isComplete) {
                        rawMainObservedAt.compareAndSet(null, now)
                    } else if (now < (probeDeadline.get() ?: now)) {
                        if (!fixture.mainHandler.postDelayed(this, POLL_MS)) {
                            probeError.set("MAIN rejected the completion timing probe")
                            Log.e(TAG, checkNotNull(probeError.get()))
                        }
                    }
                }
            }
            try {
                // Only the production collector completes the request; this probe only reads it.
                val publishedAt = fixture.onMain {
                    publish(fixture.controller, terminal(RootFact.OBSERVED, HostRootLifetime.State.CLOSED))
                    val now = SystemClock.elapsedRealtime()
                    completeAfterPublish.set(request.isComplete)
                    probeDeadline.set(now + RELEASE_WAIT_MS)
                    check(fixture.mainHandler.post(rawMainProbe)) { "MAIN rejected the timing probe" }
                    now
                }
                val observedMs = awaitComplete(fixture, request, RELEASE_WAIT_MS, publishedAt)
                val rawMainMs = rawMainObservedAt.get()?.minus(publishedAt)
                Log.i(TAG, "timing=panel-released epoch=${request.epoch} " +
                    "complete_after_publish=${completeAfterPublish.get()} " +
                    "raw_main_observed_ms=$rawMainMs scenario_observed_ms=$observedMs")
                check(probeError.get() == null) { checkNotNull(probeError.get()) }
                assertThat(observedMs).isLessThan(TIMEOUT_LOWER_BOUND_MS)

                fixture.onMain { activity ->
                    assertThat(activity.currentSnapshot().controlPanelExpanded).isTrue()
                    assertThat(panelRootOf(activity).visibility).isEqualTo(View.VISIBLE)
                    assertThat(panelPendingOf(activity)).isFalse()
                    assertThat(pendingOf(fixture.coordinator)).isEmpty()
                    assertThat(fixture.mainHandler.hasCallbacks(request)).isFalse()
                    request.run()
                    assertThat(activity.currentSnapshot().controlPanelExpanded).isTrue()
                }
                assertPanelState(fixture, PENDING_SETTLE_MS, expanded = true)
                Log.i(TAG, "case=panel-released observedMs=$observedMs opened_once=true timer_removed=true late_run_duplicate=false")
            } finally {
                fixture.mainHandler.removeCallbacks(rawMainProbe)
            }
        }
    }

    /**
     * Launches the debug mock projection with the preference forced off, keeps the controller dormant,
     * and restores the exact preference presence/value plus an idle session afterwards.
     *
     * @param case Short case name used only for log and cleanup correlation.
     * @param body Case work; runs while the Activity is resumed and the mock panel is collapsed.
     */
    private fun withMockPanel(case: String, body: (Fixture) -> Unit) {
        check(Looper.myLooper() !== Looper.getMainLooper()) { "Test must run off H MAIN" }
        val initialUid = Process.myUid()
        check(initialUid >= 10_000) { "Ordinary App UID >= 10000 required, was $initialUid" }
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val session = MiraxApp.instance.session
        val initialSnapshot = session.snapshot()
        val initialSettings = session.exportSettings()
        check(PictureActivity.current() == null) { "PictureActivity must not run before case=$case" }
        check(!initialSnapshot.showPicture) { "showPicture must be false before case=$case" }
        // Ownerless idle keeps downstream SessionHost.commit calls dormant: no queued effects to drain,
        // nothing listening, and no live WFD owner whose binding or network state could be touched.
        // FROZEN also rejects CONNECTING/CONNECTED.
        check(initialSnapshot.wfdOwner == WfdOwner.NONE) {
            "WFD owner must be absent before case=$case, owner=${initialSnapshot.wfdOwner}"
        }
        check(!initialSnapshot.advertisingEnabled) {
            "Advertising must be off before case=$case"
        }
        check(initialSnapshot.phase == ScreenPhase.FROZEN) {
            "Ownerless idle phase must be FROZEN before case=$case, phase=${initialSnapshot.phase}"
        }
        check(initialSnapshot.effects.isEmpty()) {
            "Queued session effects must be empty before case=$case, effects=${initialSnapshot.effects}"
        }
        check((context.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0) {
            "Debug build required for the mock projection activity"
        }
        // prepareForPanel/prepareForDialog return CANCELLED under keyguard, so unlock is a precondition.
        val keyguard = checkNotNull(context.getSystemService(KeyguardManager::class.java)) {
            "KeyguardManager unavailable"
        }
        check(!keyguard.isKeyguardLocked) { "Device must be unlocked before case=$case" }

        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val hadKey = prefs.contains(KEY_PREVENT_GESTURE_EXIT)
        val originalValue = if (hadKey) prefs.getBoolean(KEY_PREVENT_GESTURE_EXIT, false) else null
        val originalRequested = initialSnapshot.preventGestureExit
        check(originalRequested == (originalValue ?: false)) {
            "Stored preference and session snapshot disagree before case=$case"
        }

        var scenario: ActivityScenario<PictureActivity>? = null
        var fixture: Fixture? = null
        var controller: GestureProtectionController? = null
        var bodyError: Throwable? = null
        try {
            // A wrong key would also read false, so prove the key round-trips before forcing it off.
            check(prefs.edit().putBoolean(KEY_PREVENT_GESTURE_EXIT, true).commit()) {
                "Failed to write the probe preference value"
            }
            assertThat(SessionPreferences.load(context).preventGestureExit).isTrue()
            check(prefs.edit().putBoolean(KEY_PREVENT_GESTURE_EXIT, false).commit()) {
                "Failed to force the preference off before launch"
            }
            instrumentation.runOnMainSync { SessionHost.setPreventGestureExit(context, false) }
            assertThat(session.snapshot().preventGestureExit).isFalse()
            assertThat(SessionPreferences.load(context).preventGestureExit).isFalse()

            val intent = Intent(context, PictureActivity::class.java).putExtra(MOCK_SESSION_EXTRA, true)
            val owned = ActivityScenario.launch<PictureActivity>(intent)
            scenario = owned
            lateinit var activity: PictureActivity
            owned.onActivity { activity = it }
            val coordinator = coordinatorOf(activity)
            val dormant = controllerOf(coordinator)
            controller = dormant
            assertThat(hasActiveEpoch(dormant)).isFalse()
            val notStarted = dormant.state.value as? State.Closed
                ?: throw AssertionError("Dormant controller published ${dormant.state.value}")
            assertThat(notStarted.epoch).isEqualTo(0L)
            assertThat(notStarted.reason).isEqualTo(Reason.NOT_STARTED)

            // The debug mock starts with the panel expanded; collapse it through the existing session path.
            owned.onActivity { it.onBackPressedDispatcher.onBackPressed() }
            owned.onActivity { current ->
                assertThat(current.currentSnapshot().controlPanelExpanded).isFalse()
                assertThat(panelRootOf(current).visibility).isNotEqualTo(View.VISIBLE)
            }

            val opened = Fixture(owned, activity, coordinator, dormant, mainHandlerOf(coordinator))
            fixture = opened
            body(opened)
            assertThat(hasActiveEpoch(dormant)).isFalse()
            assertThat(SessionPreferences.load(context).preventGestureExit).isFalse()
        } catch (error: Throwable) {
            bodyError = error
            throw error
        } finally {
            val cleanupErrors = ArrayList<Throwable>()
            fun cleanup(label: String, action: () -> Unit) {
                try {
                    action()
                } catch (error: Throwable) {
                    Log.e(TAG, "case=$case cleanup=$label failed", error)
                    cleanupErrors.add(error)
                }
            }

            cleanup("scenario close") {
                val owned = fixture
                if (owned != null) owned.closeScenario() else scenario?.close()
            }
            cleanup("controller observation reset") {
                controller?.let { publish(it, State.Closed(0L, Reason.NOT_STARTED, Cleanup())) }
            }
            cleanup("idle mock session") {
                instrumentation.runOnMainSync {
                    session.handle(SessionAction.AcknowledgeEffects)
                    session.handle(SessionAction.ConnectionEnded)
                    SessionHost.commit(context)
                }
            }
            cleanup("session preference restore") {
                instrumentation.runOnMainSync { SessionHost.setPreventGestureExit(context, originalRequested) }
            }
            cleanup("preference restore") {
                val editor = prefs.edit()
                if (hadKey && originalValue != null) {
                    editor.putBoolean(KEY_PREVENT_GESTURE_EXIT, originalValue)
                } else {
                    editor.remove(KEY_PREVENT_GESTURE_EXIT)
                }
                check(editor.commit()) { "Failed to restore the preference key state" }
            }
            cleanup("restored state check") {
                assertThat(SessionPreferences.load(context).preventGestureExit).isEqualTo(originalRequested)
                assertThat(session.snapshot().preventGestureExit).isEqualTo(originalRequested)
                assertThat(session.snapshot().showPicture).isFalse()
                assertThat(session.snapshot().phase).isNotEqualTo(ScreenPhase.CONNECTED)
                // Cleanup must not have armed a WFD owner, started advertising or drained foreign effects.
                assertThat(session.snapshot().wfdOwner).isEqualTo(WfdOwner.NONE)
                assertThat(session.snapshot().advertisingEnabled).isFalse()
                assertThat(session.snapshot().effects).isEmpty()
                assertThat(session.exportSettings()).isEqualTo(initialSettings)
                assertThat(PictureActivity.current()).isNull()
                assertThat(Process.myUid()).isEqualTo(initialUid)
            }

            if (cleanupErrors.isNotEmpty()) {
                if (bodyError != null) {
                    cleanupErrors.forEach { bodyError.addSuppressed(it) }
                } else {
                    val primary = cleanupErrors.first()
                    for (index in 1 until cleanupErrors.size) primary.addSuppressed(cleanupErrors[index])
                    throw primary
                }
            }
        }
    }

    /**
     * Samples the real snapshot for a bounded window so an unintended automatic open is caught.
     *
     * @param fixture Owning case resources.
     * @param boundMs Bounded sampling time; zero only checks the current snapshot.
     * @param expanded Expected panel and root visibility at the end of the window.
     */
    private fun assertPanelState(fixture: Fixture, boundMs: Long, expanded: Boolean) {
        val deadline = SystemClock.elapsedRealtime() + boundMs
        while (SystemClock.elapsedRealtime() < deadline) {
            if (fixture.onMain { it.currentSnapshot().controlPanelExpanded } != expanded) break
            Thread.sleep(POLL_MS)
        }
        assertThat(fixture.onMain { it.currentSnapshot().controlPanelExpanded }).isEqualTo(expanded)
        assertThat(fixture.onMain { panelRootOf(it).visibility })
            .isEqualTo(if (expanded) View.VISIBLE else View.GONE)
    }

    /** @param fixture Owning case resources; the dialog must stay absent for the settle window. */
    private fun assertDialogHidden(fixture: Fixture) {
        Thread.sleep(PENDING_SETTLE_MS)
        fixture.onMain { activity ->
            assertThat(activity.isConfirmDialogShowing()).isFalse()
            assertThat(dialogOf(activity)).isNull()
            assertThat(pendingOf(fixture.coordinator)).isEmpty()
        }
    }

    /**
     * Polls the real request flag across MAIN barriers; MAIN itself is never blocked by the test.
     *
     * @param fixture Owning case resources.
     * @param request Exact queued request to observe.
     * @param boundMs Bounded polling window.
     * @param startedAt Elapsed-realtime receipt taken when the work under test was admitted.
     * @return Elapsed milliseconds from [startedAt] to the observed completion.
     */
    private fun awaitComplete(
        fixture: Fixture,
        request: ProtectionCloseRequest,
        boundMs: Long,
        startedAt: Long,
    ): Long {
        val deadline = startedAt + boundMs
        check(SystemClock.elapsedRealtime() < deadline) { "Completion deadline already elapsed" }
        var polls = 0
        var maxDispatchMs = 0L
        var maxReturnMs = 0L
        while (SystemClock.elapsedRealtime() < deadline) {
            val sentAt = SystemClock.elapsedRealtime()
            val (sampledAt, complete) = fixture.onMain { SystemClock.elapsedRealtime() to request.isComplete }
            val returnedAt = SystemClock.elapsedRealtime()
            polls++
            maxDispatchMs = maxOf(maxDispatchMs, sampledAt - sentAt)
            maxReturnMs = maxOf(maxReturnMs, returnedAt - sampledAt)
            if (complete) {
                Log.i(TAG, "timing=request-observation epoch=${request.epoch} polls=$polls " +
                    "sampled_ms=${sampledAt - startedAt} returned_ms=${returnedAt - startedAt} " +
                    "max_dispatch_ms=$maxDispatchMs max_return_ms=$maxReturnMs")
                return returnedAt - startedAt
            }
            Thread.sleep(POLL_MS)
        }
        Log.w(TAG, "timing=request-observation epoch=${request.epoch} deadline_elapsed=true " +
            "polls=$polls max_dispatch_ms=$maxDispatchMs max_return_ms=$maxReturnMs")
        assertThat(fixture.onMain { request.isComplete }).isTrue()
        return SystemClock.elapsedRealtime() - startedAt
    }

    /** Runs one MAIN task so writes from an earlier MAIN operation are visible to this test thread. */
    private fun mainBarrier() {
        val latch = CountDownLatch(1)
        check(Handler(Looper.getMainLooper()).post { latch.countDown() }) { "MAIN rejected the read barrier" }
        check(latch.await(BARRIER_TIMEOUT_MS, TimeUnit.MILLISECONDS)) { "MAIN read barrier timed out" }
    }

    /**
     * Builds one injected observation for the dormant controller.
     *
     * @param rootFact Injected local root observation only, never native or platform acceptance.
     * @param rootState Injected local lifetime observation, null when no handle was observed.
     */
    private fun terminal(rootFact: RootFact, rootState: HostRootLifetime.State?): State =
        State.Closed(INJECTED_EPOCH, Reason.STOPPED, Cleanup(rootFact = rootFact, rootState = rootState))

    /** @param state Injected observation; only the StateFlow reference is reflective, not lifecycle. */
    private fun publish(controller: GestureProtectionController, state: State) {
        stateFlowOf(controller).value = state
    }

    @Suppress("UNCHECKED_CAST")
    private fun stateFlowOf(controller: GestureProtectionController): MutableStateFlow<State> =
        field(GestureProtectionController::class.java, "mutableState").get(controller)
            as MutableStateFlow<State>

    private fun coordinatorOf(activity: PictureActivity): PictureGestureProtection =
        field(PictureActivity::class.java, "gestureProtection").get(activity) as PictureGestureProtection

    private fun controllerOf(coordinator: PictureGestureProtection): GestureProtectionController =
        field(PictureGestureProtection::class.java, "controller").get(coordinator) as GestureProtectionController

    private fun mainHandlerOf(coordinator: PictureGestureProtection): Handler =
        field(PictureGestureProtection::class.java, "mainHandler").get(coordinator) as Handler

    @Suppress("UNCHECKED_CAST")
    private fun pendingOf(coordinator: PictureGestureProtection): MutableSet<ProtectionCloseRequest> =
        field(PictureGestureProtection::class.java, "pendingCloseRequests").get(coordinator)
            as MutableSet<ProtectionCloseRequest>

    private fun hasActiveEpoch(controller: GestureProtectionController): Boolean =
        (field(GestureProtectionController::class.java, "current").get(controller) as AtomicReference<*>).get() != null

    private fun panelPendingOf(activity: PictureActivity): Boolean =
        field(PictureActivity::class.java, "isPanelOpenPending").getBoolean(activity)

    private fun confirmPendingOf(activity: PictureActivity): Boolean =
        field(PictureActivity::class.java, "isConfirmDialogPending").getBoolean(activity)

    private fun panelRootOf(activity: PictureActivity): View =
        field(PictureActivity::class.java, "controlPanelRoot").get(activity) as View

    private fun dialogOf(activity: PictureActivity): AlertDialog? =
        field(PictureActivity::class.java, "endConnectionDialog").get(activity) as? AlertDialog

    private fun field(owner: Class<*>, name: String): Field =
        owner.getDeclaredField(name).apply { isAccessible = true }

    companion object {
        private const val TAG = "ProtectionCloseActivityTest"
        private const val PREFS_NAME = "mirax_session"
        private const val KEY_PREVENT_GESTURE_EXIT = "prevent_gesture_exit"
        private const val MOCK_SESSION_EXTRA = "mirax_mock_session"

        /** Injected observation epoch; no real controller.start() ever creates it. */
        private const val INJECTED_EPOCH = 7L
        private const val CASE_TIMEOUT_MS = 30_000L
        private const val POLL_MS = 50L

        /** Above ProtectionCloseRequest.UI_WAIT_TIMEOUT_MS so completion can only be the real timer. */
        private const val TIMEOUT_WAIT_MS = 9_000L
        private const val TIMEOUT_LOWER_BOUND_MS = 3_000L
        private const val RELEASE_WAIT_MS = 5_000L
        private const val PENDING_SETTLE_MS = 500L
        private const val BARRIER_TIMEOUT_MS = 2_000L
    }
}
