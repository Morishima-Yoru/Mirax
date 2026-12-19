package me.trinitrix.mirax.ui.projection

import android.os.Bundle
import android.os.Looper
import android.os.Process
import android.os.SystemClock
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.attribute.BasicFileAttributes
import java.util.concurrent.FutureTask
import me.trinitrix.mirax.MiraxApp
import me.trinitrix.mirax.baseline.DeviceBaselineRule
import me.trinitrix.mirax.session.PictureScale
import me.trinitrix.mirax.session.ScreenPhase
import me.trinitrix.mirax.session.VideoMode
import me.trinitrix.mirax.session.WfdOwner
import me.trinitrix.mirax.ui.home.MainActivity
import me.trinitrix.mirax.wfd.UibcTouchChannel
import org.junit.Assume
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** Binds an opt-in cold preload or retained receiver lease to the target PID. */
@RunWith(AndroidJUnit4::class)
class RetainedInputDeviceTest {
    @get:Rule
    val baseline = DeviceBaselineRule("retained")

    private val instrumentation = InstrumentationRegistry.getInstrumentation()

    /** Establishes cold idle binding and waits once for the parent acknowledgement. */
    @Test(timeout = 30_000)
    fun preloadFromIdle() {
        val args = InstrumentationRegistry.getArguments()
        Assume.assumeTrue(args.containsKey(PRELOAD_ARG))
        check(args.keySet() == setOf("class", PRELOAD_ARG) &&
            args.getString("class") == PRELOAD_SELECTOR
        ) {
            "Mirax preload requires the exact idle selector"
        }
        val match = checkNotNull(args.getString(PRELOAD_ARG)?.let(REQUEST_VALUE::matchEntire)) {
            "Malformed Mirax preload request"
        }
        val (nonce, deadline) = match.destructured
        val deadlineMs = checkNotNull(deadline.toLongOrNull()) { "Malformed Mirax preload deadline" }
        val remainingMs = deadlineMs - SystemClock.elapsedRealtime()
        check(remainingMs > 0L) { "Expired Mirax preload request" }
        check(remainingMs <= 30_000L) { "Mirax preload request exceeds the 30 second window" }

        val directory = traceDirectory("Invalid target cache directory for Mirax preload request")
        requireBoundNonce(directory, nonce)
        check(SystemClock.elapsedRealtime() < deadlineMs) { "Expired Mirax preload request" }
        val used = Files.createFile(directory.resolve("preload-$nonce.used"))

        val pid = Process.myPid()
        check(pid > 0) { "Invalid Mirax preload PID" }
        val generation = UibcTouchChannel.inputGeneration()
        check(generation >= 0L) { "Invalid Mirax preload input generation" }
        requireIdle(pid, generation)
        requireBoundNonce(directory, nonce)
        check(SystemClock.elapsedRealtime() < deadlineMs) { "Expired Mirax preload request" }

        val readyNanos = SystemClock.elapsedRealtimeNanos()
        check(readyNanos / 1_000_000L < deadlineMs) { "Expired Mirax preload request" }
        val ack = directory.resolve("preload-$nonce-$pid-$generation-$readyNanos.ack")
        check(Files.notExists(ack, NOFOLLOW_LINKS)) { "Mirax preload acknowledgement already exists" }
        check(Process.myPid() == pid && UibcTouchChannel.inputGeneration() == generation) {
            "Mirax preload needs a stable idle input"
        }
        check(SystemClock.elapsedRealtime() < deadlineMs) { "Expired Mirax preload request" }
        instrumentation.sendStatus(2, Bundle().apply {
            putString(PRELOAD_ARG, "READY:$nonce:$pid:$generation:$readyNanos:$deadlineMs")
        })
        awaitAck(ack, deadlineMs)

        requireBoundNonce(directory, nonce)
        requireEmptyRegular(used, "Mirax preload reservation is invalid")
        check(Process.myPid() == pid && UibcTouchChannel.inputGeneration() == generation) {
            "Mirax preload needs a stable idle input"
        }
        requireIdle(pid, generation)
        requireEmptyRegular(ack, "Invalid Mirax preload acknowledgement")
        check(SystemClock.elapsedRealtime() < deadlineMs) { "Expired Mirax preload request" }
    }

    /** Holds a cold receiver lease until the parent releases the same PID after retirement. */
    @Test
    fun holdRetainedReceiver() {
        val args = InstrumentationRegistry.getArguments()
        Assume.assumeTrue(args.containsKey(RETAINED_ARG))
        check(args.keySet() == setOf("class", RETAINED_ARG) && args.getString("class") == RETAINED_SELECTOR) {
            "Mirax retained request requires the exact lease selector"
        }
        val match = checkNotNull(args.getString(RETAINED_ARG)?.let(REQUEST_VALUE::matchEntire)) {
            "Malformed Mirax retained request"
        }
        val (nonce, deadline) = match.destructured
        val deadlineMs = checkNotNull(deadline.toLongOrNull()) { "Malformed Mirax retained deadline" }
        check(deadlineMs - SystemClock.elapsedRealtime() in 1L..RETAINED_MAX_MS) {
            "Mirax retained deadline must be within the next 25 minutes"
        }
        check(Looper.myLooper() !== Looper.getMainLooper()) { "Mirax retained lease must wait off MAIN" }

        try {
            val directory = traceDirectory("Invalid target cache directory for Mirax retained request")
            requireBoundNonce(directory, nonce)
            check(SystemClock.elapsedRealtime() < deadlineMs) { "Expired Mirax retained request" }
            val used = Files.createFile(directory.resolve("retained-$nonce.used"))
            val reservation = requireEmptyRegular(used, "Invalid Mirax retained reservation")
            checkNotNull(reservation.fileKey()) { "Unverifiable Mirax retained reservation identity" }

            val pid = Process.myPid()
            val generation = UibcTouchChannel.inputGeneration()
            check(pid > 0 && generation >= 0L) { "Invalid Mirax retained PID or input generation" }
            requireIdle(pid, generation)
            requireBoundNonce(directory, nonce)
            val readyBootNs = SystemClock.elapsedRealtimeNanos()
            val ackDeadlineMs = minOf(deadlineMs, readyBootNs / 1_000_000L + 30_000L)
            val stem = "retained-$nonce-$pid-$generation-$readyBootNs"
            val ack = directory.resolve("$stem.ack")
            val release = directory.resolve("$stem.release")
            val identity = "$nonce:$pid:$generation:$readyBootNs:$deadlineMs"
            check(Files.notExists(ack, NOFOLLOW_LINKS)) { "Retained acknowledgement already exists or is unverifiable" }
            check(Files.notExists(release, NOFOLLOW_LINKS)) { RETAINED_EARLY_RELEASE }
            check(UibcTouchChannel.inputGeneration() == generation) { "Mirax retained input generation changed" }
            check(SystemClock.elapsedRealtime() < ackDeadlineMs) { "Expired Mirax retained request" }
            instrumentation.sendStatus(2, Bundle().apply { putString(RETAINED_ARG, "READY:$identity") })

            while (true) {
                check(Files.notExists(release, NOFOLLOW_LINKS)) { RETAINED_EARLY_RELEASE }
                val remainingMs = ackDeadlineMs - SystemClock.elapsedRealtime()
                check(remainingMs > 0L) { RETAINED_ACK_EXPIRED }
                if (!Files.notExists(ack, NOFOLLOW_LINKS)) break
                SystemClock.sleep(minOf(50L, remainingMs))
            }
            requireBoundNonce(directory, nonce)
            requireUnchangedMarker(used, reservation, "Invalid Mirax retained reservation")
            val acknowledgement = requireEmptyRegular(ack, "Invalid Mirax retained acknowledgement")
            checkNotNull(acknowledgement.fileKey()) { "Unverifiable Mirax retained acknowledgement identity" }
            requireIdle(pid, generation)
            check(Files.notExists(release, NOFOLLOW_LINKS)) { RETAINED_EARLY_RELEASE }
            check(SystemClock.elapsedRealtime() < ackDeadlineMs) { RETAINED_ACK_EXPIRED }
            instrumentation.sendStatus(3, Bundle().apply { putString(RETAINED_ARG, "ACKED:$identity") })

            while (Files.notExists(release, NOFOLLOW_LINKS)) {
                val remainingMs = deadlineMs - SystemClock.elapsedRealtime()
                check(remainingMs > 0L) { RETAINED_RELEASE_EXPIRED }
                SystemClock.sleep(minOf(50L, remainingMs))
            }
            check(SystemClock.elapsedRealtime() < deadlineMs) { RETAINED_RELEASE_EXPIRED }
            check(receiverRetired()) { RETAINED_BUSY_RELEASE }
            check(Files.isDirectory(directory.parent, NOFOLLOW_LINKS) && Files.isDirectory(directory, NOFOLLOW_LINKS)) {
                "Invalid Mirax retained marker directory"
            }
            requireUnchangedMarker(used, reservation, "Invalid Mirax retained reservation")
            requireUnchangedMarker(ack, acknowledgement, "Invalid Mirax retained acknowledgement")
            requireEmptyRegular(release, "Invalid Mirax retained release")
            check(Process.myPid() == pid) { "Mirax retained PID changed" }
            check(receiverRetired()) { RETAINED_BUSY_RELEASE }
            check(SystemClock.elapsedRealtime() < deadlineMs) { RETAINED_RELEASE_EXPIRED }
        } catch (failure: Exception) {
            Log.w(TAG, "Retained lease failed; holding the PID until receiver retirement", failure)
            // Finishing instrumentation force-stops the target, even when the lease failed.
            while (true) {
                try {
                    if (receiverRetired()) break
                } catch (observationFailure: Exception) {
                    Log.w(TAG, "Cannot confirm receiver retirement", observationFailure)
                }
                SystemClock.sleep(250L)
            }
            throw failure
        }
    }

    /**
     * Resolves the existing target cache without creating or following a cache link.
     * @param message Failure message for an invalid target cache.
     * @return The fixed trace directory path.
     */
    private fun traceDirectory(message: String): Path {
        val context = instrumentation.targetContext
        val cache = context.dataDir.canonicalFile.resolve("cache")
        check(Files.isDirectory(cache.toPath(), NOFOLLOW_LINKS) && context.cacheDir.canonicalFile == cache) {
            message
        }
        return cache.toPath().resolve("mirax-windows-e2e")
    }

    /**
     * Verifies the exact bound nonce without following links or waiting on MAIN.
     * @param directory Fixed trace directory inside the target app cache.
     * @param nonce Exact lower-case hexadecimal binding.
     */
    private fun requireBoundNonce(directory: Path, nonce: String) {
        check(Looper.myLooper() !== Looper.getMainLooper()) { "Mirax preload nonce must be read off MAIN" }
        val marker = directory.resolve("nonce")
        check(Files.isDirectory(directory.parent, NOFOLLOW_LINKS) && Files.isDirectory(directory, NOFOLLOW_LINKS) &&
            Files.isRegularFile(marker, NOFOLLOW_LINKS)
        ) { "Invalid Mirax preload nonce path" }
        val bytes = Files.newInputStream(marker, NOFOLLOW_LINKS).use { it.readNBytes(33) }
        check(bytes.contentEquals(nonce.toByteArray(Charsets.US_ASCII))) { "Unbound Mirax preload request" }
    }

    /**
     * Requires the cold idle standard profile with a stable idle input on MAIN.
     * @param pid Expected target process ID.
     * @param generation Expected nonnegative input generation.
     */
    private fun requireIdle(pid: Int, generation: Long) {
        val task = FutureTask<Unit> {
            val snapshot = MiraxApp.instance.session.snapshot()
            val preferred = VideoMode(1280, 720, 30)
            check(snapshot.phase == ScreenPhase.FROZEN && snapshot.wfdOwner == WfdOwner.NONE &&
                !snapshot.advertisingEnabled && !snapshot.showPicture &&
                snapshot.wfdAdvertise == null && snapshot.selectedMode == null &&
                snapshot.connectionOfferModes == null && snapshot.connectionPreferredMode == null &&
                snapshot.preferredMode == preferred && snapshot.nextAdvertisementModes == setOf(preferred) &&
                snapshot.touchEnabled &&
                snapshot.pictureScale == PictureScale.PROPORTIONAL && !snapshot.autoAddWmSizeOnConnect &&
                !snapshot.preventGestureExit && !MainActivity.isShowing() && PictureActivity.current() == null
            ) { "Mirax preload needs a cold, idle app" }
            check(Process.myPid() == pid && UibcTouchChannel.inputGeneration() == generation &&
                !UibcTouchChannel.canForwardInput(generation)
            ) { "Mirax preload needs a stable idle input" }
        }
        instrumentation.runOnMainSync(task)
        task.get()
    }

    /** @return Whether MAIN confirms the receiver and its picture and input are retired. */
    private fun receiverRetired(): Boolean {
        val task = FutureTask<Boolean> {
            val snapshot = MiraxApp.instance.session.snapshot()
            val generation = UibcTouchChannel.inputGeneration()
            (snapshot.phase == ScreenPhase.FROZEN || snapshot.phase == ScreenPhase.READY) &&
                !snapshot.advertisingEnabled && snapshot.wfdAdvertise == null && !snapshot.showPicture &&
                snapshot.selectedMode == null && snapshot.connectionOfferModes == null &&
                snapshot.connectionPreferredMode == null && PictureActivity.current() == null &&
                // finishIfShowing clears current before onDestroy runs.
                Stage.values().none { stage ->
                    stage != Stage.DESTROYED && ActivityLifecycleMonitorRegistry.getInstance()
                        .getActivitiesInStage(stage).any { it is PictureActivity }
                } && !UibcTouchChannel.canForwardInput(generation) && UibcTouchChannel.inputGeneration() == generation
        }
        instrumentation.runOnMainSync(task)
        return task.get()
    }

    /**
     * Requires a zero-length regular marker without following links, off MAIN.
     * @param marker Exact private marker path to verify.
     * @param message Failure message when the marker is not an empty regular file.
     * @return Attributes of the validated marker.
     */
    private fun requireEmptyRegular(marker: Path, message: String): BasicFileAttributes {
        check(Looper.myLooper() !== Looper.getMainLooper()) { "Mirax preload markers must be read off MAIN" }
        val attributes = Files.readAttributes(marker, BasicFileAttributes::class.java, NOFOLLOW_LINKS)
        check(attributes.isRegularFile && !attributes.isSymbolicLink && !attributes.isDirectory &&
            attributes.size() == 0L
        ) { message }
        return attributes
    }

    /**
     * Revalidates a retained lease marker against its original identity.
     * @param marker Exact private marker path to verify.
     * @param original Validated attributes with a nonnull file key.
     * @param message Failure message when the marker changed.
     */
    private fun requireUnchangedMarker(marker: Path, original: BasicFileAttributes, message: String) {
        val current = requireEmptyRegular(marker, message)
        check(current.fileKey() == original.fileKey() && current.lastModifiedTime() == original.lastModifiedTime()) {
            message
        }
    }

    /**
     * Waits off MAIN for ACK presence before the deadline, without validating content.
     * @param ack Exact acknowledgement path bound to the READY identity.
     * @param deadlineMs Exclusive device elapsed-realtime deadline.
     */
    private fun awaitAck(ack: Path, deadlineMs: Long) {
        check(Looper.myLooper() !== Looper.getMainLooper()) { "Mirax preload must wait off MAIN" }
        while (SystemClock.elapsedRealtime() < deadlineMs) {
            if (Files.exists(ack, NOFOLLOW_LINKS)) return
            SystemClock.sleep(50L)
        }
        error("Preload acknowledgement expired")
    }

    private companion object {
        const val TAG = "MiraxRetainedTest"
        const val PRELOAD_ARG = "miraxPreload"
        const val PRELOAD_SELECTOR = "me.trinitrix.mirax.ui.projection.RetainedInputDeviceTest#preloadFromIdle"
        const val RETAINED_ARG = "miraxRetained"
        const val RETAINED_SELECTOR = "me.trinitrix.mirax.ui.projection.RetainedInputDeviceTest#holdRetainedReceiver"
        const val RETAINED_MAX_MS = 25 * 60_000L
        const val RETAINED_ACK_EXPIRED = "Retained acknowledgement expired"
        const val RETAINED_EARLY_RELEASE = "Retained release received before acknowledgement"
        const val RETAINED_RELEASE_EXPIRED = "Retained release expired"
        const val RETAINED_BUSY_RELEASE = "Retained release received while receiver busy"
        val REQUEST_VALUE = Regex("([0-9a-f]{32}):([1-9][0-9]{0,18})")
    }
}
