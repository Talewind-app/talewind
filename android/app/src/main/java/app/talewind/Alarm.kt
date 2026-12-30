package app.talewind

import android.Manifest
import android.app.AlarmManager
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.app.TimePickerDialog
import android.content.ActivityNotFoundException
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.MediaPlayer
import android.media.RingtoneManager
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.os.SystemClock
import android.text.format.DateFormat
import android.text.format.DateUtils
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.FilterChip
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.Job
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import uniffi.talewind_core.daysUntilAlarm
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.time.format.TextStyle
import java.util.Locale

private const val RING = "app.talewind.RING"
private const val STOP = "app.talewind.STOP_ALARM"
private const val SNOOZE = "app.talewind.SNOOZE_ALARM"
private const val SNOOZE_MINS = 10
private const val NOTICE = 2002

/** Sets the phone's own alarm clock to start the book. */
class Alarms(private val app: TalewindApp) {
    private val manager = app.getSystemService(AlarmManager::class.java)

    /** When it goes off next, or null: it's off, or Android doesn't allow it. */
    private val _next = MutableStateFlow<Long?>(null)
    val next: StateFlow<Long?> = _next

    /** The alarm sound is ringing, because the book didn't play. */
    val ringing = MutableStateFlow(false)

    /** From Android 12 on, the person decides this in the phone's settings. */
    fun allowed() = Build.VERSION.SDK_INT < 31 || manager.canScheduleExactAlarms()

    fun schedule() {
        val p = app.settings.now
        if (!p.alarmOn || !allowed()) {
            manager.cancel(ring(0))
            _next.value = null
            return
        }
        val now = LocalTime.now()
        val today = LocalDate.now()
        val days = daysUntilAlarm(today.dayOfWeek.ordinal.toUInt(), (now.hour * 60 + now.minute).toUInt(), p.alarmMinute.toUInt(), p.alarmDays.toUInt())
        val at = today.plusDays(days.toLong()).atTime(p.alarmMinute / 60, p.alarmMinute % 60).atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()
        set(at, 0)
        _next.value = at
    }

    fun snooze() { if (allowed()) set(System.currentTimeMillis() + SNOOZE_MINS * 60_000L, 1) }

    /** It just went off. One without days of the week is for once. */
    fun wentOff() {
        if (app.settings.now.alarmDays == 0) app.settings.update { it.copy(alarmOn = false) }
        schedule()
    }

    /** An alarm clock is the one kind of alarm that a sleeping phone doesn't put off. */
    private fun set(at: Long, which: Int) = try {
        manager.setAlarmClock(AlarmManager.AlarmClockInfo(at, openApp(app)), ring(which))
    } catch (e: SecurityException) {
        AppLog.w("Android doesn't allow the alarm", e)
    }

    private fun ring(which: Int) = PendingIntent.getBroadcast(
        app, which, Intent(app, AlarmReceiver::class.java).setAction(RING).putExtra("snoozed", which == 1), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )
}

private fun openApp(context: Context): PendingIntent? =
    context.packageManager.getLaunchIntentForPackage(context.packageName)?.let { PendingIntent.getActivity(context, 0, it, PendingIntent.FLAG_IMMUTABLE) }

/** Goes off with the alarm, takes the buttons of its notification, and sets it again after a restart or a change of the clock. */
class AlarmReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val app = context.talewind
        // Android also calls this as the app starts, after a restart or a forced stop. A crash here would hide what's wrong.
        if (app.libraryProblem != null) return
        when (intent.action) {
            RING -> {
                AppLog.i("The alarm goes off")
                // Until the player holds the phone awake itself.
                context.getSystemService(PowerManager::class.java).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "talewind:alarm").acquire(60_000)
                if (!intent.getBooleanExtra("snoozed", false)) app.alarms.wentOff()
                ContextCompat.startForegroundService(context, Intent(context, AlarmService::class.java))
            }
            STOP, SNOOZE -> {
                context.stopService(Intent(context, AlarmService::class.java))
                context.getSystemService(NotificationManager::class.java).cancel(NOTICE)
                if (app.playing?.invoke()?.isPlaying == true) app.widgetPressed?.invoke(WidgetButton.Play)
                if (intent.action == SNOOZE) app.alarms.snooze()
            }
            else -> app.alarms.schedule()
        }
    }
}

/** Starts the book, and rings like any alarm if it doesn't play soon. */
class AlarmService : Service() {
    private val scope = MainScope()
    private var waiting: Job? = null
    private var sound: MediaPlayer? = null

    override fun onBind(intent: Intent?) = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        ServiceCompat.startForeground(this, NOTICE, notice(talewind.library.lastBook()?.title), if (Build.VERSION.SDK_INT >= 29) ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK else 0)
        waiting?.cancel()
        waiting = scope.launch {
            beHeard()
            try {
                if (talewind.playing?.invoke()?.isPlaying != true) pressButton(this@AlarmService, WidgetButton.Play)
            } catch (e: IllegalStateException) {
                AppLog.w("The alarm couldn't start the book", e)
            }
            if (plays()) {
                // The notification stays for its buttons.
                ServiceCompat.stopForeground(this@AlarmService, ServiceCompat.STOP_FOREGROUND_DETACH)
            } else {
                AppLog.w("The book doesn't play, so the alarm rings")
                ring()
                delay(RING_MS)
            }
            stopSelf()
        }
        return START_NOT_STICKY
    }

    /** Whether the book has played for a few seconds on end, before it takes too long. */
    private suspend fun plays(): Boolean {
        // Nothing was started yet, or the last book is finished.
        if (talewind.library.lastBook() == null && talewind.playing?.invoke()?.isPlaying != true) return false
        val until = SystemClock.elapsedRealtime() + START_MS
        var since: Long? = null
        while (SystemClock.elapsedRealtime() < until) {
            val now = SystemClock.elapsedRealtime()
            since = if (talewind.playing?.invoke()?.isPlaying == true) since ?: now else null
            if (since != null && now - since >= STEADY_MS) return true
            delay(250)
        }
        return false
    }

    /** Books play at the media volume, which is often turned down at night. */
    private fun beHeard() {
        val audio = getSystemService(AudioManager::class.java)
        val least = (audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC) * LEAST_VOLUME).toInt()
        // Refused in some kinds of "do not disturb".
        if (audio.getStreamVolume(AudioManager.STREAM_MUSIC) < least) runCatching { audio.setStreamVolume(AudioManager.STREAM_MUSIC, least, 0) }
    }

    private fun ring() {
        val own = RingtoneManager.getActualDefaultRingtoneUri(this, RingtoneManager.TYPE_ALARM)
        for (uri in listOfNotNull(own, RingtoneManager.getDefaultUri(RingtoneManager.TYPE_ALARM), RingtoneManager.getDefaultUri(RingtoneManager.TYPE_RINGTONE))) {
            val player = MediaPlayer()
            try {
                player.setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_ALARM).setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION).build())
                player.setDataSource(this, uri)
                player.isLooping = true
                player.setWakeMode(this, PowerManager.PARTIAL_WAKE_LOCK)
                player.prepare()
                player.start()
                sound = player
                talewind.alarms.ringing.value = true
                return
            } catch (e: Exception) {
                AppLog.w("An alarm sound doesn't play", e)
                player.release()
            }
        }
    }

    private fun notice(title: String?) = run {
        // Silent, as the book or the ringing is the sound.
        getSystemService(NotificationManager::class.java)
            .createNotificationChannel(NotificationChannel(CHANNEL, "Alarm", NotificationManager.IMPORTANCE_HIGH).apply { setSound(null, null) })
        fun button(action: String) = PendingIntent.getBroadcast(this, 0, Intent(this, AlarmReceiver::class.java).setAction(action), PendingIntent.FLAG_IMMUTABLE)
        NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_car_library)
            .setContentTitle("Good morning")
            .setContentText(title ?: "It's time to wake up.")
            .setCategory(NotificationCompat.CATEGORY_ALARM)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .setTimeoutAfter(60 * 60_000L)
            .setContentIntent(openApp(this))
            .addAction(0, "Stop", button(STOP))
            .addAction(0, "Snooze $SNOOZE_MINS minutes", button(SNOOZE))
            .build()
    }

    override fun onDestroy() {
        scope.cancel()
        sound?.release()
        talewind.alarms.ringing.value = false
        super.onDestroy()
    }

    private companion object {
        const val CHANNEL = "alarm"
        const val START_MS = 25_000L
        const val STEADY_MS = 4_000L
        const val RING_MS = 10 * 60_000L
        const val LEAST_VOLUME = 0.4f
    }
}

/** The way to stop the ringing for someone who has Talewind in front of them. */
@Composable
fun RingingAlarm() {
    val context = LocalContext.current
    val ringing by context.talewind.alarms.ringing.collectAsState()
    if (!ringing) return
    fun answer(action: String) = context.sendBroadcast(Intent(context, AlarmReceiver::class.java).setAction(action))
    AlertDialog(
        onDismissRequest = {},
        title = { Text("Good morning") },
        text = { Text("Your book couldn't play, so your phone's alarm sound is ringing.") },
        confirmButton = { TextButton(onClick = { answer(STOP) }) { Text("Stop") } },
        dismissButton = { TextButton(onClick = { answer(SNOOZE) }) { Text("Snooze $SNOOZE_MINS minutes") } },
    )
}

@Composable
fun AlarmSettings(p: Prefs, settings: Settings) {
    val context = LocalContext.current
    val alarms = context.talewind.alarms
    val next by alarms.next.collectAsState()
    val notices = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {}
    fun change(to: (Prefs) -> Prefs) {
        settings.update(to)
        alarms.schedule()
    }
    fun allow() {
        if (Build.VERSION.SDK_INT < 31) return
        try {
            context.startActivity(Intent(android.provider.Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM, Uri.parse("package:${context.packageName}")))
        } catch (e: ActivityNotFoundException) {
            AppLog.w("This phone has no settings page for alarms", e)
        }
    }
    Toggle("Wake up to your book", p.alarmOn, "Goes on with the last book you played. If it can't play, your phone's alarm sound rings. Turns the volume up if it's very low.") { on ->
        change { it.copy(alarmOn = on) }
        if (on && Build.VERSION.SDK_INT >= 33) notices.launch(Manifest.permission.POST_NOTIFICATIONS)
    }
    if (!p.alarmOn) return
    if (next == null && !alarms.allowed()) ListItem(
        modifier = Modifier.clickable(onClick = ::allow),
        headlineContent = { Text("Allow alarms", color = MaterialTheme.colorScheme.error) },
        supportingContent = { Text("The alarm isn't set yet. Tap here, and let Talewind set alarms and reminders.") },
    )
    val time = LocalTime.of(p.alarmMinute / 60, p.alarmMinute % 60)
    ListItem(
        modifier = Modifier.clickable {
            TimePickerDialog(context, { _, h, m -> change { it.copy(alarmMinute = h * 60 + m) } }, time.hour, time.minute, DateFormat.is24HourFormat(context)).show()
        },
        headlineContent = { Text("Time") },
        supportingContent = next?.let { { Text("Next: " + DateUtils.formatDateTime(context, it, DateUtils.FORMAT_SHOW_WEEKDAY or DateUtils.FORMAT_SHOW_DATE or DateUtils.FORMAT_SHOW_TIME)) } },
        trailingContent = { Text(time.format(java.time.format.DateTimeFormatter.ofPattern(if (DateFormat.is24HourFormat(context)) "HH:mm" else "h:mm a"))) },
    )
    Row(Modifier.horizontalScroll(rememberScrollState()).padding(horizontal = 16.dp), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        for (day in DayOfWeek.entries) {
            val bit = 1 shl day.ordinal
            FilterChip(
                selected = p.alarmDays and bit != 0,
                onClick = { change { it.copy(alarmDays = it.alarmDays xor bit) } },
                label = { Text(day.getDisplayName(TextStyle.SHORT, Locale.getDefault())) },
                modifier = Modifier.semantics { contentDescription = day.getDisplayName(TextStyle.FULL, Locale.getDefault()) },
            )
        }
    }
    if (p.alarmDays == 0) Text("Without days, it goes off once.", Modifier.padding(horizontal = 16.dp, vertical = 4.dp), style = MaterialTheme.typography.bodySmall)
}
