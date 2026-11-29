package me.trinitrix.mirax.gesture

import com.google.common.truth.Truth.assertThat
import me.trinitrix.mirax.gesture.PerRootSessionFacade.SessionMethod
import org.junit.Test

/** Sender policy only; typed catalogue/Stub binding are exercised separately, not native Binder. */
class CanonicalWindowRelayPolicyTest {
    private val appUid = 10_123
    private val managedPid = 300
    private val resizeCode = 21
    private val controlsCode = 37
    private val otherCode = 51
    private val callbacks = GesturePlatformContract.Callbacks(mapOf(
        resizeCode to SessionMethod("resized", "void", listOf("android.window.ClientWindowFrames", "boolean",
            "android.util.MergedConfiguration", "android.view.InsetsState", "boolean", "boolean", "int", "int",
            "boolean", "android.window.ActivityWindowInfo"), ownerName = "android.view.IWindow"),
        controlsCode to SessionMethod("insetsControlChanged", "void", listOf("android.view.InsetsState",
            "android.view.InsetsSourceControl\$Array"), ownerName = "android.view.IWindow"),
        otherCode to SessionMethod("moved", "void", listOf("int", "int"), ownerName = "android.view.IWindow"),
    ), setOf(resizeCode, controlsCode))

    @Test
    fun systemMaySendOnlyActualTypedCatalogueCodesWithOnewayFlag() {
        callbacks.methods.keys.forEach { code ->
            listOf(0, 100, -1).forEach { pid ->
                assertThat(CanonicalWindowRelay.permitsCallback(callbacks, 1000, pid, code, 1, appUid, managedPid, false, true)).isTrue()
            }
            assertThat(CanonicalWindowRelay.permitsCallback(callbacks, 1000, 0, code, 0, appUid, managedPid, true, true)).isFalse()
        }
        listOf(-1, 0, 1, 2, 3, 16, 17, 100).forEach { unknown ->
            assertThat(CanonicalWindowRelay.permitsCallback(callbacks, 1000, 0, unknown, 1, appUid, managedPid, true, true)).isFalse()
        }
    }

    @Test
    fun observedAppRouteRequiresPairingAndOnlyTheTwoNamedCallbacks() {
        listOf(resizeCode, controlsCode).forEach { code ->
            listOf(0, managedPid).forEach { pid ->
                // PID0 is unavailable; acceptance still relies on paired state and the whole trusted App UID.
                assertThat(CanonicalWindowRelay.permitsCallback(callbacks, appUid, pid, code, 1, appUid, managedPid, true, true)).isTrue()
            }
            listOf(-1, managedPid + 1).forEach { pid ->
                assertThat(CanonicalWindowRelay.permitsCallback(callbacks, appUid, pid, code, 1, appUid, managedPid, true, true)).isFalse()
            }
            assertThat(CanonicalWindowRelay.permitsCallback(callbacks, appUid, 0, code, 1, appUid, managedPid, false, true)).isFalse()
            assertThat(CanonicalWindowRelay.permitsCallback(callbacks, appUid, managedPid, code, 0, appUid, managedPid, true, true)).isFalse()
            assertThat(CanonicalWindowRelay.permitsCallback(callbacks, appUid, 0, code, 1, appUid, 0, true, true)).isFalse()
        }
        assertThat(CanonicalWindowRelay.permitsCallback(callbacks, appUid, managedPid, otherCode, 1, appUid, managedPid, true, true)).isFalse()
    }

    @Test
    fun mixedSenderPolicyAllowsResizedButRejectsInsetsControlChangedFromSameG() {
        val mixed = callbacks.copy(managedCodes = setOf(resizeCode))
        fun permits(code: Int): Boolean = CanonicalWindowRelay.permitsCallback(
            mixed, appUid, managedPid, code, android.os.IBinder.FLAG_ONEWAY, appUid, managedPid,
            isPaired = true, isLive = true,
        )

        assertThat(permits(resizeCode)).isTrue()
        assertThat(permits(controlsCode)).isFalse()
    }

    @Test
    fun directContractNeverAuthorizesAppUidAndPrivilegeDoesNotBypassSenderRules() {
        val direct = callbacks.copy(managedCodes = emptySet())
        listOf(resizeCode, controlsCode).forEach { code ->
            listOf(0, managedPid).forEach { pid ->
                assertThat(CanonicalWindowRelay.permitsCallback(direct, appUid, pid, code, 1, appUid, managedPid, true, true)).isFalse()
            }
            listOf(0, 2000, appUid + 1).forEach { uid ->
                assertThat(CanonicalWindowRelay.permitsCallback(callbacks, uid, 0, code, 1, appUid, managedPid, true, true)).isFalse()
            }
        }
    }

    @Test
    fun compactResizeRetainsOnlyThePairedObservedManagedDeliveryBoundary() {
        val method = PinnedCompactWindowCallbacks::class.java.declaredMethods.single { it.name == "resized" }
        val code = GesturePlatformContract.transactionCode(PinnedCompactWindowCallbacks.Stub::class.java,
            PinnedCompactWindowCallbacks::class.java, method.name)
        val actual = callbacks.copy(
            methods = callbacks.methods - resizeCode + (code to GesturePlatformContract.shape(method).copy(ownerName = "android.view.IWindow")),
            managedCodes = callbacks.managedCodes - resizeCode + code,
        )
        listOf(0, managedPid).forEach { pid ->
            assertThat(CanonicalWindowRelay.permitsCallback(actual, appUid, pid, code, 1, appUid, managedPid, true, true)).isTrue()
            assertThat(CanonicalWindowRelay.permitsCallback(actual, appUid, pid, code, 1, appUid, managedPid, false, true)).isFalse()
            assertThat(CanonicalWindowRelay.permitsCallback(actual, appUid, pid, code, 1, appUid, managedPid, true, false)).isFalse()
            assertThat(CanonicalWindowRelay.permitsCallback(actual.copy(managedCodes = emptySet()),
                appUid, pid, code, 1, appUid, managedPid, true, true)).isFalse()
        }
        assertThat(CanonicalWindowRelay.permitsCallback(actual, 1000, 0, code, 1, appUid, managedPid, false, true)).isTrue()
        assertThat(CanonicalWindowRelay.permitsCallback(actual, appUid, managedPid + 1, code, 1, appUid, managedPid, true, true)).isFalse()
    }

    @Test
    fun actualOpaqueNotificationIsSystemOnlyOnewayAndLiveEvenWhenAppIsPaired() {
        val method = PinnedCompactWindowCallbacks::class.java.getDeclaredMethod("windowFocusInTaskChanged", java.lang.Boolean.TYPE)
        val code = GesturePlatformContract.transactionCode(PinnedCompactWindowCallbacks.Stub::class.java,
            PinnedCompactWindowCallbacks::class.java, method.name)
        val actual = callbacks.copy(methods = callbacks.methods +
            (code to GesturePlatformContract.shape(method).copy(ownerName = "android.view.IWindow")))
        assertThat(actual.managedCodes).doesNotContain(code)
        assertThat(CanonicalWindowRelay.permitsCallback(actual, 1000, 0, code, 1, appUid, managedPid, false, true)).isTrue()
        assertThat(CanonicalWindowRelay.permitsCallback(actual, 1000, 0, code, 0x101, appUid, managedPid, true, true)).isTrue()
        assertThat(CanonicalWindowRelay.permitsCallback(actual, 1000, 0, code, 0, appUid, managedPid, true, true)).isFalse()
        assertThat(CanonicalWindowRelay.permitsCallback(actual, 1000, 0, code, 1, appUid, managedPid, true, false)).isFalse()
        listOf(appUid, 0, 2000, appUid + 1).forEach { uid ->
            listOf(0, managedPid, -1).forEach { pid ->
                assertThat(CanonicalWindowRelay.permitsCallback(actual, uid, pid, code, 1, appUid, managedPid, true, true)).isFalse()
            }
        }
    }

    @Test
    fun terminalDeliveryDropsBothTypedManagedAndSystemCallbacks() {
        callbacks.methods.keys.forEach { code ->
            assertThat(CanonicalWindowRelay.permitsCallback(callbacks, 1000, 0, code, 1, appUid, managedPid, true, false)).isFalse()
            assertThat(CanonicalWindowRelay.permitsCallback(callbacks, appUid, managedPid, code, 1, appUid, managedPid, true, false)).isFalse()
        }
    }

    @Test
    fun descriptorChecksRetainSynchronousAndUnavailablePidBoundaries() {
        assertThat(CanonicalWindowRelay.permitsDescriptorQuery(1000, 0, 0, appUid, managedPid)).isTrue()
        assertThat(CanonicalWindowRelay.permitsDescriptorQuery(appUid, managedPid, 0, appUid, managedPid)).isTrue()
        assertThat(CanonicalWindowRelay.permitsDescriptorQuery(appUid, 0, 1, appUid, managedPid)).isTrue()
        assertThat(CanonicalWindowRelay.permitsDescriptorQuery(appUid, managedPid + 1, 1, appUid, managedPid)).isFalse()
        assertThat(CanonicalWindowRelay.permitsDescriptorQuery(appUid, 0, 0, appUid, managedPid)).isFalse()
        assertThat(CanonicalWindowRelay.permitsDescriptorQuery(2000, 0, 0, appUid, managedPid)).isFalse()
    }
}
