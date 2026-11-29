package me.trinitrix.mirax.wfd

import android.content.Context
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.SocketAddress

/** A local operation fact, never evidence of the kernel route or Network applicability. */
sealed interface P2pBindingResult {
    val issues: List<P2pBindingIssue>

    /** A local address or device bind returned normally. Earlier issues remain observable. */
    data class KnownLocalSuccess(val operation: String, override val issues: List<P2pBindingIssue>) : P2pBindingResult

    /** Metadata or capability is unavailable; the existing bounded transport may still work. */
    data class FallbackUnknown(override val issues: List<P2pBindingIssue>) : P2pBindingResult

    /** A real operation failed without a successful original fallback. */
    data class Failure(val cause: Exception, override val issues: List<P2pBindingIssue>) : P2pBindingResult

    /** @return One concise outcome with causes, not a routing claim. */
    fun diagnostic(): String = when (this) {
        is KnownLocalSuccess -> "known-local $operation"
        is FallbackUnknown -> "fallback-unknown"
        is Failure -> "failure"
    } + issues.joinToString(prefix = if (issues.isEmpty()) "" else ": ", separator = "; ") {
        it.reason + (it.cause?.let { cause -> " (${cause.javaClass.simpleName}: ${cause.message})" } ?: "")
    }

    /** Converts only real failure at an owner boundary, preserving distinct original causes. */
    fun requireUsable() {
        if (this !is Failure) return
        val failure = IllegalStateException("P2P binding failed: ${diagnostic()}", cause)
        for (issue in issues) {
            val extra = issue.cause ?: continue
            if (extra !== cause && failure.suppressed.none { it === extra }) failure.addSuppressed(extra)
        }
        throw failure
    }
}

/** Original metadata or operation cause, including whether a binding invocation actually failed. */
data class P2pBindingIssue(val reason: String, val cause: Exception? = null, val invoked: Boolean = false)

/** Native metadata/operation boundary; unavailable lookup is not an invoked bind failure. */
internal sealed interface P2pBindingStep<out T> {
    data class Value<T>(val value: T, val issues: List<P2pBindingIssue> = emptyList()) : P2pBindingStep<T>
    data class Unavailable(val issues: List<P2pBindingIssue>) : P2pBindingStep<Nothing>
    data class Failed(val issue: P2pBindingIssue) : P2pBindingStep<Nothing>
}

/** Direct native operations consumed by the single real Binder sequencer. */
internal interface P2pBindingPlatform<DescriptorT> {
    val isTcp: Boolean
    val isBound: Boolean
    val isConnected: Boolean
    /** @return Local IPv4 metadata, not an operation success. */
    fun localAddress(): P2pBindingStep<Inet4Address>
    /** Runs the original TCP local bind; normal return is the operation fact. */
    fun bindLocal(address: Inet4Address)
    /** @return The optional original TCP CM operation, with unchanged selection. */
    fun legacyConnectivity(): P2pBindingStep<() -> Unit>
    /** @return Interface metadata under the original preference order. */
    fun activeInterface(): P2pBindingStep<String>
    /** @return The valid native descriptor or its unavailable metadata causes. */
    fun descriptor(): P2pBindingStep<DescriptorT>
    /** @return Only the original matched Libcore operation, without invoking it. */
    fun libcoreOperation(descriptor: DescriptorT, name: String): P2pBindingStep<() -> Unit>
    /** @return Original Os candidates lazily, stopping discovery after success. */
    fun osOperations(descriptor: DescriptorT, name: String): Sequence<P2pBindingStep<() -> Unit>>
}

/** Native UDP operations used directly by the actual RTP/RTCP owners. */
internal interface P2pDatagrams : AutoCloseable {
    var reuseAddress: Boolean
    var receiveBufferSize: Int
    var soTimeout: Int
    val isClosed: Boolean
    /** Preserves the caller-selected local port. */
    fun bind(address: SocketAddress)
    /** @return Evidence from the same production Binder before endpoint use. */
    fun bindNetwork(context: Context?): P2pBindingResult
    /** Delegates receive; native timeout/cancellation guarantees are unchanged. */
    fun receive(packet: DatagramPacket)
}

/** Default UDP adapter; no discovery occurs outside the existing Binder. */
internal open class NativeP2pDatagrams : P2pDatagrams {
    protected val socket = DatagramSocket(null)
    override var reuseAddress: Boolean
        get() = socket.reuseAddress
        set(value) { socket.reuseAddress = value }
    override var receiveBufferSize: Int
        get() = socket.receiveBufferSize
        set(value) { socket.receiveBufferSize = value }
    override var soTimeout: Int
        get() = socket.soTimeout
        set(value) { socket.soTimeout = value }
    override val isClosed: Boolean get() = socket.isClosed
    override fun bind(address: SocketAddress) = socket.bind(address)
    override fun bindNetwork(context: Context?): P2pBindingResult = P2pNetworkBinder.bind(context, socket)
    override fun receive(packet: DatagramPacket) = socket.receive(packet)
    override fun close() = socket.close()
}
