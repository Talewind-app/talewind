package app.talewind

import android.content.ContentResolver
import android.net.Uri
import android.os.Bundle
import androidx.annotation.DrawableRes
import androidx.annotation.OptIn
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.util.UnstableApi
import androidx.media3.session.MediaConstants
import uniffi.talewind_core.Book
import uniffi.talewind_core.BookFilter
import uniffi.talewind_core.BookLibrary
import uniffi.talewind_core.Folder
import uniffi.talewind_core.Shelf
import uniffi.talewind_core.SortBy
import uniffi.talewind_core.chapterAt
import java.text.Normalizer

/** The book that goes on when the person just presses play. */
fun BookLibrary.lastBook(): Book? = books().firstOrNull { it.lastPlayedAt != null && !it.finished }

/** What a car or a headset asked to play: a book from where it was, or from `atSecs`. */
class Wanted(val bookId: Long, val atSecs: Double?)

/**
 * The library as a car screen shows it: a tab each for the latest books, the whole library, and the
 * chapters and bookmarks of the current book. Everything here reads the database, so not on the main thread.
 */
@OptIn(UnstableApi::class)
class CarLibrary(private val app: TalewindApp) {
    private val lib = app.library

    val root: MediaItem = folder(ROOT, "Talewind")
    private val tabs = listOf(
        folder(RECENT, "Recent", icon = R.drawable.ic_car_recent),
        folder(LIBRARY, "Library", icon = R.drawable.ic_car_library),
        folder(CHAPTERS, "Chapters", icon = R.drawable.ic_car_chapters),
        folder(BOOKMARKS, "Bookmarks", icon = R.drawable.ic_car_bookmarks),
    )

    /** The entry with this id, or null if there's no such thing (any more). */
    fun item(id: String): MediaItem? {
        if (id == ROOT) return root
        tabs.firstOrNull { it.mediaId == id }?.let { return it }
        val (level, letter) = split(id)
        if (letter != null) return folder(id, letter)
        folderId(level)?.let { return lib.folder(it)?.let(::folder) }
        return wanted(id)?.let { lib.book(it.bookId) }?.let(::book)
    }

    /** What's inside `id`, or null if it can't be opened. `current` is the book in the player and its place. */
    fun children(id: String, current: Playing?): List<MediaItem>? {
        val book by lazy { current?.bookId?.let(lib::book) ?: lib.lastBook() }
        return when (id) {
            ROOT -> tabs
            RECENT -> {
                val played = lib.books().filter { it.lastPlayedAt != null }.sortedByDescending { it.lastPlayedAt }
                // A book that has only just started isn't saved as the latest yet.
                (listOfNotNull(current?.bookId?.let(lib::book)) + played).distinctBy { it.id }.take(RECENT_COUNT).map(::book)
            }
            CHAPTERS -> book?.let { chapters(it, if (it.id == current?.bookId) current.positionSecs else it.positionSecs) }.orEmpty()
            BOOKMARKS -> book?.let(::bookmarks).orEmpty()
            else -> level(id)
        }
    }

    fun search(query: String): List<MediaItem> {
        if (query.isBlank()) return emptyList()
        val found = lib.shelf(null, SortBy.RECENT, BookFilter.ALL, query)
        return (found.books.map(::book) + found.folders.map(::folder)).take(SEARCH_COUNT)
    }

    /** What to play for "play … on Talewind": of the books that match, the one played last. */
    fun spoken(query: String, title: String?, author: String?): Wanted? {
        // Nothing in particular was asked for.
        if (query.isBlank() && title.isNullOrBlank()) return lib.lastBook()?.let { Wanted(it.id, null) }
        return listOfNotNull(query, title, author).filter(String::isNotBlank)
            .firstNotNullOfOrNull { lib.shelf(null, SortBy.RECENT, BookFilter.ALL, it).books.firstOrNull() }
            ?.let { Wanted(it.id, null) }
    }

    fun wanted(id: String): Wanted? {
        val parts = id.split(':')
        val bookId = parts.getOrNull(1)?.toLongOrNull() ?: return null
        return when (parts[0]) {
            "book" -> Wanted(bookId, null)
            "at" -> parts.getOrNull(2)?.toDoubleOrNull()?.let { Wanted(bookId, it) }
            else -> null
        }
    }

    /** One level of the library. A long one is split by first letter: cars cut long lists off, and nobody should scroll them while driving. */
    private fun level(id: String): List<MediaItem>? {
        val (level, letter) = split(id)
        val linked: List<Folder>
        val shelf: Shelf
        if (level == LIBRARY) {
            linked = app.linked.shelves().map { it.folder }
            shelf = lib.mainShelf(linked.map { it.id }, app.downloads.states.value.keys.toList(), app.settings.now.rootSort, BookFilter.ALL, "")
        } else {
            linked = emptyList()
            val folder = folderId(level)?.takeIf { lib.folder(it) != null } ?: return null
            shelf = lib.shelf(folder, app.settings.now.folderSort, BookFilter.ALL, "")
        }
        val folders = linked + shelf.folders
        if (letter != null) {
            return folders.filter { firstLetter(it.name) == letter }.map(::folder) +
                shelf.books.filter { firstLetter(it.title) == letter }.sortedBy { it.title.lowercase() }.map(::book)
        }
        if (folders.size + shelf.books.size <= LONG_LIST) return folders.map(::folder) + shelf.books.map(::book)
        val letters = (folders.map { it.name } + shelf.books.map { it.title }).groupingBy(::firstLetter).eachCount()
        return letters.toSortedMap().map { (l, count) -> folder("$level/$l", l, "$count") }
    }

    private fun chapters(book: Book, position: Double): List<MediaItem> {
        val chapters = lib.chapters(book.id)
        val now = chapterAt(chapters, position)?.toInt() ?: -1
        return chapters.mapIndexed { i, ch ->
            val done = when {
                book.finished || i < now -> 1.0
                i == now && ch.duration > 0 -> (position - ch.start) / ch.duration
                else -> 0.0
            }
            place(book, ch.start + CHAPTER_LEAD_SECS, ch.title.ifBlank { "Chapter ${i + 1}" }, if (i == now) "Now · ${clock(ch.duration)}" else clock(ch.duration), progress(done))
        }
    }

    private fun bookmarks(book: Book): List<MediaItem> = lib.bookmarks(book.id).map {
        place(book, it.timeSecs, it.note?.takeIf(String::isNotBlank) ?: it.kind.madeBy ?: "Bookmark", clock(it.timeSecs), Bundle())
    }

    /** A place in a book, which plays from there. */
    private fun place(book: Book, secs: Double, title: String, about: String, extras: Bundle) = MediaItem.Builder()
        .setMediaId("at:${book.id}:$secs")
        .setMediaMetadata(
            MediaMetadata.Builder().setTitle(title).setDisplayTitle(title).setSubtitle(about).setIsBrowsable(false).setIsPlayable(true)
                .setMediaType(MediaMetadata.MEDIA_TYPE_AUDIO_BOOK_CHAPTER).setExtras(extras).build(),
        )
        .build()

    private fun book(b: Book): MediaItem {
        val onlyInCloud = b.cloud && app.downloads.states.value[b.id] != DownloadState.Done
        val done = if (b.finished) 1.0 else if (b.durationSecs > 0) b.positionSecs / b.durationSecs else 0.0
        return MediaItem.Builder()
            .setMediaId(bookMediaId(b.id))
            .setMediaMetadata(
                MediaMetadata.Builder()
                    .setTitle(b.title)
                    .setDisplayTitle(b.title)
                    .setArtist(b.author)
                    .setSubtitle(listOfNotNull(b.author, "Not downloaded".takeIf { onlyInCloud }).joinToString(" · ").ifEmpty { null })
                    .setArtworkUri(CoverProvider.uriOf(app, b))
                    .setIsBrowsable(false)
                    .setIsPlayable(true)
                    .setMediaType(MediaMetadata.MEDIA_TYPE_AUDIO_BOOK)
                    .setExtras(progress(done))
                    .build(),
            )
            .build()
    }

    private fun folder(f: Folder) = folder("$FOLDER${f.id}", f.name, if (f.bookCount == 1u) "1 book" else "${f.bookCount} books", R.drawable.ic_car_folder)

    private fun folder(id: String, title: String, about: String? = null, @DrawableRes icon: Int? = null) = MediaItem.Builder()
        .setMediaId(id)
        .setMediaMetadata(
            MediaMetadata.Builder()
                .setTitle(title)
                .setDisplayTitle(title) // Without it, cars leave the subtitle out.
                .setSubtitle(about)
                .setArtworkUri(icon?.let { drawable(it) })
                .setIsBrowsable(true)
                .setIsPlayable(false)
                .setMediaType(MediaMetadata.MEDIA_TYPE_FOLDER_AUDIO_BOOKS)
                .build(),
        )
        .build()

    private fun drawable(@DrawableRes id: Int): Uri = Uri.Builder().scheme(ContentResolver.SCHEME_ANDROID_RESOURCE).authority(app.packageName)
        .appendPath("drawable").appendPath(app.resources.getResourceEntryName(id)).build()

    /** The bar that cars draw under a book. */
    private fun progress(done: Double) = Bundle().apply {
        val status = when {
            done >= 1 -> MediaConstants.EXTRAS_VALUE_COMPLETION_STATUS_FULLY_PLAYED
            done > 0 -> MediaConstants.EXTRAS_VALUE_COMPLETION_STATUS_PARTIALLY_PLAYED
            else -> MediaConstants.EXTRAS_VALUE_COMPLETION_STATUS_NOT_PLAYED
        }
        putInt(MediaConstants.EXTRAS_KEY_COMPLETION_STATUS, status)
        putDouble(MediaConstants.EXTRAS_KEY_COMPLETION_PERCENTAGE, done.coerceIn(0.0, 1.0))
    }

    private fun folderId(level: String) = if (level.startsWith(FOLDER)) level.removePrefix(FOLDER).toLongOrNull() else null

    /** "folder:5/A" is what starts with an A in folder 5. */
    private fun split(id: String): Pair<String, String?> = id.substringBefore('/') to id.substringAfter('/', "").ifEmpty { null }

    /** "É" goes with "E", and everything that isn't a letter goes together. */
    private fun firstLetter(name: String): String {
        val first = Normalizer.normalize(name.trim(), Normalizer.Form.NFD).firstOrNull() ?: '#'
        return if (first.isLetter()) first.uppercase() else "#"
    }

    companion object {
        const val ROOT = "root"
        const val RECENT = "recent"
        const val LIBRARY = "library"
        const val CHAPTERS = "chapters"
        const val BOOKMARKS = "bookmarks"
        private const val FOLDER = "folder:"
        private const val RECENT_COUNT = 20
        private const val SEARCH_COUNT = 50
        private const val LONG_LIST = 200
    }
}
