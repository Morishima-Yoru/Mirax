package me.trinitrix.mirax.wfd

import com.google.common.truth.Truth.assertThat
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** Verifies PCM handoff and the playback backlog through the player interface. */
class LpcmAudioPlayerTest {
    @Test
    fun submittedPcmIsDeliveredToOutputAndStopReleasesIt() {
        val output = RecordingOutput()
        val player = LpcmAudioPlayer { output }

        val input = checkNotNull(player.start())
        input.submit(byteArrayOf(1, 2, 3, 4))
        assertThat(output.writeStarted.await(2, TimeUnit.SECONDS)).isTrue()
        output.resumeWrite.countDown()
        assertThat(output.lastWritten.await(2, TimeUnit.SECONDS)).isTrue()
        player.stop()

        assertThat(output.closed.await(2, TimeUnit.SECONDS)).isTrue()
        assertThat(output.written).hasSize(1)
        assertThat(output.written[0]).isEqualTo(byteArrayOf(1, 2, 3, 4))
    }

    @Test
    fun burstDoesNotLeaveMoreThan120MillisecondsOfOldPcmQueued() {
        val output = RecordingOutput(lastByte = 101)
        val player = LpcmAudioPlayer { output }

        val input = checkNotNull(player.start())
        input.submit(ByteArray(1920) { 1 })
        assertThat(output.writeStarted.await(2, TimeUnit.SECONDS)).isTrue()
        for (value in 2..101) {
            input.submit(ByteArray(1920) { value.toByte() })
        }
        output.resumeWrite.countDown()
        assertThat(output.lastWritten.await(2, TimeUnit.SECONDS)).isTrue()
        player.stop()

        assertThat(output.closed.await(2, TimeUnit.SECONDS)).isTrue()
        assertThat(output.written.size).isAtMost(13)
        assertThat(output.written.last()[0]).isEqualTo(101.toByte())
    }

    @Test
    fun burstOfLongPcmFramesKeepsQueuedAudioUnder120Milliseconds() {
        val output = RecordingOutput(lastByte = 101)
        val player = LpcmAudioPlayer { output }

        val input = checkNotNull(player.start())
        input.submit(ByteArray(3840) { 1 })
        assertThat(output.writeStarted.await(2, TimeUnit.SECONDS)).isTrue()
        for (value in 2..101) {
            input.submit(ByteArray(3840) { value.toByte() })
        }
        output.resumeWrite.countDown()
        assertThat(output.lastWritten.await(2, TimeUnit.SECONDS)).isTrue()
        player.stop()

        assertThat(output.closed.await(2, TimeUnit.SECONDS)).isTrue()
        // One 10 ms frame can be in flight in addition to 120 ms of queued PCM.
        assertThat(output.written.sumOf { it.size }).isAtMost(1920 * 13)
        assertThat(output.written.last()[0]).isEqualTo(101.toByte())
    }

    @Test
    fun shortWritesReportOnlyAcceptedRangesBeforeInvalidResult() {
        for (invalidResult in listOf(-1, 0, 7)) {
            val output = RecordingOutput(writeResults = listOf(4, 2, invalidResult))
            val player = LpcmAudioPlayer { output }
            val pcm = ByteArray(12)
            val observed = mutableListOf<Triple<Int, Int, Int>>()
            val buffers = mutableListOf<ByteArray>()

            try {
                val input = checkNotNull(player.start { bytes, offset, length ->
                    observed += Triple(offset, length, output.written.size)
                    buffers += bytes
                })
                output.resumeWrite.countDown()
                input.submit(pcm)
                assertThat(output.closed.await(2, TimeUnit.SECONDS)).isTrue()
            } finally {
                player.stop()
            }

            assertThat(observed).containsExactly(Triple(0, 4, 1), Triple(4, 2, 2)).inOrder()
            buffers.forEach { assertThat(it).isSameInstanceAs(pcm) }
            assertThat(output.written.map { it.size }).containsExactly(4, 2).inOrder()
            assertThat(output.closeCount.get()).isEqualTo(1)
        }
    }

    @Test
    fun stopAndRestartDiscardQueuedAndLatePcmAndSuppressAnInFlightWrite() {
        val oldOutput = RecordingOutput(blockOnWrite = 1)
        val currentOutput = RecordingOutput(lastByte = 5)
        val outputs = listOf(oldOutput, currentOutput).iterator()
        val player = LpcmAudioPlayer { outputs.next() }
        val observed = mutableListOf<Int>()

        try {
            val oldInput = checkNotNull(player.start { pcm, offset, _ ->
                observed += pcm[offset].toInt()
            })
            oldInput.submit(ByteArray(4) { 1 })
            oldInput.submit(ByteArray(4) { 2 })
            assertThat(oldOutput.writeStarted.await(2, TimeUnit.SECONDS)).isTrue()
            oldInput.submit(ByteArray(4) { 3 })

            player.stop()
            val currentInput = checkNotNull(player.start())
            oldInput.submit(ByteArray(4) { 4 })
            oldOutput.resumeWrite.countDown()
            assertThat(oldOutput.closed.await(2, TimeUnit.SECONDS)).isTrue()

            currentInput.submit(ByteArray(4) { 5 })
            currentOutput.resumeWrite.countDown()
            assertThat(currentOutput.lastWritten.await(2, TimeUnit.SECONDS)).isTrue()
        } finally {
            player.stop()
            oldOutput.resumeWrite.countDown()
            currentOutput.resumeWrite.countDown()
        }

        assertThat(currentOutput.closed.await(2, TimeUnit.SECONDS)).isTrue()
        assertThat(oldOutput.written.map { it[0].toInt() }).containsExactly(1, 2).inOrder()
        assertThat(currentOutput.written.map { it[0].toInt() }).containsExactly(5)
        assertThat(observed).containsExactly(1)
        assertThat(oldOutput.closeCount.get()).isEqualTo(1)
        assertThat(currentOutput.closeCount.get()).isEqualTo(1)
    }

    @Test
    fun throwingObserverDoesNotInterruptRemainingWrites() {
        val output = RecordingOutput(writeResults = listOf(4, 4, -1))
        val player = LpcmAudioPlayer { output }
        val offsets = mutableListOf<Int>()

        try {
            val input = checkNotNull(player.start { _, offset, _ ->
                offsets += offset
                if (offset == 0) error("Observer failed")
            })
            output.resumeWrite.countDown()
            input.submit(ByteArray(12))
            assertThat(output.closed.await(2, TimeUnit.SECONDS)).isTrue()
        } finally {
            player.stop()
        }

        assertThat(offsets).containsExactly(0, 4).inOrder()
        assertThat(output.written.map { it.size }).containsExactly(4, 4).inOrder()
        assertThat(output.closeCount.get()).isEqualTo(1)
    }

    @Test
    fun failedStartHasNoInput() {
        val player = LpcmAudioPlayer { RecordingOutput(startSucceeds = false) }
        assertThat(player.start()).isNull()
    }

    /** Records accepted PCM and can block a write until the test releases it. */
    private class RecordingOutput(
        private val lastByte: Int = 1,
        private val blockOnWrite: Int = 0,
        private val writeResults: List<Int> = emptyList(),
        private val startSucceeds: Boolean = true,
    ) : PcmOutput {
        val writeStarted = CountDownLatch(1)
        val resumeWrite = CountDownLatch(1)
        val lastWritten = CountDownLatch(1)
        val closed = CountDownLatch(1)
        val written = CopyOnWriteArrayList<ByteArray>()
        val closeCount = AtomicInteger()
        private var nextWrite = 0

        override fun start(): Boolean = startSucceeds

        override fun write(pcm: ByteArray, offset: Int, length: Int): Int {
            val index = nextWrite++
            if (index == blockOnWrite) {
                writeStarted.countDown()
                if (!resumeWrite.await(5, TimeUnit.SECONDS)) return -1
            }
            val accepted = writeResults.getOrNull(index) ?: length
            if (accepted in 1..length) {
                written.add(pcm.copyOfRange(offset, offset + accepted))
                if (pcm[offset].toInt() == lastByte) lastWritten.countDown()
            }
            return accepted
        }

        override fun close() {
            closeCount.incrementAndGet()
            closed.countDown()
        }
    }
}
