package me.trinitrix.mirax.gesture

import android.content.Context
import android.os.SystemClock
import android.util.Log
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean
import me.trinitrix.mirax.gesture.internal.GestureProtectionController.Connection
import me.trinitrix.mirax.gesture.internal.GestureProtectionController.Events
import me.trinitrix.mirax.gesture.internal.GestureProtectionController.Member
import me.trinitrix.mirax.helper.Helper
import me.trinitrix.mirax.host.HelperClient
import me.trinitrix.mirax.host.PrivilegeProbe

/**
 * Per-epoch Helper-spawner connections: the W half of the Binder-absent transport.
 *
 * This is deliberately NOT a `Bindings`: the Helper path has no H identity, preflight, scheduler or
 * root-looper of its own. [AndroidGestureActivationBindings] owns all of those and only asks here for
 * one epoch's `Connection`, so the two transports cannot drift apart again.
 *
 * The W path stays separate from Shizuku's by design: a rendezvous nonce is registered before a
 * blocking spawn, the nonce is cancelled on removal, and KILL is always attempted even when the
 * spawn reply was lost. The G half is the shared [ManagedSessionBinding].
 *
 * @param applicationContext Own normal H application context, only used for the G binding.
 * @param helper Socket transport for spawn/kill; production is [SocketHelperGestureTransport].
 */
internal class HelperGestureConnections(
    private val applicationContext: Context,
    private val helper: HelperGestureTransport = SocketHelperGestureTransport,
) {
    /**
     * @param tag Unique activation tag for the spawned watchdog process.
     * @param slot Fixed dedicated broker slot alternating across epochs.
     * @param events Exact epoch callbacks receiving the published W and the bound G.
     * @return Dedicated connections for this tag and slot.
     */
    fun connection(tag: String, slot: BrokerSlot, events: Events): Connection =
        HelperConnection(tag, slot, events)

    /** Immutable activation-specific W nonce/slot plus the shared AMS G adapter instance. */
    private inner class HelperConnection(
        private val tag: String,
        private val slot: BrokerSlot,
        private val events: Events,
    ) : Connection {
        private val nonce = GestureLeaseNonce.generate()
        private val nonceRegistered = AtomicBoolean(false)
        private val watchdogPublished = AtomicBoolean(false)
        private val removed = AtomicBoolean(false)
        private val managed = ManagedSessionBinding(applicationContext, slot, events)

        /**
         * Registers the rendezvous nonce, then performs blocking socket IO to spawn W.
         * Callers run this off-MAIN, exactly like `Shizuku.bindUserService` semantics.
         */
        override fun bindWatchdog() {
            val now = SystemClock.elapsedRealtime()
            val accepted = GestureLeaseRendezvousProvider.registry.register(
                nonce, slot, now + RENDEZVOUS_TIMEOUT_MS, now,
            ) { received -> onPublished(received.handle) }
            if (!accepted) {
                events.lost(Member.WATCHDOG, "rendezvous register refused")
                return
            }
            nonceRegistered.set(true)
            try {
                val result = helper.spawnGestureLease(slot, tag, nonce)
                if (result != "OK") {
                    events.lost(Member.WATCHDOG, "helper spawn refused: $result")
                }
            } catch (error: IOException) {
                events.lost(Member.WATCHDOG, "helper spawn failed", error)
            }
        }

        override fun bindManaged() = managed.bind()

        /**
         * @param service Published watchdog handle for the registered nonce.
         */
        private fun onPublished(service: IGestureLeaseService) {
            // Late publish after remove: kill already sent; the W attachHostDeath death-link self-terminates it.
            if (removed.get()) return
            watchdogPublished.set(true)
            events.watchdogConnected(service)
        }

        override fun removeWatchdog() {
            if (!removed.compareAndSet(false, true)) return
            if (nonceRegistered.get()) GestureLeaseRendezvousProvider.registry.cancel(nonce)
            // Always attempt kill, even if spawn failed: KILL is idempotent, and spawn may have
            // succeeded server-side while the "OK" reply was lost.
            runCatching { helper.killGestureLease(tag) }.onFailure { error ->
                Log.w(TAG, "helper kill failed tag=$tag", error)
            }
        }

        override fun unbindManaged() = managed.unbind()

        override fun stopWatchingManager() {
            // No Shizuku manager listener; death detection is the armed-epoch W.asBinder().linkToDeath
            // in GestureLeaseRecovery.receive plus the attachHostDeath host-death link.
        }
    }

    companion object {
        private const val TAG = "MiraxHelperGesture"
        internal const val RENDEZVOUS_TIMEOUT_MS = 8_000L
    }
}

/**
 * Socket seam for the Helper-spawned watchdog path; test-only fakes may substitute.
 */
internal interface HelperGestureTransport {
    /**
     * @param timeoutMs Maximum wait for a responsive helper.
     * @return UID reported by the process bound to the helper socket, or null when absent.
     */
    fun helperUid(timeoutMs: Int = Helper.COMMAND_TIMEOUT_MS): Int?

    /**
     * @param slot Watchdog slot for the spawned process suffix.
     * @param tag Unique activation tag.
     * @param nonce Single-use rendezvous key the spawned W must publish.
     * @return Raw helper reply; `"OK"` means the spawn was accepted.
     */
    @Throws(IOException::class)
    fun spawnGestureLease(slot: BrokerSlot, tag: String, nonce: String): String

    /**
     * @param tag Unique activation tag to terminate; idempotent.
     * @return Raw helper reply.
     */
    @Throws(IOException::class)
    fun killGestureLease(tag: String): String
}

/**
 * Production [HelperGestureTransport] over the `mirax-helper` socket.
 *
 * `slot`/`tag`/`nonce` pass through unescaped ONLY because `Helper.java` re-validates strictly;
 * test-only fakes may substitute this transport.
 */
internal object SocketHelperGestureTransport : HelperGestureTransport {
    internal const val SPAWN_TIMEOUT_MS = 8_000
    internal const val KILL_TIMEOUT_MS = 2_000

    override fun helperUid(timeoutMs: Int): Int? = PrivilegeProbe.helperUid(timeoutMs)

    @Throws(IOException::class)
    override fun spawnGestureLease(slot: BrokerSlot, tag: String, nonce: String): String =
        HelperClient.exchange("SPAWN_GESTURE_LEASE\t${slot.name}\t$tag\t$nonce", timeoutMs = SPAWN_TIMEOUT_MS)

    @Throws(IOException::class)
    override fun killGestureLease(tag: String): String =
        HelperClient.exchange("KILL_GESTURE_LEASE\t$tag", timeoutMs = KILL_TIMEOUT_MS)
}
