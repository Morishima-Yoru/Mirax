package me.trinitrix.mirax.wfd

import com.google.common.truth.Truth.assertThat
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class LpcmAudioPlayerBehaviorTest {
    @Test(timeout = 8_000)
    fun muteTogglesVolumeOnlyWithoutRestartOrLossAndSurvivesRestartWithinPlay() {
        val first = MuteProbeOutput()
        val second = MuteProbeOutput()
        val outputs = LinkedBlockingQueue<MuteProbeOutput>().apply { add(first); add(second) }
        val factories = AtomicInteger()
        val player = LpcmAudioPlayer {
            factories.incrementAndGet()
            outputs.remove()
        }
        try {
            player.start()
            assertThat(first.started.await(2, TimeUnit.SECONDS)).isTrue()
            player.submit(byteArrayOf(1, 2, 3, 4))
            assertThat(first.written.poll(2, TimeUnit.SECONDS)).isEqualTo(byteArrayOf(1, 2, 3, 4))

            player.setMuted(true)
            assertThat(await { player.snapshot()?.muted == true }).isTrue()
            assertThat(await { true in first.mutes }).isTrue()
            player.submit(byteArrayOf(5, 6, 7, 8))
            assertThat(first.written.poll(2, TimeUnit.SECONDS)).isEqualTo(byteArrayOf(5, 6, 7, 8))
            assertThat(first.startCalls.get()).isEqualTo(1)
            assertThat(first.closeCalls.get()).isEqualTo(0)
            assertThat(factories.get()).isEqualTo(1)

            player.stop()
            assertThat(first.closed.await(2, TimeUnit.SECONDS)).isTrue()
            assertThat(first.closeCalls.get()).isEqualTo(1)

            player.start()
            assertThat(second.started.await(2, TimeUnit.SECONDS)).isTrue()
            assertThat(await { true in second.mutes }).isTrue()
            assertThat(await { player.snapshot()?.muted == true }).isTrue()
            player.submit(byteArrayOf(9, 10, 11, 12))
            assertThat(second.written.poll(2, TimeUnit.SECONDS)).isEqualTo(byteArrayOf(9, 10, 11, 12))
            assertThat(factories.get()).isEqualTo(2)
            player.setMuted(false)
            assertThat(await { false in second.mutes }).isTrue()
            assertThat(await { player.snapshot()?.muted == false }).isTrue()
        } finally {
            player.stop()
            first.closed.await(2, TimeUnit.SECONDS)
            second.closed.await(2, TimeUnit.SECONDS)
        }
    }
    @Test(timeout = 8_000)
    fun partialWritesRetrySuffixAndInvalidOrContinuousZeroRetireOutput() {
        val bytes = ByteArray(20) { (it + 11).toByte() }
        val results = listOf(4, 8, 0, 8)
        val offsets = CopyOnWriteArrayList<Int>()
        val lengths = CopyOnWriteArrayList<Int>()
        val accepted = CopyOnWriteArrayList<Byte>()
        val complete = CountDownLatch(1)
        val closed = CountDownLatch(1)
        val output = object : PcmOutput {
            override fun start(): Boolean = true
            override fun write(pcm: ByteArray, offset: Int, length: Int): Int {
                offsets.add(offset)
                lengths.add(length)
                val result = results[offsets.size - 1]
                for (index in offset until offset + result) accepted.add(pcm[index])
                if (accepted.size == bytes.size) complete.countDown()
                return result
            }
            override fun close() {
                closed.countDown()
            }
        }
        val player = LpcmAudioPlayer(waitForRetry = {}) { output }
        try {
            player.start()
            player.submit(bytes)
            assertThat(complete.await(2, TimeUnit.SECONDS)).isTrue()
            assertThat(accepted.toByteArray()).isEqualTo(bytes)
            assertThat(offsets).containsExactly(0, 4, 12, 12).inOrder()
            assertThat(lengths).containsExactly(20, 16, 8, 8).inOrder()
        } finally {
            player.stop()
            assertThat(closed.await(2, TimeUnit.SECONDS)).isTrue()
        }

        for (result in listOf(-6, 2, 8)) {
            val writes = AtomicInteger()
            val closedOnce = CountDownLatch(1)
            val failure = java.util.concurrent.atomic.AtomicReference<LpcmAudioPlayer.Failure?>()
            val retry = CountDownLatch(1)
            val bad = object : PcmOutput {
                override fun start(): Boolean = true
                override fun write(pcm: ByteArray, offset: Int, length: Int): Int {
                    writes.incrementAndGet()
                    return result
                }
                override fun close() {
                    closedOnce.countDown()
                }
            }
            val badPlayer = LpcmAudioPlayer(
                onFailure = { failure.set(it); retry.countDown() },
                waitForRetry = {},
            ) { bad }
            try {
                badPlayer.start()
                badPlayer.submit(ByteArray(4))
                assertThat(retry.await(2, TimeUnit.SECONDS)).isTrue()
                assertThat(closedOnce.await(2, TimeUnit.SECONDS)).isTrue()
                assertThat(failure.get()?.reason).isEqualTo(LpcmAudioPlayer.FailureReason.INVALID_WRITE)
                assertThat(writes.get()).isEqualTo(1)
            } finally {
                badPlayer.stop()
                badPlayer.stop()
            }
        }

        val zeroWrites = AtomicInteger()
        val zeroClosed = CountDownLatch(1)
        val zeroFailure = java.util.concurrent.atomic.AtomicReference<LpcmAudioPlayer.Failure?>()
        val zeroDone = CountDownLatch(1)
        val zero = object : PcmOutput {
            override fun start(): Boolean = true
            override fun write(pcm: ByteArray, offset: Int, length: Int): Int {
                zeroWrites.incrementAndGet()
                return 0
            }
            override fun close() {
                zeroClosed.countDown()
            }
        }
        val zeroPlayer = LpcmAudioPlayer(
            onFailure = { zeroFailure.set(it); zeroDone.countDown() },
            nowNanos = { 0L },
            waitForRetry = {},
        ) { zero }
        try {
            zeroPlayer.start()
            zeroPlayer.submit(ByteArray(4))
            assertThat(zeroDone.await(2, TimeUnit.SECONDS)).isTrue()
            assertThat(zeroClosed.await(2, TimeUnit.SECONDS)).isTrue()
            assertThat(zeroFailure.get()?.reason).isEqualTo(LpcmAudioPlayer.FailureReason.NO_PROGRESS)
            assertThat(zeroWrites.get()).isEqualTo(120)
        } finally {
            zeroPlayer.stop()
        }
    }

    @Test(timeout = 8_000)
    fun restartWaitsForWriterExitAndConfirmedCloseBeforeReplacementFactory() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val firstClosed = CountDownLatch(1)
        val secondStarted = CountDownLatch(1)
        val secondWritten = CountDownLatch(1)
        val secondClosed = CountDownLatch(1)
        val factories = AtomicInteger()
        val order = CopyOnWriteArrayList<String>()
        val clock = PresentationClock()
        val first = object : PcmOutput {
            override fun start(): Boolean = true
            override fun write(pcm: ByteArray, offset: Int, length: Int): Int {
                entered.countDown()
                check(release.await(3, TimeUnit.SECONDS))
                order.add("A.write-exit")
                return length
            }
            override fun close() {
                order.add("A.close")
                firstClosed.countDown()
            }
        }
        val second = object : PcmOutput {
            override fun start(): Boolean {
                order.add("B.start")
                secondStarted.countDown()
                return true
            }
            override fun write(pcm: ByteArray, offset: Int, length: Int): Int {
                secondWritten.countDown()
                return length
            }
            override fun close() {
                secondClosed.countDown()
            }
        }
        val player = LpcmAudioPlayer {
            if (factories.incrementAndGet() == 1) first else {
                order.add("B.factory")
                second
            }
        }
        try {
            player.start()
            player.submit(ByteArray(8) { 1 }, sourcePts90k = 90_000, source = "s1", presentationClock = clock)
            assertThat(entered.await(2, TimeUnit.SECONDS)).isTrue()
            player.stop()
            player.start()
            assertThat(clock.snapshot().lastReset).isEqualTo(AudioObservationReason.RESET)
            Thread.sleep(40)
            assertThat(factories.get()).isEqualTo(1)
            assertThat(firstClosed.count).isNotEqualTo(0L)
            release.countDown()
            assertThat(firstClosed.await(2, TimeUnit.SECONDS)).isTrue()
            assertThat(secondStarted.await(2, TimeUnit.SECONDS)).isTrue()
            assertThat(order).containsAtLeast("A.write-exit", "A.close", "B.factory", "B.start").inOrder()
            player.submit(ByteArray(4) { 2 }, sourcePts90k = 90_000, source = "s1", presentationClock = clock)
            assertThat(secondWritten.await(2, TimeUnit.SECONDS)).isTrue()
            player.stop()
            assertThat(secondClosed.await(2, TimeUnit.SECONDS)).isTrue()
            assertThat(factories.get()).isEqualTo(2)
        } finally {
            release.countDown()
            player.stop()
            firstClosed.await(2, TimeUnit.SECONDS)
            secondClosed.await(2, TimeUnit.SECONDS)
        }
    }

    private fun await(condition: () -> Boolean): Boolean {
        val deadline = System.currentTimeMillis() + 2_000
        while (System.currentTimeMillis() < deadline) {
            if (condition()) return true
            Thread.sleep(5)
        }
        return condition()
    }

    private class MuteProbeOutput : PcmOutput {
        val started = CountDownLatch(1)
        val closed = CountDownLatch(1)
        val written = LinkedBlockingQueue<ByteArray>()
        val mutes = CopyOnWriteArrayList<Boolean>()
        val startCalls = AtomicInteger()
        val closeCalls = AtomicInteger()

        override fun start(): Boolean {
            startCalls.incrementAndGet()
            started.countDown()
            return true
        }

        override fun write(pcm: ByteArray, offset: Int, length: Int): Int {
            written.add(pcm.copyOfRange(offset, offset + length))
            return length
        }

        override fun setMuted(muted: Boolean) {
            mutes.add(muted)
        }

        override fun close() {
            closeCalls.incrementAndGet()
            closed.countDown()
        }
    }
}
