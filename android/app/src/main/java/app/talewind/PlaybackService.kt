package app.talewind

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.media.audiofx.LoudnessEnhancer
import android.os.Bundle
import android.os.SystemClock
import android.view.KeyEvent
import androidx.annotation.OptIn
import androidx.core.content.IntentCompat
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSourceBitmapLoader
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.datasource.ResolvingDataSource
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.DefaultAudioSink
import androidx.media3.exoplayer.audio.DefaultAudioTrackBufferSizeProvider
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.session.CacheBitmapLoader
import androidx.media3.session.CommandButton
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaSessionService
import androidx.media3.session.SessionCommand
import androidx.media3.session.SessionError
import androidx.media3.session.SessionResult
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import com.google.common.util.concurrent.MoreExecutors
import kotlinx.coroutines.Job
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import uniffi.talewind_core.BookmarkKind
import uniffi.talewind_core.Chapter
import uniffi.talewind_core.ServerException
import uniffi.talewind_core.SleepTimer
import uniffi.talewind_core.chapterAt
import uniffi.talewind_core.sleepTimerTick
import uniffi.talewind_core.smartRewind
import java.util.concurrent.Executors
import kotlin.math.abs

/**
 * Background playback with lock-screen, notification and Bluetooth controls via Media3.
 *
 * It also owns saving the place in the book, and sending it to the server, because it keeps
 * running after the app's screen is closed.
 */
class PlaybackService : MediaSessionService() {
    private var session: MediaSession? = null
    private lateinit var player: ExoPlayer
    private val scope = MainScope()
    private var pausedAt: Long? = null

    /** True while asking the server for a newer place: saving now would make the old one look newest. */
    private var catchingUp = false
    private var sendingMove: Job? = null
    private lateinit var settings: Settings
    private var chapters: List<Chapter> = emptyList()

    /** Where the end-of-chapter timer stops, in whole-book time. Null until it's worked out. */
    private var sleepAt: Double? = null
    private var boost: LoudnessEnhancer? = null
    private val speechSpeed = SpeechSpeed()

    @OptIn(UnstableApi::class)
    override fun onCreate() {
        super.onCreate()
        settings = talewind.settings
        player = ExoPlayer.Builder(this, SteadySound(this, speechSpeed))
            .setMediaSourceFactory(DefaultMediaSourceFactory(dataSources()))
            .setAudioAttributes(
                AudioAttributes.Builder().setUsage(C.USAGE_MEDIA).setContentType(C.AUDIO_CONTENT_TYPE_SPEECH).build(),
                /* handleAudioFocus = */ true,
            )
            .setHandleAudioBecomingNoisy(true)
            .setWakeMode(C.WAKE_MODE_NETWORK)
            .build()
        player.addListener(PlaceKeeper())
        player.addListener(Playlist())
        player.addListener(object : Player.Listener {
            override fun onEvents(player: Player, events: Player.Events) = paceDownloads()
        })
        attachBoost(player.audioSessionId)
        talewind.unloadBook = ::unload
        talewind.playing = { Playing(player.currentMediaItem?.bookId, player.bookPositionSecs, speechSpeed.realSpeed) }
        session = MediaSession.Builder(this, BookPlayer(player, settings))
            .setCallback(Controls())
            .setBitmapLoader(CacheBitmapLoader(DataSourceBitmapLoader(MoreExecutors.listeningDecorator(Executors.newSingleThreadExecutor()), dataSources())))
            .setCustomLayout(skipButtons(settings.now))
            .apply {
                // Opens the app like its launcher icon does, so there's never a second copy of the screen.
                packageManager.getLaunchIntentForPackage(packageName)?.let {
                    setSessionActivity(PendingIntent.getActivity(this@PlaybackService, 0, it, PendingIntent.FLAG_IMMUTABLE))
                }
            }
            .build()
        scope.launch {
            settings.prefs.collect {
                session?.setCustomLayout(skipButtons(it))
                runCatching { boost?.enabled = it.boostVolume }
                player.skipSilenceEnabled = it.shortenPauses
            }
        }
        scope.launch { sleepLoop() }
        scope.launch {
            while (true) {
                paceDownloads()
                delay(500)
            }
        }
        scope.launch {
            var before: SleepTimer = SleepTimer.Off
            talewind.sleep.collect { now ->
                if (before == SleepTimer.Off && now != SleepTimer.Off) {
                    player.currentMediaItem?.bookId?.let { library.setAutoBookmark(it, player.bookPositionSecs, BookmarkKind.SLEEP) }
                }
                before = now
            }
        }
        scope.launch { talewind.libraryChanges.collect { readChapters() } }
        scope.launch {
            var n = 0
            while (true) {
                delay(SAVE_EVERY_MS)
                if (player.isPlaying) savePlace(send = ++n % SEND_EVERY_SAVES == 0)
            }
        }
    }

    /** Files and http as usual, plus the sign-in and extra headers on requests to the servers and only there. */
    @OptIn(UnstableApi::class)
    private fun dataSources(): DataSource.Factory =
        ResolvingDataSource.Factory(DefaultDataSource.Factory(this, DefaultHttpDataSource.Factory().setUserAgent("Talewind"))) { spec ->
            // Runs on a loading thread for every connection, so a long book outlives its hourly tokens.
            val headers = talewind.servers.headersFor(spec.uri.toString())
            if (headers.isEmpty()) spec else spec.withAdditionalHeaders(headers)
        }

    private fun readChapters() {
        chapters = player.currentMediaItem?.bookId?.let(library::chapters) ?: emptyList()
    }

    /** Skip buttons for the notification and lock screen, showing the person's own intervals. */
    @OptIn(UnstableApi::class)
    private fun skipButtons(prefs: Prefs): List<CommandButton> {
        val back = when (prefs.skipBackSecs) {
            5 -> CommandButton.ICON_SKIP_BACK_5
            10 -> CommandButton.ICON_SKIP_BACK_10
            15 -> CommandButton.ICON_SKIP_BACK_15
            30 -> CommandButton.ICON_SKIP_BACK_30
            else -> CommandButton.ICON_SKIP_BACK
        }
        val forward = when (prefs.skipForwardSecs) {
            5 -> CommandButton.ICON_SKIP_FORWARD_5
            10 -> CommandButton.ICON_SKIP_FORWARD_10
            15 -> CommandButton.ICON_SKIP_FORWARD_15
            30 -> CommandButton.ICON_SKIP_FORWARD_30
            else -> CommandButton.ICON_SKIP_FORWARD
        }
        return listOf(
            CommandButton.Builder(back).setDisplayName("Back ${prefs.skipBackSecs} seconds").setSessionCommand(SKIP_BACK).build(),
            CommandButton.Builder(forward).setDisplayName("Forward ${prefs.skipForwardSecs} seconds").setSessionCommand(SKIP_FORWARD).build(),
        )
    }

    /** Clear at high speeds, and with a second or more of sound ready, so a busy phone doesn't make it stutter. */
    @OptIn(UnstableApi::class)
    private class SteadySound(context: Context, private val speechSpeed: SpeechSpeed) : DefaultRenderersFactory(context) {
        override fun buildAudioSink(context: Context, enableFloatOutput: Boolean, enableAudioTrackPlaybackParams: Boolean): AudioSink =
            DefaultAudioSink.Builder(context)
                .setEnableFloatOutput(enableFloatOutput)
                .setEnableAudioTrackPlaybackParams(enableAudioTrackPlaybackParams)
                .setAudioProcessorChain(speechSpeed)
                .setAudioTrackBufferSizeProvider(
                    DefaultAudioTrackBufferSizeProvider.Builder().setMinPcmBufferDurationUs(1_000_000).setMaxPcmBufferDurationUs(2_000_000).build(),
                )
                .build()
    }

    @OptIn(UnstableApi::class)
    private inner class Controls : MediaSession.Callback {
        override fun onConnect(session: MediaSession, controller: MediaSession.ControllerInfo): MediaSession.ConnectionResult {
            val commands = MediaSession.ConnectionResult.DEFAULT_SESSION_COMMANDS.buildUpon().add(SKIP_BACK).add(SKIP_FORWARD).build()
            val result = MediaSession.ConnectionResult.AcceptedResultBuilder(session).setAvailableSessionCommands(commands)
            // Without next and previous, the notification puts the skip buttons in their place.
            if (session.isMediaNotificationController(controller)) {
                result.setAvailablePlayerCommands(
                    MediaSession.ConnectionResult.DEFAULT_PLAYER_COMMANDS.buildUpon()
                        .removeAll(
                            Player.COMMAND_SEEK_TO_NEXT, Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM,
                            Player.COMMAND_SEEK_TO_PREVIOUS, Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM,
                        )
                        .build(),
                )
            }
            return result.build()
        }

        override fun onCustomCommand(
            session: MediaSession,
            controller: MediaSession.ControllerInfo,
            customCommand: SessionCommand,
            args: Bundle,
        ): ListenableFuture<SessionResult> {
            when (customCommand) {
                SKIP_BACK -> session.player.seekBack()
                SKIP_FORWARD -> session.player.seekForward()
                else -> return Futures.immediateFuture(SessionResult(SessionError.ERROR_NOT_SUPPORTED))
            }
            return Futures.immediateFuture(SessionResult(SessionResult.RESULT_SUCCESS))
        }

        /** Next and previous on headphones and in cars, which the session would refuse in a one-file book. */
        override fun onMediaButtonEvent(session: MediaSession, controllerInfo: MediaSession.ControllerInfo, intent: Intent): Boolean {
            val key = IntentCompat.getParcelableExtra(intent, Intent.EXTRA_KEY_EVENT, KeyEvent::class.java) ?: return false
            // Media3 stops the player when its notification is dismissed, and a busy phone can drop it by itself.
            // Only the notification's own buttons carry the session's address: a headset's stop still stops.
            if (key.keyCode == KeyEvent.KEYCODE_MEDIA_STOP && intent.data != null && player.playWhenReady) {
                if (key.action == KeyEvent.ACTION_DOWN) scope.launch { showControlsAgain() }
                return true
            }
            val skip = when (key.keyCode) {
                KeyEvent.KEYCODE_MEDIA_NEXT -> session.player::seekForward
                KeyEvent.KEYCODE_MEDIA_PREVIOUS -> session.player::seekBack
                else -> return false
            }
            if (key.action == KeyEvent.ACTION_DOWN && key.repeatCount == 0) skip()
            return true
        }
    }

    /** Follows the book in the player: its chapters, smart rewind, the sleep timer and what plays after it. */
    private inner class Playlist : Player.Listener {
        private var bookId: Long? = null

        override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
            if (mediaItem?.bookId == bookId) return
            bookId = mediaItem?.bookId
            pausedAt = null // The pause was in the other book.
            sleepAt = null
            readChapters()
        }

        override fun onPositionDiscontinuity(old: Player.PositionInfo, new: Player.PositionInfo, reason: Int) {
            if (reason != Player.DISCONTINUITY_REASON_AUTO_TRANSITION) sleepAt = null
        }

        override fun onPlaybackStateChanged(state: Int) {
            if (state != Player.STATE_ENDED) return
            savePlace(send = true)
            talewind.libraryChanged()
            val sleeping = talewind.sleep.value == SleepTimer.EndOfChapter
            if (sleeping) talewind.sleep.value = SleepTimer.Off
            // The book is over, but the player would start by itself on whatever is loaded next.
            if (sleeping || !settings.now.autoplay) player.pause() else playNext()
        }

        override fun onAudioSessionIdChanged(audioSessionId: Int) = attachBoost(audioSessionId)
    }

    private fun attachBoost(audioSessionId: Int) {
        boost?.release()
        // Some phones don't have the effect.
        boost = runCatching {
            LoudnessEnhancer(audioSessionId).apply {
                setTargetGain(BOOST_MILLIBELS)
                enabled = settings.now.boostVolume
            }
        }.getOrNull()
    }

    private suspend fun showControlsAgain() {
        delay(1000)
        session?.takeIf { player.playWhenReady }?.let { onUpdateNotification(it, true) }
    }

    /** Playing comes before downloading, for the connection and for the phone's processor. */
    private fun paceDownloads() {
        val scheme = player.currentMediaItem?.localConfiguration?.uri?.scheme
        val streams = scheme == "http" || scheme == "https"
        val waiting = player.playbackState == Player.STATE_BUFFERING || player.totalBufferedDuration < ENOUGH_BUFFERED_MS
        talewind.downloads.pace.value = when {
            !player.playWhenReady || player.playbackState == Player.STATE_IDLE || player.playbackState == Player.STATE_ENDED -> DownloadPace.FULL
            streams && waiting -> DownloadPace.HOLD
            else -> DownloadPace.GENTLE
        }
    }

    /** Takes a book out of the player, keeping its place, before the library changes or removes it. */
    private fun unload(bookId: Long) {
        if (player.currentMediaItem?.bookId != bookId) return
        player.stop()
        player.clearMediaItems()
    }

    private fun playNext() {
        val finished = player.currentMediaItem?.bookId ?: return
        val folder = library.book(finished)?.folderId
        val next = library.nextBook(finished, settings.now.sortIn(folder), settings.now.autoplayFinished) ?: return player.pause()
        scope.launch {
            val loaded = try {
                talewind.loader.load(next.id)
            } catch (e: ServerException) {
                null
            } catch (e: NotReady) {
                null
            }
            // The person may have picked something else, or pressed pause, while it loaded.
            val waiting = player.playbackState == Player.STATE_ENDED && player.playWhenReady && player.currentMediaItem?.bookId == finished
            if (!waiting) return@launch
            if (loaded == null) player.pause() else player.open(loaded)
            talewind.libraryChanged()
        }
    }

    /** Counts the sleep timer down while something plays, fading out over the last seconds. */
    private suspend fun sleepLoop() {
        while (true) {
            var wait = 1000L
            if (talewind.sleep.value == SleepTimer.EndOfChapter && player.isPlaying) {
                val at = sleepAt ?: chapterEnd().also { sleepAt = it }
                // Shortened pauses go by several times faster than the rest, and chapters often end in one.
                wait = ((at - player.bookPositionSecs) / (player.playbackParameters.speed * 5) * 1000).toLong().coerceIn(20, 500)
            }
            delay(wait)
            val timer = talewind.sleep.value
            if (timer != SleepTimer.EndOfChapter) sleepAt = null
            var volume = 1f
            if (player.isPlaying) {
                if (timer is SleepTimer.Countdown) {
                    val tick = sleepTimerTick(timer)
                    talewind.sleep.value = tick.state
                    val left = (tick.state as? SleepTimer.Countdown)?.remainingSecs?.toInt()
                    if (tick.shouldPause) player.pause() else if (left != null && left <= FADE_SECS) volume = left / (FADE_SECS + 1f)
                }
                val at = sleepAt
                if (timer == SleepTimer.EndOfChapter && at != null && player.bookPositionSecs >= at - 0.05) {
                    talewind.sleep.value = SleepTimer.Off
                    player.pause()
                    // Just inside the next chapter, so that's where the book opens again.
                    player.seekToBookPosition(at + 0.01)
                }
            }
            if (player.volume != volume) player.volume = volume
        }
    }

    /** The end of the chapter playing now. The last one ends with the book, which stops by itself. */
    private fun chapterEnd(): Double {
        val i = chapterAt(chapters, player.bookPositionSecs)?.toInt() ?: return Double.MAX_VALUE
        return chapters.getOrNull(i + 1)?.start ?: Double.MAX_VALUE
    }

    private fun restartSleepTimer() {
        if (!settings.now.autoSleep) return
        when (val last = settings.now.lastSleep) {
            0 -> {}
            Prefs.END_OF_CHAPTER -> talewind.sleep.value = SleepTimer.EndOfChapter
            else -> talewind.sleep.value = SleepTimer.Countdown((last * 60).toUInt())
        }
    }

    /** Steps back a little after a pause, further after a longer one. */
    private fun rewindAfterPause(pausedMs: Long) {
        val at = player.bookPositionSecs
        val chapterStart = chapterAt(chapters, at)?.let { chapters[it.toInt()].start } ?: 0.0
        val rewind = smartRewind(at, chapterStart, pausedMs / 1000.0, settings.now.smartRewindSecs.toDouble())
        if (rewind > 0) player.seekToBookPosition(at - rewind)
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
            if (reason == Player.PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST) restartSleepTimer()
            if (paused > 0 && player.playbackState != Player.STATE_ENDED) rewindAfterPause(paused)
            if (paused > STALE_AFTER_MS) catchUp()
        }

        override fun onPositionDiscontinuity(old: Player.PositionInfo, new: Player.PositionInfo, reason: Int) {
            val item = old.mediaItem ?: return
            val bookId = item.bookId ?: return
            // Another book took over: keep the place in the one that was playing.
            if (bookId != new.mediaItem?.bookId && !catchingUp && old.positionMs > 0) {
                store(bookId, item.startSecs + old.positionMs / 1000.0, 0.0, send = true)
            } else if (reason == Player.DISCONTINUITY_REASON_SEEK && !player.playWhenReady) {
                keepPausedMove(bookId)
            }
        }
    }

    /** Moving while paused has no later save to rely on. It's sent once the person has stopped moving. */
    private fun keepPausedMove(bookId: Long) {
        val saved = library.book(bookId)?.positionSecs ?: return
        // A place that just came from the server is saved already, and mustn't count as a newer play here.
        if (abs(player.bookPositionSecs - saved) < 1) return
        savePlace(send = false)
        sendingMove?.cancel()
        sendingMove = scope.launch {
            delay(SEND_MOVE_AFTER_MS)
            if (!player.playWhenReady && player.currentMediaItem?.bookId == bookId) savePlace(send = true)
        }
    }

    /** After a longer pause the book may have been played on another device: go to that place. */
    private fun catchUp() {
        val bookId = player.currentMediaItem?.bookId ?: return
        val before = library.book(bookId) ?: return
        if (talewind.servers.clientFor(before) == null) return
        catchingUp = true
        scope.launch {
            val now = try {
                talewind.loader.settled(before)
            } finally {
                catchingUp = false
            }
            if (player.currentMediaItem?.bookId != bookId) return@launch
            val moved = now != null && !now.finished && abs(now.positionSecs - before.positionSecs) > 2
            if (moved) player.seekToBookPosition(now.positionSecs)
            // From here on this play is the latest, even if the server's answer still comes.
            else savePlace(send = !player.playWhenReady)
        }
    }

    private fun savePlace(send: Boolean) {
        val bookId = player.currentMediaItem?.bookId ?: return
        if (!catchingUp) store(bookId, player.bookPositionSecs, player.bookDurationSecs, send)
    }

    private fun store(bookId: Long, secs: Double, durationSecs: Double, send: Boolean) {
        library.savePosition(bookId, secs, durationSecs, System.currentTimeMillis() / 1000)
        if (!send) return
        val lib = library
        val client = lib.book(bookId)?.let(talewind.servers::clientFor) ?: return
        talewind.backgroundScope.launch {
            // Unsent progress stays marked in the library and goes out with the next send or sync.
            runCatching { client.pushProgress(lib, bookId) }
            talewind.libraryChanged()
        }
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo) = session

    override fun onDestroy() {
        if (player.isPlaying) savePlace(send = true)
        scope.cancel()
        talewind.sleep.value = SleepTimer.Off
        talewind.unloadBook = null
        talewind.playing = null
        talewind.downloads.pace.value = DownloadPace.FULL
        boost?.release()
        session?.release()
        session = null
        player.release()
        super.onDestroy()
    }

    private companion object {
        const val SAVE_EVERY_MS = 10_000L
        const val SEND_EVERY_SAVES = 3
        const val ENOUGH_BUFFERED_MS = 20_000L
        const val SEND_MOVE_AFTER_MS = 1_500L
        const val STALE_AFTER_MS = 30_000L
        const val FADE_SECS = 5
        const val BOOST_MILLIBELS = 600 // Twice the volume.
        val SKIP_BACK = SessionCommand("app.talewind.SKIP_BACK", Bundle.EMPTY)
        val SKIP_FORWARD = SessionCommand("app.talewind.SKIP_FORWARD", Bundle.EMPTY)
    }
}
