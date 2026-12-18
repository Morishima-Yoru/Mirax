package me.trinitrix.mirax.ui.projection

import android.app.Activity
import android.graphics.Bitmap
import android.graphics.Rect
import android.graphics.RectF
import android.hardware.input.InputManager
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.Gravity
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.SurfaceView
import android.view.View
import android.widget.FrameLayout
import android.widget.ImageView
import me.trinitrix.mirax.MiraxApp
import me.trinitrix.mirax.ProjectionControlButton
import me.trinitrix.mirax.session.ControlPanelEntry
import me.trinitrix.mirax.session.PictureContactState
import me.trinitrix.mirax.session.PictureMouseState
import me.trinitrix.mirax.session.PictureScale
import me.trinitrix.mirax.session.PictureTouchMap
import me.trinitrix.mirax.session.SessionSnapshot
import me.trinitrix.mirax.session.VideoMode
import me.trinitrix.mirax.session.pictureKeyboardUsage
import me.trinitrix.mirax.wfd.DebugOverlayView
import me.trinitrix.mirax.wfd.MicrosoftCursorChannel
import me.trinitrix.mirax.wfd.UibcContact
import me.trinitrix.mirax.wfd.UibcPackets
import me.trinitrix.mirax.wfd.UibcPenContact
import me.trinitrix.mirax.wfd.UibcTouchChannel
import me.trinitrix.mirax.wfd.rtsp.WfdCapabilityTable
import kotlin.math.roundToInt

/** @return Whether cancellation applies to one lifted pointer rather than the whole stream. */
internal fun isCanceledPointerUp(actionMasked: Int, flags: Int): Boolean =
    actionMasked == MotionEvent.ACTION_POINTER_UP && (flags and MotionEvent.FLAG_CANCELED) != 0

/** @return Whether an armed handle must cancel before splitting can hide the extra pointer. */
internal fun cancelsArmedHandleBeforeSplit(actionMasked: Int): Boolean = actionMasked == MotionEvent.ACTION_POINTER_DOWN

/** Routes Android contacts to local controls or UIBC, and renders the source cursor. */
internal class ProjectionInputRouter(
    private val activity: Activity,
    private val isProtectionWaiting: () -> Boolean,
    private val isPanelVisible: () -> Boolean,
    private val controlButton: () -> ProjectionControlButton?,
    private val debugOverlay: () -> DebugOverlayView?,
    private val onVolumeEntryChanged: () -> Unit,
    private val appliedFrame: (VideoMode?, PictureScale) -> PictureTouchMap.AppliedFrame?,
) {
    private lateinit var surfaceView: SurfaceView
    private lateinit var cursorView: ImageView
    private val pictureContacts = PictureContactState(UibcPackets.MAX_CONTACTS, UibcTouchChannel.inputGeneration())
    private var protectedTouchDispatcher: ProtectedTouchDispatcher? = null
    private var lastInputGeneration: Long = -1L
    private val visiblePictureBounds = Rect()
    private var lastInputAllowed = false
    private var cursorPictureX: Int = 0
    private var cursorPictureY: Int = 0
    private var cursorHotspotX: Int = 0
    private var cursorHotspotY: Int = 0
    private var cursorBitmapW: Int = 0
    private var cursorBitmapH: Int = 0
    private val mouse = PictureMouseState()
    private var desktopGeneration: Long? = null
    private val inputManager by lazy { activity.getSystemService(InputManager::class.java) }
    private var inputDevicesObserved = false
    private val inputDevices = object : InputManager.InputDeviceListener {
        override fun onInputDeviceAdded(deviceId: Int) = onInputDevicesChanged()
        override fun onInputDeviceChanged(deviceId: Int) = onInputDevicesChanged()
        override fun onInputDeviceRemoved(deviceId: Int) = onInputDevicesChanged()
    }

    /** Connects ordinary touch and hover delivery to the picture surface. */
    fun bindPictureTouch(surfaceView: SurfaceView) {
        this.surfaceView = surfaceView
        surfaceView.setOnTouchListener { _, event ->
            if (isMouseEvent(event)) forwardPictureMouse(event) else forwardPictureTouch(event)
            true
        }
        surfaceView.setOnHoverListener { _, event ->
            if (isMouseEvent(event)) forwardPictureMouse(event) else forwardPictureHover(event)
            true
        }
        surfaceView.setOnGenericMotionListener { _, event -> isMouseEvent(event) && forwardPictureMouse(event) }
    }

    /** Mounts the non-interactive cursor directly above video. */
    fun attachCursor(stage: FrameLayout) {
        cursorView = ImageView(activity).apply {
            visibility = View.GONE
            isClickable = false
            isFocusable = false
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            scaleType = ImageView.ScaleType.FIT_XY
            layoutParams = FrameLayout.LayoutParams(0, 0, Gravity.TOP or Gravity.START)
        }
        stage.addView(cursorView)
    }

    /** Subscribes to the optional source cursor channel after the viewport callbacks are installed. */
    fun startCursorUpdates() {
        if (WfdCapabilityTable.ADVERTISE_HARDWARE_CURSOR) {
            MicrosoftCursorChannel.onPosition = { x, y ->
                if (PictureActivity.current() === activity) {
                    cursorPictureX = x
                    cursorPictureY = y
                    layoutCursor()
                }
            }
            MicrosoftCursorChannel.onBitmap = { bitmap, hotspotX, hotspotY ->
                if (PictureActivity.current() === activity) applyCursorBitmap(bitmap, hotspotX, hotspotY)
            }
        }
    }

    /** Clears both cursor callbacks as the host is destroyed. */
    fun stopCursorUpdates() {
        if (WfdCapabilityTable.ADVERTISE_HARDWARE_CURSOR) {
            MicrosoftCursorChannel.onPosition = null
            MicrosoftCursorChannel.onBitmap = null
        }
    }

    private fun currentFrame(snapshot: SessionSnapshot): PictureTouchMap.AppliedFrame? =
        appliedFrame(snapshot.selectedMode, snapshot.pictureScale)

    private fun admitDesktop(hidType: Int): Long? {
        val snapshot = MiraxApp.instance.session.snapshot()
        val frame = currentFrame(snapshot)
        if (!activity.hasWindowFocus() || isPanelVisible() || isProtectionWaiting() ||
            snapshot.controlPanelExpanded || snapshot.selectedMode == null || frame == null ||
            !snapshot.touchEnabled || !snapshot.showPicture
        ) {
            endDesktop()
            return null
        }
        val generation = UibcTouchChannel.inputGeneration()
        if (desktopGeneration != generation) {
            mouse.reset()
            desktopGeneration = generation
        }
        return generation.takeIf { UibcTouchChannel.canForwardInput(hidType, generation) }
    }

    private fun endDesktop(mouseOnly: Boolean = false) {
        mouse.reset()
        desktopGeneration?.let { UibcTouchChannel.releaseDesktopInput(it, mouseOnly) }
        if (!mouseOnly) desktopGeneration = null
    }

    /** Forward one hardware key only after local controls declined it. */
    fun forwardHardwareKey(event: KeyEvent): Boolean {
        if (!event.isFromSource(InputDevice.SOURCE_KEYBOARD)) return false
        if (event.action != KeyEvent.ACTION_DOWN && event.action != KeyEvent.ACTION_UP) return false
        val usage = pictureKeyboardUsage(event.keyCode) ?: return false
        val generation = admitDesktop(UibcPackets.HID_KEYBOARD) ?: return false
        if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount > 0) return true
        val down = event.action == KeyEvent.ACTION_DOWN
        return UibcTouchChannel.submitKey(usage, down, generation)
    }

    private fun isMouseEvent(event: MotionEvent): Boolean =
        event.pointerCount == 1 && event.getToolType(0) == MotionEvent.TOOL_TYPE_MOUSE

    /** Forward mouse samples without allocating finger or pen slots. */
    private fun forwardPictureMouse(event: MotionEvent): Boolean {
        val generation = admitDesktop(UibcPackets.HID_MOUSE) ?: return false
        val action = event.actionMasked
        val x = event.x
        val y = event.y
        if (action == MotionEvent.ACTION_HOVER_EXIT || action == MotionEvent.ACTION_CANCEL ||
            !x.isFinite() || !y.isFinite() || !isInsideVisiblePicture(x, y)
        ) {
            endDesktop(mouseOnly = true)
            return true
        }
        val held = when (action) {
            MotionEvent.ACTION_UP -> 0
            MotionEvent.ACTION_BUTTON_RELEASE -> event.buttonState and event.actionButton.inv()
            else -> event.buttonState
        } and UibcPackets.MOUSE_BUTTON_MASK
        val pressed = when (action) {
            MotionEvent.ACTION_DOWN -> held
            MotionEvent.ACTION_BUTTON_PRESS -> held and event.actionButton
            MotionEvent.ACTION_UP, MotionEvent.ACTION_BUTTON_RELEASE, MotionEvent.ACTION_MOVE,
            MotionEvent.ACTION_HOVER_ENTER, MotionEvent.ACTION_HOVER_MOVE, MotionEvent.ACTION_SCROLL,
            -> 0
            else -> return false
        }
        val wheel = if (action == MotionEvent.ACTION_SCROLL) event.getAxisValue(MotionEvent.AXIS_VSCROLL) else 0f
        val pan = if (action == MotionEvent.ACTION_SCROLL) event.getAxisValue(MotionEvent.AXIS_HSCROLL) else 0f
        return UibcTouchChannel.submitMouse(
            mouse.sample(x, y, held, pressed, if (wheel.isFinite()) wheel else 0f, if (pan.isFinite()) pan else 0f),
            generation,
        )
    }

    /** Reconciles contact ownership after the session or waiting cover changes. */
    fun updateInputAdmission(snapshot: SessionSnapshot) {
        val generation = observeInputIdentity().generation
        val inputAllowed = canForwardPictureInput(snapshot, generation)
        if (!inputAllowed) {
            endPictureContacts()
            endDesktop()
        }
        lastInputAllowed = inputAllowed
    }

    /** Ends Windows contacts before canceling the detached phone-control targets. */
    fun endProtectedContacts() {
        val dispatcher = protectedTouchDispatcher
        protectedTouchDispatcher = null
        endPictureContacts()
        endDesktop()
        dispatcher?.cancelLocalContacts()
    }

    /** Also resets Android gesture ownership when the picture stops. */
    fun cancelPictureGesture() {
        endProtectedContacts()
        pictureContacts.cancelAll()
    }

    /** Release locally owned pointers before the picture or its input state changes. */
    fun endPictureContacts() {
        if (pictureContacts.hasContacts() || pictureContacts.hasPenHover()) {
            UibcTouchChannel.liftAll(expectedGeneration = lastInputGeneration)
        }
        pictureContacts.endAll()
    }

    /** Cancels local targets made hidden by a render pass. */
    fun cancelHiddenControls() {
        protectedTouchDispatcher?.cancelHiddenControls()
    }

    /** @return Whether an observed physical device can activate the volume-key panel route. */
    fun hasVolumeKeyEntry(): Boolean {
        if (!inputDevicesObserved) return false
        val input = inputManager ?: return false
        return try {
            input.inputDeviceIds.any { id ->
                val device = input.getInputDevice(id)
                device != null && !device.isVirtual && device.isEnabled &&
                    device.hasKeys(KeyEvent.KEYCODE_VOLUME_UP, KeyEvent.KEYCODE_VOLUME_DOWN).any { it }
            }
        } catch (error: RuntimeException) {
            Log.w("PictureActivity", "Volume key capability unavailable", error)
            false
        }
    }

    /** Observes changes to the physical volume-key route while projection is resumed. */
    fun observeInputDevices() {
        if (inputDevicesObserved) return
        val input = inputManager ?: return
        try {
            input.registerInputDeviceListener(inputDevices, Handler(Looper.getMainLooper()))
            inputDevicesObserved = true
        } catch (error: RuntimeException) {
            Log.w("PictureActivity", "Cannot observe volume key capability", error)
        }
    }

    /** Stops observation before pausing the picture. */
    fun stopObservingInputDevices() {
        if (!inputDevicesObserved) return
        inputDevicesObserved = false
        try {
            inputManager?.unregisterInputDeviceListener(inputDevices)
        } catch (error: RuntimeException) {
            Log.w("PictureActivity", "Cannot remove volume key capability observer", error)
        }
    }

    private fun onInputDevicesChanged() {
        val snapshot = MiraxApp.instance.session.snapshot()
        if (inputDevicesObserved && snapshot.preventGestureExit && snapshot.controlPanelEntry == ControlPanelEntry.VOLUME_KEYS) {
            onVolumeEntryChanged()
        }
    }

    /** Uses framework pointer splitting without changing the attached compositor hierarchy. */
    fun dispatchProtectedTouch(event: MotionEvent, pictureGeneration: Long?) {
        val dispatcher = protectedTouchDispatcher ?: ProtectedTouchDispatcher(
            checkNotNull(debugOverlay()), checkNotNull(controlButton()),
        ).also { protectedTouchDispatcher = it }
        dispatcher.route(event, pictureGeneration)
    }

    /** Maps the protected hover sample into picture coordinates before forwarding. */
    fun dispatchProtectedHover(event: MotionEvent, generation: Long) {
        inMotionCoordinates(event, surfaceView) { forwardPictureHover(event, generation) }
    }

    private inline fun inMotionCoordinates(event: MotionEvent, view: View?, dispatch: () -> Unit) {
        val origin = IntArray(2)
        view?.getLocationOnScreen(origin)
        val dx = event.rawX - event.x - origin[0]
        val dy = event.rawY - event.y - origin[1]
        event.offsetLocation(dx, dy)
        try {
            dispatch()
        } finally {
            event.offsetLocation(-dx, -dy)
        }
    }

    /**
     * The attached full-size phone layer can claim another pointer before checking its children.
     * This detached dispatcher gives the existing controls and picture a flat set of split targets.
     */
    private inner class ProtectedTouchDispatcher(
        private val debugOverlay: DebugOverlayView,
        private val controlButton: ProjectionControlButton,
    ) : FrameLayout(activity) {
        private var pictureGeneration: Long? = null
        private var canceledPointer: Int? = null
        private val picture = object : View(context) {
            override fun onTouchEvent(event: MotionEvent): Boolean {
                val generation = pictureGeneration
                if (generation != null && protectedTouchDispatcher === this@ProtectedTouchDispatcher) {
                    inMotionCoordinates(event, surfaceView) { forwardPictureTouch(event, generation) }
                }
                return true // Margins retain a target, but the picture mapper never admits them.
            }
        }
        private val overlay = PhoneTarget(debugOverlay, debugOverlay::cancelContact)
        private val handle = PhoneTarget(controlButton, controlButton::cancelContact)

        init {
            isMotionEventSplittingEnabled = true
            addView(picture)
            addView(overlay)
            addView(handle)
        }

        fun route(event: MotionEvent, generation: Long?) {
            if (cancelsArmedHandleBeforeSplit(event.actionMasked)) handle.reset()
            if (protectedTouchDispatcher !== this) return
            pictureGeneration = generation
            canceledPointer = if (isCanceledPointerUp(event.actionMasked, event.flags)) {
                event.getPointerId(event.actionIndex)
            } else null
            val decor = activity.window.decorView
            val origin = IntArray(2)
            decor.getLocationOnScreen(origin)
            picture.layout(origin[0], origin[1], origin[0] + decor.width, origin[1] + decor.height)
            overlay.refreshBounds()
            handle.refreshBounds()
            try {
                inMotionCoordinates(event, null) { dispatchTouchEvent(event) }
            } finally {
                pictureGeneration = null
                canceledPointer = null
            }
        }

        fun cancelLocalContacts() {
            overlay.reset()
            handle.reset()
        }

        fun cancelHiddenControls() {
            if (!debugOverlay.isShown) overlay.reset()
            if (!controlButton.isShown) handle.reset()
        }

        private inner class PhoneTarget(private val view: View, private val cancelContact: () -> Unit) : View(view.context) {
            private var capturedPointer: Int? = null

            fun refreshBounds() {
                val bounds = Rect()
                if (!view.isShown || !view.getLocalVisibleRect(bounds)) {
                    reset()
                    layout(0, 0, 0, 0)
                    return
                }
                val origin = IntArray(2)
                view.getLocationOnScreen(origin)
                bounds.offset(origin[0], origin[1])
                layout(bounds.left, bounds.top, bounds.right, bounds.bottom)
            }

            fun reset() {
                if (capturedPointer == null) return
                capturedPointer = null
                cancelContact()
            }

            override fun onTouchEvent(event: MotionEvent): Boolean {
                if (protectedTouchDispatcher !== this@ProtectedTouchDispatcher) return true
                val action = event.actionMasked
                if (action == MotionEvent.ACTION_DOWN) capturedPointer = event.getPointerId(0)
                val owner = capturedPointer ?: return true
                if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL || canceledPointer == owner) {
                    capturedPointer = null
                }
                inMotionCoordinates(event, view) {
                    if (view is ProjectionControlButton) {
                        view.onProtectedTouchEvent(event, canceledPointer)
                    } else if (canceledPointer == owner && action == MotionEvent.ACTION_POINTER_UP) {
                        // A split retaining multiple pointers may still carry POINTER_UP.
                        cancelContact()
                    } else {
                        view.onTouchEvent(event)
                    }
                }
                return true
            }
        }
    }

    /**
     * A completed Android gesture may restart after a phone-only input transition.
     *
     * @param event final Android event for the gesture or one lifted pointer
     */
    private fun finishPictureGesture(event: MotionEvent) {
        if (event.actionMasked == MotionEvent.ACTION_CANCEL) {
            pictureContacts.cancelAll()
        } else if (event.actionMasked == MotionEvent.ACTION_UP) {
            pictureContacts.finishGesture()
        } else if (event.actionMasked == MotionEvent.ACTION_POINTER_UP) {
            val pointerId = event.getPointerId(event.actionIndex)
            pictureContacts.touchUp(pointerId)
            pictureContacts.penUp(pointerId)
        }
    }

    /** Reconciles Windows ownership before deciding whether the captured sample is current. */
    fun observeInputIdentity(): UibcTouchChannel.InputIdentity {
        val identity = UibcTouchChannel.inputIdentity()
        if (identity.generation != lastInputGeneration) endPictureContacts()
        lastInputGeneration = identity.generation
        pictureContacts.observeInputGeneration(identity.generation)
        return identity
    }

    /**
     * Only an available HIDC socket can own new Android picture contacts.
     * Presentation, not this predicate, parks touch; the waiting cover is the visible
     * interlock and the pending panel/dialog release keeps it closed.
     *
     * @param snapshot current session preferences and negotiated picture mode
     * @param generation current transport generation for the captured sample
     * @return true when new input can reach the current UIBC channel
     */
    private fun canForwardPictureInput(snapshot: SessionSnapshot, generation: Long): Boolean =
        snapshot.touchEnabled && snapshot.showPicture && snapshot.selectedMode != null &&
            !snapshot.controlPanelExpanded && currentFrame(snapshot) != null &&
            UibcTouchChannel.canForwardInput(generation) && !isProtectionWaiting()

    /** @return all visible phone control bounds in picture-view coordinates */
    private fun phoneControlBounds(): List<RectF> {
        val location = IntArray(2)
        surfaceView.getLocationInWindow(location)
        val surfaceX = location[0]
        val surfaceY = location[1]
        fun bounds(view: View): RectF? {
            if (!view.isShown || view.width <= 0) return null
            view.getLocationInWindow(location)
            val left = (location[0] - surfaceX).toFloat()
            val top = (location[1] - surfaceY).toFloat()
            return RectF(left, top, left + view.width, top + view.height)
        }
        return listOfNotNull(debugOverlay()?.let(::bounds), controlButton()?.let(::bounds))
    }

    /** Only contacts underneath the moved phone control lose Windows ownership. */
    fun endCoveredContacts() {
        val bounds = phoneControlBounds()
        if (bounds.isEmpty()) return
        if (mouse.isCovered { x, y -> bounds.any { it.contains(x, y) } }) endDesktop(mouseOnly = true)
        val ended = pictureContacts.endCovered { x, y -> bounds.any { it.contains(x, y) } }
        if (ended.touchSlots.isNotEmpty() || ended.pen) {
            UibcTouchChannel.releaseCovered(ended.touchSlots, ended.pen, lastInputGeneration)
        }
    }

    /**
     * A contact outside the visible viewport or under a phone control is not on the picture.
     *
     * @param x local X in picture-view coordinates
     * @param y local Y in picture-view coordinates
     * @return true only for an uncovered, visible picture sample
     */
    private fun isInsideVisiblePicture(x: Float, y: Float): Boolean {
        if (isPanelVisible() || isProtectionWaiting() || !surfaceView.getLocalVisibleRect(visiblePictureBounds)) {
            return false
        }
        if (x < visiblePictureBounds.left || x >= visiblePictureBounds.right ||
            y < visiblePictureBounds.top || y >= visiblePictureBounds.bottom
        ) {
            return false
        }
        return phoneControlBounds().none { it.contains(x, y) }
    }

    private fun applyCursorBitmap(bitmap: Bitmap?, hotspotX: Int, hotspotY: Int) {
        if (bitmap == null) {
            cursorBitmapW = 0
            cursorBitmapH = 0
            cursorView.setImageDrawable(null)
            cursorView.visibility = View.INVISIBLE
            return
        }
        cursorHotspotX = hotspotX
        cursorHotspotY = hotspotY
        cursorBitmapW = bitmap.width
        cursorBitmapH = bitmap.height
        cursorView.setImageBitmap(bitmap)
        cursorView.visibility = View.VISIBLE
        layoutCursor()
    }

    /**
     * Place the hardware-cursor overlay in panel space from picture-pixel coords.
     * Pointer motion arrives on UDP and must not wait for the next H.264 frame.
     */
    fun layoutCursor() {
        if (!WfdCapabilityTable.ADVERTISE_HARDWARE_CURSOR) {
            return
        }
        if (cursorView.visibility != View.VISIBLE || cursorBitmapW <= 0 || cursorBitmapH <= 0) {
            return
        }
        val snapshot = MiraxApp.instance.session.snapshot()
        val frame = currentFrame(snapshot)
        if (frame == null) {
            cursorView.visibility = View.INVISIBLE
            return
        }
        val stage = cursorView.parent as? View
        val stagePaddingLeft = stage?.paddingLeft ?: 0
        val stagePaddingTop = stage?.paddingTop ?: 0
        val mode = frame.mode
        val scaleX = frame.width.toFloat() / mode.width.toFloat()
        val scaleY = frame.height.toFloat() / mode.height.toFloat()
        val width = maxOf(1, (cursorBitmapW * scaleX).roundToInt())
        val height = maxOf(1, (cursorBitmapH * scaleY).roundToInt())
        val left = frame.left - stagePaddingLeft +
            (cursorPictureX * scaleX - cursorHotspotX * scaleX).roundToInt()
        val top = frame.top - stagePaddingTop +
            (cursorPictureY * scaleY - cursorHotspotY * scaleY).roundToInt()
        val params = cursorView.layoutParams as? FrameLayout.LayoutParams
            ?: FrameLayout.LayoutParams(width, height, Gravity.TOP or Gravity.START)
        if (params.width != width ||
            params.height != height ||
            params.leftMargin != left ||
            params.topMargin != top
        ) {
            params.width = width
            params.height = height
            params.leftMargin = left
            params.topMargin = top
            params.gravity = Gravity.TOP or Gravity.START
            cursorView.layoutParams = params
        }
    }

    private fun forwardPictureHover(event: MotionEvent, generation: Long = UibcTouchChannel.inputGeneration()) {
        if (observeInputIdentity().generation != generation || isProtectionWaiting()) {
            if (isProtectionWaiting()) endPictureContacts()
            return
        }
        val snapshot = MiraxApp.instance.session.snapshot()
        val mode = snapshot.selectedMode
        val frame = currentFrame(snapshot)
        val inputAllowed = canForwardPictureInput(snapshot, generation)
        if (!lastInputAllowed && inputAllowed) {
            endPictureContacts()
        }
        lastInputAllowed = inputAllowed
        if (!inputAllowed || mode == null || frame == null || isPanelVisible()) {
            endPictureContacts()
            return
        }
        val index = event.actionIndex
        if (!isStylus(event, index)) {
            return
        }
        val isEraser = event.getToolType(index) == MotionEvent.TOOL_TYPE_ERASER
        val barrel = (event.buttonState and MotionEvent.BUTTON_STYLUS_PRIMARY) != 0 ||
            (event.buttonState and MotionEvent.BUTTON_SECONDARY) != 0
        Log.v("PictureHover", "hover: action=${event.actionMasked} barrel=$barrel eraser=$isEraser")
        when (event.actionMasked) {
            MotionEvent.ACTION_HOVER_ENTER, MotionEvent.ACTION_HOVER_MOVE -> {
                if (!pictureContacts.penHover(
                        isInsideVisiblePicture(event.getX(index), event.getY(index)),
                        event.getX(index), event.getY(index),
                        entering = event.actionMasked == MotionEvent.ACTION_HOVER_ENTER,
                    )) {
                    releaseOutsideContacts(generation)
                    return
                }
                val pixel = frame.pixelAt(event.getX(index), event.getY(index)) ?: return
                val x = pixel.first
                val y = pixel.second
                UibcTouchChannel.submitPen(
                    expectedGeneration = generation,
                    pen = UibcPenContact(
                        x = x,
                        y = y,
                        tip = false,
                        inRange = true,
                        barrel = barrel,
                        eraser = isEraser,
                        pressure = 0,
                    ),
                )
            }
            MotionEvent.ACTION_HOVER_EXIT -> {
                val wasHovering = pictureContacts.penHoverExit()
                if (!wasHovering) {
                    return
                }
                val pixel = frame.pixelAt(event.getX(index), event.getY(index))
                val x = pixel?.first ?: 0
                val y = pixel?.second ?: 0
                UibcTouchChannel.submitPen(
                    expectedGeneration = generation,
                    pen = UibcPenContact(
                        x = x,
                        y = y,
                        tip = false,
                        inRange = false,
                        barrel = false,
                        eraser = false,
                        pressure = 0,
                    ),
                )
            }
        }
    }

    private fun forwardPictureTouch(event: MotionEvent, generation: Long = UibcTouchChannel.inputGeneration()) {
        if (observeInputIdentity().generation != generation) return
        // Waiting cover parks ordinary touch; held contacts are dropped, never revived or replayed.
        if (isProtectionWaiting()) {
            endPictureContacts()
            pictureContacts.cancelAll()
            return
        }
        if (event.actionMasked == MotionEvent.ACTION_DOWN) pictureContacts.beginGesture()
        val snapshot = MiraxApp.instance.session.snapshot()
        val mode = snapshot.selectedMode
        val frame = currentFrame(snapshot)
        val inputAllowed = canForwardPictureInput(snapshot, generation)
        if (!lastInputAllowed && inputAllowed) {
            endPictureContacts()
        }
        lastInputAllowed = inputAllowed
        Log.d("MiraxTouch", "forwardPictureTouch: action=${event.actionMasked} inputAllowed=$inputAllowed mode=$mode")
        if (!inputAllowed || mode == null || frame == null || isPanelVisible()) {
            endPictureContacts()
            finishPictureGesture(event)
            return
        }

        if (event.actionMasked == MotionEvent.ACTION_CANCEL) {
            endPictureContacts()
            pictureContacts.cancelAll()
            return
        }

        var hasStylus = false
        for (index in 0 until event.pointerCount) {
            if (isStylus(event, index)) {
                hasStylus = true
                val pointerId = event.getPointerId(index)
                val isTarget = event.actionIndex == index
                val insidePicture = isInsideVisiblePicture(event.getX(index), event.getY(index))
                if (isTarget && (event.actionMasked == MotionEvent.ACTION_DOWN ||
                        event.actionMasked == MotionEvent.ACTION_POINTER_DOWN)) {
                    pictureContacts.penDown(pointerId, insidePicture)
                }
                if (pictureContacts.penMove(pointerId, insidePicture, event.getX(index), event.getY(index))) {
                    forwardStylusTouch(event, mode, index, generation, frame)
                }
                if (isTarget && (event.actionMasked == MotionEvent.ACTION_UP ||
                        event.actionMasked == MotionEvent.ACTION_POINTER_UP)) {
                    pictureContacts.penUp(pointerId)
                }
            }
        }
        if (hasStylus && event.pointerCount == 1) {
            releaseOutsideContacts(generation)
            finishPictureGesture(event)
            return
        }

        Log.v("PictureTouch", "touch: action=${event.actionMasked} count=${event.pointerCount}")
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_POINTER_DOWN -> {
                val index = event.actionIndex
                if (!isStylus(event, index)) {
                    pictureContacts.touchDown(
                        event.getPointerId(index), isInsideVisiblePicture(event.getX(index), event.getY(index)),
                        UibcTouchChannel.touchSlotLimit(generation),
                    )
                }
                submitContacts(event, mode, generation, liftingPointerId = null, frame = frame)
            }
            MotionEvent.ACTION_MOVE -> submitContacts(event, mode, generation, liftingPointerId = null, frame = frame)
            MotionEvent.ACTION_UP, MotionEvent.ACTION_POINTER_UP -> {
                val pointerId = event.getPointerId(event.actionIndex)
                submitContacts(event, mode, generation, liftingPointerId = pointerId, frame = frame)
                pictureContacts.touchUp(pointerId)
                finishPictureGesture(event)
            }
        }
    }

    private fun forwardStylusTouch(
        event: MotionEvent,
        mode: VideoMode,
        index: Int,
        generation: Long,
        frame: PictureTouchMap.AppliedFrame,
    ) {
        val tool = event.getToolType(index)
        val isEraser = tool == MotionEvent.TOOL_TYPE_ERASER
        val barrel = (event.buttonState and MotionEvent.BUTTON_STYLUS_PRIMARY) != 0 ||
            (event.buttonState and MotionEvent.BUTTON_SECONDARY) != 0
        val pixel = frame.pixelAt(event.getX(index), event.getY(index))
        val x = pixel?.first
        val y = pixel?.second

        if (event.actionMasked == MotionEvent.ACTION_CANCEL) {
            UibcTouchChannel.submitPen(
                expectedGeneration = generation,
                pen = UibcPenContact(
                    x = 0,
                    y = 0,
                    tip = false,
                    inRange = false,
                    barrel = false,
                    eraser = false,
                    pressure = 0,
                ),
            )
            return
        }

        val isTarget = event.actionIndex == index
        val isUp = event.actionMasked == MotionEvent.ACTION_UP ||
            (event.actionMasked == MotionEvent.ACTION_POINTER_UP && isTarget)

        if (isUp) {
            if (x != null && y != null) {
                UibcTouchChannel.submitPen(
                    expectedGeneration = generation,
                    pen = UibcPenContact(
                        x = x,
                        y = y,
                        tip = false,
                        inRange = true,
                        barrel = barrel,
                        eraser = isEraser,
                        pressure = 0,
                    ),
                )
            } else {
                UibcTouchChannel.submitPen(
                    expectedGeneration = generation,
                    pen = UibcPenContact(
                        x = 0,
                        y = 0,
                        tip = false,
                        inRange = false,
                        barrel = false,
                        eraser = false,
                        pressure = 0,
                    ),
                )
            }
        } else {
            // Down or Move
            if (x != null && y != null) {
                val raw = event.getPressure(index)
                val pressure = (raw * UibcPackets.MAX_PEN_PRESSURE).toInt().coerceIn(1, UibcPackets.MAX_PEN_PRESSURE)
                UibcTouchChannel.submitPen(
                    expectedGeneration = generation,
                    pen = UibcPenContact(
                        x = x,
                        y = y,
                        tip = true,
                        inRange = true,
                        barrel = barrel,
                        eraser = isEraser,
                        pressure = pressure,
                    ),
                )
            } else {
                UibcTouchChannel.submitPen(
                    expectedGeneration = generation,
                    pen = UibcPenContact(
                        x = 0,
                        y = 0,
                        tip = false,
                        inRange = false,
                        barrel = false,
                        eraser = false,
                        pressure = 0,
                    ),
                )
            }
        }
    }

    private fun submitContacts(
        event: MotionEvent,
        mode: VideoMode,
        generation: Long,
        liftingPointerId: Int?,
        frame: PictureTouchMap.AppliedFrame,
    ) {
        val contacts = ArrayList<UibcContact>()
        for (index in 0 until event.pointerCount) {
            if (isStylus(event, index)) {
                continue
            }
            val pointerId = event.getPointerId(index)
            val insidePicture = isInsideVisiblePicture(event.getX(index), event.getY(index))
            val slot = pictureContacts.touchMove(pointerId, insidePicture, event.getX(index), event.getY(index))
                ?: continue
            val pixel = frame.pixelAt(event.getX(index), event.getY(index)) ?: continue
            val x = pixel.first
            val y = pixel.second
            contacts.add(
                UibcContact(
                    id = slot,
                    x = x,
                    y = y,
                    tip = pointerId != liftingPointerId,
                ),
            )
        }
        releaseOutsideContacts(generation)
        UibcTouchChannel.submit(contacts, generation)
    }

    /** Send terminal reports before the next active frame drops the ended slots. */
    private fun releaseOutsideContacts(generation: Long) {
        val ended = pictureContacts.takeOutsideReleases()
        if (ended.touchSlots.isNotEmpty() || ended.pen) {
            UibcTouchChannel.releaseCovered(ended.touchSlots, ended.pen, generation)
        }
    }

    private fun isStylus(event: MotionEvent, index: Int): Boolean {
        val tool = event.getToolType(index)
        return tool == MotionEvent.TOOL_TYPE_STYLUS || tool == MotionEvent.TOOL_TYPE_ERASER
    }
}
