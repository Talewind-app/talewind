package app.talewind

import android.net.Uri
import android.os.Bundle
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.Player
import uniffi.talewind_core.AbsTrack
import uniffi.talewind_core.Book

/**
 * A book in the player is a playlist with one entry per audio file. Each entry carries its book and
 * where it starts, so the service and the screens can both work in whole-book time.
 */
private const val BOOK_ID = "book_id"
private const val START_SECS = "start_secs"
private const val TOTAL_SECS = "total_secs"

fun localBookItems(book: Book): List<MediaItem> = listOf(bookItem(book, book.uri, 0.0, 0.0, null))

fun serverBookItems(book: Book, tracks: List<AbsTrack>, coverUrl: String): List<MediaItem> {
    val total = tracks.last().let { it.startSecs + it.durationSecs }
    return tracks.map { bookItem(book, it.url, it.startSecs, total, coverUrl) }
}

private fun bookItem(book: Book, uri: String, startSecs: Double, totalSecs: Double, coverUrl: String?) = MediaItem.Builder()
    .setUri(uri)
    .setMediaId("${book.id}:$startSecs")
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
