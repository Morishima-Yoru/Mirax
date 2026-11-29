package me.trinitrix.mirax.wfd.trace

import com.google.common.truth.Truth.assertThat
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.file.Files

/** Release variant contract: the opt-in API never accesses a sentinel. */
class TraceControlReleaseApiTest {
    @get:Rule val temp = TemporaryFolder()

    @Test
    fun consumeNextSession_isNoopAndPreservesSentinel() {
        val sentinel = File(temp.root, TraceControl.SENTINEL_NAME)
        sentinel.writeText("present")
        assertThat(TraceControl.consumeNextSession(temp.root, 7L)).isEqualTo(-1L)
        assertThat(sentinel.readText()).isEqualTo("present")
        assertThat(TraceBridge.isEnabled()).isFalse()
    }

    @Test
    fun tokenSentinel_isIgnoredWithoutFileIoSideEffect() {
        val token = "0123456789abcdef0123456789abcdef"
        val sentinel = File(temp.root, TraceControl.SENTINEL_NAME)
        sentinel.writeText(token)
        assertThat(TraceControl.consumeNextSession(temp.root, 8L)).isEqualTo(-1L)
        assertThat(sentinel.readText()).isEqualTo(token)
        assertThat(TraceBridge.isEnabled()).isFalse()
        Files.deleteIfExists(sentinel.toPath())
    }
}
