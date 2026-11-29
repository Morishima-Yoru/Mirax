package me.trinitrix.mirax.wfd.trace

import android.util.Log
import java.io.File
import java.nio.file.Files

/**
 * Debug opt-in hook for one trace session.
 *
 * Disabled by default. [consumeNextSession] arms tracing only when the
 * private one-shot sentinel file carries exactly 32 lowercase ASCII hex
 * bytes (128-bit host token). Absence or any other content disables tracing.
 * The token file is deleted before arming, then [TraceBridge.arm] runs
 * followed by an owner-scoped authenticated export start. Any invalid
 * content, symlink, read, delete, arm, or export failure closes without an
 * active trace. The token is never logged and no extra device file persists.
 * No broadcast, setting, automatic arm on connect, export, or UI is involved.
 */
object TraceControl {
    /** Fixed sentinel name consumed for a one-shot arm. */
    const val SENTINEL_NAME: String = "trace_next_session"

    /** Exact token length in bytes for the authenticated export path. */
    private const val TOKEN_HEX_LENGTH: Int = 32

    private const val TAG: String = "MiraxTraceControl"

    /**
     * Injection seam for the authenticated export start.
     *
     * Production calls [TraceBridge.beginExport], which opens the loopback
     * transport. JVM tests replace this hook with a fake so no socket opens.
     * Public signatures stay unchanged.
     */
    internal var exportStarter: (sessionId: Long, generation: Long, tokenHex: String) -> Boolean =
        { sessionId, generation, tokenHex -> TraceBridge.beginExport(sessionId, generation, tokenHex) }

    /**
     * Consumes one sentinel and arms the given session.
     *
     * @param filesDir App-private files directory holding the sentinel.
     * @param sessionId Session owning subsequent records; must be >= 0.
     * @return Session generation when armed; -1 on absence or any error.
     */
    @JvmStatic
    fun consumeNextSession(filesDir: File, sessionId: Long): Long {
        synchronized(TraceControl) {
            try {
                if (sessionId < 0L) {
                    return -1L
                }
                val sentinel = File(filesDir, SENTINEL_NAME)
                try {
                    if (Files.isSymbolicLink(sentinel.toPath())) {
                        return -1L
                    }
                } catch (err: Exception) {
                    Log.w(TAG, "Trace sentinel consume failed")
                    return -1L
                }
                if (!sentinel.isFile) {
                    return -1L
                }
                if (sentinel.length() != TOKEN_HEX_LENGTH.toLong()) {
                    return -1L
                }
                val tokenHex: String = try {
                    readTokenHex(sentinel) ?: return -1L
                } catch (err: Exception) {
                    Log.w(TAG, "Trace sentinel consume failed")
                    return -1L
                }
                try {
                    if (!sentinel.delete()) {
                        Log.w(TAG, "Trace sentinel could not be consumed")
                        return -1L
                    }
                } catch (err: Exception) {
                    Log.w(TAG, "Trace sentinel consume failed")
                    return -1L
                }
                val generation: Long = try {
                    TraceBridge.arm(sessionId)
                } catch (err: Exception) {
                    Log.w(TAG, "Trace sentinel consume failed")
                    return -1L
                }
                if (generation < 0L) {
                    return -1L
                }
                val started: Boolean = try {
                    exportStarter(sessionId, generation, tokenHex)
                } catch (err: Exception) {
                    Log.w(TAG, "Trace export start failed")
                    false
                }
                if (!started) {
                    try {
                        TraceBridge.endSession(sessionId, generation)
                    } catch (err: Exception) {
                        Log.w(TAG, "Trace session end failed")
                    }
                    return -1L
                }
                return generation
            } catch (err: Exception) {
                Log.w(TAG, "Trace sentinel consume failed")
                return -1L
            }
        }
    }

    /**
     * Reads and validates the exact 32-byte lowercase hex token.
     *
     * @param sentinel Sentinel file holding the token.
     * @return Token hex string, or null when invalid.
     */
    private fun readTokenHex(sentinel: File): String? {
        val bytes = sentinel.readBytes()
        if (bytes.size != TOKEN_HEX_LENGTH) {
            return null
        }
        for (raw in bytes) {
            val value = raw.toInt() and 0xFF
            val valid = (value in '0'.code..'9'.code) || (value in 'a'.code..'f'.code)
            if (!valid) {
                return null
            }
        }
        return String(bytes, Charsets.US_ASCII)
    }
}
