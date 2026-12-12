package me.trinitrix.mirax.wfd.rtsp

import com.google.gson.Gson
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import me.trinitrix.mirax.session.VideoMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assume.assumeNoException
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path

/** Exercises the saved-record boundary with real evidence files and the shared verdict rules. */
class Tier2ReplayTest {
    @get:Rule
    val temp = TemporaryFolder()

    private val runDir: Path get() = temp.root.toPath().resolve("run")
    private val mode = VideoMode(1280, 720, 30)
    private val run = Tier2Run(
        m3Query = setOf("wfd_video_formats"),
        offer = setOf(mode),
        m4Selection = mode,
        streamMode = null,
        preferredMode = mode,
        markerAdvanced = true,
    )

    @Test
    fun replay_verifiedRecord_recomputesVerdictsInStableShape() {
        val record = record()
        record.add("results", JsonObject().apply { addProperty("negotiation", "PASS") })

        val json = replayTier2(save(record))
        val output = JsonParser.parseString(json).asJsonObject

        assertEquals(1, json.lineSequence().count())
        assertEquals(setOf("binding", "ruleVersion", "evidence", "results"), output.keySet())
        assertEquals(record["ruleVersion"], output["ruleVersion"])
        assertEquals(record["binding"], output["binding"])
        assertEquals(record["evidence"], output["evidence"])
        assertEquals(Gson().toJsonTree(Tier2Verdict.all(run)), output["results"])
    }

    @Test
    fun replay_unsupportedRuleVersion_isRejected() {
        val record = record()
        record.addProperty("ruleVersion", Tier2Verdict.RULE_VERSION + 1)
        assertRejected(record)
    }

    @Test
    fun replay_missingOrBlankIdentity_isRejected() {
        val valid = record()
        for (key in listOf("serial", "sessionId", "helperJarSha256")) {
            val record = valid.deepCopy()
            record.getAsJsonObject("binding").remove(key)
            assertRejected(record)
        }
        valid.getAsJsonObject("binding").addProperty("host", " ")
        assertRejected(valid)
    }

    @Test
    fun replay_missingAndroidTree_preservesBinding() {
        val record = record()
        val binding = record.getAsJsonObject("binding")
        binding.remove("androidTree")

        val output = JsonParser.parseString(replayTier2(save(record))).asJsonObject

        assertEquals(binding, output["binding"])
    }

    @Test
    fun replay_unquotedIdentity_isRejected() {
        val record = record()
        val path = save(record)
        Files.write(path, record.toString().replace("\"test-host\"", "test-host").toByteArray())
        assertThrows(IOException::class.java) { replayTier2(path) }
    }

    @Test
    fun replay_nonStringIdentity_isRejected() {
        val record = record()
        record.getAsJsonObject("binding").addProperty("host", 123)
        assertRejected(record)
    }

    @Test
    fun replay_malformedBindingIdentitiesAndDigests_areRejected() {
        val valid = record()
        for (key in listOf("tree", "androidTree", "appSha256", "testSha256", "helperJarSha256", "nonce", "sessionId")) {
            val record = valid.deepCopy()
            val binding = record.getAsJsonObject("binding")
            binding.addProperty(key, "g".repeat(binding[key].asString.length))
            assertRejected(record)
        }
    }

    @Test
    fun replay_missingOrMalformedEvidenceHashes_areRejected() {
        val record = record()
        val evidence = record.getAsJsonObject("evidence")
        evidence.remove(EVIDENCE_PATH)
        assertRejected(record)
        evidence.addProperty(EVIDENCE_PATH, "not-a-sha256")
        assertRejected(record)
        record.remove("evidence")
        assertRejected(record)
    }

    @Test
    fun replay_missingEvidenceFile_isRejected() {
        val path = save(record())
        Files.delete(runDir.resolve(EVIDENCE_PATH))
        assertThrows(IOException::class.java) { replayTier2(path) }
    }

    @Test
    fun replay_changedEvidenceBytes_areRejected() {
        val record = record()
        Files.write(runDir.resolve(EVIDENCE_PATH), "abd".toByteArray())
        assertRejected(record)
    }

    @Test
    fun replay_absoluteEvidenceInsideRun_isRejected() {
        val record = record()
        moveEvidenceBinding(record, runDir.resolve(EVIDENCE_PATH).toAbsolutePath().toString())
        assertRejected(record)
    }

    @Test
    fun replay_evidenceTraversal_isRejectedBeforeFileLookup() {
        val valid = record()
        for (path in listOf("../missing.log", "capture/../$EVIDENCE_PATH", "capture\\..\\capture\\raw.log")) {
            val record = valid.deepCopy()
            moveEvidenceBinding(record, path)
            assertRejected(record)
        }
    }

    @Test
    fun replay_evidenceSymlinkOutsideRun_isRejected() {
        val record = record()
        val outside = Files.write(temp.root.toPath().resolve("outside.log"), "abc".toByteArray())
        try {
            Files.createSymbolicLink(runDir.resolve("escape.log"), outside.toAbsolutePath())
        } catch (error: IOException) {
            assumeNoException(error)
        } catch (error: UnsupportedOperationException) {
            assumeNoException(error)
        }
        moveEvidenceBinding(record, "escape.log")
        assertRejected(record)
    }

    @Test
    fun replay_observedStreamWithoutM3_isRejected() {
        val record = record()
        val observations = record.getAsJsonObject("run")
        observations.add("streamMode", Gson().toJsonTree(mode))
        observations.remove("m3Query")
        assertRejected(record)
    }

    private fun record(): JsonObject {
        val raw = runDir.resolve(EVIDENCE_PATH)
        Files.createDirectories(raw.parent)
        Files.write(raw, "abc".toByteArray())
        return JsonParser.parseString(Tier2Verdict.encodeRun(run)).asJsonObject.apply {
            add("binding", JsonObject().apply {
                addProperty("host", "test-host")
                addProperty("serial", "test-serial")
                addProperty("scenario", "test-scenario")
                addProperty("sessionId", "01234567-89ab-4cde-8f01-23456789abcd")
                addProperty("tree", "a".repeat(40))
                addProperty("androidTree", "b".repeat(40))
                addProperty("appSha256", "a".repeat(64))
                addProperty("testSha256", "b".repeat(64))
                addProperty("helperJarSha256", "c".repeat(64))
                addProperty("nonce", "a".repeat(32))
                addProperty("driverExit", 1)
            })
            add("evidence", JsonObject().apply { addProperty(EVIDENCE_PATH, EVIDENCE_SHA256) })
        }
    }

    private fun save(record: JsonObject): Path =
        Files.write(runDir.resolve("record.json"), record.toString().toByteArray())

    private fun assertRejected(record: JsonObject) {
        val path = save(record)
        assertThrows(RuntimeException::class.java) { replayTier2(path) }
    }

    private fun moveEvidenceBinding(record: JsonObject, path: String) {
        val evidence = record.getAsJsonObject("evidence")
        evidence.add(path, evidence.remove(EVIDENCE_PATH))
    }

    private companion object {
        const val EVIDENCE_PATH = "capture/raw.log"
        const val EVIDENCE_SHA256 = "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad"
    }
}
