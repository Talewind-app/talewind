package app.talewind

import android.os.SystemClock
import androidx.annotation.OptIn
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.datasource.ResolvingDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaSessionService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import uniffi.talewind_core.AbsException
import java.io.IOException
import kotlin.math.abs

/**
 * Background playback with lock-screen, notification and Bluetooth controls via Media3.
 *
 * It also owns saving the place in the book, and sending it to Audiobookshelf, because it keeps
 * running after the app's screen is closed.
 */
class PlaybackService : MediaSessionService() {
    private var session: MediaSession? = null
    private lateinit var player: ExoPlayer
    private val scope = MainScope()
    private var pausedAt: Long? = null

    /** True while asking the server for a newer place: saving now would make the old one look newest. */
    private var catchingUp = false

    @OptIn(UnstableApi::class)
    override fun onCreate() {
        super.onCreate()
        player = ExoPlayer.Builder(this)
            .setMediaSourceFactory(DefaultMediaSourceFactory(dataSources()))
            .setAudioAttributes(
                AudioAttributes.Builder().setUsage(C.USAGE_MEDIA).setContentType(C.AUDIO_CONTENT_TYPE_SPEECH).build(),
                /* handleAudioFocus = */ true,
            )
            .setHandleAudioBecomingNoisy(true)
            .setWakeMode(C.WAKE_MODE_NETWORK)
            .setSeekBackIncrementMs(30_000)
            .setSeekForwardIncrementMs(30_000)
            .build()
        player.addListener(PlaceKeeper())
        session = MediaSession.Builder(this, player).build()
        scope.launch {
            var n = 0
            while (true) {
                delay(SAVE_EVERY_MS)
                if (player.isPlaying) savePlace(send = ++n % SEND_EVERY_SAVES == 0)
            }
        }
    }

    /** Files and http as usual, plus the sign-in token on requests to the Audiobookshelf server and only there. */
    @OptIn(UnstableApi::class)
    private fun dataSources(): DataSource.Factory =
        ResolvingDataSource.Factory(DefaultDataSource.Factory(this, DefaultHttpDataSource.Factory().setUserAgent("Talewind"))) { spec ->
            val client = talewind.absAccount.client.value
            if (client == null || !client.ownsUrl(spec.uri.toString())) return@Factory spec
            // Runs on a loading thread for every connection, so a long book outlives its hourly tokens.
            val token = try {
                client.accessToken()
            } catch (e: AbsException) {
                throw IOException(e.message, e)
            }
            spec.withAdditionalHeaders(mapOf("Authorization" to "Bearer $token"))
        }

    private inner class PlaceKeeper : Player.Listener {
        override fun onIsPlayingChanged(isPlaying: Boolean) {
            if (!isPlaying) savePlace(send = true)
        }

        override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
            if (!playWhenReady) {
                pausedAt = SystemClock.elapsedRealtime()
                return
            }
            val paused = pausedAt?.let { SystemClock.elapsedRealtime() - it } ?: 0
            pausedAt = null
            if (paused > STALE_AFTER_MS) catchUp()
        }

        override fun onPositionDiscontinuity(old: Player.PositionInfo, new: Player.PositionInfo, reason: Int) {
            val item = old.mediaItem ?: return
            val bookId = item.bookId ?: return
            // Another book took over: keep the place in the one that was playing.
            if (bookId != new.mediaItem?.bookId && !catchingUp && old.positionMs > 0) {
                store(bookId, item.startSecs + old.positionMs / 1000.0, 0.0, send = true)
            }
        }
    }

    /** After a longer pause the book may have been played on another device: go to that place. */
    private fun catchUp() {
        val client = talewind.absAccount.client.value ?: return
        val bookId = player.currentMediaItem?.bookId ?: return
        val before = library.book(bookId)?.takeIf { it.remoteItem != null } ?: return
        catchingUp = true
        scope.launch {
            val now = try {
                withContext(Dispatchers.IO) { client.syncBook(library, bookId) }
            } catch (e: AbsException) {
                null
            } finally {
                catchingUp = false
            }
            if (now == null || now.finished || player.currentMediaItem?.bookId != bookId) return@launch
            if (abs(now.positionSecs - before.positionSecs) > 2) player.seekToBookPosition(now.positionSecs)
        }
    }

    private fun savePlace(send: Boolean) {
        val bookId = player.currentMediaItem?.bookId ?: return
        if (!catchingUp) store(bookId, player.bookPositionSecs, player.bookDurationSecs, send)
    }

    private fun store(bookId: Long, secs: Double, durationSecs: Double, send: Boolean) {
        library.savePosition(bookId, secs, durationSecs, System.currentTimeMillis() / 1000)
        val client = talewind.absAccount.client.value
        if (!send || client == null) return
        val lib = library
        talewind.backgroundScope.launch {
            // Unsent progress stays marked in the library and goes out with the next send or sync.
            runCatching { client.pushProgress(lib, bookId) }
        }
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo) = session

    override fun onDestroy() {
        if (player.isPlaying) savePlace(send = true)
        scope.cancel()
        session?.release()
        session = null
        player.release()
        super.onDestroy()
    }

    private companion object {
        const val SAVE_EVERY_MS = 10_000L
        const val SEND_EVERY_SAVES = 3
        const val STALE_AFTER_MS = 30_000L
    }
}
