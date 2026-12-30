package app.talewind

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Shader
import android.os.Bundle
import android.view.KeyEvent
import android.view.View
import android.widget.RemoteViews
import androidx.core.content.ContextCompat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import uniffi.talewind_core.Book
import uniffi.talewind_core.chapterAt

/** The home screen widget: the book you're on, with play and skip buttons that work while Talewind is closed. */
class PlayerWidget : AppWidgetProvider() {
    override fun onReceive(context: Context, intent: Intent) {
        // The widget needs the library, and a crash here would hide what's wrong.
        if (context.talewind.libraryProblem != null) return
        val button = WidgetButton.entries.find { it.action == intent.action } ?: return super.onReceive(context, intent)
        pressButton(context, button)
    }

    override fun onUpdate(context: Context, manager: AppWidgetManager, ids: IntArray) = context.talewind.widgets.refresh(again = true)

    override fun onAppWidgetOptionsChanged(context: Context, manager: AppWidgetManager, id: Int, options: Bundle) =
        context.talewind.widgets.refresh(again = true)
}

enum class WidgetButton {
    Back, Play, Forward;

    val action = "app.talewind.widget.$name"
}

/** For the widget and the watch, which also work while Talewind is closed. */
fun pressButton(context: Context, button: WidgetButton) {
    // The player has it from here if a book is loaded.
    if (context.talewind.widgetPressed?.invoke(button) == true) return
    when (button) {
        // The same way in as a press on headphones, which gets the last book ready first.
        WidgetButton.Play -> ContextCompat.startForegroundService(
            context,
            Intent(Intent.ACTION_MEDIA_BUTTON).setClass(context, PlaybackService::class.java)
                .putExtra(Intent.EXTRA_KEY_EVENT, KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_MEDIA_PLAY)),
        )
        WidgetButton.Back -> movePlace(context, -context.talewind.settings.now.skipBackSecs)
        WidgetButton.Forward -> movePlace(context, context.talewind.settings.now.skipForwardSecs)
    }
}

/** Skipping in a book that isn't loaded moves its saved place, without starting it. */
private fun movePlace(context: Context, secs: Int) {
    val book = context.library.lastBook() ?: return
    val end = book.durationSecs.takeIf { it > 0 } ?: Double.MAX_VALUE
    context.library.savePosition(book.id, (book.positionSecs + secs).coerceIn(0.0, end), 0.0, System.currentTimeMillis() / 1000)
    context.talewind.libraryChanged()
}

/** Keeps the widgets on the home screen up to date. Only used on the main thread. */
class Widgets(private val app: TalewindApp) {
    private data class Shown(
        val bookId: Long?, val title: String, val line: String, val percent: Int, val playing: Boolean,
        val back: Int, val forward: Int, val hasCover: Boolean,
    )

    private val scope = MainScope()
    private val manager = AppWidgetManager.getInstance(app)
    private val name = ComponentName(app, PlayerWidget::class.java)
    private var shown: Shown? = null
    private var drawing: Job? = null
    private var cover: Pair<Long, Bitmap>? = null

    fun follow() = scope.launch { merge(app.libraryChanges, app.settings.prefs).collect { refresh() } }

    /** Draws them if anything on them changed, or `again` for a new or resized one. */
    fun refresh(again: Boolean = false) {
        val ids = manager.getAppWidgetIds(name)
        if (ids.isEmpty()) {
            shown = null
            return
        }
        val playing = app.playing?.invoke()?.takeIf { it.bookId != null }
        val book = playing?.bookId?.let(app.library::book) ?: app.library.lastBook()
        val now = look(book, playing?.takeIf { it.bookId == book?.id })
        if (now == shown && !again) return
        if (now.bookId != shown?.bookId) cover = null
        shown = now
        drawing?.cancel()
        drawing = scope.launch {
            draw(ids, now)
            if (book == null || !now.hasCover || cover?.first == book.id) return@launch
            // From a server this can take seconds, and the buttons shouldn't wait for it.
            cover = withContext(Dispatchers.IO) { picture(book) }?.let { book.id to it } ?: return@launch
            draw(ids, now)
        }
    }

    private fun look(book: Book?, playing: Playing?): Shown {
        val prefs = app.settings.now
        if (book == null) return Shown(null, app.getString(R.string.app_name), "Open Talewind to pick a book", 0, false, prefs.skipBackSecs, prefs.skipForwardSecs, false)
        val at = playing?.positionSecs ?: book.positionSecs
        val chapters = app.library.chapters(book.id)
        val chapter = chapterAt(chapters, at)?.toInt()?.let { chapters[it].title.ifBlank { "Chapter ${it + 1}" } }
        val percent = if (book.durationSecs > 0) (100 * at / book.durationSecs).toInt().coerceIn(0, 100) else 0
        return Shown(
            book.id, book.title, chapter ?: book.author.orEmpty(), percent, playing?.isPlaying == true,
            prefs.skipBackSecs, prefs.skipForwardSecs, CoverProvider.uriOf(app, book) != null,
        )
    }

    private fun draw(ids: IntArray, now: Shown) {
        for (id in ids) {
            val size = manager.getAppWidgetOptions(id)
            manager.updateAppWidget(id, views(now, size.getInt(AppWidgetManager.OPTION_APPWIDGET_MIN_WIDTH, 250), size.getInt(AppWidgetManager.OPTION_APPWIDGET_MAX_HEIGHT, 50)))
        }
    }

    /** Sizes are in dp. */
    private fun views(now: Shown, width: Int, height: Int): RemoteViews {
        val tall = height >= TALL && width >= WIDE
        val views = RemoteViews(app.packageName, if (tall) R.layout.widget_tall else R.layout.widget_row)
        fun showIf(id: Int, on: Boolean) = views.setViewVisibility(id, if (on) View.VISIBLE else View.GONE)
        val hasBook = now.bookId != null
        views.setTextViewText(R.id.widget_title, now.title)
        views.setTextViewText(R.id.widget_line, now.line)
        showIf(R.id.widget_line, now.line.isNotEmpty())
        views.setProgressBar(R.id.widget_progress, 100, now.percent, false)
        showIf(R.id.widget_progress, hasBook)
        val picture = cover?.takeIf { it.first == now.bookId && now.hasCover }?.second
        if (picture != null) views.setImageViewBitmap(R.id.widget_cover, picture) else views.setImageViewResource(R.id.widget_cover, R.drawable.widget_no_cover)
        views.setImageViewResource(R.id.widget_play, if (now.playing) R.drawable.ic_widget_pause else R.drawable.ic_widget_play)
        views.setContentDescription(R.id.widget_play, if (now.playing) "Pause" else "Play")
        views.setTextViewText(R.id.widget_back_secs, "${now.back}")
        views.setTextViewText(R.id.widget_forward_secs, "${now.forward}")
        views.setContentDescription(R.id.widget_back, "Back ${now.back} seconds")
        views.setContentDescription(R.id.widget_forward, "Forward ${now.forward} seconds")
        // A narrow one keeps what matters most.
        showIf(R.id.widget_play, hasBook)
        showIf(R.id.widget_back, hasBook && (tall || width >= MEDIUM))
        showIf(R.id.widget_forward, hasBook && (tall || width >= WIDE))
        views.setOnClickPendingIntent(R.id.widget_back, press(WidgetButton.Back))
        views.setOnClickPendingIntent(R.id.widget_play, press(WidgetButton.Play))
        views.setOnClickPendingIntent(R.id.widget_forward, press(WidgetButton.Forward))
        app.packageManager.getLaunchIntentForPackage(app.packageName)?.let {
            views.setOnClickPendingIntent(android.R.id.background, PendingIntent.getActivity(app, 0, it, PendingIntent.FLAG_IMMUTABLE))
        }
        return views
    }

    private fun press(button: WidgetButton) =
        PendingIntent.getBroadcast(app, 0, Intent(app, PlayerWidget::class.java).setAction(button.action), PendingIntent.FLAG_IMMUTABLE)

    /** Small, because Android limits how much a widget may send, with the corners rounded off. */
    private fun picture(book: Book): Bitmap? = runCatching {
        val bytes = app.contentResolver.openInputStream(CoverProvider.uriOf(app, book)!!)!!.use { it.readBytes() }
        val size = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, size)
        val options = BitmapFactory.Options().apply { inSampleSize = (minOf(size.outWidth, size.outHeight) / COVER_PX).coerceAtLeast(1) }
        val whole = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options) ?: return null
        val scale = COVER_PX.toFloat() / maxOf(whole.width, whole.height)
        val fitted = Bitmap.createScaledBitmap(whole, (whole.width * scale).toInt().coerceAtLeast(1), (whole.height * scale).toInt().coerceAtLeast(1), true)
        Bitmap.createBitmap(fitted.width, fitted.height, Bitmap.Config.ARGB_8888).also {
            val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { shader = BitmapShader(fitted, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP) }
            Canvas(it).drawRoundRect(0f, 0f, fitted.width.toFloat(), fitted.height.toFloat(), COVER_PX / 10f, COVER_PX / 10f, paint)
        }
    }.getOrNull()

    private companion object {
        const val COVER_PX = 288
        const val TALL = 110
        const val MEDIUM = 200
        const val WIDE = 245
    }
}
