package me.trinitrix.mirax.wfd.rtsp

import com.google.gson.Gson
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonPrimitive
import com.google.gson.stream.JsonReader
import com.google.gson.stream.JsonToken
import java.io.StringReader
import java.nio.ByteBuffer
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import java.security.MessageDigest

/** Write one JSON verdict per saved record in argument order. */
fun main(args: Array<String>) {
    require(args.isNotEmpty())
    for (name in args) println(replayTier2(Paths.get(name)))
}

/**
 * Validate saved inputs and use only the existing verdict implementation.
 *
 * @param recordPath path to the saved run and its evidence digest list.
 * @return one JSON verdict with the original binding and evidence digests.
 */
internal fun replayTier2(recordPath: Path): String {
    require(recordPath.isAbsolute) { "Pass -Ptier2Record=<absolute file>" }
    val path = recordPath.toRealPath()
    require(Files.isRegularFile(path)) { "Expected a saved run file" }
    val text = Charsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(Files.readAllBytes(path))).toString()
    val gson = Gson()
    val record = JsonReader(StringReader(text)).use { reader ->
        val value = gson.getAdapter(JsonObject::class.java).read(reader)
        require(reader.peek() == JsonToken.END_DOCUMENT) { "Unexpected trailing JSON" }
        value
    }
    require(record["ruleVersion"]?.toString() == Tier2Verdict.RULE_VERSION.toString()) {
        "Unsupported Tier2 rule version"
    }
    val binding = requireNotNull(record.getAsJsonObject("binding")) { "Missing binding" }
    for (key in listOf("host", "serial", "scenario")) binding[key].requireString(key)
    binding["sessionId"].requireString("sessionId", SESSION_ID)
    binding["nonce"].requireString("nonce", NONCE)
    binding["tree"].requireString("tree", GIT_TREE)
    if (binding.has("androidTree")) binding["androidTree"].requireString("androidTree", GIT_TREE)
    for (key in listOf("appSha256", "testSha256", "helperJarSha256")) binding[key].requireString(key, SHA256)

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
        source to hash
    }
    val sha256 = MessageDigest.getInstance("SHA-256")
    for ((source, expected) in files) {
        val digest = sha256.digest(Files.readAllBytes(source)).toHexString()
        require(digest == expected) { "Evidence changed: ${runDir.relativize(source)}" }
    }
    val run = Tier2Verdict.decodeRun(text).getOrThrow()
    require(run.streamMode == null || (!run.m3Query.isNullOrEmpty() && run.offer.isNotEmpty()))
    val results = Tier2Verdict.all(run)
    val saved = Tier2Verdict.decodeRun(Tier2Verdict.encodeRun(run)).getOrThrow()
    check(saved == run && Tier2Verdict.all(saved) == results)
    return gson.toJson(JsonObject().apply {
        add("binding", binding)
        addProperty("ruleVersion", Tier2Verdict.RULE_VERSION)
        add("evidence", evidence)
        add("results", gson.toJsonTree(results))
    })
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
