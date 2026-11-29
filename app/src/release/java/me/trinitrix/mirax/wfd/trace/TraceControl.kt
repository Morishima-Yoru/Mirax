package me.trinitrix.mirax.wfd.trace

import java.io.File

/**
 * Release no-op trace opt-in.
 *
 * Signatures mirror the debug variant one-to-one. Release never arms, never
 * touches the filesystem, and always reports no session.
 */
object TraceControl {
    /** Fixed sentinel name; release never reads it. */
    const val SENTINEL_NAME: String = "trace_next_session"

    /**
     * No-op consume; release never records.
     *
     * @param filesDir Ignored.
     * @param sessionId Ignored.
     * @return Always -1 (no session).
     */
    @JvmStatic
    fun consumeNextSession(filesDir: File, sessionId: Long): Long {
        return -1L
    }
}
