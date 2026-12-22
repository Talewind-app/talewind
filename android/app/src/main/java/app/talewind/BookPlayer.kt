package app.talewind

import androidx.annotation.OptIn
import androidx.media3.common.ForwardingPlayer
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi

/**
 * The player as the lock screen, headphones and cars see it. Skipping uses the person's own intervals
 * and works in whole-book time; "next" and "previous" skip too, because losing your place to a
 * headphone button is worse in a book than in music.
 */
@OptIn(UnstableApi::class)
class BookPlayer(private val player: Player, private val settings: Settings) : ForwardingPlayer(player) {
    override fun getSeekBackIncrement() = settings.now.skipBackSecs * 1000L
    override fun getSeekForwardIncrement() = settings.now.skipForwardSecs * 1000L
    override fun seekBack() = player.skipBy(-settings.now.skipBackSecs)
    override fun seekForward() = player.skipBy(settings.now.skipForwardSecs)
    override fun seekToNext() = seekForward()
    override fun seekToNextMediaItem() = seekForward()
    override fun seekToPrevious() = seekBack()
    override fun seekToPreviousMediaItem() = seekBack()
}

fun Player.skipBy(secs: Int) {
    val end = bookDurationSecs
    val target = bookPositionSecs + secs
    // Past the end is the end, where the book finishes.
    seekToBookPosition(if (end > 0) target.coerceAtMost(end) else target)
}
