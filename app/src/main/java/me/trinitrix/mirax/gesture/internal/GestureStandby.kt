package me.trinitrix.mirax.gesture.internal

import android.util.Log
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import me.trinitrix.mirax.gesture.BrokerSlot
import me.trinitrix.mirax.gesture.internal.GestureProtectionController.Bindings
import me.trinitrix.mirax.gesture.internal.GestureProtectionController.Events

/**
 * Owns one unarmed standby pair and the per-slot death ledger, not the adopting epoch's bindings.
 *
 * @param bindings The existing boundary for scheduling and binding the unarmed pair.
 * @param activationState Source of the exact current epoch and latest slot assignment.
 * @param instanceTag Controller identity shared by its live and standby tags.
 */
internal class GestureStandby(
    private val bindings: Bindings,
    private val activationState: GestureActivationState,
    private val instanceTag: String,
) {
    private val standbySequence = AtomicLong(0L)
    private val standby = AtomicReference<GestureStandbyPrewarm?>(null)
    private val standbyDiscardGeneration = AtomicLong(0L)
    // Each value is the last epoch proven dead on that slot.
    private val slotRetirement = ReentrantLock()
    private val slotRetiredEpoch = mutableMapOf<BrokerSlot, Long>()

    /** Discards exactly the one unarmed standby pair, if any. Never touches the live epoch. */
    fun discard() {
        standbyDiscardGeneration.incrementAndGet()
        standby.getAndSet(null)?.close()
    }

    /**
     * Records retirement of the epoch's managed slot. The proof may arrive after attach, so any
     * attached live epoch whose standby is still missing is reconsidered here.
     *
     * @param epochNumber Terminal epoch whose managed retirement is proven.
     */
    fun onRetirementProven(epochNumber: Long) {
        val slot = BrokerSlot.forEpoch(epochNumber)
        slotRetirement.withLock {
            slotRetiredEpoch[slot] = maxOf(slotRetiredEpoch[slot] ?: 0L, epochNumber)
        }
        val currentNumber = activationState.currentEpochNumber
        if (currentNumber != null && activationState.isLiveAndAttached(currentNumber)) onAttached(currentNumber)
    }

    /**
     * @param slot Fixed slot proposed for the standby pair.
     * @return Whether no live armed process can conflict with a standby on the slot. The opposite
     * slot's latest owner is always an older epoch, so only its death proof admits the standby.
     */
    private fun slotAdmitsStandby(slot: BrokerSlot): Boolean {
        val previousOwner = activationState.lastEpoch.let { current ->
            var candidate = current
            while (candidate > 0L) {
                val candidateSlot = BrokerSlot.forEpoch(candidate)
                if (candidateSlot == slot) break
                candidate--
            }
            candidate
        }
        if (previousOwner <= 0L) return true
        return slotRetirement.withLock { slotRetiredEpoch[slot] ?: 0L } >= previousOwner
    }

    /**
     * Binds exactly one standby pair for the opposite fixed slot once this epoch is attached.
     * The standby is bound and death-linked only; it never arms, renews, opens, pairs, or registers.
     * If the opposite slot's previous death proof has not arrived yet, the standby stays unrequested
     * and the proof handler retries it.
     *
     * @param epochNumber Live attached epoch whose opposite slot should host the standby.
     */
    fun onAttached(epochNumber: Long) {
        if (!bindings.standbySupported) return
        if (!activationState.isLiveAndAttached(epochNumber)) return
        if (standby.get() != null) return
        val slot = BrokerSlot.forEpoch(epochNumber).opposite()
        if (!slotAdmitsStandby(slot)) return
        if (!activationState.tryReserveStandby(epochNumber)) return
        val tag = "mirax-gesture-$instanceTag-standby-${standbySequence.incrementAndGet()}"
        val discardGen = standbyDiscardGeneration.get()
        val task = Runnable {
            // Controls can preserve queued prewarm after this exact epoch stops.
            if (standbyDiscardGeneration.get() != discardGen || activationState.currentEpochNumber != epochNumber ||
                standby.get() != null
            ) return@Runnable
            val created = try {
                GestureStandbyPrewarm(tag, slot, onDiscard = { standby.compareAndSet(it, null) }) { events ->
                    bindings.connection(tag, slot, events)
                }
            } catch (error: Throwable) {
                Log.d(GESTURE_PROTECTION_TAG, "epoch=$epochNumber standby connection unavailable", error)
                return@Runnable
            }
            if (!standby.compareAndSet(null, created)) {
                created.close()
                return@Runnable
            }
            if (standbyDiscardGeneration.get() != discardGen || activationState.currentEpochNumber != epochNumber) {
                if (standby.compareAndSet(created, null)) created.close()
                return@Runnable
            }
            try {
                val bound = created.issueBinds(
                    bindWatchdog = { created.connection.bindWatchdog() },
                    bindManaged = { created.connection.bindManaged() },
                )
                if (!bound) {
                    if (standby.compareAndSet(created, null)) created.close()
                    return@Runnable
                }
            } catch (error: Throwable) {
                Log.d(GESTURE_PROTECTION_TAG, "epoch=$epochNumber standby bind failed", error)
                if (standby.compareAndSet(created, null)) created.close()
                return@Runnable
            }
            if (standbyDiscardGeneration.get() != discardGen) {
                if (standby.compareAndSet(created, null)) created.close()
                return@Runnable
            }
            Log.d(GESTURE_PROTECTION_TAG, "epoch=$epochNumber standby bound slot=$slot tag=$tag")
        }
        try {
            if (!bindings.execute(task)) {
                Log.d(GESTURE_PROTECTION_TAG, "epoch=$epochNumber standby IO rejected; live epoch undisturbed")
            }
        } catch (error: Throwable) {
            Log.d(GESTURE_PROTECTION_TAG, "epoch=$epochNumber standby IO dispatch failed; live epoch undisturbed", error)
        }
    }

    /**
     * Hands the surviving standby to a new epoch, including while it is still binding.
     *
     * @param slot Adopting epoch's dedicated slot; a standby on the other slot is kept.
     * @param epochEvents Adopting epoch's callbacks receiving already-connected and late peers.
     * @return Exact connection and any connected peers, or null for a single cold bind.
     */
    fun take(slot: BrokerSlot, epochEvents: Events): GestureStandbyPrewarm.AdoptedStandby? {
        val created = standby.get() ?: return null
        if (created.slot != slot) return null
        // Claim the slot before detaching the peers; only a lost claim can fall back here.
        if (!standby.compareAndSet(created, null)) return null
        val adopted = created.adopt(epochEvents)
        if (adopted == null) created.close()
        return adopted
    }
}
