package me.trinitrix.mirax

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.IBinder
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import me.trinitrix.mirax.session.ScreenPhase
import me.trinitrix.mirax.session.SessionSnapshot
import me.trinitrix.mirax.ui.home.MainActivity

/**
 * Foreground keep-alive while the shared broadcast switch is on.
 *
 * Keeps the process alive after the activity is backgrounded so the privileged
 * WFD owner can keep advertising until the user turns broadcast off. The real
 * Primary Sink beacon runs in the Shizuku user-service or the adb helper, not
 * in this service.
 */
class AdvertisingKeepAliveService : Service() {
    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val snapshot = MiraxApp.instance.session.snapshot()
        val action = AdvertisingKeepAlivePolicy.decide(snapshot.advertisingEnabled)
        startAsForeground(snapshot)
        return when (action) {
            AdvertisingKeepAlivePolicy.Action.START_FOREGROUND_AND_REMAIN -> START_STICKY
            AdvertisingKeepAlivePolicy.Action.START_FOREGROUND_AND_STOP -> {
                ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
                stopSelf()
                START_NOT_STICKY
            }
        }
    }

    private fun startAsForeground(snapshot: SessionSnapshot) {
        ensureChannel()
        val notification = buildNotification(snapshot)
        ServiceCompat.startForeground(
            this,
            NOTIFICATION_ID,
            notification,
            ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE,
        )
    }

    private fun buildNotification(snapshot: SessionSnapshot): Notification {
        val statusText = when (snapshot.phase) {
            ScreenPhase.CONNECTED -> getString(R.string.keepalive_status_connected)
            ScreenPhase.ADVERTISING -> getString(R.string.keepalive_status_advertising)
            ScreenPhase.ARMING -> getString(R.string.keepalive_status_arming)
            ScreenPhase.CONNECTING -> getString(R.string.keepalive_status_connecting)
            ScreenPhase.WIFI_PAUSED -> getString(R.string.keepalive_status_wifi_paused)
            ScreenPhase.READY, ScreenPhase.FROZEN -> getString(R.string.keepalive_status_waiting)
        }
        val launch = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle(getString(R.string.keepalive_title))
            .setContentText(statusText)
            .setSmallIcon(R.drawable.ic_tile)
            .setContentIntent(launch)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .build()
    }

    private fun ensureChannel() {
        val manager = getSystemService(NotificationManager::class.java) ?: return
        val channel = NotificationChannel(
            CHANNEL_ID,
            getString(R.string.keepalive_channel_name),
            NotificationManager.IMPORTANCE_LOW,
        ).apply {
            description = getString(R.string.keepalive_channel_description)
            setShowBadge(false)
        }
        manager.createNotificationChannel(channel)
    }

    companion object {
        private const val CHANNEL_ID = "mirax_advertising"
        private const val NOTIFICATION_ID = 0x4D58_01

        /**
         * Start or stop the keep-alive service from the latest session snapshot.
         */
        fun sync(context: Context, snapshot: SessionSnapshot) {
            val appContext = context.applicationContext
            val intent = Intent(appContext, AdvertisingKeepAliveService::class.java)
            if (snapshot.advertisingEnabled) {
                try {
                    appContext.startForegroundService(intent)
                } catch (e: Exception) {
                    Log.w("KeepAlive", "Cannot start keep-alive service", e)
                }
            } else {
                try {
                    appContext.stopService(intent)
                } catch (e: Exception) {
                    Log.w("KeepAlive", "Cannot stop keep-alive service", e)
                }
            }
        }
    }
}

/**
 * Pure decision policy for keep-alive service foreground lifecycle.
 * Ensures the Android startForegroundService contract is always satisfied,
 * preventing ForegroundServiceDidNotStartInTimeException when broadcast is cancelled.
 */
internal object AdvertisingKeepAlivePolicy {
    enum class Action {
        START_FOREGROUND_AND_REMAIN,
        START_FOREGROUND_AND_STOP,
    }

    fun decide(advertisingEnabled: Boolean): Action {
        return if (advertisingEnabled) {
            Action.START_FOREGROUND_AND_REMAIN
        } else {
            Action.START_FOREGROUND_AND_STOP
        }
    }
}
