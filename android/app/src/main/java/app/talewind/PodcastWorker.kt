package app.talewind

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import androidx.core.app.NotificationCompat
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import uniffi.talewind_core.Episode
import uniffi.talewind_core.Podcast

/** Looks for new episodes with the app closed, and says so. */
class PodcastWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        val app = applicationContext.talewind
        app.podcasts.check().forEach { (podcast, new) -> tell(app, podcast, new) }
        return Result.success()
    }

    private fun tell(app: TalewindApp, podcast: Podcast, new: List<Episode>) {
        val manager = app.getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(NotificationChannel(CHANNEL, "New podcast episodes", NotificationManager.IMPORTANCE_LOW))
        val open = Intent(app, MainActivity::class.java).putExtra(PODCAST, podcast.id).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        val notification = NotificationCompat.Builder(app, CHANNEL)
            .setSmallIcon(R.drawable.ic_podcasts)
            .setContentTitle(podcast.title)
            .setContentText(if (new.size == 1) new.single().title else "${new.size} new episodes")
            .setContentIntent(PendingIntent.getActivity(app, podcast.id.toInt(), open, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT))
            .setAutoCancel(true)
            .build()
        // Without permission for notifications the list of podcasts still shows it.
        runCatching { manager.notify(tag(podcast.id), NOTIFICATION, notification) }
    }

    companion object {
        const val WORK = "podcasts"
        private const val CHANNEL = "episodes"
        private const val NOTIFICATION = 4002
        private const val PODCAST = "podcast"

        private fun tag(id: Long) = "podcast $id"

        fun takeBack(context: Context, id: Long) = context.getSystemService(NotificationManager::class.java).cancel(tag(id), NOTIFICATION)

        /** Opens the podcast whose notification was tapped. */
        fun handle(app: TalewindApp, intent: Intent) {
            if (intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY != 0) return
            intent.getLongExtra(PODCAST, 0).takeIf { it != 0L }?.let { app.podcasts.toOpen.value = it }
        }
    }
}
