package me.trinitrix.mirax.wfd

import android.content.Context
import me.trinitrix.mirax.wfd.rtsp.RtcpChannel
import me.trinitrix.mirax.wfd.rtsp.RtcpReporter
import java.io.ByteArrayOutputStream
import java.net.DatagramPacket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.Socket
import java.net.SocketAddress
import java.net.SocketException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.io.ByteArrayInputStream
import java.io.InputStream

/** Native-operation recorder; no NIC, CM, FD, DNS or platform discovery. */
internal class BindingPlatformFixture : P2pBindingPlatform<Int> {
    val events = CopyOnWriteArrayList<String>()
    override var isTcp = true
    override var isBound = false
    override var isConnected = false
    var address: P2pBindingStep<Inet4Address> = P2pBindingStep.Value(
        InetAddress.getByAddress(byteArrayOf(192.toByte(), 168.toByte(), 49, 2)) as Inet4Address,
    )
    var local: () -> Unit = {}
    var legacy: P2pBindingStep<() -> Unit> = P2pBindingStep.Value(value = {})
    var iface: P2pBindingStep<String> = P2pBindingStep.Value("fixture-p2p")
    var fd: P2pBindingStep<Int> = P2pBindingStep.Value(7)
    var libcore: P2pBindingStep<() -> Unit> = unavailable("Libcore method missing")
    var os: List<P2pBindingStep<() -> Unit>> = listOf(unavailable("Os method missing"))

    override fun localAddress(): P2pBindingStep<Inet4Address> { events.add("address"); return address }
    override fun bindLocal(address: Inet4Address) {
        events.add("local-bind")
        local()
        isBound = true
    }
    override fun legacyConnectivity(): P2pBindingStep<() -> Unit> { events.add("legacy-cm"); return legacy }
    override fun activeInterface(): P2pBindingStep<String> { events.add("interface"); return iface }
    override fun descriptor(): P2pBindingStep<Int> { events.add("fd"); return fd }
    override fun libcoreOperation(descriptor: Int, name: String): P2pBindingStep<() -> Unit> {
        events.add("libcore"); return libcore
    }
    override fun osOperations(descriptor: Int, name: String): Sequence<P2pBindingStep<() -> Unit>> {
        events.add("os"); return os.asSequence()
    }

    fun bind(): P2pBindingResult = P2pNetworkBinder.bind(this)

    companion object {
        fun unavailable(reason: String, cause: Exception? = null): P2pBindingStep.Unavailable =
            P2pBindingStep.Unavailable(listOf(P2pBindingIssue(reason, cause)))
        fun failed(cause: Exception): P2pBindingStep.Value<() -> Unit> = P2pBindingStep.Value(value = { throw cause })
        fun unknown(): BindingPlatformFixture = BindingPlatformFixture().apply {
            address = unavailable("address missing")
            iface = unavailable("interface missing")
        }
        fun failure(cause: Exception): BindingPlatformFixture = BindingPlatformFixture().apply {
            local = { throw cause }
            iface = unavailable("interface missing after local failure")
        }
        fun deviceFailure(cause: Exception): BindingPlatformFixture = BindingPlatformFixture().apply {
            address = unavailable("address missing")
            libcore = failed(cause)
        }
    }
}

/** Socket native operations only; Socket() itself has not allocated a connected/bound endpoint. */
internal class BindingTcpFixture(val platform: BindingPlatformFixture) : Socket() {
    val output = ByteArrayOutputStream()
    var closes = 0
    var closed = false
    var connectFailure: Exception? = null
    var onConnect: (() -> Unit)? = null
    var onClose: (() -> Unit)? = null
    override fun bind(bindpoint: SocketAddress?) {
        if (closed) throw SocketException("fixture closed")
        platform.events.add("port-bind")
        platform.isBound = true
    }
    override fun connect(endpoint: SocketAddress?, timeout: Int) {
        if (closed) throw SocketException("fixture closed before connect")
        platform.events.add("connect:$timeout")
        onConnect?.invoke()
        if (closed) throw SocketException("fixture closed during connect")
        connectFailure?.let { throw it }
        platform.isConnected = true
    }
    override fun setTcpNoDelay(on: Boolean) { platform.events.add("tcp-no-delay") }
    override fun isConnected(): Boolean = platform.isConnected
    override fun isBound(): Boolean = platform.isBound
    override fun isClosed(): Boolean = closed
    override fun getOutputStream(): ByteArrayOutputStream { platform.events.add("output"); return output }
    var input: InputStream = ByteArrayInputStream(ByteArray(0))

    override fun getInputStream(): InputStream {
        platform.events.add("input")
        return input
    }

    override fun setSoTimeout(timeout: Int) {
        platform.events.add("read-timeout:$timeout")
    }

    override fun getSoTimeout(): Int = 0

    override fun close() { platform.events.add("close"); closes++; closed = true; onClose?.invoke() }
}

/** UDP native port shared by the actual RTP and RTCP sequencers. */
internal class BindingUdpFixture(val platform: BindingPlatformFixture) : RtcpChannel.Datagrams {
    var closes = 0
    var receives = 0
    var reports = 0
    var failOption: Exception? = null
    var bindFailure: Exception? = null
    var beforeBinding: (() -> Unit)? = null
    var onClose: (() -> Unit)? = null
    override var reuseAddress = false
        set(value) { platform.events.add("reuse"); failOption?.let { throw it }; field = value }
    override var receiveBufferSize = 0
        set(value) { platform.events.add("buffer:$value"); field = value }
    override var soTimeout = 0
        set(value) { platform.events.add("timeout:$value"); field = value }
    override var isClosed = false
    override fun bind(address: SocketAddress) {
        if (isClosed) throw SocketException("fixture closed")
        platform.events.add("port-bind")
        bindFailure?.let { throw it }
        platform.isBound = true
    }
    override fun bindNetwork(context: Context?): P2pBindingResult { beforeBinding?.invoke(); return platform.bind() }
    override fun receive(packet: DatagramPacket) { receives++; platform.events.add("receive"); isClosed = true }
    override fun maybeSend(reporter: RtcpReporter) { reports++; platform.events.add("rr") }
    override fun close() { platform.events.add("close"); closes++; isClosed = true; onClose?.invoke() }
}

/** No native cursor endpoint; latches expose a real receive versus real owned cleanup. */
internal class BindingCursorFixture(val platform: BindingPlatformFixture) : CursorDatagrams {
    val receiveOrClose = CountDownLatch(1)
    val closed = CountDownLatch(1)
    var receives = 0
    var closes = 0
    override val isClosed: Boolean get() = closed.count == 0L
    override fun receive(packet: DatagramPacket) {
        platform.events.add("cursor-receive")
        receives++
        receiveOrClose.countDown()
        closed.await()
        throw SocketException("fixture closed")
    }
    override fun close() {
        platform.events.add("close")
        closes++
        closed.countDown()
        receiveOrClose.countDown()
    }
}
