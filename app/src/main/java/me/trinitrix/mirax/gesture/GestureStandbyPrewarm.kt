package me.trinitrix.mirax.gesture

import android.os.IBinder
import android.os.IInterface
import android.util.Log
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import me.trinitrix.mirax.gesture.GestureProtectionController.Connection
import me.trinitrix.mirax.gesture.GestureProtectionController.Events
import me.trinitrix.mirax.gesture.GestureProtectionController.Member

/** Loss callback shared by the pre-adoption standby and its adopting epoch. */
internal typealias StandbyLost = (Member, String, Throwable?) -> Unit

/**
 * One unarmed standby binding pair kept ready for collapse recovery.
 *
 * Holds only the connected W/G interfaces and the death links that discard it. Binding alone never
 * arms, renews, opens, pairs, or registers anything: an adopting epoch unlinks these recipients and
 * runs its own normal bootstrap. At most one standby exists per controller; a peer death or a
 * disconnection discards it without touching the live epoch.
 *
 * Binding and discard are serialized on this object: either the bind is fully issued before a
 * concurrent discard removes it, or the discard wins and the bind is skipped. A discarded standby
 * never leaves an ownerless registration behind.
 *
 * @param tag Unique activation tag for this standby's own Shizuku/AMS bindings.
 * @param slot Fixed dedicated broker slot this standby owns.
 * @param connect Creates the standby-only binding boundary from this standby's own [Events].
 */
internal class GestureStandbyPrewarm(
    val tag: String,
    val slot: BrokerSlot,
    connect: (Events) -> Connection,
) {
    /** Standby lifecycle; READY means both peers connected and linked, still unarmed. */
    enum class Phase { BINDING, READY, CONSUMED, CLOSED }

    /** One connected standby peer with the pre-adoption death link that discards it. */
    class StandbyPeer<T : IInterface>(val service: T, val binder: IBinder, val death: IBinder.DeathRecipient)

    private val wPeer = AtomicReference<StandbyPeer<IGestureLeaseService>?>(null)
    private val gPeer = AtomicReference<StandbyPeer<IManagedSessionBroker>?>(null)
    private val wSeen = AtomicBoolean(false)
    private val gSeen = AtomicBoolean(false)
    private val phase = AtomicReference(Phase.BINDING)
    private val adoptedLost = AtomicReference<StandbyLost?>(null)
    // Guarded by synchronized(this); read by close() to remove only what was actually issued.
    private var wBindIssued = false
    private var gBindIssued = false

    /** Binding callbacks: pre-adoption they pin peers or discard, post-adoption they only forward loss. */
    val events: Events = object : Events {
        override fun watchdogConnected(watchdog: IGestureLeaseService) {
            if (adoptedLost.get() == null) offerPeer(wSeen, wPeer, watchdog)
        }

        override fun managedConnected(broker: IManagedSessionBroker) {
            if (adoptedLost.get() == null) offerPeer(gSeen, gPeer, broker)
        }

        override fun lost(member: Member, detail: String, cause: Throwable?) {
            val adopted = adoptedLost.get()
            if (adopted == null) {
                Log.d(TAG, "tag=$tag standby lost $member before adoption: $detail")
                close()
            } else adopted(member, detail, cause)
        }
    }

    /** Standby-only bindings; created from [events] so every callback stays on this object. */
    val connection: Connection = connect(events)

    /**
     * Links one peer's death and records it; a link completing after closure is removed again.
     *
     * @param seen First-connection guard for this member; a second connection is ignored.
     * @param target Peer holder receiving the linked standby peer.
     * @param service Connected interface whose Binder identity is pinned here.
     */
    private fun <T : IInterface> offerPeer(
        seen: AtomicBoolean,
        target: AtomicReference<StandbyPeer<T>?>,
        service: T,
    ) {
        if (phase.get() != Phase.BINDING || !seen.compareAndSet(false, true)) return
        val binder = try {
            service.asBinder()
        } catch (error: Exception) {
            Log.w(TAG, "tag=$tag standby peer Binder unavailable", error)
            return
        } ?: return
        if (phase.get() != Phase.BINDING) return
        val death = IBinder.DeathRecipient { close() }
        try {
            binder.linkToDeath(death, 0)
        } catch (error: Exception) {
            Log.w(TAG, "tag=$tag standby peer already dead", error)
            return
        }
        // The standby may have been discarded while linkToDeath was in flight.
        if (phase.get() != Phase.BINDING) {
            runCatching { binder.unlinkToDeath(death, 0) }
                .onFailure { Log.w(TAG, "tag=$tag standby late unlink failed", it) }
            return
        }
        target.set(StandbyPeer(service, binder, death))
        if (wPeer.get() != null && gPeer.get() != null) phase.compareAndSet(Phase.BINDING, Phase.READY)
    }

    /** @return Current phase; CONSUMED and CLOSED never change again. */
    fun currentPhase(): Phase = phase.get()

    /** @return Whether both peers are connected and linked while still unarmed. */
    fun isReady(): Boolean = phase.get() == Phase.READY && wPeer.get() != null && gPeer.get() != null

    /**
     * Issues both standby binds exactly once unless the standby is already gone.
     * A bind that throws leaves only the members issued before it; the caller must discard this
     * standby so those registrations are removed.
     *
     * @param bindWatchdog Issues the W bind; runs only while this standby is still BINDING.
     * @param bindManaged Issues the G bind; runs only after the W bind was issued.
     * @return Whether both binds were issued.
     */
    fun issueBinds(bindWatchdog: () -> Unit, bindManaged: () -> Unit): Boolean = synchronized(this) {
        if (phase.get() != Phase.BINDING) return false
        bindWatchdog()
        wBindIssued = true
        bindManaged()
        gBindIssued = true
        true
    }

    /**
     * @param lost Adopting epoch's own loss callback, installed before the peers are handed over.
     * @return The adopted peers, or null unless READY; adoption happens at most once.
     * This standby's pre-adoption death recipients are unlinked here so the epoch owns them next.
     */
    fun consume(lost: StandbyLost): Pair<StandbyPeer<IGestureLeaseService>, StandbyPeer<IManagedSessionBroker>>? {
        if (!phase.compareAndSet(Phase.READY, Phase.CONSUMED)) return null
        val watchdog = wPeer.getAndSet(null) ?: return null
        val broker = gPeer.getAndSet(null) ?: return null
        runCatching { watchdog.binder.unlinkToDeath(watchdog.death, 0) }
            .onFailure { Log.w(TAG, "tag=$tag standby W unlink before adoption failed", it) }
        runCatching { broker.binder.unlinkToDeath(broker.death, 0) }
            .onFailure { Log.w(TAG, "tag=$tag standby G unlink before adoption failed", it) }
        adoptedLost.set(lost)
        return watchdog to broker
    }

    /**
     * Releases a consumed standby whose adoption failed partway: the peers are already detached,
     * so the bindings must be removed here instead of kept for an epoch that never took them.
     * Only the adopting epoch calls this, only after a failed adoption.
     */
    fun closeForFailedAdoption() {
        var removeWatchdog = false
        var unbindManaged = false
        synchronized(this) {
            phase.set(Phase.CLOSED)
            removeWatchdog = wBindIssued
            unbindManaged = gBindIssued
        }
        adoptedLost.set(null)
        if (removeWatchdog) {
            runCatching { connection.removeWatchdog() }
                .onFailure { Log.w(TAG, "tag=$tag standby W removal after failed adoption failed", it) }
        }
        if (unbindManaged) {
            runCatching { connection.unbindManaged() }
                .onFailure { Log.w(TAG, "tag=$tag standby G unbind after failed adoption failed", it) }
        }
        runCatching { connection.stopWatchingManager() }
            .onFailure { Log.w(TAG, "tag=$tag standby manager unwatch after failed adoption failed", it) }
    }

    /**
     * Discards this standby: unlinks its own death recipients and removes only the bindings that
     * were actually issued. Safe to call repeatedly; a consumed standby keeps its bindings for the
     * adopting epoch.
     */
    fun close() {
        var previous = Phase.CLOSED
        var watchdog: StandbyPeer<IGestureLeaseService>? = null
        var broker: StandbyPeer<IManagedSessionBroker>? = null
        var removeWatchdog = false
        var unbindManaged = false
        synchronized(this) {
            previous = phase.getAndSet(Phase.CLOSED)
            watchdog = wPeer.getAndSet(null)
            broker = gPeer.getAndSet(null)
            removeWatchdog = wBindIssued
            unbindManaged = gBindIssued
        }
        watchdog?.let {
            runCatching { it.binder.unlinkToDeath(it.death, 0) }
                .onFailure { error -> Log.w(TAG, "tag=$tag standby W unlink on discard failed", error) }
        }
        broker?.let {
            runCatching { it.binder.unlinkToDeath(it.death, 0) }
                .onFailure { error -> Log.w(TAG, "tag=$tag standby G unlink on discard failed", error) }
        }
        if (previous == Phase.CLOSED || previous == Phase.CONSUMED) return
        adoptedLost.set(null)
        // The manager listener is added when the connection is created, so it is always removed.
        if (removeWatchdog) {
            runCatching { connection.removeWatchdog() }
                .onFailure { Log.w(TAG, "tag=$tag standby W removal on discard failed", it) }
        }
        if (unbindManaged) {
            runCatching { connection.unbindManaged() }
                .onFailure { Log.w(TAG, "tag=$tag standby G unbind on discard failed", it) }
        }
        runCatching { connection.stopWatchingManager() }
            .onFailure { Log.w(TAG, "tag=$tag standby manager unwatch on discard failed", it) }
    }

    private companion object {
        const val TAG = "GestureStandby"
    }
}
