package app.talewind

import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player

/** Notes what the player does, for bug reports. */
class PlayerLog(private val player: Player) : Player.Listener {
    private fun note(what: String) = AppLog.i("Player: $what, book ${player.currentMediaItem?.bookId} at ${player.bookPositionSecs.toInt()} s")

    override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) = note("file ${player.currentMediaItemIndex + 1} of ${player.mediaItemCount}")

    override fun onPlaybackStateChanged(playbackState: Int) = note(
        when (playbackState) {
            Player.STATE_BUFFERING -> "waiting for sound"
            Player.STATE_READY -> "ready"
            Player.STATE_ENDED -> "at the end"
            else -> "empty or stopped"
        },
    )

    override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) = note(if (playWhenReady) "play, reason $reason" else "pause, reason $reason")

    override fun onPlayerError(error: PlaybackException) = AppLog.w("Player: ${error.errorCodeName}, book ${player.currentMediaItem?.bookId}", error)
}
