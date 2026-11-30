package me.trinitrix.mirax.gesture

import android.os.Build
import android.os.Debug
import android.os.Parcel
import android.os.Parcelable
import android.os.SystemClock
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import android.view.ViewParent
import android.view.WindowManager
import java.io.File
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicLongArray
import java.util.concurrent.atomic.AtomicReference
import org.lsposed.hiddenapibypass.HiddenApiBypass

/**
 * Owner-thread reflection of one real client InputChannel, receiver, and renderer slot.
 *
 * Parcel flag 0 duplicates the channel fd. PARCELABLE_WRITE_RETURN_VALUE is never used.
 * The duplicate is recycled before any failed check. A14/A16 InputChannel.dispose does not
 * clear mPtr. Java getName maps a native null to "uninitialized".
 * [RENDERER_RETIRED] reads the captured renderer's mNativeProxy. [NEVER_CREATED] does not.
 * Missing fields, wrong types, or an uncertain null are [FAIL_UNPROVED].
 */
internal object HostRootNativeRetirementProbe {
    internal const val RENDERER_RETIRED = "RENDERER_RETIRED"
    internal const val NEVER_CREATED = "NEVER_CREATED"
    internal const val FAIL_UNPROVED = "FAIL_UNPROVED"

    private const val UNINITIALIZED_NAME = "uninitialized"
    private const val OK = "ok"
    private const val UNSET = -1L

    /** Preconditions captured on the root looper before MAIN is stalled. */
    internal class Armed(
        private val capturedRoot: ViewParent,
        private val receiver: Any,
        private val channel: Any,
        private val inode: String,
        private val before: Slot,
        private val mode: Mode,
        val fdCountWhileArmed: Int,
        val dupReleased: Boolean,
        private val diagnostic: Diagnostic? = null,
    ) {
        val oracleMode: String get() = mode.name
        val beforeRendererNull: Boolean get() = before.rendererNull
        val flagHwClear: Boolean get() = before.flagHwClear
        val requestedBefore: Boolean get() = before.requested
        val acceleratedBefore: Boolean get() = before.accelerated

        /**
         * Retirement of these same instances.
         *
         * @param root The same ViewRootImpl passed to [arm].
         * @param pid Host process whose fd table is scanned.
         */
        internal fun retire(root: ViewParent, pid: Int): Retired {
            check(root === capturedRoot) { "UNPROVED root identity changed" }
            val elapsedMs = SystemClock.elapsedRealtime()
            diagnostic?.enter(Diagnostic.Stage.READ_SLOT)
            val after = try {
                readSlot(root)
            } finally {
                diagnostic?.exit(Diagnostic.Stage.READ_SLOT)
            }
            diagnostic?.enter(Diagnostic.Stage.RECEIVER_CHANNEL)
            val receiverCleared: Boolean
            val pointer: Long
            val name: String?
            try {
                receiverCleared = reference(root, "mInputEventReceiver") == null
                pointer = requireLong(receiver, "mReceiverPtr")
                name = channelName(channel)
            } finally {
                diagnostic?.exit(Diagnostic.Stage.RECEIVER_CHANNEL)
            }
            val nameCleared = name == null || name == UNINITIALIZED_NAME
            diagnostic?.enter(Diagnostic.Stage.FD_SCAN)
            val count = try {
                diagnostic?.fdScanCpuStartNanos?.compareAndSet(UNSET, Debug.threadCpuTimeNanos())
                observedInodeCount(pid, inode, diagnostic)
            } finally {
                diagnostic?.fdScanCpuEndNanos?.compareAndSet(UNSET, Debug.threadCpuTimeNanos())
                diagnostic?.exit(Diagnostic.Stage.FD_SCAN)
            }
            val receiverOk = receiverCleared && pointer == 0L && nameCleared && count == 0
            val flagClear = before.flagHwClear && after.flagHwClear
            diagnostic?.enter(Diagnostic.Stage.RENDERER)
            val retired = try {
                when (val selected = mode) {
                    is Mode.Renderer -> {
                        val proxyAfter = requireLong(selected.renderer, "mNativeProxy")
                        val proved = receiverOk && selected.proxyBefore != 0L && proxyAfter == 0L
                        observed(
                            elapsedMs, before, after, flagClear, receiverCleared, pointer, nameCleared, inode, count,
                            dupReleased, proved, RENDERER_RETIRED, selected.proxyBefore, proxyAfter,
                        )
                    }
                    Mode.Never -> {
                        val proved = receiverOk && before.rendererNull && after.rendererNull && flagClear &&
                            !before.requested && !after.requested && !before.accelerated && !after.accelerated
                        observed(
                            elapsedMs, before, after, flagClear, receiverCleared, pointer, nameCleared, inode, count,
                            dupReleased, proved, NEVER_CREATED, null, null,
                        )
                    }
                }
            } finally {
                diagnostic?.exit(Diagnostic.Stage.RENDERER)
            }
            diagnostic?.enter(Diagnostic.Stage.RETIRED_ESTABLISHED)
            return retired
        }

        /** Count and release only. The inode and native pointers stay out of this summary. */
        override fun toString(): String = "Armed(mode=$oracleMode,fdCount=$fdCountWhileArmed,dupReleased=$dupReleased)"
    }

    /**
     * Immutable owner-thread result.
     * [proxyBefore] and [proxyAfter] stay null for [NEVER_CREATED].
     */
    internal class Retired(
        val oracleMode: String,
        val proved: Boolean,
        val elapsedMs: Long,
        val rootId: Int,
        val sdk: Int,
        val flags: Int,
        val flagsAfter: Int,
        val flagHwClear: Boolean,
        val privateFlags: Int,
        val privateFlagsAfter: Int,
        val translatorNull: Boolean,
        val translatorNullAfter: Boolean,
        val beforeRendererNull: Boolean,
        val afterRendererNull: Boolean,
        val acceleratedBefore: Boolean,
        val acceleratedAfter: Boolean,
        val requestedBefore: Boolean,
        val requestedAfter: Boolean,
        val receiverCleared: Boolean,
        val receiverPtr: Long,
        val receiverPtrZero: Boolean,
        val nameCleared: Boolean,
        val inode: String,
        val inodeCount: Int,
        val dupReleased: Boolean,
        val detail: String,
        val failReason: String,
        val proxyBefore: Long?,
        val proxyAfter: Long?,
    ) {
        /** @return True only when this mode captured a zero proxy. Null for [NEVER_CREATED]. */
        val proxyZero: Boolean? get() = if (oracleMode == RENDERER_RETIRED) proxyAfter?.let { it == 0L } else null

        /** Space-free key=value receipt. Empty proxy values mean the proxy was not read. */
        fun evidence(): String {
            if (oracleMode == FAIL_UNPROVED) {
                return "oracleMode=$FAIL_UNPROVED failReason=$failReason detail=$detail"
            }
            val fields = mutableListOf(
                "oracleMode=$oracleMode",
                "rootId=$rootId",
                "sdk=$sdk",
                "flags=$flags",
                "flagsAfter=$flagsAfter",
                "flagHwClear=$flagHwClear",
                "privateFlags=$privateFlags",
                "privateFlagsAfter=$privateFlagsAfter",
                "translatorNull=$translatorNull",
                "translatorNullAfter=$translatorNullAfter",
                "beforeRendererNull=$beforeRendererNull",
                "afterRendererNull=$afterRendererNull",
                "beforeHw=$acceleratedBefore",
                "afterHw=$acceleratedAfter",
                "beforeRequested=$requestedBefore",
                "afterRequested=$requestedAfter",
                "acceleratedBefore=$acceleratedBefore",
                "acceleratedAfter=$acceleratedAfter",
                "requestedBefore=$requestedBefore",
                "requestedAfter=$requestedAfter",
                "receiverCleared=$receiverCleared",
                "receiverPtr=$receiverPtr",
                "receiverPtrZero=$receiverPtrZero",
                "nameCleared=$nameCleared",
                "inode=$inode",
                "inodeCount=$inodeCount",
                "dupReleased=$dupReleased",
                "detail=$detail",
                "failReason=$failReason",
            )
            if (oracleMode == RENDERER_RETIRED) {
                val beforeProxy = proxyBefore
                val afterProxy = proxyAfter
                if (beforeProxy != null && afterProxy != null) {
                    fields += "proxyBefore=$beforeProxy"
                    fields += "proxyAfter=$afterProxy"
                    fields += "proxyZero=${afterProxy == 0L}"
                }
            } else if (oracleMode == NEVER_CREATED) {
                fields += "proxyBefore="
                fields += "proxyAfter="
            }
            return fields.joinToString(" ")
        }
    }

    /** @return A failed snapshot that cannot satisfy the native assertion. */
    internal fun unproved(detail: String): Retired {
        val token = detail.replace(Regex("[^A-Za-z0-9]+"), "_").trim('_').ifEmpty { FAIL_UNPROVED }.take(96)
        val reason = if (token.contains("UNPROVED")) token else "UNPROVED_$token"
        return Retired(
            oracleMode = FAIL_UNPROVED,
            proved = false,
            elapsedMs = SystemClock.elapsedRealtime(),
            rootId = 0,
            sdk = Build.VERSION.SDK_INT,
            flags = 0,
            flagsAfter = 0,
            flagHwClear = false,
            privateFlags = 0,
            privateFlagsAfter = 0,
            translatorNull = false,
            translatorNullAfter = false,
            beforeRendererNull = false,
            afterRendererNull = false,
            acceleratedBefore = false,
            acceleratedAfter = false,
            requestedBefore = false,
            requestedAfter = false,
            receiverCleared = false,
            receiverPtr = -1L,
            receiverPtrZero = false,
            nameCleared = false,
            inode = "",
            inodeCount = -1,
            dupReleased = false,
            detail = reason,
            failReason = reason,
            proxyBefore = null,
            proxyAfter = null,
        )
    }

    /**
     * Reads the live root on the owner thread and disposes the parcel duplicate before returning.
     *
     * @param pid Host process whose fd table is scanned. No other pid is opened.
     * @param root Actual ViewRootImpl created for this activation.
     * @param diagnostic Null outside the stall case. Stage stamps run only when it is present.
     */
    internal fun arm(pid: Int, root: ViewParent, diagnostic: Diagnostic? = null): Armed {
        diagnostic?.enter(Diagnostic.Stage.ARM)
        try {
            check(exempt()) { "UNPROVED hidden API exemption rejected" }
            val receiver = reference(root, "mInputEventReceiver")
                ?: throw IllegalStateException("UNPROVED input receiver missing")
            val channel = reference(receiver, "mInputChannel")
                ?: throw IllegalStateException("UNPROVED input channel missing")
            val channelPointer = requireLong(channel, "mPtr")
            check(channelPointer != 0L) { "UNPROVED channel mPtr is zero" }
            val name = channelName(channel)
            check(!name.isNullOrEmpty() && name != UNINITIALIZED_NAME) { "UNPROVED channel name empty" }
            val before = readSlot(root)
            val inode = parcelInode(pid, channel)
            val held = inodeCount(pid, inode)
            check(held >= 1) { "UNPROVED armed inode count=$held" }
            val mode = classify(before)
            if (diagnostic != null) {
                val rendererHash = when (mode) {
                    is Mode.Renderer -> System.identityHashCode(mode.renderer)
                    Mode.Never -> null
                }
                diagnostic.publishIdentity(
                    Diagnostic.Identity(
                        mode.name, pid, System.identityHashCode(root), System.identityHashCode(receiver),
                        System.identityHashCode(channel), rendererHash, inode, held, dupReleased = true,
                    ),
                )
            }
            return Armed(root, receiver, channel, inode, before, mode, held, dupReleased = true, diagnostic)
        } finally {
            diagnostic?.exit(Diagnostic.Stage.ARM)
        }
    }

    /** @return Socket inode of the flag-0 parcel duplicate, after that duplicate is recycled. */
    private fun parcelInode(pid: Int, channel: Any): String {
        val parcelable = channel as? Parcelable
            ?: throw IllegalStateException("UNPROVED channel is not Parcelable")
        var inode = ""
        var dupCount = -1
        val parcel = Parcel.obtain()
        try {
            val before = readSockets(pid)
            parcelable.writeToParcel(parcel, 0)
            val added = readSockets(pid).filterKeys { key -> key !in before }
            dupCount = added.size
            if (added.size == 1) {
                val link = added.values.single()
                if (link.startsWith("socket:[") && link.endsWith("]")) {
                    inode = link.substring("socket:[".length, link.length - 1)
                }
            }
        } finally {
            parcel.recycle()
        }
        check(dupCount == 1) { "UNPROVED parcel socket dup count=$dupCount" }
        check(inode.isNotEmpty() && inode.all { it.isDigit() }) { "UNPROVED parcel inode" }
        return inode
    }

    private class FdScan(
        val links: Map<Int, String>,
        val names: Int,
        val readSuccess: Int,
        val vanished: Int,
        val otherErrno: Int,
    )

    /** Full fdtable. ENOENT is a gone-fd race. Any other errno is not absence. */
    private fun scanFds(pid: Int): FdScan {
        val listed = File("/proc/$pid/fd").list()
            ?: throw IllegalStateException("UNPROVED fdtable unavailable")
        val links = LinkedHashMap<Int, String>()
        var readSuccess = 0
        var vanished = 0
        var otherErrno = 0
        for (name in listed) {
            val fd = name.toIntOrNull() ?: continue
            val link = try {
                Os.readlink("/proc/$pid/fd/$fd")
            } catch (error: ErrnoException) {
                if (error.errno == OsConstants.ENOENT) vanished++ else otherErrno++
                continue
            }
            readSuccess++
            if (link.startsWith("socket:[")) links[fd] = link
        }
        return FdScan(links, listed.size, readSuccess, vanished, otherErrno)
    }

    // shortcut: arm rejects the whole table and keeps no scan receipt, upgrade if arm-time errno is the gap
    private fun readSockets(pid: Int): Map<Int, String> {
        val scan = scanFds(pid)
        if (scan.otherErrno != 0) throw IllegalStateException("UNPROVED fd read")
        return scan.links
    }

    private fun inodeCount(pid: Int, inode: String): Int {
        val needle = "socket:[$inode]"
        return readSockets(pid).values.count { it == needle }
    }

    /** Retire proof. A non-ENOENT miss cannot become inode count zero. */
    private fun observedInodeCount(pid: Int, inode: String, diagnostic: Diagnostic?): Int {
        val scan = scanFds(pid)
        diagnostic?.noteScan(scan.names, scan.readSuccess, scan.vanished, scan.otherErrno)
        val matched = scan.links.values.count { it == "socket:[$inode]" }
        if (scan.otherErrno != 0 && matched == 0) return -1
        return matched
    }

    /** Reflection carrier only. Callers keep the typed [Slot] or sealed [Mode]. */
    internal class Slot(
        val rootId: Int,
        val sdk: Int,
        val flags: Int,
        val flagHwClear: Boolean,
        val privateFlags: Int,
        val translatorNull: Boolean,
        val renderer: Any?,
        val rendererNull: Boolean,
        val requested: Boolean,
        val accelerated: Boolean,
    )

    internal sealed interface Mode {
        val name: String

        class Renderer(val renderer: Any, val proxyBefore: Long) : Mode {
            override val name: String = RENDERER_RETIRED
        }

        data object Never : Mode {
            override val name: String = NEVER_CREATED
        }
    }

    private fun classify(slot: Slot): Mode {
        val renderer = slot.renderer
        if (renderer != null) {
            val proxy = requireLong(renderer, "mNativeProxy")
            check(proxy != 0L) { "UNPROVED renderer proxy is zero" }
            return Mode.Renderer(renderer, proxy)
        }
        check(slot.flagHwClear) { "UNPROVED flag set with null renderer" }
        check(!slot.requested) { "UNPROVED acceleration requested with null renderer" }
        check(!slot.accelerated) { "UNPROVED hardware accelerated with null renderer" }
        return Mode.Never
    }

    private fun readSlot(root: ViewParent): Slot {
        val attach = reference(root, "mAttachInfo")
            ?: throw IllegalStateException("UNPROVED mAttachInfo null")
        val renderer = reference(attach, "mThreadedRenderer")
        val attrs = reference(root, "mWindowAttributes") as? WindowManager.LayoutParams
            ?: throw IllegalStateException("UNPROVED mWindowAttributes type")
        val flags = attrs.flags
        val acceleratedBit = WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED
        return Slot(
            rootId = System.identityHashCode(root),
            sdk = Build.VERSION.SDK_INT,
            flags = flags,
            flagHwClear = (flags and acceleratedBit) == 0,
            privateFlags = requireInt(attrs, "privateFlags"),
            translatorNull = reference(root, "mTranslator") == null,
            renderer = renderer,
            rendererNull = renderer == null,
            requested = requireBoolean(attach, "mHardwareAccelerationRequested"),
            accelerated = requireBoolean(attach, "mHardwareAccelerated"),
        )
    }

    private fun observed(
        elapsedMs: Long,
        before: Slot,
        after: Slot,
        flagHwClear: Boolean,
        receiverCleared: Boolean,
        receiverPtr: Long,
        nameCleared: Boolean,
        inode: String,
        inodeCount: Int,
        dupReleased: Boolean,
        proved: Boolean,
        oracleMode: String,
        proxyBefore: Long?,
        proxyAfter: Long?,
    ): Retired {
        val reason = if (proved) OK else FAIL_UNPROVED
        return Retired(
            oracleMode = oracleMode,
            proved = proved,
            elapsedMs = elapsedMs,
            rootId = before.rootId,
            sdk = before.sdk,
            flags = before.flags,
            flagsAfter = after.flags,
            flagHwClear = flagHwClear,
            privateFlags = before.privateFlags,
            privateFlagsAfter = after.privateFlags,
            translatorNull = before.translatorNull,
            translatorNullAfter = after.translatorNull,
            beforeRendererNull = before.rendererNull,
            afterRendererNull = after.rendererNull,
            acceleratedBefore = before.accelerated,
            acceleratedAfter = after.accelerated,
            requestedBefore = before.requested,
            requestedAfter = after.requested,
            receiverCleared = receiverCleared,
            receiverPtr = receiverPtr,
            receiverPtrZero = receiverPtr == 0L,
            nameCleared = nameCleared,
            inode = inode,
            inodeCount = inodeCount,
            dupReleased = dupReleased,
            detail = reason,
            failReason = reason,
            proxyBefore = proxyBefore,
            proxyAfter = proxyAfter,
        )
    }

    private fun channelName(channel: Any): String? {
        val method = channel.javaClass.methods.firstOrNull { it.name == "getName" && it.parameterTypes.isEmpty() }
            ?: throw IllegalStateException("UNPROVED channel getName missing")
        val value = method.invoke(channel)
        check(value == null || value is String) { "UNPROVED channel name type" }
        return value as String?
    }

    private fun requireLong(instance: Any, name: String): Long {
        val field = requireField(instance.javaClass, name)
        check(field.type == Long::class.javaPrimitiveType) { "UNPROVED $name type" }
        return field.getLong(instance)
    }

    private fun requireInt(instance: Any, name: String): Int {
        val field = requireField(instance.javaClass, name)
        check(field.type == Int::class.javaPrimitiveType) { "UNPROVED $name type" }
        return field.getInt(instance)
    }

    private fun requireBoolean(instance: Any, name: String): Boolean {
        val field = requireField(instance.javaClass, name)
        check(field.type == Boolean::class.javaPrimitiveType) { "UNPROVED $name type" }
        return field.getBoolean(instance)
    }

    private fun reference(instance: Any, name: String): Any? {
        val field = requireField(instance.javaClass, name)
        check(!field.type.isPrimitive) { "UNPROVED $name type" }
        return field.get(instance)
    }

    private fun requireField(start: Class<*>, name: String): java.lang.reflect.Field {
        val found = findField(start, name) ?: throw IllegalStateException("UNPROVED $name missing")
        return found
    }

    private fun findField(start: Class<*>, name: String): java.lang.reflect.Field? {
        var type: Class<*>? = start
        while (type != null) {
            val found = type.declaredFields.firstOrNull { it.name == name }
            if (found != null) {
                found.isAccessible = true
                return found
            }
            type = type.superclass
        }
        return null
    }

    private fun exempt(): Boolean = HiddenApiBypass.addHiddenApiExemptions(
        "Landroid/view/ViewRootImpl;",
        "Landroid/view/View\$",
        "Landroid/view/InputEventReceiver;",
        "Landroid/view/InputChannel;",
        "Landroid/view/ThreadedRenderer;",
        "Landroid/graphics/HardwareRenderer;",
        "Landroid/view/WindowManager\$LayoutParams;",
    )

    /**
     * Fixed per-stage stamps for one stall case. A null reference skips every clock.
     * Dump text is not a native retirement receipt and cannot change the cutoff verdict.
     *
     * @param clock Stall case uses elapsedRealtime. Tests may inject a counter.
     */
    internal class Diagnostic(private val clock: () -> Long = { SystemClock.elapsedRealtime() }) {
        internal enum class Stage {
            ARM, RETIRE_CALLBACK, READ_SLOT, RECEIVER_CHANNEL, FD_SCAN, RENDERER,
            RETIRED_ESTABLISHED, DEFERRED_COMPLETE, READER_AWAIT,
        }

        /** Hashes are diagnostic only. Reference equality stays the retirement oracle. */
        internal class Identity(
            val mode: String,
            val hostPid: Int,
            val rootHash: Int,
            val receiverHash: Int,
            val channelHash: Int,
            val rendererHash: Int?,
            val inode: String,
            val fdCount: Int,
            val dupReleased: Boolean,
        )

        private class ScanCounts(val names: Int, val readSuccess: Int, val vanished: Int, val otherErrno: Int)

        /** The one post-cutoff completion read, not the later dump's retained-outcome read. */
        private class CompletionRead(val startedMs: Long, val finishedMs: Long, val present: Boolean,
            val elapsedMs: Long?, val proved: Boolean?)

        private val entered = AtomicLongArray(Stage.entries.size)
        private val exited = AtomicLongArray(Stage.entries.size)
        private val identityRef = AtomicReference<Identity?>(null)
        private val scanRef = AtomicReference<ScanCounts?>(null)
        private val retained = AtomicReference<Retired?>(null)
        private val deliveryMs = AtomicLong(UNSET)
        private val cutoffMs = AtomicLong(UNSET)
        private val readerTimeoutMs = AtomicLong(UNSET)
        private val postCutoffCompletionRead = AtomicReference<CompletionRead?>(null)

        /** Current-owner CPU readings for the retire FD scan only; negative means unavailable. */
        internal val fdScanCpuStartNanos = AtomicLong(UNSET)
        internal val fdScanCpuEndNanos = AtomicLong(UNSET)

        init {
            for (index in Stage.entries.indices) {
                entered.set(index, UNSET)
                exited.set(index, UNSET)
            }
        }

        /** @param stage Phase entered at most once for this arm or retire. */
        internal fun enter(stage: Stage) = stamp(entered, stage)

        /** @param stage Phase left at most once. A missing exit stays null in the dump. */
        internal fun exit(stage: Stage) = stamp(exited, stage)

        internal fun publishIdentity(identity: Identity) {
            identityRef.compareAndSet(null, identity)
        }

        /** First retire scan only. Later scans do not overwrite the receipt. */
        internal fun noteScan(names: Int, readSuccess: Int, vanished: Int, otherErrno: Int) {
            scanRef.compareAndSet(null, ScanCounts(names, readSuccess, vanished, otherErrno))
        }

        /** @param outcome First actual retire result, including a later unproved replacement. */
        internal fun retain(outcome: Retired) {
            retained.compareAndSet(null, outcome)
        }

        internal fun retained(): Retired? = retained.get()

        /** @param elapsedMs Clock already read by the complete caller. */
        internal fun noteDelivery(elapsedMs: Long) {
            deliveryMs.compareAndSet(UNSET, elapsedMs)
        }

        /** @param elapsedMs Original native cutoff. This does not read the clock. */
        internal fun noteCutoff(elapsedMs: Long) {
            cutoffMs.compareAndSet(UNSET, elapsedMs)
        }

        internal fun noteReaderTimeout() {
            readerTimeoutMs.compareAndSet(UNSET, clock())
        }

        /**
         * Stores only the actual post-cutoff read. No extra get, clock, or wait here.
         *
         * @param startedMs Clock immediately before nativeCompletion.get().
         * @param finishedMs Clock immediately after that same get.
         * @param present Whether that get returned a completion.
         * @param elapsedMs That completion's delivery time, or null.
         * @param proved That completion's proved flag, or null.
         */
        internal fun notePostCutoffCompletionRead(startedMs: Long, finishedMs: Long, present: Boolean,
            elapsedMs: Long?, proved: Boolean?) {
            postCutoffCompletionRead.compareAndSet(null, CompletionRead(startedMs, finishedMs, present, elapsedMs, proved))
        }

        /**
         * Reads each atomic once before any emit. The snapshot spans the recorded interval,
         * not one common instant; the retained-outcome get has its own adjacent bounds.
         * Missing stamps stay null, never zero.
         *
         * @param emit Called only from the existing finally dump, not the root owner.
         */
        internal fun dump(emit: (String) -> Unit) {
            val snapshotReadStartMs = clock()
            val identity = identityRef.get()
            val enteredAt = LongArray(Stage.entries.size) { entered.get(it) }
            val exitedAt = LongArray(Stage.entries.size) { exited.get(it) }
            val scan = scanRef.get()
            val cpuStartNanos = fdScanCpuStartNanos.get().takeIf { it >= 0L }
            val cpuEndNanos = fdScanCpuEndNanos.get().takeIf { it >= 0L }
            val cpuDeltaNanos = if (cpuStartNanos != null && cpuEndNanos != null && cpuEndNanos >= cpuStartNanos) {
                cpuEndNanos - cpuStartNanos
            } else null
            val deliveredAt = deliveryMs.get()
            val cutoff = cutoffMs.get()
            val readerTimeoutAt = readerTimeoutMs.get()
            val completionRead = postCutoffCompletionRead.get()
            val dumpOutcomeReadStartMs = clock()
            val outcome = retained.get()
            val dumpOutcomeReadEndMs = clock()
            val snapshotReadEndMs = clock()
            val timing = "snapshotReadStartMs=$snapshotReadStartMs snapshotReadEndMs=$snapshotReadEndMs " +
                "dumpOutcomeReadStartMs=$dumpOutcomeReadStartMs dumpOutcomeReadEndMs=$dumpOutcomeReadEndMs " +
                "readFinishMs=${text(enteredAt[Stage.RETIRED_ESTABLISHED.ordinal])} " +
                "deliveryMs=${text(deliveredAt)} cutoffMs=${text(cutoff)} " +
                "readerEnterMs=${text(enteredAt[Stage.READER_AWAIT.ordinal])} " +
                "readerReturnedMs=${text(exitedAt[Stage.READER_AWAIT.ordinal])} " +
                "readerTimeoutMs=${text(readerTimeoutAt)}"
            if (identity == null) {
                emit(
                    "native_diagnostic_probe_identity mode=null hostPid=null rootHash=null receiverHash=null " +
                        "channelHash=null rendererHash=null inode=null fdCount=null dupReleased=null",
                )
            } else {
                val rendererHash = identity.rendererHash?.toString() ?: "null"
                emit(
                    "native_diagnostic_probe_identity mode=${identity.mode} hostPid=${identity.hostPid} " +
                        "rootHash=${identity.rootHash} receiverHash=${identity.receiverHash} " +
                        "channelHash=${identity.channelHash} rendererHash=$rendererHash " +
                        "inode=${identity.inode} fdCount=${identity.fdCount} dupReleased=${identity.dupReleased}",
                )
            }
            for (stage in Stage.entries) {
                emit(
                    "native_diagnostic_probe_stage stage=${stage.name} enterMs=${text(enteredAt[stage.ordinal])} " +
                        "exitMs=${text(exitedAt[stage.ordinal])}",
                )
            }
            if (scan == null) {
                emit("native_diagnostic_probe_scan names=null readSuccess=null vanished=null otherErrno=null")
            } else {
                emit(
                    "native_diagnostic_probe_scan names=${scan.names} readSuccess=${scan.readSuccess} " +
                        "vanished=${scan.vanished} otherErrno=${scan.otherErrno}",
                )
            }
            emit(
                "native_diagnostic_probe_fd_scan_cpu unit=nanoseconds cpuStartNanos=$cpuStartNanos " +
                    "cpuEndNanos=$cpuEndNanos cpuDeltaNanos=$cpuDeltaNanos " +
                    "cpuStatus=${if (cpuDeltaNanos == null) "UNKNOWN" else "MEASURED"} " +
                    "snapshotReadStartMs=$snapshotReadStartMs snapshotReadEndMs=$snapshotReadEndMs",
            )
            emit(
                "native_diagnostic_probe_post_cutoff_completion_read readStartMs=${completionRead?.startedMs} " +
                    "readEndMs=${completionRead?.finishedMs} present=${completionRead?.present} " +
                    "proved=${completionRead?.proved} completionMs=${completionRead?.elapsedMs} cutoffMs=${text(cutoff)}",
            )
            val capturedOutcome = outcome?.takeIf { it.oracleMode != FAIL_UNPROVED }
            emit(
                "native_diagnostic_probe_outcome proved=${outcome?.proved?.toString() ?: "null"} " +
                    "failReason=${outcome?.failReason ?: "UNPROVED"} oracleMode=${outcome?.oracleMode ?: "null"} " +
                    "inodeCount=${capturedOutcome?.inodeCount?.toString() ?: "null"} $timing",
            )
            emit("native_diagnostic_probe_evidence ${outcome?.evidence() ?: "oracleMode=null failReason=UNPROVED"} $timing")
        }

        /**
         * Off-root check: idle clock stays quiet, a stage stamps once, and a late proved
         * outcome still dumps without a native receipt.
         */
        internal fun selfCheck() {
            var clocks = 0
            val idle = Diagnostic {
                clocks += 1
                5L
            }
            check(clocks == 0) { "disabled diagnostic clocked" }
            idle.enter(Stage.FD_SCAN)
            val stamped = idle.entered.get(Stage.FD_SCAN.ordinal)
            idle.enter(Stage.FD_SCAN)
            idle.exit(Stage.FD_SCAN)
            idle.exit(Stage.FD_SCAN)
            check(clocks == 2) { "repeat stage clocked" }
            check(idle.entered.get(Stage.FD_SCAN.ordinal) == stamped) { "repeat stage moved" }
            idle.fdScanCpuStartNanos.set(-2L)
            idle.fdScanCpuEndNanos.set(1L)
            var unavailableCpuChecked = false
            idle.dump { line ->
                if (line.startsWith("native_diagnostic_probe_fd_scan_cpu")) {
                    check(line.contains("cpuStartNanos=null cpuEndNanos=1 cpuDeltaNanos=null cpuStatus=UNKNOWN")) { line }
                    unavailableCpuChecked = true
                } else if (line.startsWith("native_diagnostic_probe_outcome")) {
                    check(line.contains("proved=null failReason=UNPROVED oracleMode=null inodeCount=null")) { line }
                }
            }
            check(unavailableCpuChecked) { "unavailable CPU dump missing" }
            for (mode in listOf(RENDERER_RETIRED, NEVER_CREATED)) {
                val proved = mode == RENDERER_RETIRED
                val late = Diagnostic { 99L }
                late.noteCutoff(10L)
                late.retain(sampleRetired(proved, mode))
                late.noteDelivery(40L)
                late.notePostCutoffCompletionRead(11L, 12L, false, null, null)
                late.fdScanCpuStartNanos.set(20L)
                late.fdScanCpuEndNanos.set(if (proved) 30L else 10L)
                var checkedLines = 0
                late.dump { line ->
                    check(line.startsWith("native_diagnostic_probe_")) { line }
                    check(!line.contains("native_retired")) { line }
                    check(!line.contains("PASS")) { line }
                    if (line.startsWith("native_diagnostic_probe_outcome")) {
                        checkedLines += 1
                        check(line.contains("proved=$proved")) { line }
                        check(line.contains("failReason=${if (proved) OK else FAIL_UNPROVED}")) { line }
                        check(line.contains("deliveryMs=40")) { line }
                        check(line.contains("cutoffMs=10")) { line }
                        check(line.contains("inodeCount=-1")) { line }
                        check(line.contains("readFinishMs=null")) { line }
                        check(line.contains("readerReturnedMs=null")) { line }
                        check(line.contains("readerTimeoutMs=null")) { line }
                        check(line.contains("dumpOutcomeReadStartMs=99 dumpOutcomeReadEndMs=99")) { line }
                        check(!line.contains("deliveryMs=0")) { line }
                        check(!line.contains("readFinishMs=0")) { line }
                    } else if (line.startsWith("native_diagnostic_probe_evidence")) {
                        checkedLines += 1
                        val fields = listOf("oracleMode=$mode", "rootId=1", "inode=1", "dupReleased=true",
                            "receiverCleared=true", "receiverPtr=0", "receiverPtrZero=true", "nameCleared=true",
                            "cutoffMs=10", "deliveryMs=40", "dumpOutcomeReadStartMs=99 dumpOutcomeReadEndMs=99")
                        check(fields.all { line.contains(it) }) { line }
                        if (mode == RENDERER_RETIRED) {
                            check(line.contains("proxyBefore=1 proxyAfter=0 proxyZero=true")) { line }
                        } else {
                            val neverFields = listOf("beforeRendererNull=true", "afterRendererNull=true",
                                "requestedBefore=false", "requestedAfter=false", "acceleratedBefore=false",
                                "acceleratedAfter=false", "flagHwClear=true", "proxyBefore= proxyAfter=")
                            check(neverFields.all { line.contains(it) } && !line.contains("proxyZero=")) { line }
                        }
                    } else if (line.startsWith("native_diagnostic_probe_fd_scan_cpu")) {
                        checkedLines += 1
                        check(line.contains("unit=nanoseconds cpuStartNanos=20 cpuEndNanos=${if (proved) 30 else 10}")) { line }
                        check(line.contains("cpuDeltaNanos=${if (proved) "10" else "null"} " +
                            "cpuStatus=${if (proved) "MEASURED" else "UNKNOWN"}")) { line }
                    } else if (line.startsWith("native_diagnostic_probe_post_cutoff_completion_read")) {
                        checkedLines += 1
                        check(line.contains("readStartMs=11 readEndMs=12 present=false proved=null completionMs=null")) { line }
                        check(!line.contains("dumpOutcomeRead")) { line }
                    }
                }
                check(checkedLines == 4) { "late outcome dump incomplete" }
            }
            var now = 100L
            val racing = Diagnostic { now++ }
            racing.noteCutoff(10L)
            val later = sampleRetired(proved = true)
            var emitted = 0
            var missingLines = 0
            racing.dump { line ->
                if (emitted++ == 0) {
                    racing.retain(later)
                    racing.enter(Stage.RETIRED_ESTABLISHED)
                    racing.noteDelivery(120L)
                    racing.notePostCutoffCompletionRead(121L, 122L, true, 120L, true)
                    racing.fdScanCpuStartNanos.set(20L)
                    racing.fdScanCpuEndNanos.set(30L)
                }
                if (line.startsWith("native_diagnostic_probe_outcome")) {
                    missingLines += 1
                    check(line.contains("proved=null failReason=UNPROVED oracleMode=null inodeCount=null")) { line }
                    check(line.contains("dumpOutcomeReadStartMs=101 dumpOutcomeReadEndMs=102")) { line }
                    check(line.contains("readFinishMs=null deliveryMs=null cutoffMs=10")) { line }
                } else if (line.startsWith("native_diagnostic_probe_evidence")) {
                    missingLines += 1
                    check(line.contains("oracleMode=null failReason=UNPROVED")) { line }
                    check(!line.contains("receiverPtr=")) { line }
                } else if (line.startsWith("native_diagnostic_probe_fd_scan_cpu")) {
                    missingLines += 1
                    check(line.contains("cpuStartNanos=null cpuEndNanos=null cpuDeltaNanos=null cpuStatus=UNKNOWN")) { line }
                } else if (line.startsWith("native_diagnostic_probe_post_cutoff_completion_read")) {
                    missingLines += 1
                    check(line.contains("readStartMs=null readEndMs=null present=null proved=null completionMs=null")) { line }
                }
            }
            check(missingLines == 4 && racing.retained() === later) { "late publish changed the earlier read" }
        }

        private fun stamp(slots: AtomicLongArray, stage: Stage) {
            val index = stage.ordinal
            if (slots.get(index) != UNSET) return
            val now = clock()
            slots.compareAndSet(index, UNSET, now)
        }

        private fun text(value: Long): String = if (value == UNSET) "null" else value.toString()

        private fun sampleRetired(proved: Boolean, mode: String = RENDERER_RETIRED): Retired = Retired(
            oracleMode = mode,
            proved = proved,
            elapsedMs = 1L,
            rootId = 1,
            sdk = 34,
            flags = 0,
            flagsAfter = 0,
            flagHwClear = true,
            privateFlags = 0,
            privateFlagsAfter = 0,
            translatorNull = true,
            translatorNullAfter = true,
            beforeRendererNull = mode == NEVER_CREATED,
            afterRendererNull = true,
            acceleratedBefore = false,
            acceleratedAfter = false,
            requestedBefore = false,
            requestedAfter = false,
            receiverCleared = true,
            receiverPtr = 0L,
            receiverPtrZero = true,
            nameCleared = true,
            inode = "1",
            inodeCount = -1,
            dupReleased = true,
            detail = if (proved) OK else FAIL_UNPROVED,
            failReason = if (proved) OK else FAIL_UNPROVED,
            proxyBefore = if (mode == RENDERER_RETIRED) 1L else null,
            proxyAfter = if (mode == RENDERER_RETIRED) 0L else null,
        )
    }
}
