package me.trinitrix.mirax.baseline

import android.app.Instrumentation
import android.content.Context
import android.os.Build
import android.os.Looper
import android.os.Process
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.UiDevice
import java.io.File
import java.security.MessageDigest
import me.trinitrix.mirax.MiraxApp
import me.trinitrix.mirax.session.SessionSnapshot
import org.json.JSONArray
import org.json.JSONObject
import org.junit.rules.TestRule
import org.junit.runner.Description
import org.junit.runners.model.Statement

/**
 * Records device, session and persistence baseline snapshots for one evidence run.
 */
object DeviceBaseline {
    /** Log tag for baseline snapshots and rule diagnostics. */
    const val LOG_TAG = "MiraxBaseline"
    private const val RUN_ID_ARG = "miraxRunId"
    private const val DEFAULT_RUN_ID = "manual"

    /**
     * Resolves the run-scoped evidence directory under the target app's external files dir,
     * falling back to internal files only when external storage is unavailable.
     * @param context Target app context.
     * @return Created evidence directory for the current run.
     */
    fun evidenceDir(context: Context = InstrumentationRegistry.getInstrumentation().targetContext): File {
        val base = context.getExternalFilesDir(null) ?: context.filesDir
        val runId = sanitize(InstrumentationRegistry.getArguments().getString(RUN_ID_ARG), DEFAULT_RUN_ID)
        val dir = File(File(base, "mirax-evidence"), runId)
        check(dir.isDirectory || dir.mkdirs()) { "Cannot create baseline evidence directory: $dir" }
        return dir
    }

    /**
     * Writes one baseline snapshot for [label] into the run evidence directory.
     * @param label Baseline label used in the log line and file name.
     * @return The written JSON snapshot file.
     */
    fun record(label: String): File {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val directory = evidenceDir(context)
        // Android maps each app UID to user = uid / 100000; Process.myUid() is the target app UID.
        val userId = Process.myUid() / 100_000
        val metrics = context.resources.displayMetrics
        val screen = readUiDevice(instrumentation)
        val snapshot = readSessionSnapshot(instrumentation)
        val root = JSONObject()
            .put("label", label)
            .put("timestamp", SystemClock.elapsedRealtime())
            .put("package", context.packageName)
            .put("manufacturer", Build.MANUFACTURER)
            .put("model", Build.MODEL)
            .put("sdkInt", Build.VERSION.SDK_INT)
            .put("userId", userId)
            .put("densityDpi", metrics.densityDpi)
            .put("width", metrics.widthPixels)
            .put("height", metrics.heightPixels)
            .put(
                "accelerometerRotation",
                Settings.System.getInt(context.contentResolver, Settings.System.ACCELEROMETER_ROTATION, -1),
            )
            .put(
                "userRotation",
                Settings.System.getInt(context.contentResolver, Settings.System.USER_ROTATION, -1),
            )
            .put("screenOn", screen?.first ?: JSONObject.NULL)
            .put("currentPackageName", screen?.second ?: JSONObject.NULL)
            .put("phase", snapshot.phase.name)
            .put("wfdOwner", snapshot.wfdOwner.name)
            .put("advertisingEnabled", snapshot.advertisingEnabled)
            .put("showPicture", snapshot.showPicture)
            .put("showFloatingBall", snapshot.showFloatingBall)
            .put("controlPanelExpanded", snapshot.controlPanelExpanded)
            .put("touchEnabled", snapshot.touchEnabled)
            .put("sourceDeviceName", snapshot.sourceDeviceName ?: JSONObject.NULL)
            .put("sessionPrefsSha256", fileSha256(File(context.dataDir, "shared_prefs/mirax_session.xml")))
            .put(
                "connectionHistorySha256",
                fileSha256(File(context.dataDir, "files/datastore/connection_history.preferences_pb")),
            )
        val canonical = canonicalJson(root)
        root.put("stateSha256", sha256Hex(canonical.toByteArray(Charsets.UTF_8)))
        val file = File(directory, "baseline-${sanitize(label, "baseline")}.json")
        file.writeText(canonicalJson(root), Charsets.UTF_8)
        Log.i(
            LOG_TAG,
            "baseline label=$label path=${file.absolutePath} package=${context.packageName} " +
                "user=$userId screenOn=${screen?.first}",
        )
        return file
    }

    /** @return Screen state and foreground package, or null when UiDevice observation failed. */
    private fun readUiDevice(instrumentation: Instrumentation): Pair<Boolean?, String?>? {
        val device = try {
            UiDevice.getInstance(instrumentation)
        } catch (failure: Exception) {
            Log.w(LOG_TAG, "UiDevice unavailable for baseline", failure)
            return null
        }
        val screenOn = try {
            device.isScreenOn
        } catch (failure: Exception) {
            Log.w(LOG_TAG, "UiDevice.isScreenOn failed for baseline", failure)
            null
        }
        val currentPackage = try {
            device.currentPackageName
        } catch (failure: Exception) {
            Log.w(LOG_TAG, "UiDevice.currentPackageName failed for baseline", failure)
            null
        }
        return screenOn to currentPackage
    }

    /** Reads the session snapshot on the main thread when called from a test thread. */
    private fun readSessionSnapshot(instrumentation: Instrumentation): SessionSnapshot {
        if (Looper.myLooper() == Looper.getMainLooper()) return MiraxApp.instance.session.snapshot()
        var snapshot: SessionSnapshot? = null
        instrumentation.runOnMainSync { snapshot = MiraxApp.instance.session.snapshot() }
        return checkNotNull(snapshot) { "Baseline session snapshot was not read on main" }
    }

    /** Orders object keys so the same state always produces the same JSON and digest. */
    private fun canonicalJson(value: Any?): String = when (value) {
        is JSONObject -> value.keys().asSequence().toList().sorted().joinToString(",", "{", "}") { key ->
            JSONObject.quote(key) + ":" + canonicalJson(value.opt(key))
        }
        is JSONArray -> (0 until value.length()).joinToString(",", "[", "]") { index ->
            canonicalJson(value.opt(index))
        }
        is String -> JSONObject.quote(value)
        is Number, is Boolean -> value.toString()
        else -> "null"
    }

    /** @return SHA-256 hex of [file], or "absent" when the file does not exist. */
    internal fun fileSha256(file: File): String {
        if (!file.isFile) return "absent"
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(8192)
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                digest.update(buffer, 0, read)
            }
        }
        return hex(digest.digest())
    }

    private fun sha256Hex(bytes: ByteArray): String = hex(MessageDigest.getInstance("SHA-256").digest(bytes))

    private fun hex(bytes: ByteArray): String =
        bytes.joinToString("") { (it.toInt() and 0xff).toString(16).padStart(2, '0') }

    /**
     * Keeps file names to [maxLength] safe characters, falling back to [fallback] when empty.
     * @param value Raw label to sanitize.
     * @param fallback Non-empty fallback label.
     * @param maxLength Maximum length after sanitization.
     * @return Sanitized label.
     */
    internal fun sanitize(value: String?, fallback: String, maxLength: Int = 64): String =
        value?.replace(Regex("[^A-Za-z0-9_-]+"), "_")?.take(maxLength)?.trim('_')?.ifEmpty { fallback } ?: fallback
}

/**
 * Records pre/post baseline snapshots around one JUnit rule evaluation.
 * @param prefix Label and file-name prefix for the recorded snapshots.
 * @param structured Whether to also write structured per-case evidence via [StructuredEvidenceRule].
 */
class DeviceBaselineRule(
    private val prefix: String = "baseline",
    private val structured: Boolean = false,
) : TestRule {
    override fun apply(base: Statement, description: Description): Statement {
        if (structured) return StructuredEvidenceRule(prefix).apply(base, description)
        return object : Statement() {
            override fun evaluate() {
                val label = "$prefix-${description.methodName}"
                try {
                    DeviceBaseline.record("$label-pre")
                } catch (failure: Throwable) {
                    Log.w(DeviceBaseline.LOG_TAG, "Baseline pre record failed label=$label", failure)
                }
                var primary: Throwable? = null
                try {
                    base.evaluate()
                } catch (failure: Throwable) {
                    primary = failure
                    throw failure
                } finally {
                    try {
                        DeviceBaseline.record("$label-post")
                    } catch (postFailure: Throwable) {
                        if (primary == null) throw postFailure
                        if (primary !== postFailure) primary.addSuppressed(postFailure)
                        Log.w(DeviceBaseline.LOG_TAG, "Baseline post record failed label=$label", postFailure)
                    }
                }
            }
        }
    }
}
