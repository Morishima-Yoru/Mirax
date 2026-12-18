package me.trinitrix.mirax.wfd

import com.google.common.truth.Truth.assertThat
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/** Verifies PCM accepted-range observation, queue bounds and start rejection through the player API. */
class LpcmAudioPlayerTest {
    @Test
    fun acceptedRangesReachObserverAndThrowingObserverDoesNotStopRemainingWrites() {
        val written = CountDownLatch(2)
        val closed = CountDownLatch(1)
        val accepted = CopyOnWriteArrayList<ByteArray>()
        val output = object : PcmOutput {
            override fun start(): Boolean = true
            override fun write(pcm: ByteArray, offset: Int, length: Int): Int {
                val take = minOf(length, 960)
                accepted.add(pcm.copyOfRange(offset, offset + take))
                written.countDown()
                return take
            }
            override fun close() {
                closed.countDown()
            }
        }
        val player = LpcmAudioPlayer(waitForRetry = {}) { output }
        val observed = CopyOnWriteArrayList<Pair<Int, Int>>()
        try {
            player.start { _, offset, length ->
                observed.add(offset to length)
                if (offset == 0) error("Observer failed")
            }
            val pcm = ByteArray(1920) { 7 }
            player.submit(pcm)
            assertThat(written.await(2, TimeUnit.SECONDS)).isTrue()
        } finally {
            player.stop()
        }
        assertThat(closed.await(2, TimeUnit.SECONDS)).isTrue()
        assertThat(observed).containsExactly(0 to 960, 960 to 960).inOrder()
        assertThat(accepted).hasSize(2)
        assertThat(accepted[0]).isEqualTo(ByteArray(960) { 7 })
        assertThat(accepted[1]).isEqualTo(ByteArray(960) { 7 })
    }

    @Test(timeout = 8_000)
    fun burstDoesNotLeaveMoreThan120MillisecondsOfOldPcmQueued() {
        val writes = CopyOnWriteArrayList<ByteArray>()
        val writeStarted = CountDownLatch(1)
        val resume = CountDownLatch(1)
        val lastWritten = CountDownLatch(1)
        val closed = CountDownLatch(1)
        val output = object : PcmOutput {
            override fun start(): Boolean = true
            override fun write(pcm: ByteArray, offset: Int, length: Int): Int {
                if (writes.isEmpty()) {
                    writeStarted.countDown()
                    resume.await(5, TimeUnit.SECONDS)
                }
                val copy = pcm.copyOfRange(offset, offset + length)
                writes.add(copy)
                if (copy[0] == 101.toByte()) lastWritten.countDown()
                return length
            }
            override fun close() {
                closed.countDown()
            }
        }
        val player = LpcmAudioPlayer(waitForRetry = {}) { output }
        try {
            player.start()
            player.submit(ByteArray(1920) { 1 })
            assertThat(writeStarted.await(2, TimeUnit.SECONDS)).isTrue()
            for (value in 2..101) {
                player.submit(ByteArray(1920) { value.toByte() })
            }
            resume.countDown()
            assertThat(lastWritten.await(2, TimeUnit.SECONDS)).isTrue()
        } finally {
            resume.countDown()
            player.stop()
        }
        assertThat(closed.await(2, TimeUnit.SECONDS)).isTrue()
        assertThat(writes.size).isAtMost(13)
        assertThat(writes.last()[0]).isEqualTo(101.toByte())
    }

    @Test(timeout = 8_000)
    fun burstOfLongPcmFramesKeepsQueuedAudioUnder120Milliseconds() {
        val writes = CopyOnWriteArrayList<ByteArray>()
        val writeStarted = CountDownLatch(1)
        val resume = CountDownLatch(1)
        val lastWritten = CountDownLatch(1)
        val closed = CountDownLatch(1)
        val output = object : PcmOutput {
            override fun start(): Boolean = true
            override fun write(pcm: ByteArray, offset: Int, length: Int): Int {
                if (writes.isEmpty()) {
                    writeStarted.countDown()
                    resume.await(5, TimeUnit.SECONDS)
                }
                val copy = pcm.copyOfRange(offset, offset + length)
                writes.add(copy)
                if (copy[0] == 101.toByte()) lastWritten.countDown()
                return length
            }
            override fun close() {
                closed.countDown()
            }
        }
        val player = LpcmAudioPlayer(waitForRetry = {}) { output }
        try {
            player.start()
            player.submit(ByteArray(3840) { 1 })
            assertThat(writeStarted.await(2, TimeUnit.SECONDS)).isTrue()
            for (value in 2..101) {
                player.submit(ByteArray(3840) { value.toByte() })
            }
            resume.countDown()
            assertThat(lastWritten.await(2, TimeUnit.SECONDS)).isTrue()
        } finally {
            resume.countDown()
            player.stop()
        }
        assertThat(closed.await(2, TimeUnit.SECONDS)).isTrue()
        // One 10 ms frame can be in flight in addition to 120 ms of queued PCM.
        assertThat(writes.sumOf { it.size }).isAtMost(1920 * 13)
        assertThat(writes.last()[0]).isEqualTo(101.toByte())
    }

    @Test(timeout = 8_000)
    fun failedStartReportsStartRejectedAndWritesNoPcm() {
        val failure = AtomicReference<LpcmAudioPlayer.Failure?>()
        val reported = CountDownLatch(1)
        val closed = CountDownLatch(1)
        val writes = AtomicInteger()
        val output = object : PcmOutput {
            override fun start(): Boolean = false
            override fun write(pcm: ByteArray, offset: Int, length: Int): Int {
                writes.incrementAndGet()
                return length
            }
            override fun close() {
                closed.countDown()
            }
        }
        val player = LpcmAudioPlayer(
            onFailure = { failure.set(it); reported.countDown() },
            waitForRetry = {},
        ) { output }
        try {
            player.start()
            player.submit(ByteArray(1920))
            assertThat(reported.await(2, TimeUnit.SECONDS)).isTrue()
            assertThat(closed.await(2, TimeUnit.SECONDS)).isTrue()
            assertThat(failure.get()?.reason).isEqualTo(LpcmAudioPlayer.FailureReason.START_REJECTED)
            assertThat(writes.get()).isEqualTo(0)
        } finally {
            player.stop()
        }
    }
}
