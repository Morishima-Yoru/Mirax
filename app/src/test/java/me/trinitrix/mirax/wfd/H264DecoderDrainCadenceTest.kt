package me.trinitrix.mirax.wfd

import android.graphics.SurfaceTexture
import android.media.MediaCodec
import android.media.MediaFormat
import android.os.Handler
import android.view.Surface
import com.google.common.truth.Truth.assertThat
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import org.junit.Test

/**
 * Drain-loop cadence.
 *
 * Before this change the output drain thread slept a fixed 2 ms on every pass, so an
 * idle decoder still re-took the decoder monitor 500 times a second. That monitor is
 * also held for every received access unit, so an idle poll competed with the receive
 * path on each submitted frame. An idle pass must now wait the full interval, while a
 * pass that produced output or moved parked AUs must drain again immediately.
 */
class H264DecoderDrainCadenceTest {

    @Test
    fun idlePassWaitsFullIntervalInsteadOfPollingAgainImmediately() {
        val decoder = H264SurfaceDecoder(requestUptimeMillis = { 1_000L })
        assertThat(decoder.drainSleepMs(progressed = false)).isEqualTo(2L)
    }

    @Test
    fun productivePassDrainsAgainImmediately() {
        val decoder = H264SurfaceDecoder(requestUptimeMillis = { 1_000L })
        assertThat(decoder.drainSleepMs(progressed = true)).isEqualTo(0L)
    }

    @Test
    fun cadenceIsIndependentOfRequestClock() {
        val a = H264SurfaceDecoder(requestUptimeMillis = { 0L })
        val b = H264SurfaceDecoder(requestUptimeMillis = { Long.MAX_VALUE / 2 })
        assertThat(a.drainSleepMs(false)).isEqualTo(b.drainSleepMs(false))
        assertThat(a.drainSleepMs(true)).isEqualTo(b.drainSleepMs(true))
    }

    /** Drains unless explicitly blocked; -1 keeps unit-test default-value semantics. */
    private companion object {
        const val TRY_AGAIN = -1
    }
    @Test
    fun drainBlocksWithTimeoutAndReleasesFrameImmediately() {
        val releaseLatch = CountDownLatch(1)
        val unblockLatch = CountDownLatch(1)
        val seenTimeout = AtomicLong(-1L)
        val enteredBlocking = CountDownLatch(1)
        val frameServed = AtomicBoolean(false)
        val codec = object : BlockingTestCodec() {
            override fun dequeueOutputBuffer(info: MediaCodec.BufferInfo, timeoutUs: Long): Int {
                if (timeoutUs > 0) {
                    if (frameServed.get()) {
                        return TRY_AGAIN
                    }
                    seenTimeout.set(timeoutUs)
                    enteredBlocking.countDown()
                    // Block until the test unblocks; simulates MTK frame arrival.
                    check(awaitUninterruptibly(unblockLatch)) { "drain never unblocked" }
                    frameServed.set(true)
                    info.offset = 0
                    info.size = 4
                    info.presentationTimeUs = 1_000L
                    info.flags = 0
                    return 7
                }
                return TRY_AGAIN
            }

            override fun releaseOutputBuffer(index: Int, render: Boolean) {
                releases.add(index to render)
                releaseLatch.countDown()
            }
        }
        val surface = validSurface()
        val decoder = H264SurfaceDecoder(
            requestUptimeMillis = { 10_000L },
            createCodecInput = { codec },
        )
        try {
            decoder.setFormat(16, 16, 30)
            decoder.attachSurface(surface)
            decoder.submitAccessUnit(idrAu())
            assertThat(enteredBlocking.await(5, TimeUnit.SECONDS)).isTrue()
            assertThat(seenTimeout.get()).isGreaterThan(0L)
            // Frame arrives: release must follow without a 2ms sleep quantum.
            val startNs = System.nanoTime()
            unblockLatch.countDown()
            assertThat(releaseLatch.await(5, TimeUnit.SECONDS)).isTrue()
            val releaseDelayMs = (System.nanoTime() - startNs) / 1_000_000L
            // Bounded check only: unblock path must not add a sleep quantum.
            assertThat(releaseDelayMs).isLessThan(2_000L)
            assertThat(codec.releases).containsExactly(7 to true)
        } finally {
            decoder.reset()
            surface.release()
        }
    }

    /** Submit path never blocks while drain is parked inside blocking dequeue. */
    @Test
    fun submitCompletesWhileDrainBlockedInDequeue() {
        val enteredBlocking = CountDownLatch(1)
        val holdBlocking = CountDownLatch(1)
        val codec = object : BlockingTestCodec() {
            override fun dequeueOutputBuffer(info: MediaCodec.BufferInfo, timeoutUs: Long): Int {
                if (timeoutUs > 0) {
                    enteredBlocking.countDown()
                    check(awaitUninterruptibly(holdBlocking)) { "drain hold released early" }
                }
                return TRY_AGAIN
            }
        }
        val surface = validSurface()
        val decoder = H264SurfaceDecoder(
            requestUptimeMillis = { 10_000L },
            createCodecInput = { codec },
        )
        try {
            decoder.setFormat(16, 16, 30)
            decoder.attachSurface(surface)
            decoder.submitAccessUnit(idrAu())
            assertThat(enteredBlocking.await(5, TimeUnit.SECONDS)).isTrue()
            // Drain is blocked; submit must still complete promptly on another thread.
            val done = CountDownLatch(1)
            var submitError: Throwable? = null
            Thread({
                try {
                    decoder.submitAccessUnit(
                        AvcTestBytes.au(AvcTestBytes.slice(0, 1)),
                    )
                } catch (err: Throwable) {
                    submitError = err
                } finally {
                    done.countDown()
                }
            }, "test-submit").start()
            assertThat(done.await(5, TimeUnit.SECONDS)).isTrue()
            assertThat(submitError).isNull()
        } finally {
            holdBlocking.countDown()
            decoder.reset()
            surface.release()
        }
    }

    /** Reset waits for in-flight dequeue to return, then stops and releases once. */
    @Test
    fun resetWaitsForInflightDequeueThenReleasesWithoutDeadlock() {
        val enteredBlocking = CountDownLatch(1)
        val releaseDequeue = CountDownLatch(1)
        val dequeueReturned = CountDownLatch(1)
        val stopOrder = java.util.Collections.synchronizedList(mutableListOf<String>())
        val codec = object : BlockingTestCodec() {
            override fun dequeueOutputBuffer(info: MediaCodec.BufferInfo, timeoutUs: Long): Int {
                if (timeoutUs > 0) {
                    enteredBlocking.countDown()
                    check(awaitUninterruptibly(releaseDequeue)) { "dequeue never released" }
                    stopOrder.add("dequeue-returned")
                    dequeueReturned.countDown()
                }
                return TRY_AGAIN
            }

            override fun stop() {
                // Reset must only reach stop after dequeue returned (outputLock held).
                check(awaitUninterruptibly(dequeueReturned)) { "stop before dequeue returned" }
                stopOrder.add("stop")
            }

            override fun release() {
                stopOrder.add("release")
            }
        }
        val surface = validSurface()
        val decoder = H264SurfaceDecoder(
            requestUptimeMillis = { 10_000L },
            createCodecInput = { codec },
        )
        try {
            decoder.setFormat(16, 16, 30)
            decoder.attachSurface(surface)
            decoder.submitAccessUnit(idrAu())
            assertThat(enteredBlocking.await(5, TimeUnit.SECONDS)).isTrue()
            // Reset from another thread while dequeue is in flight.
            val resetDone = CountDownLatch(1)
            var resetError: Throwable? = null
            Thread({
                try {
                    decoder.reset()
                } catch (err: Throwable) {
                    resetError = err
                } finally {
                    resetDone.countDown()
                }
            }, "test-reset").start()
            // Give reset a moment to reach the outputLock, then let dequeue return.
            Thread.sleep(100L)
            releaseDequeue.countDown()
            assertThat(resetDone.await(5, TimeUnit.SECONDS)).isTrue()
            assertThat(resetError).isNull()
            assertThat(stopOrder).containsExactly("dequeue-returned", "stop", "release").inOrder()
        } finally {
            releaseDequeue.countDown()
            decoder.reset()
            surface.release()
        }
    }

    @Test
    fun inputStarvationIsCountedAtTheCodecAndRejectedForAStaleOwner() {
        val codec = object : BlockingTestCodec() {
            override fun queueInput(
                bytes: ByteArray,
                ptsUs: Long,
                flags: Int,
                traceSessionId: Long,
                traceGeneration: Long,
                pesSequence: Long,
                codecGeneration: Long,
            ): Boolean = false
        }
        val decoder = H264SurfaceDecoder(requestUptimeMillis = { 10_000L }, createCodecInput = { codec })
        val surface = validSurface()
        val old = PlaybackCounters()
        val current = PlaybackCounters()
        try {
            synchronized(decoder) {
                decoder.setFormat(16, 16, 30, old)
                decoder.attachSurface(surface)
                decoder.submitAccessUnit(idrAu(), 1L, -1L, 1L, null, old)
                assertThat(old.inputStarved.get()).isEqualTo(1L)

                decoder.reset()
                decoder.setFormat(16, 16, 30, current)
                decoder.submitAccessUnit(idrAu(), 1L, -1L, 2L, null, old)
                assertThat(old.inputStarved.get()).isEqualTo(1L)
                assertThat(current.inputStarved.get()).isEqualTo(0L)
                assertThat(decoder.pendingFrames).isEqualTo(0)
                decoder.submitAccessUnit(idrAu(), 2L, -1L, 1L, null, current)
                assertThat(current.inputStarved.get()).isEqualTo(1L)
                decoder.reset()
            }
        } finally {
            decoder.reset()
            surface.release()
        }
    }

    private open class BlockingTestCodec : AvcCodecInput {
        override val name: String = "test.avc.decoder"
        val releases = mutableListOf<Pair<Int, Boolean>>()

        override fun configure(format: MediaFormat, surface: Surface) {}

        override fun start() {}

        override fun setOutputSurface(surface: Surface) {}

        override fun queueInput(
            bytes: ByteArray,
            ptsUs: Long,
            flags: Int,
            traceSessionId: Long,
            traceGeneration: Long,
            pesSequence: Long,
            codecGeneration: Long,
        ): Boolean = true

        override fun dequeueOutputBuffer(info: MediaCodec.BufferInfo, timeoutUs: Long): Int =
            TRY_AGAIN

        override fun releaseOutputBuffer(index: Int, render: Boolean) {
            releases.add(index to render)
        }

        override fun setOnFrameRenderedListener(listener: MediaCodec.OnFrameRenderedListener?, handler: Handler?) {}

        override fun stop() {}

        override fun release() {}
    }

    /** Latch wait that survives drain-thread interrupt during stop. */
    private fun awaitUninterruptibly(latch: CountDownLatch): Boolean {
        val deadlineNs = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        var interrupted = false
        try {
            while (true) {
                val remainingNs = deadlineNs - System.nanoTime()
                if (remainingNs <= 0L) {
                    return latch.count == 0L
                }
                try {
                    if (latch.await(remainingNs, TimeUnit.NANOSECONDS)) {
                        return true
                    }
                    return false
                } catch (_: InterruptedException) {
                    interrupted = true
                }
            }
        } finally {
            if (interrupted) {
                Thread.currentThread().interrupt()
            }
        }
    }

    private fun validSurface(): Surface = object : Surface(SurfaceTexture(0)) {
        override fun isValid(): Boolean = true
    }

    private fun idrAu(): ByteArray = AvcTestBytes.au(
        AvcTestBytes.sps(0),
        AvcTestBytes.pps(0, 0),
        AvcTestBytes.slice(0, 5),
    )
}
