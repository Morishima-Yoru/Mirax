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
import android.os.Bundle
import android.os.Looper
import android.os.Process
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
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.attribute.BasicFileAttributes
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.FutureTask
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import me.trinitrix.mirax.MiraxApp
import me.trinitrix.mirax.SessionHost
import me.trinitrix.mirax.baseline.CaseEvidence
import me.trinitrix.mirax.baseline.DeviceBaselineRule
import me.trinitrix.mirax.session.ControlPanelEntry
import me.trinitrix.mirax.session.MiraxSession
import me.trinitrix.mirax.session.PrivilegeReport
import me.trinitrix.mirax.session.ProjectionFixtureDefaults
import me.trinitrix.mirax.session.ScreenPhase
import me.trinitrix.mirax.session.SessionAction
import me.trinitrix.mirax.session.SessionSettings
import me.trinitrix.mirax.session.VideoMode
import me.trinitrix.mirax.session.WfdOwner
import me.trinitrix.mirax.session.WifiReport
import me.trinitrix.mirax.ui.home.MainActivity
import me.trinitrix.mirax.ui.projection.PictureActivity
import me.trinitrix.mirax.ui.projection.PicturePointer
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
import org.json.JSONObject
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** Exercises the actual receiver and picture on an isolated debug install without a privileged owner. */
@RunWith(AndroidJUnit4::class)
class SyntheticProjectionDeviceTest {
    @get:Rule
    val baseline = DeviceBaselineRule("synthetic", structured = true)

    private val instrumentation = InstrumentationRegistry.getInstrumentation()

    /** PLAY shows fresh frames, exchanges RTCP/cursor, forwards finger and pen, and exercises the panel. */
    @Test(timeout = 45_000)
    fun loopbackPlayback_touch_panelDisconnect() = loopbackPlayback(initialTouchEnabled = true)

    /** Negotiates HIDC with Touch off, then exercises the local gate without reconnecting. */
    @Test(timeout = 45_000)
    fun loopbackPlayback_initiallyOff_liveTouchGate() = loopbackPlayback(initialTouchEnabled = false)

    private fun loopbackPlayback(initialTouchEnabled: Boolean) {
        val context = instrumentation.targetContext
        val fixtureMode = VideoMode(320, 240, 24)
        val fingerRequest = reserveFingerRequest(context, initialTouchEnabled)
        val sessionContext = SyntheticWifiContext(context.applicationContext)
        val session = MiraxApp.instance.session
        val original = onMain {
            val snapshot = session.snapshot()
            check(snapshot.wfdOwner == WfdOwner.NONE && !snapshot.advertisingEnabled && !snapshot.showPicture &&
                !MainActivity.isShowing() && PictureActivity.current() == null) { "Synthetic E2E needs a cold, idle app" }
            session.exportSettings()
        }
        CaseEvidence.action("cold-idle-verified", "initialTouchEnabled=$initialTouchEnabled")
        CaseEvidence.assertion("cold-idle-verified", true, "cold idle session snapshot verified")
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
                    // The frozen M3 offer only admits offered modes; the debug fixture offers this one without persisting.
                    ProjectionFixtureDefaults.offeredModes = setOf(fixtureMode)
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
                CaseEvidence.action("play-requested", "source serving and projection requested")
                // Fulfill the normal owner launch effect through instrumentation, not privileged IPC.
                ActivityScenario.launch<PictureActivity>(Intent(context, PictureActivity::class.java)).use { scenario ->
                    val decoder = SinkConnectionController.decoder
                    val waitState = AtomicReference("")
                    try {
                        await("focused picture, visible overlay and fresh decoded video") {
                            source.checkServing()
                            onMain {
                                val activity = PictureActivity.current()
                                val content = activity?.findViewById<ViewGroup>(android.R.id.content)
                                val surface = content?.descendants?.filterIsInstance<SurfaceView>()?.firstOrNull()
                                val overlay = content?.descendants?.filterIsInstance<DebugOverlayView>()?.firstOrNull()
                                val stats = decoder.getDebugStats()
                                val snapshot = session.snapshot()
                                // Codec callbacks are optional on some OMX implementations; decoded frames prove progress.
                                val ready = activity?.hasWindowFocus() == true &&
                                    surface?.holder?.surface?.isValid == true &&
                                    overlay?.boundsOnScreen() != null && snapshot.showPicture &&
                                    snapshot.phase == ScreenPhase.CONNECTED && snapshot.selectedMode == fixtureMode &&
                                    stats.framesDecoded >= 2
                                if (!ready) {
                                    waitState.set(
                                        "focus=${activity?.hasWindowFocus()} surface=${surface?.holder?.surface?.isValid} " +
                                            "overlay=${overlay?.boundsOnScreen()} show=${snapshot.showPicture} " +
                                            "phase=${snapshot.phase} selected=${snapshot.selectedMode} " +
                                            "frames=${stats.framesDecoded} last=${decoder.lastFrameElapsedRealtimeMs} " +
                                            "start=$startingAt",
                                    )
                                }
                                ready
                            }
                        }
                    } catch (err: Exception) {
                        throw IllegalStateException("${err.message}: ${waitState.get()}", err)
                    }
                    assertRtcpExchange(source)
                    assertCursorPosition(source)
                    CaseEvidence.action("projection-active", "focused picture, RTCP and cursor verified")
                    CaseEvidence.assertion("projection-active", true, "frame decode, RTCP and cursor checks passed")
                    source.acceptUibc().use { peer ->
                        val input = DataInputStream(peer.getInputStream().buffered())
                        val descriptor = checkNotNull(SyntheticHidcReport.read(input))
                        val expectedSize = onMain {
                            SessionHost.pictureDisplaySize(context, session.snapshot().miraxDisplayId)
                        }
                        assertThat(descriptor.hidType).isEqualTo(UibcPackets.HID_SINGLE_TOUCH)
                        assertThat(descriptor.usage).isEqualTo(UibcPackets.USAGE_REPORT_DESCRIPTOR)
                        assertThat(descriptor.payload).isEqualTo(
                            UibcPackets.digitizerDescriptor(
                                320, 240, 2, physicalSize = expectedSize.forPicture(320, 240),
                            ),
                        )
                        CaseEvidence.action("touch-pen-delivery", "initialTouchEnabled=$initialTouchEnabled")
                        if (initialTouchEnabled) {
                            val (down, move) = onMain { picturePoints(checkNotNull(PictureActivity.current())) }
                            scenario.tap(down)
                            assertFingerTap(input)
                            scenario.assertPenStroke(input, down, move)
                        } else {
                            scenario.assertLiveTouchGate(source, peer, input, sessionContext, fingerRequest)
                        }
                        CaseEvidence.assertion("touch-pen-delivery", true, "UIBC finger and pen delivery checks passed")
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
                        CaseEvidence.action("panel-collapsed", "panel collapsed while CONNECTED; decode advanced")
                        CaseEvidence.assertion("panel-collapsed-playback", true, "panel hidden and decoder advanced")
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
                        CaseEvidence.action("panel-end", "END confirmed; local teardown and UIBC close verified")
                    }
                }
            } finally {
                onMain {
                    try {
                        session.handle(SessionAction.SetAdvertising(false))
                        session.report(PrivilegeReport())
                        session.report(originalWifi)
                        ProjectionFixtureDefaults.offeredModes = emptySet()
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

    /**
     * Reserves the one opt-in request before starting synthetic playback.
     * @param context Instrumentation target context, not the test APK context.
     * @param initialTouchEnabled Whether this is the other, initially-on selector.
     * @return The reserved request, or null only when the argument is absent.
     */
    private fun reserveFingerRequest(context: Context, initialTouchEnabled: Boolean): FingerRequest? {
        val args = InstrumentationRegistry.getArguments()
        if (!args.containsKey(FINGER_ARG)) return null
        check(!initialTouchEnabled && args.keySet() == setOf("class", FINGER_ARG) &&
            args.getString("class") == FINGER_SELECTOR
        ) {
            "Mirax finger request requires the exact initially-off selector"
        }
        val match = checkNotNull(args.getString(FINGER_ARG)?.let(FINGER_VALUE::matchEntire)) {
            "Malformed Mirax finger request"
        }
        val (nonce, mode, deadline) = match.destructured
        val deadlineMs = checkNotNull(deadline.toLongOrNull()) { "Malformed Mirax finger deadline" }
        val remainingMs = deadlineMs - SystemClock.elapsedRealtime()
        check(remainingMs > 0L) { "Expired Mirax finger request" }
        check(remainingMs <= 30_000L) { "Mirax finger request exceeds the 30 second window" }

        // Inspect the existing directory before the cacheDir accessor can create it.
        val cache = context.dataDir.canonicalFile.resolve("cache")
        check(Files.isDirectory(cache.toPath(), NOFOLLOW_LINKS) && context.cacheDir.canonicalFile == cache) {
            "Invalid target cache directory for Mirax finger request"
        }
        val directory = cache.toPath().resolve("mirax-windows-e2e")
        return FingerRequest(nonce, deadlineMs, directory, armed = mode == "armed")
    }

    /** One event authorized by the parent after the picture became ready. */
    private data class FingerGrant(val challenge: String, val eventId: String, val deadlineMs: Long)

    /**
     * One launch request bound to the target app's existing trace nonce.
     * @param nonce Exact lower-case hexadecimal binding.
     * @param deadlineMs Exclusive device elapsed-realtime deadline.
     * @param directory Fixed trace directory inside the target app cache.
     * @param armed Whether a second, late grant is mandatory.
     */
    private class FingerRequest(
        val nonce: String,
        val deadlineMs: Long,
        private val directory: Path,
        val armed: Boolean,
    ) {
        private val used = directory.resolve("finger-$nonce.used")
        private val reservation: BasicFileAttributes

        init {
            requireBoundNonce()
            check(SystemClock.elapsedRealtime() < deadlineMs) { "Expired Mirax finger request" }
            Files.createFile(used)
            reservation = Files.readAttributes(used, BasicFileAttributes::class.java, NOFOLLOW_LINKS)
            check(reservation.isRegularFile && reservation.size() == 0L && reservation.fileKey() != null) {
                "Invalid finger reservation"
            }
        }

        /** Verifies the exact bounded nonce without following links or waiting on MAIN. */
        private fun requireBoundNonce() {
            check(Looper.myLooper() !== Looper.getMainLooper()) { "Mirax finger nonce must be read off MAIN" }
            val marker = directory.resolve("nonce")
            check(Files.isDirectory(directory.parent, NOFOLLOW_LINKS) && Files.isDirectory(directory, NOFOLLOW_LINKS) &&
                Files.isRegularFile(marker, NOFOLLOW_LINKS)
            ) { "Invalid Mirax finger nonce path" }
            val bytes = Files.newInputStream(marker, NOFOLLOW_LINKS).use { it.readNBytes(33) }
            check(bytes.contentEquals(nonce.toByteArray(Charsets.US_ASCII))) { "Unbound Mirax finger request" }
        }

        /** Verifies the same single-use reservation immediately before queuing DOWN. */
        fun requireReservation() {
            requireBoundNonce()
            val current = Files.readAttributes(used, BasicFileAttributes::class.java, NOFOLLOW_LINKS)
            check(current.isRegularFile && current.size() == 0L && current.fileKey() == reservation.fileKey() &&
                current.lastModifiedTime() == reservation.lastModifiedTime()
            ) { "Changed finger reservation" }
        }

        /**
         * Publishes one fresh challenge and waits off MAIN for one complete private GO file.
         * @param generation Live input generation captured on MAIN.
         * @param windowIdentity Process-local identity of the prepared picture.
         * @param publish Sends the PREPARED status to this instrumentation's caller.
         * @return Grant bound to this launch and challenge, never an arbitrary input command.
         */
        fun awaitGrant(generation: Long, windowIdentity: Int, publish: (String) -> Unit): FingerGrant {
            requireReservation()
            val challenge = UUID.randomUUID().toString().replace("-", "")
            val marker = directory.resolve("finger-$nonce-$challenge.go")
            check(challenge != nonce && Files.notExists(marker, NOFOLLOW_LINKS)) { "Early Mirax finger GO" }
            val preparedNs = SystemClock.elapsedRealtimeNanos()
            val untilMs = minOf(deadlineMs, preparedNs / 1_000_000L + 8_000L)
            check(SystemClock.elapsedRealtime() < untilMs) { "Expired Mirax finger request" }
            publish("PREPARED:$nonce:$challenge:${Process.myPid()}:$generation:$windowIdentity:$preparedNs:$untilMs")
            while (Files.notExists(marker, NOFOLLOW_LINKS)) {
                val remainingMs = untilMs - SystemClock.elapsedRealtime()
                check(remainingMs > 0) { "Mirax finger GO expired" }
                SystemClock.sleep(minOf(remainingMs, 25L))
            }
            requireReservation()
            check(Files.isRegularFile(marker, NOFOLLOW_LINKS)) { "Invalid Mirax finger GO file" }
            // One byte beyond the longest valid GO line detects trailing data without reading the file unbounded.
            val line = Files.newInputStream(marker, NOFOLLOW_LINKS).use { it.readNBytes(122) }.toString(Charsets.US_ASCII)
            val (run, reply, eventId, deadline) = checkNotNull(GO_VALUE.matchEntire(line)) {
                "Malformed Mirax finger GO"
            }.destructured
            check(run == nonce && reply == challenge && eventId != nonce && eventId != challenge) {
                "Unbound Mirax finger GO"
            }
            val cutoff = checkNotNull(deadline.toLongOrNull()) { "Malformed Mirax finger GO deadline" }
            check(cutoff <= untilMs && SystemClock.elapsedRealtime() < cutoff) { "Expired Mirax finger GO" }
            return FingerGrant(challenge, eventId, cutoff)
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
     * Compare the same finger tap across the gate, lift a stylus, then disable Touch with a fresh finger held.
     * @param source Loopback source serving the current session.
     * @param peer UIBC connection used throughout the gate changes.
     * @param input HID reports from the receiver.
     * @param sessionContext Context used to commit each gate change.
     * @param request Reserved single-tap request, or null for the full gate regression.
     */
    private fun ActivityScenario<PictureActivity>.assertLiveTouchGate(
        source: SyntheticSource,
        peer: Socket,
        input: DataInputStream,
        sessionContext: Context,
        request: FingerRequest?,
    ) {
        val session = MiraxApp.instance.session
        lateinit var activity: PictureActivity
        lateinit var pointer: PicturePointer
        requirePictureFocus {
            activity = it
            pointer = PicturePointer(it)
        }
        var expectedTouchEnabled = false
        fun requireFocusedPicture(touchEnabled: Boolean) {
            val snapshot = session.snapshot()
            check(PictureActivity.current() === activity && activity.hasWindowFocus() &&
                snapshot.phase == ScreenPhase.CONNECTED && snapshot.showPicture && !snapshot.controlPanelExpanded &&
                activity.controlPanelRoot.visibility == View.GONE && !activity.isProtectionWaiting
            ) { "The scenario's picture must own focus with the panel hidden during playback" }
            assertThat(snapshot.touchEnabled).isEqualTo(touchEnabled)
        }
        fun setTouchEnabled(enabled: Boolean) = onMain {
            requireFocusedPicture(!enabled)
            session.handle(SessionAction.SetTouchEnabled(enabled))
            expectedTouchEnabled = enabled
            SessionHost.commit(sessionContext)
            PictureActivity.refreshIfShowing()
            requireFocusedPicture(enabled)
        }

        /**
         * Runs a complete tap by default and attempts UP even if the held-contact assertions fail.
         * @param tool Fixed picture region and Android tool for this contact.
         * @param whileDown Optional assertions or gate change on the test thread before UP.
         */
        fun withPointerDown(tool: PicturePointer.Tool = PicturePointer.Tool.FINGER, whileDown: () -> Unit = {}) {
            // Keep dispatch out of the timed focus callback so a late DOWN cannot escape cleanup.
            requirePictureFocus()
            onMain { pointer.down(expectedTouchEnabled, tool = tool) }
            AutoCloseable {
                requirePictureFocus()
                onMain { pointer.up(expectedTouchEnabled) }
            }.use { whileDown() }
        }

        assertThat(readFingerFrame(input)).isNull()
        assertThat(readType2Input(input)).isEqualTo(byteArrayOf((UibcPackets.MAX_CONTACTS + 1).toByte(), 0, 0, 0, 0, 0, 0, 0))
        if (request == null) withPointerDown()
        assertUibcQuiet(peer, input, "with Touch initially off")

        setTouchEnabled(true)
        assertUibcQuiet(peer, input, "after enabling Touch before the fresh tap")
        val grant: FingerGrant?
        val requestedTap = if (request == null) {
            grant = null
            withPointerDown()
            null
        } else try {
            grant = if (request.armed) {
                requirePictureFocus()
                val generation = onMain { pointer.prepareFinger() }
                try {
                    request.awaitGrant(generation, pointer.windowIdentity) { ready ->
                        instrumentation.sendStatus(2, Bundle().apply { putString(FINGER_ARG, ready) })
                    }
                } catch (refused: IllegalStateException) {
                    Log.w(TAG, "Checking the synthetic socket after rejecting the grant", refused)
                    source.checkServing()
                    assertUibcQuiet(peer, input, "after rejecting the finger grant")
                    throw refused
                }
            } else null
            val deadlineMs = grant?.deadlineMs ?: request.deadlineMs
            requirePictureFocus()
            source.checkServing()
            request.requireReservation()
            onMain {
                val down = if (request.armed) {
                    pointer.downPreparedFinger(checkNotNull(grant).deadlineMs)
                } else {
                    pointer.down(touchEnabled = true, deadlineMs = deadlineMs)
                }
                // Attempt safe UP on the same owner even if DOWN ran across the deadline.
                val up = pointer.up(touchEnabled = true)
                check(up.afterBootNs / 1_000_000L < deadlineMs) { "Expired Mirax finger request" }
                down to up
            }
        } finally {
            if (request.armed) onMain { pointer.cancelPreparedFinger() }
        }
        val tapSlot = checkNotNull(readFingerFrame(input, 0x07)) { "No finger DOWN reached the source for the tap" }
        assertThat(readFingerFrame(input, 0x06)).isEqualTo(tapSlot)
        assertUibcQuiet(peer, input, "after the completed tap")
        if (request != null) {
            source.checkServing()
            val (down, up) = checkNotNull(requestedTap)
            val receipt = JSONObject()
                .put("nonce", request.nonce)
                .put("deadlineMs", request.deadlineMs)
                .put("gate", "on")
                .put("pid", Process.myPid())
                .put("windowIdentity", pointer.windowIdentity)
                .put("mode", JSONObject()
                    .put("width", pointer.mode.width)
                    .put("height", pointer.mode.height)
                    .put("refreshHz", pointer.mode.refreshHz))
                .put("down", down.toReceipt())
                .put("up", up.toReceipt())
                .put("slot", tapSlot)
            if (grant != null) {
                request.requireReservation()
                check(SystemClock.elapsedRealtime() < grant.deadlineMs) { "Mirax finger receipt missed GO deadline" }
                receipt.put("challenge", grant.challenge)
                    .put("eventId", grant.eventId)
                    .put("goDeadlineMs", grant.deadlineMs)
            }
            instrumentation.sendStatus(if (grant == null) 2 else 3, Bundle().apply {
                putString(FINGER_ARG, receipt.toString())
            })
            return
        }

        onMain {
            requireFocusedPicture(true)
            if (pointer.stylusCoveredByOverlay()) {
                val content = activity.findViewById<ViewGroup>(android.R.id.content)
                val overlay = content.descendants.filterIsInstance<DebugOverlayView>().single()
                check(session.snapshot().showDebugOverlay && overlay.isShown)
                session.handle(SessionAction.SetShowDebugOverlay(false))
                SessionHost.commit(sessionContext)
                PictureActivity.refreshIfShowing()
                requireFocusedPicture(true)
                check(!session.snapshot().showDebugOverlay && overlay.visibility == View.GONE)
            }
        }
        withPointerDown(PicturePointer.Tool.STYLUS)
        assertPenTapReport(input, flags = 0x21, pressure = 4095)
        assertPenTapReport(input, flags = 0x20, pressure = 0)
        assertUibcQuiet(peer, input, "after the stylus tip lift")

        withPointerDown {
            val downSlot = checkNotNull(readFingerFrame(input, 0x07)) { "No held finger DOWN reached the source" }
            assertUibcQuiet(peer, input, "while the finger is held with Touch on")
            setTouchEnabled(false)
            assertThat(readFingerFrame(input, 0x06)).isEqualTo(downSlot)
            // The lifted pen is still in range until Touch is disabled.
            assertPenTapReport(input, flags = 0, pressure = 0)
        }

        withPointerDown()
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

    /** @return The local dispatch bracket and MotionEvent coordinates and times for one sample. */
    private fun PicturePointer.Dispatch.toReceipt(): JSONObject = JSONObject()
        .put("generation", generation)
        .put("windowX", windowX.toDouble())
        .put("windowY", windowY.toDouble())
        .put("downTimeUptimeMs", downTimeUptimeMs)
        .put("eventTimeUptimeMs", eventTimeUptimeMs)
        .put("beforeBootNs", beforeBootNs)
        .put("afterBootNs", afterBootNs)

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
                // The Windows finger target is one quarter across and halfway down the 320x240 test picture.
                val report = ByteBuffer.wrap(payload).order(ByteOrder.LITTLE_ENDIAN)
                assertThat(Point(report.getShort(3).toInt(), report.getShort(5).toInt())).isEqualTo(Point(80, 120))
                contactSlot = slot
            }
        }
        return contactSlot
    }

    /**
     * Checks the next report at the Windows pen target, 75% across the 320x240 picture.
     * @param input Original HIDC stream after the finger report boundary.
     * @param flags Expected pen tip and in-range bits.
     * @param pressure Expected 12-bit tip pressure.
     */
    private fun assertPenTapReport(input: DataInputStream, flags: Int, pressure: Int) {
        val payload = readType2Input(input)
        assertThat(payload).hasLength(8)
        val report = ByteBuffer.wrap(payload).order(ByteOrder.LITTLE_ENDIAN)
        assertThat(report.get(0).toInt()).isEqualTo(11)
        assertThat(report.get(1).toInt()).isEqualTo(flags)
        assertThat(report.getShort(2).toInt()).isEqualTo(240)
        assertThat(report.getShort(4).toInt()).isEqualTo(120)
        assertThat(report.getShort(6).toInt()).isEqualTo(pressure)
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
        const val TAG = "MiraxSyntheticTest"
        const val FINGER_ARG = "miraxFinger"
        const val FINGER_SELECTOR = "me.trinitrix.mirax.synthetic.SyntheticProjectionDeviceTest#loopbackPlayback_initiallyOff_liveTouchGate"
        const val HEX_ID = "([0-9a-f]{32})"
        const val DEADLINE = "([1-9][0-9]{0,18})"
        val FINGER_VALUE = Regex("$HEX_ID:(on|armed):$DEADLINE")
        val GO_VALUE = Regex("GO $HEX_ID $HEX_ID $HEX_ID $DEADLINE")
    }
}
