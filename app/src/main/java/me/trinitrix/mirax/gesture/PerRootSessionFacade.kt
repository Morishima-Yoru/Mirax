package me.trinitrix.mirax.gesture

import android.os.IBinder
import android.os.IInterface
import android.os.SystemClock
import android.util.Log
import java.lang.reflect.InvocationHandler
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Proxy

/**
 * H-local per-root facade. Only ADD uses W; all other exact operations use fixed S1 as ordinary H.
 * Non-root geometry, activity/drag tokens and OUT objects retain their original identity and value.
 */
internal class PerRootSessionFacade private constructor(
    private val contract: GesturePlatformContract.Session,
    private val fixedSession: IInterface,
) {
    private val sessionType = contract.owner
    private val windowType = GesturePlatformContract.platformClass(GesturePlatformContract.WINDOW).asSubclass(IInterface::class.java)

    @Volatile
    private var route: BoundRoute? = null

    /** Platform proxy with lifetime-stable fixed S1 Binder identity. */
    val session: IInterface = createProxy()

    /** Immutable route published only after all type/Binder checks. */
    private class BoundRoute(
        val clientBinder: IBinder,
        val relayBinder: IBinder,
        val canonicalRelay: IInterface,
        val addGate: IInterface,
    )

    /**
     * Binds exactly once, without holding a lock across Binder work.
     *
     * @param clientWindow This root's genuine platform IWindow.
     * @param canonicalRelay The exact W-returned R1.
     * @param addGate The W-owned add-only platform session interface.
     */
    fun bind(clientWindow: IInterface, canonicalRelay: IInterface, addGate: IInterface) {
        require(windowType.isInstance(clientWindow) && windowType.isInstance(canonicalRelay))
        require(sessionType.isInstance(addGate))
        val clientBinder = requireNotNull(clientWindow.asBinder())
        val relayBinder = requireNotNull(canonicalRelay.asBinder())
        requireNotNull(addGate.asBinder())
        val boundRoute = BoundRoute(clientBinder, relayBinder, canonicalRelay, addGate)
        synchronized(this) {
            check(route == null) { "Per-root session is already bound" }
            route = boundRoute
        }
    }

    /** Exact owner/signature and the independently pinned root IWindow and root-token positions. */
    internal data class SessionMethod(
        val name: String,
        val returnType: String,
        val parameterTypes: List<String>,
        val rootTokenIndices: Set<Int> = emptySet(),
        val ownerName: String = GesturePlatformContract.SESSION,
        val rootWindowIndices: Set<Int> = emptySet(),
    )

    /** @return Exact per-operation proxy; startup validation already preceded any activation resource. */
    private fun createProxy(): IInterface {
        require(sessionType.isInterface && windowType.isInterface && sessionType.isInstance(fixedSession))
        val sessionBinder = requireNotNull(fixedSession.asBinder())
        val handler = InvocationHandler { proxy, method, arguments ->
            // Object[] remains inferred only at this platform reflection boundary.
            when {
                method.declaringClass.name == "java.lang.Object" -> when (method.name) {
                    "equals" -> proxy === arguments?.get(0)
                    "hashCode" -> System.identityHashCode(proxy)
                    "toString" -> "PerRootSessionFacade"
                    else -> throw UnsupportedOperationException(method.toString())
                }
                method.declaringClass == IInterface::class.java && method.name == "asBinder" &&
                    method.parameterCount == 0 && method.returnType == IBinder::class.java -> sessionBinder
                else -> {
                    val boundRoute = checkNotNull(route) { "Per-root session is not bound" }
                    val declaration = contract.classify(method)
                        ?: throw UnsupportedOperationException("Unsupported session declaration: $method")
                    val mapped = arguments?.clone() ?: emptyArray()
                    require(mapped.size == declaration.parameterTypes.size)
                    declaration.rootWindowIndices.forEach { index ->
                        val window = mapped[index] as? IInterface
                        if (window?.asBinder() != boundRoute.clientBinder) {
                            throw SecurityException("Foreign IWindow in ${method.name} at $index")
                        }
                        mapped[index] = boundRoute.canonicalRelay
                    }
                    declaration.rootTokenIndices.forEach { index ->
                        if (mapped[index] != boundRoute.clientBinder) {
                            throw SecurityException("Foreign root token in ${method.name} at $index")
                        }
                        mapped[index] = boundRoute.relayBinder
                    }
                    val isAdd = method.name == "addToDisplayAsUser"
                    if (isAdd && mapped[6] == null) throw SecurityException("Normal out InputChannel is required")
                    val traceFrameCall = method.name == "finishDrawing" || method.name.startsWith("relayout")
                    if (traceFrameCall) {
                        Log.d(TAG, "operation=${method.name} phase=begin elapsedMs=${SystemClock.elapsedRealtime()}")
                    }
                    try {
                        method.invoke(if (isAdd) boundRoute.addGate else fixedSession, *mapped)
                    } catch (error: InvocationTargetException) {
                        throw error.targetException
                    } finally {
                        if (traceFrameCall) {
                            Log.d(TAG, "operation=${method.name} phase=end elapsedMs=${SystemClock.elapsedRealtime()}")
                        }
                    }
                }
            }
        }
        return Proxy.newProxyInstance(sessionType.classLoader, arrayOf(sessionType), handler) as IInterface
    }

    companion object {
        private const val TAG = "PerRootSessionFacade"

        /** @return Unbound proxy using a locally resolved, complete operation contract. */
        fun prepare(contract: GesturePlatformContract.Session, fixedSession: IInterface): PerRootSessionFacade =
            PerRootSessionFacade(contract, fixedSession)

        /** @return Already-bound proxy for callers with all validated route identities. */
        fun create(contract: GesturePlatformContract.Session, fixedSession: IInterface, addGate: IInterface,
            clientWindow: IInterface, canonicalRelay: IInterface): IInterface =
            prepare(contract, fixedSession).apply { bind(clientWindow, canonicalRelay, addGate) }.session
    }
}
