package me.trinitrix.mirax.gesture

import android.app.Application
import android.content.pm.PackageManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.IInterface
import android.os.Looper
import android.os.Process
import android.os.SystemClock
import android.util.Log
import android.view.View
import android.view.ViewParent
import android.view.Window
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.google.common.truth.Truth.assertThat
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import me.trinitrix.mirax.ui.home.MainActivity
import me.trinitrix.mirax.MiraxApp
import me.trinitrix.mirax.baseline.DeviceBaselineRule
import me.trinitrix.mirax.baseline.Preconditions
import me.trinitrix.mirax.data.standby.theme.StandbyThemeId
import me.trinitrix.mirax.gesture.GestureLeaseUserService
import me.trinitrix.mirax.gesture.internal.GestureProtectionController
import me.trinitrix.mirax.gesture.internal.GestureProtectionController.RetirementTrace
import me.trinitrix.mirax.gesture.internal.GestureProtectionController.RetirementTrace.Point
import me.trinitrix.mirax.gesture.internal.GestureProtectionController.State
import me.trinitrix.mirax.host.PrivilegeProbe
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.lsposed.hiddenapibypass.HiddenApiBypass
import rikka.shizuku.Shizuku

/**
 * Real App-UID component capability checks, not Advanced/Projection/Windows acceptance.
 *
 * Controller execution requires an external 60,000ms guardian and owned native snapshots already running.
 * Each controller case has an independent off-main 45,000ms close TTL. The watchdog mode is selected
 * with `-e pgeWatchdogMode shizuku` (default) or `-e pgeWatchdogMode root-helper`; an absent root
 * fixture skips the root-only checks. Nothing grants permission, borrows privilege, or injects input.
 * Framework launch/runOnMainSync only arrange the ordinary Activity and marshal H MAIN work.
 * NORMAL CLOSED is local ownership. The stall case records the client FD and receiver, then RENDERER_RETIRED or NEVER_CREATED.
 */
@RunWith(AndroidJUnit4::class)
class GestureProtectionCapabilityDeviceTest {
    @get:Rule
    val baseline = DeviceBaselineRule("gesture-capability")

    /** Reads real declarations under ordinary App UID without creating a controller, root, or lease. */
    @Test
    fun platformSessionDeclarationsMatchSupportedSdk() {
        check(Process.myUid() >= 10_000 && Application.getProcessName() == "me.trinitrix.mirax")
        val platform = GesturePlatformContract.resolve(Build.VERSION.SDK_INT)
        val actual = platform.session.owner.declaredMethods
        val expected = platform.session.methods
        assertThat(expected).isNotEmpty()
        expected.forEach { declaration ->
            val sameName = actual.filter { it.name == declaration.name }
            assertThat(sameName).hasSize(1)
            val method = sameName.single()
            assertThat(method.returnType.name).isEqualTo(declaration.returnType)
            assertThat(method.parameterTypes.map { it.name }).isEqualTo(declaration.parameterTypes)
        }
    }

    private enum class WatchdogSource { SHIZUKU, ROOT_HELPER }

    /** @return The explicitly selected and verified watchdog source, never an alternate source. */
    private fun requireWatchdogSource(): WatchdogSource = when (
        val mode = InstrumentationRegistry.getArguments().getString("pgeWatchdogMode", "shizuku")
    ) {
        "shizuku" -> {
            assertThat(Shizuku.pingBinder()).isTrue()
            assertThat(Shizuku.checkSelfPermission()).isEqualTo(PackageManager.PERMISSION_GRANTED)
            val uid = Shizuku.getUid()
            assertThat(uid).isIn(GestureLeaseUserService.ALLOWED_SERVICE_UIDS)
            Log.i(TAG, "verified_watchdog_mode=SHIZUKU shizukuBinder=true granted=true uid=$uid")
            WatchdogSource.SHIZUKU
        }
        "root-helper" -> {
            val uid = PrivilegeProbe.helperUid()
            Preconditions.require(uid != null, "No live Helper fixture for the root-only case")
            assertThat(uid).isEqualTo(0)
            assertThat(Shizuku.pingBinder()).isFalse()
            Log.i(TAG, "verified_watchdog_mode=ROOT_HELPER shizukuBinder=false uid=$uid")
            WatchdogSource.ROOT_HELPER
        }
        else -> error("Unknown pgeWatchdogMode: $mode")
    }

    /**
     * Checks the selected privileged watchdog source while preserving the ordinary App identity.
     *
     * Creates no controller, root, lease, or Activity; never requests grants or uses UiAutomation.
     */
    @Test
    fun expectedWatchdogSourcePreservesOrdinaryAppIdentity() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext
        val appUid = Process.myUid()
        assertThat(appUid).isAtLeast(10_000)
        assertThat(appUid).isEqualTo(context.applicationInfo.uid)
        assertThat(context.packageName).isEqualTo("me.trinitrix.mirax")
        assertThat(Application.getProcessName()).isEqualTo(context.packageName)
        assertThat(context.packageManager.getPackagesForUid(appUid)?.singleOrNull())
            .isEqualTo(context.packageName)
        val source = requireWatchdogSource()
        assertThat(Process.myUid()).isEqualTo(appUid)
        assertThat(context.applicationInfo.uid).isEqualTo(appUid)
        Log.i(TAG, "pregranted_watchdog_capability pid=${Process.myPid()} appUid=$appUid source=$source")
    }

    /** A short real attachment/renewal/close must preserve the preexisting ordinary H/S0 identities. */
    @Test
    fun realControllerAttachAndClosePreservesOrdinaryHostSession() {
        exerciseController(stallMain = false)
    }

    /** A 4,000ms MAIN stall must retire the client channel during the stall, by 3,500ms. */
    @Test
    fun mainStallTerminatesWithin3500msAndPreservesOrdinaryHostSession() {
        exerciseController(stallMain = true)
    }

    /** Actual ordinary objects read from the already attached Activity, never a newly opened Session. */
    private data class OrdinaryIdentity(
        val pid: Int,
        val uid: Int,
        val activity: MainActivity,
        val window: Window,
        val decor: View,
        val root: ViewParent,
        val session: IInterface,
        val sessionBinder: IBinder,
        val activityToken: IBinder,
        val windowToken: IBinder,
    )

    /** Timestamped public controller observation; the stall marker is sampled on this non-main reader. */
    private data class Observation(val state: State, val elapsedMs: Long, val mainStalled: Boolean)

    /** Actual latch exit, including early release/interruption rather than an invented four-second wait. */
    private data class StallExit(val elapsedMs: Long, val releasedEarly: Boolean, val failure: Throwable?)

    /** Full native-probe delivery time, not the probe's earlier entry timestamp. */
    private data class NativeCompletion(val elapsedMs: Long, val proved: Boolean)

    /** Bounded own-process stack sample; its real sample times are never labelled as cutoff times. */
    private data class CutoffStacks(val cutoffMs: Long, val startedMs: Long, val finishedMs: Long,
        val mainHeldAtStart: Boolean, val mainHeldAtEnd: Boolean, val lines: List<String>)

    /** Only exact own-thread identities are selected, never names or foreign process stacks. */
    private enum class StackRole { MAIN, ROOT_OWNER, TERMINAL, DEATH_DISPATCH }

    /**
     * Runs one new controller/scenario, never retrying an unavailable or retiring G.
     *
     * @param stallMain Whether this case additionally blocks MAIN with the bounded latch.
     */
    private fun exerciseController(stallMain: Boolean) {
        check(Looper.myLooper() !== Looper.getMainLooper()) { "Test must run off H MAIN" }
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext.applicationContext
        val run = "${if (stallMain) "stall" else "normal"}-${UUID.randomUUID()}"
        val caseStart = SystemClock.elapsedRealtime()
        val workDeadline = caseStart + 25_000L
        val cleanupDeadline = caseStart + 40_000L
        val ttlDeadline = caseStart + SAFETY_TTL_MS
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val ending = AtomicBoolean(false)
        val ttlExpired = AtomicBoolean(false)
        val mainStalled = AtomicBoolean(false)
        val releaseMain = CountDownLatch(1)
        val main = Handler(Looper.getMainLooper())
        val scenarioOwner = AtomicReference<ActivityScenario<MainActivity>?>(null)
        val launchInFlight = AtomicBoolean(false)
        val retirementTrace = if (stallMain) RetirementTrace() else null
        val probeDiagnostic = if (stallMain) HostRootNativeRetirementProbe.Diagnostic() else null
        val retirementProbeFailure = if (stallMain) AtomicReference<Throwable?>(null) else null
        val helperSpawnAttempted = AtomicBoolean(false)
        val helper = object : HelperGestureTransport by SocketHelperGestureTransport {
            override fun spawnGestureLease(slot: BrokerSlot, tag: String, nonce: String): String {
                helperSpawnAttempted.set(true)
                return SocketHelperGestureTransport.spawnGestureLease(slot, tag, nonce)
            }
        }
        val bindings = AndroidGestureActivationBindings(context, retirementTrace, { View(it) }, helper)
        val controller = GestureProtectionController(bindings)
        val terminal = CompletableDeferred<Observation>()
        val ttl = scope.launch {
            delay((ttlDeadline - SystemClock.elapsedRealtime()).coerceAtLeast(0L))
            ttlExpired.set(true)
            ending.set(true)
            runCatching { controller.close() }.onFailure { Log.e(TAG, "run=$run safety TTL close failed", it) }
            phase(run, "safety_ttl deadline=$ttlDeadline", controller.state.value)
        }
        val observer = scope.launch(start = CoroutineStart.UNDISPATCHED) {
            controller.state.collect { state ->
                val observation = Observation(state, SystemClock.elapsedRealtime(), mainStalled.get())
                if (state.epoch > 0L && (state is State.Unavailable || state is State.Closed)) {
                    terminal.complete(observation)
                }
                phase(run, "state observedMs=${observation.elapsedMs}", state)
            }
        }
        var stallCallback: Runnable? = null
        var primaryFailure: Throwable? = null
        var cleanupFailure: Throwable? = null
        var cutoffSample: CompletableDeferred<Unit>? = null
        var cutoffSampleDeadline = workDeadline
        val cutoffStacks = AtomicReference<CutoffStacks?>(null)
        var originalStandbyTheme: StandbyThemeId? = null

        try {
            val setupDeadline = minOf(workDeadline, caseStart + 10_000L)
            val expectedSource = bounded(scope, setupDeadline, "pregranted environment") {
                check(GestureSessionProcess.supportsSdk(Build.VERSION.SDK_INT)) { "Platform is below minSdk 34" }
                check(context.packageName == "me.trinitrix.mirax" &&
                    Application.getProcessName() == context.packageName &&
                    Process.myUid() == context.applicationInfo.uid) { "Ordinary target App-UID H required" }
                // MainActivity may request Shizuku itself; verify the mode before launching it.
                val source = requireWatchdogSource()
                check(HiddenApiBypass.addHiddenApiExemptions("Landroid/view/ViewRootImpl;")) {
                    "Read-only ordinary root/session reflection unavailable"
                }
                source
            }
            val scenario = bounded(scope, setupDeadline, "ordinary MainActivity launch") {
                launchInFlight.set(true)
                try {
                    check(!ending.get() && SystemClock.elapsedRealtime() < setupDeadline) { "Launch admission expired" }
                    // Pin LEGACY standby so launch avoids the animated default theme.
                    val capturedTheme = runBlocking { MiraxApp.instance.standbyThemeSettings.current() }
                    originalStandbyTheme = capturedTheme
                    runBlocking { MiraxApp.instance.standbyThemeSettings.setTheme(StandbyThemeId.LEGACY) }
                    val owned = ActivityScenario.launch(MainActivity::class.java)
                    scenarioOwner.set(owned)
                    if (ending.get() || SystemClock.elapsedRealtime() >= setupDeadline) {
                        ending.set(true)
                        releaseMain.countDown()
                        try {
                            closeScenario(scope, scenarioOwner, main, cleanupDeadline)
                        } catch (error: Throwable) {
                            Log.e(TAG, "run=$run late scenario cleanup failed; external guardian required", error)
                        }
                        error("Ordinary Activity launch returned after terminal intent/deadline")
                    }
                    owned
                } finally {
                    launchInFlight.set(false)
                }
            }
            val before = ordinaryIdentity(scope, setupDeadline, scenario)
            logIdentity(run, "ordinary_before_start", before, controller.state.value)
            val startDeadline = minOf(workDeadline, SystemClock.elapsedRealtime() + 3_000L)
            bounded(scope, startDeadline, "H MAIN start") {
                val result = AtomicReference<Result<Unit>?>(null)
                instrumentation.runOnMainSync {
                    result.set(runCatching {
                        check(!ending.get() && SystemClock.elapsedRealtime() < startDeadline) { "Start admission expired" }
                        check(controller.state.value is State.Closed && controller.state.value.epoch == 0L) {
                            "Controller was not dormant"
                        }
                        check(controller.start()) { "Explicit activation was refused" }
                        if (ending.get() || SystemClock.elapsedRealtime() >= startDeadline) {
                            controller.close()
                            error("Late start reconciled after terminal intent/deadline")
                        }
                    })
                }
                requireNotNull(result.get()).getOrThrow()
            }
            val first = attachedState(controller, minOf(workDeadline, SystemClock.elapsedRealtime() + 5_000L))
            // Only the real Helper transport can publish a W following this spawn path.
            val actualSource = if (helperSpawnAttempted.get()) WatchdogSource.ROOT_HELPER else WatchdogSource.SHIZUKU
            assertThat(actualSource).isEqualTo(expectedSource)
            phase(run, "attached watchdogSource=$actualSource", first)
            val renewed = attachedState(controller, minOf(workDeadline, SystemClock.elapsedRealtime() + 2_000L),
                afterDeadline = first.effectiveDeadlineMs)
            assertThat(renewed.epoch).isEqualTo(first.epoch)
            assertThat(renewed.effectiveDeadlineMs).isGreaterThan(first.effectiveDeadlineMs)
            phase(run, "authoritative_deadline_advanced", renewed)

            if (stallMain) {
                val armedHolder = AtomicReference<HostRootNativeRetirementProbe.Armed?>(null)
                val retired = CompletableDeferred<HostRootNativeRetirementProbe.Retired>()
                val nativeCompletion = AtomicReference<NativeCompletion?>(null)
                check(controller.watchRootRetirement { root ->
                    probeDiagnostic?.enter(HostRootNativeRetirementProbe.Diagnostic.Stage.RETIRE_CALLBACK)
                    try {
                        val armedShot = armedHolder.get()
                        val outcome = if (armedShot == null) {
                            HostRootNativeRetirementProbe.unproved("retirement before arm")
                        } else {
                            runCatching { armedShot.retire(root, Process.myPid()) }.getOrElse { error ->
                                val message = error.message
                                HostRootNativeRetirementProbe.unproved(
                                    if (message != null && message.startsWith("UNPROVED")) message
                                    else "UNPROVED retirement exception",
                                ).also { retirementProbeFailure?.compareAndSet(null, error) }
                            }
                        }
                        probeDiagnostic?.retain(outcome)
                        probeDiagnostic?.enter(HostRootNativeRetirementProbe.Diagnostic.Stage.DEFERRED_COMPLETE)
                        try {
                            if (!retired.isCompleted && retired.complete(outcome)) {
                                val delivered = SystemClock.elapsedRealtime()
                                probeDiagnostic?.noteDelivery(delivered)
                                nativeCompletion.set(NativeCompletion(delivered, outcome.proved))
                            }
                        } finally {
                            probeDiagnostic?.exit(HostRootNativeRetirementProbe.Diagnostic.Stage.DEFERRED_COMPLETE)
                        }
                    } finally {
                        probeDiagnostic?.exit(HostRootNativeRetirementProbe.Diagnostic.Stage.RETIRE_CALLBACK)
                    }
                }) { "Attached root rejected the retirement probe" }
                val armedDeferred = CompletableDeferred<HostRootNativeRetirementProbe.Armed>()
                check(controller.inspectRoot { root ->
                    runCatching {
                        check(root !== before.root) { "UNPROVED retirement probe received the MainActivity root" }
                        HostRootNativeRetirementProbe.arm(Process.myPid(), root, probeDiagnostic)
                    }.fold(
                        { shot ->
                            armedHolder.set(shot)
                            armedDeferred.complete(shot)
                        },
                        armedDeferred::completeExceptionally,
                    )
                }) { "Root owner rejected the pre-stall native arm" }
                val armDeadline = minOf(workDeadline, SystemClock.elapsedRealtime() + 2_000L)
                val armedShot = awaitValue(armedDeferred, armDeadline, "owner-thread native arm")
                assertThat(armedShot.fdCountWhileArmed).isAtLeast(1)
                assertThat(armedShot.dupReleased).isTrue()
                assertThat(armedShot.oracleMode).isAnyOf(
                    HostRootNativeRetirementProbe.RENDERER_RETIRED,
                    HostRootNativeRetirementProbe.NEVER_CREATED,
                )
                if (armedShot.oracleMode == HostRootNativeRetirementProbe.NEVER_CREATED) {
                    assertThat(armedShot.beforeRendererNull).isTrue()
                    assertThat(armedShot.flagHwClear).isTrue()
                    assertThat(armedShot.requestedBefore).isFalse()
                    assertThat(armedShot.acceleratedBefore).isFalse()
                } else {
                    assertThat(armedShot.beforeRendererNull).isFalse()
                }
                val began = CompletableDeferred<Long>()
                val exited = CompletableDeferred<StallExit>()
                val queueDeadline = minOf(workDeadline, SystemClock.elapsedRealtime() + 2_000L)
                val callback = Runnable {
                    if (ending.get() || SystemClock.elapsedRealtime() >= queueDeadline || controller.state.value !is State.Attached) {
                        began.completeExceptionally(AssertionError("MAIN stall admission unavailable/expired"))
                        return@Runnable
                    }
                    val start = SystemClock.elapsedRealtime()
                    val end = start + MAIN_STALL_MS
                    mainStalled.set(true)
                    began.complete(start)
                    phase(run, "main_stall_begin start=$start end=$end", controller.state.value)
                    val wait = runCatching {
                        val remaining = (end - SystemClock.elapsedRealtime()).coerceAtLeast(0L)
                        releaseMain.await(remaining, TimeUnit.MILLISECONDS)
                    }
                    mainStalled.set(false)
                    val exit = StallExit(SystemClock.elapsedRealtime(), wait.getOrDefault(false), wait.exceptionOrNull())
                    exited.complete(exit)
                    phase(run, "main_stall_end start=$start end=${exit.elapsedMs} releasedEarly=${exit.releasedEarly}", controller.state.value)
                    exit.failure?.let { Log.e(TAG, "run=$run MAIN latch failed", it) }
                }
                stallCallback = callback
                check(main.post(callback)) { "MAIN rejected the bounded stall" }
                val start = awaitValue(began, queueDeadline, "MAIN stall start")
                val bound = start + TERMINAL_BOUND_MS
                probeDiagnostic?.noteCutoff(bound)
                val trace = requireNotNull(retirementTrace)
                val sample = CompletableDeferred<Unit>()
                val sampleDeadline = minOf(workDeadline, start + MAIN_STALL_MS + 1_000L)
                cutoffSample = sample
                cutoffSampleDeadline = sampleDeadline
                scope.launch {
                    try {
                        while (SystemClock.elapsedRealtime() <= bound) {
                            delay((bound + 1L - SystemClock.elapsedRealtime()).coerceAtLeast(1L))
                        }
                        val completionReadStartMs = SystemClock.elapsedRealtime()
                        val completion = nativeCompletion.get()
                        val completionReadEndMs = SystemClock.elapsedRealtime()
                        probeDiagnostic?.notePostCutoffCompletionRead(completionReadStartMs, completionReadEndMs,
                            completion != null, completion?.elapsedMs, completion?.proved)
                        val fullProbeByCutoff = trace.snapshot().marks.any {
                            it.point == Point.FULL_PROBE_COMPLETION && it.elapsedMs <= bound
                        }
                        if (completion != null && completion.proved && completion.elapsedMs <= bound && fullProbeByCutoff) {
                            sample.complete(Unit)
                        } else {
                            check(SystemClock.elapsedRealtime() < sampleDeadline) { "Post-cutoff stack sampling admission expired" }
                            val captured = captureOwnedCutoffStacks(bound, mainStalled, trace)
                            cutoffStacks.set(captured)
                            sample.complete(Unit)
                        }
                    } catch (error: Exception) {
                        sample.completeExceptionally(error)
                    }
                }
                probeDiagnostic?.enter(HostRootNativeRetirementProbe.Diagnostic.Stage.READER_AWAIT)
                val native = try {
                    awaitValue(retired, bound, "native client retirement during MAIN stall")
                } catch (error: Throwable) {
                    probeDiagnostic?.noteReaderTimeout()
                    throw error
                }
                probeDiagnostic?.exit(HostRootNativeRetirementProbe.Diagnostic.Stage.READER_AWAIT)
                val receipt = "${native.evidence()} mainHeld=${mainStalled.get()} elapsedMs=${native.elapsedMs}"
                phase(run, "native_retired $receipt", controller.state.value)
                assertThat(mainStalled.get()).isTrue()
                assertThat(native.elapsedMs).isAtLeast(start)
                assertThat(native.elapsedMs).isAtMost(bound)
                assertThat(native.receiverCleared).isTrue()
                assertThat(native.receiverPtrZero).isTrue()
                assertThat(native.nameCleared).isTrue()
                assertThat(native.inodeCount).isEqualTo(0)
                assertThat(native.proved).isTrue()
                assertThat(requireNotNull(probeDiagnostic).retained()).isSameInstanceAs(native)
                assertThat(native.detail).isEqualTo("ok")
                assertThat(receipt).contains("oracleMode=${native.oracleMode}")
                assertThat(receipt).contains("flagHwClear=")
                assertThat(receipt).contains("beforeRendererNull=")
                assertThat(receipt).contains("afterRendererNull=")
                assertThat(receipt).contains("requestedBefore=")
                assertThat(receipt).contains("requestedAfter=")
                assertThat(receipt).contains("acceleratedBefore=")
                assertThat(receipt).contains("acceleratedAfter=")
                assertThat(receipt).contains("receiverPtrZero=true")
                assertThat(receipt).contains("inodeCount=0")
                assertThat(receipt).contains("dupReleased=true")
                assertThat(receipt).contains("mainHeld=true")
                assertThat(receipt).contains("detail=ok")
                when (native.oracleMode) {
                    HostRootNativeRetirementProbe.RENDERER_RETIRED -> {
                        val beforeProxy = checkNotNull(native.proxyBefore)
                        val afterProxy = checkNotNull(native.proxyAfter)
                        assertThat(beforeProxy).isNotEqualTo(0L)
                        assertThat(afterProxy).isEqualTo(0L)
                        assertThat(native.proxyZero).isEqualTo(true)
                        assertThat(receipt).contains("proxyZero=true")
                    }
                    HostRootNativeRetirementProbe.NEVER_CREATED -> {
                        assertThat(native.proxyBefore).isNull()
                        assertThat(native.proxyAfter).isNull()
                        assertThat(native.proxyZero).isNull()
                        assertThat(native.beforeRendererNull).isTrue()
                        assertThat(native.afterRendererNull).isTrue()
                        assertThat(native.flagHwClear).isTrue()
                        assertThat(native.requestedBefore).isFalse()
                        assertThat(native.requestedAfter).isFalse()
                        assertThat(native.acceleratedBefore).isFalse()
                        assertThat(native.acceleratedAfter).isFalse()
                        assertThat(receipt).doesNotContain("proxyZero=")
                        assertThat(receipt).contains("proxyBefore=")
                        assertThat(receipt).contains("proxyAfter=")
                    }
                    else -> throw AssertionError("UNPROVED oracle mode ${native.oracleMode}")
                }
                val observation = try {
                    awaitValue(terminal, bound, "off-main terminal/death within3500ms")
                } catch (error: Throwable) {
                    phase(run, "terminal_bound_missed start=$start bound=$bound held=${mainStalled.get()}", controller.state.value)
                    throw error
                }
                val met = observation.elapsedMs >= start && observation.elapsedMs <= bound && observation.mainStalled
                phase(run, "terminal_bound met=$met start=$start bound=$bound observed=${observation.elapsedMs} held=${observation.mainStalled}",
                    observation.state)
                assertThat(met).isTrue()
                assertThat(observation.state.epoch).isEqualTo(first.epoch)
                val unavailable = observation.state as? State.Unavailable
                    ?: throw AssertionError("Expected peer death, not ${observation.state}")
                assertThat(unavailable.failure.reason).isEqualTo(GestureProtectionController.Reason.BINDING_LOST)
                val exit = awaitValue(exited, minOf(workDeadline, start + MAIN_STALL_MS + 1_000L), "bounded MAIN stall exit")
                exit.failure?.let { throw AssertionError("MAIN latch failed", it) }
                assertThat(exit.releasedEarly).isFalse()
                assertThat(exit.elapsedMs - start).isAtLeast(MAIN_STALL_MS)
                assertThat(observation.elapsedMs).isLessThan(exit.elapsedMs)
                assertThat(native.elapsedMs).isLessThan(exit.elapsedMs)
            }

            controller.close()
            val closed = closedRootState(controller, minOf(workDeadline, SystemClock.elapsedRealtime() + 6_000L))
            assertThat(closed.epoch).isEqualTo(first.epoch)
            if (!stallMain) {
                val stopped = closed as? State.Closed ?: throw AssertionError("Normal close became $closed")
                assertThat(stopped.reason).isEqualTo(GestureProtectionController.Reason.STOPPED)
            }
            phase(run, "actual_local_root_closed", closed)
            val after = ordinaryIdentity(scope, minOf(workDeadline, SystemClock.elapsedRealtime() + 2_000L), scenario)
            logIdentity(run, "ordinary_after_local_close", after, closed)
            assertSameOrdinaryIdentity(before, after)
            assertThat(ttlExpired.get()).isFalse()
        } catch (error: Throwable) {
            primaryFailure = error
            Log.e(TAG, "run=$run capability case failed", error)
            throw error
        } finally {
            ending.set(true)

            fun cleanup(label: String, action: () -> Unit): Boolean = try {
                action()
                true
            } catch (error: Throwable) {
                Log.e(TAG, "run=$run cleanup=$label failed", error)
                val primary = primaryFailure
                val priorCleanup = cleanupFailure
                if (primary != null) primary.addSuppressed(error)
                else if (priorCleanup != null) priorCleanup.addSuppressed(error)
                else cleanupFailure = error
                false
            }

            // Sample off MAIN after the absolute cutoff before the existing failure cleanup releases its latch.
            cleanup("post-cutoff own-thread sample") {
                cutoffSample?.let { sample ->
                    awaitValue(sample, cutoffSampleDeadline, "post-cutoff own-thread sample")
                }
            }
            releaseMain.countDown()
            cleanup("owned stall callback removal") { stallCallback?.let { main.removeCallbacks(it) } }
            cleanup("controller close") { controller.close() }
            cleanup("actual local root") {
                val state = controller.state.value
                if (state.epoch > 0L) {
                    closedRootState(controller, minOf(cleanupDeadline, SystemClock.elapsedRealtime() + 6_000L))
                }
                phase(run, "finally_controller", controller.state.value)
            }
            // Never enter scenario.close while the deliberate MAIN stall can still be holding the queue.
            val scenarioClosed = cleanup("exact scenario close / MAIN recovery barrier") {
                closeScenario(scope, scenarioOwner, main, cleanupDeadline)
            }
            if (!scenarioClosed || launchInFlight.get()) {
                phase(run, "scenario_cleanup_incomplete_guardian_required", controller.state.value)
            }
            observer.cancel()
            cleanup("bounded native diagnostic dump") {
                // Late outcome stays in this dump. It must not emit native_retired or replace the cutoff failure.
                retirementTrace?.let { trace -> dumpNativeDiagnostics(run, trace, cutoffStacks.get(), probeDiagnostic) }
                retirementProbeFailure?.get()?.let { Log.e(TAG, "run=$run native retirement probe failed", it) }
                probeDiagnostic?.selfCheck()
            }
            originalStandbyTheme?.let { theme ->
                cleanup("restore standby theme") {
                    runBlocking { MiraxApp.instance.standbyThemeSettings.setTheme(theme) }
                }
            }
            if (primaryFailure == null && cleanupFailure == null && scenarioClosed && !launchInFlight.get()) {
                ttl.cancel()
                scope.cancel()
            }
            if (primaryFailure == null) cleanupFailure?.let { throw it }
        }
    }

    /**
     * Samples exact own H MAIN/root and recorded terminal/death-dispatch Java thread identities once.
     *
     * @param cutoffMs Existing absolute native-retirement cutoff; sampling must start strictly later.
     * @param mainStalled Actual latch-held observation, not a reconstructed deadline claim.
     * @param trace Shared bounded production-path marks used only to select owned Java thread IDs.
     * @return Bounded selected stacks with real per-thread sampling times and honest omissions.
     */
    private fun captureOwnedCutoffStacks(cutoffMs: Long, mainStalled: AtomicBoolean, trace: RetirementTrace): CutoffStacks {
        check(Looper.myLooper() !== Looper.getMainLooper()) { "Stack sampling must run off H MAIN" }
        val startedMs = SystemClock.elapsedRealtime()
        check(startedMs > cutoffMs) { "Stack sampling before/at native cutoff is forbidden" }
        val heldAtStart = mainStalled.get()
        val mainThread = Looper.getMainLooper().thread
        val rootThread = AndroidGestureActivationBindings.peekRootHandler()?.looper?.thread
        val targets = linkedMapOf<Long, MutableSet<StackRole>>()
        fun select(threadId: Long, role: StackRole) { targets.getOrPut(threadId) { mutableSetOf() }.add(role) }
        select(mainThread.id, StackRole.MAIN)
        rootThread?.let { select(it.id, StackRole.ROOT_OWNER) }
        trace.snapshot().marks.forEach { mark ->
            when (mark.point) {
                Point.TERMINAL_CAS -> select(mark.threadId, StackRole.TERMINAL)
                Point.DEATH_DISPATCH_ENTER -> select(mark.threadId, StackRole.DEATH_DISPATCH)
                else -> Unit
            }
        }
        // Enumeration discovers identities only; stackTrace is read solely for selected own threads.
        var group = requireNotNull(Thread.currentThread().threadGroup)
        while (true) {
            val parent = group.parent ?: break
            group = parent
        }
        val threads = arrayOfNulls<Thread>(MAX_ENUMERATED_THREADS)
        val enumerated = group.enumerate(threads, true)
        val selected = targets.entries.take(MAX_NATIVE_STACK_THREADS)
        val lines = mutableListOf("selection total=${targets.size} omitted=${targets.size - selected.size} " +
            "enumerated=$enumerated enumerationAtCapacity=${enumerated == threads.size} rootOwnerPresent=${rootThread != null} " +
            "terminalMarked=${targets.values.any { StackRole.TERMINAL in it }} deathDispatchMarked=${targets.values.any { StackRole.DEATH_DISPATCH in it }}")
        selected.forEach { (threadId, roles) ->
            val thread = when (threadId) {
                mainThread.id -> mainThread
                rootThread?.id -> rootThread
                else -> threads.firstOrNull { it?.id == threadId }
            }
            val sampleStart = SystemClock.elapsedRealtime()
            val mainHeld = mainStalled.get()
            if (thread == null) {
                lines += "thread roles=$roles javaThreadId=$threadId sampleMs=$sampleStart mainHeld=$mainHeld missing=true"
            } else {
                try {
                    val frames = thread.stackTrace
                    lines += "thread roles=$roles javaThreadId=$threadId sampleStartMs=$sampleStart " +
                        "sampleEndMs=${SystemClock.elapsedRealtime()} mainHeldAtStart=$mainHeld mainHeldAtEnd=${mainStalled.get()} " +
                        "alive=${thread.isAlive} omittedFrames=${(frames.size - MAX_NATIVE_STACK_FRAMES).coerceAtLeast(0)}"
                    frames.take(MAX_NATIVE_STACK_FRAMES).forEach { frame -> lines += "frame javaThreadId=$threadId $frame" }
                } catch (error: Exception) {
                    lines += "thread roles=$roles javaThreadId=$threadId sampleStartMs=$sampleStart " +
                        "sampleEndMs=${SystemClock.elapsedRealtime()} mainHeldAtStart=$mainHeld mainHeldAtEnd=${mainStalled.get()} " +
                        "unavailable=${error.javaClass.name}"
                }
            }
        }
        return CutoffStacks(cutoffMs, startedMs, SystemClock.elapsedRealtime(), heldAtStart, mainStalled.get(), lines.toList())
    }

    /**
     * Emits diagnostics only after stall/failure and cleanup, never from a controller/root observer.
     *
     * @param run Existing run identity.
     * @param trace Fixed-capacity primitive-only marks; these lines are not native_retired or PASS.
     * @param stacks The single post-cutoff sample, null when full proof was delivered on time or sampling failed.
     * @param probe Stall-only stage record. Null for the ordinary close, which then does no extra clock work.
     */
    private fun dumpNativeDiagnostics(run: String, trace: RetirementTrace, stacks: CutoffStacks?,
        probe: HostRootNativeRetirementProbe.Diagnostic?) {
        val snapshot = trace.snapshot()
        probe?.dump { line -> Log.i(TAG, "run=$run $line") }
        Log.i(TAG, "run=$run native_diagnostic_trace count=${snapshot.marks.size} capacity=${RetirementTrace.CAPACITY} " +
            "dropped=${snapshot.dropped} inFlight=${snapshot.inFlight} clock=elapsedRealtime threadIdKind=java")
        snapshot.marks.forEachIndexed { index, mark ->
            Log.i(TAG, "run=$run native_diagnostic_mark index=$index point=${mark.point} elapsedMs=${mark.elapsedMs} javaThreadId=${mark.threadId}")
        }
        if (stacks == null) {
            Log.i(TAG, "run=$run native_diagnostic_stacks sample=none")
        } else {
            Log.i(TAG, "run=$run native_diagnostic_stacks cutoffMs=${stacks.cutoffMs} sampleStartMs=${stacks.startedMs} " +
                "sampleEndMs=${stacks.finishedMs} mainHeldAtStart=${stacks.mainHeldAtStart} mainHeldAtEnd=${stacks.mainHeldAtEnd}")
            stacks.lines.forEach { line -> Log.i(TAG, "run=$run native_diagnostic_stack $line") }
        }
    }

    /**
     * Closes only the acquired scenario after a bounded MAIN response; caller must release its latch first.
     * Framework close may cold-start its test activity, so callers retain the original case cleanup budget.
     *
     * @param scope Independent framework worker scope.
     * @param owner Exact scenario receipt, shared only to reconcile a late launch.
     * @param main H MAIN queue, never a privileged framework capability.
     * @param deadlineMs Absolute cleanup cutoff; no extension after failure.
     */
    private fun closeScenario(scope: CoroutineScope, owner: AtomicReference<ActivityScenario<MainActivity>?>,
        main: Handler, deadlineMs: Long) {
        val barrierDeadline = minOf(deadlineMs, SystemClock.elapsedRealtime() + 2_000L)
        check(SystemClock.elapsedRealtime() < barrierDeadline) { "Scenario cleanup deadline already elapsed" }
        val ready = CompletableDeferred<Unit>()
        check(main.post { ready.complete(Unit) }) { "MAIN rejected recovery barrier" }
        awaitValue(ready, barrierDeadline, "MAIN recovery barrier")
        owner.getAndSet(null)?.let { owned ->
            try {
                bounded(scope, deadlineMs, "exact scenario close") {
                    owned.close()
                }
            } catch (error: Throwable) {
                owner.compareAndSet(null, owned)
                throw error
            }
        }
    }

    /**
     * Reads only the already attached ordinary Activity/root session on MAIN, without a global getter.
     *
     * @param scope Independent worker scope for the standard framework call.
     * @param deadlineMs Absolute elapsedRealtime cutoff.
     * @param scenario Exact scenario owned by this case.
     * @return Genuine ordinary identity before or after activation.
     */
    private fun ordinaryIdentity(scope: CoroutineScope, deadlineMs: Long,
        scenario: ActivityScenario<MainActivity>): OrdinaryIdentity = bounded(scope, deadlineMs, "ordinary identity") {
        val result = AtomicReference<Result<OrdinaryIdentity>?>(null)
        scenario.onActivity { activity ->
            result.set(runCatching {
                check(!activity.isFinishing && !activity.isDestroyed) { "Ordinary Activity is no longer live" }
                val window = activity.window
                val decor = window.decorView
                check(decor.isAttachedToWindow) { "Ordinary decor is not attached" }
                val root = requireNotNull(decor.parent) { "Ordinary root is missing" }
                val type = Class.forName("android.view.ViewRootImpl")
                check(type.isInstance(root)) { "Ordinary decor parent is not a genuine ViewRootImpl" }
                val session = type.getDeclaredField("mWindowSession").apply { isAccessible = true }
                    .get(root) as? IInterface ?: error("Ordinary root Session S0 is missing")
                val binder = requireNotNull(session.asBinder())
                check(binder.isBinderAlive) { "Ordinary Session S0 is not live" }
                OrdinaryIdentity(Process.myPid(), Process.myUid(), activity, window, decor, root,
                    session, binder, requireNotNull(window.attributes.token),
                    requireNotNull(decor.windowToken))
            })
        }
        requireNotNull(result.get()).getOrThrow()
    }

    /**
     * @param before Actual pre-start identities.
     * @param after Actual post-close identities.
     */
    private fun assertSameOrdinaryIdentity(before: OrdinaryIdentity, after: OrdinaryIdentity) {
        assertThat(after.pid).isEqualTo(before.pid)
        assertThat(after.uid).isEqualTo(before.uid)
        assertThat(after.activity).isSameInstanceAs(before.activity)
        assertThat(after.window).isSameInstanceAs(before.window)
        assertThat(after.decor).isSameInstanceAs(before.decor)
        assertThat(after.root).isSameInstanceAs(before.root)
        assertThat(after.session).isSameInstanceAs(before.session)
        assertThat(after.sessionBinder).isSameInstanceAs(before.sessionBinder)
        assertThat(after.activityToken).isSameInstanceAs(before.activityToken)
        assertThat(after.windowToken).isSameInstanceAs(before.windowToken)
        assertThat(after.sessionBinder.isBinderAlive).isTrue()
    }

    /**
     * @param controller Actual unchanged controller.
     * @param deadlineMs Absolute elapsedRealtime cutoff.
     * @param afterDeadline Optional prior actual deadline; no client deadline is synthesized.
     * @return A real attached receipt, failing immediately on unavailability/closure.
     */
    private fun attachedState(controller: GestureProtectionController, deadlineMs: Long,
        afterDeadline: Long = 0L): State.Attached {
        val state = awaitState(controller, deadlineMs, "real attachment/renewal") {
            (it is State.Attached && it.effectiveDeadlineMs > afterDeadline) ||
                it is State.Unavailable || (it is State.Closed && it.epoch > 0L)
        }
        return state as? State.Attached ?: throw AssertionError("Real attachment unavailable: $state",
            (state as? State.Unavailable)?.failure?.cause)
    }

    /** @param state Public controller state. @return Its actual cleanup observation, if terminal. */
    private fun cleanupOf(state: State): GestureProtectionController.Cleanup? = when (state) {
        is State.Closed -> state.cleanup
        is State.Unavailable -> state.cleanup
        else -> null
    }

    /**
     * @param controller Actual unchanged controller; close intent is not treated as disposal.
     * @param deadlineMs Absolute elapsedRealtime cutoff. Pending must drain inside this same cutoff.
     * @return Terminal state only after the real root is CLOSED, pending is empty, and cleanup issues are empty.
     */
    private fun closedRootState(controller: GestureProtectionController, deadlineMs: Long): State {
        val state = awaitState(controller, deadlineMs, "actual local root close") {
            val cleanup = cleanupOf(it) ?: return@awaitState false
            when (cleanup.rootState) {
                HostRootLifetime.State.CLEANUP_FAILED -> true
                HostRootLifetime.State.CLOSED -> cleanup.pending.isEmpty()
                else -> false
            }
        }
        val cleanup = requireNotNull(cleanupOf(state))
        if (cleanup.rootState != HostRootLifetime.State.CLOSED || cleanup.pending.isNotEmpty()) {
            throw AssertionError("Actual root disposal failed: $state", cleanup.rootFailure)
        }
        cleanup.rootFailure?.let { throw AssertionError("Actual root retained a failure", it) }
        assertThat(cleanup.pending).isEmpty()
        assertThat(cleanup.issues).isEmpty()
        return state
    }

    /** @param run Unique log correlation. @param label Actual phase. @param state Public state observed now. */
    private fun phase(run: String, label: String, state: State) {
        Log.i(TAG, "run=$run phase=$label elapsedMs=${SystemClock.elapsedRealtime()} uptimeMs=${SystemClock.uptimeMillis()} " +
            "pid=${Process.myPid()} uid=${Process.myUid()} epoch=${state.epoch} state=$state")
    }

    /** @param run Unique correlation. @param label Phase. @param identity Actual objects. @param state Current state. */
    private fun logIdentity(run: String, label: String, identity: OrdinaryIdentity, state: State) {
        phase(run, "$label activity=${identity.activity} window=${identity.window} root=${identity.root} " +
            "S0=${identity.sessionBinder} activityToken=${identity.activityToken} windowToken=${identity.windowToken}", state)
    }

    /**
     * @param scope Worker scope; a timed-out framework operation is not claimed cancelled.
     * @param deadlineMs Absolute elapsedRealtime cutoff.
     * @param label Failure context.
     * @param action Standard blocking API work, never run on the waiting test thread or MAIN.
     * @return Actual result before the fixed cutoff, preserving the original exception.
     */
    private fun <T> bounded(scope: CoroutineScope, deadlineMs: Long, label: String, action: () -> T): T {
        check(SystemClock.elapsedRealtime() < deadlineMs) { "$label deadline already elapsed" }
        val result = CompletableDeferred<Result<T>>()
        scope.launch(Dispatchers.IO) {
            val outcome = runCatching(action)
            result.complete(outcome)
            outcome.exceptionOrNull()?.let { Log.e(TAG, "operation=$label failed at elapsedMs=${SystemClock.elapsedRealtime()}", it) }
        }
        return awaitValue(result, deadlineMs, label).getOrThrow()
    }

    /**
     * @param controller Actual public state source.
     * @param deadlineMs Absolute elapsedRealtime cutoff.
     * @param label Failure context.
     * @param predicate Required actual receipt, never a replacement lifecycle model.
     * @return First matching real state before the fixed cutoff.
     */
    private fun awaitState(controller: GestureProtectionController, deadlineMs: Long, label: String,
        predicate: (State) -> Boolean): State = runBlocking {
        val remaining = deadlineMs - SystemClock.elapsedRealtime()
        check(remaining > 0L) { "$label deadline already elapsed: ${controller.state.value}" }
        val state = try {
            withTimeout(remaining) { controller.state.first { predicate(it) } }
        } catch (error: TimeoutCancellationException) {
            throw AssertionError("$label exceeded absolute elapsedRealtime deadline $deadlineMs: ${controller.state.value}", error)
        }
        check(SystemClock.elapsedRealtime() <= deadlineMs) { "$label observed after cutoff: $state" }
        state
    }

    /**
     * @param value Real asynchronous observation/work result.
     * @param deadlineMs Absolute elapsedRealtime cutoff.
     * @param label Failure context.
     * @return Actual value before the cutoff; no timeout extension or cancellation join.
     */
    private fun <T> awaitValue(value: Deferred<T>, deadlineMs: Long, label: String): T = runBlocking {
        val remaining = deadlineMs - SystemClock.elapsedRealtime()
        check(remaining > 0L) { "$label deadline already elapsed" }
        val result = try {
            withTimeout(remaining) { value.await() }
        } catch (error: TimeoutCancellationException) {
            throw AssertionError("$label exceeded absolute elapsedRealtime deadline $deadlineMs", error)
        }
        check(SystemClock.elapsedRealtime() <= deadlineMs) { "$label observed after cutoff" }
        result
    }


    /**
     * One process-lifetime root looper. Cancel before the first post does not create it.
     * This test never quits that thread.
     */
    @Test
    fun rootOwnerStartsOnceAndCancelBeforeStartDoesNotCreateIt() {
        val before = AndroidGestureActivationBindings.peekRootHandler()
        val context = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext
        val bindings = AndroidGestureActivationBindings(context, contentFactory = { owner -> View(owner) })
        bindings.cancelRoot(GestureProtectionController.RootToken())
        if (before == null) {
            assertThat(AndroidGestureActivationBindings.peekRootHandler()).isNull()
        } else {
            assertThat(AndroidGestureActivationBindings.peekRootHandler()).isSameInstanceAs(before)
        }
        val first = AndroidGestureActivationBindings.ensureRootHandler()
        val second = AndroidGestureActivationBindings.ensureRootHandler()
        assertThat(second).isSameInstanceAs(first)
        if (before != null) assertThat(first).isSameInstanceAs(before)
        val thread = first.looper.thread
        assertThat(thread).isInstanceOf(HandlerThread::class.java)
        assertThat(thread.name).isEqualTo("mirax-gesture-root")
        assertThat(thread.isAlive).isTrue()
        val ran = CountDownLatch(1)
        assertThat(first.post { ran.countDown() }).isTrue()
        assertThat(ran.await(2, TimeUnit.SECONDS)).isTrue()
        assertThat(thread.isAlive).isTrue()
        assertThat(AndroidGestureActivationBindings.ensureRootHandler()).isSameInstanceAs(first)
    }

    companion object {
        private const val TAG = "GestureCapability"
        private const val MAX_ENUMERATED_THREADS = 256
        private const val MAX_NATIVE_STACK_THREADS = 16
        private const val MAX_NATIVE_STACK_FRAMES = 48
        private const val SAFETY_TTL_MS = 45_000L
        private const val MAIN_STALL_MS = 4_000L
        private const val TERMINAL_BOUND_MS = 3_500L
    }
}
