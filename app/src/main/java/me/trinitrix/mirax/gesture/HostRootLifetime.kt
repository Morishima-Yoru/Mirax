package me.trinitrix.mirax.gesture

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.os.Handler
import android.os.IBinder
import android.os.IInterface
import android.os.Looper
import android.util.Log
import android.view.Display
import android.view.Gravity
import android.view.View
import android.view.ViewParent
import android.view.WindowManager
import me.trinitrix.mirax.gesture.internal.GestureProtectionController
import me.trinitrix.mirax.gesture.internal.GestureProtectionController.RetirementTrace.Point
import java.lang.reflect.InvocationTargetException
import java.util.concurrent.CancellationException
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.atomic.AtomicReference

/**
 * Owns exactly one H WindowContext/root on its creating Looper, not the W/G activation.
 *
 * The coordinator supplies already paired S1 and exact active W/lease/G/lifetime capabilities.
 * It must independently retire those capabilities on failure/close, maintain pulses, and retain
 * this handle while cooperative root cleanup or late platform control callbacks remain possible.
 * ATTACHED means only that setView returned, never protection Active or native-copy quiescence.
 */
internal class HostRootLifetime internal constructor(
    private val sessionContract: GesturePlatformContract.Session,
    private val fixedSession: IInterface,
    private val watchdog: IGestureLeaseService,
    private val lease: IBinder,
    private val broker: IManagedSessionBroker,
    private val managedLifetime: IBinder,
    private val boundary: Boundary,
    private val retirementTrace: GestureProtectionController.RetirementTrace? = null,
) {
    /** Local ownership progress only; CLOSED does not certify W/G or native FD/RT copy cleanup. */
    enum class State { NEW, PREPARING, ATTACHING, ATTACHED, CLOSE_PENDING, CLOSED, CLEANUP_FAILED }

    /** The product content factory lost the exact admission it was preparing. */
    internal class AdmissionRevoked : CancellationException("Protection admission revoked")

    /** The lifetime itself observed already committed close intent during startup. */
    internal class ClosedDuringPreparation : CancellationException("Host root closed during preparation/attachment")

    /** Native/Looper boundary consumed by this lifetime and its actual four-argument root builder. */
    internal interface Boundary {
        val hasContext: Boolean
        val hasRoot: Boolean
        val clientWindow: IInterface
        val windowToken: IBinder?
        val contextToken: IBinder

        /** @return Whether execution is on this root's captured, non-null Looper. */
        fun isOwnerThread(): Boolean

        /** @return Whether the synchronous owner queue accepted this continuation, never inline. */
        fun post(action: Runnable): Boolean

        /** Creates owned context/attributes/root/content, retaining each acquired resource on failure. */
        fun prepare(session: IInterface)

        /** @return The platform IWindow for the exact W-returned canonical Binder. */
        fun windowFromBinder(binder: IBinder): IInterface

        /** @return The platform IWindowSession for the exact W-returned gate Binder. */
        fun sessionFromBinder(binder: IBinder): IInterface

        /** Calls only this root's normal setView with its own content and applied attributes. */
        fun attach()

        /** @return True if die(true) queued MSG_DIE; false if the synchronous call completed. */
        fun die(): Boolean

        /** @return Conservative local detach flags, not a native callback/control-copy fence. */
        fun isRootDetached(): Boolean

        /** Platform root retained for late callbacks. Read it on the owner thread. */
        val ownedRoot: ViewParent?
            get() = null

        /** Calls release on the exact created WindowContext, including detachIfNeeded then destroy. */
        fun releaseContext()
    }

    private val phase = AtomicReference(State.NEW)
    private val settled = AtomicReference<Runnable?>(null)
    private var preparing = false
    private var closeStarted = false
    private var contextReleaseAttempted = false

    @Volatile
    private var firstFailure: Throwable? = null

    /** Exact received route, including a late registration reply after terminal intent. */
    @Volatile
    var registeredRoute: IWindowRoute? = null
        private set

    /** Current local ownership state; no state in this class grants activation. */
    val state: State get() = phase.get()

    /** First observed error with subsequent cleanup errors suppressed, preserving original causes. */
    val failure: Throwable? get() = firstFailure

    /**
     * Owner-thread probe invoked after detach and before [State.CLOSED].
     * Null in production. A test may retain the real root and publish an immutable snapshot.
     */
    @Volatile
    internal var retirementProbe: ((ViewParent) -> Unit)? = null

    /** Whether terminal intent has been recorded, even while a synchronous registration is blocked. */
    val isCloseRequested: Boolean
        get() = when (phase.get()) {
            State.CLOSE_PENDING, State.CLOSED, State.CLEANUP_FAILED -> true
            else -> false
        }

    /**
     * Constructs, registers, obtains READY, binds once, then attaches on the owner Looper.
     *
     * @return Local attachment result only. Failure retires admission and attempts owned cleanup;
     * the caller still owns W/G/lease retirement, including failures with no registration reply.
     */
    fun start(): Result<Unit> {
        if (!boundary.isOwnerThread()) return reject("start requires the owning H Looper")
        if (!phase.compareAndSet(State.NEW, State.PREPARING)) return reject("Host root cannot be reused: $state")
        preparing = true
        try {
            val result = runCatching<Unit> {
                val facade = PerRootSessionFacade.prepare(sessionContract, fixedSession)
                requirePreparing()
                boundary.prepare(facade.session)
                requirePreparing()
                val client = boundary.clientWindow
                val route = requireNotNull(watchdog.registerWindowRoute(
                    lease, requireNotNull(client.asBinder()), boundary.windowToken, boundary.contextToken,
                )) { "Window route registration unavailable" }
                registeredRoute = route
                requirePreparing()
                val canonical = requireNotNull(route.getCanonicalWindow()) { "Canonical window unavailable" }
                requirePreparing()
                val gateBinder = requireNotNull(route.getAddGate()) { "Add gate unavailable" }
                requirePreparing()
                check(broker.prepareWindowRoute(managedLifetime, canonical)) { "Managed root READY rejected" }
                requirePreparing()
                val relay = boundary.windowFromBinder(canonical)
                requirePreparing()
                val gate = boundary.sessionFromBinder(gateBinder)
                requirePreparing()
                facade.bind(client, relay, gate)
                // This CAS arbitrates terminal receipt against admission; no lock spans setView.
                if (!phase.compareAndSet(State.PREPARING, State.ATTACHING)) throw ClosedDuringPreparation()
                boundary.attach()
                if (!phase.compareAndSet(State.ATTACHING, State.ATTACHED)) throw ClosedDuringPreparation()
            }
            val error = result.exceptionOrNull() ?: return result
            val cause = originalCause(error)
            if (cause !is AdmissionRevoked) recordFailure(cause)
            requestClose()
            return Result.failure(cause)
        } finally {
            preparing = false
            if (isCloseRequested) closeOnOwner()
        }
    }

    /**
     * Records terminal intent immediately. Native teardown runs only on the owner Looper, which may
     * run die inline. Coordinator fan-out must use [enqueueClose].
     *
     * @param whenSettled Callback after a terminal state is visible. It may run synchronously on an
     * off-owner caller if already [State.CLOSED] or [State.CLEANUP_FAILED], or if posting fails.
     * It must be thread-safe and must not access owner-confined resources.
     * @return Whether the request was accepted without an observed error, not completed disposal.
     * A rejected post leaves ownership/failure visible; it never reports CLOSED.
     */
    fun requestClose(whenSettled: Runnable? = null): Result<Unit> {
        if (whenSettled != null) settled.compareAndSet(null, whenSettled)
        if (!markClosePending()) return observedResult()
        if (boundary.isOwnerThread()) closeOnOwner() else postOwner(Runnable { closeOnOwner() })
        return observedResult()
    }

    /**
     * Records the same [State.CLOSE_PENDING] intent as [requestClose] and always queues teardown.
     * The owner thread does not run die here, so a root-lane terminal can still dispatch peers.
     * No settle callback: a listener here would run before the post and could block peer fan-out.
     *
     * @return Whether the request was accepted without an observed error, not completed disposal.
     * A rejected post stays [State.CLEANUP_FAILED] and is never reported as [State.CLOSED].
     */
    fun enqueueClose(): Result<Unit> {
        if (!markClosePending()) return observedResult()
        postOwner(Runnable { closeOnOwner() })
        return observedResult()
    }

    /** @return False when intent was already recorded. A finished phase notifies any stored callback. */
    private fun markClosePending(): Boolean {
        while (true) {
            val previous = phase.get()
            if (previous == State.CLOSED || previous == State.CLEANUP_FAILED) {
                notifySettled()
                return false
            }
            if (previous == State.CLOSE_PENDING) return false
            if (phase.compareAndSet(previous, State.CLOSE_PENDING)) {
                retirementTrace?.mark(Point.ROOT_CLOSE_CAS)
                return true
            }
        }
    }

    /**
     * Posts [action] to the owner looper and passes the retained root there.
     *
     * @return False when no root exists or the owner queue rejects the post.
     */
    internal fun inspect(action: (ViewParent) -> Unit): Boolean {
        if (!boundary.hasRoot) return false
        return boundary.post(Runnable {
            val owned = boundary.ownedRoot ?: return@Runnable
            action(owned)
        })
    }

    /** Rejects a late reply without invoking another target or admitting an attachment. */
    private fun requirePreparing() {
        if (phase.get() != State.PREPARING) throw ClosedDuringPreparation()
    }

    /** Attempts normal die exactly once, keeping the strong root and platform handlers intact. */
    private fun closeOnOwner() {
        if (!checkOwner()) return
        if (preparing || closeStarted) return
        closeStarted = true
        if (!boundary.hasRoot) {
            finishClose()
            return
        }
        val died = runCatching {
            retirementTrace?.mark(Point.DIE_ENTER)
            try {
                boundary.die()
            } finally {
                retirementTrace?.mark(Point.DIE_EXIT)
            }
        }
        val error = died.exceptionOrNull()
        if (error != null) recordFailure(originalCause(error))
        if (died.getOrNull() == true) {
            // Same synchronous queue, after MSG_DIE; this is not a native-copy drain marker.
            postOwner(Runnable { finishClose() })
        } else {
            finishClose()
        }
    }

    /** Releases context only after synchronous teardown or the deferred owned-root continuation. */
    private fun finishClose() {
        if (!checkOwner()) return
        val detached = runCatching { !boundary.hasRoot || boundary.isRootDetached() }
        val detachError = detached.exceptionOrNull()
        if (detachError != null) {
            cleanupFailed(originalCause(detachError))
            return
        }
        if (detached.getOrNull() != true) {
            cleanupFailed(IllegalStateException("Owned root teardown incomplete; WindowContext retained"))
            return
        }
        if (boundary.hasContext && !contextReleaseAttempted) {
            contextReleaseAttempted = true
            val releaseError = runCatching {
                retirementTrace?.mark(Point.CONTEXT_RELEASE_ENTER)
                try {
                    boundary.releaseContext()
                } finally {
                    retirementTrace?.mark(Point.CONTEXT_RELEASE_EXIT)
                }
            }.exceptionOrNull()
            if (releaseError != null) {
                cleanupFailed(originalCause(releaseError))
                return
            }
        }
        val probe = retirementProbe
        val owned = boundary.ownedRoot
        if (probe != null && owned != null) {
            val probeError = runCatching { probe(owned) }.exceptionOrNull()
            if (probeError == null) retirementTrace?.mark(Point.FULL_PROBE_COMPLETION)
            if (probeError != null) {
                cleanupFailed(originalCause(probeError))
                return
            }
        }
        // Rejected owner post already published CLEANUP_FAILED; later die must not hide that receipt.
        phase.compareAndSet(State.CLOSE_PENDING, State.CLOSED)
        notifySettled()
    }

    /** Delivers the stored settle callback after a terminal state is visible, possibly off-owner. */
    private fun notifySettled() {
        val listener = settled.getAndSet(null) ?: return
        val error = runCatching { listener.run() }.exceptionOrNull()
        if (error != null) recordFailure(originalCause(error))
    }

    /** Enqueues only this lifetime's callback without queue interception, draining, or thread control. */
    private fun postOwner(action: Runnable) {
        val posted = runCatching {
            retirementTrace?.mark(Point.ROOT_OWNER_POST_ENTER)
            try {
                boundary.post(Runnable {
                    retirementTrace?.mark(Point.ROOT_OWNER_CALLBACK_ENTER)
                    if (checkOwner()) action.run()
                })
            } finally {
                retirementTrace?.mark(Point.ROOT_OWNER_POST_EXIT)
            }
        }
        val error = posted.exceptionOrNull()
        if (error != null) cleanupFailed(originalCause(error))
        else if (posted.getOrNull() != true) cleanupFailed(RejectedExecutionException("Owner Looper rejected root cleanup"))
    }

    /** @return Whether native cleanup may run on this call's owner thread. */
    private fun checkOwner(): Boolean {
        if (boundary.isOwnerThread()) return true
        cleanupFailed(IllegalStateException("Root cleanup dispatched outside owning H Looper"))
        return false
    }

    /** Publishes incomplete ownership without claiming that a post or peer closure freed resources. */
    private fun cleanupFailed(error: Throwable) {
        recordFailure(error)
        phase.set(State.CLEANUP_FAILED)
        notifySettled()
    }

    /** Preserves the first cause and every best-effort cleanup failure; no IPC occurs under the lock. */
    private fun recordFailure(error: Throwable) {
        Log.e(TAG, "Host root lifetime failure", error)
        synchronized(this) {
            val previous = firstFailure
            if (previous == null) firstFailure = error
            else if (previous !== error) previous.addSuppressed(error)
        }
    }

    /** @return Logged invalid API use without constructing/replacing a root. */
    private fun reject(message: String): Result<Unit> {
        val error = IllegalStateException(message)
        Log.e(TAG, message, error)
        return Result.failure(error)
    }

    /** @return Observed request result, distinct from local/native disposal completion. */
    private fun observedResult(): Result<Unit> = firstFailure?.let { Result.failure(it) } ?: Result.success(Unit)

    companion object {
        private const val TAG = "HostRootLifetime"

        /** @return Original platform cause rather than the reflection invocation wrapper. */
        private fun originalCause(error: Throwable): Throwable {
            var cause = error
            while (cause is InvocationTargetException) cause = cause.targetException ?: break
            return cause
        }

        /**
         * Allocates an unstarted handle on a non-null current H Looper; opens no Session or lease.
         *
         * @param applicationContext H's own application context, not an Activity/display wrapper.
         * @param fixedSession Exact already-paired ordinary S1 supplied by the coordinator.
         * @param watchdog Exact activated W interface.
         * @param lease Its existing opaque H lease.
         * @param broker Exact activated G broker.
         * @param managedLifetime Its existing managed lifetime.
         * @param platform H's complete local preflight result, never received over IPC.
         * @param windowToken Optional genuine coordinator-owned token; never synthesized here.
         * @param retirementTrace Optional bounded primitive-only diagnostics, null in production.
         * @param contentFactory Plain, unparented non-DecorView content using the supplied own context.
         * Invoked on this Looper only. It must not touch an Activity, UIBC, or MAIN-confined view.
         * Later input on this looper copies MotionEvent fields and posts the existing mapping to MAIN.
         * Events after [isCloseRequested] must not revive the closed owner.
         * @return A handle whose start/cleanup native operations belong to this Looper.
         */
        fun create(
            applicationContext: Context,
            fixedSession: IInterface,
            watchdog: IGestureLeaseService,
            lease: IBinder,
            broker: IManagedSessionBroker,
            managedLifetime: IBinder,
            platform: GesturePlatformContract,
            windowToken: IBinder? = null,
            retirementTrace: GestureProtectionController.RetirementTrace? = null,
            contentFactory: (Context) -> View,
        ): Result<HostRootLifetime> = runCatching {
            val owner = requireNotNull(Looper.myLooper()) { "H root requires an owning Looper" }
            require(applicationContext === applicationContext.applicationContext) { "Own application context required" }
            require(applicationContext.packageName == WindowAddGatePolicy.EXPECTED_PACKAGE_NAME) { "Foreign application context" }
            HostRootLifetime(platform.session, fixedSession, watchdog, lease, broker, managedLifetime,
                AndroidRootBoundary(applicationContext, owner, windowToken, contentFactory, platform), retirementTrace)
        }.onFailure { Log.e(TAG, "Host root allocation unavailable", originalCause(it)) }
    }

    /** Exact platform objects only; the root remains strongly retained for normal late callbacks. */
    private class AndroidRootBoundary(
        private val applicationContext: Context,
        private val owner: Looper,
        private val suppliedWindowToken: IBinder?,
        private val contentFactory: (Context) -> View,
        private val platform: GesturePlatformContract,
    ) : Boundary {
        private val handler = Handler(owner)
        private var context: Context? = null
        private var root: ViewParent? = null
        private var attrs: WindowManager.LayoutParams? = null
        private var content: View? = null
        private var client: IInterface? = null
        private var appliedContextToken: IBinder? = null

        override val hasContext: Boolean get() = context != null
        override val hasRoot: Boolean get() = root != null
        override val ownedRoot: ViewParent? get() = root
        override val clientWindow: IInterface get() = requireNotNull(client)
        override val windowToken: IBinder? get() = requireNotNull(attrs).token
        override val contextToken: IBinder get() = requireNotNull(appliedContextToken)

        override fun isOwnerThread(): Boolean = Looper.myLooper() === owner

        override fun post(action: Runnable): Boolean = handler.post(action)

        @SuppressLint("WrongConstant")
        override fun prepare(session: IInterface) {
            check(isOwnerThread())
            val display = requireNotNull(applicationContext.getSystemService(DisplayManager::class.java)
                ?.getDisplay(Display.DEFAULT_DISPLAY)) { "Default display unavailable" }
            check(display.displayId == Display.DEFAULT_DISPLAY && display.isValid) { "Foreign or invalid display" }
            val ownContext = applicationContext.createWindowContext(display, WindowAddGatePolicy.PANEL_TYPE, null)
            context = ownContext
            check(ownContext.javaClass.name == "android.window.WindowContext") { "Foreign WindowContext implementation" }
            check(ownContext.display.displayId == Display.DEFAULT_DISPLAY) { "Foreign WindowContext display" }
            check(platform.root.contextWindowType.invoke(ownContext) == WindowAddGatePolicy.PANEL_TYPE) { "WindowContext type mismatch" }
            val attributes = WindowManager.LayoutParams(
                -1, -1, WindowAddGatePolicy.PANEL_TYPE, WindowAddGatePolicy.FEATURE_FLAGS, PixelFormat.TRANSLUCENT,
            ).apply {
                title = WindowAddGatePolicy.FEATURE_TITLE
                packageName = WindowAddGatePolicy.EXPECTED_PACKAGE_NAME
                gravity = Gravity.FILL
                layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
                setFitInsetsTypes(0)
                token = suppliedWindowToken
            }
            attrs = attributes
            // Keep all defaults; the source-fenced runtime root supplies its own normal mutations.
            val manager = requireNotNull(ownContext.getSystemService(WindowManager::class.java))
            check(manager.javaClass.name == "android.view.WindowManagerImpl") { "Foreign window manager" }
            platform.root.applyTokens.invoke(manager, attributes)
            val token = platform.root.contextToken.invoke(ownContext) as? IBinder ?: error("Own WindowContext token unavailable")
            check(attributes.token === suppliedWindowToken) { "Unexpected default window token" }
            check(platform.layout.fields.getValue("mWindowContextToken").get(attributes) === token) { "applyTokens context identity mismatch" }
            appliedContextToken = token
            root = platform.root.constructor.newInstance(ownContext, display, session,
                platform.root.layoutConstructor.newInstance()) as ViewParent
            client = platform.root.window.get(root) as? IInterface
                ?: error("Genuine root IWindow unavailable")
            check(Class.forName("android.view.IWindow").isInstance(client)) { "Foreign root window" }
            // contentFactory is root-looper only: plain WindowContext view, no Activity or UIBC call.
            content = contentFactory(ownContext)
            validateContent()
        }

        override fun windowFromBinder(binder: IBinder): IInterface {
            val window = platform.root.windowAsInterface.invoke(null, binder) as? IInterface ?: error("Canonical IWindow unavailable")
            check(window.asBinder() === binder) { "Canonical Binder identity changed" }
            return window
        }

        override fun sessionFromBinder(binder: IBinder): IInterface {
            val session = platform.root.sessionAsInterface.invoke(null, binder) as? IInterface ?: error("Add-gate IWindowSession unavailable")
            check(session.asBinder() === binder) { "Gate Binder identity changed" }
            return session
        }

        override fun attach() {
            check(isOwnerThread())
            validateContent()
            platform.root.setView.invoke(requireNotNull(root), requireNotNull(content), requireNotNull(attrs), null)
        }

        override fun die(): Boolean {
            check(isOwnerThread())
            return platform.root.die.invoke(requireNotNull(root), true) as Boolean
        }

        override fun isRootDetached(): Boolean {
            check(isOwnerThread())
            val ownedRoot = requireNotNull(root)
            return platform.root.removed.getBoolean(ownedRoot) &&
                !platform.root.added.getBoolean(ownedRoot) && platform.root.view.get(ownedRoot) == null
        }

        override fun releaseContext() {
            check(isOwnerThread())
            val ownedContext = requireNotNull(context)
            check(ownedContext.javaClass.name == "android.window.WindowContext") { "Cannot release foreign context" }
            platform.root.releaseContext.invoke(ownedContext)
        }

        /** Rejects foreign/parented/decorated content rather than relaxing the W gate's fixed shape. */
        private fun validateContent() {
            val view = requireNotNull(content)
            check(view.context === requireNotNull(context)) { "Content must use the exact own WindowContext" }
            check(view.parent == null) { "Content already has a parent" }
            check(!Class.forName("com.android.internal.policy.DecorView").isInstance(view)) { "DecorView is not admitted" }
            check(view.visibility == View.VISIBLE && view.elevation == 0f && view.translationZ == 0f) {
                "Content must preserve visible zero-surface-inset root defaults"
            }
        }
    }
}
