package me.trinitrix.mirax.wfd.trace

import com.google.common.truth.Truth.assertThat
import org.junit.Test
import java.nio.ByteBuffer
import java.security.MessageDigest
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import java.util.zip.CRC32

/** Offline fake-host checks for owner-scoped numeric export. */
class TraceExportOfflineTest {
    private class FakeHost(private val token: ByteArray) : TraceTransport {
        val writes = ArrayList<ByteArray>()
        var onWrite: ((ByteArray) -> Unit)? = null

        override fun write(bytes: ByteArray) {
            writes.add(bytes)
            onWrite?.invoke(bytes)
        }

        override fun readFully(count: Int): ByteArray {
            check(count == 32 && writes.first().size == 16)
            val mac = Mac.getInstance("HmacSHA256")
            mac.init(SecretKeySpec(token, "HmacSHA256"))
            return mac.doFinal(writes.first())
        }
    }

    private val token = ByteArray(16) { it.toByte() }

    private fun event(generation: Long, ordinal: Long): TraceEvent = TraceEvent(
        sessionId = 7L,
        generation = generation,
        stage = TraceStage.PACKET_RECEIVED,
        reason = TraceReason.NONE,
        monoNanos = ordinal,
    )

    @Test
    fun fakeHost_contiguousNumericRecordsAndCleanFin() {
        val recorder = ReceiverTraceRecorder.create(3)
        val generation = recorder.enable(7L)
        recorder.record(event(generation, 0L))
        assertThat(recorder.beginExport(7L, generation)).isTrue()
        val host = FakeHost(token)
        val run = ExportRun(7L, generation)
        host.onWrite = { bytes ->
            if (bytes.size == 181) {
                val crc = CRC32().apply { update(bytes, 0, bytes.size - 4) }
                assertThat(ByteBuffer.wrap(bytes, bytes.size - 4, 4).int)
                    .isEqualTo(crc.value.toInt())
                if (ByteBuffer.wrap(bytes, 1, 8).long == 0L) {
                    recorder.record(event(generation, 1L))
                    recorder.disableIfOwned(7L, generation)
                    run.finished = true
                }
            }
        }
        assertThat(TraceExport.stream(recorder, run, token, host)).isTrue()
        assertThat(host.writes.map { it.size }).containsExactly(16, 28, 181, 181, 21).inOrder()
        assertThat(host.writes.last()[0]).isEqualTo(2.toByte())
    }

    @Test
    fun overflowAndStaleGeneration_neverSendFin() {
        val recorder = ReceiverTraceRecorder.create(2)
        val generation = recorder.enable(7L)
        assertThat(recorder.beginExport(7L, generation)).isTrue()
        recorder.record(event(generation, 0L))
        recorder.record(event(generation, 1L))
        recorder.record(event(generation, 2L))
        val overflowHost = FakeHost(token)
        assertThat(TraceExport.stream(recorder, ExportRun(7L, generation), token, overflowHost))
            .isFalse()
        assertThat(overflowHost.writes).hasSize(2)
        val next = recorder.enable(7L)
        assertThat(recorder.drainExport(7L, generation)).isNull()
        assertThat(recorder.beginExport(7L, next)).isTrue()
        val staleHost = FakeHost(token)
        staleHost.onWrite = { bytes ->
            if (bytes.size == 28) recorder.enable(8L)
        }
        assertThat(TraceExport.stream(recorder, ExportRun(7L, next), token, staleHost)).isFalse()
        assertThat(staleHost.writes).hasSize(2)
    }

    @Test
    fun defaultSnapshotsStayOverwritingAndBadTokenNeverStarts() {
        val recorder = ReceiverTraceRecorder.create(1)
        val generation = recorder.enable(7L)
        recorder.record(event(generation, 0L))
        recorder.record(event(generation, 1L))
        assertThat(recorder.snapshot().events.single().monoNanos).isEqualTo(1L)
        assertThat(recorder.snapshot().droppedCount).isEqualTo(1L)
        val bridgeGeneration = TraceBridge.arm(41L)
        try {
            assertThat(TraceBridge.beginExport(41L, bridgeGeneration, "not-a-token")).isFalse()
            assertThat(TraceBridge.snapshotForTests().events).isEmpty()
        } finally {
            TraceBridge.endSession(41L, bridgeGeneration)
        }
    }
}
