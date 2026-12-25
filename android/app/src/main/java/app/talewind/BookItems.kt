package app.talewind

import android.net.Uri
import android.os.Bundle
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.Player
import uniffi.talewind_core.AudioFile
import uniffi.talewind_core.Book
import uniffi.talewind_core.Chapter
import uniffi.talewind_core.Episode
import uniffi.talewind_core.ServerTrack
import uniffi.talewind_core.chapterAt

/**
 * A book in the player is a playlist with one entry per audio file. Each entry carries its book and
 * where it starts, so the service and the screens can both work in whole-book time.
 */
private const val BOOK_ID = "book_id"
private const val START_SECS = "start_secs"
private const val TOTAL_SECS = "total_secs"

fun localBookItems(book: Book, files: List<AudioFile>, coverUrl: String?): List<MediaItem> {
    // The player learns a single file's exact length by itself.
    if (files.size == 1) return listOf(bookItem(book, files[0].uri, 0.0, 0.0, coverUrl))
    val total = files.sumOf { it.durationSecs }
    var start = 0.0
    return files.map { f -> bookItem(book, f.uri, start, total, coverUrl).also { start += f.durationSecs } }
}

fun serverBookItems(book: Book, tracks: List<ServerTrack>, coverUrl: String?): List<MediaItem> {
    val total = tracks.last().let { it.startSecs + it.durationSecs }
    return tracks.map { bookItem(book, it.url, it.startSecs, total, coverUrl) }
}

/** The feed can be wrong about the length, so the player finds out by itself. */
fun episodeItem(book: Book, episode: Episode, downloaded: String?): MediaItem = bookItem(book, downloaded ?: episode.audio, 0.0, 0.0, episode.picture)

/** The same for each file of the book, and the same as in [CarLibrary], so that cars can mark what's playing. */
fun bookMediaId(bookId: Long) = "book:$bookId"

private fun bookItem(book: Book, uri: String, startSecs: Double, totalSecs: Double, coverUrl: String?) = MediaItem.Builder()
    .setUri(uri)
    .setMediaId(bookMediaId(book.id))
    .setMediaMetadata(
        MediaMetadata.Builder()
            .setTitle(book.title)
            .setArtist(book.author)
            .setArtworkUri(coverUrl?.let(Uri::parse))
            .setExtras(
                Bundle().apply {
                    putLong(BOOK_ID, book.id)
                    putDouble(START_SECS, startSecs)
                    putDouble(TOTAL_SECS, totalSecs)
                },
            )
            .build(),
    )
    .build()

val MediaItem.bookId: Long? get() = mediaMetadata.extras?.takeIf { it.containsKey(BOOK_ID) }?.getLong(BOOK_ID)
val MediaItem.startSecs: Double get() = mediaMetadata.extras?.getDouble(START_SECS) ?: 0.0

/** Exactly on the start, rounding can land in the chapter before. */
const val CHAPTER_LEAD_SECS = 0.01

/** Where the next chapter plays from, or null in the last one. */
fun nextChapterFrom(chapters: List<Chapter>, at: Double): Double? =
    chapterAt(chapters, at)?.let { chapters.getOrNull(it.toInt() + 1) }?.let { it.start + CHAPTER_LEAD_SECS }

/** The start of the chapter, or of the one before when it has only just started. */
fun previousChapterFrom(chapters: List<Chapter>, at: Double): Double? {
    val i = chapterAt(chapters, at)?.toInt() ?: return null
    val target = if (at - chapters[i].start > 3 || i == 0) chapters[i] else chapters[i - 1]
    return target.start + CHAPTER_LEAD_SECS
}

/** Position in the whole book. */
val Player.bookPositionSecs: Double
    get() = if (playbackState == Player.STATE_ENDED) bookDurationSecs else (currentMediaItem?.startSecs ?: 0.0) + currentPosition / 1000.0

/** Length of the whole book, or 0 while it isn't known yet. */
val Player.bookDurationSecs: Double
    get() = currentMediaItem?.mediaMetadata?.extras?.getDouble(TOTAL_SECS)?.takeIf { it > 0 }
        ?: duration.takeIf { it != C.TIME_UNSET && it > 0 }?.div(1000.0) ?: 0.0

fun Player.seekToBookPosition(secs: Double) {
    val target = secs.coerceAtLeast(0.0)
    val index = (mediaItemCount - 1 downTo 0).firstOrNull { getMediaItemAt(it).startSecs <= target } ?: return
    seekTo(index, ((target - getMediaItemAt(index).startSecs) * 1000).toLong())
}
