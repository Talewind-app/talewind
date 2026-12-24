package app.talewind

import android.app.PendingIntent
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import androidx.annotation.OptIn
import androidx.core.app.NotificationChannelCompat
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.ServiceCompat
import androidx.media3.common.util.UnstableApi
import androidx.media3.session.DefaultMediaNotificationProvider
import androidx.media3.session.MediaButtonReceiver

/** Gets the play button of headphones and cars while Talewind isn't running, and starts the player for it. */
@OptIn(UnstableApi::class)
class HeadphoneReceiver : MediaButtonReceiver() {
    // Android stops an app that starts a player and then plays nothing.
    override fun shouldStartForegroundService(context: Context, intent: Intent) = context.library.lastBook() != null
}

/**
 * The notification while a book is on its way to the player. Android wants one within seconds of a
 * headphone start, and a book from a server can take longer. The player's own then replaces it.
 */
@OptIn(UnstableApi::class)
class StartNotice(private val service: Service) {
    private var showing = false

    fun show() {
        val manager = NotificationManagerCompat.from(service)
        // The player's own channel, which may not be there yet.
        manager.createNotificationChannel(
            NotificationChannelCompat.Builder(DefaultMediaNotificationProvider.DEFAULT_CHANNEL_ID, NotificationManagerCompat.IMPORTANCE_LOW)
                .setName(service.getString(DefaultMediaNotificationProvider.DEFAULT_CHANNEL_NAME_RESOURCE_ID)).build(),
        )
        val type = if (Build.VERSION.SDK_INT >= 29) ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK else 0
        // Refused when Android didn't start the service for this, and then it isn't needed either.
        showing = runCatching {
            ServiceCompat.startForeground(service, DefaultMediaNotificationProvider.DEFAULT_NOTIFICATION_ID, notice("Starting your book…"), type)
        }.isSuccess
    }

    fun started() { showing = false }

    /** Nobody is looking at the app, so the reason is left in the notifications. */
    fun failed(why: String) {
        if (!showing) return
        showing = false
        ServiceCompat.stopForeground(service, ServiceCompat.STOP_FOREGROUND_REMOVE)
        service.getSystemService(NotificationManager::class.java).notify(FAILED, notice(why))
    }

    private fun notice(text: String) = NotificationCompat.Builder(service, DefaultMediaNotificationProvider.DEFAULT_CHANNEL_ID)
        .setSmallIcon(R.drawable.ic_car_library)
        .setContentTitle(service.getString(R.string.app_name))
        .setContentText(text)
        .setStyle(NotificationCompat.BigTextStyle().bigText(text))
        .setAutoCancel(true)
        .setContentIntent(
            service.packageManager.getLaunchIntentForPackage(service.packageName)?.let { PendingIntent.getActivity(service, 0, it, PendingIntent.FLAG_IMMUTABLE) },
        )
        .build()

    private companion object { const val FAILED = 2001 }
}
