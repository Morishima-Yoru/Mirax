package me.trinitrix.mirax.gesture

import android.app.servertransaction.WindowStateResizeItem
import android.app.servertransaction.WindowStateTransactionItem
import android.os.IBinder
import android.view.IWindow
import android.view.InsetsSourceControl
import android.view.WindowRelayoutResult
import com.google.common.truth.Truth.assertThat
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Modifier
import java.lang.reflect.Proxy
import org.junit.Assert.assertThrows
import org.junit.Test

/** Conditional synthetic payload coverage only; no native producer, leak, Parcel or execution claim. */
class ManagedWindowResizePayloadTest {
    private val windowField = WindowStateTransactionItem::class.java.getDeclaredField("mWindow")
    private val layoutField = WindowStateResizeItem::class.java.getDeclaredField("mLayout")
    private val controlsField = WindowRelayoutResult::class.java.getDeclaredField("activeControls")
    private val release = InsetsSourceControl.Array::class.java.getDeclaredMethod("release")
    private val own = binder()
    private val foreign = binder()
    private val ownership = ManagedWindowControlOwnership<IBinder>().apply { check(pin(own)) }

    /** @return The real product accessor over the exact independent fixture fields. */
    private fun payload(): ManagedWindowControls.ResizePayload = ManagedWindowControls.ResizePayload(windowField, release)

    /** @return Explicitly supplied synthetic payload, not an emulation of a platform sender/constructor. */
    private fun item(root: IBinder, controls: InsetsSourceControl.Array?): WindowStateResizeItem =
        WindowStateResizeItem(Window(root), WindowRelayoutResult().apply { activeControls = controls })

    /** Typed IWindow identity without creating a native Binder. */
    private class Window(private val root: IBinder) : IWindow {
        override fun asBinder(): IBinder = root
    }

    /** Correct types/modifiers on foreign owners must still fail the fixed-framework-owner fence. */
    private class ForeignFields(private val mWindow: IWindow? = null, private val mLayout: WindowRelayoutResult? = null) {
        @JvmField
        var activeControls: InsetsSourceControl.Array? = null
    }

    /** An unrecognized item class must not gain nested-payload access through inheritance. */
    private class ForeignResizeItem(window: IWindow) : WindowStateResizeItem(window, null)

    /** An unrecognized Array subclass must not be released as the exact admitted payload. */
    private class ForeignArray : InsetsSourceControl.Array()

    @Test
    fun compactPayloadRequiresAllExactOwnersTypesAndModifiers() {
        assertThat(windowField.modifiers).isEqualTo(Modifier.PRIVATE or Modifier.FINAL)
        assertThat(layoutField.modifiers).isEqualTo(Modifier.PRIVATE or Modifier.FINAL)
        assertThat(controlsField.modifiers).isEqualTo(Modifier.PUBLIC)
        ManagedWindowControls.validateResizeFields(windowField, layoutField, controlsField)
        assertThat(payload().itemType).isSameInstanceAs(WindowStateResizeItem::class.java)
        assertThrows(IllegalArgumentException::class.java) {
            ManagedWindowControls.validateResizeFields(ForeignFields::class.java.getDeclaredField("mWindow"), layoutField, controlsField)
        }
        assertThrows(IllegalArgumentException::class.java) {
            ManagedWindowControls.validateResizeFields(windowField, ForeignFields::class.java.getDeclaredField("mLayout"), controlsField)
        }
        assertThrows(IllegalArgumentException::class.java) {
            ManagedWindowControls.validateResizeFields(windowField, layoutField, ForeignFields::class.java.getDeclaredField("activeControls"))
        }
        assertThrows(IllegalArgumentException::class.java) {
            ManagedWindowControls.ResizePayload(ForeignFields::class.java.getDeclaredField("mWindow"), release)
        }
        assertThrows(IllegalStateException::class.java) {
            ManagedWindowControls.ResizePayload(windowField, String::class.java.getDeclaredMethod("toString"))
        }
    }

    @Test
    fun compactModifiersRejectMutableMixedStaticVolatileAndFinalArrayFields() {
        val immutable = Modifier.PRIVATE or Modifier.FINAL
        assertThat(ManagedWindowControls.acceptsResizeFieldModifiers(immutable, immutable, Modifier.PUBLIC)).isTrue()
        listOf(Modifier.PRIVATE, Modifier.PUBLIC or Modifier.FINAL,
            immutable or Modifier.STATIC, immutable or Modifier.VOLATILE).forEach { invalid ->
            assertThat(ManagedWindowControls.acceptsResizeFieldModifiers(invalid, immutable, Modifier.PUBLIC)).isFalse()
            assertThat(ManagedWindowControls.acceptsResizeFieldModifiers(immutable, invalid, Modifier.PUBLIC)).isFalse()
        }
        listOf(Modifier.PRIVATE, Modifier.PUBLIC or Modifier.FINAL, Modifier.PUBLIC or Modifier.STATIC,
            Modifier.PUBLIC or Modifier.VOLATILE).forEach { invalid ->
            assertThat(ManagedWindowControls.acceptsResizeFieldModifiers(immutable, immutable, invalid)).isFalse()
        }
    }

    @Test
    fun nullableResizeControlsAreAnOwnedNoOpWhileForeignLayoutIsNeverRead() {
        val accessor = payload()
        assertThat(accessor.releaseAfterDispatch(item(own, null), ownership)).isTrue()
        // A nested read here would throw: foreign ownership must be rejected before reading mLayout.
        assertThat(accessor.releaseAfterDispatch(WindowStateResizeItem(Window(foreign), null), ownership)).isFalse()
        assertThat(accessor.releaseAfterDispatch(ForeignResizeItem(Window(own)), ownership)).isFalse()
        assertThat(accessor.releaseAfterDispatch<WindowStateResizeItem?>(null, ownership)).isFalse()
        val unpinned = ManagedWindowControlOwnership<IBinder>()
        assertThat(accessor.releaseAfterDispatch(WindowStateResizeItem(Window(own), null), unpinned)).isFalse()
    }

    @Test
    fun nonnullOwnCopyReleasesWithoutTouchingForeignOrSeparatelyOwnedHostCopy() {
        val accessor = payload()
        val ownCopy = InsetsSourceControl.Array()
        val foreignCopy = InsetsSourceControl.Array()
        val hostCopy = InsetsSourceControl.Array()
        assertThat(accessor.releaseAfterDispatch(item(foreign, foreignCopy), ownership)).isFalse()
        assertThat(accessor.releaseAfterDispatch(item(own, ownCopy), ownership)).isTrue()
        assertThat(ownCopy.releaseCount).isEqualTo(1)
        assertThat(foreignCopy.releaseCount).isEqualTo(0)
        assertThat(hostCopy.releaseCount).isEqualTo(0)
    }

    @Test
    fun exceptionalDispatchAndLateCloseRetainOnlyTheSameOwnRoot() {
        val accessor = payload()
        val exceptionalCopy = InsetsSourceControl.Array()
        val dispatchFailure = IllegalStateException("original dispatch failure")
        val caught = assertThrows(IllegalStateException::class.java) {
            try {
                throw dispatchFailure
            } finally {
                accessor.releaseAfterDispatch(item(own, exceptionalCopy), ownership)
            }
        }
        assertThat(caught).isSameInstanceAs(dispatchFailure)
        assertThat(exceptionalCopy.releaseCount).isEqualTo(1)
        ownership.close()
        val lateCopy = InsetsSourceControl.Array()
        val foreignCopy = InsetsSourceControl.Array()
        assertThat(accessor.releaseAfterDispatch(item(own, lateCopy), ownership)).isTrue()
        assertThat(accessor.releaseAfterDispatch(item(foreign, foreignCopy), ownership)).isFalse()
        assertThat(ownership.pin(foreign)).isFalse()
        assertThat(lateCopy.releaseCount).isEqualTo(1)
        assertThat(foreignCopy.releaseCount).isEqualTo(0)
    }

    @Test
    fun malformedOwnPayloadAndReleaseFailureKeepTheirCauseWithoutReleasingForeignData() {
        val accessor = payload()
        val unknown = ForeignArray()
        assertThrows(IllegalArgumentException::class.java) {
            accessor.releaseAfterDispatch(WindowStateResizeItem(Window(own), null), ownership)
        }
        assertThrows(IllegalStateException::class.java) { accessor.releaseAfterDispatch(item(own, unknown), ownership) }
        assertThat(unknown.releaseCount).isEqualTo(0)
        val cause = IllegalStateException("original array release failure")
        val failing = InsetsSourceControl.Array().apply { releaseFailure = cause }
        val error = assertThrows(InvocationTargetException::class.java) { accessor.releaseAfterDispatch(item(own, failing), ownership) }
        assertThat(error.cause).isSameInstanceAs(cause)
        assertThat(failing.releaseCount).isEqualTo(0)
        assertThat(accessor.releaseAfterDispatch(item(foreign, failing), ownership)).isFalse()
    }

    companion object {
        /** @return A plain reference identity; this fixture never creates native Binder state. */
        private fun binder(): IBinder = Proxy.newProxyInstance(IBinder::class.java.classLoader, arrayOf(IBinder::class.java)) { proxy, method, arguments ->
            when (method.name) {
                "equals" -> proxy === arguments?.getOrNull(0)
                "hashCode" -> System.identityHashCode(proxy)
                "toString" -> "ResizePayloadBinder"
                else -> null
            }
        } as IBinder
    }
}
