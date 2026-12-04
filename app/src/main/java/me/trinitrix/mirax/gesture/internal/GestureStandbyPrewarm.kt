package me.trinitrix.mirax.gesture.internal

import android.os.IBinder
import android.os.IInterface
import android.util.Log
import me.trinitrix.mirax.gesture.BrokerSlot
import me.trinitrix.mirax.gesture.IGestureLeaseService
import me.trinitrix.mirax.gesture.IManagedSessionBroker
import me.trinitrix.mirax.gesture.internal.GestureProtectionController.Connection
import me.trinitrix.mirax.gesture.internal.GestureProtectionController.Events
import me.trinitrix.mirax.gesture.internal.GestureProtectionController.Member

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
 * @param onDiscard Clears the controller's standby reference when this standby discards itself.
 * @param connect Creates the standby-only binding boundary from this standby's own [Events].
 */
internal class GestureStandbyPrewarm(
    val tag: String,
    val slot: BrokerSlot,
    private val onDiscard: (GestureStandbyPrewarm) -> Unit = {},
    connect: (Events) -> Connection,
) {
    /** Standby lifecycle; READY means both peers connected and linked, still unarmed. */
    enum class Phase { CREATED, BINDING, READY, CONSUMED, CLOSED }

    /** One connected standby peer with the pre-adoption death link that discards it. */
    class StandbyPeer<T : IInterface>(val service: T, val binder: IBinder, val death: IBinder.DeathRecipient)

    /** Exact adopted connection and peers; null members arrive later via forwarded callbacks. */
    class AdoptedStandby(
        val connection: Connection,
        val watchdog: IGestureLeaseService?,
        val broker: IManagedSessionBroker?,
    )

    // All guarded by synchronized(this); Binder IPC never runs under the monitor except issueBinds.
    private var phase = Phase.CREATED
    private var wBindIssued = false
    private var gBindIssued = false
    private var wPeer: StandbyPeer<IGestureLeaseService>? = null
    private var gPeer: StandbyPeer<IManagedSessionBroker>? = null
    private var wSeen = false
    private var gSeen = false
    private var adoptedEvents: Events? = null

    /** Binding callbacks: pre-adoption they pin peers or discard, post-adoption they only forward loss. */
    val events: Events = object : Events {
        override fun watchdogConnected(watchdog: IGestureLeaseService) {
            offerPeer(isWatchdog = true, service = watchdog)
        }

        override fun managedConnected(broker: IManagedSessionBroker) {
            offerPeer(isWatchdog = false, service = broker)
        }

        override fun lost(member: Member, detail: String, cause: Throwable?) {
            val adopted = synchronized(this@GestureStandbyPrewarm) { adoptedEvents }
            if (adopted != null) {
                adopted.lost(member, detail, cause)
            } else {
                Log.d(TAG, "tag=$tag standby lost $member before adoption: $detail")
                close()
            }
        }
    }

    /** Standby-only bindings; created from [events] so every callback stays on this object. */
    val connection: Connection = connect(events)

    /**
     * Unlinks one standby death link quietly.
     *
     * @param binder Pinned peer binder.
     * @param death Pre-adoption recipient.
     * @param context Distinct W/G phase for the discard log.
     */
    private fun unlinkQuietly(binder: IBinder, death: IBinder.DeathRecipient, context: String) {
        runCatching { binder.unlinkToDeath(death, 0) }
            .onFailure { Log.w(TAG, "tag=$tag $context failed", it) }
    }

    /**
     * Links one peer's death and records it; a link completing after closure is removed again.
     *
     * @param isWatchdog Whether this peer is the W side; false means the G side.
     * @param service Connected interface whose Binder identity is pinned here.
     */
    private fun offerPeer(isWatchdog: Boolean, service: IInterface) {
        val side = if (isWatchdog) "W" else "G"
        var consumedPhase = false
        var consumedEvents: Events? = null
        var consumedDuplicate = false
        var shouldReturn = false
        var isDuplicate = false
        synchronized(this) {
            if (phase == Phase.CONSUMED) {
                if (if (isWatchdog) wSeen else gSeen) {
                    consumedDuplicate = true
                } else {
                    if (isWatchdog) wSeen = true else gSeen = true
                    consumedPhase = true
                    consumedEvents = adoptedEvents
                }
            } else if (phase == Phase.CREATED || phase == Phase.CLOSED) {
                shouldReturn = true
            } else if (if (isWatchdog) wSeen else gSeen) {
                isDuplicate = true
            } else {
                if (isWatchdog) wSeen = true else gSeen = true
            }
        }
        if (consumedDuplicate) {
            Log.d(TAG, "tag=$tag standby duplicate $side callback after adoption discarded")
            return
        }
        if (consumedPhase) {
            if (consumedEvents == null) return
            if (isWatchdog) consumedEvents.watchdogConnected(service as IGestureLeaseService)
            else consumedEvents.managedConnected(service as IManagedSessionBroker)
            return
        }
        if (shouldReturn) return
        if (isDuplicate) {
            close()
            return
        }
        val binder: IBinder? = try {
            service.asBinder()
        } catch (error: Exception) {
            Log.w(TAG, "tag=$tag standby peer Binder unavailable", error)
            close()
            return
        }
        if (binder == null || !binder.isBinderAlive) {
            Log.w(TAG, "tag=$tag standby peer Binder dead on arrival")
            close()
            return
        }
        val death = IBinder.DeathRecipient { close() }
        try {
            binder.linkToDeath(death, 0)
        } catch (error: Exception) {
            Log.w(TAG, "tag=$tag standby peer already dead", error)
            close()
            return
        }
        if (!binder.isBinderAlive) {
            unlinkQuietly(binder, death, "standby $side unlink after death")
            close()
            return
        }
        var forwardAfterAdopt: Events? = null
        var unlinkLate = false
        synchronized(this) {
            if (phase == Phase.CONSUMED) {
                forwardAfterAdopt = adoptedEvents
                if (forwardAfterAdopt == null) unlinkLate = true
            } else if (phase != Phase.BINDING) {
                unlinkLate = true
            } else {
                if (isWatchdog) {
                    wPeer = StandbyPeer(service as IGestureLeaseService, binder, death)
                } else {
                    gPeer = StandbyPeer(service as IManagedSessionBroker, binder, death)
                }
                if (wPeer != null && gPeer != null) phase = Phase.READY
            }
        }
        if (forwardAfterAdopt != null) {
            unlinkQuietly(binder, death, "standby $side unlink before forward")
            val forward: Events = forwardAfterAdopt
            if (isWatchdog) forward.watchdogConnected(service as IGestureLeaseService)
            else forward.managedConnected(service as IManagedSessionBroker)
            return
        }
        if (unlinkLate) {
            unlinkQuietly(binder, death, "standby $side late unlink")
        }
    }

    /** @return Current phase; CONSUMED and CLOSED never change again. */
    fun currentPhase(): Phase = synchronized(this) { phase }

    /** @return Whether both peers are connected and linked while still unarmed. */
    fun isReady(): Boolean = synchronized(this) { phase == Phase.READY && wPeer != null && gPeer != null }

    /**
     * Issues both standby binds exactly once unless the standby is already gone.
     * A bind that throws leaves only the members issued before it; the caller must discard this
     * standby so those registrations are removed.
     *
     * @param bindWatchdog Issues the W bind; runs only while this standby is still CREATED.
     * @param bindManaged Issues the G bind; runs only after the W bind was issued.
     * @return Whether both binds were issued.
     */
    fun issueBinds(bindWatchdog: () -> Unit, bindManaged: () -> Unit): Boolean {
        var removeWatchdogOnly = false
        var removeManagedOnly = false
        synchronized(this) {
            if (phase != Phase.CREATED) return false
            phase = Phase.BINDING
            bindWatchdog()
            if (phase == Phase.CLOSED) {
                removeWatchdogOnly = true
            } else {
                wBindIssued = true
            }
            if (removeWatchdogOnly) {
                // Fall through to outside-lock removal below.
            } else {
                bindManaged()
                if (phase == Phase.CLOSED) {
                    // Reentrant close already removed W; only the fresh G registration remains.
                    removeManagedOnly = true
                } else {
                    gBindIssued = true
                }
            }
            if (removeWatchdogOnly || removeManagedOnly) {
                // Exit synchronized block; removals run outside the monitor.
            } else {
                return true
            }
        }
        if (removeWatchdogOnly) {
            runCatching { connection.removeWatchdog() }
                .onFailure { Log.w(TAG, "tag=$tag standby W removal after reentrant close failed", it) }
            return false
        }
        if (removeManagedOnly) {
            runCatching { connection.unbindManaged() }
                .onFailure { Log.w(TAG, "tag=$tag standby G unbind after reentrant close failed", it) }
            return false
        }
        return false
    }

    /**
     * Hands this standby to an epoch, including while peers are still binding.
     *
     * @param epochEvents Adopting epoch's callbacks receiving already-connected peers and late arrivals.
     * @return The connected peers (null members arrive later), or null unless both binds were issued.
     */
    fun adopt(epochEvents: Events): AdoptedStandby? {
        val watchdog: StandbyPeer<IGestureLeaseService>?
        val broker: StandbyPeer<IManagedSessionBroker>?
        synchronized(this) {
            if ((phase != Phase.BINDING && phase != Phase.READY) || !wBindIssued || !gBindIssued) return null
            if (wPeer?.binder?.isBinderAlive == false || gPeer?.binder?.isBinderAlive == false) return null
            phase = Phase.CONSUMED
            adoptedEvents = epochEvents
            watchdog = wPeer
            broker = gPeer
            wPeer = null
            gPeer = null
        }
        watchdog?.let {
            unlinkQuietly(it.binder, it.death, "standby W unlink before adoption")
        }
        broker?.let {
            unlinkQuietly(it.binder, it.death, "standby G unlink before adoption")
        }
        return AdoptedStandby(connection, watchdog?.service, broker?.service)
    }

    /**
     * Discards this standby: unlinks its own death recipients and removes only the bindings that
     * were actually issued. Safe to call repeatedly; a consumed standby keeps its bindings for the
     * adopting epoch.
     */
    fun close() {
        val watchdog: StandbyPeer<IGestureLeaseService>?
        val broker: StandbyPeer<IManagedSessionBroker>?
        val removeWatchdog: Boolean
        val unbindManaged: Boolean
        synchronized(this) {
            if (phase == Phase.CLOSED || phase == Phase.CONSUMED) return
            phase = Phase.CLOSED
            watchdog = wPeer
            broker = gPeer
            wPeer = null
            gPeer = null
            adoptedEvents = null
            removeWatchdog = wBindIssued
            unbindManaged = gBindIssued
        }
        watchdog?.let {
            unlinkQuietly(it.binder, it.death, "standby W unlink on discard")
        }
        broker?.let {
            unlinkQuietly(it.binder, it.death, "standby G unlink on discard")
        }
        try {
            onDiscard(this)
        } catch (error: Exception) {
            Log.w(TAG, "tag=$tag standby onDiscard failed", error)
        }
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
