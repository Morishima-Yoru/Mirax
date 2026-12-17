package me.trinitrix.mirax.host

import com.google.common.truth.Truth.assertThat
import me.trinitrix.mirax.host.HelperCommandRendezvous.Delivery
import org.junit.Test
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class HelperCommandRendezvousTest {
    private val registry = HelperCommandRendezvous<String>()
    private val nonce = "4".repeat(32)

    @Test
    fun mismatches_do_not_consume_pending_nonce() {
        val offer = requireNotNull(registry.register(nonce, 10, 0))
        assertThat(registry.deliver(10_341, 12, nonce, "other app", 1)).isEqualTo(Delivery.WRONG_CALLER)
        assertThat(registry.deliver(2000, 0, nonce, "oneway", 1)).isEqualTo(Delivery.WRONG_CALLER)
        assertThat(registry.deliver(2000, 12, "a".repeat(32), "wrong nonce", 1)).isEqualTo(Delivery.MISSING)
        assertThat(registry.deliver(2000, 12, nonce.uppercase() + "A", "bad nonce", 1)).isEqualTo(Delivery.INVALID)
        assertThat(registry.deliver(2000, 12, nonce, null, 1)).isEqualTo(Delivery.INVALID)
        assertThat(offer.isDone).isFalse()
        assertThat(registry.deliver(2000, 12, nonce, "live", 2)).isEqualTo(Delivery.ACCEPTED)
        assertThat(offer.get(1, TimeUnit.SECONDS)).isEqualTo(HelperCommandRendezvous.Offer(2000, "live"))
        assertThat(registry.deliver(0, 12, nonce, "replay", 2)).isEqualTo(Delivery.MISSING)
    }

    @Test
    fun capacity_and_expiry_allow_only_live_unique_registrations() {
        val nonces = (0..8).map { it.toString().repeat(32) }
        nonces.take(8).forEach { assertThat(registry.register(it, 10, 0)).isNotNull() }
        assertThat(registry.register(nonces.last(), 11, 9)).isNull()
        assertThat(registry.deliver(0, 12, nonces.first(), "expired", 10)).isEqualTo(Delivery.EXPIRED)
        assertThat(registry.register(nonces.last(), 11, 10)).isNotNull()
        assertThat(registry.register(nonces.last(), 11, 10)).isNull()
        assertThat(registry.register("a".repeat(31), 11, 10)).isNull()
        assertThat(registry.register("a".repeat(65), 11, 10)).isNull()
        assertThat(registry.register("a".repeat(64), 11, 10)).isNotNull()
        registry.cancel(nonces.last())
        assertThat(registry.deliver(0, 12, nonces.last(), "cancelled", 10)).isEqualTo(Delivery.MISSING)
    }

    @Test
    fun concurrent_publishers_deliver_exactly_once() {
        val offer = requireNotNull(registry.register(nonce, 10, 0))
        val workers = Executors.newFixedThreadPool(4)
        try {
            val results = (1..8).map { pid ->
                workers.submit<Delivery> { registry.deliver(2000, pid, nonce, pid.toString(), 1) }
            }.map { it.get(1, TimeUnit.SECONDS) }
            assertThat(results.count { it == Delivery.ACCEPTED }).isEqualTo(1)
            assertThat(results.count { it == Delivery.MISSING }).isEqualTo(7)
            assertThat(offer.isDone).isTrue()
        } finally {
            workers.shutdownNow()
        }
    }
}
