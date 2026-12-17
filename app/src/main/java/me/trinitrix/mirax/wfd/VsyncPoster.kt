package me.trinitrix.mirax.wfd

import android.os.Handler
import android.os.HandlerThread
import android.os.Process
import android.os.SystemClock
import android.util.Log
import android.view.Choreographer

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

/**
 * Inline poster preserving immediate release accounting.
 *
 * Identity is also the decoder's signal that no vsync gate is active: the
 * default path releases decoded output in one pass without staging.
 */
internal object ImmediateVsyncPoster : VsyncPoster {
    override fun postOnce(onFrame: () -> Unit, onUnavailable: () -> Unit) = onFrame()
}

/** Provides the next display vsync deadline without holding the decoded buffer. */
internal interface VsyncDeadlineSource {
    /**
     * Next display vsync strictly in the future with a safety lead, in the
     * `System.nanoTime` timebase, or null when unknown.
     */
    fun nextDeadlineNanos(): Long?
}

/**
 * Observes Choreographer vsync timestamps on an owned off-main looper and
 * predicts the next display deadline from measured consecutive ticks.
 *
 * Starts lazily on the first request and idles itself out after [IDLE_GRACE_MS].
 */
internal class ChoreographerDeadlineClock(
    private val nanoTime: () -> Long = System::nanoTime,
    private val uptimeMillis: () -> Long = SystemClock::uptimeMillis,
) : VsyncDeadlineSource {
    private val lock = Any()
    private var thread: HandlerThread? = null
    private var handler: Handler? = null
    private var ticking = false
    private var lastVsyncNanos = 0L
    private var periodNanos = 0L
    private var lastRequestMs = 0L
    private var lastDeadlineNanos = 0L
    private var loggedPeriod = false

    private val callback = object : Choreographer.FrameCallback {
        override fun doFrame(frameTimeNanos: Long) {
            var keep: Boolean
            var learned = false
            synchronized(lock) {
                if (lastVsyncNanos != 0L) {
                    val delta = frameTimeNanos - lastVsyncNanos
                    if (delta in MIN_PERIOD_NANOS..MAX_PERIOD_NANOS) {
                        periodNanos = if (periodNanos == 0L) delta else (periodNanos * 7 + delta) / 8
                        learned = !loggedPeriod
                        loggedPeriod = true
                    }
                }
                lastVsyncNanos = frameTimeNanos
                keep = ticking && uptimeMillis() - lastRequestMs < IDLE_GRACE_MS
                if (!keep) ticking = false
            }
            if (learned) {
                Log.i(TAG, "vsync period_ns=$periodNanos thread_priority=display")
            }
            if (keep) {
                try {
                    Choreographer.getInstance().postFrameCallback(this)
                } catch (err: Exception) {
                    Log.w(TAG, "vsync clock re-arm failed", err)
                    synchronized(lock) { ticking = false }
                }
            }
        }
    }

    override fun nextDeadlineNanos(): Long? {
        var start = false
        var postedTo: Handler? = null
        val deadline: Long?
        try {
            synchronized(lock) {
                lastRequestMs = uptimeMillis()
                var currentThread = thread
                var currentHandler = handler
                if (currentThread == null || currentHandler == null || !currentThread.isAlive) {
                    currentThread = HandlerThread("mirax-vsync-clock", Process.THREAD_PRIORITY_DISPLAY).apply { start() }
                    thread = currentThread
                    currentHandler = Handler(currentThread.looper)
                    handler = currentHandler
                }
                if (!ticking) {
                    ticking = true
                    start = true
                    postedTo = currentHandler
                }
                deadline = predictLocked()
            }
        } catch (err: Exception) {
            Log.w(TAG, "vsync clock unavailable", err)
            return null
        }
        if (start) {
            val accepted = try {
                postedTo?.post {
                    try {
                        Choreographer.getInstance().postFrameCallback(callback)
                    } catch (err: Exception) {
                        Log.w(TAG, "vsync clock start failed", err)
                        synchronized(lock) { ticking = false }
                    }
                } ?: false
            } catch (err: Exception) {
                Log.w(TAG, "vsync clock post failed", err)
                false
            }
            if (!accepted) synchronized(lock) { ticking = false }
        }
        return deadline
    }

    private fun predictLocked(): Long? {
        val deadline = nextVsyncDeadlineNanos(
            lastVsyncNanos = lastVsyncNanos,
            periodNanos = periodNanos,
            nowNanos = nanoTime(),
            previousDeadlineNanos = lastDeadlineNanos,
            leadNanos = LEAD_NANOS,
            maxStalePeriods = MAX_STALE_PERIODS,
        ) ?: return null
        lastDeadlineNanos = deadline
        return deadline
    }

    private companion object {
        const val TAG = "MiraxH264Vsync"
        const val IDLE_GRACE_MS = 500L
        const val MIN_PERIOD_NANOS = 4_000_000L
        const val MAX_PERIOD_NANOS = 100_000_000L
        const val MAX_STALE_PERIODS = 4L
        /** Advance past an imminent vsync so the release lands on the following one. */
        const val LEAD_NANOS = 4_000_000L
    }
}

/**
 * Predicts the next strictly increasing display deadline from measured vsync ticks.
 *
 * Returns null when no period is known or the last tick is stale. The result also
 * advances past [previousDeadlineNanos] so two frames never share one deadline.
 */
internal fun nextVsyncDeadlineNanos(
    lastVsyncNanos: Long,
    periodNanos: Long,
    nowNanos: Long,
    previousDeadlineNanos: Long,
    leadNanos: Long,
    maxStalePeriods: Long,
): Long? {
    if (lastVsyncNanos == 0L || periodNanos <= 0L) return null
    if (nowNanos - lastVsyncNanos > periodNanos * maxStalePeriods) return null
    val floor = maxOf(nowNanos + leadNanos, previousDeadlineNanos)
    var target = lastVsyncNanos + periodNanos
    while (target <= floor) target += periodNanos
    return target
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
                    Choreographer.getInstance().postFrameCallback { onFrame() }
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
