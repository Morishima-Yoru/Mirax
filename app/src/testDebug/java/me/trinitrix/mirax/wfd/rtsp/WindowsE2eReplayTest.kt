package me.trinitrix.mirax.wfd.rtsp

import com.google.gson.Gson
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParseException
import com.google.gson.JsonParser
import com.google.gson.JsonPrimitive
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
import java.security.MessageDigest

/** Exercises the saved-record boundary with real evidence files and the shared verdict rules. */
class WindowsE2eReplayTest {
    @get:Rule
    val temp = TemporaryFolder()

    private val runDir: Path get() = temp.root.toPath().resolve("run")
    private val mode = VideoMode(1280, 720, 30)
    private val run = WindowsE2eRun(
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

        val json = replayWindowsE2e(save(record))
        val output = JsonParser.parseString(json).asJsonObject

        assertEquals(1, json.lineSequence().count())
        assertEquals(setOf("binding", "ruleVersion", "evidence", "results"), output.keySet())
        assertEquals(record["ruleVersion"], output["ruleVersion"])
        assertEquals(record["binding"], output["binding"])
        assertEquals(record["evidence"], output["evidence"])
        assertEquals(Gson().toJsonTree(WindowsE2eVerdict.all(run)), output["results"])
    }

    @Test
    fun replay_duplicateDecodedFields_cannotHideADropOrReplaceTheBinding() {
        val record = record(readinessRun)
        val path = save(record)
        val raw = record.toString()
        for ((key, conflict) in listOf(
            "unexpectedDrop" to "\"unexpectedDr\\u006fp\":true",
            "serial" to "\"serial\":\"another-sink\"",
            EVIDENCE_PATH to "\"$EVIDENCE_PATH\":null",
            "ruleVersion" to "\"ruleVersion\":0",
        )) {
            val field = "\"$key\":"
            val duplicate = raw.replaceFirst(field, "$conflict,$field")
            Files.write(path, duplicate.toByteArray())
            assertThrows(key, JsonParseException::class.java) { replayWindowsE2e(path) }
        }
    }

    @Test
    fun replay_unsupportedRuleVersion_isRejected() {
        val record = record()
        record.addProperty("ruleVersion", WindowsE2eVerdict.RULE_VERSION + 1)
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

        val output = JsonParser.parseString(replayWindowsE2e(save(record))).asJsonObject

        assertEquals(binding, output["binding"])
    }

    @Test
    fun replay_unquotedIdentity_isRejected() {
        val record = record()
        val path = save(record)
        Files.write(path, record.toString().replace("\"test-host\"", "test-host").toByteArray())
        assertThrows(IOException::class.java) { replayWindowsE2e(path) }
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
        assertThrows(IOException::class.java) { replayWindowsE2e(path) }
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

    @Test
    fun replay_missingTargetInAnOwnedDiscoveryWindow_failsBeforeNegotiation() {
        val record = discoveryRecord()
        val path = save(record)
        val output = JsonParser.parseString(replayWindowsE2e(path)).asJsonObject
        assertEquals(record["binding"], output["binding"])
        assertEquals(record["evidence"], output["evidence"])
        val results = output.getAsJsonObject("results")
        assertEquals("FAIL", results["discovery"].asString)
        assertEquals("NOT_RUN", results["negotiation"].asString)
        assertEquals(false, output.getAsJsonObject("binding").has("sessionId"))
    }

    @Test
    fun replay_discovery_needsCompleteInventoriesAndBoundListeningOnBothSides() {
        val record = discoveryRecord()
        val path = "panel/discovery.json"
        val raw = Files.readAllBytes(runDir.resolve(path)).decodeToString()
        for ((label, changed) in mapOf(
            "ambiguity" to raw.replace("WindowEnded", "Ambiguous"),
            "lost picker" to raw.replace("WindowEnded", "Incomplete"),
            "short booking" to raw.replace("45000", "21999"),
            "short observation" to raw.replace("22005", "21999"),
            "gap" to raw.replace("1500,", "1600,"),
            "missing last sample" to raw.replace("21500,", "20500,"),
            "invalid inventory" to raw.replaceFirst("\"total\":2", "\"total\":129"),
            "exact match" to raw.replaceFirst("\"exact\":0", "\"exact\":1"),
            "escaped duplicate" to raw.replaceFirst("\"exact\":0", "\"ex\\u0061ct\":1,\"exact\":0"),
            "wrong host" to raw.replace("test-host", "different-host"),
            "wrong nonce" to raw.replace("a".repeat(32), "b".repeat(32)),
            "not idle" to raw.replace("true", "false"),
            "late start" to raw.replace("00:03Z", "00:15Z"),
        )) {
            storeEvidence(record, path, changed.toByteArray())
            assertEquals(label, "UNKNOWN", replayResults(record)["discovery"].asString)
        }
        storeEvidence(record, path, raw.toByteArray())
        for (file in listOf("panel/ready.jsonl", "panel/ready-after.jsonl")) {
            val ready = Files.readAllBytes(runDir.resolve(file)).decodeToString()
            for (changed in listOf(
                ready.replace("test-serial", "wrong-sink"), ready.replace("Test receiver", "other"),
                ready.replace("37", "38"), ready.replace("f1 u0", "f2 u0"),
                ready.replace("\"checked\":true", "\"checked\":false"),
                ready.replace("\"listening\":true", "\"listening\":false"),
                ready.replace(Regex("05:00:[0-9]{2}"), "05:00:10"),
                ready.replace("12-13", if (file.endsWith("after.jsonl")) "12-14" else "12-12"),
            )) {
                storeEvidence(record, file, changed.toByteArray())
                assertEquals(file, "UNKNOWN", replayResults(record)["discovery"].asString)
            }
            storeEvidence(record, file, ready.toByteArray())
        }
        for (file in listOf("panel/ready.jsonl", "panel/ready-after.jsonl")) {
            val foreign = Files.readAllBytes(runDir.resolve(file)).decodeToString().replace(".MainActivity", ".OtherActivity")
            storeEvidence(record, file, foreign.toByteArray())
        }
        assertEquals("foreign activity", "UNKNOWN", replayResults(record)["discovery"].asString)
        Files.write(runDir.resolve(path), "{}".toByteArray())
        assertRejected(record)
    }

    @Test
    fun replay_discovery_neverCreditsASessionOrAnUnboundAttempt() {
        val record = discoveryRecord()
        for (key in listOf("candidate.json", "panel/nonce.txt", "panel/ready-after.jsonl", "panel/discovery.json")) {
            val missing = record.deepCopy()
            missing.getAsJsonObject("evidence").remove(key)
            assertEquals(key, "UNKNOWN", replayResults(missing)["discovery"].asString)
        }
        val binding = record.getAsJsonObject("binding")
        binding.addProperty("tree", "f".repeat(40))
        assertEquals("UNKNOWN", replayResults(record)["discovery"].asString)
        binding.addProperty("tree", "a".repeat(40))
        binding.addProperty("driverExit", 0)
        assertRejected(record)
        binding.addProperty("driverExit", 1)
        binding.addProperty("sessionId", "01234567-89ab-4cde-8f01-23456789abcd")
        assertRejected(record)
        binding.remove("sessionId")
        binding.addProperty("scenario", "retained-panel")
        assertRejected(record)
        binding.addProperty("scenario", "discovery-panel")
        record.add("run", Gson().toJsonTree(run))
        assertRejected(record)
    }

    @Test
    fun replay_discovery_requiresPrivateMarkerBookingAndCollectorsForThisAttempt() {
        val record = discoveryRecord()
        for ((file, value) in mapOf(
            "panel/marker.sha256" to "${"e".repeat(64)}  cache/mirax-windows-e2e/nonce",
            "panel/binding.json" to """{"Host":"test-host","Serial":"test-serial","SinkName":"Test receiver",
                "Start":"2026-12-13T05:00:00Z","End":"2026-12-13T05:00:15Z"}""",
            "panel.exit" to "0",
        )) {
            val original = Files.readAllBytes(runDir.resolve(file))
            storeEvidence(record, file, value.toByteArray())
            assertEquals(file, "UNKNOWN", replayResults(record)["discovery"].asString)
            storeEvidence(record, file, original)
        }
        val binding = record.getAsJsonObject("binding")
        val data = Files.readAllBytes(runDir.resolve("candidate.json")).decodeToString()
        val candidate = JsonParser.parseString(data).asJsonObject
        for (identity in listOf(binding, candidate)) {
            identity.getAsJsonObject("observerSha256").remove("tools/windows-e2e/WindowsCast.ps1")
        }
        storeEvidence(record, "candidate.json", candidate.toString().toByteArray())
        assertEquals("UNKNOWN", replayResults(record)["discovery"].asString)
    }

    private fun discoveryRecord(): JsonObject {
        val record = record().apply { remove("run") }
        val binding = record.getAsJsonObject("binding").apply {
            remove("sessionId")
            addProperty("scenario", "discovery-panel")
            addProperty("sinkName", "Test receiver")
            addProperty("appPid", 37)
            add("observerSha256", JsonObject().apply {
                for (file in listOf("WindowsCast.ps1", "Invoke-Retained.ps1", "Invoke-Leg.ps1", "sink_ui.py")) {
                    addProperty("tools/windows-e2e/$file", "d".repeat(64))
                }
            })
        }
        val candidate = binding.deepCopy().apply {
            for (key in listOf("scenario", "nonce", "driverExit")) remove(key)
        }
        storeEvidence(record, "candidate.json", candidate.toString().toByteArray())
        val nonce = binding["nonce"].asString
        storeEvidence(record, "panel/nonce.txt", "$nonce\r\n".toByteArray())
        val marker = MessageDigest.getInstance("SHA-256").digest(nonce.toByteArray()).toHexString()
        storeEvidence(record, "panel/marker.sha256", "$marker  cache/mirax-windows-e2e/nonce\r\n".toByteArray())
        val booking = """{"Host":"test-host","Serial":"test-serial","SinkName":"Test receiver",
            "Start":"2026-12-13T05:00:00Z","End":"2026-12-13T05:06:00Z"}"""
        storeEvidence(record, "panel/binding.json", booking.toByteArray())
        storeEvidence(record, "panel.exit", "1\r\n".toByteArray())
        val ready = """{"utc":"2026-12-13T05:00:01+00:00","window":"mCurrentFocus=Window{f1 u0 me.trinitrix.mirax/.MainActivity}",
            "pid":37,"step":"ready","serial":"test-serial","sinkName":"Test receiver","listening":true,
            "node":{"checked":true,"packageName":"me.trinitrix.mirax","className":"android.widget.Switch"}}"""
        storeEvidence(record, "panel/ready.jsonl", ready.toByteArray())
        storeEvidence(record, "panel/ready-after.jsonl", ready.replace("00:01+", "00:30+").toByteArray())
        val samples = (0..21).joinToString(",") { """{"ms":${it * 1000 + 500},"total":2,"exact":0}""" }
        val observation = """{
            "host":"test-host","serial":"test-serial","sinkName":"Test receiver","appPid":37,"nonce":"$nonce",
            "begin":"2026-12-13T05:00:03Z","end":"2026-12-13T05:00:26Z","idleAfter":true,
            "picker":{"state":"WindowEnded","availableMs":45000,"elapsedMs":22005,"samples":[$samples]}
        }"""
        storeEvidence(record, "panel/discovery.json", observation.toByteArray())
        return record
    }

    @Test
    fun replay_savedGroup_needsSameRowInAllThreeSamplesAroundThisPlay() {
        val record = retainedRecord(run, "retained-panel", withProfile = false)
        val binding = record.getAsJsonObject("binding").apply {
            addProperty("observeGroup", true)
        }
        record.getAsJsonObject("run").apply {
            addProperty("dropObserved", true)
            add("panelEnd", Gson().toJsonTree(DisconnectPath(true, true, null)))
        }
        val evidence = record.getAsJsonObject("evidence")
        Files.createDirectories(runDir.resolve("panel"))
        Files.write(runDir.resolve("panel/trace.tar"), "abc".toByteArray())
        evidence.addProperty("panel/trace.tar", EVIDENCE_SHA256)
        val group = "d".repeat(64)
        val row = "e".repeat(64)
        val sample = """{"group":"$group","row":"$row"}"""
        val owner = """"serial":"test-serial","appPid":37,"nonce":"${"a".repeat(32)}","sourceHost":"test-host""""
        val raw = """{
            "sessionId":"${binding["sessionId"].asString}","traceSha256":"$EVIDENCE_SHA256",
            "playBootNs":2000000000,"endBootNs":4000000000,
            "before":{$owner,"step":"Before","startUptime":"1.00","endUptime":"1.02","history":"absent","active":null,"saved":[$sample]},
            "during":{$owner,"step":"During","startUptime":"3.00","endUptime":"3.02","history":"present","active":$sample,"saved":[$sample]},
            "after":{$owner,"step":"After","startUptime":"5.00","endUptime":"5.03","history":"present","active":null,"saved":[$sample]}
        }"""
        fun replaySample(bytes: ByteArray): String? {
            Files.write(runDir.resolve("panel/group.json"), bytes)
            evidence.addProperty("panel/group.json", java.security.MessageDigest.getInstance("SHA-256").digest(bytes).toHexString())
            val output = JsonParser.parseString(replayWindowsE2e(save(record))).asJsonObject
            val results = output.getAsJsonObject("results")
            assertEquals("PASS", results["pictureProgress"].asString)
            return results["savedGroupWithEmptyHistory"]?.asString
        }
        fun outcome(text: String): String? = replaySample(text.toByteArray())

        assertEquals("PASS", outcome(raw))
        Files.write(runDir.resolve("panel/group.json"), "{".toByteArray())
        assertRejected(record)
        assertEquals("UNKNOWN", replaySample(byteArrayOf(0xc3.toByte(), 0x28)))
        for (invalid in listOf(
            "{",
            "[]",
            "$raw {}",
            "{}",
            raw.replace("playBootNs", "missing"),
            raw.replace("endBootNs", "missing"),
            raw.replaceFirst("appPid", "missing"),
            raw.replace("absent", "present"),
            raw.replaceFirst("\"history\":", "\"history\":\"present\",\"history\":"),
            raw.replaceFirst("\"before\":", "\"before\":null,\"before\":"),
            raw.replaceFirst("\"row\":", "\"r\\u006fw\":null,\"row\":"),
            raw.replaceFirst(row, "f".repeat(64)),
            raw.replaceFirst("[$sample]", "[$sample,$sample]"),
            raw.replaceFirst("[$sample]", "[]"),
            raw.replace("3.00", "2.00"),
            raw.replace("3.02", "3.99"),
            raw.replace("5.00", "3.99"),
            raw.replaceFirst("37,", "38,"),
            raw.replace("test-host", "other-host"),
            raw.replace("test-serial", "other-serial"),
            raw.replace("a".repeat(32), "c".repeat(32)),
            raw.replace("01234567-", "01234568-"),
            raw.replace(EVIDENCE_SHA256, "b".repeat(64)),
        )) {
            assertEquals("UNKNOWN", outcome(invalid))
        }
        evidence.remove("panel/group.json")
        val noSample = JsonParser.parseString(replayWindowsE2e(save(record))).asJsonObject
        assertEquals("UNKNOWN", noSample.getAsJsonObject("results")["savedGroupWithEmptyHistory"].asString)
        binding.addProperty("scenario", "retained-windows")
        storeRetainedCandidate(record)
        assertEquals("UNKNOWN", outcome(raw))
        binding.remove("observeGroup")
        assertEquals(null, outcome(raw))
    }

    /** A matching summary cannot establish native delivery, even with a plausible phone timestamp. */
    @Test
    fun replay_unboundContactSummary_cannotCreditDeliveryOrEcho() {
        val observed = readinessRun.copy(
            touchStimulus = TouchStimulus(PointerKind.TOUCH, "center", sentEpochMs = 2000, echoEpochMs = 2100),
            nativeContacts = listOf(NativeContact(PointerKind.TOUCH, "center", observedEpochMs = 3000)),
            echoAdvanced = true,
            unexpectedDrop = true,
        )
        val record = retainedRecord(observed, "retained-panel")
        val results = replayResults(record)

        assertEquals("UNKNOWN", results["inputDelivery"].asString)
        assertEquals("NOT_RUN", results["inputEcho"].asString)
        assertEquals("PASS", results["pictureProgress"].asString)
        assertEquals("FAIL", results["dropWatch"].asString)
    }

    @Test
    fun replay_retained_requiresDigestBoundWholeCandidate() {
        for (scenario in listOf("retained-panel", "retained-windows", "retained-readiness")) {
            val valid = retainedRecord(readinessRun, scenario)
            val output = JsonParser.parseString(replayWindowsE2e(save(valid))).asJsonObject
            assertEquals(scenario, valid["binding"], output["binding"])
            assertEquals(scenario, valid["evidence"], output["evidence"])
            assertEquals(scenario, Gson().toJsonTree(WindowsE2eVerdict.all(readinessRun)), output.getAsJsonObject("results"))
        }
        val legacy = retainedRecord(readinessRun, "retained-panel", withProfile = false)
        val legacyOutput = JsonParser.parseString(replayWindowsE2e(save(legacy))).asJsonObject
        assertEquals(legacy["binding"], legacyOutput["binding"])
        assertEquals(legacy["evidence"], legacyOutput["evidence"])
        assertEquals(Gson().toJsonTree(WindowsE2eVerdict.all(readinessRun)), legacyOutput.getAsJsonObject("results"))
        val positive = retainedRecord(readinessRun, "retained-panel")
        positive.getAsJsonObject("binding").addProperty("inspectInput", true)
        storeRetainedCandidate(positive)
        val inspectOutput = JsonParser.parseString(replayWindowsE2e(save(positive))).asJsonObject
        assertEquals(positive["binding"], inspectOutput["binding"])
        assertEquals(positive["evidence"], inspectOutput["evidence"])
        assertEquals(Gson().toJsonTree(WindowsE2eVerdict.all(readinessRun)), inspectOutput.getAsJsonObject("results"))
        val excluded = setOf("scenario", "sessionId", "nonce", "driverExit", "observeGroup", "observeOverlay")
        for (key in positive.getAsJsonObject("binding").keySet().filterNot { it in excluded }) {
            val changed = positive.deepCopy()
            val binding = changed.getAsJsonObject("binding")
            val target = binding.get(key)
            when {
                key == "observerSha256" -> (target as JsonObject).addProperty("tools/windows-e2e/extra.py", "0".repeat(64))
                key == "appPid" -> binding.addProperty(key, 38)
                key == "inspectInput" -> binding.addProperty(key, false)
                target is JsonPrimitive && target.isString ->
                    binding.addProperty(key, "0".repeat(target.asString.length))
                else -> binding.addProperty(key, "tampered")
            }
            try {
                assertRejected(changed)
            } catch (error: AssertionError) {
                throw AssertionError("binding field $key accepted without candidate match", error)
            }
        }
        val template = positive.getAsJsonObject("binding").deepCopy().apply {
            for (key in excluded) remove(key)
        }
        val file = runDir.resolve("candidate.json")
        val raw = Files.readAllBytes(file).decodeToString()
        val payloads = mapOf(
            "undecodable" to byteArrayOf(0xc3.toByte(), 0x28),
            "truncated" to "{".toByteArray(),
            "duplicate" to raw.replaceFirst("\"serial\":", "\"ser\\u0069al\":null,\"serial\":").toByteArray(),
            "missing field" to template.deepCopy().apply { remove("appSha256") }.toString().toByteArray(),
            "missing observer" to template.deepCopy().apply {
                getAsJsonObject("observerSha256").remove("tools/windows-e2e/sink_ui.py")
            }.toString().toByteArray(),
        )
        for ((reason, bytes) in payloads) {
            val changed = positive.deepCopy()
            storeEvidence(changed, "candidate.json", bytes)
            try {
                assertRejected(changed)
            } catch (error: AssertionError) {
                throw AssertionError("candidate payload $reason accepted", error)
            }
        }
        val missingCandidate = positive.deepCopy()
        missingCandidate.getAsJsonObject("evidence").remove("candidate.json")
        assertRejected(missingCandidate)
        val missingObserver = positive.deepCopy()
        missingObserver.getAsJsonObject("binding").getAsJsonObject("observerSha256")
            .remove("tools/windows-e2e/sink_ui.py")
        storeRetainedCandidate(missingObserver)
        assertRejected(missingObserver)
        val invalidPid = positive.deepCopy()
        invalidPid.getAsJsonObject("binding").addProperty("appPid", "abc")
        storeRetainedCandidate(invalidPid)
        assertRejected(invalidPid)
        val malformedHash = positive.deepCopy()
        malformedHash.getAsJsonObject("binding").addProperty("appSha256", "g".repeat(64))
        storeRetainedCandidate(malformedHash)
        assertRejected(malformedHash)
    }

    @Test
    fun replay_overlay_bindsPositiveObservationToRetainedStandardReadiness() {
        val record = overlayRecord()
        val binding = record.getAsJsonObject("binding")
        assertEquals("PASS", replayResults(record)["overlayPixels"]?.asString)
        binding.addProperty("appPid", "37")
        assertEquals("PASS", replayResults(record)["overlayPixels"]?.asString)

        for ((key, value) in mapOf(
            "scenario" to JsonPrimitive("retained-windows"),
            "profile" to JsonPrimitive("custom"),
            "driverExit" to JsonPrimitive(1),
            "appPid" to JsonPrimitive("38"),
        )) {
            val changed = record.deepCopy()
            changed.getAsJsonObject("binding").add(key, value)
            storeRetainedCandidate(changed)
            assertEquals(key, "UNKNOWN", replayResults(changed)["overlayPixels"]?.asString)
        }
    }

    @Test
    fun replay_overlay_doesNotOverrideMainVerdictsOrMissingPrerequisites() {
        val record = overlayRecord()
        for (observed in listOf(
            readinessRun.copy(dropObserved = false),
            readinessRun.copy(unexpectedDrop = true),
            readinessRun.copy(markerAdvanced = false),
            readinessRun.copy(cornersIntact = false),
            readinessRun.copy(cornersIntact = null),
            readinessRun.copy(windowsEnd = DisconnectPath(false, true, null)),
            readinessRun.copy(streamMode = VideoMode(640, 480, 30)),
        )) {
            record.add("run", Gson().toJsonTree(observed))
            val results = replayResults(record)
            assertEquals("UNKNOWN", results.remove("overlayPixels")?.asString)
            assertEquals(Gson().toJsonTree(WindowsE2eVerdict.all(observed)), results)
        }
    }

    @Test
    fun replay_overlay_needsBoundHashesAndTwoAdvancingOrderedFrames() {
        val record = overlayRecord()
        val raw = Files.readAllBytes(runDir.resolve(OVERLAY_PATH)).decodeToString()
        val overlay = JsonParser.parseString(raw).asJsonObject
        val frames = overlay.getAsJsonArray("frames")
        val first = frames[0].asJsonObject
        val second = frames[1].asJsonObject
        val invalid = mapOf(
            "wrong session" to raw.replace("01234567-", "01234568-"),
            "wrong serial" to raw.replace("test-serial", "other-serial"),
            "wrong host" to raw.replace("test-host", "other-host"),
            "wrong nonce" to raw.replace("a".repeat(32), "f".repeat(32)),
            "quoted PID" to raw.replace("\"appPid\":37", "\"appPid\":\"37\""),
            "trace digest substitution" to raw.replace(overlay["traceSha256"].asString, overlay["panelSha256"].asString),
            "cast digest substitution" to raw.replace(overlay["castSha256"].asString, overlay["traceSha256"].asString),
            "PNG digest substitution" to raw.replace(second["pngSha256"].asString, first["pngSha256"].asString),
            "reversed frames" to raw.replace(frames.toString(), "[$second,$first]"),
            "stale counter" to raw.replace(second["counterSha256"].asString, first["counterSha256"].asString),
            "empty frame list" to raw.replace(frames.toString(), "[]"),
            "empty counter" to raw.replace(second["counterSha256"].asString, ""),
            "changed labels" to raw.replaceFirst(first["labelSha256"].asString, "e".repeat(64)),
            "empty plot" to raw.replace("\"plotSpan\":40", "\"plotSpan\":0"),
            "no plot growth" to raw.replace("\"plotSpan\":80", "\"plotSpan\":40"),
            "plot past collector limit" to raw.replace("\"plotSpan\":80", "\"plotSpan\":901"),
            "plot past image" to raw.replace("\"width\":1280", "\"width\":800")
                .replace("\"plotSpan\":80", "\"plotSpan\":801"),
            "dimension mismatch" to raw.replaceFirst("\"width\":1280", "\"width\":1281"),
            "oversized dimensions" to raw.replace("\"width\":1280", "\"width\":8193"),
            "portrait" to raw.replace("\"width\":1280", "\"width\":640"),
            "noninteger dimensions" to raw.replace("\"height\":720", "\"height\":720.0"),
            "quoted plot span" to raw.replace("\"plotSpan\":80", "\"plotSpan\":\"80\""),
            "unbound timing or screen" to raw.replace("\"advanced\":true", "\"advanced\":false"),
            "quoted progression" to raw.replace("\"advanced\":true", "\"advanced\":\"true\""),
            "unexpected field" to raw.replace("\"advanced\":true", "\"advanced\":true,\"extra\":0"),
        )
        for ((reason, altered) in invalid) {
            storeEvidence(record, OVERLAY_PATH, altered.toByteArray())
            assertEquals(reason, "UNKNOWN", replayResults(record)["overlayPixels"]?.asString)
        }

        storeEvidence(record, OVERLAY_PATH, raw.replace("\"plotSpan\":80", "\"plotSpan\":900").toByteArray())
        assertEquals("collector limit", "PASS", replayResults(record)["overlayPixels"]?.asString)

        val duplicatePng = Files.readAllBytes(runDir.resolve("readiness/overlay-1.png"))
        storeEvidence(record, "readiness/overlay-2.png", duplicatePng)
        storeEvidence(record, OVERLAY_PATH, invalid.getValue("PNG digest substitution").toByteArray())
        assertEquals("identical bound PNGs", "UNKNOWN", replayResults(record)["overlayPixels"]?.asString)
    }

    @Test
    fun replay_overlay_malformedPayloadIsUnknownButChangedEvidenceRejectsRecord() {
        val record = overlayRecord()
        val raw = Files.readAllBytes(runDir.resolve(OVERLAY_PATH)).decodeToString()
        for (bytes in listOf(
            byteArrayOf(0xc3.toByte(), 0x28),
            "{".toByteArray(),
            "[]".toByteArray(),
            "$raw {}".toByteArray(),
            raw.replace("\"advanced\":", "\"advanc\\u0065d\":false,\"advanced\":").toByteArray(),
            raw.replaceFirst("\"plotSpan\":", "\"plot\\u0053pan\":0,\"plotSpan\":").toByteArray(),
        )) {
            storeEvidence(record, OVERLAY_PATH, bytes)
            assertEquals("UNKNOWN", replayResults(record)["overlayPixels"]?.asString)
        }
        Files.write(runDir.resolve(OVERLAY_PATH), raw.toByteArray())
        assertRejected(record)
    }

    @Test
    fun replay_overlay_isOptInAndNeedsAllReadinessEvidenceWithoutAnErrorLog() {
        val record = overlayRecord()
        val binding = record.getAsJsonObject("binding")
        for (flag in listOf(null, JsonPrimitive(false), JsonPrimitive("true"))) {
            if (flag == null) binding.remove("observeOverlay") else binding.add("observeOverlay", flag)
            val expected = JsonObject().apply {
                add("binding", binding)
                add("ruleVersion", record["ruleVersion"])
                add("evidence", record["evidence"])
                add("results", Gson().toJsonTree(WindowsE2eVerdict.all(readinessRun)))
            }
            assertEquals(Gson().toJson(expected), replayWindowsE2e(save(record)))
        }
        binding.addProperty("observeOverlay", true)
        for (path in listOf(
            OVERLAY_PATH, "readiness/overlay-ui.jsonl", "readiness/overlay-2.png", "readiness/connected-cast.json",
        )) {
            val changed = record.deepCopy()
            changed.getAsJsonObject("evidence").remove(path)
            assertEquals(path, "UNKNOWN", replayResults(changed)["overlayPixels"]?.asString)
        }
        val errorPath = "readiness/overlay-error.log"
        storeEvidence(record, errorPath, "incomplete".toByteArray())
        assertEquals("UNKNOWN", replayResults(record)["overlayPixels"]?.asString)
        record.getAsJsonObject("evidence").remove(errorPath)
        assertEquals("UNKNOWN", replayResults(record)["overlayPixels"]?.asString)
    }

    private val readinessRun = run.copy(
        streamMode = mode,
        dropObserved = true,
        cornersIntact = true,
        windowsEnd = DisconnectPath(true, true, null),
    )

    private fun overlayRecord(): JsonObject {
        val record = retainedRecord(readinessRun, "retained-readiness")
        val binding = record.getAsJsonObject("binding").apply {
            addProperty("observeOverlay", true)
        }
        val overlay = JsonObject().apply {
            for (key in listOf("serial", "sessionId", "nonce", "appPid")) add(key, binding[key])
            add("sourceHost", binding["host"])
            addProperty("advanced", true)
            for ((key, file) in mapOf(
                "traceSha256" to "trace.tar",
                "castSha256" to "connected-cast.json",
                "panelSha256" to "panel-open.png",
                "uiSha256" to "overlay-ui.jsonl",
                "capturesSha256" to "overlay-captures.jsonl",
                "patternSha256" to "pattern.log",
            )) {
                addProperty(key, storeEvidence(record, "readiness/$file", file.toByteArray()))
            }
            add("frames", JsonArray().apply {
                for (index in 1..2) add(JsonObject().apply {
                    val file = "overlay-$index.png"
                    addProperty("pngSha256", storeEvidence(record, "readiness/$file", file.toByteArray()))
                    addProperty("labelSha256", "d".repeat(64))
                    addProperty("counterSha256", (if (index == 1) "b" else "c").repeat(64))
                    addProperty("plotSpan", index * 40)
                    addProperty("width", 1280)
                    addProperty("height", 720)
                })
            })
        }
        storeEvidence(record, OVERLAY_PATH, overlay.toString().toByteArray())
        return record
    }

    private fun storeRetainedCandidate(record: JsonObject) {
        val candidate = record.getAsJsonObject("binding").deepCopy().apply {
            for (key in listOf("scenario", "sessionId", "nonce", "driverExit", "observeGroup", "observeOverlay")) {
                remove(key)
            }
            val pid = get("appPid")
            if (pid is JsonPrimitive && pid.isString) {
                pid.asString.toIntOrNull()?.let { addProperty("appPid", it) }
            }
        }
        storeEvidence(record, "candidate.json", candidate.toString().toByteArray())
    }

    private fun retainedRecord(observed: WindowsE2eRun, scenario: String, withProfile: Boolean = true): JsonObject {
        val record = record(observed)
        record.getAsJsonObject("binding").apply {
            addProperty("scenario", scenario)
            addProperty("sinkName", "Test receiver")
            addProperty("appPid", 37)
            addProperty("driverExit", 0)
            if (withProfile) addProperty("profile", "standard")
            add("observerSha256", JsonObject().apply {
                for (file in listOf("WindowsCast.ps1", "Invoke-Retained.ps1", "Invoke-Leg.ps1", "sink_ui.py")) {
                    addProperty("tools/windows-e2e/$file", "d".repeat(64))
                }
            })
        }
        storeRetainedCandidate(record)
        return record
    }

    private fun replayResults(record: JsonObject): JsonObject =
        JsonParser.parseString(replayWindowsE2e(save(record))).asJsonObject.getAsJsonObject("results")

    private fun storeEvidence(record: JsonObject, path: String, bytes: ByteArray): String {
        val file = runDir.resolve(path)
        Files.createDirectories(file.parent)
        Files.write(file, bytes)
        val digest = MessageDigest.getInstance("SHA-256").digest(bytes).toHexString()
        record.getAsJsonObject("evidence").addProperty(path, digest)
        return digest
    }

    private fun record(observed: WindowsE2eRun = run): JsonObject {
        val raw = runDir.resolve(EVIDENCE_PATH)
        Files.createDirectories(raw.parent)
        Files.write(raw, "abc".toByteArray())
        return JsonParser.parseString(WindowsE2eVerdict.encodeRun(observed)).asJsonObject.apply {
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
        assertThrows(RuntimeException::class.java) { replayWindowsE2e(path) }
    }

    private fun moveEvidenceBinding(record: JsonObject, path: String) {
        val evidence = record.getAsJsonObject("evidence")
        evidence.add(path, evidence.remove(EVIDENCE_PATH))
    }

    private companion object {
        const val EVIDENCE_PATH = "capture/raw.log"
        const val EVIDENCE_SHA256 = "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad"
        const val OVERLAY_PATH = "readiness/overlay.json"
    }
}
