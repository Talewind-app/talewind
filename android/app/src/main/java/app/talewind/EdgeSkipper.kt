package app.talewind

import android.os.Looper
import androidx.annotation.OptIn
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.media3.common.C
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.PlayerMessage
import uniffi.talewind_core.BookLibrary
import uniffi.talewind_core.Skips
import uniffi.talewind_core.Span
import uniffi.talewind_core.spanToPlay

/**
 * Jumps over the start and end of each file of a book, for books where the person asked for it. Only when
 * playing gets there: whoever moves into one of these parts hears it.
 */
@OptIn(UnstableApi::class)
class EdgeSkipper(private val player: ExoPlayer, private val library: BookLibrary) : Player.Listener {
    private var skips = Skips(0u, 0u)
    private var bookId: Long? = null
    private var atEnd: PlayerMessage? = null
    private var arrangedFor: Pair<Int, Span>? = null

    /** The file and place in it that the last jump went to. */
    private var jumped: Pair<Int, Long>? = null

    /** Whether the player got to this place by a jump made here. That's playing on, and not a move by the person. */
    fun ledTo(place: Player.PositionInfo) = jumped == place.mediaItemIndex to place.positionMs

    fun libraryChanged() {
        val now = bookId?.let(library::skips) ?: Skips(0u, 0u)
        if (now == skips) return
        skips = now
        arrange()
    }

    /** What plays of the current file. Null when nothing is skipped or its length isn't known yet. */
    private fun span(): Span? {
        if (skips.startSecs == 0u && skips.endSecs == 0u) return null
        val length = player.duration.takeIf { it != C.TIME_UNSET && it > 0 } ?: return null
        return spanToPlay(length / 1000.0, skips)
    }

    /** The earliest place to step back to from `at`, both in whole-book time. */
    fun earliest(at: Double): Double {
        val from = (player.currentMediaItem?.startSecs ?: 0.0) + (span()?.fromSecs ?: return 0.0)
        return if (at >= from) from else 0.0
    }

    /** How many of the seconds until `at`, in whole-book time, are the skipped end of the current file. */
    fun leftOutBefore(at: Double): Double {
        val span = span() ?: return 0.0
        val start = player.currentMediaItem?.startSecs ?: 0.0
        return (minOf(at, start + player.duration / 1000.0) - maxOf(player.bookPositionSecs, start + span.toSecs)).coerceAtLeast(0.0)
    }

    override fun onEvents(p: Player, events: Player.Events) {
        if (player.currentMediaItem?.bookId != bookId) {
            bookId = player.currentMediaItem?.bookId
            skips = bookId?.let(library::skips) ?: Skips(0u, 0u)
        }
        arrange()
        val from = span()?.fromSecs ?: return
        if (from > 0 && player.playWhenReady && player.playbackState != Player.STATE_ENDED && player.currentPosition < START_MS) jump(player.currentMediaItemIndex, from)
    }

    private fun arrange() {
        val index = player.currentMediaItemIndex
        val wanted = span()?.let { index to it }
        if (wanted == arrangedFor) return
        arrangedFor = wanted
        atEnd?.cancel()
        atEnd = null
        val span = wanted?.second ?: return
        // Going on just before the end keeps the next file's start from being heard for a moment.
        val to = if (skips.endSecs > 0u) span.toSecs else span.toSecs - 0.1
        if (skips.endSecs == 0u && !player.hasNextMediaItem()) return
        atEnd = player.createMessage { _, _ -> if (player.currentMediaItemIndex == index && player.isPlaying) pastEnd() }
            .setLooper(Looper.getMainLooper())
            .setPosition(index, (to * 1000).toLong())
            .setDeleteAfterDelivery(false)
            .send()
    }

    private fun pastEnd() {
        val next = player.currentMediaItemIndex + 1
        // The next file's own start is left out once its length is known.
        if (next < player.mediaItemCount) jump(next, 0.0) else jump(next - 1, player.duration / 1000.0)
    }

    private fun jump(index: Int, secs: Double) {
        val ms = (secs * 1000).toLong()
        jumped = index to ms
        player.seekTo(index, ms)
    }

    private companion object {
        /** Closer to the start than this counts as playing from the start. */
        const val START_MS = 1000L
    }
}

/** How much to skip at the start and end of every file of these books. */
@Composable
fun SkipDialog(books: List<Long>, onDone: () -> Unit) {
    val app = LocalContext.current.talewind
    val before = remember { app.library.skips(books.first()) }
    var start by remember { mutableStateOf(before.startSecs.toString()) }
    var end by remember { mutableStateOf(before.endSecs.toString()) }

    @Composable
    fun Seconds(label: String, value: String, onChange: (String) -> Unit) = OutlinedTextField(
        value, { t -> onChange(t.filter(Char::isDigit).take(3)) },
        label = { Text(label) }, singleLine = true, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
    )
    AlertDialog(
        onDismissRequest = onDone,
        title = { Text("Skip the start and end") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("For books where every file starts or ends with the same music or words. Short files play whole.")
                Seconds("Seconds at the start", start) { start = it }
                Seconds("Seconds at the end", end) { end = it }
            }
        },
        confirmButton = {
            TextButton(onClick = {
                app.library.setSkips(books, Skips(start.toUIntOrNull() ?: 0u, end.toUIntOrNull() ?: 0u))
                app.libraryChanged()
                onDone()
            }) { Text("Save") }
        },
        dismissButton = { TextButton(onClick = onDone) { Text("Cancel") } },
    )
}
