package me.trinitrix.mirax.gesture

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.os.SystemClock
import android.util.Log
import android.view.View
import android.widget.TextView
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import com.google.android.material.materialswitch.MaterialSwitch
import com.google.common.truth.Truth.assertThat
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import me.trinitrix.mirax.ui.home.MainActivity
import me.trinitrix.mirax.MiraxApp
import me.trinitrix.mirax.ui.projection.PictureActivity
import me.trinitrix.mirax.R
import me.trinitrix.mirax.SessionHost
import me.trinitrix.mirax.SessionPreferences
import me.trinitrix.mirax.awaitActivityAction
import me.trinitrix.mirax.data.standby.theme.StandbyThemeId
import me.trinitrix.mirax.session.ScreenPhase
import me.trinitrix.mirax.session.StandbyDestination
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Device-side settings contract tests for prevent-gesture-exit preference persistence.
 *
 * Verifies default-off behavior for missing keys and UI toggle persistence across
 * Activity recreation without creating picture sessions, controllers, or native leases.
 */
@RunWith(AndroidJUnit4::class)
class PreventGestureExitSettingsDeviceTest {

    /**
     * Verifies that when the "prevent_gesture_exit" SharedPreferences key is missing,
     * it defaults to false under ordinary App UID >= 10000 without altering unrelated keys.
     */
    @Test
    fun missingPreventGestureExitKeyDefaultsOffOnDevice() {
        check(Looper.myLooper() !== Looper.getMainLooper()) { "Test must run off H MAIN" }
        val initialUid = Process.myUid()
        check(initialUid >= 10_000) { "Process must run under ordinary App UID >= 10000, was $initialUid" }

        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val session = MiraxApp.instance.session
        val initialSnapshot = session.snapshot()

        check(PictureActivity.current() == null) { "PictureActivity must not be running before test" }
        check(!initialSnapshot.showPicture) { "showPicture must be false before test" }
        check(initialSnapshot.phase != ScreenPhase.CONNECTING && initialSnapshot.phase != ScreenPhase.CONNECTED) {
            "Must not have active connection before test, phase=${initialSnapshot.phase}"
        }

        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val hadFeatureKey = prefs.contains(KEY_PREVENT_GESTURE_EXIT)
        val originalFeatureValue = if (hadFeatureKey) prefs.getBoolean(KEY_PREVENT_GESTURE_EXIT, false) else null

        var bodyError: Throwable? = null
        try {
            val removed = prefs.edit().remove(KEY_PREVENT_GESTURE_EXIT).commit()
            assertThat(removed).isTrue()

            val loaded = SessionPreferences.load(context)
            assertThat(loaded.preventGestureExit).isFalse()

            assertThat(Process.myUid()).isEqualTo(initialUid)
            assertThat(Process.myUid()).isAtLeast(10_000)
        } catch (error: Throwable) {
            bodyError = error
            throw error
        } finally {
            val cleanupErrors = ArrayList<Throwable>()
            try {
                val editor = prefs.edit()
                if (hadFeatureKey && originalFeatureValue != null) {
                    editor.putBoolean(KEY_PREVENT_GESTURE_EXIT, originalFeatureValue)
                } else {
                    editor.remove(KEY_PREVENT_GESTURE_EXIT)
                }
                val committed = editor.commit()
                check(committed) { "Failed to commit restored SharedPreferences key in missingKey test" }
            } catch (cleanupError: Throwable) {
                Log.e(TAG, "Failed to restore original SharedPreferences key in missingKey test", cleanupError)
                cleanupErrors.add(cleanupError)
            }

            if (cleanupErrors.isNotEmpty()) {
                if (bodyError != null) {
                    cleanupErrors.forEach { bodyError.addSuppressed(it) }
                } else {
                    val primary = cleanupErrors.first()
                    for (i in 1 until cleanupErrors.size) {
                        primary.addSuppressed(cleanupErrors[i])
                    }
                    throw primary
                }
            }
            assertThat(Process.myUid()).isEqualTo(initialUid)
        }
    }

    /**
     * Verifies that the prevent-gesture-exit preference row toggles and persists through
     * SessionHost and SharedPreferences across scenario recreation, while remaining cleanly
     * separated from active gesture protection state and touch preferences.
     *
     * NOTE: The row click via [View.performClick] validates the ordinary UI settings callback
     * and downstream preference persistence. It is explicitly NOT a proof of normal InputChannel
     * dispatch, hardware gesture interception, or physical touch handling. No UiAutomation,
     * InputManager, shell commands, hidden privileges, or input injection are used.
     */
    @Test
    fun advancedPreventGestureExitPreferencePersistsAndSeparatesRequestedState() {
        check(Looper.myLooper() !== Looper.getMainLooper()) { "Test must run off H MAIN" }
        val initialUid = Process.myUid()
        check(initialUid >= 10_000) { "Process must run under ordinary App UID >= 10000, was $initialUid" }

        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val session = MiraxApp.instance.session
        val initialSnapshot = session.snapshot()

        check(PictureActivity.current() == null) { "PictureActivity must not be running before test" }
        check(!initialSnapshot.showPicture) { "showPicture must be false before test" }
        check(initialSnapshot.phase != ScreenPhase.CONNECTING && initialSnapshot.phase != ScreenPhase.CONNECTED) {
            "Must not have active connection before test, phase=${initialSnapshot.phase}"
        }

        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val hadFeatureKey = prefs.contains(KEY_PREVENT_GESTURE_EXIT)
        val originalFeatureValue = if (hadFeatureKey) prefs.getBoolean(KEY_PREVENT_GESTURE_EXIT, false) else null
        val originalSessionRequested = initialSnapshot.preventGestureExit
        val originalTouch = initialSnapshot.touchEnabled

        val caseStart = SystemClock.elapsedRealtime()
        val workDeadline = caseStart + WORK_TIMEOUT_MS
        val cleanupDeadline = caseStart + CLEANUP_TIMEOUT_MS
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val main = Handler(Looper.getMainLooper())
        val scenarioOwner = AtomicReference<ScenarioLaunch>(ScenarioLaunch.NotStarted)
        val unpublishedClose = CompletableDeferred<Result<Unit>>()

        fun checkWorkAdmission(label: String) {
            check(SystemClock.elapsedRealtime() < workDeadline && scenarioOwner.get() !== ScenarioLaunch.Terminal) {
                "$label denied: work deadline elapsed or test ending"
            }
        }

        fun onWorkingActivity(scenario: ActivityScenario<MainActivity>, action: (MainActivity) -> Unit) {
            val result = AtomicReference<Result<Unit>?>(null)
            scenario.onActivity { activity ->
                result.set(runCatching {
                    checkWorkAdmission("Settings activity callback")
                    action(activity)
                })
            }
            checkNotNull(result.get()) { "Settings activity callback did not run" }.getOrThrow()
        }

        var bodyError: Throwable? = null
        var originalStandbyTheme: StandbyThemeId? = null
        try {
            runOnMainBeforeDeadline(main, workDeadline, "initial SessionHost.setPreventGestureExit off") {
                checkWorkAdmission("Initial Prevent Gesture Exit write")
                SessionHost.setPreventGestureExit(context, false)
            }
            val offSnapshot = session.snapshot()
            assertThat(offSnapshot.preventGestureExit).isFalse()
            assertThat(offSnapshot.touchEnabled).isEqualTo(originalTouch)

            // Pin LEGACY before launch; entry still waits for its visible menuButton.
            val app = context.applicationContext as MiraxApp
            val capturedTheme = runBlocking { app.standbyThemeSettings.current() }
            originalStandbyTheme = capturedTheme
            runBlocking { app.standbyThemeSettings.setTheme(StandbyThemeId.LEGACY) }

            val scenario = bounded(scope, workDeadline, "ordinary MainActivity launch") {
                check(
                    SystemClock.elapsedRealtime() < workDeadline &&
                        scenarioOwner.compareAndSet(ScenarioLaunch.NotStarted, ScenarioLaunch.Launching),
                ) { "MainActivity launch admission expired" }
                val owned = try {
                    ActivityScenario.launch(MainActivity::class.java)
                } catch (launchError: Throwable) {
                    unpublishedClose.complete(Result.failure(launchError))
                    throw launchError
                }
                if (SystemClock.elapsedRealtime() >= workDeadline ||
                    !scenarioOwner.compareAndSet(ScenarioLaunch.Launching, ScenarioLaunch.Published(owned))
                ) {
                    // The await can time out without stopping this worker. Only it owns this receipt.
                    val close = runCatching { owned.close() }
                    unpublishedClose.complete(close)
                    close.getOrThrow()
                    error("MainActivity launch returned after terminal intent or work deadline")
                }
                owned
            }

            val notProjecting = context.getString(R.string.status_prevent_gesture_exit_not_projecting)
            val activeStatus = context.getString(R.string.status_prevent_gesture_exit_active)
            val exitHelp = context.getString(R.string.prevent_gesture_exit_hint)

            bounded(scope, workDeadline, "navigate to Advanced and verify initial off state") {
                withAdvanced(scenario, workDeadline, ::checkWorkAdmission) { activity ->
                    val switch = checkNotNull(activity.window.decorView.findViewWithTag<MaterialSwitch>(TAG_PREVENT_GESTURE_EXIT)) {
                        "prevent-gesture-exit switch view missing"
                    }
                    val statusView = checkNotNull(activity.window.decorView.findViewWithTag<TextView>(TAG_PREVENT_GESTURE_EXIT_STATUS)) {
                        "prevent-gesture-exit-status TextView missing"
                    }
                    check(switch.isShown) { "prevent-gesture-exit switch is not shown" }
                    check(statusView.isShown) { "prevent-gesture-exit-status TextView is not shown" }
                    assertThat(switch.isChecked).isFalse()
                    assertThat(switch.text.toString()).isEqualTo(activity.getString(R.string.prevent_gesture_exit))
                    val statusText = statusView.text.toString()
                    assertThat(statusText).isEqualTo(exitHelp)
                    assertThat(statusText.startsWith(activeStatus)).isFalse()
                }
            }

            bounded(scope, workDeadline, "toggle switch on and verify state") {
                onWorkingActivity(scenario) { activity ->
                    val switch = checkNotNull(activity.window.decorView.findViewWithTag<MaterialSwitch>(TAG_PREVENT_GESTURE_EXIT)) {
                        "prevent-gesture-exit switch view missing before toggle on"
                    }
                    check(switch.isShown) { "prevent-gesture-exit switch is not shown before toggle on" }
                    // CompoundButton.performClick() toggles before returning the listener handled flag; checked state is asserted below.
                    checkWorkAdmission("Toggle Prevent Gesture Exit on")
                    switch.performClick()

                    val currentSwitch = checkNotNull(activity.window.decorView.findViewWithTag<MaterialSwitch>(TAG_PREVENT_GESTURE_EXIT)) {
                        "prevent-gesture-exit switch view missing after toggle on"
                    }
                    val currentStatus = checkNotNull(activity.window.decorView.findViewWithTag<TextView>(TAG_PREVENT_GESTURE_EXIT_STATUS)) {
                        "prevent-gesture-exit-status TextView missing after toggle on"
                    }
                    check(currentSwitch.isShown) { "prevent-gesture-exit switch is not shown after toggle on" }
                    check(currentStatus.isShown) { "prevent-gesture-exit-status TextView is not shown after toggle on" }
                    assertThat(currentSwitch.isChecked).isTrue()

                    val statusText = currentStatus.text.toString()
                    assertThat(statusText.startsWith(notProjecting)).isTrue()
                    assertThat(statusText.substringBefore("\n\n")).isEqualTo(notProjecting)
                    assertThat(statusText.substringBefore("\n\n")).doesNotContain(activeStatus)
                    assertThat(statusText).contains(exitHelp)
                }
            }

            val snapshotOn = session.snapshot()
            assertThat(snapshotOn.preventGestureExit).isTrue()
            assertThat(session.exportSettings().preventGestureExit).isTrue()
            assertThat(SessionPreferences.load(context).preventGestureExit).isTrue()
            assertThat(prefs.getBoolean(KEY_PREVENT_GESTURE_EXIT, false)).isTrue()

            assertThat(snapshotOn.touchEnabled).isEqualTo(originalTouch)
            assertThat(session.exportSettings().touchEnabled).isEqualTo(originalTouch)
            assertThat(SessionPreferences.load(context).touchEnabled).isEqualTo(originalTouch)

            assertThat(PictureActivity.current()).isNull()
            assertThat(snapshotOn.showPicture).isFalse()

            bounded(scope, workDeadline, "recreate scenario") {
                checkWorkAdmission("Recreate scenario")
                scenario.recreate()
            }

            bounded(scope, workDeadline, "navigate to Advanced and verify persisted on then toggle off") {
                withAdvanced(scenario, workDeadline, ::checkWorkAdmission) { activity ->
                    val currentSwitch = checkNotNull(activity.window.decorView.findViewWithTag<MaterialSwitch>(TAG_PREVENT_GESTURE_EXIT)) {
                        "prevent-gesture-exit switch view missing after recreate"
                    }
                    val currentStatus = checkNotNull(activity.window.decorView.findViewWithTag<TextView>(TAG_PREVENT_GESTURE_EXIT_STATUS)) {
                        "prevent-gesture-exit-status TextView missing after recreate"
                    }
                    check(currentSwitch.isShown) { "prevent-gesture-exit switch is not shown after recreate" }
                    check(currentStatus.isShown) { "prevent-gesture-exit-status TextView is not shown after recreate" }
                    assertThat(currentSwitch.isChecked).isTrue()
                    val statusText = currentStatus.text.toString()
                    assertThat(statusText.startsWith(notProjecting)).isTrue()
                    assertThat(statusText.substringBefore("\n\n")).isEqualTo(notProjecting)
                    assertThat(statusText.substringBefore("\n\n")).doesNotContain(activeStatus)
                    assertThat(statusText).contains(exitHelp)

                    checkWorkAdmission("Toggle Prevent Gesture Exit off")
                    currentSwitch.performClick()

                    val switchAfterOff = checkNotNull(activity.window.decorView.findViewWithTag<MaterialSwitch>(TAG_PREVENT_GESTURE_EXIT)) {
                        "prevent-gesture-exit switch view missing after toggle off"
                    }
                    val statusAfterOff = checkNotNull(activity.window.decorView.findViewWithTag<TextView>(TAG_PREVENT_GESTURE_EXIT_STATUS)) {
                        "prevent-gesture-exit-status TextView missing after toggle off"
                    }
                    check(switchAfterOff.isShown) { "prevent-gesture-exit switch is not shown after toggle off" }
                    check(statusAfterOff.isShown) { "prevent-gesture-exit-status TextView is not shown after toggle off" }
                    assertThat(switchAfterOff.isChecked).isFalse()
                    val offStatusText = statusAfterOff.text.toString()
                    assertThat(offStatusText).isEqualTo(exitHelp)
                    assertThat(offStatusText.startsWith(activeStatus)).isFalse()
                }
            }

            val snapshotOff = session.snapshot()
            assertThat(snapshotOff.preventGestureExit).isFalse()
            assertThat(session.exportSettings().preventGestureExit).isFalse()
            assertThat(SessionPreferences.load(context).preventGestureExit).isFalse()
            assertThat(prefs.getBoolean(KEY_PREVENT_GESTURE_EXIT, true)).isFalse()

            assertThat(snapshotOff.touchEnabled).isEqualTo(originalTouch)
            assertThat(session.exportSettings().touchEnabled).isEqualTo(originalTouch)
            assertThat(SessionPreferences.load(context).touchEnabled).isEqualTo(originalTouch)

            assertThat(PictureActivity.current()).isNull()
            assertThat(snapshotOff.showPicture).isFalse()

            assertThat(Process.myUid()).isEqualTo(initialUid)
            assertThat(Process.myUid()).isAtLeast(10_000)
        } catch (error: Throwable) {
            bodyError = error
            throw error
        } finally {
            // Fence admission and publication before the MAIN barrier, which can itself time out.
            val launchAtEnd = scenarioOwner.getAndSet(ScenarioLaunch.Terminal)
            val cleanupErrors = ArrayList<Throwable>()

            try {
                awaitMainRecoveryBarrier(main, cleanupDeadline)
            } catch (barrierError: Throwable) {
                Log.e(TAG, "MAIN recovery barrier failed", barrierError)
                cleanupErrors.add(barrierError)
            }

            // A failed barrier does not release ownership of a published scenario.
            if (launchAtEnd is ScenarioLaunch.Published) {
                try {
                    bounded(scope, cleanupDeadline, "exact scenario close") {
                        launchAtEnd.scenario.close()
                    }
                    check(SystemClock.elapsedRealtime() < cleanupDeadline) {
                        "Exact scenario close was not confirmed before absolute deadline $cleanupDeadline"
                    }
                } catch (closeError: Throwable) {
                    Log.e(TAG, "Exact scenario close unconfirmed", closeError)
                    cleanupErrors.add(closeError)
                }
            }

            if (launchAtEnd === ScenarioLaunch.Launching) {
                try {
                    // MainActivity can commit preferences during launch; restore only after reconciliation.
                    awaitValue(unpublishedClose, cleanupDeadline, "unpublished scenario reconciliation").getOrThrow()
                    check(SystemClock.elapsedRealtime() < cleanupDeadline) {
                        "Unpublished scenario close was not confirmed before absolute deadline $cleanupDeadline"
                    }
                } catch (cleanupError: Throwable) {
                    Log.e(TAG, "Unpublished scenario cleanup unconfirmed", cleanupError)
                    if (cleanupError !== bodyError) cleanupErrors.add(cleanupError)
                }
            }

            try {
                runOnMainBeforeDeadline(main, cleanupDeadline, "restore Prevent Gesture Exit session and key") {
                    val sessionError = runCatching {
                        SessionHost.setPreventGestureExit(context, originalSessionRequested)
                    }.exceptionOrNull()
                    try {
                        val editor = prefs.edit()
                        if (hadFeatureKey && originalFeatureValue != null) {
                            editor.putBoolean(KEY_PREVENT_GESTURE_EXIT, originalFeatureValue)
                        } else {
                            editor.remove(KEY_PREVENT_GESTURE_EXIT)
                        }
                        check(SystemClock.elapsedRealtime() < cleanupDeadline) {
                            "SharedPreferences restore deadline already elapsed"
                        }
                        check(editor.commit()) { "Failed to commit restored SharedPreferences key state" }
                    } catch (prefsRestoreError: Throwable) {
                        if (sessionError == null) throw prefsRestoreError
                        if (prefsRestoreError !== sessionError) sessionError.addSuppressed(prefsRestoreError)
                    }
                    if (sessionError != null) throw sessionError
                }
            } catch (restoreError: Throwable) {
                Log.e(TAG, "Original Prevent Gesture Exit session/key restoration unconfirmed", restoreError)
                cleanupErrors.add(restoreError)
            }

            originalStandbyTheme?.let { theme ->
                try {
                    val app = context.applicationContext as MiraxApp
                    runBlocking { app.standbyThemeSettings.setTheme(theme) }
                } catch (themeRestoreError: Throwable) {
                    Log.e(TAG, "Original standby theme restoration unconfirmed", themeRestoreError)
                    if (themeRestoreError !== bodyError) cleanupErrors.add(themeRestoreError)
                }
            }

            try {
                scope.cancel()
            } catch (cancelError: Throwable) {
                Log.e(TAG, "Failed to cancel test coroutine scope", cancelError)
                cleanupErrors.add(cancelError)
            }

            if (cleanupErrors.isNotEmpty()) {
                if (bodyError != null) {
                    cleanupErrors.forEach { bodyError.addSuppressed(it) }
                } else {
                    val primary = cleanupErrors.first()
                    for (i in 1 until cleanupErrors.size) {
                        primary.addSuppressed(cleanupErrors[i])
                    }
                    throw primary
                }
            }
            assertThat(Process.myUid()).isEqualTo(initialUid)
        }
    }

    /** Poll off MAIN while keeping foreground readiness, entry, and assertions in the same callback. */
    private fun withAdvanced(
        scenario: ActivityScenario<MainActivity>,
        workDeadline: Long,
        checkWorkAdmission: (String) -> Unit,
        action: (MainActivity) -> Unit,
    ) {
        val pollEnd = minOf(workDeadline, SystemClock.elapsedRealtime() + 5_000L)
        var last = "no Main callback"
        while (true) {
            val remaining = pollEnd - SystemClock.elapsedRealtime()
            check(remaining > 0L) { "Advanced entry timed out: $last" }
            checkWorkAdmission("Poll Advanced entry")
            var ready = false
            awaitActivityAction(scenario, remaining) { activity ->
                checkWorkAdmission("Settings activity callback")
                val stage = ActivityLifecycleMonitorRegistry.getInstance().getLifecycleStageOf(activity)
                val current = activity.isCurrentInstance()
                val focused = activity.hasWindowFocus()
                val finishing = activity.isFinishing
                val theme = activity.standbyTheme
                val page = activity.page
                val menuButton = activity.findViewById<View>(R.id.menuButton)
                val menu = when {
                    menuButton == null -> "missing"
                    menuButton.isShown -> "shown"
                    else -> "not-shown"
                }
                val switchShown = activity.window.decorView
                    .findViewWithTag<MaterialSwitch>(TAG_PREVENT_GESTURE_EXIT)?.isShown == true
                last = "stage=$stage current=$current focus=$focused finishing=$finishing " +
                    "theme=$theme page=$page menu=$menu switchShown=$switchShown"
                if (stage != Stage.RESUMED || !current || !focused || finishing) return@awaitActivityAction
                if (page == StandbyDestination.ADVANCED) {
                    if (!switchShown) return@awaitActivityAction
                } else {
                    if (theme != StandbyThemeId.LEGACY || menuButton == null || !menuButton.isShown) {
                        return@awaitActivityAction
                    }
                    navigateFromLegacyMenu(activity, menuButton, checkWorkAdmission)
                }
                action(activity)
                ready = true
            }
            if (ready) return
            SystemClock.sleep(50L)
        }
    }

    private fun navigateFromLegacyMenu(
        activity: MainActivity,
        menuButton: View,
        checkWorkAdmission: (String) -> Unit,
    ) {
        check(PictureActivity.current() == null) { "PictureActivity must not be present during navigation" }
        checkWorkAdmission("Open settings drawer")
        check(menuButton.performClick()) { "menuButton click refused" }

        val label = activity.getString(R.string.nav_advanced)
        val matches = ArrayList<View>()
        activity.window.decorView.findViewsWithText(matches, label, View.FIND_VIEWS_WITH_CONTENT_DESCRIPTION)
        val advancedCard = checkNotNull(matches.firstOrNull {
            it.contentDescription?.toString() == label && it.isClickable && it.isShown
        }) {
            "Clickable and shown nav_advanced menu card not found"
        }
        checkWorkAdmission("Open Advanced settings")
        check(advancedCard.performClick()) { "nav_advanced click refused" }
    }

    /** Queue one MAIN operation. Removing it cannot stop an action already running. */
    private fun runOnMainBeforeDeadline(main: Handler, deadlineMs: Long, label: String, action: () -> Unit) {
        check(SystemClock.elapsedRealtime() < deadlineMs) { "$label deadline already elapsed" }
        val done = CompletableDeferred<Result<Unit>>()
        val mutation = Runnable {
            val outcome = runCatching {
                check(SystemClock.elapsedRealtime() < deadlineMs) { "$label expired before MAIN started" }
                action()
                check(SystemClock.elapsedRealtime() < deadlineMs) { "$label completed after its absolute deadline" }
            }
            done.complete(outcome)
            outcome.exceptionOrNull()?.let { Log.e(TAG, "operation=$label failed on MAIN", it) }
        }
        check(main.post(mutation)) { "MAIN rejected $label" }
        try {
            awaitValue(done, deadlineMs, label).getOrThrow()
            check(SystemClock.elapsedRealtime() < deadlineMs) { "$label was not confirmed before its absolute deadline" }
        } finally {
            main.removeCallbacks(mutation)
        }
    }

    /** Drain queued MAIN work within the recovery barrier budget. */
    private fun awaitMainRecoveryBarrier(main: Handler, deadlineMs: Long) {
        val barrierDeadline = minOf(deadlineMs, SystemClock.elapsedRealtime() + MAIN_BARRIER_TIMEOUT_MS)
        check(SystemClock.elapsedRealtime() < barrierDeadline) { "Scenario cleanup deadline already elapsed" }
        val ready = CompletableDeferred<Unit>()
        check(main.post { ready.complete(Unit) }) { "MAIN rejected recovery barrier" }
        awaitValue(ready, barrierDeadline, "MAIN recovery barrier")
    }

    /** One launch admission and one transfer of its exact scenario. */
    private sealed interface ScenarioLaunch {
        data object NotStarted : ScenarioLaunch
        data object Launching : ScenarioLaunch
        class Published(val scenario: ActivityScenario<MainActivity>) : ScenarioLaunch
        data object Terminal : ScenarioLaunch
    }

    private fun <T> bounded(
        scope: CoroutineScope,
        deadlineMs: Long,
        label: String,
        action: () -> T,
    ): T {
        check(SystemClock.elapsedRealtime() < deadlineMs) { "$label deadline already elapsed" }
        val result = CompletableDeferred<Result<T>>()
        scope.launch(Dispatchers.IO) {
            val outcome = runCatching(action)
            result.complete(outcome)
            outcome.exceptionOrNull()?.let {
                Log.e(TAG, "operation=$label failed at elapsedMs=${SystemClock.elapsedRealtime()}", it)
            }
        }
        return awaitValue(result, deadlineMs, label).getOrThrow()
    }

    private fun <T> awaitValue(value: Deferred<T>, deadlineMs: Long, label: String): T = runBlocking {
        val remaining = deadlineMs - SystemClock.elapsedRealtime()
        check(remaining > 0L) { "$label deadline already elapsed" }
        try {
            withTimeout(remaining) { value.await() }
        } catch (error: TimeoutCancellationException) {
            throw AssertionError("$label exceeded absolute deadline $deadlineMs", error)
        }
    }

    companion object {
        private const val TAG = "PreventGestureExitSettingsTest"
        private const val PREFS_NAME = "mirax_session"
        private const val KEY_PREVENT_GESTURE_EXIT = "prevent_gesture_exit"
        private const val TAG_PREVENT_GESTURE_EXIT = "prevent-gesture-exit"
        private const val TAG_PREVENT_GESTURE_EXIT_STATUS = "prevent-gesture-exit-status"
        private const val WORK_TIMEOUT_MS = 25_000L
        private const val CLEANUP_TIMEOUT_MS = 40_000L
        private const val MAIN_BARRIER_TIMEOUT_MS = 2_000L
    }
}
