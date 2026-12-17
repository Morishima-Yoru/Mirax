package me.trinitrix.mirax.wfd

import android.os.SystemClock
import android.util.Log
import java.io.Closeable
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * Dials the source UIBC port and sends general-touch HIDC.
 *
 * The descriptor goes out before any contact report. Turning touch off lifts
 * the contacts already down; it does not close the TCP connection.
 */
object UibcTouchChannel {
    private const val TAG = "MiraxUibc"
    /** The installed input configuration and its cut in MotionEvent's uptime clock. */
    internal data class InputIdentity(val generation: Long, val cutUptimeMs: Long)

    private data class InputState(val channel: Channel, val identity: InputIdentity) {
        fun cut(next: Channel = channel): InputState =
            InputState(next, InputIdentity(identity.generation + 1L, SystemClock.uptimeMillis()))
    }

    private val state = AtomicReference(InputState(Channel(), InputIdentity(0L, -1L)))
    private val epoch = AtomicLong(0L)

    /** @return The exact installed input identity and its cut from one atomic read. */
    internal fun inputIdentity(): InputIdentity = state.get().identity

    /** @return Monotonic version of the exact installed channel and input configuration. */
    fun inputGeneration(): Long = inputIdentity().generation

    /** @return Monotonic endpoint version; direct port or type swaps advance it without withdrawal. */
    fun endpointEpoch(): Long = epoch.get()

    /**
     * Stamps a new input generation cut if [current] is still the installed channel.
     *
     * @param current active channel instance owned by the caller
     */
    private fun advanceInputGeneration(current: Channel) {
        state.updateAndGet { if (it.channel === current) it.cut() else it }
    }

    /**
     * Checks that [current] and [expectedGeneration] still match the installed state.
     *
     * @param current channel lock held by the caller
     * @param expectedGeneration generation captured before entering the channel operation
     * @return true when no newer cut or channel has replaced this configuration
     */
    private fun matchesInput(current: Channel, expectedGeneration: Long): Boolean {
        val installed = state.get()
        return installed.channel === current && installed.identity.generation == expectedGeneration
    }

    /** @return Whether this exact input generation can accept a new picture contact. */
    fun canForwardInput(expectedGeneration: Long = inputGeneration()): Boolean {
        return canForwardInput(desktopHidType = null, expectedGeneration = expectedGeneration)
    }

    /** @return Whether this input generation can forward digitizer or the given desktop HID type. */
    fun canForwardInput(desktopHidType: Int?, expectedGeneration: Long = inputGeneration()): Boolean {
        val current = state.get().channel
        synchronized(current) {
            return matchesInput(current, expectedGeneration) && isReady(current) &&
                if (desktopHidType == null) current.hidType != null else desktopHidType in current.desktopHidTypes
        }
    }

    private fun isReady(current: Channel): Boolean {
        return current.enabled && current.descriptorSent && hasLiveSocket(current)
    }

    private fun hasLiveSocket(current: Channel): Boolean {
        val socket = current.socket
        return !current.closed && socket != null && socket.isConnected && !socket.isClosed
    }

    /** @return Touch slots for this input generation, or zero if it was replaced. */
    fun touchSlotLimit(expectedGeneration: Long = inputGeneration()): Int {
        val current = state.get().channel
        synchronized(current) {
            return if (matchesInput(current, expectedGeneration)) UibcPackets.maxContactsOrZero(current.hidType) else 0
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

    /** Bind the real socket before dialing; localhost wire tests supply an explicit route. */
    internal var bindSocket: (android.content.Context?, Socket) -> Boolean = P2pNetworkBinder::bind

    internal var socketFactory: () -> Socket = { Socket() }
    internal var openRunner: (Runnable) -> Unit = { task ->
        Thread(task, "mirax-uibc").apply { isDaemon = true }.start()
    }

    var context: android.content.Context? = null

    /** Optional English status line, for the connection log. */
    var onStatus: ((String) -> Unit)? = null

    /**
     * Called with a monotonic elapsedRealtime timestamp after a touch, pen or
     * mouse input report is written and flushed successfully.
     */
    @Volatile
    var onTouchSent: ((Long) -> Unit)? = null

    /** Monotonic clock for input-report timestamps; tests replace it. */
    internal var elapsedRealtimeMs: () -> Long = SystemClock::elapsedRealtime

    /**
     * Admit a UIBC endpoint with frozen capability, source enable and local authorization.
     *
     * The source UIBC port and device set are the frozen interactive capability,
     * [sourceEnable] is the confirmed source setting, and [authorized] is the
     * current local authorization. Direct port or type replacement retires the
     * old socket; disable only parks it.
     *
     * @return false when mandatory inputs are unmet and nothing was admitted
     */
    fun admitEndpoint(
        endpoint: Endpoint,
        sourceEnable: Boolean,
        authorized: Boolean,
        physicalSize: WfdDisplaySize = endpoint.physicalSize,
    ): Boolean {
        if (!endpoint.isComplete()) {
            return false
        }
        val enabled = sourceEnable && authorized
        val current = state.get().channel
        val admitted = synchronized(current) {
            val sameEndpoint = current.uibcPort == endpoint.port && current.hidType == endpoint.hidType &&
                current.desktopHidTypes == endpoint.desktopHidTypes
            when {
                // A live or in-flight endpoint keeps its socket; only closed or failed dials reopen.
                !current.closed && sameEndpoint -> return applyEnabledUnlocked(enabled)
                current.closed || !hasLiveSocket(current) -> false
                else -> current.uibcPort == endpoint.port && enabled
            }
        }
        if (admitted) {
            epoch.incrementAndGet()
            setHidDevices(endpoint.hidType, endpoint.desktopHidTypes)
            setEnabled(enabled)
            return true
        }
        open(endpoint.host, endpoint.port, endpoint.hidType, enabled, endpoint.desktopHidTypes, physicalSize)
        return true
    }

    private fun applyEnabledUnlocked(enabled: Boolean): Boolean {
        // The caller releases its channel snapshot before toggling.
        setEnabled(enabled)
        return true
    }

    /**
     * Withdraw the admitted endpoint, closing its socket and retiring held state.
     *
     * Local authorization removal parks input instead: held keys, buttons and
     * contacts are released on the old socket while TCP stays open.
     */
    fun withdrawEndpoint() {
        close()
    }

    /** Frozen UIBC target: source host, port and USB HIDC device set. */
    data class Endpoint(
        val host: String,
        val port: Int,
        val hidType: Int?,
        val desktopHidTypes: Set<Int> = emptySet(),
        val physicalSize: WfdDisplaySize = WfdDisplaySize.UNKNOWN,
    ) {
        /** @return true when every mandatory dial input is present. */
        fun isComplete(): Boolean {
            if (host.isEmpty() || port !in 1..65535) return false
            return hidType != null || desktopHidTypes.isNotEmpty()
        }
    }

    /**
     * Open a UIBC channel to [host]:[port] with the negotiated [hidType].
     *
     * @return a handle that retires only this channel when closed
     */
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
        val next = Channel(hidType = hidType, enabled = enabled, desktopHidTypes = desktopHidTypes, physicalSize = physicalSize)
        next.uibcPort = port
        state.updateAndGet { it.cut(next) }
        openRunner {
            var socket: Socket? = null
            try {
                val created = socketFactory()
                socket = created
                if (!bindSocket(context, created)) {
                    throw IOException("P2P route unavailable")
                }
                created.tcpNoDelay = true
                created.connect(InetSocketAddress(host, port), 3_000)
                synchronized(next) {
                    if (next.closed) {
                        created.close()
                        return@openRunner
                    }
                    next.socket = created
                    status("UIBC connected to $host:$port")
                    sendDescriptor(next)
                    flushPending(next)
                }
            } catch (err: Exception) {
                Log.w(TAG, "UIBC dial $host:$port failed", err)
                status("UIBC dial $host:$port failed: ${err.message}")
                try {
                    socket?.close()
                } catch (closeErr: Exception) {
                    Log.w(TAG, "failed to close UIBC socket after dial failure", closeErr)
                }
                retireFailedDial(next)
            }
        }
        return Closeable { closeCurrent(next) }
    }

    /** Invalidates a failed dial so stale input generations cannot reuse or observe it. */
    private fun retireFailedDial(failed: Channel) {
        synchronized(failed) {
            failed.closed = true
            failed.enabled = false
            failed.descriptorSent = false
            failed.pending = null
            failed.pendingPen = null
            failed.last = emptyList()
            failed.lastPen = null
            failed.socket = null
        }
        advanceInputGeneration(failed)
    }

    /** Change input availability, releasing live contacts before disabling. */
    fun setEnabled(enabled: Boolean) {
        val current = state.get().channel
        synchronized(current) {
            if (current.enabled == enabled) {
                return
            }
            if (!enabled) {
                current.enableQueueEpoch++
            }
            advanceInputGeneration(current)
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
            current.pressedKeys.clear()
            current.mouseButtons = 0
            if (enabled) {
                current.descriptorSent = false
                sendDescriptor(current)
                flushPending(current)
            }
        }
    }

    fun setPictureSize(width: Int, height: Int) {
        val current = state.get().channel
        synchronized(current) {
            if (current.pictureWidth == width && current.pictureHeight == height) {
                return
            }
            liftActive(current)
            releaseDesktop(current)
            advanceInputGeneration(current)
            current.pictureWidth = width
            current.pictureHeight = height
            current.descriptorSent = false
            sendDescriptor(current)
            flushPending(current)
        }
    }

    /** Release the old layout before publishing a mid-session device selection. */
    fun setHidDevices(hidType: Int?, desktopHidTypes: Set<Int> = currentDesktopHidTypes()) {
        val current = state.get().channel
        synchronized(current) {
            if (current.hidType == hidType && current.desktopHidTypes == desktopHidTypes) return
            epoch.incrementAndGet()
            current.digitizerQueueEpoch++
            liftActive(current)
            releaseDesktop(current)
            advanceInputGeneration(current)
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

    private fun currentDesktopHidTypes(): Set<Int> {
        val current = state.get().channel
        synchronized(current) {
            return current.desktopHidTypes.toSet()
        }
    }

    /**
     * Propagates a mid-session HID type change.
     *
     * Applies the new type to the channel and re-sends the descriptor when one has
     * already been sent, so the source learns the updated contact limit.
     */
    fun setHidType(hidType: Int?) = setHidDevices(hidType, currentDesktopHidTypes())

    /**
     * Selects how the contact count maximum is declared and re-sends the
     * descriptor, so an experiment can compare the two forms.
     */
    fun setContactMaximumMode(mode: UibcPackets.ContactMaximumMode) {
        val current = state.get().channel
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
    fun submitKey(usage: Int, down: Boolean, expectedGeneration: Long = inputGeneration()): Boolean {
        val current = state.get().channel
        synchronized(current) {
            val type = UibcPackets.HID_KEYBOARD
            if (!acceptsDesktop(current, type, expectedGeneration)) return false
            val changed = if (down) current.pressedKeys.add(usage) else current.pressedKeys.remove(usage)
            if (changed) {
                writeDesktop(current, type, UibcPackets.USAGE_INPUT_REPORT, UibcPackets.keyboardReport(current.pressedKeys))
            }
            return true
        }
    }

    /** Send motion and held buttons without translating the mouse into a touch contact. */
    fun submitMouse(sample: UibcMouseInput, expectedGeneration: Long = inputGeneration()): Boolean {
        val current = state.get().channel
        synchronized(current) {
            val type = UibcPackets.HID_MOUSE
            if (!acceptsDesktop(current, type, expectedGeneration)) return false
            if (current.mouseButtons != sample.buttons || sample.dx != 0 || sample.dy != 0 ||
                sample.wheel != 0 || sample.pan != 0
            ) {
                current.mouseButtons = sample.buttons
                writeDesktop(
                    current, type, UibcPackets.USAGE_INPUT_REPORT,
                    UibcPackets.mouseReport(sample.buttons, sample.dx, sample.dy, sample.wheel, sample.pan),
                    recordTouchLatency = true,
                )
            }
            return true
        }
    }

    private fun acceptsDesktop(current: Channel, type: Int, expectedGeneration: Long): Boolean =
        matchesInput(current, expectedGeneration) && type in current.desktopHidTypes && isReady(current)

    /** Drop queued desktop input on focus loss, or just release buttons when the mouse leaves the picture. */
    fun releaseDesktopInput(expectedGeneration: Long, mouseOnly: Boolean = false) {
        val current = state.get().channel
        synchronized(current) {
            if (matchesInput(current, expectedGeneration) && isReady(current)) {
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

    fun submit(contacts: List<UibcContact>, expectedGeneration: Long = inputGeneration()) {
        val current = state.get().channel
        synchronized(current) {
            if (!acceptsDigitizer(current, expectedGeneration) || current.hidType == null) {
                return
            }
            if (contacts.isEmpty() && current.last.isEmpty()) {
                return
            }
            current.last = contacts
            if (current.socket == null || !current.descriptorSent) {
                current.pending = contacts
                return
            }
            writeContacts(current, contacts)
        }
    }

    private fun acceptsDigitizer(current: Channel, expectedGeneration: Long): Boolean =
        matchesInput(current, expectedGeneration) && current.enabled && !current.closed

    fun submitPen(pen: UibcPenContact, expectedGeneration: Long = inputGeneration()) {
        val current = state.get().channel
        synchronized(current) {
            if (!matchesInput(current, expectedGeneration) || !current.enabled || current.closed) {
                return
            }
            if (current.hidType != UibcPackets.HID_MULTI_TOUCH && current.hidType != UibcPackets.HID_SINGLE_TOUCH) {
                if (!current.penUnsupportedLogged) {
                    Log.w(TAG, "pen ignored: unsupported HID type ${current.hidType}")
                    current.penUnsupportedLogged = true
                }
                return
            }
            // Preserve in-range sample cadence even when pixel quantization leaves the state unchanged.
            if (current.lastPen == pen && !pen.inRange && !pen.tip) {
                return
            }
            // A tip lift still in range echoes the last tip-down position: the UP
            // sample re-quantizes the same physical point and must not drift (#140).
            val previous = current.lastPen
            val effective = if (!pen.tip && pen.inRange && previous != null && previous.tip && previous.inRange) {
                pen.copy(x = previous.x, y = previous.y)
            } else {
                pen
            }
            current.lastPen = effective
            if (current.socket == null || !current.descriptorSent) {
                current.pendingPen = effective
                return
            }
            writePen(current, effective)
        }
    }

    fun liftAll(expectedGeneration: Long = inputGeneration()) {
        val current = state.get().channel
        synchronized(current) {
            if (!matchesInput(current, expectedGeneration) || !current.enabled || current.closed) {
                return
            }
            liftActive(current)
        }
    }

    /**
     * Release selected contacts without interrupting the other contacts on this socket.
     *
     * @param touchSlots finger TLCs to end
     * @param releasePen whether the pen stream must leave range
     */
    fun releaseCovered(touchSlots: Set<Int>, releasePen: Boolean, expectedGeneration: Long = inputGeneration()) {
        val current = state.get().channel
        synchronized(current) {
            if (!matchesInput(current, expectedGeneration) || !current.enabled || current.closed) {
                return
            }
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
     * Enqueues releases after the writer epoch advances so disabling input cannot drop them.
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
        val current = state.get().channel
        if (expected != null && current !== expected) return
        epoch.incrementAndGet()
        val replacement = Channel()
        val retired = state.getAndUpdate { if (it.channel === current) it.cut(replacement) else it }.channel
        if (retired !== current) return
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
        val maxContacts = UibcPackets.maxContactsOrZero(hidType)
        if (hidType != null) {
            val size = current.physicalSize.forPicture(current.pictureWidth, current.pictureHeight)
            val descriptor = UibcPackets.digitizerDescriptor(
                current.pictureWidth, current.pictureHeight, hidType, current.maximumMode, size,
            )
            if (!write(
                    current, socket,
                    UibcPackets.hidcPacket(hidType, UibcPackets.USAGE_REPORT_DESCRIPTOR, descriptor),
                    hidType, descriptor = true,
                )
            ) {
                current.descriptorSent = false
                Log.w(TAG, "descriptor write failed; will retry on next picture-size update")
                return
            }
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
            write(
                current, socket, UibcPackets.hidcPacket(
                    hidType, UibcPackets.USAGE_INPUT_REPORT, UibcPackets.contactMaximumReport(maxContacts),
                ), hidType,
            )
        }
        if (hidType != null) {
            writeContacts(current, emptyList())
            if (hidType == UibcPackets.HID_SINGLE_TOUCH) {
                writePen(current, UibcPenContact(0, 0, tip = false, inRange = false))
            }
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
        write(
            current, socket, packet, hidType,
            digitizerQueueEpoch = activeEpoch, terminalPacket = terminalPacket,
            recordTouchLatency = contacts.isNotEmpty(),
        )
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
            recordTouchLatency = pen.tip || pen.inRange,
        )
    }

    private fun writeDesktop(
        current: Channel,
        type: Int,
        usage: Int,
        bytes: ByteArray,
        recordTouchLatency: Boolean = false,
    ): Boolean {
        val socket = current.socket ?: return false
        val descriptor = usage == UibcPackets.USAGE_REPORT_DESCRIPTOR
        // Descriptors and neutral reports must survive a desktop queue reset.
        val desktopQueueEpoch = current.desktopQueueEpoch.takeIf { !descriptor && bytes.any { it != 0.toByte() } }
        return write(
            current, socket, UibcPackets.hidcPacket(type, usage, bytes), type,
            descriptor, desktopQueueEpoch, recordTouchLatency = recordTouchLatency,
        )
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
        recordTouchLatency: Boolean = false,
    ): Boolean {
        val target = socket
        val enqueuedEpoch = epoch.get()
        val enqueuedEnableEpoch = current.enableQueueEpoch
        var inlineResult: Boolean? = null
        writeRunner {
            // Read epochs lock-free: a synchronous writeRunner joins while
            // the caller holds the channel lock, so taking it here deadlocks.
            if (state.get().channel !== current || current.closed) {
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
                if (!descriptor && recordTouchLatency) notifyTouchSent()
            } catch (err: Exception) {
                inlineResult = false
                Log.w(TAG, "UIBC write failed", err)
                if (state.get().channel === current && epoch.compareAndSet(enqueuedEpoch, enqueuedEpoch + 1)) {
                    current.closed = true
                    current.descriptorSent = false
                    advanceInputGeneration(current)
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

    private fun notifyTouchSent() {
        val observer = onTouchSent ?: return
        try {
            observer(elapsedRealtimeMs())
        } catch (err: Exception) {
            Log.w(TAG, "touch timestamp observer failed", err)
        }
    }

    private fun status(line: String) {
        Log.i(TAG, line)
        onStatus?.invoke(line)
    }

    private class Channel(
        var hidType: Int? = UibcPackets.HID_MULTI_TOUCH,
        var enabled: Boolean = true,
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
        var uibcPort: Int? = null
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
