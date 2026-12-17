package me.trinitrix.mirax.gesture

import android.app.KeyguardManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ApplicationInfo
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.MotionEvent
import android.view.View
import androidx.core.view.ViewCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import me.trinitrix.mirax.R
import me.trinitrix.mirax.gesture.internal.GestureActivationState
import me.trinitrix.mirax.gesture.internal.GestureProtectionController
import me.trinitrix.mirax.gesture.internal.PictureGestureProtectionGate
import me.trinitrix.mirax.gesture.internal.ProtectionCloseRequest
import me.trinitrix.mirax.session.SessionSnapshot
import me.trinitrix.mirax.ui.home.MainActivity
import me.trinitrix.mirax.ui.projection.PictureActivity
import me.trinitrix.mirax.wfd.UibcTouchChannel
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * Product coordinator for gesture-exit prevention during projection.
 * One coordinator instance per [PictureActivity]. Manages root window creation,
 * fences touch input, and derives UI safety status.
 */
internal class PictureGestureProtection(
    private val applicationContext: Context,
    private val activity: PictureActivity,
) : AutoCloseable {

    /** Sealed product state reflecting user preference and runtime safety. */
    sealed interface ProductState {
        data object Off : ProductState
        data class Paused(val reason: PausedReason) : ProductState
        data object Starting : ProductState
        data object Active : ProductState
        data class Unavailable(val reason: UnavailableReason) : ProductState

        /** @return A short status signature for change detection. */
        fun statusSignature(): String = when (this) {
            Off -> "off"
            Starting -> "starting"
            Active -> "active"
            is Paused -> "paused:${reason.name}"
            is Unavailable -> "unavailable:${reason.name}"
        }
    }

    enum class PausedReason {
        NotProjecting,
        NotResumed,
        NotFocused,
        ReleasePending,
        Panel,
        Confirm,
        Keyguard,
    }

    enum class UnavailableReason {
        HostUnsupported,
        EntryUnreachable,
        PermissionRequired,
        UnsupportedSdk,
        ContractUnsupported,
        ManagerUnavailable,
        WrongShizukuUid,
        RootFailed,
        BindingLost,
        CleanupFailed,
        Other,
    }

    /** UI completion only; no outcome certifies native FD or renderer reclamation. */
    enum class ControlReleaseOutcome { RELEASED, UNPROVEN, CANCELLED }

    /**
     * Immutable admission handle stamped onto a root window instance at creation time.
     */
    private class Admission(
        val token: Long,
        val geometryGeneration: AtomicLong,
        val epoch: Long,
    )

    private val mainHandler = Handler(Looper.getMainLooper())
    private val mainScope = CoroutineScope(Dispatchers.Main + SupervisorJob())

    private val sharedGeometryGeneration = AtomicLong(0L)

    private var nextAdmissionToken = 1L
    private var activeAdmissionToken = 0L
    private val currentAdmission = AtomicReference<Admission?>(null)

    private var deliverEpoch: Long? = null
    private var inputReady = false
    private var accessibilityEntryRegistered = false
    private var entryReady = false
    private var rootEntryUnavailable = false
    private var isResumed = false
    private var retryAfterFailure = false
    private var predecessorRetry: Job? = null
    // Debug-only self-report gate; BuildConfig is unavailable.
    private val isDebuggable: Boolean =
        (applicationContext.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0
    private var lastPublishedState: ProductState? = null

    private val fence = PictureGestureProtectionGate.EventFence()
    private val focusReleaseRetry = PictureGestureProtectionGate.FocusReleaseRetry()
    private val pendingCloseRequests = mutableSetOf<ProtectionCloseRequest>()

    private var keyguardReceiverRegistered = false
    private val keyguardReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            val action = intent?.action ?: return
            if (action == Intent.ACTION_SCREEN_OFF || action == Intent.ACTION_USER_PRESENT) {
                sync(activity.currentSnapshot())
            }
        }
    }

    private val controller: GestureProtectionController =
        GestureProtectionController.create(applicationContext) { windowContext ->
            createRootView(windowContext)
        }

    init {
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_OFF)
            addAction(Intent.ACTION_USER_PRESENT)
        }
        try {
            applicationContext.registerReceiver(keyguardReceiver, filter)
            keyguardReceiverRegistered = true
        } catch (error: Exception) {
            Log.w("PictureGestureProtection", "Failed to register keyguard receiver", error)
        }
        startObserving()
    }

    /**
     * Creates a plain, transparent, unparented root view in the privileged window context.
     * Captures the active admission reference once on the root Looper.
     */
    private fun createRootView(windowContext: Context): View {
        val capturedAdmission = currentAdmission.get() ?: throw HostRootLifetime.AdmissionRevoked()
        if (capturedAdmission.epoch != controller.state.value.epoch) throw HostRootLifetime.AdmissionRevoked()

        val root = object : View(windowContext) {
            override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
                super.onLayout(changed, left, top, right, bottom)
                // Above PictureActivity in exclusion merge; own full rect must mirror host scope.
                if (width > 0 && height > 0) {
                    systemGestureExclusionRects = listOf(android.graphics.Rect(0, 0, width, height))
                }
            }

            override fun onTouchEvent(event: MotionEvent): Boolean {
                val capturedGeo = capturedAdmission.geometryGeneration.get()
                val capturedChan = UibcTouchChannel.inputIdentity()
                val copy = MotionEvent.obtain(event)
                val posted = mainHandler.post {
                    handleRootTouch(copy, capturedAdmission, capturedGeo, capturedChan)
                }
                if (!posted) {
                    copy.recycle()
                }
                return true
            }

            override fun onHoverEvent(event: MotionEvent): Boolean {
                val capturedGeo = capturedAdmission.geometryGeneration.get()
                val capturedChan = UibcTouchChannel.inputIdentity()
                val copy = MotionEvent.obtain(event)
                val posted = mainHandler.post {
                    handleRootHover(copy, capturedAdmission, capturedGeo, capturedChan)
                }
                if (!posted) {
                    copy.recycle()
                }
                return true
            }

            override fun onAttachedToWindow() {
                super.onAttachedToWindow()
                // Non-focusable probe's own requested nav mask lifts the 200dp exclusion cap.
                windowInsetsController?.let { insets ->
                    insets.systemBarsBehavior = android.view.WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
                    insets.hide(android.view.WindowInsets.Type.navigationBars())
                }
                if (width > 0 && height > 0) {
                    systemGestureExclusionRects = listOf(android.graphics.Rect(0, 0, width, height))
                }
                val accessible = isAttachedToWindow && isShown && isEnabled && isImportantForAccessibility
                mainHandler.post { notifyRootAttached(capturedAdmission, accessible) }
            }

            override fun onDetachedFromWindow() {
                super.onDetachedFromWindow()
                mainHandler.post { notifyRootDetached(capturedAdmission) }
            }
        }

        root.elevation = 0f
        root.translationZ = 0f
        root.visibility = View.VISIBLE

        val label = windowContext.getString(R.string.control_panel_open)
        root.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_YES
        root.contentDescription = label
        val actionId = ViewCompat.addAccessibilityAction(root, label) { view, _ ->
            currentAdmission.get() === capturedAdmission && view.isAttachedToWindow && view.isShown &&
                view.isEnabled && mainHandler.post { handleAccessibilityOpenPanel(capturedAdmission) }
        }
        check(actionId != View.NO_ID && root.isEnabled && root.isImportantForAccessibility &&
            mainHandler.post { markAccessibilityEntryRegistered(capturedAdmission) }
        ) { "Protection accessibility route unavailable" }
        // The existing lifetime's pre-attach CAS handles cancellation after this factory returns.
        if (currentAdmission.get() !== capturedAdmission) throw HostRootLifetime.AdmissionRevoked()
        return root
    }

    /**
     * Invalidates one locally queued sample when its controller is already terminal.
     * Identity checks remain ahead of the authoritative terminal check.
     */
    private fun queuedSampleDisposition(
        admission: Admission,
        capturedChan: UibcTouchChannel.InputIdentity,
    ): PictureGestureProtectionGate.QueuedSampleDisposition {
        val admissionMatches = admission === currentAdmission.get() && admission.token == activeAdmissionToken
        return PictureGestureProtectionGate.queuedSampleDisposition(
            admissionMatches = admissionMatches,
            admissionEpoch = admission.epoch,
            deliverEpoch = deliverEpoch,
            terminalState = controller.state.value,
            releaseAdmission = {
                if (admissionMatches && admission.epoch == controller.state.value.epoch) invalidateAdmission()
            },
        )
    }

    /**
     * Verifies root admission, geometry, and channel fences on MAIN before dispatching touch.
     *
     * @param event copied touch sample owned by this runnable and always recycled here
     * @param admission root admission captured when the sample arrived on the root view
     * @param capturedGeo geometry generation captured with the sample
     * @param capturedChan UIBC input identity captured with the sample
     */
    private fun handleRootTouch(
        event: MotionEvent,
        admission: Admission,
        capturedGeo: Long,
        capturedChan: UibcTouchChannel.InputIdentity,
    ) {
        try {
            if (admission !== currentAdmission.get() || admission.token != activeAdmissionToken) {
                return
            }
            val currentEpoch = deliverEpoch ?: return
            if (admission.epoch != currentEpoch) {
                return
            }
            when (queuedSampleDisposition(admission, capturedChan)) {
                PictureGestureProtectionGate.QueuedSampleDisposition.RELEASE,
                PictureGestureProtectionGate.QueuedSampleDisposition.DROP,
                -> return
                PictureGestureProtectionGate.QueuedSampleDisposition.DELIVER -> Unit
            }

            fence.updateChannel(activity.observeInputIdentity())
            val isDown = event.actionMasked == MotionEvent.ACTION_DOWN
            val isCancel = PictureGestureProtectionGate.isStreamCancel(event.actionMasked)
            val isUp = event.actionMasked == MotionEvent.ACTION_UP

            val decision = fence.checkTouch(
                admissionToken = admission.token,
                epoch = admission.epoch,
                geometryGeneration = capturedGeo,
                channel = capturedChan,
                eventDownTime = event.downTime,
                isActionDown = isDown,
                isActionCancel = isCancel,
                isActionUp = isUp,
            )
            if (decision.dispatchTouch) {
                activity.dispatchProtectedTouch(
                    event, capturedChan.generation.takeIf { decision == PictureGestureProtectionGate.TouchFenceResult.ADMIT },
                )
            }
        } finally {
            event.recycle()
        }
    }

    /**
     * Verifies root admission, geometry, and channel fences on MAIN before dispatching hover.
     *
     * @param event copied hover sample owned by this runnable and always recycled here
     * @param admission root admission captured when the sample arrived on the root view
     * @param capturedGeo geometry generation captured with the sample
     * @param capturedChan UIBC input identity captured with the sample
     */
    private fun handleRootHover(
        event: MotionEvent,
        admission: Admission,
        capturedGeo: Long,
        capturedChan: UibcTouchChannel.InputIdentity,
    ) {
        try {
            if (admission !== currentAdmission.get() || admission.token != activeAdmissionToken) {
                return
            }
            val currentEpoch = deliverEpoch ?: return
            if (admission.epoch != currentEpoch) {
                return
            }
            when (queuedSampleDisposition(admission, capturedChan)) {
                PictureGestureProtectionGate.QueuedSampleDisposition.RELEASE,
                PictureGestureProtectionGate.QueuedSampleDisposition.DROP,
                -> return
                PictureGestureProtectionGate.QueuedSampleDisposition.DELIVER -> Unit
            }

            fence.updateChannel(activity.observeInputIdentity())
            val decision = fence.checkHover(
                admissionToken = admission.token,
                epoch = admission.epoch,
                geometryGeneration = capturedGeo,
                channel = capturedChan,
                firstSampleUptimeMs = if (event.historySize == 0) event.eventTime else event.getHistoricalEventTime(0),
            )
            if (decision != PictureGestureProtectionGate.HoverFenceResult.ADMIT) {
                return
            }
            activity.dispatchProtectedHover(event, capturedChan.generation)
        } finally {
            event.recycle()
        }
    }

    private fun notifyRootAttached(admission: Admission, accessible: Boolean) {
        if (admission !== currentAdmission.get() || admission.token != activeAdmissionToken) return
        if (!accessible) {
            rootEntryUnavailable = true
            Log.w("PictureGestureProtection", "Attached root accessibility route unavailable")
            release()
            return
        }
        inputReady = true
        resolveEntryReady()
    }

    private fun notifyRootDetached(admission: Admission) {
        if (admission !== currentAdmission.get()) return
        release()
    }

    /**
     * Records the exact root generation's accessibility action registration on MAIN.
     * Registration alone is not accessible delivery; readiness also needs the attached input root.
     */
    private fun markAccessibilityEntryRegistered(admission: Admission) {
        if (admission !== currentAdmission.get() || admission.token != activeAdmissionToken) return
        accessibilityEntryRegistered = true
        resolveEntryReady()
    }

    /** Publishes entry readiness once both root-generation facts and the selected route are usable. */
    private fun resolveEntryReady() {
        entryReady = inputReady && accessibilityEntryRegistered
        if (entryReady) sync(activity.currentSnapshot()) else checkAndPublishStatus()
    }

    private fun handleAccessibilityOpenPanel(admission: Admission) {
        if (admission !== currentAdmission.get() || !entryReady || !isProtectionForeground() ||
            !activity.currentSnapshot().preventGestureExit || activity.isConfirmDialogShowing() ||
            !canUseControls() || !activity.hasProtectionFullscreenHost()
        ) return
        activity.openControlPanelFromProtection()
    }

    private fun startObserving() {
        mainScope.launch {
            controller.state.collect {
                if (focusReleaseRetry.isClosed) return@collect
                val state = controller.state.value
                val admission = currentAdmission.get()
                if (admission != null && admission.epoch == state.epoch) {
                    when (state) {
                        is GestureProtectionController.State.Attached -> {
                            deliverEpoch = state.epoch
                            fence.activeEpoch = state.epoch
                        }
                        is GestureProtectionController.State.Closed,
                        is GestureProtectionController.State.Unavailable -> {
                            currentAdmission.set(null)
                            deliverEpoch = null
                            fence.resetStream()
                            activity.endProtectedContacts()
                        }
                        is GestureProtectionController.State.Starting -> Unit
                    }
                }
                if (focusReleaseRetry.consume(state, isProtectionForeground() && hasHostFocus())) {
                    sync(activity.currentSnapshot())
                } else {
                    checkAndPublishStatus()
                }
            }
        }
    }

    /** Synchronizes protection state with current session settings and activity state. */
    fun sync(snapshot: SessionSnapshot) {
        if (focusReleaseRetry.isClosed) return
        val hostFocused = hasHostFocus()
        val foreground = isProtectionForeground()
        val fullscreen = snapshot.preventGestureExit && activity.hasProtectionFullscreenHost()
        val locked = isKeyguardLocked()
        val confirmShowing = activity.isConfirmDialogShowing()
        if (!snapshot.preventGestureExit) rootEntryUnavailable = false
        val entryReachable = snapshot.preventGestureExit && !rootEntryUnavailable && activity.isProtectionEntryReachable()
        val predecessor = rootHandoff.predecessor(controller.state)
        val wantsProtection = snapshot.preventGestureExit && snapshot.showPicture &&
            !locked && !snapshot.controlPanelExpanded && !confirmShowing && pendingCloseRequests.isEmpty()
        val canProtect = foreground && wantsProtection && fullscreen && entryReachable
        if (!snapshot.preventGestureExit) retryAfterFailure = true
        if (!wantsProtection) focusReleaseRetry.cancel()
        if (!isResumed || locked || !snapshot.showPicture || !hostFocused) {
            cancelPendingCloseRequests()
        }
        // The standby must not idle outside the protectable window; it returns on the next attach.
        if (!PictureGestureProtectionGate.shouldKeepStandby(
                preferenceOn = snapshot.preventGestureExit,
                hasPictureActivity = snapshot.showPicture,
                activityResumed = foreground,
                isKeyguardLocked = locked,
                hasFullscreenHost = fullscreen,
            )
        ) {
            controller.discardStandby()
        }
        if (foreground && hostFocused && !locked && snapshot.showPicture && predecessor != null &&
            pendingCloseRequests.isEmpty() && (canProtect || snapshot.controlPanelExpanded && !predecessor.inputGone())
        ) {
            awaitPredecessor(predecessor)
        }
        // A pending close request still needs its own proof; admitting a new root would swap the epoch.
        val state = controller.state.value
        val shouldAdmit = pendingCloseRequests.isEmpty() && PictureGestureProtectionGate.shouldAdmit(
            want = snapshot.preventGestureExit,
            hasPictureActivity = snapshot.showPicture,
            activityResumed = foreground,
            hasTrustedGroupFocus = hostFocused && fullscreen,
            isKeyguardLocked = locked,
            isPanelExpanded = snapshot.controlPanelExpanded,
            isConfirmShowing = confirmShowing,
            isEntryReachable = entryReachable,
            controllerState = state,
            predecessorUnresolved = predecessor != null,
            retryAfterFailure = retryAfterFailure,
        )
        val reserved = if (shouldAdmit) rootHandoff.reserve(controller.state) else null
        if (reserved != null) {
            focusReleaseRetry.cancel()
            cancelPredecessorRetry()
            retryAfterFailure = false
            val token = nextAdmissionToken++
            activeAdmissionToken = token
            fence.activeAdmissionToken = token
            activity.endProtectedContacts()
            fence.activeGeometryGeneration = sharedGeometryGeneration.get()
            fence.updateChannel(activity.observeInputIdentity())
            fence.stampDownTimeFence(SystemClock.uptimeMillis())

            val admission = Admission(
                token = token,
                geometryGeneration = sharedGeometryGeneration,
                epoch = reserved.epoch,
            )
            currentAdmission.set(admission)

            inputReady = false
            accessibilityEntryRegistered = false
            entryReady = false
            deliverEpoch = null

            if (controller.start() && controller.state.value.epoch == admission.epoch) {
                deliverEpoch = admission.epoch
                fence.activeEpoch = admission.epoch
            } else {
                Log.e("PictureGestureProtection", "Reserved controller epoch did not start")
                release()
            }
            checkAndPublishStatus()
        } else if (state is GestureProtectionController.State.Starting ||
            state is GestureProtectionController.State.Attached
        ) {
            if (predecessor != null || !canProtect || !hostFocused) {
                if (predecessor == null && wantsProtection) {
                    focusReleaseRetry.awaitRunningRetirement(state)
                    releaseRoot()
                } else {
                    release()
                }
            } else {
                checkAndPublishStatus()
            }
        } else {
            checkAndPublishStatus()
        }
    }

    /** Detachment invalidates the host even before View clears its attachment metadata. */
    fun onHostDetached() {
        if (focusReleaseRetry.isClosed) return
        focusReleaseRetry.awaitRunningRetirement(controller.state.value)
        releaseRoot()
    }

    /** Records that activity is resumed. */
    fun onResumed(snapshot: SessionSnapshot) {
        if (focusReleaseRetry.isClosed) return
        isResumed = true
        focusReleaseRetry.onResumed()
        sync(snapshot)
    }

    /** Pauses/stops protection without losing the running epoch's one foreground reconsideration. */
    fun onPaused() {
        isResumed = false
        cancelPredecessorRetry()
        focusReleaseRetry.awaitRunningRetirement(controller.state.value)
        releaseRoot()
    }

    /** Cover stops this controller immediately, but only a real resume can reconsider its stop. */
    fun onCovered() {
        focusReleaseRetry.onCovered(controller.state.value)
        cancelPredecessorRetry()
        releaseRoot()
    }

    private fun awaitPredecessor(proof: PictureGestureProtectionGate.RootEpoch) {
        if (predecessorRetry != null) return
        predecessorRetry = mainScope.launch {
            val retry = PictureGestureProtectionGate.FocusReleaseRetry()
            retry.awaitRetirement(proof.epoch)
            var reconsider = false
            var renderPanel = false
            proof.source.first {
                val state = proof.source.value
                val snapshot = activity.currentSnapshot()
                val foreground = isProtectionForeground() && hasHostFocus() && !isKeyguardLocked() && snapshot.showPicture
                renderPanel = foreground && snapshot.controlPanelExpanded && state.epoch == proof.epoch &&
                    GestureActivationState.rootInputGone(state)
                reconsider = retry.consume(
                    state,
                    foreground && snapshot.preventGestureExit && !snapshot.controlPanelExpanded &&
                        !activity.isConfirmDialogShowing() && pendingCloseRequests.isEmpty(),
                )
                renderPanel || reconsider || (!retry.isWaiting && !snapshot.controlPanelExpanded)
            }
            if (renderPanel && proof.inputGone() || reconsider && proof.canRebind()) {
                predecessorRetry = null
                activity.onProtectionPredecessorRetired()
            } else {
                checkAndPublishStatus()
            }
        }
    }

    private fun cancelPredecessorRetry() {
        predecessorRetry?.cancel()
        predecessorRetry = null
    }

    /** Updates geometry generation on layout changes. */
    fun onGeometryChanged() {
        val newGen = sharedGeometryGeneration.incrementAndGet()
        fence.updateGeometry(newGen)
        fence.stampDownTimeFence(SystemClock.uptimeMillis())
    }

    /**
     * Ends contacts before closing the root; only proven input retirement permits controls.
     *
     * @param onComplete One bounded UI result, never native cleanup certification.
     */
    fun releaseForControls(onComplete: (ControlReleaseOutcome) -> Unit) {
        focusReleaseRetry.cancel()
        cancelPredecessorRetry()
        if (!canUseControls()) {
            onComplete(ControlReleaseOutcome.CANCELLED)
            return
        }
        val proof = rootHandoff.controlProof(controller.state)
        invalidateAdmission()
        // Controls keep the standby unarmed for re-admission; the live epoch still dies.
        controller.close(preserveStandby = true)

        var observer: Job? = null
        val request = ProtectionCloseRequest(proof.epoch) { completed, observed ->
            pendingCloseRequests.remove(completed)
            mainHandler.removeCallbacks(completed)
            observer?.cancel()
            val outcome = when {
                observed != ControlReleaseOutcome.RELEASED -> observed
                !canUseControls() -> ControlReleaseOutcome.CANCELLED
                !controlsReleased() -> ControlReleaseOutcome.UNPROVEN
                else -> observed
            }
            if (outcome == ControlReleaseOutcome.UNPROVEN) {
                Log.w("PictureGestureProtection", "Control preparation failed: root input retirement unproven for epoch ${completed.epoch}")
            }
            // Debug point-in-time self-report only; not Windows/finger/FD proof.
            if (isDebuggable) {
                Log.d("PictureGestureProtection", "close epoch=${completed.epoch} outcome=${outcome.name} elapsedMs=${SystemClock.elapsedRealtime()}")
            }
            onComplete(outcome)
        }
        pendingCloseRequests.add(request)
        request.observe(proof.source.value)
        if (!request.isComplete) {
            if (mainHandler.postDelayed(request, ProtectionCloseRequest.UI_WAIT_TIMEOUT_MS)) {
                observer = mainScope.launch {
                    proof.source.collect { request.observe(proof.source.value) }
                }
            } else {
                Log.w("PictureGestureProtection", "Unable to schedule control preparation timeout")
                request.run()
            }
        }
        checkAndPublishStatus()
    }

    /** @return Whether controls can be exposed, including when the current preference is Off. */
    fun controlsReleased(): Boolean = rootHandoff.controlsReleased(controller.state)

    private fun canUseControls(): Boolean = !focusReleaseRetry.isClosed && isResumed &&
        !isKeyguardLocked() && activity.currentSnapshot().showPicture && hasHostFocus()

    private fun isProtectionForeground(): Boolean =
        isResumed && focusReleaseRetry.permitsForeground && PictureActivity.current() === activity

    private fun cancelPendingCloseRequests() {
        pendingCloseRequests.toList().forEach { it.cancel() }
    }

    /** Releases protection for a superseding operation, cancelling deferred readmission. */
    private fun release() {
        focusReleaseRetry.cancel()
        cancelPredecessorRetry()
        releaseRoot()
    }

    /** Ends contacts and invalidates delivery before requesting root close; host focus is not reset. */
    private fun releaseRoot() {
        cancelPendingCloseRequests()
        invalidateAdmission()
        controller.close()
        checkAndPublishStatus()
    }

    private fun invalidateAdmission() {
        currentAdmission.set(null)
        activity.endProtectedContacts()
        fence.stampDownTimeFence(SystemClock.uptimeMillis())
        deliverEpoch = null
        activeAdmissionToken = 0L
        fence.activeAdmissionToken = 0L
        inputReady = false
        accessibilityEntryRegistered = false
        entryReady = false
    }

    override fun close() {
        if (focusReleaseRetry.isClosed) return
        focusReleaseRetry.close()
        isResumed = false
        release()
        if (keyguardReceiverRegistered) {
            try {
                applicationContext.unregisterReceiver(keyguardReceiver)
            } catch (error: Exception) {
                Log.w("PictureGestureProtection", "Failed to unregister keyguard receiver", error)
            }
            keyguardReceiverRegistered = false
        }
        mainScope.cancel()
    }

    /** Returns current product safety state. */
    fun currentProductState(): ProductState {
        val snapshot = activity.currentSnapshot()
        if (!snapshot.preventGestureExit) return ProductState.Off
        val predecessor = rootHandoff.predecessor(controller.state)
        return PictureGestureProtectionGate.derive(
            preferenceOn = true,
            hasPictureActivity = snapshot.showPicture,
            activityResumed = isProtectionForeground(),
            hasTrustedGroupFocus = hasHostFocus(),
            isKeyguardLocked = isKeyguardLocked(),
            isPanelExpanded = snapshot.controlPanelExpanded,
            isConfirmShowing = activity.isConfirmDialogShowing(),
            isEntryReachable = !rootEntryUnavailable && activity.isProtectionEntryReachable(),
            controllerState = controller.state.value,
            deliverEpoch = deliverEpoch,
            inputReady = inputReady,
            entryReady = entryReady,
            predecessorUnresolved = predecessor != null,
            hasFullscreenHost = activity.hasProtectionFullscreenHost(),
            predecessorCleanupFailed = predecessor?.cleanupFailed() == true,
        )
    }

    private fun checkAndPublishStatus() {
        val current = currentProductState()
        if (current != lastPublishedState) {
            lastPublishedState = current
            // Debug point-in-time self-report only; not continued Active/Windows proof.
            if (isDebuggable) {
                Log.d("PictureGestureProtection", "status signature=${current.statusSignature()} elapsedMs=${SystemClock.elapsedRealtime()}")
            }
            MainActivity.refreshIfShowing()
            // Re-render the live PictureActivity so Starting→Active swaps the waiting surface.
            activity.notifyProtectionStatusChanged()
        }
    }

    /** @return Exact attached decor focus, never inferred from the receiver. */
    private fun hasHostFocus(): Boolean {
        check(Looper.myLooper() == Looper.getMainLooper()) { "Host focus must be sampled on MAIN" }
        if (activity.isFinishing || activity.isDestroyed) return false
        val decor = activity.window?.peekDecorView() ?: return false
        return decor.isAttachedToWindow && decor.hasWindowFocus()
    }

    private fun isKeyguardLocked(): Boolean {
        val km = applicationContext.getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager
        return km?.isKeyguardLocked ?: false
    }

    companion object {
        /**
         * Process-wide: one product H root path, so a recreated coordinator must await the exact
         * predecessor controller's own proof instead of its fresh epoch-zero state.
         */
        private val rootHandoff = PictureGestureProtectionGate.RetirementHandoff()

        /** @return Whether this exact broker process must skip normal application initialization. */
        fun isBrokerProcess(processName: String?): Boolean = GestureSessionProcess.isBrokerProcess(processName)
    }
}
