package me.trinitrix.mirax.wfd

import com.google.common.truth.Truth.assertThat
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Verifies PCM accepted-range observation on the playback worker. */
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
}
