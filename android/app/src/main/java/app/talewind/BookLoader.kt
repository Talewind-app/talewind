package app.talewind

import android.content.Context
import android.os.SystemClock
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import uniffi.talewind_core.Book
import uniffi.talewind_core.Chapter
import uniffi.talewind_core.ServerException
import uniffi.talewind_core.ServerKind
import uniffi.talewind_core.ServerTrack
import uniffi.talewind_core.chapterAt
import uniffi.talewind_core.smartRewind
import java.util.concurrent.ConcurrentHashMap

/** A book ready for the player, with its chapters already in the library. */
class LoadedBook(val book: Book, val items: List<MediaItem>, val startSecs: Double, val speed: Float) {
    /** The file it starts in, and where in that file. */
    val startIndex = items.indexOfLast { it.startSecs <= startSecs }.coerceAtLeast(0)
    val startMs = ((startSecs - items[startIndex].startSecs) * 1000).toLong()

    fun from(secs: Double) = LoadedBook(book, items, secs, speed)
}

/** The book can't play yet. The message is for the person. */
sealed class NotReady(message: String) : Exception(message)

class SignInNeeded(server: String) : NotReady("Sign in to $server to play this book.")

/** The book is in cloud storage. Its download has been asked for. */
class DownloadNeeded(title: String, wifiOnly: Boolean) :
    NotReady(if (wifiOnly) "“$title” downloads over Wi-Fi and then plays." else "Downloading “$title”. It plays when it's ready.")

/** Gets books ready to play, for the screens and for the player's own autoplay. */
class BookLoader(private val context: Context) {
    private val lib = context.library

    /** Servers that kept the last play waiting for nothing. The next play is told, but doesn't wait. */
    private val slow = ConcurrentHashMap.newKeySet<ServerKind>()

    /** Throws [ServerException] or [NotReady]. Returns null if the book was removed. */
    suspend fun load(bookId: Long): LoadedBook? = withContext(Dispatchers.IO) {
        val book = lib.book(bookId) ?: return@withContext null
        lib.episodeOfBook(bookId)?.let { e ->
            e.picture?.let { context.talewind.podcasts.fetchCover(bookId, it) }
            return@withContext ready(book, listOf(episodeItem(book, e, context.talewind.downloads.tracks(bookId)?.singleOrNull()?.url)))
        }
        val itemId = book.remoteItem
        when {
            itemId != null -> loadFromServer(book, itemId)
            book.cloud -> loadFromCloud(book)
            else -> loadLocal(book)
        }
    }

    private fun loadLocal(book: Book): LoadedBook {
        val files = lib.files(book.id)
        // Books added before Talewind read chapters and covers.
        if (files.size == 1 && lib.chapters(book.id).isEmpty()) {
            Importer.readFileChapters(context, book.uri, book.durationSecs).takeIf { it.isNotEmpty() }?.let { lib.setChapters(book.id, it) }
        }
        if (!Covers.has(context, book.id)) files.firstOrNull()?.let { Importer.saveEmbeddedCover(context, book.id, it.uri) }
        return ready(book, localBookItems(book, files, Covers.of(context, book)))
    }

    private fun loadFromCloud(book: Book): LoadedBook {
        val app = context.talewind
        val tracks = app.downloads.tracks(book.id)
        if (tracks == null) {
            app.downloads.request(book.id)
            throw DownloadNeeded(book.title, app.settings.now.downloadOnWifiOnly)
        }
        return ready(book, serverBookItems(book, tracks, Covers.of(context, book)))
    }

    private suspend fun loadFromServer(book: Book, itemId: String): LoadedBook? = coroutineScope {
        val downloaded = context.talewind.downloads.tracks(book.id)
        if (downloaded != null) return@coroutineScope loadDownloaded(book, downloaded)
        val client = context.talewind.servers.clientFor(book) ?: throw SignInNeeded(book.server?.label ?: "the server")
        val saved = lib.chapters(book.id)
        // The book plays without chapters if only they fail.
        val fetched = async { runCatching { client.chapters(itemId) }.getOrDefault(emptyList()) }
        val synced = async { try { client.syncBook(lib, book.id) } catch (e: ServerException) { AppLog.w("Couldn't sync book ${book.id}", e); lib.book(book.id) } }
        val tracks = client.tracks(itemId)
        val chapters = fetched.await().ifEmpty {
            if (tracks.size > 1) tracks.mapIndexed { i, t -> Chapter("Part ${i + 1}", t.startSecs, t.durationSecs) } else emptyList()
        }
        if (chapters.isNotEmpty() && chapters != saved) lib.setChapters(book.id, chapters)
        context.talewind.downloads.requestWhilePlaying(book)
        synced.await()?.let { ready(it, serverBookItems(it, tracks, client.coverUrl(itemId))) }
    }

    /** Plays from the phone, from a newer place if the server knows one. */
    private suspend fun loadDownloaded(book: Book, tracks: List<ServerTrack>): LoadedBook? {
        val current = settled(book) ?: lib.book(book.id) ?: return null
        return ready(current, serverBookItems(current, tracks, Covers.of(context, current)))
    }

    /**
     * The book after settling its place with the server, or null if the server is slow or away. The book then
     * plays from the place known here, and that play counts as the latest.
     */
    suspend fun settled(book: Book): Book? {
        val client = context.talewind.servers.clientFor(book) ?: return null
        // Outlives the wait: a request can't be stopped halfway, and may still deliver what was played here.
        val asking = context.talewind.backgroundScope.async {
            val start = SystemClock.elapsedRealtime()
            val now = runCatching { client.syncBook(lib, book.id) }.onFailure { AppLog.w("Couldn't sync book ${book.id}", it) }.getOrNull()
            val inTime = now != null && SystemClock.elapsedRealtime() - start < SERVER_WAIT_MS
            if (inTime) slow -= client.kind() else slow += client.kind()
            now
        }
        if (client.kind() in slow) return null
        return withTimeoutOrNull(SERVER_WAIT_MS) { asking.await() }.also { if (it == null) slow += client.kind() }
    }

    private fun ready(book: Book, items: List<MediaItem>): LoadedBook {
        val prefs = context.talewind.settings.now
        return LoadedBook(book, items, startOf(book, prefs), context.talewind.allowedSpeed(if (prefs.globalSpeedOn) prefs.globalSpeed else book.speed))
    }

    /** A finished book starts over; others step back a little, more after a longer break. */
    private fun startOf(book: Book, prefs: Prefs): Double {
        if (book.finished) return 0.0
        val away = book.lastPlayedAt?.let { System.currentTimeMillis() / 1000.0 - it } ?: 0.0
        val chapters = lib.chapters(book.id)
        val chapterStart = chapterAt(chapters, book.positionSecs)?.let { chapters[it.toInt()].start } ?: 0.0
        return book.positionSecs - smartRewind(book.positionSecs, chapterStart, away, prefs.smartRewindSecs.toDouble())
    }

    private companion object { const val SERVER_WAIT_MS = 2_000L }
}

/** Puts a loaded book in the player and plays it. */
fun Player.open(loaded: LoadedBook) {
    setMediaItems(loaded.items, loaded.startIndex, loaded.startMs)
    setPlaybackSpeed(loaded.speed)
    prepare()
    play()
}
