package me.trinitrix.mirax.wfd

import android.os.Handler
import android.os.HandlerThread
import android.util.Log

/**
 * One-shot display Vsync poster.
 *
 * Production ticks originate from the display subsystem via Choreographer, never
 * from a timer or a fixed refresh period. Tests inject a controlled fake.
 */
internal interface VsyncPoster {
    /**
     * Schedules exactly one tick. Calls [onFrame] once on tick, or
     * [onUnavailable] once when no tick can arrive. Never both.
     */
    fun postOnce(onFrame: () -> Unit, onUnavailable: () -> Unit)
}

/** Inline poster preserving immediate release accounting. */
internal object ImmediateVsyncPoster : VsyncPoster {
    override fun postOnce(onFrame: () -> Unit, onUnavailable: () -> Unit) = onFrame()
}

/**
 * Choreographer poster on an owned off-main looper.
 *
 * The callback runs off-main so codec JNI and decoder monitor waits never block
 * the main thread.
 */
internal class ChoreographerVsyncPoster : VsyncPoster {
    private val lock = Any()
    private var thread: HandlerThread? = null
    private var handler: Handler? = null

    override fun postOnce(onFrame: () -> Unit, onUnavailable: () -> Unit) {
        fun unavailableOnce(err: Exception?) {
            if (err != null) Log.w(TAG, "vsync unavailable", err)
            try {
                onUnavailable()
            } catch (report: Exception) {
                Log.w(TAG, "vsync unavailable callback failed", report)
            }
        }
        val postedTo = try {
            synchronized(lock) {
                var currentThread = thread
                var currentHandler = handler
                if (currentThread == null || currentHandler == null || !currentThread.isAlive) {
                    currentThread = HandlerThread("mirax-h264-vsync").apply { start() }
                    thread = currentThread
                    currentHandler = Handler(currentThread.looper)
                    handler = currentHandler
                }
                currentHandler
            }
        } catch (err: Exception) {
            unavailableOnce(err)
            return
        }
        val accepted = try {
            postedTo.post {
                try {
                    android.view.Choreographer.getInstance().postFrameCallback { onFrame() }
                } catch (err: Exception) {
                    unavailableOnce(err)
                }
            }
        } catch (err: Exception) {
            unavailableOnce(err)
            return
        }
        if (!accepted) {
            Log.w(TAG, "Vsync handler rejected frame registration")
            unavailableOnce(null)
        }
    }

    private companion object {
        const val TAG = "MiraxH264Vsync"
    }
}
