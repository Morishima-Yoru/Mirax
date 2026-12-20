package me.trinitrix.mirax.ui.home

import android.app.Activity
import android.app.Instrumentation
import android.content.DialogInterface
import android.content.Intent
import android.os.SystemClock
import android.view.View
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import com.google.common.truth.Truth.assertThat
import com.google.common.truth.Truth.assertWithMessage
import me.trinitrix.mirax.MiraxApp
import me.trinitrix.mirax.R
import me.trinitrix.mirax.awaitActivityAction
import me.trinitrix.mirax.data.standby.theme.StandbyThemeId
import me.trinitrix.mirax.session.ScreenPhase
import me.trinitrix.mirax.session.StandbyDestination
import org.junit.Test
import org.junit.runner.RunWith

/** Actual frozen dialog render from synthetic snapshots; never mutates session or Shizuku. */
@RunWith(AndroidJUnit4::class)
class BroadcastPermissionDialogTest {
    @Test
    fun frozenDialog_eligibilityRenderGuideAndReadyDismiss() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val app = ApplicationProvider.getApplicationContext<MiraxApp>()
        val live = app.session.snapshot()
        val ineligible = live.copy(phase = ScreenPhase.FROZEN, canOfferShizukuPermission = false, shouldRequestShizukuPermission = false, effects = emptyList())
        val eligible = ineligible.copy(canOfferShizukuPermission = true)
        val ready = live.copy(phase = ScreenPhase.READY, canOfferShizukuPermission = false, shouldRequestShizukuPermission = false, effects = emptyList())
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                activity.standby.showFrozenInfoDialog(ineligible)
                val first = checkNotNull(dialog(activity))
                checkBody(activity, first)
                assertThat(neutral(first, activity).visibility).isEqualTo(View.GONE)
                activity.navigation.render(eligible)
                val second = checkNotNull(dialog(activity))
                assertThat(second).isSameInstanceAs(first)
                checkBody(activity, second)
                assertThat(neutral(second, activity).visibility).isEqualTo(View.VISIBLE)
                activity.navigation.render(ready)
                assertThat(first.isShowing).isFalse()
                activity.standby.showFrozenInfoDialog(ineligible)
            }
            var captured: Intent? = null
            val monitor = object : Instrumentation.ActivityMonitor() {
                override fun onStartActivity(intent: Intent): Instrumentation.ActivityResult {
                    captured = Intent(intent)
                    return Instrumentation.ActivityResult(Activity.RESULT_CANCELED, null)
                }
            }
            instrumentation.addMonitor(monitor)
            try {
                scenario.onActivity { checkNotNull(dialog(it)).getButton(DialogInterface.BUTTON_NEGATIVE).performClick() }
                instrumentation.waitForIdleSync()
            } finally {
                instrumentation.removeMonitor(monitor)
            }
            val sent = checkNotNull(captured) { "Guide intent not captured" }
            assertThat(sent.action).isEqualTo(Intent.ACTION_VIEW)
            assertThat(sent.dataString).isEqualTo("https://github.com/Morishima-Yoru/Mirax#other-privilege-paths")
            scenario.onActivity { assertThat(dialog(it)?.isShowing ?: false).isFalse() }
        }
    }

    @Test
    fun standbyFrozen_noSeparateShizukuAction() {
        val app = ApplicationProvider.getApplicationContext<MiraxApp>()
        val live = app.session.snapshot()
        val frozen = live.copy(phase = ScreenPhase.FROZEN, canOfferShizukuPermission = true, shouldRequestShizukuPermission = false, effects = emptyList())
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            val deadline = SystemClock.elapsedRealtime() + 5_000L
            var last = "no Main callback"
            while (true) {
                val remaining = deadline - SystemClock.elapsedRealtime()
                check(remaining > 0L) { "Standby readiness timed out: $last" }
                var checked = false
                awaitActivityAction(scenario, remaining) { activity ->
                    val stage = ActivityLifecycleMonitorRegistry.getInstance().getLifecycleStageOf(activity)
                    val current = activity.isCurrentInstance()
                    val focused = activity.hasWindowFocus()
                    val page = activity.navigation.page
                    val host = activity.standby.standbyHost
                    val hostBlocker = when {
                        host == null -> "host-null"
                        !host.isAttachedToWindow -> "detached"
                        !host.isShown -> "not-shown"
                        else -> null
                    }
                    last = "stage=$stage current=$current focus=$focused page=$page host=${hostBlocker ?: "shown"}"
                    if (stage != Stage.RESUMED || !current || !focused || activity.isFinishing ||
                        page != StandbyDestination.STANDBY || hostBlocker != null
                    ) return@awaitActivityAction

                    activity.standby.standbyTheme = StandbyThemeId.LANDSCAPE
                    activity.navigation.render(frozen)
                    val decor = activity.window.decorView
                    val dock = checkNotNull(decor.findViewWithTag<View>("foreground_broadcast")) { "Standby dock missing" }
                    assertThat(dock.isShown).isTrue()
                    assertThat(dock.contentDescription?.toString()).isEqualTo(activity.getString(R.string.frozen_dialog_title))
                    val shizukuText = activity.getString(R.string.frozen_open_shizuku)
                    val matches = ArrayList<View>()
                    decor.findViewsWithText(matches, shizukuText, View.FIND_VIEWS_WITH_TEXT or View.FIND_VIEWS_WITH_CONTENT_DESCRIPTION)
                    decor.findViewWithTag<View>("foreground_shizuku")?.let(matches::add)
                    val visible = matches.filter { it.isShown }
                    assertWithMessage("Standby must not render a separate Shizuku authorization action").that(visible).isEmpty()
                    checked = true
                }
                if (checked) break
                SystemClock.sleep(50L)
            }
        }
    }

    private fun dialog(activity: MainActivity): AlertDialog? = activity.standby.frozenDialog as? AlertDialog

    private fun neutral(dialog: AlertDialog, activity: MainActivity): TextView {
        val button = checkNotNull(dialog.getButton(DialogInterface.BUTTON_NEUTRAL))
        assertThat(button.text.toString()).isEqualTo(activity.getString(R.string.frozen_open_shizuku))
        return button as TextView
    }

    private fun checkBody(activity: MainActivity, dialog: AlertDialog) {
        val decor = checkNotNull(dialog.window?.decorView)
        fun count(text: String): Int {
            val found = ArrayList<View>()
            decor.findViewsWithText(found, text, View.FIND_VIEWS_WITH_TEXT)
            return found.filterIsInstance<TextView>().count { it.text.toString() == text && it.visibility == View.VISIBLE }
        }
        assertThat(count(activity.getString(R.string.frozen_dialog_title))).isEqualTo(1)
        assertThat(count(activity.getString(R.string.frozen_dialog_body))).isEqualTo(1)
        assertThat(count(activity.getString(R.string.waiting_retry))).isEqualTo(0)
        assertThat(dialog.getButton(DialogInterface.BUTTON_POSITIVE).text.toString()).isEqualTo(activity.getString(android.R.string.ok))
        assertThat(dialog.getButton(DialogInterface.BUTTON_NEGATIVE).text.toString()).isEqualTo(activity.getString(R.string.frozen_open_guide))
    }
}
