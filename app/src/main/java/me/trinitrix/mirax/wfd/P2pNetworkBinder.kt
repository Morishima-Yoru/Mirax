package me.trinitrix.mirax.wfd

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.system.Os
import android.system.OsConstants
import android.util.Log
import java.io.Closeable
import java.io.FileDescriptor
import java.lang.reflect.InvocationTargetException
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.Socket

/**
 * Reports local IPv4/device binding operations before a transport is used.
 *
 * Preserves the existing local TCP and Libcore/Os fallback order. A normal
 * operation return is not proof of the kernel route or public Network applicability.
 */
object P2pNetworkBinder {
    private const val TAG = "MiraxP2pBinder"

    /** @return The existing preferred P2P interface, without proving a route. */
    fun getActiveP2pInterface(): String? = when (val step = activeInterfaceMetadata()) {
        is P2pBindingStep.Value -> step.value
        else -> null
    }

    private fun activeInterfaceMetadata(): P2pBindingStep<String> {
        try {
            var p2pInterfaceWithAddress: String? = null
            var upP2pInterface: String? = null
            for (ni in NetworkInterface.getNetworkInterfaces().toList()) {
                val name = ni.name ?: continue
                if (!name.contains("p2p", ignoreCase = true)) {
                    continue
                }
                val hasIpv4Address = ni.inetAddresses.toList().any {
                    it is Inet4Address && !it.isLoopbackAddress
                }
                if (hasIpv4Address && ni.isUp) {
                    return P2pBindingStep.Value(name)
                }
                if (hasIpv4Address) {
                    p2pInterfaceWithAddress = name
                } else if (ni.isUp && upP2pInterface == null) {
                    upP2pInterface = name
                }
            }
            if (p2pInterfaceWithAddress != null) {
                Log.i(TAG, "using P2P interface with IPv4 before link-up: $p2pInterfaceWithAddress")
                return P2pBindingStep.Value(p2pInterfaceWithAddress)
            }
            return upP2pInterface?.let { P2pBindingStep.Value(it) }
                ?: unavailable("active P2P interface unavailable")
        } catch (err: Exception) {
            Log.w(TAG, "failed getting network interfaces", err)
            return unavailable("P2P interface metadata unavailable", err)
        }
    }

    /** Local IPv4 on the active P2P interface, or null when none is up yet. */
    fun localP2pAddress(): Inet4Address? = when (val step = localAddressMetadata()) {
        is P2pBindingStep.Value -> step.value
        else -> null
    }

    private fun localAddressMetadata(): P2pBindingStep<Inet4Address> {
        val name = when (val step = activeInterfaceMetadata()) {
            is P2pBindingStep.Value -> step.value
            is P2pBindingStep.Unavailable -> return step
            is P2pBindingStep.Failed -> return step
        }
        return try {
            val ni = NetworkInterface.getByName(name) ?: return unavailable("P2P interface $name disappeared")
            ni.inetAddresses.toList().filterIsInstance<Inet4Address>()
                .firstOrNull { !it.isLoopbackAddress }?.let { P2pBindingStep.Value(it) }
                ?: unavailable("local P2P IPv4 unavailable on $name")
        } catch (err: Exception) {
            Log.w(TAG, "localP2pAddress failed", err)
            unavailable("local P2P IPv4 metadata unavailable on $name", err)
        }
    }

    /** @return Local binding evidence for a TCP endpoint before connect. */
    fun bind(context: Context?, socket: Socket): P2pBindingResult =
        bind(NativePlatform(context, socket, socket))

    /** @return Local binding evidence without rebinding the UDP port. */
    fun bind(context: Context?, socket: DatagramSocket): P2pBindingResult =
        bind(NativePlatform(context, socket, null))

    /** Runs the same local/device attempt order with replaceable native operations. */
    internal fun <DescriptorT> bind(platform: P2pBindingPlatform<DescriptorT>): P2pBindingResult {
        if (platform.isConnected) {
            val cause = IllegalStateException("P2P binding requested after connect")
            return P2pBindingResult.Failure(cause, listOf(P2pBindingIssue("already connected: too late to bind", cause)))
        }
        val issues = mutableListOf<P2pBindingIssue>()
        fun incomplete(): P2pBindingResult {
            val cause = issues.firstOrNull { it.invoked }?.cause
            return if (cause != null) P2pBindingResult.Failure(cause, issues.toList())
                else P2pBindingResult.FallbackUnknown(issues.toList())
        }
        fun <T> observe(step: P2pBindingStep<T>): T? = when (step) {
            is P2pBindingStep.Value -> { issues.addAll(step.issues); step.value }
            is P2pBindingStep.Unavailable -> { issues.addAll(step.issues); null }
            is P2pBindingStep.Failed -> { issues.add(step.issue); null }
        }
        fun invoke(operation: String, call: () -> Unit): Boolean = try {
            call()
            true
        } catch (err: Exception) {
            observe(failed(operation, err))
            false
        }
        val local = observe(platform.localAddress())
        if (local != null && platform.isTcp && !platform.isBound) {
            if (invoke("local IPv4", { platform.bindLocal(local) })) {
                observe(platform.legacyConnectivity())?.let { invoke("optional legacy TCP Network.bindSocket", it) }
                return P2pBindingResult.KnownLocalSuccess("local IPv4", issues.toList())
            }
        }
        val name = observe(platform.activeInterface())
            ?: return incomplete()
        val fd = observe(platform.descriptor())
            ?: return incomplete()
        val libcore = observe(platform.libcoreOperation(fd, name))
        if (libcore != null && invoke("Libcore SO_BINDTODEVICE", libcore)) {
            return P2pBindingResult.KnownLocalSuccess("Libcore SO_BINDTODEVICE", issues.toList())
        }
        for (step in platform.osOperations(fd, name)) {
            val operation = observe(step)
            if (operation != null && invoke("Os SO_BINDTODEVICE", operation)) {
                return P2pBindingResult.KnownLocalSuccess("Os SO_BINDTODEVICE", issues.toList())
            }
        }
        return incomplete()
    }

    /** Existing native calls only; fixtures replace this port, never host discovery. */
    private class NativePlatform(
        private val context: Context?,
        private val target: Closeable,
        private val tcp: Socket?,
    ) : P2pBindingPlatform<FileDescriptor> {
        override val isTcp: Boolean get() = tcp != null
        override val isBound: Boolean get() = tcp?.isBound ?: (target as DatagramSocket).isBound
        override val isConnected: Boolean get() = tcp?.isConnected ?: (target as DatagramSocket).isConnected

        override fun localAddress(): P2pBindingStep<Inet4Address> = localAddressMetadata()

        override fun activeInterface(): P2pBindingStep<String> = activeInterfaceMetadata()

        override fun bindLocal(address: Inet4Address) {
            tcp?.bind(InetSocketAddress(address, 0))
        }

        override fun legacyConnectivity(): P2pBindingStep<() -> Unit> =
            tcp?.let { bindConnectivityManager(context, it) } ?: unavailable("legacy binding requires TCP")

        override fun descriptor(): P2pBindingStep<FileDescriptor> {
            val issues = mutableListOf<P2pBindingIssue>()
            try {
                val m = target.javaClass.getMethod("getFileDescriptor$")
                m.isAccessible = true
                val fd = m.invoke(target) as? FileDescriptor
                if (fd != null && fd.valid()) return P2pBindingStep.Value(fd, issues.toList())
                issues.add(P2pBindingIssue("getFileDescriptor$ returned null/invalid"))
            } catch (err: Exception) {
                issues.add(P2pBindingIssue("getFileDescriptor$ unavailable", err))
            }
            try {
                val getImpl = target.javaClass.getDeclaredMethod("getImpl")
                getImpl.isAccessible = true
                val impl = getImpl.invoke(target)
                if (impl != null) {
                    val m = impl.javaClass.getMethod("getFileDescriptor")
                    m.isAccessible = true
                    val fd = m.invoke(impl) as? FileDescriptor
                    if (fd != null && fd.valid()) return P2pBindingStep.Value(fd, issues.toList())
                    val f = impl.javaClass.getDeclaredField("fd")
                    f.isAccessible = true
                    val fdDirect = f.get(impl) as? FileDescriptor
                    if (fdDirect != null && fdDirect.valid()) return P2pBindingStep.Value(fdDirect, issues.toList())
                }
                issues.add(P2pBindingIssue("implementation FD null/invalid"))
            } catch (err: Exception) {
                issues.add(P2pBindingIssue("implementation FD unavailable", err))
            }
            return P2pBindingStep.Unavailable(issues)
        }

        override fun libcoreOperation(descriptor: FileDescriptor, name: String): P2pBindingStep<() -> Unit> {
            try {
                val libcoreClass = Class.forName("libcore.io.Libcore")
                val osObj = libcoreClass.getField("os").get(null)
                    ?: return unavailable("Libcore.os unavailable")
                for (m in osObj.javaClass.methods) {
                    if (m.name == "setsockoptIfreq" && m.parameterTypes.size == 4) {
                        m.isAccessible = true
                        return P2pBindingStep.Value(value = {
                            m.invoke(osObj, descriptor, OsConstants.SOL_SOCKET, OsConstants.SO_BINDTODEVICE, name)
                            Unit
                        })
                    }
                }
            } catch (err: Exception) {
                return unavailable("Libcore metadata unavailable", err)
            }
            return unavailable("Libcore setsockoptIfreq method unavailable")
        }

        override fun osOperations(descriptor: FileDescriptor, name: String): Sequence<P2pBindingStep<() -> Unit>> = sequence {
            var matched = false
            for (m in Os::class.java.methods) {
                if (m.name.startsWith("setsockopt") && m.parameterTypes.contains(String::class.java)) {
                    matched = true
                    try {
                        m.isAccessible = true
                    } catch (err: Exception) {
                        yield(unavailable("Os.${m.name} inaccessible", err))
                        continue
                    }
                    yield(P2pBindingStep.Value(value = {
                        m.invoke(null, descriptor, OsConstants.SOL_SOCKET, OsConstants.SO_BINDTODEVICE, name)
                        Unit
                    }))
                }
            }
            if (!matched) yield(unavailable("Os setsockopt method unavailable"))
        }
    }

    private fun unavailable(reason: String, cause: Exception? = null): P2pBindingStep.Unavailable =
        P2pBindingStep.Unavailable(listOf(P2pBindingIssue(reason, cause)))

    private fun failed(operation: String, error: Exception): P2pBindingStep.Failed {
        val cause = if (error is InvocationTargetException) (error.targetException as? Exception) ?: error else error
        return P2pBindingStep.Failed(P2pBindingIssue("$operation invocation failed", cause, true))
    }

    private fun bindConnectivityManager(context: Context?, socket: Socket): P2pBindingStep<() -> Unit> {
        if (context == null) return unavailable("optional legacy TCP binding has no Context")
        return try {
            val cm = context.getSystemService(ConnectivityManager::class.java)
                ?: return unavailable("optional legacy ConnectivityManager unavailable")
            val network = findP2pNetwork(cm) ?: return unavailable("optional legacy P2P Network unavailable")
            P2pBindingStep.Value(value = {
                network.bindSocket(socket)
                Log.i(TAG, "Network.bindSocket to P2P network")
            })
        } catch (err: Exception) {
            Log.d(TAG, "ConnectivityManager.bindSocket unavailable", err)
            unavailable("optional legacy TCP Network metadata unavailable", err)
        }
    }

    private fun findP2pNetwork(cm: ConnectivityManager): Network? {
        for (network in cm.allNetworks) {
            val caps = cm.getNetworkCapabilities(network) ?: continue
            if (!caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) {
                continue
            }
            val lp = cm.getLinkProperties(network) ?: continue
            val iface = lp.interfaceName ?: continue
            if (iface.contains("p2p", ignoreCase = true)) {
                return network
            }
        }
        return null
    }
}
