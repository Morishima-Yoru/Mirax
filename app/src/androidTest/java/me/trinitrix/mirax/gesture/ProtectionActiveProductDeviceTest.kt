package me.trinitrix.mirax.gesture

import android.app.KeyguardManager
import android.content.Context
import android.content.DialogInterface
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.os.Looper
import android.os.Process
import android.os.SystemClock
import android.util.Log
import android.view.View
import androidx.test.core.app.ActivityScenario
import androidx.lifecycle.Lifecycle
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.google.common.truth.Truth.assertThat
import java.lang.reflect.Field
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import me.trinitrix.mirax.MiraxApp
import me.trinitrix.mirax.ui.projection.PictureActivity
import me.trinitrix.mirax.SessionHost
import me.trinitrix.mirax.SessionPreferences
import me.trinitrix.mirax.gesture.GestureLeaseUserService
import me.trinitrix.mirax.gesture.GestureProtectionController.Cleanup
import me.trinitrix.mirax.gesture.GestureProtectionController.Reason
import me.trinitrix.mirax.gesture.GestureProtectionController.State
import me.trinitrix.mirax.host.PrivilegeProbe
import me.trinitrix.mirax.session.ScreenPhase
import me.trinitrix.mirax.session.SessionAction
import me.trinitrix.mirax.session.WfdOwner
import org.junit.Test
import org.junit.runner.RunWith
import rikka.shizuku.Shizuku

/**
 * Real product-path proof that the Activity -> [PictureGestureProtection] -> controller MAIN path
 * reaches [PictureGestureProtectionGate.ProductState.Active] with a real Shizuku protection window
 * on device, then settles to a retired Closed on scenario close.
 *
 * The debug mock projection only supplies the panel/dialog UI; it is not input, Windows, edge, or
 * touch proof. The controller start, attach, readiness and close are all production behavior: this
 * test never injects controller state, never touches UiAutomation/input injection/root/privilege,
 * and never edits production checks. If Active is unreachable the case fails with the exact
 * observed product/controller sequence and the gate inputs so the failing derive predicate is named.
 */
@RunWith(AndroidJUnit4::class)
class ProtectionActiveProductDeviceTest {

    /** One launched mock projection with the real coordinator/controller wired by the Activity. */
    private class Fixture(
        private val scenario: ActivityScenario<PictureActivity>,
        val activity: PictureActivity,
        val coordinator: PictureGestureProtection,
        val controller: GestureProtectionController,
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
    }

    /** One consistent MAIN sample of the product/coordinator/controller inputs to the gate. */
    private data class GateSample(
        val elapsedMs: Long,
        val signature: String,
        val controller: State,
        val deliverEpoch: Long?,
        val inputReady: Boolean,
        val entryReady: Boolean,
        val panelExpanded: Boolean,
        val confirmShowing: Boolean,
        val entryReachable: Boolean,
        val fullscreenHost: Boolean,
        val wantProtection: Boolean,
        val resumedForeground: Boolean,
    )

    /**
     * Drives the real path with the preference ON: polls for signature=active with Attached +
     * effectiveDeadlineMs on the same epoch, then proves the same epoch retires Closed with
     * rootState=CLOSED, pending empty and managedRetirementProven after scenario close.
     */
    @Test(timeout = CASE_TIMEOUT_MS)
    fun productPathReachesActiveThenSettlesClosed() {
        check(Looper.myLooper() !== Looper.getMainLooper()) { "Test must run off H MAIN" }
        val initialUid = Process.myUid()
        check(initialUid >= 10_000) { "Ordinary App UID >= 10000 required, was $initialUid" }
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val session = MiraxApp.instance.session
        val initialSnapshot = session.snapshot()
        val initialSettings = session.exportSettings()
        check(PictureActivity.current() == null) { "PictureActivity must not run before active-product" }
        check(!initialSnapshot.showPicture) { "showPicture must be false before active-product" }
        // PGE transport selection keys off the Shizuku grant, not the WFD owner, and a spawned
        // HELPER gesture W is isolated from the beacon; only a parallel Shizuku WFD owner is
        // excluded. NONE and HELPER are both idle-acceptable provided phase/advertising agree.
        check(initialSnapshot.wfdOwner != WfdOwner.SHIZUKU) {
            "WFD owner must not be Shizuku before active-product, owner=${initialSnapshot.wfdOwner}"
        }
        check(!initialSnapshot.advertisingEnabled) { "Advertising must be off before active-product" }
        check(initialSnapshot.phase == ScreenPhase.FROZEN) {
            "Ownerless idle phase must be FROZEN before active-product, phase=${initialSnapshot.phase}"
        }
        check(initialSnapshot.effects.isEmpty()) {
            "Queued session effects must be empty before active-product, effects=${initialSnapshot.effects}"
        }
        check((context.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0) {
            "Debug build required for the mock projection activity"
        }
        val keyguard = checkNotNull(context.getSystemService(KeyguardManager::class.java)) {
            "KeyguardManager unavailable"
        }
        check(!keyguard.isKeyguardLocked) { "Device must be unlocked before active-product" }
        // Real attach needs a live privileged watchdog source; never grants, only reads the preflight.
        requirePrivilegedWatchdogSource()
        logPrivilegedWatchdogSource()

        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val hadKey = prefs.contains(KEY_PREVENT_GESTURE_EXIT)
        val originalValue = if (hadKey) prefs.getBoolean(KEY_PREVENT_GESTURE_EXIT, false) else null
        val originalRequested = initialSnapshot.preventGestureExit
        check(originalRequested == (originalValue ?: false)) {
            "Stored preference and session snapshot disagree before active-product"
        }

        var scenario: ActivityScenario<PictureActivity>? = null
        var fixture: Fixture? = null
        var activeEpoch = 0L
        var activeDeadlineMs = 0L
        var bodyError: Throwable? = null
        try {
            // A wrong key would also read false, so prove the key round-trips before forcing it on.
            check(prefs.edit().putBoolean(KEY_PREVENT_GESTURE_EXIT, false).commit()) {
                "Failed to write the probe preference value"
            }
            assertThat(SessionPreferences.load(context).preventGestureExit).isFalse()
            check(prefs.edit().putBoolean(KEY_PREVENT_GESTURE_EXIT, true).commit()) {
                "Failed to force the preference on before launch"
            }
            instrumentation.runOnMainSync { SessionHost.setPreventGestureExit(context, true) }
            assertThat(session.snapshot().preventGestureExit).isTrue()
            assertThat(SessionPreferences.load(context).preventGestureExit).isTrue()

            val intent = Intent(context, PictureActivity::class.java).putExtra(MOCK_SESSION_EXTRA, true)
            val owned = ActivityScenario.launch<PictureActivity>(intent)
            scenario = owned
            lateinit var activity: PictureActivity
            owned.onActivity { activity = it }
            val coordinator = coordinatorOf(activity)
            val controller = controllerOf(coordinator)
            val opened = Fixture(owned, activity, coordinator, controller)
            fixture = opened

            // The debug mock starts with the panel expanded; collapse it through the existing path.
            owned.onActivity { it.onBackPressedDispatcher.onBackPressed() }
            awaitCollapsed(opened)
            opened.onMain { current ->
                assertThat(current.currentSnapshot().controlPanelExpanded).isFalse()
                assertThat(panelRootOf(current).visibility).isNotEqualTo(View.VISIBLE)
                assertThat(current.isConfirmDialogShowing()).isFalse()
                assertThat(current.currentSnapshot().showPicture).isTrue()
            }

            val launchedAt = SystemClock.elapsedRealtime()
            val gateTrace = awaitActive(opened, launchedAt)
            val active = gateTrace.last()
            val attached = active.controller as? State.Attached
                ?: throw AssertionError("Active without Attached: ${describeTrace(gateTrace)}")
            activeEpoch = attached.epoch
            activeDeadlineMs = attached.effectiveDeadlineMs
            check(activeEpoch > 0L) { "Active epoch must be a real started epoch, was $activeEpoch" }
            check(active.deliverEpoch == activeEpoch) {
                "Deliver epoch ${active.deliverEpoch} diverged from Attached epoch $activeEpoch"
            }
            check(activeDeadlineMs > 0L) { "Attached deadline must be a real lease, was $activeDeadlineMs" }
            Log.i(TAG, "active epoch=$activeEpoch effectiveDeadlineMs=$activeDeadlineMs " +
                "elapsedMs=${active.elapsedMs} samples=${gateTrace.size}")

            // Close through the ordinary framework lifecycle; release runs on MAIN in onDestroy.
            opened.closeScenario()
            mainBarrier()
            val terminal = awaitTerminal(controller, activeEpoch)
            val cleanup = cleanupOf(terminal)
                ?: throw AssertionError("Terminal epoch $activeEpoch lost its cleanup: $terminal")
            check(terminal is State.Closed) { "Same-epoch terminal must be Closed, was $terminal" }
            check(cleanup.rootState == HostRootLifetime.State.CLOSED) {
                "Same-epoch root must be CLOSED, was $terminal"
            }
            check(cleanup.pending.isEmpty()) { "Same-epoch pending must drain, was $terminal" }
            check(cleanup.managedRetirementProven) { "Same-epoch managed retirement unproven: $terminal" }
            check(pendingOf(coordinator).isEmpty()) {
                "Coordinator pending must drain, pending=${pendingOf(coordinator)}"
            }
            Log.i(TAG, "settled epoch=$activeEpoch state=$terminal elapsedMs=${SystemClock.elapsedRealtime()}")
        } catch (error: Throwable) {
            bodyError = error
            throw error
        } finally {
            val cleanupErrors = ArrayList<Throwable>()
            fun cleanup(label: String, action: () -> Unit) {
                try {
                    action()
                } catch (error: Throwable) {
                    Log.e(TAG, "case=active-product cleanup=$label failed", error)
                    cleanupErrors.add(error)
                }
            }

            cleanup("scenario close") {
                val owned = fixture
                if (owned != null) owned.closeScenario() else scenario?.close()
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
     * Foreground loss releases epoch1 through the ordinary pause path (ADR-0007 release clause).
     *
     * Real Active (signature=active + Attached + matching deliverEpoch) first, then
     * STARTED runs real onPause so production PictureGestureProtection.onPaused is the
     * release path. It must retire epoch1 to same-epoch terminal Closed with
     * rootState=CLOSED, coordinator pending empty, and a non-Active ProductState.
     * On a device without overlay permission, the same foreground leave also triggers
     * production onUserLeaveHint -> leftProjectionToHome -> projection end
     * (showPicture=false, Activity finishing); ADR-0007 requires only the release, not
     * keeping projection alive without overlay. In-projection re-admission to a newer
     * epoch is proven separately by panelOpenCollapseReAdmitsAndConfirmDisconnectExits.
     * Names the failing derive predicate on failure; no state is injected and no
     * UiAutomation/input/permission change is used.
     */
    @Test(timeout = CASE_TIMEOUT_MS)
    fun foregroundLossReleasesProtection() {
        check(Looper.myLooper() !== Looper.getMainLooper()) { "Test must run off H MAIN" }
        val initialUid = Process.myUid()
        check(initialUid >= 10_000) { "Ordinary App UID >= 10000 required, was $initialUid" }
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val session = MiraxApp.instance.session
        val initialSnapshot = session.snapshot()
        val initialSettings = session.exportSettings()
        check(PictureActivity.current() == null) { "PictureActivity must not run before active-product" }
        check(!initialSnapshot.showPicture) { "showPicture must be false before active-product" }
        // Same as productPathReachesActiveThenSettlesClosed: tolerates HELPER, excludes Shizuku.
        check(initialSnapshot.wfdOwner != WfdOwner.SHIZUKU) {
            "WFD owner must not be Shizuku before active-product, owner=${initialSnapshot.wfdOwner}"
        }
        check(!initialSnapshot.advertisingEnabled) { "Advertising must be off before active-product" }
        check(initialSnapshot.phase == ScreenPhase.FROZEN) {
            "Ownerless idle phase must be FROZEN before active-product, phase=${initialSnapshot.phase}"
        }
        check(initialSnapshot.effects.isEmpty()) {
            "Queued session effects must be empty before active-product, effects=${initialSnapshot.effects}"
        }
        check((context.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0) {
            "Debug build required for the mock projection activity"
        }
        val keyguard = checkNotNull(context.getSystemService(KeyguardManager::class.java)) {
            "KeyguardManager unavailable"
        }
        check(!keyguard.isKeyguardLocked) { "Device must be unlocked before active-product" }
        // Real attach needs a live privileged watchdog source; never grants, only reads the preflight.
        requirePrivilegedWatchdogSource()
        logPrivilegedWatchdogSource()

        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val hadKey = prefs.contains(KEY_PREVENT_GESTURE_EXIT)
        val originalValue = if (hadKey) prefs.getBoolean(KEY_PREVENT_GESTURE_EXIT, false) else null
        val originalRequested = initialSnapshot.preventGestureExit
        check(originalRequested == (originalValue ?: false)) {
            "Stored preference and session snapshot disagree before active-product"
        }

        var scenario: ActivityScenario<PictureActivity>? = null
        var fixture: Fixture? = null
        var bodyError: Throwable? = null
        try {
            // A wrong key would also read false, so prove the key round-trips before forcing it on.
            check(prefs.edit().putBoolean(KEY_PREVENT_GESTURE_EXIT, false).commit()) {
                "Failed to write the probe preference value"
            }
            assertThat(SessionPreferences.load(context).preventGestureExit).isFalse()
            check(prefs.edit().putBoolean(KEY_PREVENT_GESTURE_EXIT, true).commit()) {
                "Failed to force the preference on before launch"
            }
            instrumentation.runOnMainSync { SessionHost.setPreventGestureExit(context, true) }
            assertThat(session.snapshot().preventGestureExit).isTrue()
            assertThat(SessionPreferences.load(context).preventGestureExit).isTrue()

            val intent = Intent(context, PictureActivity::class.java).putExtra(MOCK_SESSION_EXTRA, true)
            val owned = ActivityScenario.launch<PictureActivity>(intent)
            scenario = owned
            lateinit var activity: PictureActivity
            owned.onActivity { activity = it }
            val coordinator = coordinatorOf(activity)
            val controller = controllerOf(coordinator)
            val opened = Fixture(owned, activity, coordinator, controller)
            fixture = opened

            // The debug mock starts with the panel expanded; collapse it through the existing path.
            owned.onActivity { it.onBackPressedDispatcher.onBackPressed() }
            awaitCollapsed(opened)
            opened.onMain { current ->
                assertThat(current.currentSnapshot().controlPanelExpanded).isFalse()
                assertThat(panelRootOf(current).visibility).isNotEqualTo(View.VISIBLE)
                assertThat(current.isConfirmDialogShowing()).isFalse()
                assertThat(current.currentSnapshot().showPicture).isTrue()
            }

            val launchedAt = SystemClock.elapsedRealtime()
            val activeTrace = awaitActive(opened, launchedAt)
            val active1 = activeTrace.last()
            val attached1 = active1.controller as? State.Attached
                ?: throw AssertionError("Active without Attached: ${describeTrace(activeTrace)}")
            val epoch1 = attached1.epoch
            val deadline1 = attached1.effectiveDeadlineMs
            check(epoch1 > 0L) { "Active epoch must be a real started epoch, was $epoch1" }
            check(active1.deliverEpoch == epoch1) {
                "Deliver epoch ${active1.deliverEpoch} diverged from Attached epoch $epoch1"
            }
            check(deadline1 > 0L) { "Attached deadline must be a real lease, was $deadline1" }
            Log.i(TAG, "case=lifecycle active1 epoch=$epoch1 effectiveDeadlineMs=$deadline1 " +
                "elapsedMs=${active1.elapsedMs} samples=${activeTrace.size}")

            // Ordinary pause loss: STARTED runs real onPause, and production
            // PictureGestureProtection.onPaused is the release path. This is the ADR-0007
            // foreground-loss release; it must retire the same epoch, not start a new one.
            // On a device without overlay permission the same leave also ends the
            // projection by product design (onUserLeaveHint -> leftProjectionToHome),
            // so this case asserts release + projection end, never re-admit here.
            owned.moveToState(Lifecycle.State.STARTED)
            mainBarrier()
            val releaseTrace = awaitRelease(opened, epoch1)
            val released = releaseTrace.last()
            val terminal1 = released.controller as? State.Closed
                ?: throw AssertionError("epoch $epoch1 lost foreground but never settled: " +
                    "${describeReleaseTrace(releaseTrace)} typed=${released.typed}")
            val cleanup1 = terminal1.cleanup
            check(terminal1.reason == Reason.STOPPED) {
                "epoch $epoch1 release must be an ordinary STOPPED, was $terminal1"
            }
            check(cleanup1.rootState == HostRootLifetime.State.CLOSED) {
                "epoch $epoch1 root must be CLOSED, was $terminal1"
            }
            check(cleanup1.pending.isEmpty()) { "epoch $epoch1 pending must drain, was $terminal1" }
            check(cleanup1.managedRetirementProven) {
                "epoch $epoch1 managed retirement unproven: $terminal1"
            }
            check(pendingOf(coordinator).isEmpty()) {
                "Coordinator pending must drain, pending=${pendingOf(coordinator)}"
            }
            check(released.typed !is PictureGestureProtectionGate.ProductState.Active) {
                "ProductState must leave Active after foreground loss, typed=${released.typed}"
            }
            Log.i(TAG, "case=lifecycle released epoch=$epoch1 state=$terminal1 typed=${released.typed} " +
                "elapsedMs=${released.elapsedMs} samples=${releaseTrace.size}")

            // Product design on an overlay-less device: the foreground leave ends the
            // projection through onUserLeaveHint -> leftProjectionToHome. Poll bounded
            // for that exact outcome; never touch the already-finishing Activity again.
            awaitPictureCleared()
        } catch (error: Throwable) {
            bodyError = error
            throw error
        } finally {
            val cleanupErrors = ArrayList<Throwable>()
            fun cleanup(label: String, action: () -> Unit) {
                try {
                    action()
                } catch (error: Throwable) {
                    Log.e(TAG, "case=lifecycle cleanup=$label failed", error)
                    cleanupErrors.add(error)
                }
            }

            cleanup("scenario close") {
                val owned = fixture
                if (owned != null) owned.closeScenario() else scenario?.close()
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
     * Polls one consistent MAIN sample until the lost-foreground epoch retires terminal.
     *
     * One sample reads the typed product state with the controller state so the exit
     * predicate names exactly which production check released protection.
     *
     * @param fixture Owning case resources.
     * @param epoch Real Attached epoch proven Active before the ordinary lifecycle loss.
     * @return Full observed release sequence ending in the terminal sample.
     */
    private fun awaitRelease(fixture: Fixture, epoch: Long): List<ReleaseSample> {
        val deadline = SystemClock.elapsedRealtime() + RELEASE_WAIT_MS
        check(SystemClock.elapsedRealtime() < deadline) { "Release deadline already elapsed" }
        val trace = ArrayList<ReleaseSample>()
        var lastLogged = ""
        while (SystemClock.elapsedRealtime() < deadline) {
            val sample = fixture.onMain { current ->
                ReleaseSample(
                    elapsedMs = SystemClock.elapsedRealtime(),
                    controller = fixture.controller.state.value,
                    typed = current.gestureProtectionState(),
                )
            }
            if (trace.size < TRACE_CAP) trace.add(sample)
            val line = "t=${sample.elapsedMs} ctrl=${sample.controller} typed=${sample.typed}"
            if (line != lastLogged) {
                lastLogged = line
                Log.i(TAG, "release $line")
            }
            val state = sample.controller
            if (state.epoch == epoch && (state is State.Closed || state is State.Unavailable) &&
                sample.typed !is PictureGestureProtectionGate.ProductState.Active &&
                isCleanupSettled(state)
            ) {
                return trace
            }
            Thread.sleep(POLL_MS)
        }
        throw AssertionError("Epoch $epoch never released after foreground loss within " +
            "${RELEASE_WAIT_MS}ms: ${describeReleaseTrace(trace)}")
    }

    /**
     * Polls one consistent MAIN sample until a strictly newer epoch reaches Active.
     *
     * @param fixture Owning case resources.
     * @param startedAt Elapsed-realtime receipt taken after RESUMED.
     * @param releasedEpoch Exact epoch retired by the foreground loss; re-admit must exceed it.
     * @param pollMs Polling interval in ms; use [FAST_POLL_MS] to reduce quantization error.
     * @return Full observed re-admit sequence ending in the Active sample.
     */
    private fun awaitReAdmit(
        fixture: Fixture,
        startedAt: Long,
        releasedEpoch: Long,
        pollMs: Long = POLL_MS,
    ): List<GateSample> {
        val deadline = startedAt + ACTIVE_WAIT_MS
        check(SystemClock.elapsedRealtime() < deadline) { "Re-admit deadline already elapsed" }
        val trace = ArrayList<GateSample>()
        var lastLogged = ""
        while (SystemClock.elapsedRealtime() < deadline) {
            val sample = fixture.onMain { current ->
                GateSample(
                    elapsedMs = SystemClock.elapsedRealtime(),
                    signature = fixture.coordinator.statusSignature(),
                    controller = fixture.controller.state.value,
                    deliverEpoch = field(PictureGestureProtection::class.java, "deliverEpoch")
                        .get(fixture.coordinator) as? Long,
                    inputReady = field(PictureGestureProtection::class.java, "inputReady")
                        .getBoolean(fixture.coordinator),
                    entryReady = field(PictureGestureProtection::class.java, "entryReady")
                        .getBoolean(fixture.coordinator),
                    panelExpanded = current.currentSnapshot().controlPanelExpanded,
                    confirmShowing = current.isConfirmDialogShowing(),
                    entryReachable = current.isProtectionEntryReachable(),
                    fullscreenHost = current.hasProtectionFullscreenHost(),
                    wantProtection = current.currentSnapshot().preventGestureExit &&
                        current.currentSnapshot().showPicture,
                    resumedForeground = !current.isFinishing && !current.isDestroyed &&
                        PictureActivity.current() === current,
                )
            }
            if (trace.size < TRACE_CAP) trace.add(sample)
            val line = "t=${sample.elapsedMs} sig=${sample.signature} ctrl=${sample.controller} " +
                "deliver=${sample.deliverEpoch} in=${sample.inputReady} entry=${sample.entryReady} " +
                "panel=${sample.panelExpanded} confirm=${sample.confirmShowing} " +
                "reach=${sample.entryReachable} full=${sample.fullscreenHost} want=${sample.wantProtection} " +
                "fg=${sample.resumedForeground}"
            if (line != lastLogged) {
                lastLogged = line
                Log.i(TAG, "readmit $line")
            }
            val attached = sample.controller as? State.Attached
            if (sample.signature == "active" && attached != null && attached.epoch > releasedEpoch &&
                attached.epoch == sample.deliverEpoch
            ) {
                val typed = fixture.onMain { it.gestureProtectionState() }
                check(typed is PictureGestureProtectionGate.ProductState.Active) {
                    "Signature active but typed state diverged: $typed trace=${describeTrace(trace)}"
                }
                return trace
            }
            Thread.sleep(pollMs)
        }
        throw AssertionError("Re-admit past epoch $releasedEpoch unreachable within " +
            "${ACTIVE_WAIT_MS}ms: ${describeTrace(trace)}")
    }

    /** One consistent MAIN sample of the released controller and typed product state. */
    private data class ReleaseSample(
        val elapsedMs: Long,
        val controller: State,
        val typed: PictureGestureProtectionGate.ProductState,
    )

    /** @param trace Observed release samples; renders the bounded evidence for logs and failures. */
    private fun describeReleaseTrace(trace: List<ReleaseSample>): String =
        trace.joinToString(" | ") { "t=${it.elapsedMs} ctrl=${it.controller} typed=${it.typed}" }

    /**
     * Polls the session snapshot until the overlay-less foreground leave ends the picture.
     *
     * Reads only the process session, never the already-finishing Activity.
     */
    private fun awaitPictureCleared() {
        val deadline = SystemClock.elapsedRealtime() + DISCONNECT_WAIT_MS
        check(SystemClock.elapsedRealtime() < deadline) { "Picture-clear deadline already elapsed" }
        var lastLogged = ""
        while (SystemClock.elapsedRealtime() < deadline) {
            val sample = MiraxApp.instance.session.snapshot()
            val line = "showPicture=${sample.showPicture} phase=${sample.phase} effects=${sample.effects}"
            if (line != lastLogged) {
                lastLogged = line
                Log.i(TAG, "foreground-exit $line")
            }
            if (!sample.showPicture) return
            Thread.sleep(POLL_MS)
        }
        val end = MiraxApp.instance.session.snapshot()
        throw AssertionError("Picture never cleared after foreground loss within " +
            "${DISCONNECT_WAIT_MS}ms: showPicture=${end.showPicture} phase=${end.phase} effects=${end.effects}")
    }

    /**
     * Real App controls from Active: floating handle opens the panel with epoch1 proven
     * released, collapsing the panel re-admits epoch2 to Active, and the protected end
     * button plus dialog confirm disconnect exits the projection.
     *
     * Every drive is the production path: real performClick on the floating handle and
     * the panel end button, real back-press collapse, real dialog positive-button click.
     * No UiAutomation, no input injection, no permission change. Any unreachable gate
     * fails with the exact observed sequence so the failing derive predicate is named.
     */
    @Test(timeout = CASE_TIMEOUT_MS)
    fun panelOpenCollapseReAdmitsAndConfirmDisconnectExits() {
        check(Looper.myLooper() !== Looper.getMainLooper()) { "Test must run off H MAIN" }
        val initialUid = Process.myUid()
        check(initialUid >= 10_000) { "Ordinary App UID >= 10000 required, was $initialUid" }
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val session = MiraxApp.instance.session
        val initialSnapshot = session.snapshot()
        val initialSettings = session.exportSettings()
        check(PictureActivity.current() == null) { "PictureActivity must not run before active-product" }
        check(!initialSnapshot.showPicture) { "showPicture must be false before active-product" }
        // Same as productPathReachesActiveThenSettlesClosed: tolerates HELPER, excludes Shizuku.
        check(initialSnapshot.wfdOwner != WfdOwner.SHIZUKU) {
            "WFD owner must not be Shizuku before active-product, owner=${initialSnapshot.wfdOwner}"
        }
        check(!initialSnapshot.advertisingEnabled) { "Advertising must be off before active-product" }
        check(initialSnapshot.phase == ScreenPhase.FROZEN) {
            "Ownerless idle phase must be FROZEN before active-product, phase=${initialSnapshot.phase}"
        }
        check(initialSnapshot.effects.isEmpty()) {
            "Queued session effects must be empty before active-product, effects=${initialSnapshot.effects}"
        }
        check((context.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0) {
            "Debug build required for the mock projection activity"
        }
        val keyguard = checkNotNull(context.getSystemService(KeyguardManager::class.java)) {
            "KeyguardManager unavailable"
        }
        check(!keyguard.isKeyguardLocked) { "Device must be unlocked before active-product" }
        // Real attach needs a live privileged watchdog source; never grants, only reads the preflight.
        requirePrivilegedWatchdogSource()
        logPrivilegedWatchdogSource()

        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val hadKey = prefs.contains(KEY_PREVENT_GESTURE_EXIT)
        val originalValue = if (hadKey) prefs.getBoolean(KEY_PREVENT_GESTURE_EXIT, false) else null
        val originalRequested = initialSnapshot.preventGestureExit
        check(originalRequested == (originalValue ?: false)) {
            "Stored preference and session snapshot disagree before active-product"
        }

        var scenario: ActivityScenario<PictureActivity>? = null
        var fixture: Fixture? = null
        var bodyError: Throwable? = null
        try {
            // A wrong key would also read false, so prove the key round-trips before forcing it on.
            check(prefs.edit().putBoolean(KEY_PREVENT_GESTURE_EXIT, false).commit()) {
                "Failed to write the probe preference value"
            }
            assertThat(SessionPreferences.load(context).preventGestureExit).isFalse()
            check(prefs.edit().putBoolean(KEY_PREVENT_GESTURE_EXIT, true).commit()) {
                "Failed to force the preference on before launch"
            }
            instrumentation.runOnMainSync { SessionHost.setPreventGestureExit(context, true) }
            assertThat(session.snapshot().preventGestureExit).isTrue()
            assertThat(SessionPreferences.load(context).preventGestureExit).isTrue()

            val intent = Intent(context, PictureActivity::class.java).putExtra(MOCK_SESSION_EXTRA, true)
            val owned = ActivityScenario.launch<PictureActivity>(intent)
            scenario = owned
            lateinit var activity: PictureActivity
            owned.onActivity { activity = it }
            val coordinator = coordinatorOf(activity)
            val controller = controllerOf(coordinator)
            val opened = Fixture(owned, activity, coordinator, controller)
            fixture = opened

            // The debug mock starts with the panel expanded; collapse it through the existing path.
            owned.onActivity { it.onBackPressedDispatcher.onBackPressed() }
            awaitCollapsed(opened)
            opened.onMain { current ->
                assertThat(current.currentSnapshot().controlPanelExpanded).isFalse()
                assertThat(panelRootOf(current).visibility).isNotEqualTo(View.VISIBLE)
                assertThat(current.isConfirmDialogShowing()).isFalse()
                assertThat(current.currentSnapshot().showPicture).isTrue()
            }

            val launchedAt = SystemClock.elapsedRealtime()
            val activeTrace1 = awaitActive(opened, launchedAt)
            val active1 = activeTrace1.last()
            val attached1 = active1.controller as? State.Attached
                ?: throw AssertionError("Active without Attached: ${describeTrace(activeTrace1)}")
            val epoch1 = attached1.epoch
            val deadline1 = attached1.effectiveDeadlineMs
            check(epoch1 > 0L) { "Active epoch must be a real started epoch, was $epoch1" }
            check(active1.deliverEpoch == epoch1) {
                "Deliver epoch ${active1.deliverEpoch} diverged from Attached epoch $epoch1"
            }
            check(deadline1 > 0L) { "Attached deadline must be a real lease, was $deadline1" }
            Log.i(TAG, "case=controls active1 epoch=$epoch1 effectiveDeadlineMs=$deadline1 " +
                "elapsedMs=${active1.elapsedMs} samples=${activeTrace1.size}")

            // Real floating-handle open: performClick runs the production openControlPanel
            // path, and the panel may render only after epoch1 root input retires.
            opened.onMain { current ->
                val handle = controlButtonOf(current)
                check(handle.isShown && handle.isEnabled) {
                    "Floating handle must be shown and enabled, shown=${handle.isShown} enabled=${handle.isEnabled}"
                }
                check(handle.performClick()) { "Floating handle click was not handled" }
            }
            val panelTrace1 = awaitPanelOpen(opened, epoch1)
            val panel1 = panelTrace1.last()
            assertPanelRelease(panel1, epoch1, "panel open")
            Log.i(TAG, "case=controls panel1 epoch=$epoch1 state=${panel1.controller} typed=${panel1.typed} " +
                "elapsedMs=${panel1.elapsedMs} samples=${panelTrace1.size}")

            // Real back-press collapse; panel collapse re-admits a newer epoch to Active.
            owned.onActivity { it.onBackPressedDispatcher.onBackPressed() }
            awaitCollapsed(opened)
            val readmitAt = SystemClock.elapsedRealtime()
            val readmitTrace = awaitReAdmit(opened, readmitAt, epoch1)
            val active2 = readmitTrace.last()
            val attached2 = active2.controller as? State.Attached
                ?: throw AssertionError("Re-admit without Attached: ${describeTrace(readmitTrace)}")
            val epoch2 = attached2.epoch
            val deadline2 = attached2.effectiveDeadlineMs
            check(epoch2 > epoch1) {
                "Re-admit epoch $epoch2 must be newer than panel-released epoch $epoch1: " +
                    describeTrace(readmitTrace)
            }
            check(active2.deliverEpoch == epoch2) {
                "Deliver epoch ${active2.deliverEpoch} diverged from re-admitted epoch $epoch2"
            }
            check(deadline2 > 0L) { "Re-admitted deadline must be a real lease, was $deadline2" }
            opened.onMain { current ->
                check(!isProtectionWaitingOf(current)) { "Waiting cover must clear once Active" }
            }
            Log.i(TAG, "case=controls active2 epoch=$epoch2 effectiveDeadlineMs=$deadline2 " +
                "elapsedMs=${active2.elapsedMs} samples=${readmitTrace.size}")

            // Protected confirm disconnect: handle opens the panel with epoch2 released,
            // the panel end button requests the real confirm dialog, and the positive
            // button confirms the real disconnect that exits the projection.
            opened.onMain { current ->
                val handle = controlButtonOf(current)
                check(handle.isShown && handle.isEnabled) {
                    "Floating handle must be shown and enabled, shown=${handle.isShown} enabled=${handle.isEnabled}"
                }
                check(handle.performClick()) { "Floating handle click was not handled" }
            }
            val panelTrace2 = awaitPanelOpen(opened, epoch2)
            val panel2 = panelTrace2.last()
            assertPanelRelease(panel2, epoch2, "confirm panel open")
            Log.i(TAG, "case=controls panel2 epoch=$epoch2 state=${panel2.controller} typed=${panel2.typed} " +
                "elapsedMs=${panel2.elapsedMs} samples=${panelTrace2.size}")
            opened.onMain { current ->
                val end = controlPanelEndButtonOf(current)
                check(end.isShown && end.isEnabled) {
                    "Panel end button must be shown and enabled, shown=${end.isShown} enabled=${end.isEnabled}"
                }
                check(end.performClick()) { "Panel end button click was not handled" }
            }
            awaitDialogShown(opened)
            opened.onMain { current ->
                check(current.gestureProtectionState() is PictureGestureProtectionGate.ProductState.Paused) {
                    "ProductState must be Paused while the confirm dialog shows, typed=${current.gestureProtectionState()}"
                }
                check(coordinator.controlsReleased()) { "Controls must be released before confirm" }
                val dialog = dialogOf(current)
                    ?: throw AssertionError("Confirm dialog missing after it showed")
                val positive = checkNotNull(dialog.getButton(DialogInterface.BUTTON_POSITIVE)) {
                    "Confirm dialog has no positive button"
                }
                check(positive.performClick()) { "Confirm positive button click was not handled" }
            }
            awaitDisconnectExit(opened)
            opened.onMain { current ->
                check(!session.snapshot().showPicture) { "Disconnect must clear showPicture" }
                check(current.isFinishing || current.isDestroyed || PictureActivity.current() == null) {
                    "Disconnect must finish the projection Activity"
                }
            }
            Log.i(TAG, "case=controls disconnected epoch=$epoch2 elapsedMs=${SystemClock.elapsedRealtime()}")
        } catch (error: Throwable) {
            bodyError = error
            throw error
        } finally {
            val cleanupErrors = ArrayList<Throwable>()
            fun cleanup(label: String, action: () -> Unit) {
                try {
                    action()
                } catch (error: Throwable) {
                    Log.e(TAG, "case=controls cleanup=$label failed", error)
                    cleanupErrors.add(error)
                }
            }

            cleanup("scenario close") {
                val owned = fixture
                if (owned != null) owned.closeScenario() else scenario?.close()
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
     * Standby prewarm recovers panel collapse within half a second (option B acceptance).
     *
     * Dwell collapse (>= 3s), quick collapse (< 1s) and cancel-dialog collapse each
     * re-admit a newer epoch to Active within 500ms via the adopted standby pair;
     * scenario close clears the standby. All drives are the production path.
     */
    @Test(timeout = CASE_TIMEOUT_MS)
    fun standbyPrewarmRecoversPanelCollapseUnderHalfSecond() {
        check(Looper.myLooper() !== Looper.getMainLooper()) { "Test must run off H MAIN" }
        val initialUid = Process.myUid()
        check(initialUid >= 10_000) { "Ordinary App UID >= 10000 required, was $initialUid" }
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val session = MiraxApp.instance.session
        val initialSnapshot = session.snapshot()
        val initialSettings = session.exportSettings()
        check(PictureActivity.current() == null) { "PictureActivity must not run before active-product" }
        check(!initialSnapshot.showPicture) { "showPicture must be false before active-product" }
        // Same as productPathReachesActiveThenSettlesClosed: tolerates HELPER, excludes Shizuku.
        check(initialSnapshot.wfdOwner != WfdOwner.SHIZUKU) {
            "WFD owner must not be Shizuku before active-product, owner=${initialSnapshot.wfdOwner}"
        }
        check(!initialSnapshot.advertisingEnabled) { "Advertising must be off before active-product" }
        check(initialSnapshot.phase == ScreenPhase.FROZEN) {
            "Ownerless idle phase must be FROZEN before active-product, phase=${initialSnapshot.phase}"
        }
        check(initialSnapshot.effects.isEmpty()) {
            "Queued session effects must be empty before active-product, effects=${initialSnapshot.effects}"
        }
        check((context.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0) {
            "Debug build required for the mock projection activity"
        }
        val keyguard = checkNotNull(context.getSystemService(KeyguardManager::class.java)) {
            "KeyguardManager unavailable"
        }
        check(!keyguard.isKeyguardLocked) { "Device must be unlocked before active-product" }
        // Real attach needs a live privileged watchdog source; never grants, only reads the preflight.
        requirePrivilegedWatchdogSource()
        logPrivilegedWatchdogSource()

        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val hadKey = prefs.contains(KEY_PREVENT_GESTURE_EXIT)
        val originalValue = if (hadKey) prefs.getBoolean(KEY_PREVENT_GESTURE_EXIT, false) else null
        val originalRequested = initialSnapshot.preventGestureExit
        check(originalRequested == (originalValue ?: false)) {
            "Stored preference and session snapshot disagree before active-product"
        }

        var scenario: ActivityScenario<PictureActivity>? = null
        var fixture: Fixture? = null
        var bodyError: Throwable? = null
        try {
            check(prefs.edit().putBoolean(KEY_PREVENT_GESTURE_EXIT, false).commit()) {
                "Failed to write the probe preference value"
            }
            assertThat(SessionPreferences.load(context).preventGestureExit).isFalse()
            check(prefs.edit().putBoolean(KEY_PREVENT_GESTURE_EXIT, true).commit()) {
                "Failed to force the preference on before launch"
            }
            instrumentation.runOnMainSync { SessionHost.setPreventGestureExit(context, true) }
            assertThat(session.snapshot().preventGestureExit).isTrue()
            assertThat(SessionPreferences.load(context).preventGestureExit).isTrue()

            val intent = Intent(context, PictureActivity::class.java).putExtra(MOCK_SESSION_EXTRA, true)
            val owned = ActivityScenario.launch<PictureActivity>(intent)
            scenario = owned
            lateinit var activity: PictureActivity
            owned.onActivity { activity = it }
            val coordinator = coordinatorOf(activity)
            val controller = controllerOf(coordinator)
            val opened = Fixture(owned, activity, coordinator, controller)
            fixture = opened

            owned.onActivity { it.onBackPressedDispatcher.onBackPressed() }
            awaitCollapsed(opened)
            opened.onMain { current ->
                assertThat(current.currentSnapshot().controlPanelExpanded).isFalse()
                assertThat(panelRootOf(current).visibility).isNotEqualTo(View.VISIBLE)
                assertThat(current.isConfirmDialogShowing()).isFalse()
                assertThat(current.currentSnapshot().showPicture).isTrue()
            }

            // Stage A: first Active plus standby ready.
            val launchedAt = SystemClock.elapsedRealtime()
            val activeTrace1 = awaitActive(opened, launchedAt)
            val active1 = activeTrace1.last()
            val attached1 = active1.controller as? State.Attached
                ?: throw AssertionError("Active without Attached: ${describeTrace(activeTrace1)}")
            val epoch1 = attached1.epoch
            check(epoch1 > 0L) { "Active epoch must be a real started epoch, was $epoch1" }
            check(active1.deliverEpoch == epoch1) {
                "Deliver epoch ${active1.deliverEpoch} diverged from Attached epoch $epoch1"
            }
            val standby1Ms = awaitStandbyReady(controller, SystemClock.elapsedRealtime())
            Log.i(TAG, "case=standby ready1 epoch=$epoch1 standbyMs=$standby1Ms")

            // Stage B: dwell >= 3s then collapse recovers within 500ms.
            opened.onMain { current ->
                val handle = controlButtonOf(current)
                check(handle.isShown && handle.isEnabled) {
                    "Floating handle must be shown and enabled, shown=${handle.isShown} enabled=${handle.isEnabled}"
                }
                check(handle.performClick()) { "Floating handle click was not handled" }
            }
            val panelTrace1 = awaitPanelOpen(opened, epoch1)
            val panel1 = panelTrace1.last()
            assertPanelRelease(panel1, epoch1, "standby dwell panel")
            check(standbyOf(controller)?.isReady() == true) { "Standby must stay ready while panel open" }
            Thread.sleep(DWELL_MS)
            check(standbyOf(controller)?.isReady() == true) { "Standby must stay ready after dwell" }
            val collapseAt1 = SystemClock.elapsedRealtime()
            owned.onActivity { it.onBackPressedDispatcher.onBackPressed() }
            awaitCollapsed(opened, FAST_POLL_MS)
            val readmitTrace1 = awaitReAdmit(opened, collapseAt1, epoch1, FAST_POLL_MS)
            val active2 = readmitTrace1.last()
            val attached2 = active2.controller as? State.Attached
                ?: throw AssertionError("Re-admit without Attached: ${describeTrace(readmitTrace1)}")
            val epoch2 = attached2.epoch
            val dwellRecoveryMs = active2.elapsedMs - collapseAt1
            check(epoch2 > epoch1) {
                "Re-admit epoch $epoch2 must be newer than panel-released epoch $epoch1"
            }
            opened.onMain { current ->
                check(!isProtectionWaitingOf(current)) { "Waiting cover must clear once Active" }
            }
            check(dwellRecoveryMs <= COLLAPSE_RECOVERY_TARGET_MS) {
                "Dwell recovery ${dwellRecoveryMs}ms exceeded ${COLLAPSE_RECOVERY_TARGET_MS}ms"
            }
            Log.i(TAG, "case=standby dwell-collapse epoch=$epoch2 recoveryMs=$dwellRecoveryMs")

            // Stage C: quick open-close (< 1s dwell) recovers within 500ms.
            val standby2Ms = awaitStandbyReady(controller, SystemClock.elapsedRealtime())
            Log.i(TAG, "case=standby ready2 epoch=$epoch2 standbyMs=$standby2Ms")
            opened.onMain { current ->
                val handle = controlButtonOf(current)
                check(handle.isShown && handle.isEnabled) {
                    "Floating handle must be shown and enabled, shown=${handle.isShown} enabled=${handle.isEnabled}"
                }
                check(handle.performClick()) { "Floating handle click was not handled" }
            }
            val panelTrace2 = awaitPanelOpen(opened, epoch2)
            val panel2 = panelTrace2.last()
            assertPanelRelease(panel2, epoch2, "standby quick panel")
            val collapseAt2 = SystemClock.elapsedRealtime()
            val quickDwellMs = collapseAt2 - panel2.elapsedMs
            check(quickDwellMs < 1_000L) { "Quick dwell ${quickDwellMs}ms must stay under 1s" }
            owned.onActivity { it.onBackPressedDispatcher.onBackPressed() }
            awaitCollapsed(opened, FAST_POLL_MS)
            val readmitTrace2 = awaitReAdmit(opened, collapseAt2, epoch2, FAST_POLL_MS)
            val active3 = readmitTrace2.last()
            val attached3 = active3.controller as? State.Attached
                ?: throw AssertionError("Re-admit without Attached: ${describeTrace(readmitTrace2)}")
            val epoch3 = attached3.epoch
            val quickRecoveryMs = active3.elapsedMs - collapseAt2
            check(epoch3 > epoch2) {
                "Re-admit epoch $epoch3 must be newer than panel-released epoch $epoch2"
            }
            check(quickRecoveryMs <= COLLAPSE_RECOVERY_TARGET_MS) {
                "Quick recovery ${quickRecoveryMs}ms exceeded ${COLLAPSE_RECOVERY_TARGET_MS}ms"
            }
            Log.i(TAG, "case=standby quick-collapse epoch=$epoch3 recoveryMs=$quickRecoveryMs")

            // Stage D: cancel keeps standby and recovers within 500ms, then close clears it.
            val standby3Ms = awaitStandbyReady(controller, SystemClock.elapsedRealtime())
            Log.i(TAG, "case=standby ready3 epoch=$epoch3 standbyMs=$standby3Ms")
            opened.onMain { current ->
                val handle = controlButtonOf(current)
                check(handle.isShown && handle.isEnabled) {
                    "Floating handle must be shown and enabled, shown=${handle.isShown} enabled=${handle.isEnabled}"
                }
                check(handle.performClick()) { "Floating handle click was not handled" }
            }
            val panelTrace3 = awaitPanelOpen(opened, epoch3)
            val panel3 = panelTrace3.last()
            assertPanelRelease(panel3, epoch3, "standby cancel panel")
            opened.onMain { current ->
                val end = controlPanelEndButtonOf(current)
                check(end.isShown && end.isEnabled) {
                    "Panel end button must be shown and enabled, shown=${end.isShown} enabled=${end.isEnabled}"
                }
                check(end.performClick()) { "Panel end button click was not handled" }
            }
            awaitDialogShown(opened)
            opened.onMain { current ->
                val dialog = dialogOf(current)
                    ?: throw AssertionError("Confirm dialog missing after it showed")
                val negative = checkNotNull(dialog.getButton(DialogInterface.BUTTON_NEGATIVE)) {
                    "Confirm dialog has no negative button"
                }
                check(negative.performClick()) { "Confirm negative button click was not handled" }
            }
            val dismissDeadline = SystemClock.elapsedRealtime() + DIALOG_WAIT_MS
            check(SystemClock.elapsedRealtime() < dismissDeadline) { "Dialog-dismiss deadline already elapsed" }
            while (true) {
                val dismissed = opened.onMain { current ->
                    dialogOf(current)?.isShowing != true && !current.isConfirmDialogShowing()
                }
                if (dismissed) break
                check(SystemClock.elapsedRealtime() < dismissDeadline) {
                    "Confirm dialog never dismissed within ${DIALOG_WAIT_MS}ms"
                }
                Thread.sleep(POLL_MS)
            }
            check(standbyOf(controller)?.isReady() == true) { "Standby must stay ready after cancel" }
            val collapseAt3 = SystemClock.elapsedRealtime()
            owned.onActivity { it.onBackPressedDispatcher.onBackPressed() }
            awaitCollapsed(opened, FAST_POLL_MS)
            val readmitTrace3 = awaitReAdmit(opened, collapseAt3, epoch3, FAST_POLL_MS)
            val active4 = readmitTrace3.last()
            val attached4 = active4.controller as? State.Attached
                ?: throw AssertionError("Re-admit without Attached: ${describeTrace(readmitTrace3)}")
            val epoch4 = attached4.epoch
            val cancelRecoveryMs = active4.elapsedMs - collapseAt3
            check(epoch4 > epoch3) {
                "Re-admit epoch $epoch4 must be newer than panel-released epoch $epoch3"
            }
            check(cancelRecoveryMs <= COLLAPSE_RECOVERY_TARGET_MS) {
                "Cancel recovery ${cancelRecoveryMs}ms exceeded ${COLLAPSE_RECOVERY_TARGET_MS}ms"
            }
            Log.i(TAG, "case=standby cancel-dialog-collapse epoch=$epoch4 recoveryMs=$cancelRecoveryMs")

            val standby4Ms = awaitStandbyReady(controller, SystemClock.elapsedRealtime())
            Log.i(TAG, "case=standby ready4 epoch=$epoch4 standbyMs=$standby4Ms")
            opened.closeScenario()
            mainBarrier()
            awaitTerminal(controller, epoch4)
            check(standbyOf(controller) == null) { "Standby must clear after terminal close" }
        } catch (error: Throwable) {
            bodyError = error
            throw error
        } finally {
            val cleanupErrors = ArrayList<Throwable>()
            fun cleanup(label: String, action: () -> Unit) {
                try {
                    action()
                } catch (error: Throwable) {
                    Log.e(TAG, "case=standby cleanup=$label failed", error)
                    cleanupErrors.add(error)
                }
            }

            cleanup("scenario close") {
                val owned = fixture
                if (owned != null) owned.closeScenario() else scenario?.close()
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
     * Polls one consistent MAIN sample until the panel is open with its epoch proven released.
     *
     * @param fixture Owning case resources.
     * @param epoch Real Attached epoch proven Active before the floating-handle click.
     * @return Full observed panel-open sequence ending in the released sample.
     */
    private fun awaitPanelOpen(fixture: Fixture, epoch: Long): List<PanelSample> {
        val deadline = SystemClock.elapsedRealtime() + PANEL_WAIT_MS
        check(SystemClock.elapsedRealtime() < deadline) { "Panel-open deadline already elapsed" }
        val trace = ArrayList<PanelSample>()
        var lastLogged = ""
        while (SystemClock.elapsedRealtime() < deadline) {
            val sample = fixture.onMain { current ->
                PanelSample(
                    elapsedMs = SystemClock.elapsedRealtime(),
                    controller = fixture.controller.state.value,
                    typed = current.gestureProtectionState(),
                    panelExpanded = current.currentSnapshot().controlPanelExpanded,
                    panelVisible = panelRootOf(current).visibility == View.VISIBLE,
                    coordinatorPending = pendingOf(fixture.coordinator).size,
                )
            }
            if (trace.size < TRACE_CAP) trace.add(sample)
            val line = "t=${sample.elapsedMs} ctrl=${sample.controller} typed=${sample.typed} " +
                "panel=${sample.panelExpanded} visible=${sample.panelVisible} pending=${sample.coordinatorPending}"
            if (line != lastLogged) {
                lastLogged = line
                Log.i(TAG, "panel $line")
            }
            val state = sample.controller
            if (state.epoch == epoch && state is State.Closed && sample.panelExpanded &&
                sample.panelVisible && sample.typed is PictureGestureProtectionGate.ProductState.Paused &&
                sample.typed.reason == PictureGestureProtectionGate.PausedReason.Panel &&
                isCleanupSettled(state)
            ) {
                return trace
            }
            Thread.sleep(POLL_MS)
        }
        throw AssertionError("Panel never opened with epoch $epoch released within " +
            "${PANEL_WAIT_MS}ms: ${describePanelTrace(trace)}")
    }

    /**
     * Asserts one panel-open sample proves the epoch released before controls rendered.
     *
     * @param sample Terminal panel-open sample for the exact released epoch.
     * @param epoch Real Attached epoch proven Active before the floating-handle click.
     * @param label Which panel transition produced this sample, for failure naming.
     */
    private fun assertPanelRelease(sample: PanelSample, epoch: Long, label: String) {
        val terminal = sample.controller as? State.Closed
            ?: throw AssertionError("$label without Closed epoch $epoch: $sample")
        check(terminal.reason == Reason.STOPPED) { "$label must be an ordinary STOPPED, was $terminal" }
        check(terminal.cleanup.rootState == HostRootLifetime.State.CLOSED) {
            "$label root must be CLOSED, was $terminal"
        }
        check(terminal.cleanup.pending.isEmpty()) { "$label pending must drain, was $terminal" }
        check(terminal.cleanup.managedRetirementProven) {
            "$label managed retirement unproven: $terminal"
        }
        check(sample.coordinatorPending == 0) {
            "$label coordinator pending must drain, pending=${sample.coordinatorPending}"
        }
        check(sample.panelExpanded) { "$label must expand the panel: $sample" }
        check(sample.panelVisible) { "$label must render the panel: $sample" }
        check(sample.typed is PictureGestureProtectionGate.ProductState.Paused &&
            sample.typed.reason == PictureGestureProtectionGate.PausedReason.Panel
        ) { "$label must derive Paused(Panel), typed=${sample.typed}" }
    }

    /**
     * Polls one consistent MAIN sample until the real confirm dialog is showing.
     *
     * @param fixture Owning case resources.
     */
    private fun awaitDialogShown(fixture: Fixture) {
        val deadline = SystemClock.elapsedRealtime() + DIALOG_WAIT_MS
        check(SystemClock.elapsedRealtime() < deadline) { "Dialog deadline already elapsed" }
        var lastLogged = ""
        while (SystemClock.elapsedRealtime() < deadline) {
            val sample = fixture.onMain { current ->
                "showing=${current.isConfirmDialogShowing()} typed=${current.gestureProtectionState()} " +
                    "ctrl=${fixture.controller.state.value}"
            }
            if (sample != lastLogged) {
                lastLogged = sample
                Log.i(TAG, "dialog $sample")
            }
            if (fixture.onMain { it.isConfirmDialogShowing() }) return
            Thread.sleep(POLL_MS)
        }
        val end = fixture.onMain {
            "showing=${it.isConfirmDialogShowing()} typed=${it.gestureProtectionState()} " +
                "ctrl=${fixture.controller.state.value}"
        }
        throw AssertionError("Confirm dialog never showed within ${DIALOG_WAIT_MS}ms: $end")
    }

    /**
     * Polls one consistent MAIN sample until the confirmed disconnect exits the picture.
     *
     * @param fixture Owning case resources.
     */
    private fun awaitDisconnectExit(fixture: Fixture) {
        val deadline = SystemClock.elapsedRealtime() + DISCONNECT_WAIT_MS
        check(SystemClock.elapsedRealtime() < deadline) { "Disconnect deadline already elapsed" }
        var lastLogged = ""
        while (SystemClock.elapsedRealtime() < deadline) {
            val sample = fixture.onMain { current ->
                "showPicture=${current.currentSnapshot().showPicture} finishing=${current.isFinishing} " +
                    "destroyed=${current.isDestroyed} currentNull=${PictureActivity.current() == null}"
            }
            if (sample != lastLogged) {
                lastLogged = sample
                Log.i(TAG, "disconnect $sample")
            }
            val exited = fixture.onMain { current ->
                !current.currentSnapshot().showPicture &&
                    (current.isFinishing || current.isDestroyed || PictureActivity.current() == null)
            }
            if (exited) return
            Thread.sleep(POLL_MS)
        }
        val end = fixture.onMain { current ->
            "showPicture=${current.currentSnapshot().showPicture} finishing=${current.isFinishing} " +
                "destroyed=${current.isDestroyed} currentNull=${PictureActivity.current() == null}"
        }
        throw AssertionError("Disconnect never exited within ${DISCONNECT_WAIT_MS}ms: $end")
    }

    /** One consistent MAIN sample of the panel render with its epoch release proof. */
    private data class PanelSample(
        val elapsedMs: Long,
        val controller: State,
        val typed: PictureGestureProtectionGate.ProductState,
        val panelExpanded: Boolean,
        val panelVisible: Boolean,
        val coordinatorPending: Int,
    )

    /** @param trace Observed panel samples; renders the bounded evidence for logs and failures. */
    private fun describePanelTrace(trace: List<PanelSample>): String =
        trace.joinToString(" | ") {
            "t=${it.elapsedMs} ctrl=${it.controller} typed=${it.typed} panel=${it.panelExpanded} " +
                "visible=${it.panelVisible} pending=${it.coordinatorPending}"
        }

    /**
     * Polls the collapsed expectation through the real session path; the mock back-press is async.
     *
     * @param fixture Owning case resources.
     * @param pollMs Polling interval in ms; use [FAST_POLL_MS] to reduce quantization error.
     */
    private fun awaitCollapsed(fixture: Fixture, pollMs: Long = POLL_MS) {
        val deadline = SystemClock.elapsedRealtime() + COLLAPSE_WAIT_MS
        while (SystemClock.elapsedRealtime() < deadline) {
            if (!fixture.onMain { it.currentSnapshot().controlPanelExpanded }) return
            Thread.sleep(pollMs)
        }
        assertThat(fixture.onMain { it.currentSnapshot().controlPanelExpanded }).isFalse()
    }

    /**
     * Polls one consistent MAIN sample until signature=active with a matching Attached epoch.
     *
     * @param fixture Owning case resources.
     * @param startedAt Elapsed-realtime receipt taken after the panel collapsed.
     * @return Full observed gate sequence ending in the Active sample.
     */
    private fun awaitActive(fixture: Fixture, startedAt: Long): List<GateSample> {
        val deadline = startedAt + ACTIVE_WAIT_MS
        check(SystemClock.elapsedRealtime() < deadline) { "Active deadline already elapsed" }
        val trace = ArrayList<GateSample>()
        var lastLogged = ""
        while (SystemClock.elapsedRealtime() < deadline) {
            val sample = fixture.onMain { current ->
                GateSample(
                    elapsedMs = SystemClock.elapsedRealtime(),
                    signature = fixture.coordinator.statusSignature(),
                    controller = fixture.controller.state.value,
                    deliverEpoch = field(PictureGestureProtection::class.java, "deliverEpoch")
                        .get(fixture.coordinator) as? Long,
                    inputReady = field(PictureGestureProtection::class.java, "inputReady")
                        .getBoolean(fixture.coordinator),
                    entryReady = field(PictureGestureProtection::class.java, "entryReady")
                        .getBoolean(fixture.coordinator),
                    panelExpanded = current.currentSnapshot().controlPanelExpanded,
                    confirmShowing = current.isConfirmDialogShowing(),
                    entryReachable = current.isProtectionEntryReachable(),
                    fullscreenHost = current.hasProtectionFullscreenHost(),
                    wantProtection = current.currentSnapshot().preventGestureExit &&
                        current.currentSnapshot().showPicture,
                    resumedForeground = !current.isFinishing && !current.isDestroyed &&
                        PictureActivity.current() === current,
                )
            }
            if (trace.size < TRACE_CAP) trace.add(sample)
            val line = "t=${sample.elapsedMs} sig=${sample.signature} ctrl=${sample.controller} " +
                "deliver=${sample.deliverEpoch} in=${sample.inputReady} entry=${sample.entryReady} " +
                "panel=${sample.panelExpanded} confirm=${sample.confirmShowing} " +
                "reach=${sample.entryReachable} full=${sample.fullscreenHost} want=${sample.wantProtection} " +
                "fg=${sample.resumedForeground}"
            if (line != lastLogged) {
                lastLogged = line
                Log.i(TAG, "gate $line")
            }
            val attached = sample.controller as? State.Attached
            if (sample.signature == "active" && attached != null && attached.epoch > 0L &&
                attached.epoch == sample.deliverEpoch
            ) {
                val typed = fixture.onMain { it.gestureProtectionState() }
                check(typed is PictureGestureProtectionGate.ProductState.Active) {
                    "Signature active but typed state diverged: $typed trace=${describeTrace(trace)}"
                }
                return trace
            }
            Thread.sleep(POLL_MS)
        }
        throw AssertionError("Active unreachable within ${ACTIVE_WAIT_MS}ms: ${describeTrace(trace)}")
    }

    /**
     * Polls the real controller StateFlow until the same epoch publishes terminal cleanup.
     *
     * @param controller Production controller owned by the closed coordinator.
     * @param epoch Real Attached epoch proven Active before close.
     * @return Terminal state for that exact epoch.
     */
    private fun awaitTerminal(controller: GestureProtectionController, epoch: Long): State {
        val deadline = SystemClock.elapsedRealtime() + CLOSE_WAIT_MS
        check(SystemClock.elapsedRealtime() < deadline) { "Close-settle deadline already elapsed" }
        while (SystemClock.elapsedRealtime() < deadline) {
            val state = controller.state.value
            if (state.epoch == epoch && (state is State.Closed || state is State.Unavailable) &&
                isCleanupSettled(state)
            ) {
                return state
            }
            Thread.sleep(POLL_MS)
        }
        throw AssertionError("Epoch $epoch never settled Closed: ${controller.state.value}")
    }

    /** @param trace Observed gate samples; renders the bounded evidence for logs and failures. */
    private fun describeTrace(trace: List<GateSample>): String =
        trace.joinToString(" | ") {
            "t=${it.elapsedMs} sig=${it.signature} ctrl=${it.controller} deliver=${it.deliverEpoch} " +
                "in=${it.inputReady} entry=${it.entryReady} panel=${it.panelExpanded} " +
                "confirm=${it.confirmShowing} reach=${it.entryReachable} full=${it.fullscreenHost} " +
                "want=${it.wantProtection} fg=${it.resumedForeground}"
        }

    /** Runs one MAIN task so writes from an earlier MAIN operation are visible to this test thread. */
    private fun mainBarrier() {
        val latch = java.util.concurrent.CountDownLatch(1)
        check(android.os.Handler(Looper.getMainLooper()).post { latch.countDown() }) {
            "MAIN rejected the read barrier"
        }
        check(latch.await(BARRIER_TIMEOUT_MS, java.util.concurrent.TimeUnit.MILLISECONDS)) {
            "MAIN read barrier timed out"
        }
    }

    /** @param state Public controller state. @return Its actual cleanup observation, if terminal. */
    private fun cleanupOf(state: State): Cleanup? = when (state) {
        is State.Closed -> state.cleanup
        is State.Unavailable -> state.cleanup
        else -> null
    }

    /**
     * Whether the terminal cleanup IO has settled past the first Closed revision.
     *
     * ProtectionCloseRequest waits only for rootState CLOSED, while the G_CLOSE IO
     * coroutine still needs ~100-300ms for completeCleanup; without this the release
     * polls return on pending=[G_CLOSE] and the pending assertions flake.
     *
     * @param state Public controller state.
     * @return True when cleanup finished (or recorded issues, still terminal evidence).
     */
    private fun isCleanupSettled(state: State): Boolean {
        val cleanup = cleanupOf(state) ?: return false
        return cleanup.issues.isNotEmpty() || (cleanup.pending.isEmpty() && cleanup.managedRetirementProven)
    }

    /**
     * Reads the single unarmed standby pair owned by the production controller.
     *
     * @param controller Production controller owning the standby reference.
     * @return Current standby, or null when none is bound.
     */
    @Suppress("UNCHECKED_CAST")
    private fun standbyOf(controller: GestureProtectionController): GestureStandbyPrewarm? =
        (field(GestureProtectionController::class.java, "standby").get(controller)
            as AtomicReference<GestureStandbyPrewarm?>).get()

    /**
     * Polls until the standby pair reports ready.
     *
     * @param controller Production controller owning the standby reference.
     * @param startedAt Elapsed-realtime receipt taken before polling.
     * @return Standby-ready latency in ms from [startedAt].
     */
    private fun awaitStandbyReady(controller: GestureProtectionController, startedAt: Long): Long {
        val deadline = startedAt + STANDBY_WAIT_MS
        check(SystemClock.elapsedRealtime() < deadline) { "Standby-ready deadline already elapsed" }
        while (SystemClock.elapsedRealtime() < deadline) {
            val ready = standbyOf(controller)?.isReady() == true
            if (ready) return SystemClock.elapsedRealtime() - startedAt
            Thread.sleep(POLL_MS)
        }
        throw AssertionError("Standby never ready within ${STANDBY_WAIT_MS}ms")
    }

    /** Accepts a live pregranted Shizuku grant or an allowed-UID Helper, never granting either. */
    private fun requirePrivilegedWatchdogSource() {
        if (Shizuku.pingBinder() &&
            Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED &&
            Shizuku.getUid() in GestureLeaseUserService.ALLOWED_SERVICE_UIDS
        ) return
        val helperUid = PrivilegeProbe.helperUid()
        check(helperUid != null && helperUid in GestureLeaseUserService.ALLOWED_SERVICE_UIDS) {
            "No live privileged watchdog source before active-product"
        }
    }

    private fun logPrivilegedWatchdogSource() {
        val shizukuLive = try { Shizuku.pingBinder() } catch (_ignored: Exception) { false }
        val helperUid = try { PrivilegeProbe.helperUid() } catch (_ignored: Exception) { null }
        Log.i(TAG, "watchdog source shizukuLive=$shizukuLive helperUid=$helperUid")
    }

    private fun coordinatorOf(activity: PictureActivity): PictureGestureProtection =
        field(PictureActivity::class.java, "gestureProtection").get(activity) as PictureGestureProtection

    private fun controllerOf(coordinator: PictureGestureProtection): GestureProtectionController =
        field(PictureGestureProtection::class.java, "controller").get(coordinator) as GestureProtectionController

    @Suppress("UNCHECKED_CAST")
    private fun pendingOf(coordinator: PictureGestureProtection): MutableSet<ProtectionCloseRequest> =
        field(PictureGestureProtection::class.java, "pendingCloseRequests").get(coordinator)
            as MutableSet<ProtectionCloseRequest>

    private fun panelRootOf(activity: PictureActivity): View =
        field(PictureActivity::class.java, "controlPanelRoot").get(activity) as View

    private fun controlButtonOf(activity: PictureActivity): View =
        field(PictureActivity::class.java, "controlButton").get(activity) as View

    private fun controlPanelEndButtonOf(activity: PictureActivity): View =
        field(PictureActivity::class.java, "controlPanelEndButton").get(activity) as View

    private fun isProtectionWaitingOf(activity: PictureActivity): Boolean =
        field(PictureActivity::class.java, "isProtectionWaiting").getBoolean(activity)

    private fun dialogOf(activity: PictureActivity): androidx.appcompat.app.AlertDialog? =
        field(PictureActivity::class.java, "endConnectionDialog").get(activity)
            as? androidx.appcompat.app.AlertDialog

    private fun field(owner: Class<*>, name: String): Field =
        owner.getDeclaredField(name).apply { isAccessible = true }

    companion object {
        private const val TAG = "ProtectionActiveProductTest"
        private const val PREFS_NAME = "mirax_session"
        private const val KEY_PREVENT_GESTURE_EXIT = "prevent_gesture_exit"
        private const val MOCK_SESSION_EXTRA = "mirax_mock_session"

        private const val CASE_TIMEOUT_MS = 90_000L
        private const val POLL_MS = 50L
        private const val TRACE_CAP = 400

        /** Covers the 8000ms lease bootstrap plus attach, input and entry readiness. */
        private const val ACTIVE_WAIT_MS = 20_000L
        private const val COLLAPSE_WAIT_MS = 5_000L
        private const val CLOSE_WAIT_MS = 10_000L
        private const val RELEASE_WAIT_MS = 10_000L
        private const val PANEL_WAIT_MS = 10_000L
        private const val DIALOG_WAIT_MS = 10_000L
        private const val DISCONNECT_WAIT_MS = 10_000L
        private const val BARRIER_TIMEOUT_MS = 2_000L
        private const val FAST_POLL_MS = 10L
        private const val STANDBY_WAIT_MS = 10_000L
        private const val COLLAPSE_RECOVERY_TARGET_MS = 500L
        private const val DWELL_MS = 3_100L
    }
}
