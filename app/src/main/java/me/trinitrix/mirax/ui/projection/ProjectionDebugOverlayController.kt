package me.trinitrix.mirax.ui.projection

import android.app.Activity
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import me.trinitrix.mirax.MiraxApp
import me.trinitrix.mirax.MiraxUi
import me.trinitrix.mirax.ProjectionControlsLayer
import me.trinitrix.mirax.session.SessionSnapshot
import me.trinitrix.mirax.wfd.DebugOverlayView
import me.trinitrix.mirax.wfd.SinkConnectionController

/** Owns the movable debug overlay and its main-thread sampling loop. */
internal class ProjectionDebugOverlayController(
    private val activity: Activity,
    private val viewport: ProjectionViewportController,
    private val inputRouter: ProjectionInputRouter,
) {
    private lateinit var view: DebugOverlayView
    val viewOrNull: DebugOverlayView?
        get() = if (::view.isInitialized) view else null
    private val debugOverlayHandler = Handler(Looper.getMainLooper())
    private val debugOverlayRunnable = Runnable { updateDebugOverlayPeriodic() }

    /** Mounts the overlay on the fixed controls layer. */
    fun attach(phoneControls: ProjectionControlsLayer) {
        view = DebugOverlayView(activity, null).apply {
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.TOP or Gravity.END,
            ).apply {
                rightMargin = MiraxUi.dp(activity, 16)
                topMargin = MiraxUi.dp(activity, 16)
            }
            visibility = View.GONE
        }
        phoneControls.addView(view)
        view.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> inputRouter.endCoveredContacts() }
        view.onPositionChanged = inputRouter::endCoveredContacts
    }

    /** Clears drag notifications after protected contacts are ended. */
    fun clearPositionCallback() {
        view.onPositionChanged = null
    }

    /** Renders visibility, local contact ownership and session sampling in that order. */
    fun render(snapshot: SessionSnapshot) {
        val showDebugOverlay = snapshot.showDebugOverlay
        view.visibility = if (showDebugOverlay) View.VISIBLE else View.GONE
        inputRouter.cancelHiddenControls()
        if (showDebugOverlay) {
            inputRouter.endCoveredContacts()
            startUpdates()
            updateDebugOverlay(snapshot)
        } else {
            stopUpdates()
        }
    }

    /** Restarts sampling with an immediate main-thread tick. */
    fun startUpdates() {
        debugOverlayHandler.removeCallbacks(debugOverlayRunnable)
        debugOverlayHandler.post(debugOverlayRunnable)
    }

    /** Removes the pending tick. */
    fun stopUpdates() {
        debugOverlayHandler.removeCallbacks(debugOverlayRunnable)
    }

    private fun updateDebugOverlayPeriodic() {
        val snapshot = MiraxApp.instance.session.snapshot()
        if (snapshot.showDebugOverlay && snapshot.showPicture) {
            updateDebugOverlay(snapshot)
            debugOverlayHandler.postDelayed(debugOverlayRunnable, 500)
        }
    }

    private fun updateDebugOverlay(snapshot: SessionSnapshot) {
        view.visibility = if (snapshot.showDebugOverlay) View.VISIBLE else View.GONE
        if (snapshot.showDebugOverlay) {
            inputRouter.endCoveredContacts()
        }

        val decoder = SinkConnectionController.decoder
        val outW = if (viewport.bufferW > 0) viewport.bufferW else decoder.inputWidth
        val outH = if (viewport.bufferH > 0) viewport.bufferH else decoder.inputHeight
        val stats = decoder.getDebugStats(outputWidth = outW, outputHeight = outH)
        view.updateDecoderStats(stats)

        val surfaceView = viewport.surfaceView
        val stage = viewport.stage
        val frameTree = listOf(
            DebugOverlayView.FrameNode("Decoder", outW, outH, listOf(
                DebugOverlayView.FrameNode("Input", decoder.inputWidth, decoder.inputHeight),
                DebugOverlayView.FrameNode("Surface", surfaceView.width, surfaceView.height),
                DebugOverlayView.FrameNode("Panel", stage.width, stage.height),
            )),
        )
        view.updateFrameTree(frameTree)
        view.updateLayout(stage.width, stage.height, snapshot.pictureScale.name)

        val picture = snapshot.selectedMode
        if (picture != null) {
            val rect = viewport.placePicture(picture.width, picture.height, snapshot.pictureScale)
            view.updateCrop(rect)
        }
    }
}
