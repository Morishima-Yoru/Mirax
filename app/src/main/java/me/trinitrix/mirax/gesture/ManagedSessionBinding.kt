package me.trinitrix.mirax.gesture

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.IBinder
import me.trinitrix.mirax.gesture.internal.GestureProtectionController
import me.trinitrix.mirax.gesture.internal.GestureProtectionController.Events
import me.trinitrix.mirax.gesture.internal.GestureProtectionController.Member

/**
 * The one concrete AMS G adapter shared by both activation transports.
 *
 * Both the Shizuku watchdog path and the Helper-spawned watchdog path bind the same fixed
 * `:gesture_slot_a` / `:gesture_slot_b` broker, so the G side is transport-independent: it is an
 * ordinary `bindService` to a dedicated App-UID process, never a Shizuku user service.
 *
 * Each owner still gets its own instance, and therefore its own [ServiceConnection] and its own
 * [GestureProtectionController.Events] deliveries. Sharing this class therefore never merges two
 * epoch callbacks and never changes the exact unbind: only the duplicated callback plumbing moves.
 *
 * @param applicationContext Own normal H application context; the binding target is fixed per slot.
 * @param slot Epoch's dedicated broker slot, which selects the `:gesture_slot_a/b` component.
 * @param events Exact epoch callbacks receiving the connected broker or a typed loss.
 */
internal class ManagedSessionBinding(
    private val applicationContext: Context,
    private val slot: BrokerSlot,
    private val events: Events,
) {
    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
            if (binder == null) {
                events.lost(Member.MANAGED, "null connected Binder")
                return
            }
            try {
                val service = IManagedSessionBroker.Stub.asInterface(binder)
                    ?: error("No G interface")
                events.managedConnected(service)
            } catch (error: Exception) {
                events.lost(Member.MANAGED, "G interface conversion failed", error)
            }
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            events.lost(Member.MANAGED, "service disconnected")
        }

        override fun onBindingDied(name: ComponentName?) {
            events.lost(Member.MANAGED, "binding died")
        }

        override fun onNullBinding(name: ComponentName?) {
            events.lost(Member.MANAGED, "null binding")
        }
    }

    /** @throws IllegalStateException when AMS refuses the dedicated G binding. */
    fun bind() {
        val target = if (slot == BrokerSlot.A) ManagedSessionBrokerSlotA::class.java else ManagedSessionBrokerSlotB::class.java
        check(applicationContext.bindService(Intent(applicationContext, target),
            connection, Context.BIND_AUTO_CREATE)) { "AMS refused dedicated G binding" }
    }

    /** Unbinds exactly the [ServiceConnection] this instance created. */
    fun unbind() {
        applicationContext.unbindService(connection)
    }
}
