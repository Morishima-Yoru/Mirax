package me.trinitrix.mirax.synthetic

import android.content.BroadcastReceiver
import android.content.Context
import android.content.ContextWrapper
import android.content.DialogInterface
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Point
import android.graphics.Rect
import android.net.wifi.WifiManager
import android.os.SystemClock
import android.util.Log
import android.view.InputDevice
import android.view.MotionEvent
import android.view.SurfaceView
import android.view.View
import android.view.ViewGroup
import androidx.core.view.descendants
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.google.common.truth.Truth.assertThat
import java.io.DataInputStream
import java.net.Socket
import java.net.SocketTimeoutException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.FutureTask
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import me.trinitrix.mirax.MiraxApp
import me.trinitrix.mirax.SessionHost
import me.trinitrix.mirax.session.ControlPanelEntry
import me.trinitrix.mirax.session.MiraxSession
import me.trinitrix.mirax.session.PrivilegeReport
import me.trinitrix.mirax.session.ScreenPhase
import me.trinitrix.mirax.session.SessionAction
import me.trinitrix.mirax.session.SessionSettings
import me.trinitrix.mirax.session.VideoMode
import me.trinitrix.mirax.session.WfdOwner
import me.trinitrix.mirax.session.WifiReport
import me.trinitrix.mirax.ui.home.MainActivity
import me.trinitrix.mirax.ui.projection.PictureActivity
import me.trinitrix.mirax.ui.projection.pressPanelBack
import me.trinitrix.mirax.ui.projection.requirePictureFocus
import me.trinitrix.mirax.ui.projection.requireUnlockedDisplay
import me.trinitrix.mirax.wfd.DebugOverlayView
import me.trinitrix.mirax.wfd.ManualAdbSocketHelperAdapter
import me.trinitrix.mirax.wfd.MicrosoftCursorChannel
import me.trinitrix.mirax.wfd.P2pGroupState
import me.trinitrix.mirax.wfd.P2pNetworkBinder
import me.trinitrix.mirax.wfd.SinkConnectionController
import me.trinitrix.mirax.wfd.UibcPackets
import me.trinitrix.mirax.wfd.UibcTouchChannel
import me.trinitrix.mirax.wfd.WfdOwnerBridge
import me.trinitrix.mirax.wifi.WifiRadio
import org.junit.Test
import org.junit.runner.RunWith

/** Exercises the actual receiver and picture on an isolated debug install without a privileged owner. */
@RunWith(AndroidJUnit4::class)
class SyntheticProjectionDeviceTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()

    /** PLAY shows fresh frames, exchanges RTCP/cursor, forwards finger and pen, and exercises the panel. */
    @Test(timeout = 45_000)
    fun loopbackPlayback_touch_panelDisconnect() = loopbackPlayback(initialTouchEnabled = true)

    /** Negotiates HIDC with Touch off, then exercises the local gate without reconnecting. */
    @Test(timeout = 45_000)
    fun loopbackPlayback_initiallyOff_liveTouchGate() = loopbackPlayback(initialTouchEnabled = false)

    private fun loopbackPlayback(initialTouchEnabled: Boolean) {
        val context = instrumentation.targetContext
        val sessionContext = SyntheticWifiContext(context.applicationContext)
        val session = MiraxApp.instance.session
        val original = onMain {
            val snapshot = session.snapshot()
            check(snapshot.wfdOwner == WfdOwner.NONE && !snapshot.advertisingEnabled && !snapshot.showPicture &&
                !MainActivity.isShowing() && PictureActivity.current() == null) { "Tier 1 needs a cold, idle app" }
            session.exportSettings()
        }
        val originalWifi = WifiRadio.report(context)
        val originalBinder = P2pNetworkBinder.socketBinder
        val originalTransport = WfdOwnerBridge.groupTransport
        val originalExchange = WfdOwnerBridge.helperExchange
        val originalRunner = WfdOwnerBridge.ioRunner
        val epoch = "${UUID.randomUUID()}-1"
        val groupUp = AtomicBoolean(true)
        val requestedProjection = CountDownLatch(1)
        val transport = ManualAdbSocketHelperAdapter(groupExchange = { command ->
            when (command) {
                "GROUP_V2" -> if (groupUp.get()) {
                    "V2 $epoch UP ${SyntheticSource.ADDRESS}\tSynthetic Source"
                } else {
                    "V2 $epoch DOWN"
                }
                "END_V2 $epoch" -> if (groupUp.compareAndSet(true, false)) "QUEUED" else "STALE"
                else -> error("Unexpected synthetic group command: $command")
            }
        })
        context.requireUnlockedDisplay()
        SyntheticSource(SyntheticClip.firstAccessUnit(instrumentation.context.assets)).use { source ->
            try {
                val startingAt = SystemClock.elapsedRealtime()
                onMain {
                    P2pNetworkBinder.socketBinder = { _, _ -> true }
                    WfdOwnerBridge.groupTransport = { owner -> transport.takeIf { it.owner == owner } }
                    WfdOwnerBridge.ioRunner = { it.run() }
                    WfdOwnerBridge.helperExchange = { command, _ ->
                        when (command.substringBefore('\t').substringBefore(' ')) {
                            "ADVERTISE", "STOP_ADVERTISE" -> "OK"
                            "LISTENING" -> "YES"
                            "PAIRING_STATE" -> "PAIRED"
                            "WM_SIZE" -> null
                            "SHOW_PROJECTION" -> "OK".also { requestedProjection.countDown() }
                            else -> error("Unexpected synthetic owner command: $command")
                        }
                    }
                    session.applyProjectionSettings(original.copy(
                        touchEnabled = initialTouchEnabled, showDebugOverlay = true, controlPanelEnabled = true,
                        controlPanelEntry = ControlPanelEntry.FLOATING_BUTTON, preventGestureExit = false,
                    ))
                    session.report(PrivilegeReport(helperRunning = true))
                    session.report(WifiReport(enabled = true))
                    session.handle(SessionAction.SetAdvertising(true))
                    SessionHost.commit(sessionContext)
                }
                await("current owner group observation") {
                    val observation = WfdOwnerBridge.groupSnapshotV2() ?: return@await false
                    assertThat(observation.ownerRevision).isNotNull()
                    assertThat(observation.ownerRevision).isEqualTo(WfdOwnerBridge.ownerRevision(WfdOwner.HELPER))
                    assertThat(WfdOwnerBridge.isCurrentGroupOwner(observation)).isTrue()
                    assertThat(observation.epoch).isEqualTo(epoch)
                    assertThat((observation.state as P2pGroupState.Up).sourceAddress).isEqualTo(SyntheticSource.ADDRESS)
                    true
                }
                try {
                    await("PLAY to request projection") {
                        source.checkServing()
                        requestedProjection.count == 0L
                    }
                } catch (err: Exception) {
                    val snapshot = onMain { session.snapshot() }
                    val advertise = if (snapshot.wfdAdvertise == null) "null" else "present"
                    throw AssertionError(
                        "PLAY await failed: phase=${snapshot.phase}, advertisingEnabled=${snapshot.advertisingEnabled}, " +
                            "wfdOwner=${snapshot.wfdOwner}, wfdAdvertise=$advertise",
                        err,
                    )
                }
                // Fulfill the normal owner launch effect through instrumentation, not privileged IPC.
                ActivityScenario.launch<PictureActivity>(Intent(context, PictureActivity::class.java)).use { scenario ->
                    val decoder = SinkConnectionController.decoder
                    await("focused picture, visible overlay and fresh decoded video") {
                        source.checkServing()
                        onMain {
                            val activity = PictureActivity.current()
                            val content = activity?.findViewById<ViewGroup>(android.R.id.content)
                            val surface = content?.descendants?.filterIsInstance<SurfaceView>()?.firstOrNull()
                            val overlay = content?.descendants?.filterIsInstance<DebugOverlayView>()?.firstOrNull()
                            val stats = decoder.getDebugStats()
                            val snapshot = session.snapshot()
                            activity?.hasWindowFocus() == true && surface?.holder?.surface?.isValid == true &&
                                overlay?.boundsOnScreen() != null && snapshot.showPicture &&
                                snapshot.phase == ScreenPhase.CONNECTED && snapshot.selectedMode == VideoMode(320, 240, 15) &&
                                stats.framesDecoded >= 2 && decoder.lastFrameElapsedRealtimeMs > startingAt
                        }
                    }
                    assertRtcpExchange(source)
                    assertCursorPosition(source)
                    source.acceptUibc().use { peer ->
                        val input = DataInputStream(peer.getInputStream().buffered())
                        val descriptor = checkNotNull(SyntheticHidcReport.read(input))
                        assertThat(descriptor.hidType).isEqualTo(UibcPackets.HID_SINGLE_TOUCH)
                        assertThat(descriptor.usage).isEqualTo(UibcPackets.USAGE_REPORT_DESCRIPTOR)
                        assertThat(descriptor.payload).isEqualTo(UibcPackets.digitizerDescriptor(320, 240, 2))
                        if (initialTouchEnabled) {
                            val (down, move) = onMain { picturePoints(checkNotNull(PictureActivity.current())) }
                            scenario.tap(down)
                            assertFingerTap(input)
                            scenario.assertPenStroke(input, down, move)
                        } else {
                            lateinit var activity: PictureActivity
                            scenario.onActivity { activity = it }
                            scenario.assertLiveTouchGate(source, peer, input, activity, sessionContext)
                        }
                        openPanel(session)
                        scenario.pressPanelBack()
                        val framesAtCollapse = decoder.getDebugStats().framesDecoded
                        await("collapsed panel with continued playback") {
                            onMain {
                                val snapshot = session.snapshot()
                                !snapshot.controlPanelExpanded && snapshot.phase == ScreenPhase.CONNECTED &&
                                    snapshot.showPicture && PictureActivity.current()?.controlPanelRoot?.visibility == View.GONE &&
                                    decoder.getDebugStats().framesDecoded > framesAtCollapse
                            }
                        }
                        Log.i(TAG, "Panel collapsed while CONNECTED; decoder produced another frame")
                        openPanel(session)
                        onMain { check(checkNotNull(PictureActivity.current()).controlPanelEndButton.performClick()) }
                        await("end connection confirmation") {
                            onMain { PictureActivity.current()?.endConnectionDialog?.isShowing == true }
                        }
                        onMain {
                            val dialog = checkNotNull(PictureActivity.current()?.endConnectionDialog)
                            check(dialog.getButton(DialogInterface.BUTTON_POSITIVE).performClick())
                        }
                        source.awaitDisconnect()
                        await("guarded END and local teardown") {
                            onMain {
                                !groupUp.get() && PictureActivity.current() == null && !session.snapshot().showPicture &&
                                    session.snapshot().advertisingEnabled && !UibcTouchChannel.canForwardInput() &&
                                    decoder.getDebugStats().framesDecoded == 0L
                            }
                        }
                        check((0..64).any { SyntheticHidcReport.read(input) == null }) { "UIBC peer did not close" }
                    }
                }
            } finally {
                onMain {
                    try {
                        session.handle(SessionAction.SetAdvertising(false))
                        session.report(PrivilegeReport())
                        session.report(originalWifi)
                        session.applyProjectionSettings(original)
                        SessionHost.commit(sessionContext)
                    } finally {
                        P2pNetworkBinder.socketBinder = originalBinder
                        WfdOwnerBridge.groupTransport = originalTransport
                        WfdOwnerBridge.helperExchange = originalExchange
                        WfdOwnerBridge.ioRunner = originalRunner
                    }
                }
            }
        }
    }

    private fun MiraxSession.applyProjectionSettings(settings: SessionSettings) {
        handle(SessionAction.SetTouchEnabled(settings.touchEnabled))
        handle(SessionAction.SetShowDebugOverlay(settings.showDebugOverlay))
        handle(SessionAction.SetControlPanelEnabled(settings.controlPanelEnabled))
        handle(SessionAction.SetControlPanelEntry(settings.controlPanelEntry))
        handle(SessionAction.SetPreventGestureExit(settings.preventGestureExit))
    }

    private fun assertRtcpExchange(source: SyntheticSource) {
        val reply = source.exchangeRtcp()
        val report = ByteBuffer.wrap(reply.data)
        assertThat(reply.address.hostAddress).isEqualTo(SyntheticSource.ADDRESS)
        assertThat(reply.port).isEqualTo(19_001)
        assertThat(report.getInt(0)).isEqualTo(0x81C90007.toInt())
        assertThat(report.getInt(8)).isEqualTo(SyntheticRtp.SSRC)
        Log.i(TAG, "RTCP RR from ${reply.address.hostAddress}:${reply.port} echoed SR LSR=0x${report.getInt(24).toString(16)}")
    }

    private fun assertCursorPosition(source: SyntheticSource) {
        val observed = AtomicReference<Point?>()
        val original = onMain {
            checkNotNull(MicrosoftCursorChannel.onPosition).also { position ->
                MicrosoftCursorChannel.onPosition = { x, y ->
                    position(x, y)
                    observed.set(Point(x, y))
                }
            }
        }
        try {
            val expected = Point(73, 41)
            source.sendCursorPosition(expected.x, expected.y)
            await("parsed loopback cursor position $expected") { observed.get() == expected }
            Log.i(TAG, "Cursor UDP position handled: $expected")
        } finally {
            onMain { MicrosoftCursorChannel.onPosition = original }
        }
    }

    private fun openPanel(session: MiraxSession) {
        onMain {
            val handle = checkNotNull(PictureActivity.current()).controlButton
            assertThat(handle.boundsOnScreen()).isNotNull()
            assertThat(handle.performClick()).isTrue()
        }
        await("projection control panel") {
            onMain {
                session.snapshot().controlPanelExpanded &&
                    PictureActivity.current()?.controlPanelRoot?.boundsOnScreen() != null
            }
        }
    }

    /**
     * Verify that changing Touch during playback releases the held contact without reconnecting.
     * @param source Loopback source serving the current session.
     * @param peer UIBC connection used to check silence while Touch is off.
     * @param input HID reports from the receiver.
     * @param activity Original projection activity that must keep focus.
     * @param sessionContext Context used to commit each gate change.
     */
    private fun ActivityScenario<PictureActivity>.assertLiveTouchGate(
        source: SyntheticSource,
        peer: Socket,
        input: DataInputStream,
        activity: PictureActivity,
        sessionContext: Context,
    ) {
        val session = MiraxApp.instance.session
        fun requireFocusedPicture(touchEnabled: Boolean): PictureActivity {
            val snapshot = session.snapshot()
            check(PictureActivity.current() === activity && activity.hasWindowFocus() &&
                snapshot.phase == ScreenPhase.CONNECTED && snapshot.showPicture && !snapshot.controlPanelExpanded &&
                activity.controlPanelRoot.visibility == View.GONE && !activity.isProtectionWaiting
            ) { "The scenario's picture must own focus with the panel hidden during playback" }
            assertThat(snapshot.touchEnabled).isEqualTo(touchEnabled)
            return activity
        }
        fun setTouchEnabled(enabled: Boolean) = onMain {
            requireFocusedPicture(!enabled)
            session.handle(SessionAction.SetTouchEnabled(enabled))
            SessionHost.commit(sessionContext)
            PictureActivity.refreshIfShowing()
            requireFocusedPicture(enabled)
        }

        assertThat(readFingerFrame(input)).isNull()
        assertThat(readType2Input(input)).isEqualTo(byteArrayOf((UibcPackets.MAX_CONTACTS + 1).toByte(), 0, 0, 0, 0, 0, 0, 0))
        tap(onMain { picturePoints(requireFocusedPicture(false)).first })
        assertUibcQuiet(peer, input, "with Touch initially off")

        setTouchEnabled(true)
        withFingerDown(onMain { picturePoints(requireFocusedPicture(true)).first }) {
            val slot = checkNotNull(readFingerFrame(input, 0x07)) { "No finger DOWN reached the source" }
            assertUibcQuiet(peer, input, "while the finger is held with Touch on")
            setTouchEnabled(false)
            assertThat(readFingerFrame(input, 0x06)).isEqualTo(slot)
        }

        tap(onMain { picturePoints(requireFocusedPicture(false)).first })
        val decoder = SinkConnectionController.decoder
        val framesAtTap = decoder.getDebugStats().framesDecoded
        await("continued playback with Touch off") {
            source.checkServing()
            onMain {
                requireFocusedPicture(false)
                decoder.getDebugStats().framesDecoded > framesAtTap
            }
        }
        assertUibcQuiet(peer, input, "after disabling Touch")
        source.checkServing()
    }

    /** @return The slot carrying the expected contact flags, or null for an empty frame. */
    private fun readFingerFrame(input: DataInputStream, expectedFlags: Int? = null): Int? {
        var contactSlot: Int? = null
        for (slot in 1..UibcPackets.MAX_CONTACTS) {
            val payload = readType2Input(input)
            check(payload.size == 10 && payload[0].toInt() == slot) { "Expected HIDC finger slot $slot" }
            val count = payload[9].toInt()
            if (count == 0) {
                assertThat(payload.copyOfRange(1, 7)).isEqualTo(ByteArray(6))
            } else {
                val flags = payload[1].toInt()
                check(count == 1 && flags == expectedFlags && payload[2] == 0.toByte() && contactSlot == null) {
                    "Unexpected HIDC contact in slot $slot: count=$count flags=$flags expected=$expectedFlags"
                }
                contactSlot = slot
            }
        }
        return contactSlot
    }

    private fun readType2Input(input: DataInputStream): ByteArray {
        val report = checkNotNull(SyntheticHidcReport.read(input)) { "UIBC closed before the type-2 input report" }
        assertThat(report.hidType).isEqualTo(UibcPackets.HID_SINGLE_TOUCH)
        assertThat(report.usage).isEqualTo(UibcPackets.USAGE_INPUT_REPORT)
        return report.payload
    }

    private fun assertUibcQuiet(peer: Socket, input: DataInputStream, phase: String) {
        val reportTimeout = peer.soTimeout
        peer.soTimeout = 1_000
        try {
            val firstByte = input.read()
            error(if (firstByte == -1) "UIBC closed $phase" else "Unexpected UIBC data $phase")
        } catch (_: SocketTimeoutException) {
            // Only a timeout before the first byte at a report boundary proves silence.
        } finally {
            peer.soTimeout = reportTimeout
        }
    }

    private fun assertFingerTap(input: DataInputStream) {
        var pressedSlot = 0
        repeat(3 * (UibcPackets.MAX_CONTACTS + 1)) {
            val report = checkNotNull(SyntheticHidcReport.read(input)) { "UIBC closed before the tap" }
            assertThat(report.hidType).isEqualTo(UibcPackets.HID_SINGLE_TOUCH)
            val payload = report.payload
            if (report.usage == UibcPackets.USAGE_INPUT_REPORT && payload.size == 10 && payload[9] == 1.toByte()) {
                val slot = payload[0].toInt()
                assertThat(slot).isIn(1..UibcPackets.MAX_CONTACTS)
                if (payload[1] == 7.toByte()) pressedSlot = slot
                if (payload[1] == 6.toByte() && slot == pressedSlot) return
            }
        }
        error("No paired finger-down and finger-up reports reached the source")
    }

    /**
     * Verify the pen moves and releases at its last reported position.
     * @param input HID reports from the receiver.
     * @param down Initial screen position.
     * @param move Screen position for MOVE and UP.
     */
    private fun ActivityScenario<PictureActivity>.assertPenStroke(input: DataInputStream, down: Point, move: Point) {
        val downTime = SystemClock.uptimeMillis()
        val stylus = MotionEvent.TOOL_TYPE_STYLUS
        injectPointer(down, stylus, MotionEvent.ACTION_DOWN, downTime)
        val moved = try {
            val started = readPenPosition(input, 0x21)
            injectPointer(move, stylus, MotionEvent.ACTION_MOVE, downTime)
            readPenPosition(input, 0x21).also { assertThat(it).isNotEqualTo(started) }
        } finally {
            injectPointer(move, stylus, MotionEvent.ACTION_UP, downTime)
        }
        assertThat(readPenPosition(input, 0x20)).isEqualTo(moved)
        Log.i(TAG, "UIBC pen DOWN/MOVE/UP received; released at $moved")
    }

    private fun readPenPosition(input: DataInputStream, expectedFlags: Int): Point {
        repeat(UibcPackets.MAX_CONTACTS + 1) {
            val report = checkNotNull(SyntheticHidcReport.read(input)) { "UIBC closed before the pen report" }
            assertThat(report.hidType).isEqualTo(UibcPackets.HID_SINGLE_TOUCH)
            val payload = report.payload
            if (report.usage == UibcPackets.USAGE_INPUT_REPORT && payload.size == 8 &&
                payload[0].toInt() == UibcPackets.MAX_CONTACTS + 1) {
                val data = ByteBuffer.wrap(payload).order(ByteOrder.LITTLE_ENDIAN)
                assertThat(payload[1].toInt()).isEqualTo(expectedFlags)
                val pressure = data.getShort(6).toInt()
                if (expectedFlags == 0x21) assertThat(pressure).isIn(1..UibcPackets.MAX_PEN_PRESSURE)
                else assertThat(pressure).isEqualTo(0)
                return Point(data.getShort(2).toInt(), data.getShort(4).toInt())
            }
        }
        error("No pen report with expected flags 0x${expectedFlags.toString(16)} reached the source")
    }

    private fun picturePoints(activity: PictureActivity): Pair<Point, Point> {
        val content = activity.findViewById<ViewGroup>(android.R.id.content)
        val surface = checkNotNull(content.descendants.filterIsInstance<SurfaceView>().single().boundsOnScreen())
        val overlay = checkNotNull(content.descendants.filterIsInstance<DebugOverlayView>().single().boundsOnScreen())
        val handle = checkNotNull(activity.controlButton.boundsOnScreen())
        return listOf(surface.centerX(), surface.left + surface.width() / 4).flatMap { x ->
            listOf(surface.centerY(), surface.top + 3 * surface.height() / 4).map { y ->
                Point(x, y) to Point(x + surface.width() / 16, y)
            }
        }.first { (down, move) ->
            listOf(down, move).all { surface.contains(it.x, it.y) && !overlay.contains(it.x, it.y) && !handle.contains(it.x, it.y) }
        }
    }

    private fun View.boundsOnScreen(): Rect? {
        val bounds = Rect()
        if (!isShown || !getLocalVisibleRect(bounds) || bounds.isEmpty) return null
        val location = IntArray(2)
        getLocationOnScreen(location)
        bounds.offset(location[0], location[1])
        return bounds
    }

    /** @param point Visible picture position for one finger tap in screen coordinates. */
    private fun ActivityScenario<PictureActivity>.tap(point: Point) = withFingerDown(point) {}

    /**
     * Attempt UP only after a successful DOWN, even if the held-contact assertion fails.
     * @param point Screen position shared by both events.
     * @param whileDown Assertions or gate changes to perform before releasing the finger.
     */
    private fun ActivityScenario<PictureActivity>.withFingerDown(point: Point, whileDown: () -> Unit) {
        val downTime = SystemClock.uptimeMillis()
        val finger = MotionEvent.TOOL_TYPE_FINGER
        injectPointer(point, finger, MotionEvent.ACTION_DOWN, downTime)
        try {
            whileDown()
        } finally {
            injectPointer(point, finger, MotionEvent.ACTION_UP, downTime)
        }
    }

    /**
     * Recheck focus and the current uncovered picture targets before injecting each event.
     * @param point Expected screen position, outside the overlay and handle.
     * @param tool Finger or stylus tool type.
     * @param action Motion action for this sample.
     * @param downTime Uptime in milliseconds shared by the contact sequence.
     */
    private fun ActivityScenario<PictureActivity>.injectPointer(point: Point, tool: Int, action: Int, downTime: Long) {
        val source = if (tool == MotionEvent.TOOL_TYPE_STYLUS) InputDevice.SOURCE_STYLUS else InputDevice.SOURCE_TOUCHSCREEN
        val properties = arrayOf(MotionEvent.PointerProperties().apply { id = 0; toolType = tool })
        val coordinates = arrayOf(MotionEvent.PointerCoords().apply {
            x = point.x.toFloat()
            y = point.y.toFloat()
            pressure = if (action == MotionEvent.ACTION_UP) 0f else 1f
            size = 1f
        })
        val event = MotionEvent.obtain(
            downTime, SystemClock.uptimeMillis(), action, 1, properties, coordinates,
            0, 0, 1f, 1f, 0, 0, source, 0,
        )
        try {
            val automation = instrumentation.uiAutomation
            requirePictureFocus { activity ->
                val (down, move) = picturePoints(activity)
                check(point == down || point == move) { "Synthetic pointer target moved outside the picture" }
            }
            assertThat(automation.injectInputEvent(event, true)).isTrue()
        } finally {
            event.recycle()
        }
    }

    private fun await(description: String, predicate: () -> Boolean) {
        val deadline = SystemClock.elapsedRealtime() + 10_000L
        while (SystemClock.elapsedRealtime() < deadline) {
            if (predicate()) return
            SystemClock.sleep(50L)
        }
        error("Timed out waiting for $description")
    }

    private fun <T> onMain(block: () -> T): T {
        val task = FutureTask<T> { block() }
        instrumentation.runOnMainSync(task)
        return task.get()
    }

    /**
     * Keeps the device's sticky Wi-Fi state from replacing the synthetic report.
     *
     * @param base The real application context that owns receiver registration and cleanup.
     */
    private class SyntheticWifiContext(base: Context) : ContextWrapper(base) {
        override fun getApplicationContext(): Context = this

        override fun registerReceiver(receiver: BroadcastReceiver?, filter: IntentFilter, flags: Int): Intent? {
            val isolatedFilter = if (receiver != null && filter.countActions() == 1 &&
                filter.hasAction(WifiManager.WIFI_STATE_CHANGED_ACTION)
            ) {
                IntentFilter("me.trinitrix.mirax.synthetic.IGNORED_WIFI_STATE_CHANGED")
            } else {
                filter
            }
            return super.registerReceiver(receiver, isolatedFilter, flags)
        }
    }

    private companion object {
        const val TAG = "MiraxTier1Test"
    }
}
