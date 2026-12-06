package me.trinitrix.mirax.synthetic

import android.content.DialogInterface
import android.content.Intent
import android.graphics.Point
import android.graphics.Rect
import android.os.SystemClock
import android.view.InputDevice
import android.view.MotionEvent
import android.view.SurfaceView
import android.view.View
import android.view.ViewGroup
import androidx.core.view.descendants
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.UiDevice
import com.google.common.truth.Truth.assertThat
import java.io.DataInputStream
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.FutureTask
import java.util.concurrent.atomic.AtomicBoolean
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
import me.trinitrix.mirax.wfd.DebugOverlayView
import me.trinitrix.mirax.wfd.ManualAdbSocketHelperAdapter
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

    /** PLAY decodes fresh frames, opens the picture, forwards a tap and ends via the panel. */
    @Test(timeout = 45_000)
    fun loopbackPlayback_touch_panelDisconnect() {
        val context = instrumentation.targetContext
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
        val device = UiDevice.getInstance(instrumentation)
        device.wakeUp()
        device.executeShellCommand("wm dismiss-keyguard")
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
                        touchEnabled = true, showDebugOverlay = true, controlPanelEnabled = true,
                        controlPanelEntry = ControlPanelEntry.FLOATING_BUTTON, preventGestureExit = false,
                    ))
                    session.report(PrivilegeReport(helperRunning = true))
                    session.report(WifiReport(enabled = true))
                    session.handle(SessionAction.SetAdvertising(true))
                    SessionHost.commit(context)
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
                await("PLAY to request projection") {
                    source.checkServing()
                    requestedProjection.count == 0L
                }
                // Fulfill the normal owner launch effect through instrumentation, not privileged IPC.
                ActivityScenario.launch<PictureActivity>(Intent(context, PictureActivity::class.java)).use {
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
                    source.acceptUibc().use { peer ->
                        val input = DataInputStream(peer.getInputStream().buffered())
                        val descriptor = checkNotNull(SyntheticHidcReport.read(input))
                        assertThat(descriptor.hidType).isEqualTo(UibcPackets.HID_SINGLE_TOUCH)
                        assertThat(descriptor.usage).isEqualTo(UibcPackets.USAGE_REPORT_DESCRIPTOR)
                        assertThat(descriptor.payload).isEqualTo(UibcPackets.digitizerDescriptor(320, 240, 2))
                        tap(onMain { picturePoint(checkNotNull(PictureActivity.current())) })
                        assertFingerTap(input)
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
                        SessionHost.commit(context)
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

    private fun picturePoint(activity: PictureActivity): Point {
        val content = activity.findViewById<ViewGroup>(android.R.id.content)
        val surface = checkNotNull(content.descendants.filterIsInstance<SurfaceView>().single().boundsOnScreen())
        val overlay = checkNotNull(content.descendants.filterIsInstance<DebugOverlayView>().single().boundsOnScreen())
        val handle = checkNotNull(activity.controlButton.boundsOnScreen())
        return listOf(surface.centerX(), surface.left + surface.width() / 4).flatMap { x ->
            listOf(surface.centerY(), surface.top + 3 * surface.height() / 4).map { y -> Point(x, y) }
        }.first { !overlay.contains(it.x, it.y) && !handle.contains(it.x, it.y) }
    }

    private fun View.boundsOnScreen(): Rect? {
        val bounds = Rect()
        if (!isShown || !getLocalVisibleRect(bounds) || bounds.isEmpty) return null
        val location = IntArray(2)
        getLocationOnScreen(location)
        bounds.offset(location[0], location[1])
        return bounds
    }

    private fun tap(point: Point) {
        val downTime = SystemClock.uptimeMillis()
        val properties = arrayOf(MotionEvent.PointerProperties().apply { id = 0; toolType = MotionEvent.TOOL_TYPE_FINGER })
        for (action in listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)) {
            val coordinates = arrayOf(MotionEvent.PointerCoords().apply {
                x = point.x.toFloat()
                y = point.y.toFloat()
                pressure = if (action == MotionEvent.ACTION_DOWN) 1f else 0f
                size = 1f
            })
            val event = MotionEvent.obtain(
                downTime, SystemClock.uptimeMillis(), action, 1, properties, coordinates,
                0, 0, 1f, 1f, 0, 0, InputDevice.SOURCE_TOUCHSCREEN, 0,
            )
            try {
                assertThat(instrumentation.uiAutomation.injectInputEvent(event, true)).isTrue()
            } finally {
                event.recycle()
            }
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
}
