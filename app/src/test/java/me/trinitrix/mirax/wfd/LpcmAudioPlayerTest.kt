package me.trinitrix.mirax.wfd

import com.google.common.truth.Truth.assertThat
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.yield
import me.trinitrix.mirax.wfd.LpcmAudioPlayer.Failure
import me.trinitrix.mirax.wfd.LpcmAudioPlayer.FailureReason
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/** Verifies PCM handoff and the playback backlog through the player interface. */
class LpcmAudioPlayerTest {
    @Test
    fun submittedPcmIsDeliveredToOutputAndStopReleasesIt() {
        val output = RecordingOutput()
        val player = LpcmAudioPlayer { output }

        player.start()
        player.submit(byteArrayOf(1, 2, 3, 4))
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

        player.start()
        player.submit(ByteArray(1920) { 1 })
        assertThat(output.writeStarted.await(2, TimeUnit.SECONDS)).isTrue()
        for (value in 2..101) {
            player.submit(ByteArray(1920) { value.toByte() })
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

        player.start()
        player.submit(ByteArray(3840) { 1 })
        assertThat(output.writeStarted.await(2, TimeUnit.SECONDS)).isTrue()
        for (value in 2..101) {
            player.submit(ByteArray(3840) { value.toByte() })
        }
        output.resumeWrite.countDown()
        assertThat(output.lastWritten.await(2, TimeUnit.SECONDS)).isTrue()
        player.stop()

        assertThat(output.closed.await(2, TimeUnit.SECONDS)).isTrue()
        // One 10 ms frame can be in flight in addition to 120 ms of queued PCM.
        assertThat(output.written.sumOf { it.size }).isAtMost(1920 * 13)
        assertThat(output.written.last()[0]).isEqualTo(101.toByte())
    }

    @Test(timeout = 5_000)
    fun zeroBackpressurePreservesExactPartialBytesAndOffsets() {
        val bytes = ByteArray(8) { it.toByte() }
        val offsets = CopyOnWriteArrayList<Int>()
        val accepted = CopyOnWriteArrayList<Byte>()
        val terminal = CountDownLatch(1)
        val output = ProbeOutput(
            writeBytes = { pcm, offset, length ->
                offsets.add(offset)
                val result = if (offsets.size == 2) 0 else 4
                if (result > 0) accepted.addAll(pcm.slice(offset until offset + result))
                if (offset + result == pcm.size) terminal.countDown()
                assertThat(length).isEqualTo(pcm.size - offset)
                result
            },
            closeOutput = { terminal.countDown() },
        )
        val player = LpcmAudioPlayer { output }
        try {
            player.start()
            player.submit(bytes)
            assertThat(terminal.await(2, TimeUnit.SECONDS)).isTrue()
            assertThat(accepted.toByteArray()).isEqualTo(bytes)
            assertThat(offsets).containsExactly(0, 4, 4).inOrder()
        } finally {
            player.stop()
            output.closed.await(2, TimeUnit.SECONDS)
        }
    }

    @Test(timeout = 5_000)
    fun misalignedSubmitIsRejectedWholeBeforeAnyWrite() {
        val received = CopyOnWriteArrayList<ByteArray>()
        val sentinel = CountDownLatch(1)
        val output = ProbeOutput(writeBytes = { pcm, offset, length ->
            received.add(pcm.copyOfRange(offset, offset + length))
            if (pcm[offset] == 9.toByte()) sentinel.countDown()
            length
        })
        val player = LpcmAudioPlayer { output }
        try {
            player.start()
            player.submit(ByteArray(6) { 1 })
            player.submit(ByteArray(4) { 9 })
            assertThat(sentinel.await(2, TimeUnit.SECONDS)).isTrue()
            assertThat(received.map { it.size }).containsExactly(4)
        } finally {
            player.stop()
            output.closed.await(2, TimeUnit.SECONDS)
        }
    }

    @Test(timeout = 5_000)
    fun overReturnRetiresOutputBeforeLaterWrites() {
        assertInvalidPositiveStops(8)
    }

    @Test(timeout = 5_000)
    fun misalignedPositiveReturnRetiresOutputBeforeLaterWrites() {
        assertInvalidPositiveStops(2)
    }

    @Test(timeout = 5_000)
    fun heldWriterPreventsReplacementFactoryUntilConfirmedClose() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val replacement = CountDownLatch(1)
        val factories = AtomicInteger()
        val output = ProbeOutput(writeBytes = { _, _, length ->
            entered.countDown()
            check(release.await(3, TimeUnit.SECONDS))
            length
        })
        val player = LpcmAudioPlayer {
            if (factories.incrementAndGet() == 1) output else {
                replacement.countDown()
                ProbeOutput()
            }
        }
        try {
            player.start()
            player.submit(ByteArray(4))
            assertThat(entered.await(2, TimeUnit.SECONDS)).isTrue()
            player.stop()
            player.start()
            replacement.await(300, TimeUnit.MILLISECONDS)
            assertThat(factories.get()).isEqualTo(1)
            assertThat(output.closeCalls.get()).isEqualTo(0)
        } finally {
            player.stop()
            release.countDown()
            output.closed.await(2, TimeUnit.SECONDS)
        }
    }

    @Test(timeout = 5_000)
    fun severalAlignedPartialWritesPreserveEveryByteAndRemainingLength() {
        val bytes = ByteArray(20) { (it + 11).toByte() }
        val results = listOf(4, 8, 0, 8)
        val offsets = CopyOnWriteArrayList<Int>()
        val lengths = CopyOnWriteArrayList<Int>()
        val accepted = CopyOnWriteArrayList<Byte>()
        val complete = CountDownLatch(1)
        val output = ProbeOutput(writeBytes = { pcm, offset, length ->
            offsets.add(offset)
            lengths.add(length)
            val result = results[offsets.size - 1]
            accepted.addAll(pcm.slice(offset until offset + result))
            if (accepted.size == bytes.size) complete.countDown()
            result
        })
        val player = LpcmAudioPlayer { output }
        try {
            player.start()
            player.submit(bytes)
            assertThat(complete.await(2, TimeUnit.SECONDS)).isTrue()
            assertThat(accepted.toByteArray()).isEqualTo(bytes)
            assertThat(offsets).containsExactly(0, 4, 12, 12).inOrder()
            assertThat(lengths).containsExactly(20, 16, 8, 8).inOrder()
        } finally {
            player.stop()
            output.closed.await(2, TimeUnit.SECONDS)
        }
    }

    @Test(timeout = 5_000)
    fun continuousZeroStopsAt120AttemptsEvenWhenClockOriginIsZero() {
        val failures = Failures()
        val writes = AtomicInteger()
        val waits = AtomicInteger()
        val output = ProbeOutput(writeBytes = { _, _, _ -> writes.incrementAndGet(); 0 })
        val player = LpcmAudioPlayer(
            onFailure = failures::record,
            nowNanos = { 0L },
            waitForRetry = { waits.incrementAndGet(); yield() },
        ) { output }
        try {
            player.start()
            player.submit(ByteArray(4))
            val failure = failures.await(FailureReason.NO_PROGRESS)
            assertThat(failure.sessionId).isEqualTo(1L)
            assertThat(output.closed.await(2, TimeUnit.SECONDS)).isTrue()
            assertThat(writes.get()).isEqualTo(120)
            assertThat(waits.get()).isEqualTo(119)
            assertThat(failures.events).hasSize(1)
            assertThat(output.closeCalls.get()).isEqualTo(1)
        } finally {
            player.stop()
        }
    }

    @Test(timeout = 5_000)
    fun zeroDeadlineUsesElapsedTimeAtZeroAndNegativeClockOrigins() {
        for (origin in listOf(0L, -9_000_000_000L)) {
            val failures = Failures()
            val clock = AtomicLong(origin)
            val writes = AtomicInteger()
            val output = ProbeOutput(writeBytes = { _, _, _ -> writes.incrementAndGet(); 0 })
            val player = LpcmAudioPlayer(
                onFailure = failures::record,
                nowNanos = clock::get,
                waitForRetry = { clock.addAndGet(120_000_000L); yield() },
            ) { output }
            try {
                player.start()
                player.submit(ByteArray(4))
                failures.await(FailureReason.NO_PROGRESS)
                assertThat(output.closed.await(2, TimeUnit.SECONDS)).isTrue()
                assertThat(writes.get()).isEqualTo(2)
                assertThat(failures.events).hasSize(1)
            } finally {
                player.stop()
            }
        }
    }

    @Test(timeout = 5_000)
    fun positiveProgressResetsConsecutiveZeroBudget() {
        val failures = Failures()
        val writes = AtomicInteger()
        val waits = AtomicInteger()
        val complete = CountDownLatch(1)
        val offsets = CopyOnWriteArrayList<Int>()
        val output = ProbeOutput(writeBytes = { _, offset, _ ->
            offsets.add(offset)
            val call = writes.incrementAndGet()
            if (call == 240) complete.countDown()
            if (call % 120 == 0) 4 else 0
        })
        val player = LpcmAudioPlayer(
            onFailure = failures::record,
            nowNanos = { -100L },
            waitForRetry = { waits.incrementAndGet(); yield() },
        ) { output }
        try {
            player.start()
            player.submit(ByteArray(8))
            assertThat(complete.await(2, TimeUnit.SECONDS)).isTrue()
            player.stop()
            assertThat(output.closed.await(2, TimeUnit.SECONDS)).isTrue()
            assertThat(writes.get()).isEqualTo(240)
            assertThat(waits.get()).isEqualTo(238)
            assertThat(offsets.take(120).toSet()).containsExactly(0)
            assertThat(offsets.drop(120).toSet()).containsExactly(4)
            assertThat(failures.events).isEmpty()
        } finally {
            player.stop()
        }
    }

    @Test(timeout = 5_000)
    fun positiveProgressResetsElapsedZeroDeadline() {
        val failures = Failures()
        val clock = AtomicLong(-200_000_000L)
        val calls = AtomicInteger()
        val complete = CountDownLatch(1)
        val output = ProbeOutput(writeBytes = { _, _, _ ->
            val call = calls.incrementAndGet()
            if (call == 6) complete.countDown()
            if (call % 3 == 0) 4 else 0
        })
        val player = LpcmAudioPlayer(
            onFailure = failures::record,
            nowNanos = clock::get,
            waitForRetry = { clock.addAndGet(60_000_000L); yield() },
        ) { output }
        try {
            player.start()
            player.submit(ByteArray(8))
            assertThat(complete.await(2, TimeUnit.SECONDS)).isTrue()
            player.stop()
            assertThat(output.closed.await(2, TimeUnit.SECONDS)).isTrue()
            assertThat(calls.get()).isEqualTo(6)
            assertThat(failures.events).isEmpty()
        } finally {
            player.stop()
        }
    }

    @Test(timeout = 5_000)
    fun emptyInputIsNoOpAndMisalignedRejectionIsTypedAndSessionStamped() {
        val failures = Failures()
        val writes = CopyOnWriteArrayList<ByteArray>()
        val accepted = CountDownLatch(1)
        val output = ProbeOutput(writeBytes = { pcm, offset, length ->
            writes.add(pcm.copyOfRange(offset, offset + length))
            accepted.countDown()
            length
        })
        val player = LpcmAudioPlayer(onFailure = failures::record) { output }
        try {
            player.start()
            player.submit(byteArrayOf())
            player.submit(ByteArray(6) { 1 })
            val rejected = failures.await(FailureReason.INVALID_INPUT)
            assertThat(rejected.sessionId).isEqualTo(1L)
            assertThat(rejected.ownerSessionId).isEqualTo(1L)
            assertThat(rejected.detail).contains("6")
            assertThat(rejected.cause).isNull()
            player.submit(ByteArray(4) { 8 })
            assertThat(accepted.await(2, TimeUnit.SECONDS)).isTrue()
            player.stop()
            assertThat(output.closed.await(2, TimeUnit.SECONDS)).isTrue()
            assertThat(writes).hasSize(1)
            assertThat(writes.single()).isEqualTo(ByteArray(4) { 8 })
            assertThat(failures.events).hasSize(1)
        } finally {
            player.stop()
        }
    }

    @Test(timeout = 5_000)
    fun negativeWriteReturnRetiresOnceWithVisibleReason() {
        val failures = Failures()
        val calls = AtomicInteger()
        val order = CopyOnWriteArrayList<String>()
        val output = ProbeOutput(
            writeBytes = { _, _, _ -> calls.incrementAndGet(); -6 },
            closeOutput = { order.add("close") },
        )
        val player = LpcmAudioPlayer(onFailure = { failures.record(it); order.add("failure") }) { output }
        try {
            player.start()
            player.submit(ByteArray(4))
            player.submit(ByteArray(4))
            val error = failures.await(FailureReason.INVALID_WRITE)
            assertThat(output.closed.await(2, TimeUnit.SECONDS)).isTrue()
            assertThat(error.detail).contains("-6")
            assertThat(error.sessionId).isEqualTo(1L)
            assertThat(calls.get()).isEqualTo(1)
            assertThat(output.closeCalls.get()).isEqualTo(1)
            assertThat(order).containsExactly("failure", "close").inOrder()
        } finally {
            player.stop()
        }
    }

    @Test(timeout = 5_000)
    fun illegalPositiveReturnsAreTypedAndStopAllLaterWrites() {
        for (result in listOf(2, 8)) {
            val failures = Failures()
            val calls = AtomicInteger()
            val output = ProbeOutput(writeBytes = { _, _, _ -> calls.incrementAndGet(); result })
            val player = LpcmAudioPlayer(onFailure = failures::record) { output }
            try {
                player.start()
                player.submit(ByteArray(4))
                player.submit(ByteArray(4))
                val failure = failures.await(FailureReason.INVALID_WRITE)
                assertThat(output.closed.await(2, TimeUnit.SECONDS)).isTrue()
                assertThat(failure.detail).contains("$result for 4")
                assertThat(failure.sessionId).isEqualTo(1L)
                assertThat(failure.cause).isNull()
                assertThat(calls.get()).isEqualTo(1)
                assertThat(output.closeCalls.get()).isEqualTo(1)
                assertThat(failures.events).hasSize(1)
            } finally {
                player.stop()
            }
        }
    }

    @Test(timeout = 5_000)
    fun writeExceptionAfterPositivePrefixPreservesCauseWithoutReplay() {
        val failures = Failures()
        val cause = IllegalStateException("write failed")
        val offsets = CopyOnWriteArrayList<Int>()
        val accepted = CopyOnWriteArrayList<Byte>()
        val bytes = ByteArray(12) { (it + 1).toByte() }
        val output = ProbeOutput(writeBytes = { pcm, offset, _ ->
            offsets.add(offset)
            if (offset != 0) throw cause
            accepted.addAll(pcm.take(4))
            4
        })
        val player = LpcmAudioPlayer(onFailure = failures::record) { output }
        try {
            player.start()
            player.submit(bytes)
            player.submit(bytes)
            val failure = failures.await(FailureReason.WRITE_FAILED)
            assertThat(output.closed.await(2, TimeUnit.SECONDS)).isTrue()
            assertThat(failure.cause).isSameInstanceAs(cause)
            assertThat(failure.sessionId).isEqualTo(1L)
            assertThat(offsets).containsExactly(0, 4).inOrder()
            assertThat(accepted.toByteArray()).isEqualTo(bytes.copyOfRange(0, 4))
            assertThat(output.closeCalls.get()).isEqualTo(1)
        } finally {
            player.stop()
        }
    }

    @Test(timeout = 5_000)
    fun stopCancelsZeroRetrySuspensionBeforeClose() {
        val failures = Failures()
        val waiting = CountDownLatch(1)
        val cancelled = CountDownLatch(1)
        val calls = AtomicInteger()
        val order = CopyOnWriteArrayList<String>()
        val output = ProbeOutput(
            writeBytes = { _, _, _ -> calls.incrementAndGet(); 0 },
            closeOutput = { order.add("close") },
        )
        val player = LpcmAudioPlayer(
            onFailure = failures::record,
            waitForRetry = {
                waiting.countDown()
                try {
                    awaitCancellation()
                } finally {
                    order.add("retry-exit")
                    cancelled.countDown()
                }
            },
        ) { output }
        try {
            player.start()
            player.submit(ByteArray(8))
            assertThat(waiting.await(2, TimeUnit.SECONDS)).isTrue()
            player.stop()
            player.stop()
            assertThat(cancelled.await(2, TimeUnit.SECONDS)).isTrue()
            assertThat(output.closed.await(2, TimeUnit.SECONDS)).isTrue()
            assertThat(calls.get()).isEqualTo(1)
            assertThat(output.closeCalls.get()).isEqualTo(1)
            assertThat(order).containsExactly("retry-exit", "close").inOrder()
            assertThat(failures.events).isEmpty()
        } finally {
            player.stop()
        }
    }

    @Test(timeout = 5_000)
    fun stopAfterPositivePrefixOrFullBlockChecksCancellationBeforeAnotherWrite() {
        for (size in listOf(4, 8)) {
            val failures = Failures()
            val accepted = CopyOnWriteArrayList<Byte>()
            val calls = AtomicInteger()
            lateinit var player: LpcmAudioPlayer
            val output = ProbeOutput(writeBytes = { pcm, offset, _ ->
                calls.incrementAndGet()
                accepted.addAll(pcm.slice(offset until offset + 4))
                player.stop()
                4
            })
            player = LpcmAudioPlayer(onFailure = failures::record) { output }
            try {
                player.start()
                player.submit(ByteArray(size) { 7 })
                player.submit(ByteArray(4) { 8 })
                assertThat(output.closed.await(2, TimeUnit.SECONDS)).isTrue()
                assertThat(calls.get()).isEqualTo(1)
                assertThat(accepted.toByteArray()).isEqualTo(ByteArray(4) { 7 })
                assertThat(failures.events).isEmpty()
            } finally {
                player.stop()
            }
        }
    }

    @Test(timeout = 5_000)
    fun stopBeforeWriterEntryAndRepeatedStopStillCloseExactlyOnce() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val calls = AtomicInteger()
        val output = ProbeOutput(
            startOutput = { entered.countDown(); check(release.await(3, TimeUnit.SECONDS)); true },
            writeBytes = { _, _, length -> calls.incrementAndGet(); length },
        )
        val player = LpcmAudioPlayer { output }
        try {
            player.start()
            player.submit(ByteArray(4))
            assertThat(entered.await(2, TimeUnit.SECONDS)).isTrue()
            player.stop()
            player.stop()
            release.countDown()
            assertThat(output.closed.await(2, TimeUnit.SECONDS)).isTrue()
            player.stop()
            assertThat(calls.get()).isEqualTo(0)
            assertThat(output.closeCalls.get()).isEqualTo(1)
        } finally {
            player.stop()
            release.countDown()
            output.closed.await(2, TimeUnit.SECONDS)
        }
    }

    @Test(timeout = 8_000)
    fun falseAndThrowingStartKeepCauseAndUseTheSameCleanupOwner() {
        for (throws in listOf(false, true)) {
            val failures = Failures()
            val cause = IllegalArgumentException("start failed")
            val writes = AtomicInteger()
            val output = ProbeOutput(
                startOutput = { if (throws) throw cause else false },
                writeBytes = { _, _, length -> writes.incrementAndGet(); length },
            )
            val player = LpcmAudioPlayer(onFailure = failures::record) { output }
            try {
                player.start()
                player.submit(ByteArray(4))
                val failure = failures.await(if (throws) FailureReason.START_FAILED else FailureReason.START_REJECTED)
                assertThat(output.closed.await(2, TimeUnit.SECONDS)).isTrue()
                assertThat(failure.cause).isSameInstanceAs(if (throws) cause else null)
                assertThat(failure.sessionId).isEqualTo(1L)
                assertThat(writes.get()).isEqualTo(0)
                player.stop()
                player.stop()
                assertThat(output.closeCalls.get()).isEqualTo(1)
                assertThat(failures.events).hasSize(1)
            } finally {
                player.stop()
            }
        }
    }

    @Test(timeout = 5_000)
    fun throwingFactoryPreservesCauseAndDoesNotGuessOwnershipForRestart() {
        val failures = Failures()
        val cause = IllegalStateException("factory ownership unknown")
        val factories = AtomicInteger()
        val player = LpcmAudioPlayer(onFailure = failures::record) { factories.incrementAndGet(); throw cause }
        try {
            player.start()
            val failure = failures.await(FailureReason.FACTORY_FAILED)
            assertThat(failure.cause).isSameInstanceAs(cause)
            player.start()
            val rejected = failures.await(FailureReason.OWNER_UNAVAILABLE, 2)
            assertThat(rejected.ownerSessionId).isEqualTo(1L)
            assertThat(factories.get()).isEqualTo(1)
        } finally {
            player.stop()
        }
    }

    @Test(timeout = 8_000)
    fun stubbornFactoryIsQuarantinedThenLateCompletionOnlyCleansItsOwner() {
        assertStubbornInitialization(holdFactory = true)
    }

    @Test(timeout = 8_000)
    fun stubbornStartIsQuarantinedWithoutConcurrentCloseOrReplacement() {
        assertStubbornInitialization(holdFactory = false)
    }

    @Test(timeout = 8_000)
    fun rapidRequestsKeepOnlyLatestQueueAndCloseOldOutputBeforeReplacementFactory() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val delivered = CountDownLatch(1)
        val factories = AtomicInteger()
        val order = CopyOnWriteArrayList<String>()
        val received = CopyOnWriteArrayList<Byte>()
        val first = ProbeOutput(
            startOutput = { entered.countDown(); check(release.await(3, TimeUnit.SECONDS)); true },
            closeOutput = { order.add("A.close") },
        )
        val last = ProbeOutput(writeBytes = { pcm, offset, length ->
            received.addAll(pcm.slice(offset until offset + length))
            delivered.countDown()
            length
        })
        val player = LpcmAudioPlayer {
            if (factories.incrementAndGet() == 1) first else { order.add("C.factory"); last }
        }
        try {
            player.start()
            assertThat(entered.await(2, TimeUnit.SECONDS)).isTrue()
            player.submit(ByteArray(4) { 1 })
            player.start()
            player.submit(ByteArray(4) { 2 })
            player.start()
            player.submit(ByteArray(4) { 3 })
            release.countDown()
            assertThat(delivered.await(2, TimeUnit.SECONDS)).isTrue()
            player.stop()
            assertThat(last.closed.await(2, TimeUnit.SECONDS)).isTrue()
            assertThat(factories.get()).isEqualTo(2)
            assertThat(received.toByteArray()).isEqualTo(ByteArray(4) { 3 })
            assertThat(order).containsExactly("A.close", "C.factory").inOrder()
            assertThat(first.closeCalls.get()).isEqualTo(1)
        } finally {
            player.stop()
            release.countDown()
            first.closed.await(2, TimeUnit.SECONDS)
            last.closed.await(2, TimeUnit.SECONDS)
        }
    }

    @Test(timeout = 8_000)
    fun cooperativeRestartWaitsForWriterAndSuccessfulCloseBeforeFactoryOnBackgroundThread() {
        val failures = Failures()
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val delivered = CountDownLatch(1)
        val factories = AtomicInteger()
        val owners = AtomicInteger()
        val order = CopyOnWriteArrayList<String>()
        val caller = Thread.currentThread()
        val first = ProbeOutput(
            startOutput = { assertThat(Thread.currentThread()).isNotSameInstanceAs(caller); true },
            writeBytes = { _, _, length ->
                entered.countDown()
                check(release.await(3, TimeUnit.SECONDS))
                order.add("A.write-exit")
                length
            },
            closeOutput = {
                assertThat(Thread.currentThread()).isNotSameInstanceAs(caller)
                order.add("A.close")
                owners.decrementAndGet()
            },
        )
        val last = ProbeOutput(
            writeBytes = { _, _, length -> delivered.countDown(); length },
            closeOutput = { owners.decrementAndGet() },
        )
        val player = LpcmAudioPlayer(onFailure = failures::record) {
            assertThat(Thread.currentThread()).isNotSameInstanceAs(caller)
            assertThat(owners.incrementAndGet()).isEqualTo(1)
            if (factories.incrementAndGet() == 1) first else { order.add("B.factory"); last }
        }
        try {
            player.start()
            player.submit(ByteArray(8) { 1 })
            assertThat(entered.await(2, TimeUnit.SECONDS)).isTrue()
            player.stop()
            player.start()
            player.submit(ByteArray(4) { 2 })
            release.countDown()
            assertThat(delivered.await(2, TimeUnit.SECONDS)).isTrue()
            player.stop()
            assertThat(last.closed.await(2, TimeUnit.SECONDS)).isTrue()
            assertThat(owners.get()).isEqualTo(0)
            assertThat(factories.get()).isEqualTo(2)
            assertThat(first.closeCalls.get()).isEqualTo(1)
            assertThat(last.closeCalls.get()).isEqualTo(1)
            assertThat(order).containsExactly("A.write-exit", "A.close", "B.factory").inOrder()
            assertThat(failures.events).isEmpty()
        } finally {
            player.stop()
            release.countDown()
            first.closed.await(2, TimeUnit.SECONDS)
            if (factories.get() > 1) last.closed.await(2, TimeUnit.SECONDS)
        }
    }

    @Test(timeout = 8_000)
    fun stubbornWriterFailsVisiblyWithoutReleaseThenLateCleanupDoesNotReviveRejectedStart() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val factories = AtomicInteger()
        val failures = Failures()
        val replacement = CountDownLatch(1)
        val delivered = CountDownLatch(1)
        val order = CopyOnWriteArrayList<String>()
        val first = ProbeOutput(
            writeBytes = { _, _, length ->
                entered.countDown()
                check(release.await(4, TimeUnit.SECONDS))
                order.add("A.write-exit")
                length
            },
            closeOutput = { order.add("A.close") },
        )
        val last = ProbeOutput(writeBytes = { _, _, length -> delivered.countDown(); length })
        val caller = Thread.currentThread()
        val player = LpcmAudioPlayer(onFailure = {
            assertThat(Thread.currentThread()).isNotSameInstanceAs(caller)
            failures.record(it)
        }) {
            if (factories.incrementAndGet() == 1) first else {
                order.add("next.factory")
                replacement.countDown()
                last
            }
        }
        try {
            player.start()
            player.submit(ByteArray(8))
            assertThat(entered.await(2, TimeUnit.SECONDS)).isTrue()
            player.stop()
            player.start()
            failures.await(FailureReason.WRITER_TIMEOUT, 1)
            val rejected = failures.await(FailureReason.OWNER_UNAVAILABLE, 2)
            assertThat(rejected.ownerSessionId).isEqualTo(1L)
            assertThat(factories.get()).isEqualTo(1)
            assertThat(first.closeCalls.get()).isEqualTo(0)
            player.stop()
            release.countDown()
            assertThat(first.closed.await(2, TimeUnit.SECONDS)).isTrue()
            assertThat(replacement.await(200, TimeUnit.MILLISECONDS)).isFalse()
            order.add("explicit.start")
            player.start()
            player.submit(ByteArray(4) { 4 })
            assertThat(delivered.await(2, TimeUnit.SECONDS)).isTrue()
            assertThat(factories.get()).isEqualTo(2)
            assertThat(first.closeCalls.get()).isEqualTo(1)
            assertThat(order).containsExactly("A.write-exit", "A.close", "explicit.start", "next.factory").inOrder()
        } finally {
            player.stop()
            release.countDown()
            first.closed.await(2, TimeUnit.SECONDS)
            if (factories.get() > 1) last.closed.await(2, TimeUnit.SECONDS)
        }
    }

    @Test(timeout = 8_000)
    fun stubbornCloseRetainsOneCloserAndRequiresExplicitStartAfterLateSuccess() {
        val closing = CountDownLatch(1)
        val release = CountDownLatch(1)
        val factories = AtomicInteger()
        val failures = Failures()
        val replacement = CountDownLatch(1)
        val delivered = CountDownLatch(1)
        val first = ProbeOutput(closeOutput = {
            closing.countDown()
            check(release.await(4, TimeUnit.SECONDS))
        })
        val last = ProbeOutput(writeBytes = { _, _, length -> delivered.countDown(); length })
        val player = LpcmAudioPlayer(onFailure = failures::record) {
            if (factories.incrementAndGet() == 1) first else { replacement.countDown(); last }
        }
        try {
            player.start()
            assertThat(first.started.await(2, TimeUnit.SECONDS)).isTrue()
            player.stop()
            assertThat(closing.await(2, TimeUnit.SECONDS)).isTrue()
            player.start()
            failures.await(FailureReason.CLOSE_TIMEOUT, 1)
            failures.await(FailureReason.OWNER_UNAVAILABLE, 2)
            player.stop()
            player.start()
            failures.await(FailureReason.OWNER_UNAVAILABLE, 3)
            assertThat(first.closeCalls.get()).isEqualTo(1)
            assertThat(factories.get()).isEqualTo(1)
            release.countDown()
            assertThat(first.closed.await(2, TimeUnit.SECONDS)).isTrue()
            assertThat(replacement.await(200, TimeUnit.MILLISECONDS)).isFalse()
            player.start()
            player.submit(ByteArray(4))
            assertThat(delivered.await(2, TimeUnit.SECONDS)).isTrue()
            assertThat(first.closeCalls.get()).isEqualTo(1)
        } finally {
            player.stop()
            release.countDown()
            first.closed.await(2, TimeUnit.SECONDS)
            if (factories.get() > 1) last.closed.await(2, TimeUnit.SECONDS)
        }
    }

    @Test(timeout = 8_000)
    fun throwingCloseAfterPlaybackOrFailedStartLeavesOwnershipUnknown() {
        for (starts in listOf(true, false)) {
            val failures = Failures()
            val cause = IllegalStateException("release unknown")
            val factories = AtomicInteger()
            val output = ProbeOutput(startOutput = { starts }, closeOutput = { throw cause })
            val player = LpcmAudioPlayer(onFailure = failures::record) { factories.incrementAndGet(); output }
            try {
                player.start()
                if (starts) {
                    assertThat(output.started.await(2, TimeUnit.SECONDS)).isTrue()
                    player.stop()
                } else failures.await(FailureReason.START_REJECTED)
                val close = failures.await(FailureReason.CLOSE_FAILED)
                assertThat(close.cause).isSameInstanceAs(cause)
                assertThat(close.sessionId).isEqualTo(1L)
                player.stop()
                player.start()
                failures.await(FailureReason.OWNER_UNAVAILABLE, 2)
                assertThat(output.closeCalls.get()).isEqualTo(1)
                assertThat(factories.get()).isEqualTo(1)
            } finally {
                player.stop()
            }
        }
    }

    @Test(timeout = 8_000)
    fun oldWriteFailureAndCleanupCannotClearNewSessionsQueuedOrLaterPcm() {
        val failures = Failures()
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val delivered = CountDownLatch(2)
        val cause = IllegalStateException("old write failure")
        val factories = AtomicInteger()
        val received = CopyOnWriteArrayList<Byte>()
        val first = ProbeOutput(writeBytes = { _, _, _ ->
            entered.countDown()
            check(release.await(3, TimeUnit.SECONDS))
            throw cause
        })
        val last = ProbeOutput(writeBytes = { pcm, offset, length ->
            received.addAll(pcm.slice(offset until offset + length))
            delivered.countDown()
            length
        })
        val player = LpcmAudioPlayer(onFailure = failures::record) {
            if (factories.incrementAndGet() == 1) first else last
        }
        try {
            player.start()
            player.submit(ByteArray(4) { 1 })
            assertThat(entered.await(2, TimeUnit.SECONDS)).isTrue()
            player.start()
            player.submit(ByteArray(4) { 2 })
            release.countDown()
            val failure = failures.await(FailureReason.WRITE_FAILED, 1)
            assertThat(failure.cause).isSameInstanceAs(cause)
            assertThat(last.started.await(2, TimeUnit.SECONDS)).isTrue()
            player.submit(ByteArray(4) { 3 })
            assertThat(delivered.await(2, TimeUnit.SECONDS)).isTrue()
            player.stop()
            assertThat(last.closed.await(2, TimeUnit.SECONDS)).isTrue()
            assertThat(received.toByteArray()).isEqualTo(ByteArray(4) { 2 } + ByteArray(4) { 3 })
            assertThat(first.closeCalls.get()).isEqualTo(1)
            assertThat(last.closeCalls.get()).isEqualTo(1)
        } finally {
            player.stop()
            release.countDown()
            first.closed.await(2, TimeUnit.SECONDS)
            if (factories.get() > 1) last.closed.await(2, TimeUnit.SECONDS)
        }
    }

    /** Keeps the native fake held until quarantine assertions finish, then explicitly cleans it. */
    private fun assertStubbornInitialization(holdFactory: Boolean) {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val factories = AtomicInteger()
        val failures = Failures()
        val replacement = CountDownLatch(1)
        val delivered = CountDownLatch(1)
        val writes = AtomicInteger()
        val first = ProbeOutput(
            startOutput = {
                if (!holdFactory) { entered.countDown(); check(release.await(4, TimeUnit.SECONDS)) }
                true
            },
            writeBytes = { _, _, length -> writes.incrementAndGet(); length },
        )
        val last = ProbeOutput(writeBytes = { _, _, length -> delivered.countDown(); length })
        val player = LpcmAudioPlayer(onFailure = failures::record) {
            if (factories.incrementAndGet() == 1) {
                if (holdFactory) { entered.countDown(); check(release.await(4, TimeUnit.SECONDS)) }
                first
            } else { replacement.countDown(); last }
        }
        try {
            player.start()
            player.submit(ByteArray(4) { 1 })
            assertThat(entered.await(2, TimeUnit.SECONDS)).isTrue()
            player.stop()
            player.start()
            failures.await(FailureReason.INIT_TIMEOUT, 1)
            failures.await(FailureReason.OWNER_UNAVAILABLE, 2)
            assertThat(first.closeCalls.get()).isEqualTo(0)
            assertThat(factories.get()).isEqualTo(1)
            player.stop()
            release.countDown()
            assertThat(first.closed.await(2, TimeUnit.SECONDS)).isTrue()
            assertThat(writes.get()).isEqualTo(0)
            assertThat(replacement.await(200, TimeUnit.MILLISECONDS)).isFalse()
            player.start()
            player.submit(ByteArray(4) { 3 })
            assertThat(delivered.await(2, TimeUnit.SECONDS)).isTrue()
            assertThat(factories.get()).isEqualTo(2)
            assertThat(first.closeCalls.get()).isEqualTo(1)
        } finally {
            player.stop()
            release.countDown()
            first.closed.await(2, TimeUnit.SECONDS)
            if (factories.get() > 1) last.closed.await(2, TimeUnit.SECONDS)
        }
    }

    /** Retains all typed diagnostics while waiting for public events, not private player fields. */
    private class Failures {
        val events = CopyOnWriteArrayList<Failure>()
        private val changed = Semaphore(0)

        fun record(failure: Failure) {
            events.add(failure)
            changed.release()
        }

        fun await(reason: FailureReason, sessionId: Long? = null): Failure {
            repeat(20) {
                events.firstOrNull { it.reason == reason && (sessionId == null || it.sessionId == sessionId) }?.let { return it }
                assertThat(changed.tryAcquire(2, TimeUnit.SECONDS)).isTrue()
            }
            throw AssertionError("Missing $reason for session $sessionId: $events")
        }
    }

    /** Checks the public output boundary without inspecting player state. */
    private fun assertInvalidPositiveStops(result: Int) {
        val terminal = CountDownLatch(1)
        val calls = AtomicInteger()
        val output = ProbeOutput(
            writeBytes = { _, _, length ->
                if (calls.incrementAndGet() == 1) result else {
                    terminal.countDown()
                    length
                }
            },
            closeOutput = { terminal.countDown() },
        )
        val player = LpcmAudioPlayer { output }
        try {
            player.start()
            player.submit(ByteArray(4))
            player.submit(ByteArray(4))
            assertThat(terminal.await(2, TimeUnit.SECONDS)).isTrue()
            assertThat(calls.get()).isEqualTo(1)
        } finally {
            player.stop()
            output.closed.await(2, TimeUnit.SECONDS)
        }
    }

    /** Observes calls through the existing PCM output contract. */
    private class ProbeOutput(
        private val startOutput: () -> Boolean = { true },
        private val writeBytes: (ByteArray, Int, Int) -> Int = { _, _, length -> length },
        private val closeOutput: () -> Unit = {},
    ) : PcmOutput {
        val started = CountDownLatch(1)
        val closed = CountDownLatch(1)
        val closeCalls = AtomicInteger()

        override fun start(): Boolean {
            started.countDown()
            return startOutput()
        }

        override fun write(pcm: ByteArray, offset: Int, length: Int): Int = writeBytes(pcm, offset, length)

        override fun close() {
            closeCalls.incrementAndGet()
            try {
                closeOutput()
            } finally {
                closed.countDown()
            }
        }
    }

    /** Records played PCM while allowing a test to hold a write in progress. */
    private class RecordingOutput(private val lastByte: Int = 1) : PcmOutput {
        val writeStarted = CountDownLatch(1)
        val resumeWrite = CountDownLatch(1)
        val lastWritten = CountDownLatch(1)
        val closed = CountDownLatch(1)
        val written = CopyOnWriteArrayList<ByteArray>()

        override fun start(): Boolean = true

        override fun write(pcm: ByteArray, offset: Int, length: Int): Int {
            writeStarted.countDown()
            if (!resumeWrite.await(2, TimeUnit.SECONDS)) return -1
            written.add(pcm.copyOfRange(offset, offset + length))
            if (pcm[offset].toInt() == lastByte) lastWritten.countDown()
            return length
        }

        override fun close() {
            closed.countDown()
        }
    }
}
