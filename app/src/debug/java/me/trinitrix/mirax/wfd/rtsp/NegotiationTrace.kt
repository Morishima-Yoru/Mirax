package me.trinitrix.mirax.wfd.rtsp

import android.content.Context
import android.os.SystemClock
import android.util.Log
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import me.trinitrix.mirax.session.VideoMode
import me.trinitrix.mirax.wfd.PcmObserver
import java.io.File
import java.net.DatagramPacket
import java.net.InetAddress
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.StandardOpenOption.CREATE_NEW
import java.nio.file.StandardOpenOption.WRITE
import java.util.UUID

/** Opens a debug observation only for a valid marker in the app's private cache. */
internal fun openNegotiationTrace(context: Context?, sequence: Long): NegotiationTrace? = try {
    context?.cacheDir?.let { NegotiationTrace.open(it, sequence) }
} catch (_: Exception) {
    Log.w(TAG, "Negotiation trace unavailable")
    null
}

/** One RTSP worker owns the receipt. Its RTP reader may add samples up to the seal. */
internal class NegotiationTrace private constructor(
    private val directory: Path,
    private val sequence: Long,
    private val nonce: String,
) {
    private val sessionId = UUID.randomUUID().toString()
    private val startedAtNs = System.nanoTime()
    private val exchanges = JsonArray()
    private var closed = false
    private var selectionOrder = 0
    private val samples = mutableListOf<Observation>()
    private var samplesTruncated = false

    private var play: JsonObject? = null
    private var end: JsonObject? = null
    private var setupPcm: PcmEvidence? = null
    @Volatile private var pcm: PcmEvidence? = null

    /**
     * Marks this worker's first PLAY and first observed terminal condition before cleanup.
     *
     * @param state Local observation, not an inference about who caused a disconnect.
     */
    fun observeState(state: String) {
        if (closed || end != null) return
        when (state) {
            "PLAYING" -> if (play != null) return
            "EOF", "TEARDOWN", "ERROR", "GROUP_DOWN", "SUPERSEDED", "LOCAL_CLOSE", "EXCEPTION", "WORKER_EXIT" -> {
                pcm?.seal()
                synchronized(samples) { streamEpoch = 0 }
            }
            else -> return
        }
        val event = JsonObject().apply {
            addProperty("elapsedNs", System.nanoTime() - startedAtNs)
            addProperty("bootNs", SystemClock.elapsedRealtimeNanos())
            addProperty("state", state)
        }
        if (state == "PLAYING") {
            play = event
            pcm = setupPcm
        } else end = event
    }

    /** Exchange order, not a claim about when the source switched encoders. */
    @Volatile
    var streamEpoch: Int = 0
        private set

    /** Exclude video while a possible reselection is being handled, including the reply flush. */
    fun beginExchange(request: String) {
        if (request.trimStart().startsWith("SET_PARAMETER")) synchronized(samples) { streamEpoch = 0 }
    }

    /** @return A playback-only observer for this socket, independent of video selection changes. */
    fun pcmObserver(isCurrent: () -> Boolean): PcmObserver? = pcm?.observer(isCurrent)

    /** @return The epoch only if the RTSP peer sent the packet within one selection. */
    fun packetEpoch(before: Int, peer: InetAddress?, packet: DatagramPacket): Int {
        if (packet.address != peer) {
            pcm?.invalidate()
            return 0
        }
        pcm?.observeSource(packet)
        return if (before == streamEpoch) before else 0
    }

    /** @return A callback for this socket only. Never hold the receipt lock while parsing video. */
    fun avcObserver(isCurrent: () -> Boolean) = MpegTsDepacketizer.AvcObserver { epoch, bytes ->
        if (epoch <= 0 || epoch != streamEpoch || !isCurrent()) return@AvcObserver
        val elapsedNs = System.nanoTime() - startedAtNs
        val sample = AvcSample.parse(bytes) ?: return@AvcObserver
        if (!isCurrent()) return@AvcObserver
        synchronized(samples) {
            if (epoch != streamEpoch || samplesTruncated) return@AvcObserver
            val last = samples.lastOrNull()
            when {
                last != null && last.order == epoch && last.sample == sample -> last.lastNs = elapsedNs
                samples.size == MAX_SAMPLE_GROUPS -> samplesTruncated = true
                else -> samples.add(Observation(epoch, elapsedNs, sample))
            }
        }
    }

    /**
     * Captures only source GET/SET parameters, discarding the trace if any capture is incomplete.
     *
     * @param request Complete inbound RTSP message.
     * @param replies All messages flushed in response to [request].
     * @param acceptedMode Selection from [request] alone, if any.
     */
    fun record(request: String, replies: List<String>, acceptedMode: VideoMode?) {
        if (closed || end != null) return
        // Only a matched SETUP response generates a PLAY request after the successful flush.
        if (replies.singleOrNull()?.startsWith("PLAY ") == true) {
            pcm?.invalidate()
            setupPcm = try {
                val response = parseMessage(request)
                if (SUCCESS_LINE.matches(response.start)) PcmEvidence.fromTransport(response.transport) else null
            } catch (_: IllegalArgumentException) {
                Log.w(TAG, "No attributable audio transport")
                null
            }
            return
        }
        // The sink trims the request line; keep the original message for framing and size checks.
        val methodOffset = request.indexOfFirst { !it.isWhitespace() }
        if (methodOffset < 0) return
        val method = when {
            request.startsWith("GET_PARAMETER", methodOffset) -> "GET_PARAMETER"
            request.startsWith("SET_PARAMETER", methodOffset) -> "SET_PARAMETER"
            else -> return
        }
        try {
            val inbound = parseMessage(request)
            require(REQUEST_LINE.matches(inbound.start.trimStart()))
            val get = method == "GET_PARAMETER"
            val fields = parameters(inbound.body, query = get)
            require(acceptedMode == null || (!get && fields.keys.any { it in VIDEO_KEYS }))
            if (if (get) inbound.body.isBlank() else fields.isEmpty()) return
            require(exchanges.size() < MAX_EXCHANGES && replies.size in 1..2 &&
                replies.all { it.length <= MAX_MESSAGE_CHARS })
            val answer = parseMessage(replies.single { it.startsWith("RTSP/") })
            require(SUCCESS_LINE.matches(answer.start) && inbound.cseq == answer.cseq)

            val video = JsonObject()
            val audio = JsonObject()
            val uibc = JsonObject()
            for ((name, value) in if (get) parameters(answer.body, query = false) else fields) {
                when (name) {
                    in VIDEO_KEYS -> video.addProperty(name, videoValue(name, value, get))
                    "wfd_audio_codecs", "wfd2_audio_codecs" -> audio.addProperty(name, containsLpcm(value))
                    "microsoft_audio_mute" -> audio.addProperty(name, true) // Presence only.
                    "wfd_uibc_capability" -> uibc.add(name, uibcCapability(value))
                    "wfd_uibc_setting" -> {
                        require(value in setOf("enable", "disable", "none"))
                        uibc.addProperty(name, value)
                    }
                }
            }
            exchanges.add(JsonObject().apply {
                addProperty("method", method)
                addProperty("cseq", inbound.cseq)
                addProperty("order", exchanges.size() + 1)
                addProperty("elapsedNs", System.nanoTime() - startedAtNs)
                if (get) add("query", JsonArray().apply { fields.keys.forEach { add(it) } })
                add("videoFormats", video)
                add("audio", audio)
                add("uibc", uibc)
                if (acceptedMode != null) add("acceptedMode", modeJson(acceptedMode))
            })
            if (!get && fields.keys.any { it in VIDEO_KEYS }) {
                selectionOrder = if (acceptedMode != null) exchanges.size() else 0
            }
        } catch (_: Exception) {
            discard()
            Log.w(TAG, "Discarding incomplete negotiation trace")
        } finally {
            if (!closed && method == "SET_PARAMETER") streamEpoch = selectionOrder
        }
    }

    /** Prevents publication after an interrupted exchange. */
    fun discard() {
        closed = true
        pcm?.seal()
        synchronized(samples) { streamEpoch = 0 }
    }

    /** Writes at most one result, after the caller closes the RTSP socket. */
    fun finish() {
        if (closed) return
        discard()
        if (exchanges.isEmpty) return
        var opened: Path? = null
        try {
            val bytes = JsonObject().apply {
                addProperty("nonce", nonce)
                addProperty("sequence", sequence)
                addProperty("sessionId", sessionId)
                add("exchanges", exchanges)
                play?.let { add("play", it) }
                end?.let { add("end", it) }
                pcm?.let { add("pcm", it.toJson()) }
                add("avcSamples", JsonArray().apply { samples.forEach { add(it.toJson()) } })
                addProperty("avcTruncated", samplesTruncated)
                addProperty("complete", true)
            }.toString().toByteArray(Charsets.UTF_8)
            if (bytes.size > MAX_RESULT_BYTES || readNonce(directory) != nonce) return
            val target = directory.resolve("negotiation-$sequence-$sessionId.json")
            Files.newOutputStream(target, CREATE_NEW, WRITE).use { output ->
                opened = target
                output.write(bytes)
            }
        } catch (_: Exception) {
            Log.w(TAG, "Negotiation trace not saved")
            try {
                opened?.let { Files.deleteIfExists(it) }
            } catch (_: Exception) {
                Log.w(TAG, "Could not remove incomplete negotiation trace")
            }
        }
    }

    companion object {
        /** File-based entry point for host tests of the same opt-in and persistence boundary. */
        fun open(cacheDir: File, sequence: Long): NegotiationTrace? = try {
            val directory = cacheDir.toPath().toAbsolutePath().resolve("mirax-windows-e2e")
            if (sequence < 0) null else readNonce(directory)?.let { NegotiationTrace(directory, sequence, it) }
        } catch (_: Exception) {
            Log.w(TAG, "Negotiation trace unavailable")
            null
        }
    }
}

/** First and last observations of identical consecutive metadata, not continuous coverage. */
private class Observation(val order: Int, val elapsedNs: Long, val sample: AvcSample) {
    var lastNs = elapsedNs

    /** @return Only scalar evidence, never the PES bytes or network identifiers. */
    fun toJson() = JsonObject().apply {
        addProperty("selectionOrder", order)
        addProperty("elapsedNs", elapsedNs)
        if (lastNs != elapsedNs) addProperty("lastElapsedNs", lastNs)
        addProperty("width", sample.width)
        addProperty("height", sample.height)
        addProperty("spsId", sample.spsId)
        addProperty("ppsId", sample.ppsId)
        addProperty("progressive", sample.progressive)
        addProperty("numUnitsInTick", sample.numUnitsInTick)
        addProperty("timeScale", sample.timeScale)
        addProperty("fixedFrameRate", sample.fixedFrameRate)
        addProperty("picStructPresent", sample.picStructPresent)
        sample.picStruct?.let { addProperty("picStruct", it) }
        addProperty("nominalHz", sample.nominalHz)
    }
}

private const val TAG = "NegotiationTrace"
private const val MAX_SAMPLE_GROUPS = 96
private const val MAX_EXCHANGES = 64
private const val MAX_MESSAGE_CHARS = 16_384
private const val MAX_LINES = 128
private const val MAX_VALUE_CHARS = 2_048
private const val MAX_RESULT_BYTES = 65_536
private const val HEX = "[0-9A-Fa-f]"
private const val SPACE = "[ \\t]+"
private const val BITMAP_TAIL = "$SPACE$HEX{2}$SPACE$HEX{4}$SPACE$HEX{4}$SPACE$HEX{2}"
private val NONCE = Regex("[0-9a-f]{32}")
private val REQUEST_LINE = Regex("(?:GET_PARAMETER|SET_PARAMETER) [^\\s]+ RTSP/1\\.0")
private val SUCCESS_LINE = Regex("RTSP/1\\.0 2[0-9]{2}(?: .*)?")
private val KEY = Regex("[A-Za-z0-9_.-]{1,96}")
private val CUSTOM_FORMAT = Regex("$HEX{4}$SPACE$HEX{4}$SPACE$HEX{4}")
private val MICROSOFT_FORMAT = Regex("$HEX{12}")
private val BITMAP_FORMAT = Regex(
    "$HEX{2}(?:$HEX{2})?$SPACE$HEX{2}$SPACE$HEX{2}(?:$HEX{2})?$SPACE$HEX{2}(?:$HEX{2})?" +
        "(?:$SPACE$HEX{8}(?:$HEX{2}){0,2}){3}$BITMAP_TAIL" +
        "(?:$SPACE(?:none|$HEX{2}(?:$HEX{2})?)){2}",
)
// Windows M4 sends one two-digit trailing field instead of the two M3 size fields.
private val WINDOWS_WFD2_SELECTION = Regex("(?:$HEX{2}$SPACE){3}$HEX{4}(?:$SPACE$HEX{12}){3}$BITMAP_TAIL$SPACE$HEX{2}")
// Sink M3 sends an AVC tuple (four fields) and an SVC tuple (three fields plus a trailing byte).
private val WFD2_FORMAT = Regex(
    "(?:$HEX{2}$SPACE$HEX{2}$SPACE$HEX{2}$SPACE$HEX{4}(?:$SPACE$HEX{12}){3}$BITMAP_TAIL)" +
        "|(?:$HEX{2}$SPACE$HEX{2}$SPACE$HEX{4}(?:$SPACE$HEX{12}){3}$BITMAP_TAIL$SPACE$HEX{2})",
)
private val AUDIO_CODEC = Regex("([A-Za-z0-9_-]{1,16})$SPACE$HEX{8}$SPACE$HEX{2}")
private val HIDC_TYPE = Regex("[A-Za-z0-9_-]{1,24}/[A-Za-z0-9_-]{1,16}")
private val VIDEO_KEYS = setOf(
    "wfd_video_formats", "wfd2_video_formats", "wfdx_video_formats", "microsoft_video_formats",
    "microsoft_custom_video_formats",
)
private val KEYS = VIDEO_KEYS + setOf(
    "wfd_audio_codecs", "wfd2_audio_codecs", "microsoft_audio_mute", "wfd_uibc_capability", "wfd_uibc_setting",
)

private fun readNonce(directory: Path): String? {
    if (!Files.isDirectory(directory.parent, NOFOLLOW_LINKS) || !Files.isDirectory(directory, NOFOLLOW_LINKS)) return null
    val marker = directory.resolve("nonce")
    if (!Files.isRegularFile(marker, NOFOLLOW_LINKS)) return null
    val bytes = Files.newInputStream(marker, NOFOLLOW_LINKS).use { it.readNBytes(33) }
    return String(bytes, Charsets.US_ASCII).takeIf(NONCE::matches)
}

private data class Message(val start: String, val cseq: Int, val body: String, val transport: String?)

private fun parseMessage(raw: String): Message {
    require(raw.length <= MAX_MESSAGE_CHARS)
    val separator = raw.indexOf("\r\n\r\n")
    require(separator > 0)
    val lines = raw.substring(0, separator).split("\r\n", limit = MAX_LINES + 1)
    require(lines.size <= MAX_LINES && lines.all(::validLine))
    var cseq: Int? = null
    var size: Int? = null
    for (header in lines.drop(1)) {
        val colon = header.indexOf(':')
        require(colon > 0)
        val name = header.substring(0, colon).trim().lowercase()
        when (name) {
            "cseq" -> {
                require(cseq == null)
                cseq = decimal(header.substring(colon + 1).trim())
            }
            "content-length" -> {
                require(size == null)
                size = decimal(header.substring(colon + 1).trim())
            }
        }
    }
    val body = raw.substring(separator + 4)
    require(body.toByteArray(Charsets.US_ASCII).size == (size ?: 0))
    val transport = lines.singleOrNull { it.substringBefore(':').trim().equals("Transport", ignoreCase = true) }
    return Message(lines.first(), requireNotNull(cseq), body, transport?.substringAfter(':')?.trim())
}

private fun validLine(line: String): Boolean = line.none { (it < ' ' && it != '\t') || it == '\u007f' }

private fun decimal(value: String): Int {
    require(value.length in 1..10 && value.all { it in '0'..'9' })
    return requireNotNull(value.toIntOrNull())
}

private fun parameters(body: String, query: Boolean): Map<String, String> = buildMap {
    val lines = body.replace("\r\n", "\n").split('\n', limit = MAX_LINES + 1)
    require(lines.size <= MAX_LINES && lines.all(::validLine))
    for (line in lines) {
        if (line.isBlank()) continue
        val name = line.substringBefore(':').trim()
        require(KEY.matches(name))
        if (name !in KEYS) continue
        val value = if (query) "" else line.substringAfter(':', "").trim(' ', '\t')
        require((query || value.length in 1..MAX_VALUE_CHARS) && put(name, value) == null)
    }
}

private fun videoValue(name: String, value: String, get: Boolean): String {
    if (value == "none" || (!get && name == "wfd2_video_formats" && WINDOWS_WFD2_SELECTION.matches(value))) {
        return value
    }
    val pattern = when (name) {
        "microsoft_video_formats" -> MICROSOFT_FORMAT
        "microsoft_custom_video_formats" -> CUSTOM_FORMAT
        "wfd2_video_formats" -> WFD2_FORMAT
        else -> BITMAP_FORMAT
    }
    require(if (name == "microsoft_video_formats") pattern.matches(value)
        else value.split(',').all { pattern.matches(it.trim(' ', '\t')) })
    return value
}

private fun containsLpcm(value: String): Boolean = value != "none" && value.split(',').map {
    requireNotNull(AUDIO_CODEC.matchEntire(it.trim())).groupValues[1]
}.contains("LPCM")

private fun uibcCapability(value: String): JsonObject {
    val fields = buildMap {
        if (value != "none") for (part in value.split(';').filterNot(String::isBlank)) {
            val name = part.substringBefore('=').trim()
            val field = part.substringAfter('=', "").trim()
            require(KEY.matches(name) && field.isNotEmpty() && put(name, field) == null)
        }
    }
    require(value == "none" || fields.isNotEmpty())
    val categories = fields["input_category_list"]?.split(',')?.map(String::trim).orEmpty()
    require(categories.all(KEY::matches))
    val touches = fields["hidc_cap_list"]?.takeUnless { it == "none" }?.split(',')?.map(String::trim).orEmpty()
    require(touches.all(HIDC_TYPE::matches))
    val port = fields["port"]?.takeUnless { it == "none" }?.let(::decimal)
    require(port == null || port in 1..65_535)
    return JsonObject().apply {
        addProperty("hidc", categories.any { it.equals("HIDC", ignoreCase = true) })
        addProperty("singleTouch", touches.any { it.substringBefore('/').equals("SingleTouch", ignoreCase = true) })
        addProperty("multiTouch", touches.any { it.substringBefore('/').equals("MultiTouch", ignoreCase = true) })
        addProperty("portPresent", port != null)
    }
}

private fun modeJson(mode: VideoMode): JsonObject = JsonObject().apply {
    require(mode.width in 1..65_535 && mode.height in 1..65_535 && mode.refreshHz in 1..65_535)
    addProperty("width", mode.width)
    addProperty("height", mode.height)
    addProperty("refreshHz", mode.refreshHz)
}
