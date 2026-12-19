package me.trinitrix.mirax.wfd.rtsp

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import me.trinitrix.mirax.session.VideoMode
import me.trinitrix.mirax.synthetic.SyntheticRtp
import me.trinitrix.mirax.wfd.replyAndFlush
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeNoException
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.OutputStream
import java.net.DatagramPacket
import java.net.InetAddress
import java.nio.file.Files

/** Verifies the persisted debug observation at the successful-flush boundary without sockets. */
class NegotiationTraceTest {
    @get:Rule
    val temp = TemporaryFolder()

    @Test
    fun m3_retainsLateKnownKeysAndCompleteWireFormatsWithoutPrivateData() {
        val cache = optedInCache()
        val trace = checkNotNull(NegotiationTrace.open(cache, 7))
        val modes = (List(52) { VideoMode(800 + 2 * it, 1280, 30) } + listOf(
            VideoMode(800, 1280, 60), VideoMode(1280, 720, 30), VideoMode(1920, 1280, 30),
        )).toSet()
        val session = RtspSinkSession(WfdCapabilityTable(modes, modes.first(), FRIENDLY_NAME, touchEnabled = true))
        val knownQuery = listOf(
            "wfd_video_formats", "wfd_audio_codecs", "wfd_uibc_capability", "wfd2_video_formats",
            "wfd2_audio_codecs", "wfdx_video_formats", "microsoft_video_formats", "microsoft_audio_mute",
            "wfd_uibc_setting",
        )
        val unrelated = listOf("wfd_client_rtp_ports", "wfd_display_edid", "intel_friendly_name", "secret_key") +
            List(24) { "unrelated_extension_parameter_$it" }
        val body = (knownQuery.take(2) + unrelated + knownQuery.drop(2)).joinToString("\r\n", postfix = "\r\n")
        val request = request("GET_PARAMETER", 2, body)
        val replies = session.handle(request)
        val reply = replies.single()
        assertTrue(request.indexOf("microsoft_video_formats") > 700)
        assertTrue(reply.indexOf("microsoft_custom_video_formats:") > 700)

        trace.record(request, replies, null)
        assertTrue(results(cache).isEmpty())
        trace.finish()

        val file = results(cache).single()
        val json = parse(file)
        assertEquals(7L, json["sequence"].asLong)
        assertEquals(NONCE, json["nonce"].asString)
        assertEquals("negotiation-7-${json["sessionId"].asString}.json", file.name)
        assertTrue(json["complete"].asBoolean)
        val m3 = json.getAsJsonArray("exchanges").single().asJsonObject
        assertEquals("GET_PARAMETER", m3["method"].asString)
        assertEquals(2, m3["cseq"].asInt)
        assertEquals(1, m3["order"].asInt)
        assertTrue(m3["elapsedNs"].asLong >= 0L)
        assertEquals(knownQuery, m3.getAsJsonArray("query").map { it.asString })
        val video = m3.getAsJsonObject("videoFormats")
        assertEquals(setOf(
            "wfd_video_formats", "wfd2_video_formats", "wfdx_video_formats", "microsoft_video_formats",
            "microsoft_custom_video_formats",
        ), video.keySet())
        for (key in video.keySet()) {
            val wireValue = reply.lineSequence().single { it.startsWith("$key: ") }.substringAfter(": ")
            assertEquals(wireValue, video[key].asString)
        }
        assertTrue(video["microsoft_custom_video_formats"].asString.length > 700)
        val audio = m3.getAsJsonObject("audio")
        assertTrue(audio["wfd_audio_codecs"].asBoolean)
        assertTrue(audio["wfd2_audio_codecs"].asBoolean)
        assertTrue(audio.has("microsoft_audio_mute"))
        val uibc = m3.getAsJsonObject("uibc")
        val hidc = uibc.getAsJsonObject("wfd_uibc_capability")
        assertTrue(hidc["hidc"].asBoolean)
        assertTrue(hidc["multiTouch"].asBoolean)
        assertFalse(hidc["portPresent"].asBoolean)
        assertEquals("none", uibc["wfd_uibc_setting"].asString)
        val text = file.readText()
        for (secret in listOf(
            PRIVATE_URL, "X-Private", "pair-secret", FRIENDLY_NAME, "intel_friendly_name", "secret_key",
            "unrelated_extension", "wfd_display_edid", "00FFFFFFFFFFFF00", "wfd_client_rtp_ports", "LPCM", "port=",
        )) assertFalse(secret, text.contains(secret))
    }

    @Test
    fun m4_retainsRepeatedSelectionsAndDoesNotCopyStickyModeIntoUibcOnlySet() {
        val cache = optedInCache()
        val trace = checkNotNull(NegotiationTrace.open(cache, 7))
        val mode = VideoMode(320, 240, 15)
        val reselected = VideoMode(1600, 1200, 60)
        val session = RtspSinkSession(WfdCapabilityTable(setOf(mode, reselected), mode, FRIENDLY_NAME))
        val body = "wfd_presentation_URL: $PRIVATE_URL none\r\n" +
            "microsoft_custom_video_formats: 0140 00F0 000F\r\n" +
            "wfd_client_rtp_ports: RTP/AVP/UDP;unicast 19000 0 mode=play\r\n" +
            "wfd_uibc_capability: input_category_list=HIDC; hidc_cap_list=SingleTouch/USB; port=54321\r\n"
        for (cseq in 3..4) {
            val request = request("SET_PARAMETER", cseq, body)
            val replies = session.handle(request)
            assertEquals(mode, session.snapshot.selectedMode)
            trace.record(request, replies, mode)
        }
        val uibcOnly = request("SET_PARAMETER", 5, "wfd_uibc_setting: enable\r\n")
        trace.record(uibcOnly, session.handle(uibcOnly), null)
        val bitmap = request("SET_PARAMETER", 6, "wfd2_video_formats: $WINDOWS_M4_BITMAP\r\n")
        val bitmapOutcome = session.handle(bitmap)
        trace.record(bitmap, bitmapOutcome, bitmapOutcome.acceptedMode)
        trace.finish()

        val file = results(cache).single()
        val sets = parse(file).getAsJsonArray("exchanges").map { it.asJsonObject }
        assertEquals(listOf(3, 4, 5, 6), sets.map { it["cseq"].asInt })
        assertEquals(listOf(1, 2, 3, 4), sets.map { it["order"].asInt })
        val timestamps = sets.map { it["elapsedNs"].asLong }
        assertEquals(timestamps.sorted(), timestamps)
        assertEquals(listOf(320, 320, null, 1600), sets.map { it.getAsJsonObject("acceptedMode")?.get("width")?.asInt })
        assertEquals(listOf(240, 240, null, 1200), sets.map { it.getAsJsonObject("acceptedMode")?.get("height")?.asInt })
        assertEquals(listOf(15, 15, null, 60), sets.map { it.getAsJsonObject("acceptedMode")?.get("refreshHz")?.asInt })
        assertEquals(WINDOWS_M4_BITMAP, sets[3].getAsJsonObject("videoFormats")["wfd2_video_formats"].asString)
        assertEquals("enable", sets[2].getAsJsonObject("uibc")["wfd_uibc_setting"].asString)
        val uibc = sets[0].getAsJsonObject("uibc").getAsJsonObject("wfd_uibc_capability")
        assertTrue(uibc["singleTouch"].asBoolean)
        assertTrue(uibc["portPresent"].asBoolean)
        assertEquals(setOf("hidc", "singleTouch", "multiTouch", "portPresent"), uibc.keySet())
        assertFalse(file.readText().contains(PRIVATE_URL))
    }

    @Test
    fun m4_retainsReselectionWithLeadingRequestWhitespace() {
        val cache = optedInCache()
        val trace = checkNotNull(NegotiationTrace.open(cache, 7))
        val firstMode = VideoMode(320, 240, 15)
        val session = RtspSinkSession(
            WfdCapabilityTable(setOf(firstMode, VideoMode(1600, 1200, 60)), firstMode, FRIENDLY_NAME),
        )
        val first = request("SET_PARAMETER", 3, "microsoft_custom_video_formats: 0140 00F0 000F\r\n")
        val firstOutcome = session.handle(first)
        trace.record(first, firstOutcome, firstOutcome.acceptedMode)
        assertEquals(firstMode, firstOutcome.acceptedMode)

        val second = " \t" + request("SET_PARAMETER", 4, "wfd2_video_formats: $WINDOWS_M4_BITMAP\r\n")
        val replies = session.handle(second)
        assertEquals(listOf("RTSP/1.0 200 OK\r\nCSeq: 4\r\n\r\n"), replies)
        assertEquals(VideoMode(1600, 1200, 60), replies.acceptedMode)
        trace.record(second, replies, replies.acceptedMode)
        trace.finish()

        val json = parse(results(cache).single())
        assertTrue(json["complete"].asBoolean)
        val exchanges = json.getAsJsonArray("exchanges").map { it.asJsonObject }
        assertEquals(listOf(3, 4), exchanges.map { it["cseq"].asInt })
        assertEquals(listOf(320, 1600), exchanges.map { it.getAsJsonObject("acceptedMode")["width"].asInt })
    }

    @Test
    fun m4_bareCarriageReturnPrefixInvalidatesEarlierSelection() {
        val cache = optedInCache()
        val trace = checkNotNull(NegotiationTrace.open(cache, 7))
        val firstMode = VideoMode(320, 240, 15)
        val session = RtspSinkSession(
            WfdCapabilityTable(setOf(firstMode, VideoMode(1600, 1200, 60)), firstMode, FRIENDLY_NAME),
        )
        val first = request("SET_PARAMETER", 3, "microsoft_custom_video_formats: 0140 00F0 000F\r\n")
        val firstOutcome = session.handle(first)
        trace.record(first, firstOutcome, firstOutcome.acceptedMode)
        assertEquals(firstMode, firstOutcome.acceptedMode)

        val second = "\r" + request("SET_PARAMETER", 4, "wfd2_video_formats: $WINDOWS_M4_BITMAP\r\n")
        val replies = session.handle(second)
        assertEquals(listOf("RTSP/1.0 200 OK\r\nCSeq: 4\r\n\r\n"), replies)
        assertEquals(VideoMode(1600, 1200, 60), replies.acceptedMode)
        trace.record(second, replies, replies.acceptedMode)
        trace.finish()

        assertEquals("Malformed framing must invalidate the whole receipt", 0, results(cache).size)
    }

    @Test
    fun secondReplyWriteFailure_discardsEarlierSelection() {
        val cache = optedInCache()
        val trace = checkNotNull(NegotiationTrace.open(cache, 7))
        val failure = IOException("SETUP write failed")
        val output = object : ByteArrayOutputStream() {
            override fun write(bytes: ByteArray, offset: Int, length: Int) {
                if (size() > 0) {
                    assertTrue(String(bytes, offset, length, Charsets.US_ASCII).startsWith("SETUP "))
                    throw failure
                }
                super.write(bytes, offset, length)
            }
        }

        val thrown = assertThrows(IOException::class.java) { replyToSetupReselection(trace, output) }
        assertSame(failure, thrown)
        assertEquals(RESELECTION_ACK, output.toString(Charsets.US_ASCII.name()))
        assertEquals("Interrupted SET must not publish the old selection", 0, results(cache).size)
    }

    @Test
    fun flushFailureAfterSetupReplies_discardsEarlierSelection() {
        val cache = optedInCache()
        val trace = checkNotNull(NegotiationTrace.open(cache, 7))
        val failure = IOException("SETUP flush failed")
        val output = object : ByteArrayOutputStream() {
            override fun flush() = throw failure
        }

        val thrown = assertThrows(IOException::class.java) { replyToSetupReselection(trace, output) }
        assertSame(failure, thrown)
        assertTrue(output.toString(Charsets.US_ASCII.name()).startsWith("${RESELECTION_ACK}SETUP "))
        assertEquals("Interrupted SET must not publish the old selection", 0, results(cache).size)
    }

    @Test
    fun successfulSetupReselection_persistsBothSelections() {
        val cache = optedInCache()
        val trace = checkNotNull(NegotiationTrace.open(cache, 7))
        val output = ByteArrayOutputStream()
        replyToSetupReselection(trace, output)

        assertTrue(output.toString(Charsets.US_ASCII.name()).startsWith("${RESELECTION_ACK}SETUP "))
        val json = parse(results(cache).single())
        assertTrue(json["complete"].asBoolean)
        val exchanges = json.getAsJsonArray("exchanges").map { it.asJsonObject }
        assertEquals(listOf(3, 4), exchanges.map { it["cseq"].asInt })
        assertEquals(listOf(320, 1600), exchanges.map { it.getAsJsonObject("acceptedMode")["width"].asInt })
    }

    /** The wire sample contradicts both the selected mode and the synthetic packet cadence. */
    @Test
    fun stream_keepsActualAvcTimingSeparateFromTheAcceptedMode() {
        val cache = optedInCache()
        val trace = checkNotNull(NegotiationTrace.open(cache, 7))
        val mode = VideoMode(320, 240, 15)
        val session = RtspSinkSession(WfdCapabilityTable(setOf(mode), mode, FRIENDLY_NAME))
        val select = request("SET_PARAMETER", 3, "microsoft_custom_video_formats: 0140 00F0 000F\r\n")
        session.replyAndFlush(select, ByteArrayOutputStream(), trace) {}
        val peer = InetAddress.getLoopbackAddress()
        val demux = MpegTsDepacketizer(trace.avcObserver { true })
        val idr = checkNotNull(javaClass.getResourceAsStream("/avc-fixed-60.h264")).use { it.readBytes() }
        val source = SyntheticRtp()
        val timed = idr.copyOf().apply {
            val vui = indexOf(1.toByte()) + 1 + 19
            assertEquals(0x23, this[vui].toInt())
            this[vui] = 0x27 // Set pic_struct_present_flag on the fixed-rate fixture.
        }
        val slice = (0 until timed.size - 3).first { index ->
            timed[index] == 0.toByte() && timed[index + 1] == 0.toByte() &&
                timed[index + 2] == 1.toByte() && timed[index + 3] == 0x65.toByte()
        }
        val sei = byteArrayOf(0, 0, 1, 6, 1, 1, 4, 0x80.toByte())
        val withTiming = timed.copyOfRange(0, slice) + sei + timed.copyOfRange(slice, timed.size)
        for (frame in listOf(idr, withTiming)) for (packet in source.frame(frame)) {
            val datagram = DatagramPacket(packet, packet.size, peer, 5000)
            demux.pushRtp(packet, packet.size, trace.packetEpoch(trace.streamEpoch, peer, datagram))
        }
        trace.finish()

        val json = parse(results(cache).single())
        val exchange = json.getAsJsonArray("exchanges").single().asJsonObject
        assertEquals(15, exchange.getAsJsonObject("acceptedMode")["refreshHz"].asInt)
        val samples = json.getAsJsonArray("avcSamples")
        assertEquals(2, samples.size())
        val timedSample = samples[1].asJsonObject
        assertEquals(60, timedSample["nominalHz"].asInt)
        assertEquals(0, timedSample["picStruct"]?.asInt)
        val sample = samples[0].asJsonObject
        assertEquals(1, sample["selectionOrder"].asInt)
        assertTrue(sample["elapsedNs"].asLong >= exchange["elapsedNs"].asLong)
        assertEquals(64, sample["width"].asInt)
        assertEquals(46, sample["height"].asInt)
        assertEquals(60, sample["nominalHz"].asInt)
        assertEquals(1L, sample["numUnitsInTick"].asLong)
        assertEquals(120L, sample["timeScale"].asLong)
        assertEquals(setOf(
            "selectionOrder", "elapsedNs", "width", "height", "spsId", "ppsId", "progressive",
            "numUnitsInTick", "timeScale", "fixedFrameRate", "picStructPresent", "nominalHz",
        ), sample.keySet())
    }

    /** An identical reselection still splits observations; only the current peer and run count. */
    @Test
    fun stream_rejectsForeignLateAndInFlightPacketsWithoutChangingPlayback() {
        val cache = optedInCache()
        val trace = checkNotNull(NegotiationTrace.open(cache, 7))
        val mode = VideoMode(320, 240, 15)
        val session = RtspSinkSession(WfdCapabilityTable(setOf(mode), mode, FRIENDLY_NAME))
        val peer = InetAddress.getLoopbackAddress()
        val other = InetAddress.getByAddress(byteArrayOf(192.toByte(), 0, 2, 7))
        val source = SyntheticRtp()
        val idr = checkNotNull(javaClass.getResourceAsStream("/avc-fixed-60.h264")).use { it.readBytes() }
        var active = true
        val demux = MpegTsDepacketizer(trace.avcObserver { active })
        fun frame(epoch: Int = trace.streamEpoch, sender: InetAddress = peer) {
            for (packet in source.frame(idr)) {
                val datagram = DatagramPacket(packet, packet.size, sender, 5000)
                demux.pushRtp(packet, packet.size, trace.packetEpoch(epoch, peer, datagram))
            }
            assertTrue(idr.contentEquals(demux.poll()))
        }
        val body = "microsoft_custom_video_formats: 0140 00F0 000F\r\n"
        frame()
        session.replyAndFlush(request("SET_PARAMETER", 3, body), ByteArrayOutputStream(), trace) {}
        val previous = trace.streamEpoch
        frame()
        val output = object : ByteArrayOutputStream() {
            override fun flush() {
                assertEquals(0, trace.streamEpoch)
                frame(previous)
            }
        }
        session.replyAndFlush(" \t" + request("SET_PARAMETER", 4, body), output, trace) {}
        frame(previous)
        frame(sender = other)
        active = false
        frame()
        active = true
        session.replyAndFlush(request("SET_PARAMETER", 5, "wfd_uibc_setting: enable\r\n"), output, trace) {}
        frame()
        val rejectedOutcome = session.handle(request("SET_PARAMETER", 6, "microsoft_custom_video_formats: none\r\n"))
        val rejected = rejectedOutcome.single()
        assertTrue(rejected.startsWith("RTSP/1.0 451 Parameter Not Understood\r\nCSeq: 6\r\n"))
        assertNull(rejectedOutcome.acceptedMode)
        assertEquals(mode, session.snapshot.selectedMode)
        trace.finish()
        assertEquals(0, trace.streamEpoch)
        frame()

        val json = parse(results(cache).single())
        val samples = json.getAsJsonArray("avcSamples").map { it.asJsonObject }
        assertEquals(listOf(1, 2), samples.map { it["selectionOrder"].asInt })
        assertTrue(samples.none { it.has("lastElapsedNs") })
        assertFalse(json["avcTruncated"].asBoolean)
    }

    /** The repeated loopback IDR must not overflow the receipt or hide a later change. */
    @Test
    fun stream_groupsRepeatedSamplesButPreservesBothSelectionOrders() {
        val cache = optedInCache()
        val trace = checkNotNull(NegotiationTrace.open(cache, 7))
        val mode = VideoMode(320, 240, 15)
        val session = RtspSinkSession(WfdCapabilityTable(setOf(mode), mode, FRIENDLY_NAME))
        val idr = checkNotNull(javaClass.getResourceAsStream("/avc-fixed-60.h264")).use { it.readBytes() }
        val observer = trace.avcObserver { true }
        for (cseq in 3..4) {
            val request = request("SET_PARAMETER", cseq, "microsoft_custom_video_formats: 0140 00F0 000F\r\n")
            session.replyAndFlush(request, ByteArrayOutputStream(), trace) {}
            repeat(160) { observer.onCompleteAvc(trace.streamEpoch, idr) }
        }
        trace.finish()

        val json = parse(results(cache).single())
        val samples = json.getAsJsonArray("avcSamples").map { it.asJsonObject }
        assertEquals(listOf(1, 2), samples.map { it["selectionOrder"].asInt })
        assertTrue(samples.all { it["lastElapsedNs"].asLong > it["elapsedNs"].asLong })
        assertFalse(json["avcTruncated"].asBoolean)
    }

    /** Record the first terminal event, not a cleanup event or a guessed stop owner. */
    @Test
    fun lifecycle_keepsFirstPlayAndEndAndSealsMediaBeforeCleanup() {
        val cache = optedInCache()
        val trace = checkNotNull(NegotiationTrace.open(cache, 7))
        val mode = VideoMode(320, 240, 15)
        val session = RtspSinkSession(WfdCapabilityTable(setOf(mode), mode, FRIENDLY_NAME))
        val select = request("SET_PARAMETER", 3, "microsoft_custom_video_formats: 0140 00F0 000F\r\n")
        session.replyAndFlush(select, ByteArrayOutputStream(), trace) {}
        trace.observeState("PLAYING")
        val epoch = trace.streamEpoch
        trace.observeState(PRIVATE_URL)
        val observer = trace.avcObserver { true }
        val idr = checkNotNull(javaClass.getResourceAsStream("/avc-fixed-60.h264")).use { it.readBytes() }
        observer.onCompleteAvc(epoch, idr)
        trace.observeState("PLAYING")
        trace.observeState("EOF")
        observer.onCompleteAvc(epoch, idr)
        trace.observeState("LOCAL_CLOSE")
        trace.finish()

        val json = parse(results(cache).single())
        val sample = json.getAsJsonArray("avcSamples").single().asJsonObject
        assertFalse(sample.has("lastElapsedNs"))
        val play = json.getAsJsonObject("play")
        val end = json.getAsJsonObject("end")
        assertTrue(play["elapsedNs"].asLong <= sample["elapsedNs"].asLong)
        assertTrue(end["elapsedNs"].asLong >= sample["elapsedNs"].asLong)
        assertTrue(end["bootNs"].asLong >= play["bootNs"].asLong)
        assertEquals("EOF", end["state"].asString)
        assertFalse(json.toString().contains(PRIVATE_URL))
    }

    /** Read the final socket receipt, including odd-byte writes and silence that reached the output. */
    @Test
    fun audio_acceptedStereoWindowsSurviveSplitWritesAndSealAtFirstTerminal() {
        val cache = optedInCache()
        val trace = checkNotNull(NegotiationTrace.open(cache, 7))
        trace.record(M3, listOf(M3_REPLY), null)
        assertNull(trace.pcmObserver { true })
        trace.setupAudio()
        trace.observeState("PLAYING")
        trace.receiveAudio()
        val accept = checkNotNull(trace.pcmObserver { true })
        val a = toneWindow(750)
        val quiet = ByteArray(a.size)
        val b = toneWindow(1250)
        val bytes = byteArrayOf(3, 2, 1) + a + a + quiet + b + byteArrayOf(127, 126)
        accept(bytes, 3, 1)
        accept(bytes, 4, 1921)
        accept(bytes, 1925, bytes.size - 1927)
        accept(quiet, 0, quiet.size - 1)
        trace.observeState("TEARDOWN")
        accept(quiet, 0, quiet.size)
        trace.finish()

        val pcm = checkNotNull(parse(results(cache).single()).getAsJsonObject("pcm"))
        assertTrue(pcm["valid"].asBoolean)
        assertFalse(pcm["truncated"].asBoolean)
        val runs = pcm["runs"].asJsonArray.map { it.asJsonObject }
        assertEquals(listOf("A", "QUIET", "B"), runs.map { it["kind"].asString })
        assertEquals(listOf(2, 1, 1), runs.map { it["windows"].asInt })
        assertTrue(runs.all { it["firstBootNs"].asLong <= it["lastBootNs"].asLong })
        assertTrue(runs[0]["minPowerPermille"].asInt >= 990)
        assertEquals(0, runs[1]["maxRms"].asInt)
        assertTrue(runs[2]["minRms"].asInt in 700..710)
    }

    @Test
    fun audio_foreignPacketOrSecondPlaybackInvalidatesOnlyPcm() {
        val tone = toneWindow(750)
        for (reason in listOf("foreign", "restarted", "stale")) {
            val cache = optedInCache()
            val trace = checkNotNull(NegotiationTrace.open(cache, 7))
            trace.record(M3, listOf(M3_REPLY), null)
            trace.setupAudio()
            trace.observeState("PLAYING")
            trace.receiveAudio()
            var current = true
            val accept = checkNotNull(trace.pcmObserver { current })
            accept(tone, 0, tone.size)
            when (reason) {
                "foreign" -> trace.packetEpoch(
                    0, InetAddress.getLoopbackAddress(), DatagramPacket(tone, tone.size, InetAddress.getByName("192.0.2.11"), 5000),
                )
                "restarted" -> assertNull(trace.pcmObserver { true })
                "stale" -> current = false
            }
            accept(tone, 0, tone.size)
            trace.observeState("EOF")
            trace.finish()
            val receipt = parse(results(cache).single())
            assertEquals(1, receipt["exchanges"].asJsonArray.size())
            assertFalse(reason, receipt["pcm"].asJsonObject["valid"].asBoolean)
            assertFalse(receipt.toString().contains("192.0.2.11"))
        }
    }

    @Test
    fun audio_monoAndOtherFrequenciesDoNotMatchAndRunsAreBounded() {
        val cache = optedInCache()
        val trace = checkNotNull(NegotiationTrace.open(cache, 7))
        trace.record(M3, listOf(M3_REPLY), null)
        trace.setupAudio()
        trace.observeState("PLAYING")
        trace.receiveAudio()
        val accept = checkNotNull(trace.pcmObserver { true })
        val mono = toneWindow(750, right = false)
        val unrelated = toneWindow(1050)
        accept(mono, 0, mono.size)
        accept(unrelated, 0, unrelated.size)
        val a = toneWindow(750)
        val b = toneWindow(1250)
        repeat(200) {
            accept(a, 0, a.size)
            accept(b, 0, b.size)
        }
        trace.observeState("EOF")
        trace.finish()
        val pcm = parse(results(cache).single()).getAsJsonObject("pcm")
        val runs = pcm["runs"].asJsonArray
        assertEquals("OTHER", runs[0].asJsonObject["kind"].asString)
        assertEquals(2, runs[0].asJsonObject["windows"].asInt)
        assertTrue(pcm["truncated"].asBoolean)
        assertTrue(runs.size() <= 96)
        assertEquals(
            setOf("kind", "firstBootNs", "lastBootNs", "windows", "maxGapNs", "minRms", "maxRms", "minPowerPermille"),
            runs[0].asJsonObject.keySet(),
        )
    }

    /** A previous source socket may still send from the same RTSP host to the reused sink port. */
    @Test
    fun audio_onlyAcceptsTheSetupRtpSourceWithoutSavingItsIdentity() {
        for (reason in listOf("match", "oldPort", "oldSsrc", "missing", "ambiguous")) {
            val cache = optedInCache()
            val trace = checkNotNull(NegotiationTrace.open(cache, 7))
            trace.record(M3, listOf(M3_REPLY), null)
            if (reason != "missing") trace.setupAudio(if (reason == "ambiguous") ";server_port=5004-5005" else "")
            trace.observeState("PLAYING")
            trace.receiveAudio(if (reason == "oldPort") 5004 else 5000, if (reason == "oldSsrc") 44 else 42)
            val tone = toneWindow(750)
            trace.pcmObserver { true }?.invoke(tone, 0, tone.size)
            trace.observeState("EOF")
            trace.finish()
            val receipt = parse(results(cache).single())
            assertEquals(reason, reason == "match", receipt.getAsJsonObject("pcm")?.get("valid")?.asBoolean == true)
            assertFalse(receipt.toString().contains("server_port"))
            assertFalse(receipt.toString().contains("ssrc"))
        }
    }

    /** A SETUP that the session accepts but the observer cannot parse must supersede the old sender. */
    @Test
    fun audio_repeatSetupWithPaddedStatusNeverCreditsTheEarlierSender() {
        val cache = optedInCache()
        val trace = checkNotNull(NegotiationTrace.open(cache, 7))
        val mode = VideoMode(1280, 720, 30)
        val session = RtspSinkSession(WfdCapabilityTable(setOf(mode), mode, FRIENDLY_NAME))
        val output = ByteArrayOutputStream()
        session.replyAndFlush(M3, output, trace) {}
        session.replyAndFlush(request("SET_PARAMETER", 3, "wfd_trigger_method: SETUP\r\n"), output, trace) {}
        val firstTransport =
            "RTP/AVP/UDP;unicast;client_port=19000-19001;server_port=5000-5001;ssrc=abc1232a"
        val firstReply = "RTSP/1.0 200 OK\r\nCSeq: 1\r\nSession: 12345678\r\n" +
            "Transport: $firstTransport\r\n\r\n"
        session.replyAndFlush(firstReply, output, trace) {}
        assertEquals("READY_TO_PLAY", session.snapshot.state)
        session.replyAndFlush(response(2, ""), output, trace) {}
        session.replyAndFlush(response(3, ""), output, trace) {}
        assertEquals("PLAYING", session.snapshot.state)

        session.replyAndFlush(request("SET_PARAMETER", 4, "wfd_trigger_method: SETUP\r\n"), output, trace) {}
        val secondTransport =
            "RTP/AVP/UDP;unicast;client_port=19000-19001;server_port=5002-5003;ssrc=abc1232a"
        val padded = " \tRTSP/1.0 200 OK\r\nCSeq: 4\r\nSession: 12345678\r\n" +
            "Transport: $secondTransport\r\n\r\n"
        session.replyAndFlush(padded, output, trace) {}
        session.replyAndFlush(response(5, ""), output, trace) {}
        assertEquals("PLAYING", session.snapshot.state)
        trace.receiveAudio()
        val tone = toneWindow(750)
        trace.pcmObserver { true }?.invoke(tone, 0, tone.size)
        trace.observeState("EOF")
        trace.finish()
        val receipt = parse(results(cache).single())
        assertFalse(receipt.getAsJsonObject("pcm")?.get("valid")?.asBoolean == true)
    }

    private fun NegotiationTrace.setupAudio(extra: String = "") {
        val transport = "RTP/AVP/UDP;unicast;client_port=19000-19001;server_port=5000-5001;ssrc=abc1232a$extra"
        record("RTSP/1.0 200 OK\r\nCSeq: 2\r\nTransport: $transport\r\n\r\n", listOf("PLAY $PRIVATE_URL RTSP/1.0\r\nCSeq: 3\r\n\r\n"), null)
    }

    private fun NegotiationTrace.receiveAudio(port: Int = 5000, lastByte: Int = 42) {
        val peer = InetAddress.getLoopbackAddress()
        val data = byteArrayOf(0x80.toByte(), 33, 0, 1, 0, 0, 0, 0, 0xab.toByte(), 0xc1.toByte(), 0x23, lastByte.toByte())
        packetEpoch(0, peer, DatagramPacket(data, data.size, peer, port))
    }

    /** One stereo PCM16 window synthesized independently from the frequency detector. */
    private fun toneWindow(hz: Int, right: Boolean = true): ByteArray {
        val data = java.nio.ByteBuffer.allocate(960 * 4).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        repeat(960) { i ->
            val value = (1000 * kotlin.math.sin(2.0 * Math.PI * hz * i / 48_000)).toInt().toShort()
            data.putShort(value)
            data.putShort(if (right) value else 0)
        }
        return data.array()
    }

    @Test
    fun absentOrInvalidMarker_neverCreatesOptIn() {
        val cache = temp.newFolder()
        val dir = File(cache, "mirax-windows-e2e")
        assertNull(NegotiationTrace.open(cache, 7))
        assertFalse(dir.exists())
        assertTrue(dir.mkdir())
        val marker = File(dir, "nonce")
        assertNull(NegotiationTrace.open(cache, 7))
        assertFalse(marker.exists())
        for (value in listOf("", NONCE.dropLast(1), NONCE.uppercase(), "$NONCE\n", "x".repeat(4096))) {
            marker.writeText(value)
            assertNull(NegotiationTrace.open(cache, 7))
        }
        assertTrue(results(cache).isEmpty())
    }

    @Test
    fun symbolicOptInPaths_areRejected() {
        val realDirectory = File(optedInCache(), "mirax-windows-e2e").toPath()
        val linkedDirectory = temp.newFolder()
        val linkedMarker = temp.newFolder()
        val markerDirectory = File(linkedMarker, "mirax-windows-e2e")
        assertTrue(markerDirectory.mkdir())
        try {
            Files.createSymbolicLink(File(linkedDirectory, "mirax-windows-e2e").toPath(), realDirectory)
            Files.createSymbolicLink(File(markerDirectory, "nonce").toPath(), realDirectory.resolve("nonce"))
        } catch (error: IOException) {
            assumeNoException(error)
        } catch (error: UnsupportedOperationException) {
            assumeNoException(error)
        }
        assertNull(NegotiationTrace.open(linkedDirectory, 7))
        assertNull(NegotiationTrace.open(linkedMarker, 7))
    }

    @Test
    fun finish_isOneShotRechecksNonceAndUsesDistinctSessionIds() {
        val cache = optedInCache()
        val first = checkNotNull(NegotiationTrace.open(cache, 7))
        val second = checkNotNull(NegotiationTrace.open(cache, 7))
        first.record(M3, listOf(M3_REPLY), null)
        second.record(M3, listOf(M3_REPLY), null)
        first.finish()
        val original = results(cache).single()
        original.appendText("\n")
        val originalContents = original.readText()
        first.finish()
        second.finish()
        val next = results(cache).single { it != original }
        assertNotEquals(parse(original)["sessionId"], parse(next)["sessionId"])
        assertEquals(originalContents, original.readText())

        val stale = checkNotNull(NegotiationTrace.open(cache, 7))
        stale.record(M3, listOf(M3_REPLY), null)
        File(cache, "mirax-windows-e2e/nonce").writeText("1".repeat(32))
        stale.finish()
        assertEquals(2, results(cache).size)
    }

    @Test
    fun malformedOrUnpairedRecord_invalidatesEarlierEvidence() {
        val badReplies = listOf(
            emptyList(),
            listOf(response(3, "wfd_audio_codecs: LPCM 00000002 00\r\n")),
            listOf(M3_REPLY.replace("200 OK", "400 Bad Request")),
            listOf(M3_REPLY, M3_REPLY),
            listOf(M3_REPLY.replace("CSeq: 2", "CSeq: 2\r\nCSeq: 2")),
            listOf(M3_REPLY.dropLast(1)),
            listOf(response(2, "wfd_video_formats: $PRIVATE_URL\r\n")),
            listOf(response(2, "wfd2_video_formats: $WINDOWS_M4_BITMAP\r\n")),
            listOf(response(2, "wfd_audio_codecs: LPCM 00000002 00\r\nwfd_audio_codecs: none\r\n")),
            listOf(response(2, "microsoft_custom_video_formats: ${"0140 00F0 000F, ".repeat(200)}0140 00F0 000F\r\n")),
            listOf(response(2, "secret_key: ${"A".repeat(32_768)}\r\n")),
        )
        for (replies in badReplies) {
            val cache = optedInCache()
            val trace = checkNotNull(NegotiationTrace.open(cache, 7))
            trace.record(M3, listOf(M3_REPLY), null)
            trace.record(M3, replies, null)
            trace.finish()
            assertTrue(results(cache).isEmpty())
        }
    }

    @Test
    fun tooManyExchanges_doNotPublishTruncatedEvidence() {
        val cache = optedInCache()
        val trace = checkNotNull(NegotiationTrace.open(cache, 7))
        repeat(256) { index ->
            val cseq = index + 2
            trace.record(request("GET_PARAMETER", cseq, "wfd_audio_codecs\r\n"),
                listOf(response(cseq, "wfd_audio_codecs: LPCM 00000002 00\r\n")), null)
        }
        trace.finish()
        assertTrue(results(cache).isEmpty())
    }

    private fun replyToSetupReselection(trace: NegotiationTrace, output: OutputStream) {
        val firstMode = VideoMode(320, 240, 15)
        val session = RtspSinkSession(
            WfdCapabilityTable(setOf(firstMode, VideoMode(1600, 1200, 60)), firstMode, FRIENDLY_NAME),
        )
        try {
            val first = request("SET_PARAMETER", 3, "microsoft_custom_video_formats: 0140 00F0 000F\r\n")
            val outcome = session.replyAndFlush(first, ByteArrayOutputStream(), trace) {}
            assertEquals(firstMode, outcome?.acceptedMode)

            val second = request(
                "SET_PARAMETER", 4,
                "wfd2_video_formats: $WINDOWS_M4_BITMAP\r\nwfd_trigger_method: SETUP\r\n",
            )
            session.replyAndFlush(second, output, trace) {}
        } finally {
            trace.finish()
        }
    }

    private fun optedInCache(): File = temp.newFolder().also { cache ->
        val dir = File(cache, "mirax-windows-e2e")
        assertTrue(dir.mkdir())
        File(dir, "nonce").writeText(NONCE)
    }

    private fun results(cache: File): List<File> =
        File(cache, "mirax-windows-e2e").listFiles().orEmpty().filter { it.name != "nonce" }

    private fun parse(file: File): JsonObject = JsonParser.parseString(file.readText()).asJsonObject

    private companion object {
        const val NONCE = "0123456789abcdef0123456789abcdef"
        const val PRIVATE_URL = "rtsp://192.0.2.7/wfd1.0/private-stream"
        const val FRIENDLY_NAME = "Private Friendly Name"
        const val WINDOWS_M4_BITMAP = "00 01 04 0040 000000000000 000000800000 000000000000 00 0000 0000 00 00"
        const val RESELECTION_ACK = "RTSP/1.0 200 OK\r\nCSeq: 4\r\n\r\n"
        val M3 = request("GET_PARAMETER", 2, "wfd_audio_codecs\r\n")
        val M3_REPLY = response(2, "wfd_audio_codecs: LPCM 00000002 00\r\n")

        fun request(method: String, cseq: Int, body: String): String =
            message("$method $PRIVATE_URL RTSP/1.0", cseq, body)

        fun response(cseq: Int, body: String): String = message("RTSP/1.0 200 OK", cseq, body)

        fun message(start: String, cseq: Int, body: String): String =
            "$start\r\nCSeq: $cseq\r\nX-Private: pair-secret\r\n" +
                "Content-Type: text/parameters\r\nContent-Length: ${body.length}\r\n\r\n$body"
    }
}
