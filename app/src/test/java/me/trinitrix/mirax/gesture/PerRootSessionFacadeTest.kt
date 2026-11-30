package me.trinitrix.mirax.gesture

import android.graphics.Rect
import android.graphics.Region
import android.os.IBinder
import android.view.Api35WindowSessionDeclarations
import android.view.Aosp36WindowSessionDeclarations
import android.view.CapturedInsetsDeclarations
import android.os.IInterface
import android.view.ForeignIWindow
import android.view.IWindow
import android.view.IWindowSession
import android.view.InputChannel
import android.view.Qpr1WindowSessionDeclarations
import android.view.Qpr2WindowSessionDeclarations
import android.view.QprWindowSessionDeclarations
import android.view.Sdk34WindowSessionDeclarations
import android.view.WindowManager
import android.view.WindowRelayoutResult
import com.google.common.truth.Truth.assertThat
import java.lang.reflect.InvocationHandler
import java.lang.reflect.Proxy
import java.lang.reflect.Modifier
import me.trinitrix.mirax.gesture.PerRootSessionFacade.SessionMethod
import org.junit.Assert.assertThrows
import org.junit.Test

/** Typed declaration/dispatch regressions; JVM fixtures do not prove actual platform or Binder transport. */
class PerRootSessionFacadeTest {
    private val clientBinder = binder()
    private val relayBinder = binder()
    private val client = window(clientBinder)
    private val relay = window(relayBinder)
    private val fixed = SessionTarget()
    private val gate = SessionTarget()
    private val sessionContract = GesturePlatformContract.resolveSession()

    /** Source fixture labels only; production selects operations, never SDK profiles. */
    private enum class SourceFixture { SDK_34, SDK_35, SDK_36_BASELINE, SDK_36_QPR1, SDK_36_QPR2, CAPTURED_SIX }

    /** Typed observations at the inferred JVM reflection boundary. */
    private class SessionTarget(val binder: IBinder? = binder()) {
        var binderCalls = 0
        var calls = 0
        var methodName: String? = null
        var window: IInterface? = null
        var token: IBinder? = null
        var attrs: WindowManager.LayoutParams? = null
        var received: List<*> = emptyList<Nothing>()
        var failure: IllegalStateException? = null
        val session = Proxy.newProxyInstance(
            IWindowSession::class.java.classLoader,
            arrayOf(IWindowSession::class.java),
            InvocationHandler { _, method, arguments ->
                if (method.name == "asBinder") {
                    binderCalls++
                    binder
                } else {
                    failure?.let { throw it }
                    calls++
                    received = arguments?.toList() ?: emptyList<Nothing>()
                    methodName = method.name
                    window = arguments?.firstOrNull() as? IInterface
                    token = arguments?.firstOrNull() as? IBinder
                    attrs = arguments?.getOrNull(1) as? WindowManager.LayoutParams
                    when (method.returnType) {
                        Integer.TYPE -> 27
                        java.lang.Boolean.TYPE -> true
                        else -> null
                    }
                }
            },
        ) as IWindowSession
    }

    /** @return Independent declaration aliases as AIDL shapes, not foreign runtime Method admission. */
    private fun declarations(type: Class<*>): List<SessionMethod> = type.methods
        .filterNot { it.declaringClass == IInterface::class.java }.map { method ->
            SessionMethod(method.name, method.returnType.name, method.parameterTypes.map { it.name })
        }

    /** @return Source-pinned fixtures, never generated from the production expected catalogue. */
    private fun profile(source: SourceFixture): List<SessionMethod> = when (source) {
        SourceFixture.SDK_34 -> declarations(Sdk34WindowSessionDeclarations::class.java)
        SourceFixture.SDK_35 -> declarations(Api35WindowSessionDeclarations::class.java)
        SourceFixture.SDK_36_BASELINE -> declarations(Aosp36WindowSessionDeclarations::class.java)
        SourceFixture.SDK_36_QPR1 -> declarations(Qpr1WindowSessionDeclarations::class.java)
        SourceFixture.SDK_36_QPR2 -> declarations(Qpr2WindowSessionDeclarations::class.java)
        SourceFixture.CAPTURED_SIX -> declarations(Qpr2WindowSessionDeclarations::class.java)
            .filterNot { it.name == "setInsets" } + declarations(CapturedInsetsDeclarations::class.java)
    }

    /** @return Source-proven item metadata for each independent fixture, not a production selector. */
    private fun observedWindowModifiers(source: SourceFixture): Int? = when (source) {
        SourceFixture.SDK_34 -> null
        SourceFixture.SDK_35 -> Modifier.PRIVATE
        else -> Modifier.PRIVATE or Modifier.FINAL
    }

    /** @return Bound dispatch fixture; SDK metadata cannot change this already resolved contract. */
    private fun facade(sdk: Int): IWindowSession {
        require(GestureSessionProcess.supportsSdk(sdk))
        return PerRootSessionFacade.create(sessionContract, fixed.session, gate.session, client, relay) as IWindowSession
    }

    @Test
    fun selectsIndependentAospAndCapturedOperationsWithoutSdkProfiles() {
        SourceFixture.entries.forEach { source ->
            val methods = GesturePlatformContract.selectSessionMethods(profile(source))
            assertThat(methods).isNotEmpty()
            GesturePlatformContract.validateTraversalOperations(methods, observedWindowModifiers(source))
        }
        listOf(34, 35, 36, 37).forEach { sdk ->
            facade(sdk).clearTouchableRegion(client)
            assertThat(fixed.window).isSameInstanceAs(relay)
        }
        assertThrows(IllegalArgumentException::class.java) { GesturePlatformContract.resolve(33) }
        val api35 = GesturePlatformContract.selectSessionMethods(profile(SourceFixture.SDK_35))
        assertThat(api35.map { it.name }).containsAtLeast("relayout", "relayoutLegacy", "relayoutAsync", "performHapticFeedback",
            "performHapticFeedbackAsync", "pokeDrawLock", "reportDecorViewGestureInterceptionChanged")
        assertThat(api35.single { it.name == "performHapticFeedback" }.parameterTypes)
            .containsExactly("int", "boolean", "boolean").inOrder()
        assertThat(api35.single { it.name == "updateRequestedVisibleTypes" }.parameterTypes)
            .containsExactly("android.view.IWindow", "int").inOrder()
        assertThat(api35.map { it.name }).containsNoneOf("updateAnimatingTypes", "notifyImeWindowVisibilityChangedFromClient")
    }

    @Test
    fun sourceRequiredHistoricalTraversalOperationsCannotDisappearBeforeAllocation() {
        SourceFixture.entries.forEach { source ->
            val actual = profile(source)
            val required = when (source) {
                SourceFixture.SDK_34 -> setOf("performHapticFeedback", "performHapticFeedbackAsync", "updatePointerIcon",
                    "wallpaperOffsetsComplete", "wallpaperCommandComplete")
                SourceFixture.SDK_35 -> setOf("relayoutLegacy", "performHapticFeedback", "performHapticFeedbackAsync",
                    "reportDecorViewGestureInterceptionChanged", "moveFocusToAdjacentWindow",
                    "wallpaperOffsetsComplete", "wallpaperCommandComplete")
                else -> setOf("updateAnimatingTypes", "notifyImeWindowVisibilityChangedFromClient",
                    "reportDecorViewGestureInterceptionChanged", "moveFocusToAdjacentWindow")
            }
            required.forEach { name ->
                assertThrows(IllegalArgumentException::class.java) {
                    val selected = GesturePlatformContract.selectSessionMethods(actual.filterNot { it.name == name })
                    GesturePlatformContract.validateTraversalOperations(selected, observedWindowModifiers(source))
                }
            }
        }
        assertThat(fixed.calls + gate.calls).isEqualTo(0)
    }

    @Test
    fun qpr1HasExactlyFourPinnedStandardChangesAndPreservesRootRoles() {
        val baseline = GesturePlatformContract.selectSessionMethods(profile(SourceFixture.SDK_36_BASELINE)).associateBy { it.name }
        val qpr = GesturePlatformContract.selectSessionMethods(profile(SourceFixture.SDK_36_QPR1)).associateBy { it.name }
        assertThat(qpr.keys).containsExactlyElementsIn(baseline.keys)
        assertThat(qpr.keys.filter { qpr[it] != baseline[it] }).containsExactly(
            "addToDisplayAsUser", "cancelDraw", "relayout", "onRectangleOnScreenRequested",
        )
        declarations(QprWindowSessionDeclarations::class.java).forEach { actual ->
            val expected = requireNotNull(qpr[actual.name])
            assertThat(actual.returnType).isEqualTo(expected.returnType)
            assertThat(actual.parameterTypes).isEqualTo(expected.parameterTypes)
        }
        assertThat(qpr.getValue("addToDisplayAsUser").parameterTypes).hasSize(8)
        assertThat(qpr.getValue("relayout").parameterTypes.last()).isEqualTo("android.view.SurfaceControl")
        assertThat(qpr.getValue("onRectangleOnScreenRequested").returnType).isEqualTo("void")
        assertThat(qpr.getValue("onRectangleOnScreenRequested").rootTokenIndices).containsExactly(0)
        assertThat(qpr.getValue("cancelDragAndDrop").rootTokenIndices).isEmpty()
    }

    @Test
    fun qpr2DoesNotRequireRemovedHistoricalWallpaperCompletions() {
        val removed = setOf("wallpaperOffsetsComplete", "wallpaperCommandComplete")
        val qpr1 = GesturePlatformContract.selectSessionMethods(profile(SourceFixture.SDK_36_QPR1))
        val qpr2 = GesturePlatformContract.selectSessionMethods(profile(SourceFixture.SDK_36_QPR2))
        assertThat(qpr1.filterNot { it.name in removed }).containsExactlyElementsIn(qpr2)
        assertThat(qpr2.filter { it.name in removed }).isEmpty()
        assertThat(qpr1.filter { it.name in removed }).hasSize(2)
    }

    @Test
    fun startupRejectsPartialMalformedAndOverloadedHistoricalOperations() {
        val removed = setOf("wallpaperOffsetsComplete", "wallpaperCommandComplete")
        val qpr1 = profile(SourceFixture.SDK_36_QPR1)
        val qpr2 = profile(SourceFixture.SDK_36_QPR2)
        qpr1.filter { it.name in removed }.forEach { callback ->
            assertThrows(IllegalArgumentException::class.java) { GesturePlatformContract.selectSessionMethods(qpr2 + callback) }
            val malformed = callback.copy(parameterTypes = callback.parameterTypes + "android.graphics.Rect")
            assertThrows(IllegalStateException::class.java) {
                GesturePlatformContract.selectSessionMethods(qpr1.filterNot { it.name == callback.name } + malformed)
            }
            assertThrows(IllegalArgumentException::class.java) { GesturePlatformContract.selectSessionMethods(qpr1 + callback) }
        }
    }

    @Test
    fun startupRequiresEveryNonHistoricalOperationBeforeAnyDispatch() {
        val required = setOf("addToDisplayAsUser", "remove", "relayout", "relayoutAsync", "setInsets", "outOfMemory",
            "finishDrawing", "clearTouchableRegion", "cancelDraw", "reportSystemGestureExclusionChanged",
            "reportKeepClearAreasChanged", "dragRecipientEntered", "dragRecipientExited", "reportDropResult",
            "cancelDragAndDrop", "pokeDrawLock", "onRectangleOnScreenRequested", "getWindowId",
            "setOnBackInvokedCallbackInfo", "updateTapExcludeRegion", "updateRequestedVisibleTypes")
        SourceFixture.entries.forEach { source ->
            val actual = profile(source)
            required.forEach { name ->
                assertThrows(IllegalArgumentException::class.java) {
                    GesturePlatformContract.selectSessionMethods(actual.filterNot { it.name == name })
                }
            }
        }
        assertThat(fixed.calls + gate.calls).isEqualTo(0)
    }

    @Test
    fun startupAdmitsOnlyExactFiveOrSixGeometryAndRejectsExtraBinderOrForeignOwner() {
        SourceFixture.entries.forEach { source ->
            val actual = profile(source)
            val insets = actual.single { it.name == "setInsets" }
            val withoutInsets = actual.filterNot { it.name == "setInsets" }
            listOf(insets.copy(parameterTypes = insets.parameterTypes + "android.os.IBinder"),
                insets.copy(ownerName = "foreign.Session"), insets.copy(returnType = "boolean"),
                insets.copy(parameterTypes = listOf("android.os.IBinder") + insets.parameterTypes.drop(1))).forEach { invalid ->
                assertThrows(IllegalStateException::class.java) { GesturePlatformContract.selectSessionMethods(withoutInsets + invalid) }
            }
            assertThrows(IllegalArgumentException::class.java) { GesturePlatformContract.selectSessionMethods(actual + insets) }
        }
        assertThat(fixed.calls + gate.calls).isEqualTo(0)
    }

    @Test
    fun independentlyKnownOperationVariantsCanMixButUnknownOrDuplicateDeclarationsCannot() {
        val baseline = profile(SourceFixture.SDK_36_BASELINE)
        val qpr = profile(SourceFixture.SDK_36_QPR2)
        listOf("addToDisplayAsUser", "cancelDraw", "relayout", "onRectangleOnScreenRequested").forEach { name ->
            val selected = GesturePlatformContract.selectSessionMethods(
                baseline.filterNot { it.name == name } + qpr.single { it.name == name })
            assertThat(selected.single { it.name == name }.parameterTypes)
                .isEqualTo(qpr.single { it.name == name }.parameterTypes)
        }
        assertThrows(IllegalArgumentException::class.java) { GesturePlatformContract.selectSessionMethods(baseline + qpr) }
        val rectangle = qpr.single { it.name == "onRectangleOnScreenRequested" }
        assertThrows(IllegalStateException::class.java) {
            GesturePlatformContract.selectSessionMethods(qpr.filterNot { it.name == rectangle.name } + rectangle.copy(returnType = "boolean"))
        }
    }

    @Test
    fun preparedProxyKeepsIdentityAndLocalBehaviorBeforeAndAfterBind() {
        val prepared = PerRootSessionFacade.prepare(sessionContract, fixed.session)
        val session = prepared.session as IWindowSession
        repeat(2) { bindCount ->
            if (bindCount == 1) prepared.bind(client, relay, gate.session)
            assertThat(prepared.session).isSameInstanceAs(session)
            assertThat(session.asBinder()).isSameInstanceAs(fixed.binder)
            assertThat(session.equals(session)).isTrue()
            assertThat(session.equals(fixed.session)).isFalse()
            assertThat(session.hashCode()).isEqualTo(System.identityHashCode(session))
            assertThat(session.toString()).isEqualTo("PerRootSessionFacade")
            assertThat(fixed.binderCalls).isEqualTo(1)
            assertThat(gate.binderCalls).isEqualTo(bindCount)
            assertThat(fixed.calls + gate.calls).isEqualTo(0)
        }
    }

    @Test
    fun unboundSessionRejectsAddAndOrdinaryCallsBeforeEitherTarget() {
        val prepared = PerRootSessionFacade.prepare(sessionContract, fixed.session)
        val session = prepared.session as IWindowSession
        assertThrows(IllegalStateException::class.java) {
            session.addToDisplayAsUser(client, null, 0, 0, 0, -9,
                InputChannel(), null, null, null, floatArrayOf(1f))
        }
        assertThrows(IllegalStateException::class.java) { session.clearTouchableRegion(client) }
        assertThrows(IllegalStateException::class.java) { session.remove(clientBinder) }
        assertThat(fixed.calls + gate.calls).isEqualTo(0)
        assertThat(fixed.binderCalls).isEqualTo(1)
        assertThat(gate.binderCalls).isEqualTo(0)
    }

    @Test
    fun boundPreparedProxyRoutesOnlyAddToGateAndMapsRootIdentity() {
        val prepared = PerRootSessionFacade.prepare(sessionContract, fixed.session)
        val session = prepared.session as IWindowSession
        prepared.bind(client, relay, gate.session)
        val attrs = WindowManager.LayoutParams()
        val activityToken = binder()
        attrs.token = activityToken
        assertThat(session.addToDisplayAsUser(client, attrs, 0, 0, 0, -9,
            InputChannel(), null, null, null, floatArrayOf(1f))).isEqualTo(27)
        assertThat(gate.window).isSameInstanceAs(relay)
        assertThat(gate.attrs).isSameInstanceAs(attrs)
        assertThat(attrs.token).isSameInstanceAs(activityToken)
        session.remove(clientBinder)
        assertThat(fixed.token).isSameInstanceAs(relayBinder)
        session.clearTouchableRegion(client)
        assertThat(fixed.window).isSameInstanceAs(relay)
        session.cancelDragAndDrop(clientBinder, false)
        assertThat(fixed.token).isSameInstanceAs(clientBinder)
        assertThat(gate.calls).isEqualTo(1)
        assertThat(fixed.calls).isEqualTo(3)
    }

    @Test
    fun foreignBindArgumentsLeaveProxyUnboundUntilValidBind() {
        val prepared = PerRootSessionFacade.prepare(sessionContract, fixed.session)
        val session = prepared.session as IWindowSession
        val foreignWindow = object : ForeignIWindow {
            override fun asBinder(): IBinder = clientBinder
        }
        assertThrows(IllegalArgumentException::class.java) { prepared.bind(foreignWindow, relay, gate.session) }
        assertThrows(IllegalArgumentException::class.java) { prepared.bind(client, foreignWindow, gate.session) }
        assertThrows(IllegalArgumentException::class.java) { prepared.bind(client, relay, client) }
        assertThrows(IllegalStateException::class.java) { session.clearTouchableRegion(client) }
        assertThat(session.asBinder()).isSameInstanceAs(fixed.binder)
        assertThat(fixed.calls + gate.calls).isEqualTo(0)
        prepared.bind(client, relay, gate.session)
        session.clearTouchableRegion(client)
        assertThat(fixed.window).isSameInstanceAs(relay)
        assertThat(fixed.calls).isEqualTo(1)
        assertThat(gate.calls).isEqualTo(0)
    }

    @Test
    fun nullBindIdentitiesLeaveProxyUnboundUntilValidBind() {
        val prepared = PerRootSessionFacade.prepare(sessionContract, fixed.session)
        val session = prepared.session as IWindowSession
        val missingBinderWindow = Proxy.newProxyInstance(
            IWindow::class.java.classLoader,
            arrayOf(IWindow::class.java),
            InvocationHandler { _, _, _ -> null },
        ) as IWindow
        val missingBinderGate = SessionTarget(null)
        assertThrows(IllegalArgumentException::class.java) { prepared.bind(missingBinderWindow, relay, gate.session) }
        assertThrows(IllegalArgumentException::class.java) { prepared.bind(client, missingBinderWindow, gate.session) }
        assertThrows(IllegalArgumentException::class.java) { prepared.bind(client, relay, missingBinderGate.session) }
        assertThrows(IllegalStateException::class.java) { session.remove(clientBinder) }
        assertThat(session.asBinder()).isSameInstanceAs(fixed.binder)
        assertThat(fixed.calls + gate.calls + missingBinderGate.calls).isEqualTo(0)
        prepared.bind(client, relay, gate.session)
        session.remove(clientBinder)
        assertThat(fixed.token).isSameInstanceAs(relayBinder)
        assertThat(fixed.calls).isEqualTo(1)
        assertThat(gate.calls).isEqualTo(0)
    }

    @Test
    fun duplicateBindCannotReplaceOriginalRoute() {
        val prepared = PerRootSessionFacade.prepare(sessionContract, fixed.session)
        val session = prepared.session as IWindowSession
        prepared.bind(client, relay, gate.session)
        val replacementClientBinder = binder()
        val replacementClient = window(replacementClientBinder)
        val replacementRelay = window(binder())
        val replacementGate = SessionTarget()
        assertThrows(IllegalStateException::class.java) {
            prepared.bind(replacementClient, replacementRelay, replacementGate.session)
        }
        assertThrows(IllegalStateException::class.java) { prepared.bind(client, relay, gate.session) }
        assertThrows(SecurityException::class.java) { session.clearTouchableRegion(replacementClient) }
        assertThrows(SecurityException::class.java) { session.remove(replacementClientBinder) }
        assertThat(session.addToDisplayAsUser(client, null, 0, 0, 0, -9,
            InputChannel(), null, null, null, floatArrayOf(1f))).isEqualTo(27)
        assertThat(gate.window).isSameInstanceAs(relay)
        session.remove(clientBinder)
        assertThat(fixed.token).isSameInstanceAs(relayBinder)
        assertThat(prepared.session).isSameInstanceAs(session)
        assertThat(session.asBinder()).isSameInstanceAs(fixed.binder)
        assertThat(replacementGate.calls).isEqualTo(0)
        assertThat(gate.calls).isEqualTo(1)
        assertThat(fixed.calls).isEqualTo(1)
    }

    @Test
    fun prepareRejectsUnsupportedSchemaAndInvalidFixedSession() {
        val unsupported = assertThrows(IllegalArgumentException::class.java) {
            GesturePlatformContract.selectSessionMethods(profile(SourceFixture.SDK_35).filterNot { it.name == "setInsets" })
        }
        assertThat(unsupported).hasMessageThat().contains("setInsets")
        assertThrows(IllegalArgumentException::class.java) { PerRootSessionFacade.prepare(sessionContract, client) }
        val missingBinderFixed = SessionTarget(null)
        assertThrows(IllegalArgumentException::class.java) { PerRootSessionFacade.prepare(sessionContract, missingBinderFixed.session) }
        assertThat(fixed.binderCalls).isEqualTo(0)
        assertThat(missingBinderFixed.binderCalls).isEqualTo(1)
        assertThat(fixed.calls + gate.calls + missingBinderFixed.calls).isEqualTo(0)
    }

    @Test
    fun ordinaryCallsReachOnlyFixedSession() {
        val session = facade(36)
        session.clearTouchableRegion(client)
        assertThat(fixed.window).isSameInstanceAs(relay)
        assertThat(session.cancelDraw(client)).isTrue()
        session.updateRequestedVisibleTypes(client, -9, null)
        assertThat(fixed.calls).isEqualTo(3)
        assertThat(gate.calls).isEqualTo(0)
    }

    @Test
    fun localAsBinderAndObjectMethodsDoNotInvokeEitherTarget() {
        val session = facade(36)
        assertThat(session.asBinder()).isSameInstanceAs(fixed.binder)
        assertThat(session == session).isTrue()
        assertThat(session == fixed.session).isFalse()
        assertThat(session.hashCode()).isEqualTo(System.identityHashCode(session))
        assertThat(session.toString()).isEqualTo("PerRootSessionFacade")
        assertThat(fixed.calls + gate.calls).isEqualTo(0)
    }

    @Test
    fun unpinnedMethodIsRejectedBeforeTargetDispatch() {
        assertThrows(UnsupportedOperationException::class.java) {
            facade(36).setWallpaperPosition(clientBinder, 0f, 0f, 0f, 0f)
        }
        assertThat(fixed.calls + gate.calls).isEqualTo(0)
    }

    @Test
    fun foreignIWindowDeclarationIsRejectedEvenWhenNameMatches() {
        val foreign = ForeignSession::class.java.getDeclaredMethod("clearTouchableRegion", ForeignIWindow::class.java)
        assertThat(sessionContract.classify(foreign)).isNull()
        val actual = declarations(IWindowSession::class.java).map { method ->
            if (method.name == "clearTouchableRegion") method.copy(parameterTypes = listOf(ForeignIWindow::class.java.name))
            else method
        }
        assertThrows(IllegalStateException::class.java) { GesturePlatformContract.selectSessionMethods(actual) }
        assertThat(fixed.calls + gate.calls).isEqualTo(0)
    }

    @Test
    fun admittedIWindowSignatureStillRejectsForeignRootIdentity() {
        assertThrows(SecurityException::class.java) { facade(36).clearTouchableRegion(window(binder())) }
        assertThat(fixed.calls).isEqualTo(0)
    }

    @Test
    fun sdk34WindowAndSdk36BinderRemoveRetainTheirDeclaredRootPositions() {
        val sdk34 = GesturePlatformContract.selectSessionMethods(profile(SourceFixture.SDK_34)).single { it.name == "remove" }
        assertThat(sdk34.parameterTypes).containsExactly(IWindow::class.java.name)
        assertThat(sdk34.rootTokenIndices).isEmpty()
        val sdk36 = GesturePlatformContract.selectSessionMethods(profile(SourceFixture.SDK_35)).single { it.name == "remove" }
        assertThat(sdk36.parameterTypes).containsExactly(IBinder::class.java.name)
        assertThat(sdk36.rootTokenIndices).containsExactly(0)
        facade(36).remove(clientBinder)
        assertThat(fixed.token).isSameInstanceAs(relayBinder)
        assertThrows(SecurityException::class.java) { facade(36).remove(binder()) }
    }

    @Test
    fun declaredRootTokensMapButDragTokenIsNeverRewritten() {
        val session = facade(36)
        session.pokeDrawLock(clientBinder)
        assertThat(fixed.token).isSameInstanceAs(relayBinder)
        session.onRectangleOnScreenRequested(clientBinder, null)
        assertThat(fixed.token).isSameInstanceAs(relayBinder)
        session.wallpaperOffsetsComplete(clientBinder)
        assertThat(fixed.token).isSameInstanceAs(relayBinder)
        session.wallpaperCommandComplete(clientBinder, null)
        assertThat(fixed.token).isSameInstanceAs(relayBinder)
        session.getWindowId(clientBinder)
        assertThat(fixed.token).isSameInstanceAs(relayBinder)
        session.cancelDragAndDrop(clientBinder, false)
        assertThat(fixed.token).isSameInstanceAs(clientBinder)
        val dragToken = binder()
        session.cancelDragAndDrop(dragToken, true)
        assertThat(fixed.token).isSameInstanceAs(dragToken)
        assertThrows(SecurityException::class.java) { session.pokeDrawLock(dragToken) }
    }

    @Test
    fun relayoutPreservesForeignActivityTokenInsideAttributes() {
        val attrs = WindowManager.LayoutParams()
        val activityToken = binder()
        attrs.token = activityToken
        val result = facade(36).relayout(client, attrs, 10, 20, 0, 0, 1, 0, null)
        assertThat(result).isEqualTo(27)
        assertThat(fixed.window).isSameInstanceAs(relay)
        assertThat(fixed.attrs).isSameInstanceAs(attrs)
        assertThat(attrs.token).isSameInstanceAs(activityToken)
    }

    @Test
    fun sdk36RelayoutRequiresItsActualResultSignature() {
        val session = facade(36)
        assertThat(session.relayout(client, null, 10, 20, 0, 0, 1, 0, null as WindowRelayoutResult?)).isEqualTo(27)
        assertThat(fixed.window).isSameInstanceAs(relay)
        val method = IWindowSession::class.java.getDeclaredMethod("relayout", IWindow::class.java,
            WindowManager.LayoutParams::class.java, Integer.TYPE, Integer.TYPE, Integer.TYPE, Integer.TYPE,
            Integer.TYPE, Integer.TYPE, WindowRelayoutResult::class.java)
        assertThat(sessionContract.classify(method)).isNotNull()
        assertThat(GesturePlatformContract.selectSessionMethods(profile(SourceFixture.SDK_34))
            .single { it.name == "relayout" }.parameterTypes).hasSize(14)
        assertThat(GesturePlatformContract.selectSessionMethods(profile(SourceFixture.SDK_36_QPR2))
            .single { it.name == "relayout" }.parameterTypes).hasSize(10)
    }

    @Test
    fun normalAddRequiresInputChannelAndRoutesOnlyToGate() {
        val session = facade(36)
        assertThrows(SecurityException::class.java) {
            session.addToDisplayAsUser(client, null, 0, 0, 0, -9, null, null, null, null, floatArrayOf(1f))
        }
        assertThat(gate.calls).isEqualTo(0)
        assertThat(session.addToDisplayAsUser(client, null, 0, 0, 0, -9,
            InputChannel(), null, null, null, floatArrayOf(1f))).isEqualTo(27)
        assertThat(gate.window).isSameInstanceAs(relay)
        assertThat(fixed.calls).isEqualTo(0)
    }

    /** Typed mapping seam only; runtime framework-owner admission is tested independently above. */
    interface FiveInsetsSession : IInterface {
        fun setInsets(window: IWindow, touchableInsets: Int, content: Rect?, visible: Rect?, region: Region?)
    }

    @Test
    fun standardFiveInsetsPreservesNullEmptyFilledGeometryOnlyToFixedSession() {
        val owner = FiveInsetsSession::class.java
        val operation = GesturePlatformContract.selectSessionMethods(profile(SourceFixture.SDK_35))
            .single { it.name == "setInsets" }.copy(ownerName = owner.name)
        val mappingContract = GesturePlatformContract.Session(owner, listOf(operation), sessionContract.addWire)
        var ordinaryCalls = 0
        var privilegedCalls = 0
        var received: List<*> = emptyList<Nothing>()
        fun target(privileged: Boolean): FiveInsetsSession = Proxy.newProxyInstance(owner.classLoader, arrayOf(owner)) { _, method, arguments ->
            if (method.name == "asBinder") {
                if (privileged) gate.binder else fixed.binder
            } else {
                if (privileged) privilegedCalls++ else ordinaryCalls++
                received = arguments?.toList() ?: emptyList<Nothing>()
                null
            }
        } as FiveInsetsSession
        val session = PerRootSessionFacade.create(mappingContract, target(false), target(true), client, relay) as FiveInsetsSession
        val empty = Rect()
        val filled = Rect().apply { left = 1; top = 2; right = 3; bottom = 4 }
        val region = Region()
        listOf<Rect?>(null, empty, filled).forEach { geometry ->
            session.setInsets(client, 3, geometry, geometry, region)
            assertThat(received[0]).isSameInstanceAs(relay)
            assertThat(received[1]).isEqualTo(3)
            assertThat(received[2]).isSameInstanceAs(geometry)
            assertThat(received[3]).isSameInstanceAs(geometry)
            assertThat(received[4]).isSameInstanceAs(region)
        }
        assertThrows(SecurityException::class.java) { session.setInsets(window(binder()), 3, empty, filled, region) }
        assertThat(ordinaryCalls).isEqualTo(3)
        assertThat(privilegedCalls).isEqualTo(0)
    }

    @Test
    fun capturedSixInsetsPreservesNullEmptyFilledGeometryOnlyToFixedSession() {
        val session = facade(35)
        val empty = Rect()
        val filled = Rect().apply { left = 1; top = 2; right = 3; bottom = 4 }
        val region = Region()
        listOf<Rect?>(null, empty, filled).forEach { geometry ->
            session.setInsets(client, 3, geometry, geometry, region, geometry)
            assertThat(fixed.window).isSameInstanceAs(relay)
            assertThat(fixed.received[1]).isEqualTo(3)
            assertThat(fixed.received[2]).isSameInstanceAs(geometry)
            assertThat(fixed.received[3]).isSameInstanceAs(geometry)
            assertThat(fixed.received[4]).isSameInstanceAs(region)
            assertThat(fixed.received[5]).isSameInstanceAs(geometry)
        }
        assertThat(fixed.calls).isEqualTo(3)
        assertThat(gate.calls).isEqualTo(0)
        assertThrows(SecurityException::class.java) { session.setInsets(window(binder()), 3, empty, filled, region, null) }
        assertThat(fixed.calls).isEqualTo(3)
        listOf(SourceFixture.SDK_34, SourceFixture.SDK_35, SourceFixture.SDK_36_BASELINE).forEach { source ->
            val standard = GesturePlatformContract.selectSessionMethods(profile(source)).single { it.name == "setInsets" }
            assertThat(standard.parameterTypes).hasSize(5)
            assertThat(standard.rootWindowIndices).containsExactly(0)
            assertThat(standard.rootTokenIndices).isEmpty()
        }
    }

    @Test
    fun targetReflectionCauseIsPreservedWithoutWrapper() {
        val cause = IllegalStateException("original fixed Session failure")
        fixed.failure = cause
        val caught = assertThrows(IllegalStateException::class.java) { facade(36).clearTouchableRegion(client) }
        assertThat(caught).isSameInstanceAs(cause)
    }

    @Test
    fun belowMinAndForeignDeclaringInterfaceAreRejected() {
        assertThrows(IllegalArgumentException::class.java) { facade(33) }
        val foreign = ForeignSession::class.java.getDeclaredMethod("clearTouchableRegion", IWindow::class.java)
        assertThat(sessionContract.classify(foreign)).isNull()
    }

    /** Exact parameters on a foreign interface must not admit a platform method. */
    interface ForeignSession {
        fun clearTouchableRegion(window: IWindow)
        fun clearTouchableRegion(window: ForeignIWindow)
    }

    companion object {
        /** @return Distinct typed Binder identity without invoking Android native Binder code. */
        private fun binder(): IBinder = Proxy.newProxyInstance(
            IBinder::class.java.classLoader,
            arrayOf(IBinder::class.java),
            InvocationHandler { proxy, method, arguments ->
                when (method.name) {
                    "equals" -> proxy === arguments?.get(0)
                    "hashCode" -> System.identityHashCode(proxy)
                    "toString" -> "fixtureBinder"
                    else -> null
                }
            },
        ) as IBinder

        /** @return Typed root window fixture retaining its exact Binder identity. */
        private fun window(binder: IBinder): IWindow = object : IWindow {
            override fun asBinder(): IBinder = binder
        }
    }
}
