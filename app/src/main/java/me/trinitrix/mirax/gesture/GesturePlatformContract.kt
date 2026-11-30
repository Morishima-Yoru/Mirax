package me.trinitrix.mirax.gesture

import android.content.Context
import android.os.IBinder
import android.os.IInterface
import android.view.Display
import android.view.View
import android.view.ViewGroup
import android.view.ViewParent
import android.view.WindowManager
import java.lang.reflect.Constructor
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import me.trinitrix.mirax.gesture.PerRootSessionFacade.SessionMethod
import org.lsposed.hiddenapibypass.HiddenApiBypass

/**
 * Immutable, process-local capabilities for one activation, resolved before acquiring its resources.
 *
 * SDK metadata establishes only min eligibility. Fixed framework owners and source-fenced operation,
 * layout, root and control shapes establish compatibility. Nothing here reads the observer slot,
 * creates a root/context, opens S1, adopts permissions, or accepts a contract over IPC.
 */
internal class GesturePlatformContract private constructor(
    val session: Session,
    val layout: Layout,
    val root: Root,
    val callbacks: Callbacks,
    val animator: Animator,
    val controls: ManagedWindowControls.Schema?,
    val getService: Method,
    val managerAsInterface: Method,
    val callbackAsInterface: Method,
    val openSession: Method,
) {
    /** Declaration-derived request format and trusted generated transaction code. */
    internal data class AddWireContract(val transactionCode: Int, val hasCompactAddResult: Boolean) {
        val suffixWireBytes: Int get() = (if (hasCompactAddResult) 4 else 5) * Int.SIZE_BYTES
    }

    /** Exact session declarations and their pinned root roles, never supplied by a Binder caller. */
    internal class Session internal constructor(
        val owner: Class<out IInterface>,
        val methods: List<SessionMethod>,
        val addWire: AddWireContract,
    ) {
        /** @return Only an exact method on the trusted owner, not a same-name foreign interface. */
        fun classify(method: Method): SessionMethod? = if (method.declaringClass !== owner) null else
            methods.singleOrNull { matches(method, it) }
    }

    /** Source-fenced non-Decor normal-add expectations; no values are learned from a request. */
    internal data class LayoutContract(
        val privateFlags: Int,
        val hasForciblyShownTypes: Boolean,
        val hasDisplayFlags: Boolean,
    )

    /** Fully typed fields consumed by the existing platform-CREATOR gate. */
    internal class Layout internal constructor(
        val expected: LayoutContract,
        val fields: Map<String, Field>,
        val defaultVisibleTypes: Int,
    )

    /** Core callbacks are exactly typed; extra trusted IWindow notifications remain SYSTEM-only opaque transport. */
    internal data class Callbacks(val methods: Map<Int, SessionMethod>, val managedCodes: Set<Int>)

    /** The sole resource-free callback consumed by W. */
    internal data class Animator(val transactionCode: Int)

    /** Structural root/context capabilities; resolving these does not construct any native object. */
    internal class Root internal constructor() {
        val type: Class<*> = platformClass("android.view.ViewRootImpl")
        private val layoutType = platformClass("android.view.WindowLayout")
        private val windowType = platformClass(WINDOW)
        private val sessionType = platformClass(SESSION)
        private val contextType = platformClass("android.window.WindowContext")
        val constructor: Constructor<*> = type.getConstructor(Context::class.java, Display::class.java, sessionType, layoutType)
        val layoutConstructor: Constructor<*> = layoutType.getConstructor()
        val setView = instanceMethod(type, "setView", "void", View::class.java, WindowManager.LayoutParams::class.java, View::class.java)
        val die = instanceMethod(type, "die", "boolean", java.lang.Boolean.TYPE)
        val window = field(type, "mWindow").apply {
            require(this.type.name == "android.view.ViewRootImpl\$W" && windowType.isAssignableFrom(this.type) &&
                Modifier.isFinal(modifiers)) { "Unknown root IWindow field" }
        }
        val added = typedField(type, "mAdded", "boolean")
        val removed = typedField(type, "mRemoved", "boolean")
        val view = typedField(type, "mView", "android.view.View")
        val applyTokens = instanceMethod(platformClass("android.view.WindowManagerImpl"), "applyTokens", "void", ViewGroup.LayoutParams::class.java)
        val contextToken = instanceMethod(Context::class.java, "getWindowContextToken", BINDER)
        val contextWindowType = instanceMethod(contextType, "getWindowType", "int")
        val releaseContext = instanceMethod(contextType, "release", "void")
        val windowAsInterface = asInterface(platformClass("$WINDOW\$Stub"), windowType)
        val sessionAsInterface = asInterface(platformClass("$SESSION\$Stub"), sessionType)

        init {
            require(ViewParent::class.java.isAssignableFrom(type)) { "Unknown ViewRootImpl owner" }
        }
    }

    companion object {
        internal const val SESSION = "android.view.IWindowSession"
        internal const val WINDOW = "android.view.IWindow"
        private const val CALLBACK = "android.view.IWindowSessionCallback"
        private const val BINDER = "android.os.IBinder"
        private const val ATTRS = "android.view.WindowManager\$LayoutParams"
        private const val RECT = "android.graphics.Rect"
        private const val REGION = "android.graphics.Region"
        private const val ARRAY = "android.view.InsetsSourceControl\$Array"
        private const val RESULT = "android.view.WindowRelayoutResult"
        private const val IME = "android.view.inputmethod.ImeTracker\$Token"
        private const val FRAMES = "android.window.ClientWindowFrames"
        private const val CONFIG = "android.util.MergedConfiguration"
        private const val SURFACE = "android.view.SurfaceControl"
        private const val BUNDLE = "android.os.Bundle"

        /**
         * @param sdk Local SDK used only for min eligibility, never ABI selection.
         * @return Complete structural contract, or an exception before owner/connection/lease/root.
         */
        fun resolve(sdk: Int): GesturePlatformContract {
            require(GestureSessionProcess.supportsSdk(sdk)) { "Platform is below minSdk 34" }
            check(HiddenApiBypass.addHiddenApiExemptions(
                "Landroid/os/ServiceManager;", "Landroid/os/Looper;", "Landroid/os/Looper\$Observer;",
                "Landroid/view/IWindow;", "Landroid/view/IWindow\$Stub;",
                "Landroid/view/IWindowSession;", "Landroid/view/IWindowSession\$Stub;",
                "Landroid/view/IWindowSessionCallback;", "Landroid/view/IWindowSessionCallback\$Stub;",
                "Landroid/view/IWindowManager;", "Landroid/view/IWindowManager\$Stub;",
                "Landroid/view/ViewRootImpl;", "Landroid/view/WindowLayout;", "Landroid/view/WindowManagerImpl;",
                "Landroid/view/WindowManager\$LayoutParams;", "Landroid/view/InsetsFlags;",
                "Landroid/view/WindowInsets\$Type;", "Landroid/view/InsetsSourceControl\$Array;",
                "Landroid/content/Context;", "Landroid/window/WindowContext;",
                "Landroid/app/servertransaction/ClientTransaction;",
                "Landroid/app/servertransaction/WindowStateTransactionItem;",
                "Landroid/app/servertransaction/WindowStateInsetsControlChangeItem;",
                "Landroid/app/servertransaction/WindowStateResizeItem;", "Landroid/view/WindowRelayoutResult;",
            )) { "Narrow gesture contract exemptions refused" }
            val session = resolveSession()
            val layout = resolveLayout()
            val root = Root()
            val windowType = platformClass(WINDOW)
            val callbacks = resolveCallbacks(windowType, platformClass("$WINDOW\$Stub"))
            val observed = usesObservedControls(session.methods, layout.expected, callbacks)
            // Positive A15/A16 ordinary-G retention proof, not missing-class -> Direct inference.
            val controls = if (observed) ManagedWindowControls.Schema(usesCompactResize(callbacks)) else null
            validateTraversalOperations(session.methods, controls?.windowField?.modifiers)
            val callbackType = platformClass(CALLBACK)
            require(callbackType.isInterface && IInterface::class.java.isAssignableFrom(callbackType))
            val animator = selectAnimator(callbackType.declaredMethods.map(::shape),
                transactionCode(platformClass("$CALLBACK\$Stub"), callbackType, "onAnimatorScaleChanged"))
            val managerType = platformClass("android.view.IWindowManager")
            return GesturePlatformContract(
                session, layout, root, if (controls == null) callbacks.copy(managedCodes = emptySet()) else callbacks, animator, controls,
                staticMethod(platformClass("android.os.ServiceManager"), "getService", BINDER, String::class.java),
                asInterface(platformClass("android.view.IWindowManager\$Stub"), managerType),
                asInterface(platformClass("$CALLBACK\$Stub"), callbackType),
                instanceMethod(managerType, "openSession", SESSION, callbackType),
            )
        }

        /** @return Exact operation roles from local declarations and the generated add transaction. */
        internal fun resolveSession(): Session {
            val owner = platformClass(SESSION).asSubclass(IInterface::class.java)
            require(owner.isInterface)
            val methods = selectSessionMethods(owner.declaredMethods.map(::shape))
            val add = methods.single { it.name == "addToDisplayAsUser" }
            val code = transactionCode(platformClass("$SESSION\$Stub"), owner, add.name)
            return Session(owner, methods.toList(), AddWireContract(code, add.parameterTypes.last() == RESULT))
        }

        /**
         * Selects each operation independently; historical methods need not coexist across releases.
         *
         * @param actual Trusted runtime declarations, never an IPC/request description.
         * @return Complete required set plus every present, exactly recognized historical operation.
         */
        internal fun selectSessionMethods(actual: List<SessionMethod>): List<SessionMethod> {
            val catalog = sessionCatalog().groupBy { it.name }
            // Historical absence is source-fenced below against the actual control/caller lifetime;
            // present operations must still match exactly, including A15's relayoutLegacy/haptics.
            val historical = setOf("relayoutLegacy", "performHapticFeedback", "performHapticFeedbackAsync",
                "updatePointerIcon", "wallpaperOffsetsComplete", "wallpaperCommandComplete",
                "reportDecorViewGestureInterceptionChanged", "moveFocusToAdjacentWindow", "updateAnimatingTypes",
                "notifyImeWindowVisibilityChangedFromClient", "cancelDraw", "getWindowId")
            val selected = catalog.mapNotNull { (name, variants) ->
                val declarations = actual.filter { it.name == name }
                if (declarations.isEmpty() && name in historical) null else {
                    require(declarations.size == 1) { "Missing or ambiguous required session operation: $name" }
                    variants.singleOrNull { sameShape(declarations.single(), it) }
                        ?: error("Unknown session operation: ${declarations.single()}")
                }
            }
            listOf(setOf("performHapticFeedback", "performHapticFeedbackAsync"),
                setOf("wallpaperOffsetsComplete", "wallpaperCommandComplete")).forEach { pair ->
                require(selected.count { it.name in pair } in listOf(0, pair.size)) { "Incomplete historical operation pair: $pair" }
            }
            return selected.toList()
        }

        /** @return The positive source-fenced ownership route; missing item classes never select Direct. */
        internal fun usesObservedControls(methods: List<SessionMethod>, layout: LayoutContract, callbacks: Callbacks): Boolean {
            val remove = methods.single { it.name == "remove" }.parameterTypes
            val controls = callbacks.methods.values.single { it.name == "insetsControlChanged" }.parameterTypes
            val resizeMethod = callbacks.methods.values.single { it.name == "resized" }
            require(callbackCatalog().any { it.name == "resized" && sameShape(resizeMethod, it) }) {
                "Unknown resize ownership semantics"
            }
            val resize = resizeMethod.parameterTypes
            val hasPointer = callbacks.methods.values.any { it.name == "updatePointerIcon" }
            val rawArray = controls == listOf("android.view.InsetsState", "[Landroid.view.InsetsSourceControl;")
            val managedArray = controls == listOf("android.view.InsetsState", ARRAY)
            // Ownership follows the callback family; retirement/traversal follows remove+layout.
            // Only these three shipped families admit; the fourth mix stays unknown.
            val legacyDirect = rawArray && remove == listOf(WINDOW) && layout == LayoutContract(0x12000000, false, true)
            // AOSP android-14.0.0_r75: raw-array callbacks + remove(IBinder) + modern layout.
            val r75Direct = rawArray && remove == listOf(BINDER) && layout == LayoutContract(0x10000000, true, true)
            val observed = managedArray && remove == listOf(BINDER) && layout == LayoutContract(0x10000000, true, true)
            if (legacyDirect || r75Direct) {
                // WindowState directly invokes IWindow; it has no G-local item copy.
                require(hasPointer && resize.size == 9) { "Unknown direct-control ownership semantics" }
                return false
            }
            require(observed && !hasPointer && (resize.size == 10 || usesCompactResize(callbacks))) {
                "Unknown observed-control ownership semantics"
            }
            return true
        }

        /** @return Only the exact known compact callback can enable its additional native-payload path. */
        internal fun usesCompactResize(callbacks: Callbacks): Boolean = sameShape(
            callbacks.methods.values.single { it.name == "resized" },
            callbackCatalog().single { it.name == "resized" && it.parameterTypes.firstOrNull() == RESULT },
        )

        /**
         * Requires the complete caller inventory behind the positively fenced control lifetime.
         *
         * @param methods Already selected exact operations; no SDK chooses their alternatives.
         * @param observedWindowModifiers Exact accepted item-pair metadata, or proven direct mode.
         */
        internal fun validateTraversalOperations(methods: List<SessionMethod>, observedWindowModifiers: Int?) {
            val wallpaper = setOf("wallpaperOffsetsComplete", "wallpaperCommandComplete")
            val haptics = setOf("performHapticFeedback", "performHapticFeedbackAsync")
            val modern = setOf("reportDecorViewGestureInterceptionChanged", "moveFocusToAdjacentWindow")
            val required = when (observedWindowModifiers) {
                null -> wallpaper + haptics + "updatePointerIcon"
                Modifier.PRIVATE -> modern + wallpaper + haptics + "relayoutLegacy"
                (Modifier.PRIVATE or Modifier.FINAL) -> modern + setOf("updateAnimatingTypes", "notifyImeWindowVisibilityChangedFromClient")
                else -> error("Unknown traversal ownership contract")
            }
            val missing = required - methods.map { it.name }.toSet()
            require(missing.isEmpty()) { "Missing source-required traversal operations: $missing" }
        }

        /** @return Only the known one-float, resource-free callback on its exact framework owner. */
        internal fun selectAnimator(actual: List<SessionMethod>, code: Int): Animator {
            require(actual.size == 1 && sameShape(actual.single(),
                declaration("onAnimatorScaleChanged", "void", "float", owner = CALLBACK))) { "Unknown C1 schema" }
            require(code in IBinder.FIRST_CALL_TRANSACTION..IBinder.LAST_CALL_TRANSACTION)
            return Animator(code)
        }

        /** @return Pinned per-operation alternatives; no SDK/QPR/manufacturer profiles. */
        private fun sessionCatalog(): List<SessionMethod> {
            val legacyRelayout = arrayOf(WINDOW, ATTRS, "int", "int", "int", "int", "int", "int",
                FRAMES, CONFIG, SURFACE, "android.view.InsetsState", ARRAY, BUNDLE)
            return listOf(
                declaration("addToDisplayAsUser", "int", WINDOW, ATTRS, "int", "int", "int", "int",
                    "android.view.InputChannel", "android.view.InsetsState", ARRAY, RECT, "[F"),
                declaration("addToDisplayAsUser", "int", WINDOW, ATTRS, "int", "int", "int", "int", "android.view.InputChannel", RESULT),
                declaration("remove", "void", WINDOW),
                declaration("remove", "void", BINDER, roots = setOf(0)),
                declaration("relayout", "int", *legacyRelayout),
                declaration("relayoutLegacy", "int", *legacyRelayout),
                declaration("relayout", "int", WINDOW, ATTRS, "int", "int", "int", "int", "int", "int", RESULT),
                declaration("relayout", "int", WINDOW, ATTRS, "int", "int", "int", "int", "int", "int", RESULT, SURFACE),
                declaration("relayoutAsync", "void", WINDOW, ATTRS, "int", "int", "int", "int", "int", "int"),
                declaration("setInsets", "void", WINDOW, "int", RECT, RECT, REGION),
                // Matching caller/codec/server prove final Rect is INPUT geometry, including null/empty.
                declaration("setInsets", "void", WINDOW, "int", RECT, RECT, REGION, RECT),
                declaration("outOfMemory", "boolean", WINDOW),
                declaration("finishDrawing", "void", WINDOW, "android.view.SurfaceControl\$Transaction", "int"),
                declaration("clearTouchableRegion", "void", WINDOW),
                declaration("cancelDraw", "boolean", WINDOW),
                declaration("cancelDraw", "boolean", WINDOW, "int"),
                declaration("reportSystemGestureExclusionChanged", "void", WINDOW, "java.util.List"),
                declaration("reportKeepClearAreasChanged", "void", WINDOW, "java.util.List", "java.util.List"),
                declaration("dragRecipientEntered", "void", WINDOW),
                declaration("dragRecipientExited", "void", WINDOW),
                declaration("reportDropResult", "void", WINDOW, "boolean"),
                declaration("cancelDragAndDrop", "void", BINDER, "boolean"),
                declaration("pokeDrawLock", "void", BINDER, roots = setOf(0)),
                declaration("onRectangleOnScreenRequested", "void", BINDER, RECT, roots = setOf(0)),
                declaration("onRectangleOnScreenRequested", "void", BINDER, RECT, "int", roots = setOf(0)),
                declaration("wallpaperOffsetsComplete", "void", BINDER, roots = setOf(0)),
                declaration("wallpaperCommandComplete", "void", BINDER, BUNDLE, roots = setOf(0)),
                declaration("getWindowId", "android.view.IWindowId", BINDER, roots = setOf(0)),
                declaration("setOnBackInvokedCallbackInfo", "void", WINDOW, "android.window.OnBackInvokedCallbackInfo"),
                declaration("updateTapExcludeRegion", "void", WINDOW, REGION),
                declaration("performHapticFeedback", "boolean", "int", "boolean"),
                declaration("performHapticFeedback", "boolean", "int", "boolean", "boolean"),
                declaration("performHapticFeedbackAsync", "void", "int", "boolean"),
                declaration("performHapticFeedbackAsync", "void", "int", "boolean", "boolean"),
                declaration("updateRequestedVisibleTypes", "void", WINDOW, "int"),
                declaration("updateRequestedVisibleTypes", "void", WINDOW, "int", IME),
                declaration("updatePointerIcon", "void", WINDOW),
                declaration("updateAnimatingTypes", "void", WINDOW, "int", IME),
                declaration("reportDecorViewGestureInterceptionChanged", "void", WINDOW, "boolean"),
                declaration("moveFocusToAdjacentWindow", "boolean", WINDOW, "int"),
                declaration("notifyImeWindowVisibilityChangedFromClient", "void", WINDOW, "boolean", IME),
            )
        }

        /** @return Fixed boot-framework callbacks and generated metadata, never caller-supplied declarations. */
        private fun resolveCallbacks(owner: Class<*>, stub: Class<*>): Callbacks {
            require(owner === platformClass(WINDOW) && owner.isInterface && IInterface::class.java.isAssignableFrom(owner))
            val methods = owner.declaredMethods.toList()
            require(methods.all { it.declaringClass === owner }) { "Foreign IWindow declaration owner" }
            val actual = methods.map(::shape)
            val codes = actual.associate { it.name to transactionCode(stub, owner, it.name) }
            return selectCallbacks(actual, codes, methods.associate { it.name to it.modifiers })
        }

        /**
         * Core names always require exact typed variants. Extra void abstract notifications are only
         * SYSTEM-owned opaque inbound transport to A1, never managed callbacks or outbound Session APIs.
         *
         * @param actual Fixed local IWindow declarations.
         * @param codes Unique local Stub name/code metadata, already cross-checked against generated names.
         * @param modifiers Actual public-abstract, non-static interface method metadata.
         * @return All system notifications and only the two fully typed managed operations.
         */
        internal fun selectCallbacks(actual: List<SessionMethod>, codes: Map<String, Int>, modifiers: Map<String, Int>): Callbacks {
            val names = actual.map { it.name }.toSet()
            require(names.size == actual.size) { "Overloaded IWindow declaration" }
            require(codes.keys == names && codes.values.toSet().size == actual.size &&
                codes.values.all { it in IBinder.FIRST_CALL_TRANSACTION..IBinder.LAST_CALL_TRANSACTION }) {
                "Missing/aliased IWindow transaction metadata"
            }
            require(modifiers.keys == names && modifiers.values.all { it == (Modifier.PUBLIC or Modifier.ABSTRACT) }) {
                "Unknown IWindow method modifiers"
            }
            val catalog = callbackCatalog().groupBy { it.name }
            // A17 removed dispatchWindowShown; its absence is fenced by the resize family below.
            val historicalCallbacks = setOf("updatePointerIcon", "dumpWindow", "dispatchWindowShown")
            val selected = catalog.mapNotNull { (name, variants) ->
                val declarations = actual.filter { it.name == name }
                if (declarations.isEmpty() && name in historicalCallbacks) null else {
                    require(declarations.size == 1) { "Missing/ambiguous IWindow callback: $name" }
                    variants.singleOrNull { sameShape(declarations.single(), it) }
                        ?: error("Unknown IWindow callback: $name")
                }
            }
            val extras = actual.filterNot { it.name in catalog }.onEach {
                require(it.ownerName == WINDOW && it.returnType == "void") { "Invalid opaque IWindow notification: ${it.name}" }
            }
            val mapped = (selected + extras).associateBy { codes.getValue(it.name) }
            require(mapped.size == actual.size) { "Aliased IWindow transaction codes" }
            val managed = mapped.filterValues { it.name == "resized" || it.name == "insetsControlChanged" }.keys
            return Callbacks(mapped.toMap(), managed.toSet())
        }

        /** @return Source-pinned core shapes from A14, A15/A16 and compact QPR notifications. */
        private fun callbackCatalog(): List<SessionMethod> {
            fun callback(name: String, vararg parameters: String): SessionMethod =
                declaration(name, "void", *parameters, owner = WINDOW)
            val resize = arrayOf(FRAMES, "boolean", CONFIG, "android.view.InsetsState", "boolean", "boolean", "int", "int", "boolean")
            return listOf(
                callback("executeCommand", "java.lang.String", "java.lang.String", "android.os.ParcelFileDescriptor"),
                callback("resized", *resize), callback("resized", *resize, "android.window.ActivityWindowInfo"),
                callback("resized", RESULT, "boolean", "boolean", "int", "boolean", "boolean"),
                callback("insetsControlChanged", "android.view.InsetsState", "[Landroid.view.InsetsSourceControl;"),
                callback("insetsControlChanged", "android.view.InsetsState", ARRAY),
                callback("showInsets", "int", "boolean", IME), callback("hideInsets", "int", "boolean", IME),
                callback("showInsets", "int", IME), callback("hideInsets", "int", IME),
                callback("moved", "int", "int"), callback("dispatchAppVisibility", "boolean"),
                callback("dispatchAppVisibility", "boolean", "int"),
                callback("dispatchGetNewSurface"), callback("closeSystemDialogs", "java.lang.String"),
                callback("dispatchWallpaperOffsets", "float", "float", "float", "float", "float", "boolean"),
                callback("dispatchWallpaperOffsets", "float", "float", "float", "float", "float"),
                callback("dispatchWallpaperCommand", "java.lang.String", "int", "int", "int", BUNDLE, "boolean"),
                callback("dispatchWallpaperCommand", "java.lang.String", "int", "int", "int", BUNDLE),
                callback("dispatchDragEvent", "android.view.DragEvent"), callback("dispatchWindowShown"),
                callback("requestAppKeyboardShortcuts", "com.android.internal.os.IResultReceiver", "int"),
                callback("requestScrollCapture", "android.view.IScrollCaptureResponseListener"),
                callback("updatePointerIcon", "float", "float"), callback("dumpWindow", "android.os.ParcelFileDescriptor"),
            )
        }

        /**
         * Selects only complete source-fenced layout families from trusted fixed-owner metadata.
         *
         * @param fitInsetsControlled Trusted FIT constant, never a request's flags.
         * @param blast Trusted BLAST constant, absent when bit25 means consume-IME.
         * @param consumeIme Trusted consume-IME constant, absent in the legacy family.
         * @param forcibly Fixed-owner optional forciblyShownTypes field.
         * @param display Fixed-owner mDisplayFlags field, mandatory in both known families.
         * @param roundedCornerFrame Fixed-owner insetsRoundedCornerFrame field, a public mutable
         *   instance boolean in the legacy family and provably absent from API 35 onwards.
         * @return Normal-add expectations; mDisplayFlags must remain zero at the gate.
         */
        internal fun selectLayoutContract(
            fitInsetsControlled: Int?,
            blast: Int?,
            consumeIme: Int?,
            forcibly: Field?,
            display: Field?,
            roundedCornerFrame: Field?,
        ): LayoutContract {
            require(fitInsetsControlled == 0x10000000) { "Unknown layout FIT_INSETS_CONTROLLED constant" }
            val displayField = requireNotNull(display) { "Missing mandatory private int mDisplayFlags layout field" }
            require(displayField.type === Integer.TYPE && displayField.modifiers == Modifier.PRIVATE) {
                "Unknown layout mDisplayFlags: expected private mutable instance int"
            }
            return if (blast != null) {
                require(blast == 0x02000000 && consumeIme == null && forcibly == null) {
                    "Unknown legacy layout: require BLAST bit25 without consume-IME or forciblyShownTypes"
                }
                val roundedField = requireNotNull(roundedCornerFrame) {
                    "Missing mandatory insetsRoundedCornerFrame layout field"
                }
                require(roundedField.type === java.lang.Boolean.TYPE && roundedField.modifiers == Modifier.PUBLIC) {
                    "Unknown layout insetsRoundedCornerFrame: expected public mutable instance boolean"
                }
                LayoutContract(0x12000000, false, true)
            } else {
                val shownField = requireNotNull(forcibly) { "Missing forciblyShownTypes layout field" }
                require(consumeIme == 0x02000000 && shownField.type === Integer.TYPE && shownField.modifiers == Modifier.PUBLIC) {
                    "Unknown modern layout consume-IME/forciblyShownTypes family"
                }
                // A15 moved the rounded-corner hint to per-provider InsetsFrameProvider flags.
                require(roundedCornerFrame == null) {
                    "Unknown modern layout: unexpected insetsRoundedCornerFrame field"
                }
                LayoutContract(0x10000000, true, true)
            }
        }

        /** @return Trusted fields/defaults; rejects bit25's repurposing as a BLAST permission. */
        private fun resolveLayout(): Layout {
            val type = WindowManager.LayoutParams::class.java
            val forcibly = optionalField(type, "forciblyShownTypes")
            val display = optionalField(type, "mDisplayFlags")
            val roundedCornerFrame = optionalField(type, "insetsRoundedCornerFrame")
            val expected = selectLayoutContract(
                constantOrNull(type, "PRIVATE_FLAG_FIT_INSETS_CONTROLLED"),
                constantOrNull(type, "PRIVATE_FLAG_USE_BLAST"),
                constantOrNull(type, "PRIVATE_FLAG_CONSUME_IME_INSETS"),
                forcibly,
                display,
                roundedCornerFrame,
            )
            val fields = linkedMapOf<String, Field>()
            fun collect(names: List<String>, fieldType: String) {
                names.forEach { fields[it] = typedField(type, it, fieldType) }
            }
            collect(listOf("privateFlags", "inputFeatures", "systemUiVisibility", "subtreeSystemUiVisibility", "mColorMode",
                "mBlurBehindRadius", "rotationAnimation"), "int")
            collect(listOf("userActivityTimeout", "accessibilityIdOfAnchor", "hideTimeoutMilliseconds"), "long")
            collect(listOf("preferredMinDisplayRefreshRate", "preferredMaxDisplayRefreshRate"), "float")
            collect(listOf("hasSystemUiListeners", "hasManualSurfaceInsets", "receiveInsetsIgnoringZOrder", "preservePreviousSurfaceInsets",
                "preferMinimalPostProcessing", "mWallpaperTouchEventsEnabled"), "boolean")
            collect(listOf("surfaceInsets"), RECT)
            collect(listOf("mWindowContextToken"), BINDER)
            collect(listOf("accessibilityTitle"), "java.lang.CharSequence")
            collect(listOf("insetsFlags"), "android.view.InsetsFlags")
            collect(listOf("providedInsets"), "[Landroid.view.InsetsFrameProvider;")
            collect(listOf("paramsForRotation"), "[Landroid.view.WindowManager\$LayoutParams;")
            forcibly?.let { fields[it.name] = it }
            display?.let { fields[it.name] = it }
            roundedCornerFrame?.let { fields[it.name] = it }
            typedField(platformClass("android.view.InsetsFlags"), "appearance", "int")
            typedField(platformClass("android.view.InsetsFlags"), "behavior", "int")
            instanceMethod(type, "getFitInsetsTypes", "int")
            instanceMethod(type, "getFitInsetsSides", "int")
            instanceMethod(type, "isFitInsetsIgnoringVisibility", "boolean")
            instanceMethod(type, "setFitInsetsTypes", "void", Integer.TYPE)
            val visible = staticMethod(platformClass("android.view.WindowInsets\$Type"), "defaultVisible", "int").invoke(null) as Int
            require(constantOrNull(platformClass("android.view.WindowInsetsController"), "BEHAVIOR_DEFAULT") == 1)
            return Layout(expected, fields.toMap(), visible)
        }

        /** @return Framework-owner metadata without initializing root/control classes during preflight. */
        internal fun platformClass(name: String): Class<*> = Class.forName(name, false, IBinder::class.java.classLoader)

        /** @return One exact trusted generated transaction code and matching name. */
        internal fun transactionCode(stub: Class<*>, owner: Class<*>, name: String): Int {
            require(stub.name == "${owner.name}\$Stub" && stub.declaringClass === owner)
            val codeField = stub.getDeclaredField("TRANSACTION_$name")
            require(codeField.type === Integer.TYPE && Modifier.isStatic(codeField.modifiers) && Modifier.isFinal(codeField.modifiers))
            codeField.isAccessible = true
            val code = codeField.getInt(null)
            require(code in IBinder.FIRST_CALL_TRANSACTION..IBinder.LAST_CALL_TRANSACTION)
            val names = staticMethod(stub, "getDefaultTransactionName", "java.lang.String", Integer.TYPE)
            require(names.invoke(null, code) == name) { "Mismatched generated transaction metadata: $name" }
            return code
        }

        /** @return Exact Java shape with the actual declaring owner. */
        internal fun shape(method: Method): SessionMethod = SessionMethod(
            method.name, method.returnType.name, method.parameterTypes.map { it.name }, ownerName = method.declaringClass.name,
        )

        /** @return Whether the full trusted declaration matches, independently of root-role metadata. */
        private fun sameShape(actual: SessionMethod, expected: SessionMethod): Boolean =
            actual.ownerName == expected.ownerName && actual.name == expected.name && actual.returnType == expected.returnType &&
                actual.parameterTypes == expected.parameterTypes

        /** @return Exact known shape and root roles, never inferred from incoming argument objects. */
        private fun declaration(name: String, result: String, vararg parameters: String,
            roots: Set<Int> = emptySet(), owner: String = SESSION): SessionMethod =
            SessionMethod(name, result, parameters.toList(), roots, owner,
                parameters.indices.filter { parameters[it] == WINDOW && owner == SESSION }.toSet())

        /** @return Full method equality against a source-pinned declaration. */
        internal fun matches(method: Method, expected: SessionMethod): Boolean = sameShape(shape(method), expected)

        /** @return Exact instance method on a fixed owner, not an inherited name-only match. */
        private fun instanceMethod(owner: Class<*>, name: String, result: String, vararg parameters: Class<*>): Method =
            owner.getDeclaredMethod(name, *parameters).apply {
                require(declaringClass === owner && returnType.name == result && !Modifier.isStatic(modifiers)) { "Unknown $owner.$name" }
                isAccessible = true
            }

        /** @return Exact static method on a fixed owner. */
        private fun staticMethod(owner: Class<*>, name: String, result: String, vararg parameters: Class<*>): Method =
            owner.getDeclaredMethod(name, *parameters).apply {
                require(declaringClass === owner && returnType.name == result && Modifier.isStatic(modifiers)) { "Unknown $owner.$name" }
                isAccessible = true
            }

        /** @return Exact generated Binder conversion without invoking it during preflight. */
        private fun asInterface(stub: Class<*>, owner: Class<*>): Method =
            staticMethod(stub, "asInterface", owner.name, IBinder::class.java)

        /** @return Fixed-owner instance field, accessible only after validating its metadata. */
        private fun field(owner: Class<*>, name: String): Field = owner.getDeclaredField(name).apply {
            require(declaringClass === owner && !Modifier.isStatic(modifiers)) { "Unknown $owner.$name field" }
            isAccessible = true
        }

        /** @return Exact typed instance field. */
        private fun typedField(owner: Class<*>, name: String, type: String): Field = field(owner, name).apply {
            require(this.type.name == type) { "Unknown $owner.$name type" }
        }

        /** @return Absent historical field or exact instance metadata, never a request-derived default. */
        private fun optionalField(owner: Class<*>, name: String): Field? =
            if (owner.declaredFields.none { it.name == name }) null else field(owner, name)

        /** @return Known static integer constant, without constructing a LayoutParams instance. */
        private fun constantOrNull(owner: Class<*>, name: String): Int? {
            if (owner.declaredFields.none { it.name == name }) return null
            return owner.getDeclaredField(name).run {
                require(type === Integer.TYPE && Modifier.isStatic(modifiers) && Modifier.isFinal(modifiers))
                isAccessible = true
                getInt(null)
            }
        }
    }
}
