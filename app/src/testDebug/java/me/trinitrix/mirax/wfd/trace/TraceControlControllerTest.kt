package me.trinitrix.mirax.wfd.trace

import com.google.common.truth.Truth.assertThat
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.file.Files

/** JVM tests for the private one-shot debug trace opt-in. */
class TraceControlControllerTest {
    @get:Rule val temp = TemporaryFolder()

    private fun sentinel(): File = File(temp.root, TraceControl.SENTINEL_NAME)

    @Test
    fun absentSentinel_doesNotArm() {
        assertThat(TraceControl.consumeNextSession(temp.root, 1L)).isEqualTo(-1L)
        assertThat(TraceBridge.isEnabled()).isFalse()
    }

    @Test
    fun zeroByteSentinel_neverArms() {
        assertThat(sentinel().createNewFile()).isTrue()
        assertThat(TraceControl.consumeNextSession(temp.root, 2L)).isEqualTo(-1L)
        assertThat(sentinel().exists()).isTrue()
        assertThat(TraceBridge.isEnabled()).isFalse()
        assertThat(sentinel().delete()).isTrue()
    }

    @Test
    fun nonemptyOrDirectorySentinel_neverArmsOrDeletes() {
        sentinel().writeText("not empty")
        assertThat(TraceControl.consumeNextSession(temp.root, 4L)).isEqualTo(-1L)
        assertThat(sentinel().readText()).isEqualTo("not empty")
        assertThat(sentinel().delete()).isTrue()
        assertThat(sentinel().mkdir()).isTrue()
        assertThat(TraceControl.consumeNextSession(temp.root, 4L)).isEqualTo(-1L)
        assertThat(sentinel().isDirectory).isTrue()
        assertThat(TraceBridge.isEnabled()).isFalse()
    }

    @Test
    fun invalidSessionId_returnsMinusOneWithoutConsuming() {
        assertThat(sentinel().createNewFile()).isTrue()
        assertThat(TraceControl.consumeNextSession(temp.root, -1L)).isEqualTo(-1L)
        assertThat(sentinel().exists()).isTrue()
        assertThat(TraceBridge.isEnabled()).isFalse()
    }

    @Test
    fun tokenSentinel_callsExportOnceWithExactToken() {
        val token = "0123456789abcdef0123456789abcdef"
        sentinel().writeText(token)
        var calls = 0
        var seenToken = ""
        val previous = TraceControl.exportStarter
        TraceControl.exportStarter = { _, _, tokenHex ->
            calls += 1
            seenToken = tokenHex
            true
        }
        try {
            val generation = TraceControl.consumeNextSession(temp.root, 10L)
            try {
                assertThat(generation).isAtLeast(0L)
                assertThat(calls).isEqualTo(1)
                assertThat(seenToken).isEqualTo(token)
                assertThat(sentinel().exists()).isFalse()
                assertThat(TraceBridge.isEnabled()).isTrue()
            } finally {
                TraceBridge.endSession(10L, generation)
            }
        } finally {
            TraceControl.exportStarter = previous
        }
        assertThat(TraceBridge.isEnabled()).isFalse()
    }

    @Test
    fun invalidTokenOrSymlink_failsClosedWithoutTrace() {
        sentinel().writeText("ABCDEF0123456789ABCDEF0123456789")
        assertThat(TraceControl.consumeNextSession(temp.root, 11L)).isEqualTo(-1L)
        assertThat(TraceBridge.isEnabled()).isFalse()
        assertThat(sentinel().exists()).isTrue()
        assertThat(sentinel().delete()).isTrue()
        sentinel().writeText("0123456789abcdef")
        assertThat(TraceControl.consumeNextSession(temp.root, 11L)).isEqualTo(-1L)
        assertThat(TraceBridge.isEnabled()).isFalse()
        assertThat(sentinel().exists()).isTrue()
        assertThat(sentinel().delete()).isTrue()
        val target = File(temp.root, "target")
        target.writeText("0123456789abcdef0123456789abcdef")
        Files.createSymbolicLink(sentinel().toPath(), target.toPath())
        assertThat(TraceControl.consumeNextSession(temp.root, 11L)).isEqualTo(-1L)
        assertThat(TraceBridge.isEnabled()).isFalse()
        Files.deleteIfExists(sentinel().toPath())
        assertThat(target.delete()).isTrue()
    }

    @Test
    fun exportStartFailure_disablesTrace() {
        val token = "0123456789abcdef0123456789abcdef"
        sentinel().writeText(token)
        val previous = TraceControl.exportStarter
        TraceControl.exportStarter = { _, _, _ -> false }
        try {
            assertThat(TraceControl.consumeNextSession(temp.root, 12L)).isEqualTo(-1L)
            assertThat(sentinel().exists()).isFalse()
            assertThat(TraceBridge.isEnabled()).isFalse()
        } finally {
            TraceControl.exportStarter = previous
        }
    }

    @Test
    fun staleArmedSessionSurvivesFailedTokenConsume() {
        val firstToken = "0123456789abcdef0123456789abcdef"
        sentinel().writeText(firstToken)
        val previous = TraceControl.exportStarter
        var calls = 0
        TraceControl.exportStarter = { _, _, _ ->
            calls += 1
            true
        }
        val firstGeneration: Long
        try {
            firstGeneration = TraceControl.consumeNextSession(temp.root, 20L)
            assertThat(firstGeneration).isAtLeast(0L)
            assertThat(calls).isEqualTo(1)
            sentinel().writeText("short")
            assertThat(TraceControl.consumeNextSession(temp.root, 21L)).isEqualTo(-1L)
            assertThat(TraceBridge.isEnabled()).isTrue()
            assertThat(sentinel().exists()).isTrue()
            assertThat(calls).isEqualTo(1)
        } finally {
            TraceControl.exportStarter = previous
        }
        assertThat(TraceBridge.endSession(20L, firstGeneration)).isTrue()
        assertThat(sentinel().delete()).isTrue()
        assertThat(TraceBridge.isEnabled()).isFalse()
    }
}
