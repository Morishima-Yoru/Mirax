package me.trinitrix.mirax.ui.projection

import android.content.ComponentName
import android.hardware.display.DisplayManager
import android.os.ParcelFileDescriptor
import android.os.Process
import android.os.SystemClock
import android.os.UserHandle
import android.view.Display
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.Configurator
import me.trinitrix.mirax.MiraxApp
import me.trinitrix.mirax.mock.MockProjection
import me.trinitrix.mirax.mock.MockProjectionRule
import me.trinitrix.mirax.session.ScreenPhase
import me.trinitrix.mirax.session.SessionSnapshot
import me.trinitrix.mirax.session.VideoMode

/** Owns rotation on an exclusively assigned test device while its original launcher or mock has focus. */
internal class TestDisplayRotation(private val app: MiraxApp) : AutoCloseable {
    /** WM mode and exact raw settings for user 0. */
    private data class Rotation(val mode: String, val angle: String, val auto: String)

    /** The default display's focused window identity, not just its package. */
    private data class Focus(val window: String, val component: ComponentName)

    /** A bounded read of the rotation tuple and the focus lines used to guard dispatch. */
    private data class Sample(val rotation: Rotation, val focus: Focus?, val focusRows: String)

    private val automation = checkNotNull(InstrumentationRegistry.getInstrumentation()
        .getUiAutomation(Configurator.getInstance().uiAutomationFlags))
    private val display = checkNotNull(app.getSystemService(DisplayManager::class.java)?.getDisplay(Display.DEFAULT_DISPLAY))
    private val launcher: Focus
    private val original: Rotation
    private var expected: Rotation?
    private var picture: Focus? = null
    private var earlyRestoreAttempted = false

    /** The display angle at entry, used to restore the tracer's original session report. */
    val originalDisplayRotation: Int

    init {
        check(Process.myUserHandle() == UserHandle.getUserHandleForUid(0)) { "Rotation requires instrumentation in user 0" }
        requireIdle()
        val home = ComponentName.unflattenFromString(shell(
            "cmd package resolve-activity --components --user 0 -a android.intent.action.MAIN -c android.intent.category.HOME",
        ))
        val saved = read()
        launcher = checkNotNull(saved.focus) { "Rotation requires a focused launcher" }
        check(launcher.component == home) { "Rotation requires the resolved launcher on display 0" }
        original = saved.rotation
        check(original.angle in listOf("0", "1", "2", "3") &&
            (original.mode == "free" && original.auto == "1" ||
                original.mode == "lock ${original.angle}" && original.auto == "0")
        ) { "Invalid original rotation: $original" }
        originalDisplayRotation = display.rotation
        expected = original
    }

    /**
     * Locks user rotation on the launcher and checks [angle] on [rule]'s focused mock.
     * If [block] succeeds and the saved mode was free, restores before leaving the mock.
     * @param panelVisible Expected mock panel state at admission and restoration.
     */
    fun launch(
        angle: Int,
        rule: MockProjectionRule = MockProjectionRule(),
        panelVisible: Boolean = true,
        block: (ActivityScenario<PictureActivity>) -> Unit,
    ) {
        val locked = locked(angle)
        change(locked, launcher)
        val beforeLaunch = read()
        if (beforeLaunch.rotation != locked || beforeLaunch.focus != launcher) {
            expected = null
            error("Rotation or launcher drift before mock launch")
        }
        var primary: Throwable? = null
        try {
            rule.launch { scenario ->
                // The rule uses finally; retain the assertion even if its teardown also fails.
                primary = runCatching {
                    val sample = read()
                    val focused = checkNotNull(sample.focus) { "Mock has no focused window" }
                    if (focused.component != ComponentName(app, PictureActivity::class.java) || sample.rotation != locked) {
                        expected = null
                        error("Expected the mock picture on display 0 at $locked")
                    }
                    picture = focused
                    await("mock picture display angle $angle") { current ->
                        if (current.rotation != locked || current.focus != focused) {
                            expected = null
                            error("Rotation or mock picture drift while waiting for display angle $angle")
                        }
                        display.isValid && display.rotation == angle
                    }
                    lateinit var owner: PictureActivity
                    lateinit var offer: Set<VideoMode>
                    scenario.requirePictureFocus(panelVisible) { activity ->
                        owner = activity
                        // The mock freezes a new offer object for each connection.
                        offer = checkNotNull(activity.requireMockSession().connectionOfferModes) {
                            "Mock projection has no active offer"
                        }
                    }
                    block(scenario)
                    if (original.mode == "free") {
                        earlyRestoreAttempted = true
                        restore(focused) {
                            scenario.requirePictureFocus(panelVisible) { activity ->
                                check(activity === owner && activity.requireMockSession().connectionOfferModes === offer) {
                                    "Early rotation restore requires the original mock Activity and connection"
                                }
                            }
                        }
                    }
                }.exceptionOrNull()
            }
        } catch (cleanup: Throwable) {
            expected = null
            val failure = primary ?: throw cleanup
            if (failure !== cleanup) failure.addSuppressed(cleanup)
        }
        primary?.let { throw it }
    }

    /**
     * Locks [angle] on the original mock [owner] in [scenario] and confirms the result.
     * @return Uptime in milliseconds at WM response, before readback, or at confirmation of a no-op.
     */
    fun lockPicture(angle: Int, scenario: ActivityScenario<PictureActivity>, owner: PictureActivity): Long {
        scenario.requirePictureFocus { activity ->
            check(activity === owner) { "Rotation requires the original mock Activity" }
            activity.requireMockSession()
        }
        return change(locked(angle), checkNotNull(picture))
    }

    /** @return The connected default mock session on display 0, sampled on MAIN. */
    private fun PictureActivity.requireMockSession(): SessionSnapshot {
        val snapshot = currentSnapshot()
        check(this.display?.displayId == Display.DEFAULT_DISPLAY &&
            snapshot.phase == ScreenPhase.CONNECTED && !snapshot.advertisingEnabled &&
            snapshot.sourceDeviceName == MockProjection.DEFAULT_NAME && snapshot.selectedMode == MockProjection.defaultMode
        ) { "Rotation requires the original mock picture on display 0" }
        return snapshot
    }

    /** After mock teardown, verifies the original launcher and never writes after an early restore attempt. */
    override fun close() {
        requireIdle()
        val prior = checkNotNull(expected) { "Rotation ownership is unconfirmed; refusing to restore" }
        check(!earlyRestoreAttempted || prior == original) { "Early rotation restoration was not confirmed" }
        await("original launcher to return") { sample ->
            check(sample.rotation == prior && (sample.focus == null || sample.focus == picture || sample.focus == launcher)) {
                "Unexpected rotation or foreground after mock teardown; refusing to restore"
            }
            sample.focus == launcher
        }
        if (!earlyRestoreAttempted) restore(launcher)
    }

    /** Restores the saved tuple on [owner], checking [beforeWrite] before each WM write. */
    private fun restore(owner: Focus, beforeWrite: () -> Unit = {}) {
        // Thaw uses WM's cached angle, so confirm the saved lock first even if no new lock is needed.
        if (original.mode == "free" && expected != original) change(locked(original.angle.toInt()), owner, beforeWrite)
        change(original, owner, beforeWrite)
    }

    /** Uses the same idle conditions as mock launch, before any rotation outside the mock. */
    private fun requireIdle() {
        app.requireUnlockedDisplay()
        val snapshot = app.session.snapshot()
        check(!snapshot.advertisingEnabled && !snapshot.showPicture &&
            (snapshot.phase == ScreenPhase.READY || snapshot.phase == ScreenPhase.FROZEN) &&
            snapshot.effects.isEmpty() && PictureActivity.current() == null
        ) { "Rotation requires an idle receiver with no PictureActivity or pending effects" }
    }

    /**
     * Rechecks ownership and settings before at most one write and confirms the resulting tuple.
     * @param beforeWrite Additional owner check immediately before WM dispatch.
     * @return Uptime in milliseconds at WM response, before readback, or when the no-op is confirmed.
     */
    private fun change(next: Rotation, owner: Focus, beforeWrite: () -> Unit = {}): Long {
        val prior = checkNotNull(expected) { "No confirmed rotation state" }
        expected = null
        if (owner == launcher) requireIdle()
        val current = read()
        check(current.rotation == prior && current.focus == owner) {
            "Rotation drift: expected $prior and its owner, observed ${current.rotation}"
        }
        val transitionStartedAt: Long
        if (prior != next) {
            app.requireUnlockedDisplay()
            beforeWrite()
            val reply = shell("""
                mode=${'$'}($WM)
                angle=${'$'}($ANGLE)
                auto=${'$'}($AUTO)
                focus=${'$'}($FOCUS_QUERY)
                user=${'$'}(am get-current-user)
                test "${'$'}user" = 0
                test "${'$'}mode" = '${prior.mode}'
                test "${'$'}angle" = '${prior.angle}'
                test "${'$'}auto" = '${prior.auto}'
                test "${'$'}focus" = '${current.focusRows.replace("'", "'\\''")}'
                $WM ${next.mode}
                printf 'applied\n'
            """)
            transitionStartedAt = SystemClock.uptimeMillis()
            check(reply == "applied") { "Rotation dispatch was not acknowledged: $prior -> $next" }
            await("$next readback") { sample ->
                val tuple = sample.rotation
                check((sample.focus == owner || sample.focus == null) &&
                    (tuple.mode == prior.mode || tuple.mode == next.mode || tuple.mode == "lock ${prior.angle}") &&
                    (tuple.angle == prior.angle || tuple.angle == next.angle) &&
                    (tuple.auto == prior.auto || tuple.auto == next.auto)
                ) { "Rotation or foreground drift during readback: $tuple" }
                tuple == next && sample.focus == owner
            }
        } else {
            transitionStartedAt = SystemClock.uptimeMillis()
        }
        expected = next
        return transitionStartedAt
    }

    /** Accepts [ready] only within five seconds; never retries a write. */
    private fun await(label: String, ready: (Sample) -> Boolean) {
        val stop = SystemClock.uptimeMillis() + 5_000
        while (SystemClock.uptimeMillis() < stop) {
            if (ready(read()) && SystemClock.uptimeMillis() < stop) return
            val remaining = stop - SystemClock.uptimeMillis()
            if (remaining <= 0) break
            SystemClock.sleep(minOf(50, remaining))
        }
        error("Timed out waiting for $label")
    }

    /** Requires one explicit focus row per display, with non-null focus permitted only on display 0. */
    private fun read(): Sample {
        app.requireUnlockedDisplay()
        val lines = shell("am get-current-user\n$WM\n$ANGLE\n$AUTO\n$FOCUS_QUERY\nprintf 'sampled\\n'").lines()
        check(lines.size >= 6 && lines.first() == "0" && lines.last() == "sampled") {
            "Rotation readback requires a complete sample for Android user 0"
        }
        val rows = lines.subList(4, lines.lastIndex)
        var displayId: Int? = null
        var defaultCount = 0
        var hasFocusRow = false
        var focus: Focus? = null
        for (row in rows) {
            val line = row.trim()
            val id = DISPLAY_ROW.matchEntire(line)?.groupValues?.get(1)?.toInt()
            if (id != null) {
                check(displayId == null || hasFocusRow) { "Missing mCurrentFocus for display $displayId" }
                displayId = id
                if (id == Display.DEFAULT_DISPLAY) defaultCount++
                hasFocusRow = false
            } else {
                check(displayId != null && !hasFocusRow) { "Ambiguous display focus" }
                hasFocusRow = true
                if (line == "mCurrentFocus=null") continue
                val match = checkNotNull(FOCUS_ROW.matchEntire(line)) { "Unrecognized focused window" }
                check(displayId == Display.DEFAULT_DISPLAY && focus == null) { "Exclusive focus on display 0 required" }
                val component = checkNotNull(ComponentName.unflattenFromString(match.groupValues[2]))
                focus = Focus(match.groupValues[1], component)
            }
        }
        check(defaultCount == 1) { "Expected exactly one default display" }
        check(hasFocusRow) { "Missing mCurrentFocus for display $displayId" }
        return Sample(Rotation(lines[1], lines[2], lines[3]), focus, rows.joinToString("\n"))
    }

    /** Runs [script] over stdin so Android's command tokenizer cannot reinterpret shell arguments. */
    private fun shell(script: String): String {
        val (stdout, stdin) = automation.executeShellCommandRw("timeout -k 1 4 sh -e")
        return ParcelFileDescriptor.AutoCloseInputStream(stdout).bufferedReader().use { output ->
            ParcelFileDescriptor.AutoCloseOutputStream(stdin).bufferedWriter().use { input ->
                input.write("set -o pipefail\n$script\n")
            }
            output.readText().trimEnd('\n')
        }
    }

    private companion object {
        const val WM = "wm user-rotation -d 0"
        const val ANGLE = "settings --user 0 get system user_rotation"
        const val AUTO = "settings --user 0 get system accelerometer_rotation"
        const val FOCUS_QUERY = "dumpsys window displays | grep -E '^[[:blank:]]*(Display: mDisplayId=|mCurrentFocus=)'"
        val DISPLAY_ROW = Regex("""Display: mDisplayId=([0-9]+)(?: .*)?""")
        val FOCUS_ROW = Regex("""mCurrentFocus=Window\{([0-9a-f]+) u0 ([A-Za-z0-9_.${'$'}]+/[A-Za-z0-9_.${'$'}]+)\}""")

        /** Returns the expected WM and raw settings for a lock at [angle]. */
        fun locked(angle: Int): Rotation {
            require(angle in 0..3) { "Invalid display angle: $angle" }
            return Rotation("lock $angle", angle.toString(), "0")
        }
    }
}
