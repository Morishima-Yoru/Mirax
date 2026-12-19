package me.trinitrix.mirax.baseline

import android.app.Instrumentation
import android.content.Context
import android.os.SystemClock
import android.util.Log
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.UiDevice
import java.io.File
import java.time.Instant
import org.json.JSONArray
import org.json.JSONObject
import org.junit.AssumptionViolatedException
import org.junit.rules.TestRule
import org.junit.runner.Description
import org.junit.runners.model.Statement

/**
 * Collects structured per-case actions and assertions for the active [StructuredEvidenceRule].
 * Calls outside a structured case are ignored so legacy tests keep their existing behavior.
 */
object CaseEvidence {
    private const val LOG_TAG = "MiraxCaseEvidence"
    // Inheritable so JUnit timeout test threads, and children spawned after the case starts, keep the binding.
    private val current = InheritableThreadLocal<ActiveCase?>()

    /**
     * Records a named action at the elapsed time since the structured case started.
     * @param name Stable action name.
     * @param detail Optional human-readable detail.
     */
    fun action(name: String, detail: String = "") {
        try {
            current.get()?.addAction(name, detail)
        } catch (failure: Throwable) {
            Log.w(LOG_TAG, "Cannot record case action name=$name", failure)
        }
    }

    /**
     * Records a named assertion result for the structured case without throwing.
     * @param name Stable assertion name.
     * @param passed Whether the recorded check passed.
     * @param detail Optional human-readable detail.
     */
    fun assertion(name: String, passed: Boolean, detail: String = "") {
        try {
            current.get()?.addAssertion(name, passed, detail)
        } catch (failure: Throwable) {
            Log.w(LOG_TAG, "Cannot record case assertion name=$name", failure)
        }
    }

    /**
     * Binds a fresh structured case to the current thread.
     * @param startedElapsedMs Case start on [SystemClock.elapsedRealtime].
     * @return Mutable case state shared with the rule.
     */
    internal fun begin(startedElapsedMs: Long): ActiveCase {
        val activeCase = ActiveCase(startedElapsedMs)
        current.set(activeCase)
        return activeCase
    }

    /** Removes the structured case binding from the current thread. */
    internal fun clear() {
        current.remove()
    }
}

/** One recorded action ordered by elapsed time since the case started. */
internal data class RecordedAction(val name: String, val detail: String, val atMs: Long)

/** One recorded assertion result that does not control the JUnit outcome by itself. */
internal data class RecordedAssertion(val name: String, val passed: Boolean, val detail: String)

/** Immutable snapshot of everything recorded through [CaseEvidence] during one case. */
internal data class CaseEvidenceSnapshot(
    val actions: List<RecordedAction>,
    val assertions: List<RecordedAssertion>,
    val errors: List<String>,
)

/** Thread-confined mutable case state; synchronized for timeout-thread handoff visibility. */
internal class ActiveCase(private val startedElapsedMs: Long) {
    private val actions = mutableListOf<RecordedAction>()
    private val assertions = mutableListOf<RecordedAssertion>()
    private val errors = mutableListOf<String>()

    /** Appends one action timestamped relative to the case start. */
    @Synchronized
    fun addAction(name: String, detail: String) {
        actions += RecordedAction(name, detail, SystemClock.elapsedRealtime() - startedElapsedMs)
    }

    /** Appends one assertion result. */
    @Synchronized
    fun addAssertion(name: String, passed: Boolean, detail: String) {
        assertions += RecordedAssertion(name, passed, detail)
    }

    /** Appends one evidence collection error. */
    @Synchronized
    fun addError(message: String) {
        errors += message
    }

    /** @return A stable copy of actions, assertions and errors recorded so far. */
    @Synchronized
    fun snapshot(): CaseEvidenceSnapshot =
        CaseEvidenceSnapshot(actions.toList(), assertions.toList(), errors.toList())
}

/**
 * Writes sealed per-case evidence (baselines, actions, assertions, final screenshot, logcat and
 * record.json) under [DeviceBaseline.evidenceDir] for one JUnit evaluation.
 * @param prefix Label and baseline-file prefix for the recorded case.
 */
class StructuredEvidenceRule(private val prefix: String) : TestRule {
    override fun apply(base: Statement, description: Description): Statement =
        object : Statement() {
            override fun evaluate() {
                evaluateCase(base, description)
            }
        }

    private fun evaluateCase(base: Statement, description: Description) {
        val methodName = description.methodName.orEmpty()
        val label = "$prefix-$methodName"
        val startedElapsedMs = SystemClock.elapsedRealtime()
        val startedUtc = Instant.now().toString()
        val active = CaseEvidence.begin(startedElapsedMs)
        var outcome = OUTCOME_UNKNOWN
        var notRunReason: String? = null
        var runDir: File? = null
        var caseDir: File? = null
        var device: UiDevice? = null
        var startStamp: String? = null
        var preBaseline: EvidenceFile? = null
        try {
            val instrumentation = resolveInstrumentation(active)
            val context = instrumentation?.targetContext
            if (context != null) runDir = prepareRunDir(context, active)
            val preparedRunDir = runDir
            if (preparedRunDir != null) caseDir = prepareCaseDir(preparedRunDir, label, active)
            device = resolveDevice(instrumentation, active)
            startStamp = readStartStamp(device, active)
            if (preparedRunDir != null) preBaseline = captureBaseline(preparedRunDir, label, PHASE_PRE, active)
        } catch (failure: Throwable) {
            recordError(active, "case setup failed", failure)
        }
        try {
            base.evaluate()
            outcome = OUTCOME_PASS
            CaseEvidence.assertion(JUNIT_COMPLETED, passed = true)
        } catch (skipped: AssumptionViolatedException) {
            outcome = OUTCOME_NOT_RUN
            notRunReason = skipped.message?.takeIf { it.isNotBlank() } ?: "assumption failed"
            throw skipped
        } catch (failure: Throwable) {
            outcome = OUTCOME_FAIL
            CaseEvidence.assertion(JUNIT_COMPLETED, passed = false, detail = failureDetail(failure))
            throw failure
        } finally {
            CaseEvidence.clear()
            try {
                finalizeCase(
                    label = label,
                    className = description.className.orEmpty(),
                    methodName = methodName,
                    outcome = outcome,
                    notRunReason = notRunReason,
                    startedUtc = startedUtc,
                    startedElapsedMs = startedElapsedMs,
                    runDir = runDir,
                    caseDir = caseDir,
                    device = device,
                    startStamp = startStamp,
                    preBaseline = preBaseline,
                    active = active,
                )
            } catch (failure: Throwable) {
                Log.w(DeviceBaseline.LOG_TAG, "Structured evidence finalization failed label=$label", failure)
            }
        }
    }

    private fun finalizeCase(
        label: String,
        className: String,
        methodName: String,
        outcome: String,
        notRunReason: String?,
        startedUtc: String,
        startedElapsedMs: Long,
        runDir: File?,
        caseDir: File?,
        device: UiDevice?,
        startStamp: String?,
        preBaseline: EvidenceFile?,
        active: ActiveCase,
    ) {
        var postBaseline: EvidenceFile? = null
        var screenshot: EvidenceFile? = null
        var logcat: EvidenceFile? = null
        if (runDir != null) {
            postBaseline = captureBaseline(runDir, label, PHASE_POST, active)
            if (caseDir != null) {
                screenshot = captureScreenshot(device, runDir, caseDir, active)
                logcat = captureLogcat(device, startStamp, runDir, caseDir, active)
            }
        }
        if (caseDir == null) {
            Log.w(DeviceBaseline.LOG_TAG, "Structured evidence unavailable label=$label")
            return
        }
        val durationMs = SystemClock.elapsedRealtime() - startedElapsedMs
        val snapshot = active.snapshot()
        val record = JSONObject()
            .put("ruleVersion", RULE_VERSION)
            .put("label", label)
            .put("className", className)
            .put("methodName", methodName)
            .put("outcome", outcome)
        if (outcome == OUTCOME_NOT_RUN) {
            record.put("notRunReason", notRunReason?.takeIf { it.isNotBlank() } ?: "assumption failed")
        }
        record
            .put("startedUtc", startedUtc)
            .put("durationMs", durationMs)
            .put("preBaseline", preBaseline?.toJson() ?: JSONObject.NULL)
            .put("postBaseline", postBaseline?.toJson() ?: JSONObject.NULL)
            .put("actions", actionsJson(snapshot.actions))
            .put("assertions", assertionsJson(snapshot.assertions))
            .put(
                "slices",
                JSONObject()
                    .put("logcat", logcat?.toJson() ?: JSONObject.NULL)
                    .put("screenshot", screenshot?.toJson() ?: JSONObject.NULL),
            )
            .put("errors", JSONArray().apply { snapshot.errors.forEach { put(it) } })
        File(caseDir, "record.json").writeText(record.toString(2), Charsets.UTF_8)
        Log.i(
            DeviceBaseline.LOG_TAG,
            "case evidence label=$label outcome=$outcome path=${File(caseDir, "record.json").absolutePath}",
        )
    }

    private fun actionsJson(actions: List<RecordedAction>): JSONArray = JSONArray().apply {
        actions.forEach { action ->
            put(
                JSONObject()
                    .put("name", action.name)
                    .put("detail", action.detail)
                    .put("atMs", action.atMs),
            )
        }
    }

    private fun assertionsJson(assertions: List<RecordedAssertion>): JSONArray = JSONArray().apply {
        assertions.forEach { assertion ->
            put(
                JSONObject()
                    .put("name", assertion.name)
                    .put("passed", assertion.passed)
                    .put("detail", assertion.detail),
            )
        }
    }

    private fun resolveInstrumentation(active: ActiveCase): Instrumentation? = try {
        InstrumentationRegistry.getInstrumentation()
    } catch (failure: Throwable) {
        recordError(active, "instrumentation unavailable", failure)
        null
    }

    private fun prepareRunDir(context: Context, active: ActiveCase): File? = try {
        DeviceBaseline.evidenceDir(context)
    } catch (failure: Throwable) {
        recordError(active, "evidence directory setup failed", failure)
        null
    }

    private fun prepareCaseDir(runDir: File, label: String, active: ActiveCase): File? {
        val dir = File(runDir, "cases/$label")
        return try {
            if (dir.exists() && !dir.deleteRecursively()) {
                throw IllegalStateException("Cannot delete stale case evidence directory: ${dir.path}")
            }
            check(dir.mkdirs() || dir.isDirectory) { "Cannot create case evidence directory: ${dir.path}" }
            dir
        } catch (failure: Throwable) {
            recordError(active, "case directory setup failed", failure)
            null
        }
    }

    private fun resolveDevice(instrumentation: Instrumentation?, active: ActiveCase): UiDevice? {
        if (instrumentation == null) {
            active.addError("UiDevice unavailable for evidence slices: instrumentation unavailable")
            return null
        }
        return try {
            UiDevice.getInstance(instrumentation)
        } catch (failure: Throwable) {
            recordError(active, "UiDevice unavailable for evidence slices", failure)
            null
        }
    }

    private fun readStartStamp(device: UiDevice?, active: ActiveCase): String? {
        if (device == null) {
            active.addError("logcat start stamp skipped: UiDevice unavailable")
            return null
        }
        return try {
            val stamp = device.executeShellCommand("date '+%m-%d %H:%M:%S.000'").trim()
            check(LOGCAT_STAMP.matches(stamp)) { "Malformed logcat start stamp: $stamp" }
            stamp
        } catch (failure: Throwable) {
            recordError(active, "logcat start stamp failed", failure)
            null
        }
    }

    private fun captureBaseline(rootDir: File, baseLabel: String, phase: String, active: ActiveCase): EvidenceFile? =
        try {
            val recorded = DeviceBaseline.record("$baseLabel-$phase")
            val stable = stableBaselineFile(rootDir, baseLabel, phase, recorded, active)
            describeEvidenceFile(rootDir, stable, "$phase baseline")
        } catch (failure: Throwable) {
            recordError(active, "$phase baseline capture failed", failure)
            null
        }

    /**
     * Moves baseline snapshots whose 64-character name limit cut off the phase suffix into a
     * distinct pre/post file name so the post snapshot cannot overwrite the pre snapshot.
     */
    private fun stableBaselineFile(
        rootDir: File,
        baseLabel: String,
        phase: String,
        recorded: File,
        active: ActiveCase,
    ): File {
        val suffix = "-$phase"
        val untruncated = File(rootDir, "baseline-$baseLabel$suffix.json")
        if (recorded.name == untruncated.name) return recorded
        val desired = File(
            rootDir,
            "baseline-${DeviceBaseline.sanitize(baseLabel, "baseline", 64 - suffix.length)}$suffix.json",
        )
        if (recorded.name == desired.name) return recorded
        if (desired.exists() && !desired.delete()) {
            recordError(active, "stale baseline cleanup failed", IllegalStateException("Cannot delete ${desired.path}"))
            return recorded
        }
        if (recorded.renameTo(desired)) return desired
        recordError(
            active,
            "baseline rename failed",
            IllegalStateException("Cannot rename ${recorded.path} to ${desired.path}"),
        )
        return recorded
    }

    private fun captureScreenshot(
        device: UiDevice?,
        rootDir: File,
        caseDir: File,
        active: ActiveCase,
    ): EvidenceFile? {
        if (device == null) {
            active.addError("final screenshot skipped: UiDevice unavailable")
            return null
        }
        return try {
            val file = File(caseDir, "screenshot.png")
            check(device.takeScreenshot(file)) { "UiDevice.takeScreenshot returned false" }
            check(file.isFile && file.length() > 0L) { "Screenshot file is missing or empty: ${file.path}" }
            describeEvidenceFile(rootDir, file, "final screenshot")
        } catch (failure: Throwable) {
            recordError(active, "final screenshot failed", failure)
            null
        }
    }

    private fun captureLogcat(
        device: UiDevice?,
        startStamp: String?,
        rootDir: File,
        caseDir: File,
        active: ActiveCase,
    ): EvidenceFile? {
        if (device == null) {
            active.addError("logcat slice skipped: UiDevice unavailable")
            return null
        }
        if (startStamp == null) {
            active.addError("logcat slice skipped: start stamp unavailable")
            return null
        }
        return try {
            val output = device.executeShellCommand("logcat -d -v threadtime -T '$startStamp'")
            val file = File(caseDir, "logcat.txt")
            file.writeBytes(output.toByteArray(Charsets.UTF_8))
            describeEvidenceFile(rootDir, file, "logcat slice")
        } catch (failure: Throwable) {
            recordError(active, "logcat slice capture failed", failure)
            null
        }
    }

    private fun describeEvidenceFile(rootDir: File, file: File, what: String): EvidenceFile {
        check(file.isFile) { "$what file is missing: ${file.path}" }
        val digest = DeviceBaseline.fileSha256(file)
        check(digest != "absent") { "$what digest unavailable: ${file.path}" }
        return EvidenceFile(
            path = file.relativeTo(rootDir).path.replace(File.separatorChar, '/'),
            sha256 = digest,
            bytes = file.length(),
        )
    }

    private fun recordError(active: ActiveCase, context: String, failure: Throwable) {
        val message = "$context: ${failureDetail(failure)}"
        Log.w(DeviceBaseline.LOG_TAG, message, failure)
        active.addError(message)
    }

    private fun failureDetail(failure: Throwable): String {
        val name = failure.javaClass.simpleName.ifBlank { failure.javaClass.name }
        val message = failure.message?.replace(CONTROL_OR_SPACE, " ")?.trim()?.takeIf { it.isNotEmpty() }
        val available = MAX_FAILURE_DETAIL - name.length - 2
        return if (message == null || available <= 0) {
            name.take(MAX_FAILURE_DETAIL)
        } else {
            "$name: ${message.take(available)}"
        }
    }

    /** One evidence file entry with digest and byte length captured when the file was written. */
    private data class EvidenceFile(val path: String, val sha256: String, val bytes: Long) {
        /** @return JSON object with exactly path, sha256 and bytes. */
        fun toJson(): JSONObject = JSONObject()
            .put("path", path)
            .put("sha256", sha256)
            .put("bytes", bytes)
    }

    private companion object {
        const val RULE_VERSION = 1
        const val JUNIT_COMPLETED = "junit.completed"
        const val OUTCOME_UNKNOWN = "UNKNOWN"
        const val OUTCOME_PASS = "PASS"
        const val OUTCOME_FAIL = "FAIL"
        const val OUTCOME_NOT_RUN = "NOT_RUN"
        const val PHASE_PRE = "pre"
        const val PHASE_POST = "post"
        const val MAX_FAILURE_DETAIL = 400
        val LOGCAT_STAMP = Regex("""\d\d-\d\d \d\d:\d\d:\d\d\.\d{3}""")
        val CONTROL_OR_SPACE = Regex("[\\x00-\\x1F\\x7F\\s]+")
    }
}
