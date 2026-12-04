package me.trinitrix.mirax.wfd

import android.util.Log
import java.io.Closeable
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * Dials the source UIBC port and sends the negotiated USB HIDC reports.
 *
 * Descriptors are queued before input. Disabling input releases held state
 * without closing the TCP connection.
 */
object UibcTouchChannel {
    private const val TAG = "MiraxUibc"
    private val state = AtomicReference(Channel())
    private val stateMonitor = Any()
    private val epoch = AtomicLong(0L)
    private val inputGeneration = AtomicLong(0L)

    /** @return monotonic channel lifecycle version observed before forwarding a gesture. */
    fun inputGeneration(): Long = inputGeneration.get()

    /** @return whether the connected channel can accept digitizer input or the given desktop HID type. */
    fun canForwardInput(desktopHidType: Int? = null): Boolean {
        val current = state.get()
        synchronized(current) {
            return isReady(current) && if (desktopHidType == null) current.hidType != null
            else desktopHidType in current.desktopHidTypes
        }
    }

    private fun isReady(current: Channel): Boolean {
        val socket = current.socket
        return current.enabled && !current.closed && current.descriptorSent &&
            socket != null && socket.isConnected && !socket.isClosed
    }

    /** @return touch slots described by the currently negotiated HIDC type. */
    fun touchSlotLimit(): Int {
        val current = state.get()
        synchronized(current) {
            return UibcPackets.maxContacts(current.hidType)
        }
    }
    private val writer = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "mirax-uibc-write").apply { isDaemon = true }
    }

    /**
     * Runs a socket write off the caller.
     *
     * Picture input arrives on the main thread. Writing the TCP socket there
     * throws [android.os.NetworkOnMainThreadException] and the report never
     * leaves the phone. Tests replace this so they can observe the hand-off.
     */
    internal var writeRunner: (Runnable) -> Unit = { runnable -> writer.execute(runnable) }

    /** Socket routing hook; tests bypass host network discovery for owned loopback sockets. */
    internal var bindSocket: (Socket) -> P2pBindingResult = { socket -> P2pNetworkBinder.bind(context, socket) }
    internal var socketFactory: () -> Socket = { Socket() }
    internal var openRunner: (Runnable) -> Unit = { task ->
        Thread(task, "mirax-uibc").apply { isDaemon = true }.start()
    }

    var context: android.content.Context? = null

    /** Optional English status line, for the connection log. */
    var onStatus: ((String) -> Unit)? = null

    /** Open the P2P-owned UIBC socket with the negotiated USB HIDC devices. */
    fun open(
        host: String,
        port: Int,
        hidType: Int?,
        enabled: Boolean = true,
        desktopHidTypes: Set<Int> = emptySet(),
        physicalSize: WfdDisplaySize = WfdDisplaySize.UNKNOWN,
    ): Closeable {
        Log.d(TAG, "open: host=$host port=$port hidType=$hidType desktop=$desktopHidTypes enabled=$enabled")
        close()
        val next: Channel
        synchronized(stateMonitor) {
            next = Channel(hidType, enabled, epoch.get(), desktopHidTypes, physicalSize)
            state.set(next)
        }
        openRunner {
            val socket = socketFactory()
            try {
                socket.bind(null)
                val binding = bindSocket(socket)
                val stale = state.get() !== next || next.closed
                status("${if (stale) "old-history " else ""}binding UIBC epoch=${next.bindingEpoch}: ${binding.diagnostic()}")
                if (state.get() !== next || next.closed) {
                    socket.close()
                    return@openRunner
                }
                binding.requireUsable()
                socket.tcpNoDelay = true
                socket.connect(InetSocketAddress(host, port), 3_000)
                synchronized(next) {
                    if (next.closed) {
                        socket.close()
                        return@openRunner
                    }
                    next.socket = socket
                    status("UIBC connected to $host:$port")
                    sendDescriptor(next)
                    flushPending(next)
                }
            } catch (err: Exception) {
                Log.w(TAG, "UIBC dial $host:$port failed", err)
                synchronized(next) {
                    next.closed = true
                    next.enabled = false
                    next.descriptorSent = false
                    next.pending = null
                    next.pendingPen = null
                    next.last = emptyList()
                    next.lastPen = null
                    if (state.get() === next && epoch.compareAndSet(next.bindingEpoch, next.bindingEpoch + 1)) {
                        inputGeneration.incrementAndGet()
                    }
                }
                try {
                    socket.close()
                } catch (closeErr: Exception) {
                    Log.w(TAG, "failed to close UIBC socket after dial failure", closeErr)
                }
                status("${if (state.get() !== next) "old-history " else ""}UIBC dial $host:$port failed: ${err.message} (epoch=${next.bindingEpoch}, display-only)")
            }
        }
        return Closeable { closeCurrent(next) }
    }

    /** Change input availability, releasing live contacts before disabling. */
    fun setEnabled(enabled: Boolean) {
        val current = state.get()
        synchronized(current) {
            if (current.enabled == enabled) {
                return
            }
            if (!enabled) {
                current.enableQueueEpoch++
            }
            inputGeneration.incrementAndGet()
            if (!enabled) {
                liftActive(current)
                releaseDesktop(current, invalidatedQueue = true)
            }
            current.enabled = enabled
            Log.i(TAG, "setEnabled=$enabled hidType=${current.hidType}")
            current.pending = null
            current.pendingPen = null
            current.last = emptyList()
            current.lastPen = null
            if (enabled) {
                current.descriptorSent = false
                sendDescriptor(current)
                flushPending(current)
            }
        }
    }

    fun setPictureSize(width: Int, height: Int) {
        val current = state.get()
        synchronized(current) {
            if (current.pictureWidth == width && current.pictureHeight == height) {
                return
            }
            liftActive(current)
            releaseDesktop(current)
            inputGeneration.incrementAndGet()
            current.pictureWidth = width
            current.pictureHeight = height
            current.descriptorSent = false
            sendDescriptor(current)
            flushPending(current)
        }
    }

    /** Release the old layout before publishing a mid-session device selection. */
    fun setHidDevices(hidType: Int?, desktopHidTypes: Set<Int> = emptySet()) {
        val current = state.get()
        synchronized(current) {
            if (current.hidType == hidType && current.desktopHidTypes == desktopHidTypes) return
            current.digitizerQueueEpoch++
            liftActive(current)
            releaseDesktop(current)
            inputGeneration.incrementAndGet()
            current.hidType = hidType
            current.desktopHidTypes = desktopHidTypes
            current.descriptorSent = false
            current.pending = null
            current.pendingPen = null
            current.last = emptyList()
            current.lastPen = null
            sendDescriptor(current)
        }
    }

    /**
     * Selects how the contact count maximum is declared and re-sends the
     * descriptor, so an experiment can compare the two forms.
     */
    fun setContactMaximumMode(mode: UibcPackets.ContactMaximumMode) {
        val current = state.get()
        synchronized(current) {
            if (current.maximumMode == mode) {
                return
            }
            current.maximumMode = mode
            if (current.descriptorSent) {
                current.descriptorSent = false
                sendDescriptor(current)
            }
        }
    }

    /** Apply one key transition only to the input generation that admitted it. */
    internal fun submitKey(usage: Int, down: Boolean, generation: Long): Boolean {
        val current = state.get()
        synchronized(current) {
            val type = UibcPackets.HID_KEYBOARD
            if (!acceptsDesktop(current, type, generation)) return false
            val changed = if (down) current.pressedKeys.add(usage) else current.pressedKeys.remove(usage)
            if (changed) writeDesktop(current, type, UibcPackets.USAGE_INPUT_REPORT, UibcPackets.keyboardReport(current.pressedKeys))
            return true
        }
    }

    /** Send motion and held buttons without translating the mouse into a touch contact. */
    internal fun submitMouse(sample: UibcMouseInput, generation: Long): Boolean {
        val current = state.get()
        synchronized(current) {
            val type = UibcPackets.HID_MOUSE
            if (!acceptsDesktop(current, type, generation)) return false
            if (current.mouseButtons != sample.buttons || sample.dx != 0 || sample.dy != 0 || sample.wheel != 0 || sample.pan != 0) {
                current.mouseButtons = sample.buttons
                writeDesktop(current, type, UibcPackets.USAGE_INPUT_REPORT, UibcPackets.mouseReport(
                    sample.buttons, sample.dx, sample.dy, sample.wheel, sample.pan,
                ))
            }
            return true
        }
    }

    private fun acceptsDesktop(current: Channel, type: Int, generation: Long): Boolean =
        state.get() === current && inputGeneration.get() == generation &&
            type in current.desktopHidTypes && isReady(current)

    /** Drop queued desktop input on focus loss, or just release buttons when the mouse leaves the picture. */
    internal fun releaseDesktopInput(generation: Long, mouseOnly: Boolean = false) {
        val current = state.get()
        synchronized(current) {
            if (state.get() === current && inputGeneration.get() == generation && isReady(current)) {
                releaseDesktop(current, mouseOnly = mouseOnly)
            }
        }
    }

    private fun releaseDesktop(current: Channel, mouseOnly: Boolean = false, invalidatedQueue: Boolean = false) {
        if (!mouseOnly) {
            current.desktopQueueEpoch++
            val type = UibcPackets.HID_KEYBOARD
            if (current.pressedKeys.isNotEmpty() || (invalidatedQueue && type in current.desktopDescriptorsQueued)) {
                current.pressedKeys.clear()
                writeDesktop(current, type, UibcPackets.USAGE_INPUT_REPORT, UibcPackets.keyboardReport(emptySet()))
            }
        }
        val type = UibcPackets.HID_MOUSE
        // A queued mouse-up can contain motion and be dropped even when no buttons remain held locally.
        val resetMouse = !mouseOnly && (invalidatedQueue || (current.enabled && type in current.desktopHidTypes))
        if (current.mouseButtons != 0 || (resetMouse && type in current.desktopDescriptorsQueued)) {
            current.mouseButtons = 0
            writeDesktop(current, type, UibcPackets.USAGE_INPUT_REPORT, UibcPackets.mouseReport())
        }
    }

    private fun acceptsDigitizer(current: Channel, generation: Long): Boolean =
        state.get() === current && inputGeneration.get() == generation && current.enabled && !current.closed

    /** Submit a touch frame only to the generation that admitted it. */
    fun submit(contacts: List<UibcContact>, generation: Long = inputGeneration()): Boolean {
        val current = state.get()
        synchronized(current) {
            if (!acceptsDigitizer(current, generation) || current.hidType == null) return false
            if (contacts.isEmpty() && current.last.isEmpty()) return true
            current.last = contacts
            if (current.socket == null || !current.descriptorSent) {
                current.pending = contacts
            } else {
                writeContacts(current, contacts)
            }
            return true
        }
    }

    /** Submit a pen or hover sample only to the generation that admitted it. */
    fun submitPen(pen: UibcPenContact, generation: Long = inputGeneration()): Boolean {
        val current = state.get()
        synchronized(current) {
            if (!acceptsDigitizer(current, generation)) return false
            if (current.hidType != UibcPackets.HID_MULTI_TOUCH && current.hidType != UibcPackets.HID_SINGLE_TOUCH) {
                if (!current.penUnsupportedLogged) {
                    Log.w(TAG, "pen ignored: unsupported HID type ${current.hidType}")
                    current.penUnsupportedLogged = true
                }
                return false
            }
            // Preserve in-range sample cadence even when pixel quantization leaves the state unchanged.
            if (current.lastPen == pen && !pen.inRange && !pen.tip) return true
            current.lastPen = pen
            if (current.socket == null || !current.descriptorSent) {
                current.pendingPen = pen
            } else {
                writePen(current, pen)
            }
            return true
        }
    }

    /** Release all digitizer input owned by the supplied generation. */
    fun liftAll(generation: Long = inputGeneration()) {
        val current = state.get()
        synchronized(current) {
            if (acceptsDigitizer(current, generation)) liftActive(current)
        }
    }

    /**
     * Release selected contacts without interrupting the other contacts on this socket.
     *
     * @param touchSlots finger TLCs to end
     * @param releasePen whether the pen stream must leave range
     * @param generation input generation that owns the contacts
     */
    fun releaseCovered(touchSlots: Set<Int>, releasePen: Boolean, generation: Long) {
        val current = state.get()
        synchronized(current) {
            if (!acceptsDigitizer(current, generation)) return
            val lifted = current.last.filter { it.id in touchSlots && it.tip }.map { it.copy(tip = false) }
            if (lifted.isNotEmpty()) {
                current.last = current.last.filterNot { it.id in touchSlots } + lifted
                if (current.socket == null || !current.descriptorSent) {
                    current.pending = current.last
                } else {
                    writeContacts(current, current.last)
                }
            }
            val pen = current.lastPen
            if (releasePen && pen != null && (pen.tip || pen.inRange)) {
                val liftedPen = pen.copy(tip = false, inRange = false, pressure = 0)
                current.lastPen = liftedPen
                if (current.socket == null || !current.descriptorSent) {
                    current.pendingPen = liftedPen
                } else {
                    writePen(current, liftedPen)
                }
            }
        }
    }

    /**
     * Enqueues releases under the currently selected digitizer layout.
     *
     * @param current channel owning the currently active contacts and pen
     */
    private fun liftActive(current: Channel) {
        val lifted = current.last.map { it.copy(tip = false) }
        if (lifted.isNotEmpty()) {
            current.last = lifted
            if (current.socket == null || !current.descriptorSent) {
                current.pending = lifted
            } else {
                writeContacts(current, lifted)
                current.last = emptyList()
            }
        }
        val pen = current.lastPen
        if (pen != null) {
            val liftedPen = pen.copy(tip = false, inRange = false, pressure = 0)
            current.lastPen = liftedPen
            if (current.socket == null || !current.descriptorSent) {
                current.pendingPen = liftedPen
            } else {
                writePen(current, liftedPen)
                current.lastPen = null
            }
        }
    }

    fun close() = closeCurrent(null)

    private fun closeCurrent(expected: Channel?) {
        val current: Channel
        synchronized(stateMonitor) {
            current = state.get()
            if (expected != null && current !== expected) return
            epoch.incrementAndGet()
            state.set(Channel())
            inputGeneration.incrementAndGet()
        }
        synchronized(current) {
            current.closed = true
            try {
                current.socket?.close()
            } catch (closeErr: Exception) {
                Log.w(TAG, "failed to close UIBC socket", closeErr)
            }
            current.socket = null
        }
    }

    private fun flushPending(current: Channel) {
        if (!current.descriptorSent || current.closed) {
            return
        }
        val pendingContacts = current.pending
        if (pendingContacts != null) {
            writeContacts(current, pendingContacts)
            current.pending = null
        }
        val pendingPen = current.pendingPen
        if (pendingPen != null) {
            writePen(current, pendingPen)
            current.pendingPen = null
        }
    }

    private fun sendDescriptor(current: Channel) {
        val socket = current.socket ?: return
        if (!current.enabled || current.closed || current.descriptorSent ||
            current.pictureWidth <= 0 || current.pictureHeight <= 0
        ) return

        val hidType = current.hidType
        val desktop = current.desktopHidTypes
        if (hidType == null && desktop.isEmpty()) return
        val maxContacts = UibcPackets.maxContacts(hidType)
        if (hidType != null) {
            val size = current.physicalSize.forPicture(current.pictureWidth, current.pictureHeight)
            val descriptor = UibcPackets.digitizerDescriptor(
                current.pictureWidth, current.pictureHeight, hidType, current.maximumMode, size,
            )
            if (!write(current, socket, UibcPackets.hidcPacket(hidType, UibcPackets.USAGE_REPORT_DESCRIPTOR, descriptor), hidType, descriptor = true)) return
            Log.i(TAG, "descriptor queued ${descriptor.size}B ${current.pictureWidth}x${current.pictureHeight} hidType=$hidType contacts=$maxContacts")
        }
        for (type in desktop) {
            val descriptor = when (type) {
                UibcPackets.HID_KEYBOARD -> UibcPackets.keyboardDescriptor()
                UibcPackets.HID_MOUSE -> UibcPackets.mouseDescriptor()
                else -> continue
            }
            current.desktopDescriptorsQueued.add(type)
            if (!writeDesktop(current, type, UibcPackets.USAGE_REPORT_DESCRIPTOR, descriptor)) return
        }
        current.descriptorSent = true

        // Windows uses the first input report as the device's initial state.
        if (UibcPackets.HID_KEYBOARD in desktop) {
            writeDesktop(current, UibcPackets.HID_KEYBOARD, UibcPackets.USAGE_INPUT_REPORT, UibcPackets.keyboardReport(emptySet()))
        }
        if (UibcPackets.HID_MOUSE in desktop) {
            writeDesktop(current, UibcPackets.HID_MOUSE, UibcPackets.USAGE_INPUT_REPORT, UibcPackets.mouseReport())
        }
        if (hidType == UibcPackets.HID_MULTI_TOUCH && current.maximumMode == UibcPackets.ContactMaximumMode.INPUT_REPORT) {
            write(current, socket, UibcPackets.hidcPacket(
                hidType, UibcPackets.USAGE_INPUT_REPORT, UibcPackets.contactMaximumReport(maxContacts),
            ), hidType)
        }
        writeContacts(current, emptyList())
        if (hidType == UibcPackets.HID_SINGLE_TOUCH) {
            writePen(current, UibcPenContact(0, 0, tip = false, inRange = false))
        }
    }

    private fun writeContacts(current: Channel, contacts: List<UibcContact>) {
        val socket = current.socket ?: return
        val hidType = current.hidType ?: return
        Log.i(TAG, "writeContacts: ${contacts.size} contacts")
        val packet = UibcPackets.hidcContactGroup(UibcPackets.touchReports(contacts, hidType), hidType)
        val activeEpoch = current.digitizerQueueEpoch.takeIf { contacts.any { it.tip } }
        // A mixed frame can contain the only lift for a slot absent from later frames.
        val terminalPacket = when {
            activeEpoch == null -> packet
            contacts.any { !it.tip } ->
                UibcPackets.hidcContactGroup(UibcPackets.touchReports(contacts.filterNot { it.tip }, hidType), hidType)
            else -> null
        }
        write(current, socket, packet, hidType, digitizerQueueEpoch = activeEpoch, terminalPacket = terminalPacket)
    }

    private fun writePen(current: Channel, pen: UibcPenContact) {
        val socket = current.socket ?: return
        val hidType = current.hidType ?: return
        val report = UibcPackets.penReport(pen, hidType)
        val packet = UibcPackets.hidcPacket(hidType, UibcPackets.USAGE_INPUT_REPORT, report)
        val activeEpoch = current.digitizerQueueEpoch.takeIf { pen.tip || pen.inRange }
        Log.i(TAG, "writePen: tip=${pen.tip} inRange=${pen.inRange} x=${pen.x} y=${pen.y} p=${pen.pressure} barrel=${pen.barrel} eraser=${pen.eraser}")
        write(
            current, socket, packet, hidType,
            digitizerQueueEpoch = activeEpoch, terminalPacket = packet.takeIf { activeEpoch == null },
        )
    }

    private fun writeDesktop(current: Channel, type: Int, usage: Int, bytes: ByteArray): Boolean {
        val socket = current.socket ?: return false
        val descriptor = usage == UibcPackets.USAGE_REPORT_DESCRIPTOR
        // Descriptors and neutral reports must survive a desktop queue reset.
        val desktopQueueEpoch = current.desktopQueueEpoch.takeIf { !descriptor && bytes.any { it != 0.toByte() } }
        return write(current, socket, UibcPackets.hidcPacket(type, usage, bytes), type, descriptor, desktopQueueEpoch)
    }

    private fun write(
        current: Channel,
        socket: Socket,
        packet: ByteArray,
        hidType: Int,
        descriptor: Boolean = false,
        desktopQueueEpoch: Long? = null,
        digitizerQueueEpoch: Long? = null,
        terminalPacket: ByteArray? = null,
    ): Boolean {
        val target = socket
        val enqueuedEpoch = epoch.get()
        val enqueuedEnableEpoch = current.enableQueueEpoch
        var inlineResult: Boolean? = null
        writeRunner {
            // Read epochs lock-free: a synchronous writeRunner joins while
            // the caller holds the channel lock, so taking it here deadlocks.
            if (state.get() !== current || enqueuedEpoch != epoch.get()) {
                return@writeRunner
            }
            val enabledPayload = if (enqueuedEnableEpoch != current.enableQueueEpoch) {
                terminalPacket ?: return@writeRunner
            } else packet
            // A disable can supersede queued descriptors before their terminal reports run.
            if (!descriptor && hidType !in current.descriptorsWritten) return@writeRunner
            try {
                val output = target.getOutputStream()
                if (desktopQueueEpoch != null && desktopQueueEpoch != current.desktopQueueEpoch) return@writeRunner
                val payload = if (digitizerQueueEpoch != null && digitizerQueueEpoch != current.digitizerQueueEpoch) {
                    terminalPacket ?: return@writeRunner
                } else enabledPayload
                output.write(payload)
                output.flush()
                if (descriptor) current.descriptorsWritten.add(hidType)
                inlineResult = true
                Log.i(TAG, "wrote ${payload.size} bytes (usage=${payload[6]})")
            } catch (err: Exception) {
                inlineResult = false
                Log.w(TAG, "UIBC write failed", err)
                if (state.get() === current && epoch.compareAndSet(enqueuedEpoch, enqueuedEpoch + 1)) {
                    current.closed = true
                    current.descriptorSent = false
                    inputGeneration.incrementAndGet()
                    try {
                        target.close()
                    } catch (closeErr: Exception) {
                        Log.w(TAG, "failed to close UIBC socket after write failure", closeErr)
                    }
                }
            }
        }
        return inlineResult ?: true
    }

    private fun status(line: String) {
        Log.i(TAG, line)
        onStatus?.invoke(line)
    }

    private class Channel(
        var hidType: Int? = UibcPackets.HID_MULTI_TOUCH,
        var enabled: Boolean = true,
        val bindingEpoch: Long = 0L,
        var desktopHidTypes: Set<Int> = emptySet(),
        val physicalSize: WfdDisplaySize = WfdDisplaySize.UNKNOWN,
    ) {
        val desktopDescriptorsQueued = mutableSetOf<Int>()
        // Confined to the serial writer; may outlive an enable epoch on this socket.
        val descriptorsWritten = mutableSetOf<Int>()
        val pressedKeys = linkedSetOf<Int>()
        var mouseButtons = 0
        @Volatile var enableQueueEpoch = 0L
        @Volatile var desktopQueueEpoch = 0L
        @Volatile var digitizerQueueEpoch = 0L
        var socket: Socket? = null
        var pictureWidth: Int = 0
        var pictureHeight: Int = 0
        var maximumMode: UibcPackets.ContactMaximumMode = UibcPackets.ContactMaximumMode.FEATURE_REPORT
        @Volatile var descriptorSent: Boolean = false
        var pending: List<UibcContact>? = null
        var pendingPen: UibcPenContact? = null
        var last: List<UibcContact> = emptyList()
        var lastPen: UibcPenContact? = null
        var penUnsupportedLogged: Boolean = false
        @Volatile var closed: Boolean = false
    }
}
