package de.felixnuesse.disky.background

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Context.NOTIFICATION_SERVICE
import android.content.Intent
import androidx.core.app.NotificationCompat
import de.felixnuesse.disky.R

class NotificationUtils(mContext: Context) {

    private val appContext = mContext.applicationContext
    private var notificationManager = appContext.getSystemService(NOTIFICATION_SERVICE) as NotificationManager

    companion object {
        private const val NOTIFICATION_CHANNEL_ID = "general_notification_channel"
        private const val ERROR_NOTIFICATION_CHANNEL_ID = "error_notification_channel"
        const val FOREGROUND_NOTIFICATION_ID = 5691
        const val ERROR_NOTIFICATION_ID = 5692
        private const val CLIPBOARD_INTENT_ID = 5693
        private const val MAX_STACKTRACE_CHARS = 65_536
    }

    init {
        createNotificationChannel()
    }

    private fun createNotificationChannel() {
        val channel = NotificationChannel(
            NOTIFICATION_CHANNEL_ID,
            appContext.getString(R.string.foreground_service_notification_channel_name),
            NotificationManager.IMPORTANCE_LOW
        )
        channel.setSound(null, null)
        notificationManager.createNotificationChannel(channel)

        val errorChannel = NotificationChannel(
            ERROR_NOTIFICATION_CHANNEL_ID,
            appContext.getString(R.string.error_notification_channel_name),
            NotificationManager.IMPORTANCE_LOW
        )
        notificationManager.createNotificationChannel(errorChannel)
    }

    fun getNotification(message: String, bigmessage: String): NotificationCompat.Builder {
        return NotificationCompat.Builder(appContext, NOTIFICATION_CHANNEL_ID)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentTitle(appContext.getString(R.string.foreground_service_notification_title))
            .setContentText(message)
            .setStyle(NotificationCompat.BigTextStyle().bigText(bigmessage))
            .setSmallIcon(R.drawable.icon_servicelogo)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
    }

    fun showErrorNotification(exception: Exception) {
        val error = NotificationCompat.Builder(appContext, ERROR_NOTIFICATION_CHANNEL_ID)
            .setContentTitle(appContext.getString(R.string.error_notification_title))
            .setContentText(appContext.getString(R.string.error_notification_channel_message))
            .setStyle(NotificationCompat.BigTextStyle().bigText(exception.message.toString()))
            .setSmallIcon(R.drawable.round_running_with_errors_24)

        val copyActionIntent = Intent(appContext, ErrorCopyReceiver::class.java).apply {
            action = ErrorCopyReceiver.ERROR_COPY_INTENT_ACTION
            putExtra(
                ErrorCopyReceiver.EXTRA_STACKTRACE,
                exception.stackTraceToString().take(MAX_STACKTRACE_CHARS)
            )
        }

        val copyIntent = PendingIntent.getBroadcast(
            appContext,
            CLIPBOARD_INTENT_ID,
            copyActionIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        error.addAction(
            R.drawable.icon_copy,
            appContext.getString(R.string.error_notification_action_copy),
            copyIntent
        )

        notificationManager.notify(ERROR_NOTIFICATION_ID, error.build())
    }

    fun cancelOngoing() {
        notificationManager.cancel(FOREGROUND_NOTIFICATION_ID)
    }

    fun updateOngoing(shorttext: String, longtext: String) {
        val notification = getNotification(shorttext, longtext)
        notificationManager.notify(FOREGROUND_NOTIFICATION_ID, notification.build())
    }
}
