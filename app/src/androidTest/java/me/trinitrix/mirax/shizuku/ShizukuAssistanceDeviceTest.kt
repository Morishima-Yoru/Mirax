package me.trinitrix.mirax.shizuku

import android.content.pm.PackageManager
import android.os.SystemClock
import android.util.Log
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.google.common.truth.Truth.assertThat
import me.trinitrix.mirax.MiraxApp
import me.trinitrix.mirax.SessionHost
import me.trinitrix.mirax.session.ScreenPhase
import me.trinitrix.mirax.session.SessionSnapshot
import me.trinitrix.mirax.session.TileState
import me.trinitrix.mirax.session.WfdOwner
import me.trinitrix.mirax.wfd.WfdOwnerBridge
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import rikka.shizuku.Shizuku

/**
 * Minimal Shizuku-scoped device verification (ADR 0012 item 5).
 *
 * Run separately from universal E2E after clean-installing the debug APK and
 * its test APK, then:
 * 1. launch `MainActivity`;
 * 2. send the debug adb trigger
 *    `adb -s <serial> shell am broadcast -p me.trinitrix.mirax -a me.trinitrix.mirax.debug.COMMAND --es command shizuku-request`;
 * 3. handle any attributed Shizuku `Allow Mirax to access Shizuku?` dialog per
 *    `.agents/e2e-testing.md` Step A1;
 * 4. verify the debug `status` result reports `shizukuAuthorized=true owner=SHIZUKU`;
 * 5. run this class with `am instrument -w -e class me.trinitrix.mirax.shizuku.ShizukuAssistanceDeviceTest ...`.
 *
 * The test asserts that authorized Shizuku resolves as the session's WFD owner
 * and that the production WFD owner path reaches confirmed listening
 * (`ScreenPhase.ADVERTISING`) through the shell-UID Shizuku user service while
 * the app itself does not hold `CONFIGURE_WIFI_DISPLAY`. Missing Shizuku
 * service or an ungranted permission skips the test (UNKNOWN/NOT RUN), never
 * passes.
 */
@RunWith(AndroidJUnit4::class)
class ShizukuAssistanceDeviceTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val app: MiraxApp = ApplicationProvider.getApplicationContext()

    @Test(timeout = 40_000)
    fun authorizedShizuku_resolvesOwner_andOwnerWfdCommandReachesAdvertising() {
        val serviceRunning = try {
            Shizuku.pingBinder()
        } catch (err: Exception) {
            Log.i(TAG, "shizuku ping failed: ${err.message}")
            false
        }
        assumeTrue("Shizuku service not running: UNKNOWN/NOT RUN", serviceRunning)
        val granted = try {
            Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
        } catch (err: Exception) {
            Log.i(TAG, "shizuku permission check failed: ${err.message}")
            false
        }
        assumeTrue("Shizuku permission not granted: UNKNOWN/NOT RUN", granted)

        assertThat(app.checkSelfPermission(CONFIGURE_WIFI_DISPLAY))
            .isNotEqualTo(PackageManager.PERMISSION_GRANTED)

        instrumentation.runOnMainSync { SessionHost.refreshPrivilegeAndSurfaces(app) }
        val initial = snapshotOnMain()
        Log.i(
            TAG,
            "initial owner=${initial.wfdOwner} phase=${initial.phase} tile=${initial.tileState} " +
                "advertising=${initial.advertisingEnabled}",
        )
        assertThat(initial.wfdOwner).isEqualTo(WfdOwner.SHIZUKU)
        assertThat(initial.advertisingEnabled).isFalse()

        try {
            instrumentation.runOnMainSync { SessionHost.setAdvertising(app, true) }
            val deadline = SystemClock.elapsedRealtime() + 20_000
            var snapshot = snapshotOnMain()
            while (SystemClock.elapsedRealtime() < deadline &&
                snapshot.phase != ScreenPhase.ADVERTISING
            ) {
                Thread.sleep(100)
                snapshot = snapshotOnMain()
            }
            val groupState = try {
                WfdOwnerBridge.groupState()
            } catch (err: Exception) {
                Log.w(TAG, "groupState failed", err)
                null
            }
            Log.i(
                TAG,
                "final owner=${snapshot.wfdOwner} phase=${snapshot.phase} tile=${snapshot.tileState} " +
                    "advertising=${snapshot.advertisingEnabled} groupState=$groupState",
            )
            assertThat(snapshot.wfdOwner).isEqualTo(WfdOwner.SHIZUKU)
            assertThat(snapshot.phase).isEqualTo(ScreenPhase.ADVERTISING)
            assertThat(snapshot.tileState).isEqualTo(TileState.ADVERTISING)
        } finally {
            instrumentation.runOnMainSync { SessionHost.setAdvertising(app, false) }
            val stopDeadline = SystemClock.elapsedRealtime() + 5_000
            while (SystemClock.elapsedRealtime() < stopDeadline) {
                if (!snapshotOnMain().advertisingEnabled) break
                Thread.sleep(50)
            }
            instrumentation.waitForIdleSync()
        }
    }

    private fun snapshotOnMain(): SessionSnapshot {
        var snapshot: SessionSnapshot? = null
        instrumentation.runOnMainSync { snapshot = app.session.snapshot() }
        return checkNotNull(snapshot) { "Session snapshot read failed" }
    }

    private companion object {
        const val TAG = "MiraxShizukuTest"
        const val CONFIGURE_WIFI_DISPLAY = "android.permission.CONFIGURE_WIFI_DISPLAY"
    }
}
