package me.trinitrix.mirax.wfd.rtsp

import com.google.gson.Gson
import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParseException
import com.google.gson.JsonPrimitive
import com.google.gson.stream.JsonReader
import com.google.gson.stream.JsonToken
import java.io.IOException
import java.io.StringReader
import java.nio.ByteBuffer
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.Paths
import java.security.MessageDigest
import java.time.Duration
import java.time.Instant
import java.time.format.DateTimeParseException

/** Write one JSON verdict per saved record in argument order. */
fun main(args: Array<String>) {
    require(args.isNotEmpty())
    for (name in args) println(replayWindowsE2e(Paths.get(name)))
}

/**
 * Validate saved inputs and use only the existing verdict implementation.
 *
 * @param recordPath path to the saved run and its evidence digest list.
 * @return one JSON verdict with the original binding and evidence digests.
 */
internal fun replayWindowsE2e(recordPath: Path): String {
    require(recordPath.isAbsolute) { "Pass -PwindowsE2eRecord=<absolute file>" }
    val path = recordPath.toRealPath()
    require(Files.isRegularFile(path)) { "Expected a saved run file" }
    val text = Charsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(Files.readAllBytes(path))).toString()
    val gson = Gson()
    val record = ObservationReader(text).use { reader ->
        val value = gson.getAdapter(JsonObject::class.java).read(reader)
        require(reader.peek() == JsonToken.END_DOCUMENT) { "Unexpected trailing JSON" }
        value
    }
    require(record["ruleVersion"]?.toString() == WindowsE2eVerdict.RULE_VERSION.toString()) {
        "Unsupported WindowsE2e rule version"
    }
    val binding = requireNotNull(record.getAsJsonObject("binding")) { "Missing binding" }
    for (key in listOf("host", "serial")) binding[key].requireString(key)
    val scenario = binding["scenario"].requireString("scenario")
    val discoveryLeg = DISCOVERY_SCENARIO.matchEntire(scenario)?.groupValues?.get(1)
    val retained = scenario in setOf("retained-panel", "retained-windows", "retained-readiness")
    if (discoveryLeg == null) {
        binding["sessionId"].requireString("sessionId", SESSION_ID)
    } else {
        require(!binding.has("sessionId") && !record.has("run") && binding["driverExit"].positiveInt() != null) {
            "Pre-dispatch discovery cannot contain an RTSP session or a successful driver exit"
        }
        binding["sinkName"].requireString("sinkName")
        require(binding["appPid"].positiveInt() != null) { "Missing discovery PID" }
    }
    binding["nonce"].requireString("nonce", NONCE)
    binding["tree"].requireString("tree", GIT_TREE)
    if (binding.has("androidTree")) binding["androidTree"].requireString("androidTree", GIT_TREE)
    for (key in listOf("appSha256", "testSha256", "helperJarSha256")) binding[key].requireString(key, SHA256)
    val observeOverlay = binding["observeOverlay"] == JsonPrimitive(true)

    val evidence = requireNotNull(record.getAsJsonObject("evidence")) { "Missing evidence" }
    require(evidence.size() > 0) { "Missing evidence hashes" }
    val inputs = evidence.entrySet().map { (file, hash) ->
        require(
            file.isNotBlank() && file.first() !in "/\\" && file.getOrNull(1) != ':' &&
                ".." !in file.split('/', '\\'),
        ) { "Invalid evidence path: $file" }
        Paths.get(file) to hash.requireString("evidence[$file]", SHA256)
    }
    val runDir = path.parent
    val files = inputs.map { (relative, hash) ->
        val source = runDir.resolve(relative).toRealPath()
        require(source.startsWith(runDir) && Files.isRegularFile(source)) { "Invalid evidence file: $relative" }
        Triple(relative, source, hash)
    }
    val sha256 = MessageDigest.getInstance("SHA-256")
    var group: ByteArray? = null
    var overlay: ByteArray? = null
    val observations = mutableMapOf<String, ByteArray>()
    for ((relative, source, expected) in files) {
        val bytes = Files.readAllBytes(source)
        require(sha256.digest(bytes).toHexString() == expected) { "Evidence changed: ${runDir.relativize(source)}" }
        if (discoveryLeg != null || retained) {
            val name = relative.fileName.toString()
            val key = when {
                relative == Paths.get("candidate.json") -> "candidate.json"
                discoveryLeg == null -> null
                relative == Paths.get("$discoveryLeg.exit") -> "driverExit"
                relative.parent == Paths.get(discoveryLeg) && name in DISCOVERY_FILES -> name
                else -> continue
            }
            if (key != null) require(observations.put(key, bytes) == null) { "Duplicate observation: $key" }
        }
        if (relative == Paths.get("panel/group.json")) {
            require(group == null) { "Duplicate group observation" }
            group = bytes
        }
        if (observeOverlay && relative == OVERLAY_PATH) {
            require(overlay == null) { "Duplicate overlay observation" }
            overlay = bytes
        }
    }
    val verdict = JsonObject().apply {
        add("binding", binding)
        addProperty("ruleVersion", WindowsE2eVerdict.RULE_VERSION)
        add("evidence", evidence)
    }
    if (discoveryLeg != null) {
        verdict.add("results", gson.toJsonTree(discoveryResults(binding, observations)))
        return gson.toJson(verdict)
    }
    if (retained) verifyRetainedCandidate(binding, observations["candidate.json"])
    val decoded = WindowsE2eVerdict.decodeRun(text).getOrThrow()
    // The v1 collector only inspects consent and devices. It binds no native events or echo markers.
    val run = if (decoded.nativeContacts == null && decoded.echoAdvanced == null) decoded else {
        System.err.println("Ignoring unbound v1 contact and echo summaries")
        decoded.copy(nativeContacts = null, echoAdvanced = null)
    }
    require(run.streamMode == null || (!run.m3Query.isNullOrEmpty() && run.offer.isNotEmpty()))
    val results = WindowsE2eVerdict.all(run)
    val saved = WindowsE2eVerdict.decodeRun(WindowsE2eVerdict.encodeRun(run)).getOrThrow()
    check(saved == run && WindowsE2eVerdict.all(saved) == results)
    return gson.toJson(verdict.apply {
        val output = gson.toJsonTree(results).asJsonObject
        if (binding["observeGroup"] == JsonPrimitive(true)) {
            val observed = group != null && run.panelEnd?.projectionStopped == true &&
                results["dropWatch"] == WindowsE2eOutcome.PASS && results["pictureProgress"] == WindowsE2eOutcome.PASS &&
                matchesSavedGroup(group, binding, evidence["panel/trace.tar"])
            output.addProperty("savedGroupWithEmptyHistory", if (observed) "PASS" else "UNKNOWN")
        }
        if (observeOverlay) {
            // The standard profile uses proportional geometry.
            val observed = overlay != null && binding["scenario"] == JsonPrimitive("retained-readiness") &&
                binding["profile"] == JsonPrimitive("standard") && binding["driverExit"]?.toString() == "0" &&
                run.windowsEnd?.projectionStopped == true && WindowsE2eOutcome.FAIL !in results.values &&
                results["dropWatch"] == WindowsE2eOutcome.PASS && results["pictureProgress"] == WindowsE2eOutcome.PASS &&
                results["pictureGeometry"] == WindowsE2eOutcome.PASS && !evidence.has(OVERLAY_ERROR_PATH) &&
                Files.notExists(runDir.resolve(OVERLAY_ERROR_PATH), LinkOption.NOFOLLOW_LINKS) &&
                matchesSavedOverlay(overlay, binding, evidence)
            output.addProperty("overlayPixels", if (observed) "PASS" else "UNKNOWN")
        }
        add("results", output)
    })
}

/** Reject duplicate decoded names before Gson can overwrite earlier evidence in a JSON object. */
private class ObservationReader(text: String) : JsonReader(StringReader(text)) {
    private val names = ArrayDeque<MutableSet<String>>()

    override fun beginObject() {
        super.beginObject()
        names.addLast(mutableSetOf())
    }

    override fun nextName(): String {
        val name = super.nextName()
        if (!names.last().add(name)) throw JsonParseException("Duplicate observation field")
        return name
    }

    override fun endObject() {
        super.endObject()
        names.removeLast()
    }
}

/** Read one complete UTF-8 observation object without overwriting duplicate decoded fields. */
private fun readObservation(bytes: ByteArray, kind: String): JsonObject? = try {
    ObservationReader(bytes.decodeToString(throwOnInvalidSequence = true)).use { reader ->
        val value = Gson().getAdapter(JsonElement::class.java).read(reader)
        if (reader.peek() == JsonToken.END_DOCUMENT) value as? JsonObject else null
    }
} catch (error: IOException) {
    System.err.println("Unreadable $kind observation: ${error.javaClass.simpleName}")
    null
} catch (error: JsonParseException) {
    System.err.println("Invalid $kind observation: ${error.javaClass.simpleName}")
    null
}

/** Compare the hashed pre-dispatch identity, excluding only fields added per leg by Invoke-Retained. */
private fun verifyRetainedCandidate(binding: JsonObject, bytes: ByteArray?) {
    val saved = requireNotNull(bytes?.let { readObservation(it, "candidate") }) { "Missing or invalid candidate.json" }
    binding["sinkName"].requireString("sinkName")
    val pid = requireNotNull(binding["appPid"].positiveInt(allowString = true)) { "Invalid retained PID" }
    val expected = binding.deepCopy().apply {
        for (key in listOf("scenario", "sessionId", "nonce", "driverExit", "observeGroup", "observeOverlay")) remove(key)
        addProperty("appPid", pid)
    }
    require(saved["appPid"].positiveInt() == pid && saved == expected && saved.hasCoreObservers()) {
        "Retained binding does not match candidate.json"
    }
}

/** Require the collectors shared by discovery and connected legs, including older profiles. */
private fun JsonObject.hasCoreObservers(): Boolean {
    val hashes = get("observerSha256") as? JsonObject ?: return false
    return listOf("WindowsCast.ps1", "Invoke-Retained.ps1", "Invoke-Leg.ps1", "sink_ui.py").all {
        hashes["tools/windows-e2e/$it"].isSha256()
    }
}

private val DISCOVERY_SCENARIO = Regex("discovery-(panel|windows|readiness)")
private val HOME_WINDOW = Regex(
    """mCurrentFocus=Window\{[0-9a-f]+ u0 me\.trinitrix\.mirax/(?:me\.trinitrix\.mirax)?\.(?:ui\.home\.)?MainActivity\}""",
)
private val DISCOVERY_FILES = setOf(
    "binding.json", "discovery.json", "ready.jsonl", "ready-after.jsonl", "nonce.txt", "marker.sha256",
)
private const val DISCOVERY_WINDOW_MS = 22_000
private const val MAX_INVENTORY_GAP_MS = 1_000

/** Judge a stopped picker search without inventing a socket or inferring absence from a timeout. */
private fun discoveryResults(binding: JsonObject, files: Map<String, ByteArray>): Map<String, WindowsE2eOutcome> {
    val results = linkedMapOf("discovery" to WindowsE2eOutcome.UNKNOWN, "negotiation" to WindowsE2eOutcome.UNKNOWN)
    fun sample(name: String) = files[name]?.let { readObservation(it, name) }
    val candidate = binding.deepCopy().apply {
        for (key in listOf("scenario", "nonce", "driverExit")) remove(key)
    }
    fun line(name: String) = files[name]?.decodeToString()?.trimEnd('\r', '\n')
    val nonce = binding["nonce"].asString
    val marker = MessageDigest.getInstance("SHA-256").digest(nonce.toByteArray()).toHexString()
    if (sample("candidate.json") != candidate || line("driverExit") != binding["driverExit"].asString ||
        line("nonce.txt") != nonce || line("marker.sha256") != "$marker  cache/mirax-windows-e2e/nonce"
    ) return results
    if (!candidate.hasCoreObservers()) return results
    val booking = sample("binding.json") ?: return results
    if (booking["Host"] != binding["host"] || booking["Serial"] != binding["serial"] ||
        booking["SinkName"] != binding["sinkName"]
    ) return results
    val data = sample("discovery.json") ?: return results
    for (key in listOf("host", "serial", "sinkName", "nonce")) if (data[key] != binding[key]) return results
    if (data["appPid"].positiveInt() != binding["appPid"].positiveInt()) return results
    val picker = data["picker"] as? JsonObject ?: return results
    val state = picker["state"] as? JsonPrimitive ?: return results
    if (!state.isString || state.asString !in setOf("WindowEnded", "Ambiguous", "Incomplete")) return results
    results["negotiation"] = WindowsE2eOutcome.NOT_RUN
    if (state.asString != "WindowEnded" || data["idleAfter"] != JsonPrimitive(true)) return results
    val before = sample("ready.jsonl") ?: return results
    val after = sample("ready-after.jsonl") ?: return results
    if (before["window"] != after["window"] || !before.listening(binding) || !after.listening(binding)) return results
    val start = data["begin"].instant() ?: return results
    val end = data["end"].instant() ?: return results
    val first = before["utc"].instant() ?: return results
    val last = after["utc"].instant() ?: return results
    val opened = booking["Start"].instant() ?: return results
    val closed = booking["End"].instant() ?: return results
    if (opened > first || first > start || last < end || last >= closed ||
        Duration.between(opened, closed) > Duration.ofMinutes(6) || !picker.observedAbsence(Duration.between(start, end))
    ) return results
    results["discovery"] = WindowsE2eOutcome.FAIL
    return results
}

/** A checked switch alone can also mean the receiver is still starting. */
private fun JsonObject.listening(binding: JsonObject): Boolean {
    val node = get("node") as? JsonObject ?: return false
    val window = get("window") as? JsonPrimitive ?: return false
    return window.isString && HOME_WINDOW.matches(window.asString) && get("step") == JsonPrimitive("ready") &&
        get("pid").positiveInt() == binding["appPid"].positiveInt() && get("serial") == binding["serial"] &&
        get("sinkName") == binding["sinkName"] && get("listening") == JsonPrimitive(true) &&
        node["checked"] == JsonPrimitive(true) && node["packageName"] == JsonPrimitive("me.trinitrix.mirax") &&
        node["className"] == JsonPrimitive("android.widget.Switch")
}

private fun JsonElement?.instant(): Instant? = try {
    if (this is JsonPrimitive && isString) Instant.parse(asString) else null
} catch (error: DateTimeParseException) {
    System.err.println("Invalid discovery timestamp: ${error.javaClass.simpleName}")
    null
}

/** Require complete inventories from both ends of the monotonic search and no prolonged gaps. */
private fun JsonObject.observedAbsence(castInterval: Duration): Boolean {
    val available = get("availableMs").positiveInt() ?: return false
    val elapsed = get("elapsedMs").positiveInt() ?: return false
    if (elapsed !in DISCOVERY_WINDOW_MS..available || Duration.ofMillis(elapsed.toLong()) > castInterval) return false
    val samples = get("samples") as? JsonArray ?: return false
    var previous = 0
    for (row in samples) {
        if (row !is JsonObject || row["exact"]?.toString() != "0") return false
        val ms = row["ms"]?.toString()?.toIntOrNull() ?: return false
        val total = row["total"]?.toString()?.toIntOrNull() ?: return false
        if (total !in 0..128 || ms !in previous..elapsed || ms - previous > MAX_INVENTORY_GAP_MS) return false
        previous = ms
    }
    return elapsed - previous <= MAX_INVENTORY_GAP_MS
}

/** Check the same saved row around one PLAY, not the mechanism used to pair. */
private fun matchesSavedGroup(bytes: ByteArray, binding: JsonObject, traceHash: JsonElement?): Boolean {
    val appPid = binding["appPid"]?.toString()?.toIntOrNull() ?: return false
    if (binding["scenario"].asString != "retained-panel" || binding["driverExit"]?.toString() != "0" ||
        appPid <= 0 || traceHash == null
    ) return false
    val data = readObservation(bytes, "group") ?: return false
    if (data["sessionId"] != binding["sessionId"] || data["traceSha256"] != traceHash) return false
    val play = data["playBootNs"]?.toString()?.toLongOrNull() ?: return false
    val end = data["endBootNs"]?.toString()?.toLongOrNull() ?: return false
    if (play <= 0 || end <= play) return false
    val active = (data["during"] as? JsonObject)?.get("active") as? JsonObject ?: return false
    if (!active.hasDigests()) return false
    for (step in listOf("Before", "During", "After")) {
        val sample = data[step.lowercase()] as? JsonObject ?: return false
        if (sample["step"] != JsonPrimitive(step) || sample["serial"] != binding["serial"] ||
            sample["sourceHost"] != binding["host"] || sample["nonce"] != binding["nonce"] ||
            sample["appPid"]?.toString() != appPid.toString()
        ) return false
        if (step != "During" && sample["active"]?.isJsonNull != true) return false
        val history = sample["history"]
        if (history != JsonPrimitive("absent") && (step == "Before" || history != JsonPrimitive("present"))) return false
        val start = sample["startUptime"].uptimeNs() ?: return false
        val stop = sample["endUptime"].uptimeNs() ?: return false
        // /proc/uptime truncates to centiseconds. The entire observation must fit its phase.
        val inPhase = when (step) {
            "Before" -> stop + CENTISECOND_NS < play
            "During" -> start > play && stop + CENTISECOND_NS < end
            else -> start > end
        }
        if (stop < start || !inPhase) return false
        val rows = sample["saved"] as? JsonArray ?: return false
        if (rows.any { it !is JsonObject || !it.hasDigests() }) return false
        if (rows.singleOrNull { it.asJsonObject["group"] == active["group"] } != active) return false
    }
    return true
}

/** Check the bound pixel observation without repeating the collector's measurements. */
private fun matchesSavedOverlay(bytes: ByteArray, binding: JsonObject, evidence: JsonObject): Boolean {
    val appPid = binding["appPid"].positiveInt(allowString = true) ?: return false
    val data = readObservation(bytes, "overlay") ?: return false
    if (data.size() != 13 || data["serial"] != binding["serial"] || data["sourceHost"] != binding["host"] ||
        data["sessionId"] != binding["sessionId"] || data["nonce"] != binding["nonce"] ||
        data["appPid"].positiveInt() != appPid || data["advanced"] != JsonPrimitive(true)
    ) return false
    for ((key, path) in OVERLAY_HASH_PATHS) {
        val expected = evidence[path] ?: return false
        if (data[key] != expected) return false
    }
    val frames = data["frames"] as? JsonArray ?: return false
    if (frames.size() != 2) return false
    var previousSpan = 0
    for ((index, element) in frames.withIndex()) {
        val frame = element as? JsonObject ?: return false
        val expected = evidence["readiness/overlay-${index + 1}.png"] ?: return false
        val width = frame["width"].positiveInt() ?: return false
        val height = frame["height"].positiveInt() ?: return false
        val span = frame["plotSpan"].positiveInt() ?: return false
        if (frame.size() != 6 || frame["pngSha256"] != expected || !frame["labelSha256"].isSha256() ||
            !frame["counterSha256"].isSha256() || width > 8192 || height >= width ||
            span <= previousSpan || span > minOf(width, MAX_OVERLAY_PLOT_SPAN)
        ) return false
        previousSpan = span
    }
    val first = frames[0].asJsonObject
    val second = frames[1].asJsonObject
    return first["width"] == second["width"] && first["height"] == second["height"] &&
        first["labelSha256"] == second["labelSha256"] && first["counterSha256"] != second["counterSha256"] &&
        first["pngSha256"] != second["pngSha256"]
}

/** Accept a positive integral token; only the binding PID may use a decimal string. */
private fun JsonElement?.positiveInt(allowString: Boolean = false): Int? {
    val value = this as? JsonPrimitive ?: return null
    val text = value.asString
    if (!value.isNumber && !(allowString && value.isString && text.all { it in '0'..'9' })) return null
    return text.toIntOrNull()?.takeIf { it > 0 }
}

private fun JsonObject.hasDigests(): Boolean = get("group").isSha256() && get("row").isSha256()

private fun JsonElement?.isSha256(): Boolean = this is JsonPrimitive && isString && SHA256.matches(asString)

private const val CENTISECOND_NS = 10_000_000L
private val UPTIME = Regex("""[0-9]{1,9}\.[0-9]{2}""")

private fun JsonElement?.uptimeNs(): Long? {
    if (this !is JsonPrimitive || !isString || !UPTIME.matches(asString)) return null
    return asString.replace(".", "").toLong() * CENTISECOND_NS
}

private fun JsonElement?.requireString(key: String, pattern: Regex? = null): String {
    require(this is JsonPrimitive && isString) { "Expected a JSON string for $key" }
    val value = asString
    require(value.isNotBlank() && value.none(Char::isISOControl) && (pattern == null || pattern.matches(value))) {
        "Invalid $key"
    }
    return value
}

private val SESSION_ID = Regex("[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}")
private val NONCE = Regex("[0-9a-f]{32}")
private val GIT_TREE = Regex("[0-9a-f]{40}")
private val SHA256 = Regex("[0-9a-f]{64}")
private val OVERLAY_PATH = Paths.get("readiness/overlay.json")
private const val OVERLAY_ERROR_PATH = "readiness/overlay-error.log"
private const val MAX_OVERLAY_PLOT_SPAN = 900 // 180 dp at the collector's maximum density of 5.
private val OVERLAY_HASH_PATHS = mapOf(
    "traceSha256" to "readiness/trace.tar",
    "castSha256" to "readiness/connected-cast.json",
    "panelSha256" to "readiness/panel-open.png",
    "uiSha256" to "readiness/overlay-ui.jsonl",
    "capturesSha256" to "readiness/overlay-captures.jsonl",
    "patternSha256" to "readiness/pattern.log",
)
