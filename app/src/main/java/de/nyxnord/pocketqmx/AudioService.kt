package de.nyxnord.pocketqmx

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
import androidx.core.content.ContextCompat
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow

/**
 * Foreground service that keeps the process (and microphone/USB-audio capture)
 * alive while Pocket QMX is in the background or the screen is off.
 * The audio itself runs in [AudioBridge]; this service only holds the
 * foreground state and shows the notification.
 */
class AudioService : Service() {

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopRequests.tryEmit(Unit)
                ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
                stopSelf()
                return START_NOT_STICKY
            }
            else -> {
                val text = intent?.getStringExtra(EXTRA_TEXT) ?: "Radio audio on"
                try {
                    ServiceCompat.startForeground(
                        this, NOTIFICATION_ID, build(this, text), ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
                    )
                    running = true
                } catch (e: Exception) {
                    // e.g. started while the app was not in the foreground.
                    Log.w(TAG, "Can't run in the foreground; audio may stop in the background", e)
                    stopSelf()
                }
            }
        }
        // Don't restart on our own after the process dies: the activity owns the radio connection.
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        running = false
        super.onDestroy()
    }

    companion object {
        private const val TAG = "AudioService"
        private const val CHANNEL = "audio"
        private const val NOTIFICATION_ID = 1
        private const val ACTION_STOP = "de.nyxnord.pocketqmx.STOP_AUDIO"
        private const val EXTRA_TEXT = "text"

        private val stopRequests = MutableSharedFlow<Unit>(extraBufferCapacity = 1)

        /** The service is up and in the foreground. */
        @Volatile var running = false
            private set

        /** Emits when the user taps "Stop" in the notification. */
        val stopEvents: SharedFlow<Unit> get() = stopRequests

        fun start(context: Context, text: String) {
            val i = Intent(context, AudioService::class.java).putExtra(EXTRA_TEXT, text)
            try {
                ContextCompat.startForegroundService(context, i)
            } catch (e: Exception) {
                Log.w(TAG, "Can't start the audio service; audio may stop in the background", e)
            }
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, AudioService::class.java))
        }

        /** Refresh the notification text (frequency / mode) without restarting the service. */
        fun update(context: Context, text: String) {
            val nm = context.getSystemService(NotificationManager::class.java)
            if (nm.areNotificationsEnabled()) runCatching { nm.notify(NOTIFICATION_ID, build(context, text)) }
        }

        private fun build(context: Context, text: String): Notification {
            val nm = context.getSystemService(NotificationManager::class.java)
            if (nm.getNotificationChannel(CHANNEL) == null) {
                nm.createNotificationChannel(
                    NotificationChannel(CHANNEL, "Radio audio", NotificationManager.IMPORTANCE_LOW).apply {
                        description = "Shown while Pocket QMX plays radio audio in the background"
                        setShowBadge(false)
                    }
                )
            }
            val open = PendingIntent.getActivity(
                context, 0,
                Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            )
            val stop = PendingIntent.getService(
                context, 1,
                Intent(context, AudioService::class.java).setAction(ACTION_STOP),
                PendingIntent.FLAG_IMMUTABLE
            )
            return NotificationCompat.Builder(context, CHANNEL)
                .setSmallIcon(R.drawable.ic_stat_radio)
                .setContentTitle("Pocket QMX")
                .setContentText(text)
                .setContentIntent(open)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setSilent(true)
                .setCategory(NotificationCompat.CATEGORY_SERVICE)
                .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
                .addAction(0, "Stop audio", stop)
                .build()
        }
    }
}
