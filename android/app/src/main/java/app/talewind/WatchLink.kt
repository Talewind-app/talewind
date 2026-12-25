package app.talewind

import android.content.Context
import android.os.SystemClock
import app.talewind.watch.WatchDo
import app.talewind.watch.WatchNow
import app.talewind.watch.WatchPath
import com.google.android.gms.wearable.MessageEvent
import com.google.android.gms.wearable.PutDataRequest
import com.google.android.gms.wearable.Wearable
import com.google.android.gms.wearable.WearableListenerService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import uniffi.talewind_core.SleepTimer
import uniffi.talewind_core.chapterAt

/** Hears from Talewind on a watch, also while Talewind is closed on the phone. */
class WatchListener : WearableListenerService() {
    override fun onMessageReceived(message: MessageEvent) {
        // The player lives on the main thread. Waiting for it keeps this service, and so the app, awake.
        runBlocking(Dispatchers.Main) {
            when (message.path) {
                WatchPath.LOOK -> talewind.watch.lookedAt()
                WatchPath.DO -> WatchDo.from(message.data)?.let { (what, sleep) -> carryOut(what, sleep, message.sourceNodeId) }
            }
        }
    }

    private fun carryOut(what: WatchDo, sleep: Int, watch: String) {
        try {
            when (what) {
                WatchDo.PlayOrPause -> pressButton(this, WidgetButton.Play)
                WatchDo.Back -> pressButton(this, WidgetButton.Back)
                WatchDo.Forward -> pressButton(this, WidgetButton.Forward)
                WatchDo.Sleep -> {
                    talewind.sleep.value = sleepTimerFor(sleep)
                    if (sleep != 0) talewind.settings.update { it.copy(lastSleep = sleep) }
                }
            }
        } catch (e: IllegalStateException) {
            // Newer Androids sometimes don't let an app that's closed start playing.
            AppLog.w("Couldn't do $what for the watch", e)
            Wearable.getMessageClient(this).sendMessage(watch, WatchPath.OPEN_PHONE, null)
        }
        talewind.watch.refresh()
    }
}

/** Keeps the watch up to date. Only used on the main thread, and quiet until a watch has asked once. */
class WatchLink(private val app: TalewindApp) {
    private val store = app.getSharedPreferences("watch", Context.MODE_PRIVATE)
    private var hasWatch = store.getBoolean("seen", false)
    private var sent: WatchNow? = null
    private var sentAt = 0L

    fun follow() = MainScope().launch { merge(app.libraryChanges.map {}, app.settings.prefs.map {}, app.sleep.map {}).collect { refresh() } }

    fun lookedAt() {
        if (!hasWatch) store.edit().putBoolean("seen", true).apply()
        hasWatch = true
        refresh(again = true)
    }

    /** Sends what's playing if the watch can't work it out from what it has, or `again` in any case. */
    fun refresh(again: Boolean = false) {
        if (!hasWatch) return
        val now = look()
        val time = SystemClock.elapsedRealtime()
        if (!again && sent?.after((time - sentAt) / 1000.0)?.sameAs(now) == true) return
        sent = now
        sentAt = time
        val request = PutDataRequest.create(WatchPath.NOW).setData(now.toBytes(System.currentTimeMillis())).setUrgent()
        // Phones without Google Play services have no watches either.
        Wearable.getDataClient(app).putDataItem(request).addOnFailureListener { AppLog.w("Couldn't tell the watch", it) }
    }

    private fun look(): WatchNow {
        val prefs = app.settings.now
        val playing = app.playing?.invoke()?.takeIf { it.bookId != null }
        val book = playing?.bookId?.let(app.library::book) ?: app.library.lastBook()
            ?: return WatchNow("", "", false, 0.0, 0.0, 1f, prefs.skipBackSecs, prefs.skipForwardSecs, 0)
        val at = playing?.positionSecs ?: book.positionSecs
        val chapters = app.library.chapters(book.id)
        val chapter = chapterAt(chapters, at)?.toInt()?.let { chapters[it].title.ifBlank { "Chapter ${it + 1}" } }
        val sleep = when (val s = app.sleep.value) {
            SleepTimer.Off -> 0
            is SleepTimer.Countdown -> s.remainingSecs.toInt()
            is SleepTimer.EndOfChapters -> -s.count.toInt()
        }
        return WatchNow(
            book.title, chapter ?: book.author.orEmpty(), playing?.isPlaying == true, at, book.durationSecs,
            playing?.realSpeed ?: book.speed.toFloat(), prefs.skipBackSecs, prefs.skipForwardSecs, sleep,
        )
    }
}
