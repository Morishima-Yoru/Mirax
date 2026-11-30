package me.trinitrix.mirax.gesture

import android.annotation.SuppressLint
import android.os.IBinder
import android.os.IInterface
import android.os.Looper
import android.os.Message
import android.util.Log
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import java.lang.reflect.Proxy

/**
 * Own-G after-dispatch cleanup for the exact source-fenced window-control item contract.
 *
 * Only G installs an observer, before S1. Structural H preflight never reads its observer slot.
 * A null schema denotes the positively fenced direct route, never an absent-class fallback.
 *
 * @param schema Locally resolved observed schema, or the proven direct route.
 * @param onFailure Retires only the already-guarded dedicated G, outside ownership locks.
 */
internal class ManagedWindowControls private constructor(
    private val schema: Schema?,
    private val onFailure: (String) -> Unit,
) {
    private val ownership = ManagedWindowControlOwnership<IBinder>()
    private var observer: Proxy? = null

    /** @return Whether G main still owns its observer slot; callers must run this on G main. */
    fun isOwnedObserverStillInstalled(): Boolean {
        check(Looper.myLooper() === Looper.getMainLooper()) { "Control ownership check requires G main" }
        val exactSchema = schema ?: return true
        val exactObserver = observer ?: return false
        return exactSchema.observerField.get(null) === exactObserver
    }

    /** @return The single R1 pin, only after a fresh observer check on G main. */
    fun pinRoot(relay: IBinder): Boolean = isOwnedObserverStillInstalled() && ownership.pin(relay)

    /** Keeps the observer and pinned R1 until own G exits, so queued owned copies still release. */
    fun close() = ownership.close()

    /** Installs only into an empty slot, without chaining or restoring another observer. */
    private fun installObserver() {
        val exactSchema = requireNotNull(schema)
        check(exactSchema.observerField.get(null) == null) { "G already has a Looper observer" }
        val exactObserver = Proxy.newProxyInstance(
            exactSchema.observerType.classLoader,
            arrayOf(exactSchema.observerType),
        ) { proxy, method, arguments ->
            // InvocationHandler's Object[] stays inferred at this one reflection boundary.
            when {
                method.declaringClass == exactSchema.objectType -> when (method.name) {
                    "equals" -> proxy === arguments?.getOrNull(0)
                    "hashCode" -> System.identityHashCode(proxy)
                    "toString" -> "MiraxManagedWindowControls.Observer"
                    else -> null
                }
                method == exactSchema.dispatchStarting -> null
                else -> {
                    try {
                        check(method == exactSchema.dispatched || method == exactSchema.threwException) {
                            "Unexpected Looper observer method: $method"
                        }
                        if (Looper.myLooper() === Looper.getMainLooper()) {
                            val message = arguments?.getOrNull(1) as? Message
                                ?: error("Observer did not supply Message")
                            releaseAfterDispatch(message, exactSchema)
                        }
                    } catch (error: Throwable) {
                        try {
                            retireAfterCleanupFailure(error)
                        } finally {
                            // Even retirement/logging failure must not replace Looper's original exception.
                            return@newProxyInstance null
                        }
                    }
                    null
                }
            }
        } as Proxy
        observer = exactObserver
        check(exactSchema.observerField.get(null) == null) { "G observer slot changed during installation" }
        exactSchema.setObserver.invoke(null, exactObserver)
        check(isOwnedObserverStillInstalled()) { "G control observer was not installed" }
    }

    /** Releases only the exact own-R1 item's G-local array after normal or exceptional dispatch. */
    private fun releaseAfterDispatch(message: Message, exactSchema: Schema) {
        val transaction = message.obj ?: return
        if (transaction.javaClass !== exactSchema.transactionType) return
        val items = exactSchema.transactionItems.invoke(transaction) as? List<*>
            ?: error("ClientTransaction did not retain its item list")
        for (item in items) {
            if (item == null) continue
            val resize = exactSchema.resizePayload
            if (resize != null && item.javaClass === resize.itemType) {
                resize.releaseAfterDispatch(item, ownership)
                continue
            }
            if (item.javaClass !== exactSchema.controlsItemType) continue
            val window = exactSchema.windowField.get(item) as? IInterface
                ?: error("Window transaction has no IWindow interface")
            ownership.releaseAfterDispatch(window.asBinder()) {
                val controls = requireNotNull(exactSchema.controlsField.get(item))
                check(controls.javaClass === exactSchema.controlsArrayType) { "Unexpected controls array class" }
                exactSchema.release.invoke(controls)
            }
        }
    }

    /** Logs original reflection/release causes and never replaces an original dispatch exception. */
    private fun retireAfterCleanupFailure(error: Throwable) {
        try {
            Log.e(TAG, "Own-G after-dispatch control cleanup failed; retiring own G", error)
            onFailure("managed-control-cleanup-failed")
        } catch (retirementError: Throwable) {
            Log.e(TAG, "Own-G retirement failed during observer cleanup", retirementError)
        }
    }

    /** Exact observed schema; only a known compact callback requires the additional resize payload. */
    internal class Schema(compactResize: Boolean) {
        val objectType: Class<*> = GesturePlatformContract.platformClass("java.lang.Object")
        val observerType: Class<*> = GesturePlatformContract.platformClass("android.os.Looper\$Observer")
        val transactionType: Class<*> = GesturePlatformContract.platformClass("android.app.servertransaction.ClientTransaction")
        private val windowItemType: Class<*> = GesturePlatformContract.platformClass("android.app.servertransaction.WindowStateTransactionItem")
        val controlsItemType: Class<*> = GesturePlatformContract.platformClass("android.app.servertransaction.WindowStateInsetsControlChangeItem")
        val controlsArrayType: Class<*> = GesturePlatformContract.platformClass("android.view.InsetsSourceControl\$Array")
        private val windowType: Class<*> = GesturePlatformContract.platformClass("android.view.IWindow")
        val dispatchStarting: Method = instanceMethod(observerType, "messageDispatchStarting", objectType)
        val dispatched: Method = instanceMethod(
            observerType, "messageDispatched", Void.TYPE, objectType, Message::class.java,
        )
        val threwException: Method = instanceMethod(
            observerType, "dispatchingThrewException", Void.TYPE, objectType, Message::class.java, Exception::class.java,
        )
        // Accessed only after HiddenApiBypass exemptions in GesturePlatformContract.resolve.
        @SuppressLint("BlockedPrivateApi")
        val observerField: Field = Looper::class.java.getDeclaredField("sObserver").apply {
            check(type === observerType && Modifier.isPrivate(modifiers) && Modifier.isStatic(modifiers) &&
                !Modifier.isFinal(modifiers)) { "Unexpected Looper.sObserver schema" }
            isAccessible = true
        }
        val setObserver: Method = Looper::class.java.getDeclaredMethod("setObserver", observerType).apply {
            check(returnType === Void.TYPE && Modifier.isPublic(modifiers) && Modifier.isStatic(modifiers)) {
                "Unexpected Looper.setObserver schema"
            }
            isAccessible = true
        }
        val transactionItems: Method = instanceMethod(transactionType, "getTransactionItems", List::class.java)
        val windowField: Field = itemField(windowItemType, "mWindow", windowType)
        val controlsField: Field = itemField(controlsItemType, "mActiveControls", controlsArrayType)
        val release: Method = instanceMethod(controlsArrayType, "release", Void.TYPE)
        val resizePayload: ResizePayload? = if (compactResize) ResizePayload(windowField, release) else null

        init {
            check(acceptsFieldPair(windowField.modifiers, controlsField.modifiers)) { "Unknown complete control field pair" }
            check(observerType.isInterface && observerType.declaringClass === Looper::class.java &&
                observerType.declaredMethods.size == 3) { "Unexpected Looper.Observer interface" }
            check(controlsItemType.superclass === windowItemType && Modifier.isAbstract(windowItemType.modifiers)) {
                "Unexpected window transaction hierarchy"
            }
            check(windowType.isInterface && IInterface::class.java.isAssignableFrom(windowType)) {
                "Unexpected IWindow interface"
            }
        }

        /** @return An exact public instance method, never a permissive name-only lookup. */
        private fun instanceMethod(
            owner: Class<*>,
            name: String,
            result: Class<*>,
            vararg parameters: Class<*>,
        ): Method = owner.getDeclaredMethod(name, *parameters).apply {
            check(returnType === result && Modifier.isPublic(modifiers) && !Modifier.isStatic(modifiers)) {
                "Unexpected $owner.$name schema"
            }
            isAccessible = true
        }

        /** @return Exact owner/type; modifiers are checked together as a complete source-proven pair. */
        private fun itemField(owner: Class<*>, name: String, expectedType: Class<*>): Field =
            owner.getDeclaredField(name).apply {
                check(declaringClass === owner && type === expectedType && !Modifier.isStatic(modifiers)) {
                    "Unexpected $owner.$name schema"
                }
                isAccessible = true
            }
    }

    /**
     * Exact conditional compact-resize payload, not a claim that the standard sender produces controls.
     *
     * @param windowField Already resolved base item root; compact ownership requires private-final.
     * @param release Exact platform Array release method shared with the control-change path.
     */
    internal class ResizePayload(private val windowField: Field, private val release: Method) {
        val itemType: Class<*> = GesturePlatformContract.platformClass("android.app.servertransaction.WindowStateResizeItem")
        private val resultType = GesturePlatformContract.platformClass("android.view.WindowRelayoutResult")
        private val arrayType = GesturePlatformContract.platformClass("android.view.InsetsSourceControl\$Array")
        private val layoutField = itemType.getDeclaredField("mLayout")
        private val activeControlsField = resultType.getDeclaredField("activeControls")

        init {
            validateResizeFields(windowField, layoutField, activeControlsField)
            check(itemType.superclass === windowField.declaringClass && Modifier.isAbstract(windowField.declaringClass.modifiers)) {
                "Unexpected compact resize transaction hierarchy"
            }
            check(release.declaringClass === arrayType && release.name == "release" && release.parameterCount == 0 &&
                release.returnType === Void.TYPE && Modifier.isPublic(release.modifiers) && !Modifier.isStatic(release.modifiers)) {
                "Unexpected compact controls release method"
            }
            listOf(windowField, layoutField, activeControlsField).forEach { it.isAccessible = true }
        }

        /**
         * @param item Exact retained ResizeItem after normal or exceptional G main dispatch.
         * @param ownership Existing own-R1 pin, retained through late-close dispatch.
         * @return Whether this was the pinned root; null arrays are an owned no-op.
         */
        fun <ItemT> releaseAfterDispatch(item: ItemT, ownership: ManagedWindowControlOwnership<IBinder>): Boolean {
            if (item == null || item.javaClass !== itemType) return false
            val window = windowField.get(item) as? IInterface ?: error("Resize transaction has no IWindow interface")
            return ownership.releaseAfterDispatch(window.asBinder()) {
                // Pin verification precedes every nested payload read; foreign/H copies are never touched.
                val layout = requireNotNull(layoutField.get(item)) { "Resize transaction has no layout" }
                check(layout.javaClass === resultType) { "Unexpected compact layout class" }
                val controls = activeControlsField.get(layout)
                if (controls != null) {
                    check(controls.javaClass === arrayType) { "Unexpected compact controls array class" }
                    release.invoke(controls)
                }
            }
        }
    }

    companion object {
        private const val TAG = "MiraxManagedControls"

        /** @return Normally returns only for all three exact source-proven compact payload fields. */
        internal fun validateResizeFields(window: Field, layout: Field, controls: Field) {
            require(acceptsResizeFieldModifiers(window.modifiers, layout.modifiers, controls.modifiers)) {
                "Unknown compact resize field modifiers"
            }
            require(window.declaringClass === GesturePlatformContract.platformClass("android.app.servertransaction.WindowStateTransactionItem") &&
                window.name == "mWindow" && window.type === GesturePlatformContract.platformClass("android.view.IWindow")) {
                "Unknown compact resize root field"
            }
            require(layout.declaringClass === GesturePlatformContract.platformClass("android.app.servertransaction.WindowStateResizeItem") &&
                layout.name == "mLayout" && layout.type === GesturePlatformContract.platformClass("android.view.WindowRelayoutResult")) {
                "Unknown compact resize layout field"
            }
            require(controls.declaringClass === GesturePlatformContract.platformClass("android.view.WindowRelayoutResult") &&
                controls.name == "activeControls" && controls.type === GesturePlatformContract.platformClass("android.view.InsetsSourceControl\$Array")) {
                "Unknown compact resize controls field"
            }
        }

        /** @return Only the complete private-final/private-final/public-mutable compact payload tuple. */
        internal fun acceptsResizeFieldModifiers(window: Int, layout: Int, controls: Int): Boolean =
            window == (Modifier.PRIVATE or Modifier.FINAL) && layout == (Modifier.PRIVATE or Modifier.FINAL) && controls == Modifier.PUBLIC

        /** @return Only the complete A15 mutable or A16 immutable field-modifier pair. */
        internal fun acceptsFieldPair(windowModifiers: Int, controlsModifiers: Int): Boolean =
            (windowModifiers == (Modifier.PRIVATE or Modifier.FINAL) &&
                controlsModifiers == (Modifier.PRIVATE or Modifier.FINAL)) ||
                (windowModifiers == Modifier.PRIVATE && controlsModifiers == Modifier.PUBLIC)

        /**
         * @param schema G's independently resolved source-fenced ownership contract.
         * @param onFailure Dedicated G retirement, never H/W or a process-tree operation.
         * @return Installed bridge, or logged unavailable before S1/add on unsupported schema/slot.
         */
        fun install(schema: Schema?, onFailure: (String) -> Unit): ManagedWindowControls? {
            return try {
                check(Looper.myLooper() === Looper.getMainLooper()) { "Bridge installation requires G main" }
                ManagedWindowControls(schema, onFailure).apply { if (schema != null) installObserver() }
            } catch (error: Exception) {
                Log.e(TAG, "Control bridge schema/slot unavailable before S1 open", error)
                null
            } catch (error: LinkageError) {
                Log.e(TAG, "Control bridge hidden-API linkage unavailable before S1 open", error)
                null
            }
        }
    }
}
