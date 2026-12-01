package me.trinitrix.mirax.gesture

import com.google.common.truth.Truth.assertThat
import java.util.concurrent.atomic.AtomicReference
import org.junit.Test

/** JVM tests for the single-use nonce rendezvous and the spawner stdin parser. */
class GestureLeaseRendezvousTest {
    @Test
    fun privilegedUidsDeliverOnceAndReplayRejected() {
        val rendezvous = testRendezvous()
        val first = nonceOf(1)
        val received = AtomicReference<GestureLeaseRendezvous.Received<String>?>(null)
        assertThat(rendezvous.register(first, BrokerSlot.A, 2_000L, 1_000L, received::set)).isTrue()
        assertThat(rendezvous.deliver(0, 111, first, "A", "watchdog-a", 1_500L)).isTrue()
        assertThat(received.get())
            .isEqualTo(GestureLeaseRendezvous.Received(0, 111, BrokerSlot.A, "watchdog-a"))
        assertThat(rendezvous.deliver(0, 111, first, "A", "watchdog-a", 1_500L)).isFalse()
        assertThat(rendezvous.pendingCount()).isEqualTo(0)

        val second = nonceOf(2)
        assertThat(rendezvous.register(second, BrokerSlot.B, 2_000L, 1_000L, received::set)).isTrue()
        assertThat(rendezvous.deliver(2_000, 222, second, "B", "watchdog-b", 1_500L)).isTrue()
        assertThat(received.get())
            .isEqualTo(GestureLeaseRendezvous.Received(2_000, 222, BrokerSlot.B, "watchdog-b"))
        assertThat(rendezvous.deliver(2_000, 222, second, "B", "watchdog-b", 1_500L)).isFalse()
        assertThat(rendezvous.pendingCount()).isEqualTo(0)
    }

    @Test
    fun unknownNonceRejected() {
        val rendezvous = testRendezvous()
        assertThat(rendezvous.deliver(0, 111, nonceOf(9), "A", "handle", 1_000L)).isFalse()
        assertThat(rendezvous.pendingCount()).isEqualTo(0)
    }

    @Test
    fun wrongSlotRejectedWithoutDelivery() {
        val rendezvous = testRendezvous()
        val nonce = nonceOf(3)
        val received = AtomicReference<GestureLeaseRendezvous.Received<String>?>(null)
        assertThat(rendezvous.register(nonce, BrokerSlot.A, 2_000L, 1_000L, received::set)).isTrue()
        assertThat(rendezvous.deliver(0, 111, nonce, "B", "handle", 1_500L)).isFalse()
        assertThat(received.get()).isNull()
        assertThat(rendezvous.pendingCount()).isEqualTo(1)
        assertThat(rendezvous.deliver(0, 111, nonce, "A", "handle", 1_500L)).isTrue()
        assertThat(received.get()).isNotNull()
    }

    @Test
    fun expiredEntryRejectedAndConsumed() {
        val rendezvous = testRendezvous()
        val received = AtomicReference<GestureLeaseRendezvous.Received<String>?>(null)
        assertThat(rendezvous.register(nonceOf(4), BrokerSlot.A, 1_000L, 1_000L, received::set)).isFalse()
        assertThat(rendezvous.register(nonceOf(4), BrokerSlot.A, 999L, 1_000L, received::set)).isFalse()

        val nonce = nonceOf(5)
        assertThat(rendezvous.register(nonce, BrokerSlot.A, 2_000L, 1_000L, received::set)).isTrue()
        assertThat(rendezvous.deliver(0, 111, nonce, "A", "handle", 2_000L)).isFalse()
        assertThat(received.get()).isNull()
        assertThat(rendezvous.pendingCount()).isEqualTo(0)
        assertThat(rendezvous.deliver(0, 111, nonce, "A", "handle", 2_500L)).isFalse()
    }

    @Test
    fun registerRejectsInvalidNonceAndDuplicates() {
        val rendezvous = testRendezvous()
        val received = AtomicReference<GestureLeaseRendezvous.Received<String>?>(null)
        listOf("short", "a".repeat(31), "a".repeat(65), "A".repeat(32), "g".repeat(32), "").forEach { nonce ->
            assertThat(rendezvous.register(nonce, BrokerSlot.A, 2_000L, 1_000L, received::set)).isFalse()
        }
        val nonce = nonceOf(6)
        assertThat(rendezvous.register(nonce, BrokerSlot.A, 2_000L, 1_000L, received::set)).isTrue()
        assertThat(rendezvous.register(nonce, BrokerSlot.B, 3_000L, 1_000L, received::set)).isFalse()
        assertThat(rendezvous.pendingCount()).isEqualTo(1)
    }

    @Test
    fun unauthorizedUidsBadPidsAndNullsRejected() {
        val rendezvous = testRendezvous()
        val nonce = nonceOf(7)
        val received = AtomicReference<GestureLeaseRendezvous.Received<String>?>(null)
        assertThat(rendezvous.register(nonce, BrokerSlot.A, 2_000L, 1_000L, received::set)).isTrue()
        listOf(1_000, 10_359, -1).forEach { callerUid ->
            assertThat(rendezvous.deliver(callerUid, 111, nonce, "A", "handle", 1_500L)).isFalse()
        }
        listOf(0, -5).forEach { callerPid ->
            assertThat(rendezvous.deliver(0, callerPid, nonce, "A", "handle", 1_500L)).isFalse()
        }
        assertThat(rendezvous.deliver(0, 111, null, "A", "handle", 1_500L)).isFalse()
        assertThat(rendezvous.deliver(0, 111, nonce, null, "handle", 1_500L)).isFalse()
        assertThat(rendezvous.deliver(0, 111, nonce, "A", null, 1_500L)).isFalse()
        assertThat(received.get()).isNull()
        assertThat(rendezvous.deliver(0, 111, nonce, "A", "handle", 1_500L)).isTrue()
    }

    @Test
    fun cancelPreventsDelivery() {
        val rendezvous = testRendezvous()
        val nonce = nonceOf(8)
        val received = AtomicReference<GestureLeaseRendezvous.Received<String>?>(null)
        assertThat(rendezvous.register(nonce, BrokerSlot.A, 2_000L, 1_000L, received::set)).isTrue()
        assertThat(rendezvous.cancel(nonce)).isTrue()
        assertThat(rendezvous.cancel(nonce)).isFalse()
        assertThat(rendezvous.deliver(0, 111, nonce, "A", "handle", 1_500L)).isFalse()
        assertThat(received.get()).isNull()
        assertThat(rendezvous.pendingCount()).isEqualTo(0)
    }

    @Test
    fun maxPendingCapEnforcedAndPrunedOnExpiry() {
        val rendezvous = GestureLeaseRendezvous<String>(allowedUids = setOf(0, 2_000), maxPending = 2)
        val received = AtomicReference<GestureLeaseRendezvous.Received<String>?>(null)
        assertThat(rendezvous.register(nonceOf(11), BrokerSlot.A, 2_000L, 1_000L, received::set)).isTrue()
        assertThat(rendezvous.register(nonceOf(12), BrokerSlot.B, 9_000L, 1_000L, received::set)).isTrue()
        assertThat(rendezvous.register(nonceOf(13), BrokerSlot.A, 9_000L, 1_000L, received::set)).isFalse()
        assertThat(rendezvous.pendingCount()).isEqualTo(2)
        assertThat(rendezvous.register(nonceOf(13), BrokerSlot.A, 9_000L, 3_000L, received::set)).isTrue()
        assertThat(rendezvous.pendingCount()).isEqualTo(2)
        assertThat(rendezvous.deliver(0, 111, nonceOf(11), "A", "handle", 3_000L)).isFalse()
        assertThat(rendezvous.deliver(0, 111, nonceOf(12), "B", "handle", 3_000L)).isTrue()
    }

    @Test
    fun parseSpawnInputAcceptsExactSlotAndNonce() {
        val nonce = "0123456789abcdef0123456789abcdef"
        assertThat(parseSpawnInput("A\t$nonce")).isEqualTo(SpawnSpec(BrokerSlot.A, nonce))
        assertThat(parseSpawnInput("B\t$nonce")).isEqualTo(SpawnSpec(BrokerSlot.B, nonce))
        assertThat(parseSpawnInput("A\t${"f".repeat(64)}")).isNotNull()
    }

    @Test
    fun parseSpawnInputRejectsMalformedLines() {
        val nonce = "0123456789abcdef0123456789abcdef"
        listOf(
            null,
            "",
            "   ",
            "A",
            nonce,
            "A\t",
            "\t$nonce",
            "C\t$nonce",
            "a\t$nonce",
            " A\t$nonce",
            "A\t$nonce\textra",
            "A\tB\t$nonce",
            "A\t0123456789ABCDEF0123456789abcdef",
            "A\tshort",
            "A\t${"g".repeat(32)}",
            "A\t${"a".repeat(31)}",
            "A\t${"a".repeat(65)}",
            "A\t$nonce ",
        ).forEach { line ->
            assertThat(parseSpawnInput(line)).isNull()
        }
    }

    private fun testRendezvous(): GestureLeaseRendezvous<String> =
        GestureLeaseRendezvous(allowedUids = setOf(0, 2_000), maxPending = 8)

    private fun nonceOf(seed: Int): String = "0123456789abcdef0123456789abcd%02x".format(seed and 0xFF)
}
