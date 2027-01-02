package app.talewind

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.media.audiofx.LoudnessEnhancer
import android.os.Bundle
import android.os.PowerManager
import android.os.SystemClock
import android.provider.MediaStore
import android.view.KeyEvent
import androidx.annotation.OptIn
import androidx.core.content.IntentCompat
import androidx.core.os.bundleOf
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.common.util.Util
import androidx.media3.datasource.DataSourceBitmapLoader
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.DefaultAudioSink
import androidx.media3.exoplayer.audio.DefaultAudioTrackBufferSizeProvider
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.session.CacheBitmapLoader
import androidx.media3.session.CommandButton
import androidx.media3.session.LibraryResult
import androidx.media3.session.MediaConstants
import androidx.media3.session.MediaLibraryService
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaSession.MediaItemsWithStartPosition
import androidx.media3.session.SessionCommand
import androidx.media3.session.SessionError
import androidx.media3.session.SessionResult
import com.google.common.collect.ImmutableList
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import com.google.common.util.concurrent.MoreExecutors
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.guava.future
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import uniffi.talewind_core.Book
import uniffi.talewind_core.BookmarkKind
import uniffi.talewind_core.LibraryException
import uniffi.talewind_core.Chapter
import uniffi.talewind_core.ServerException
import uniffi.talewind_core.SleepTimer
import uniffi.talewind_core.chapterAt
import uniffi.talewind_core.smartRewind
import java.util.concurrent.Executors
import java.util.concurrent.Future
import kotlin.math.abs

/**
 * Background playback with lock-screen, notification and Bluetooth controls via Media3.
 *
 * It also owns saving the place in the book, and sending it to the server, because it keeps
 * running after the app's screen is closed.
 */
class PlaybackService : MediaLibraryService() {
    private var session: MediaLibrarySession? = null
    private val car by lazy { CarLibrary(talewind) }
    private val startNotice = StartNotice(this)
    private lateinit var player: ExoPlayer
    private val scope = MainScope()
    private var pausedAt: Long? = null

    /** True while asking the server for a newer place: saving now would make the old one look newest. */
    private var catchingUp = false
    private var sendingMove: Job? = null
    private lateinit var settings: Settings
    private var chapters: List<Chapter> = emptyList()
    private lateinit var sleep: SleepKeeper
    private lateinit var edges: EdgeSkipper
    private lateinit var calls: CallPauser

    /** The sleep timer just stopped the book, and a shake may start it again: Android mustn't put the service aside. */
    private var awaitingShake = false
    private var boost: LoudnessEnhancer? = null
    private val speechSpeed = SpeechSpeed()

    /** A book on its way to the player, for a car or headphones. A newer choice calls it off. */
    private var choosing: Future<*>? = null
    private var shownButtons: List<Any?> = emptyList()
    private var justBookmarked = false

    @OptIn(UnstableApi::class)
    override fun onCreate() {
        super.onCreate()
        settings = talewind.settings
        player = ExoPlayer.Builder(this, SteadySound(this, speechSpeed))
            .setMediaSourceFactory(DefaultMediaSourceFactory(bookDataSources(this)))
            .setAudioAttributes(SOUND, /* handleAudioFocus = */ !settings.now.playAlong)
            .setHandleAudioBecomingNoisy(true)
            .setWakeMode(C.WAKE_MODE_NETWORK)
            .build()
        edges = EdgeSkipper(player, library)
        sleep = SleepKeeper(this, player, scope, realSpeed = { speechSpeed.realSpeed ?: player.playbackParameters.speed }, leftOutBefore = edges::leftOutBefore) { listening ->
            awaitingShake = listening
            session?.let { onUpdateNotification(it, player.playWhenReady) }
        }
        player.addListener(PlaceKeeper())
        player.addListener(HistoryKeeper())
        player.addListener(Playlist())
        player.addListener(PlayerLog(player))
        player.addListener(edges)
        player.addListener(object : Player.Listener {
            override fun onEvents(player: Player, events: Player.Events) {
                paceDownloads()
                talewind.widgets.refresh()
                talewind.watch.refresh()
            }
            override fun onPlaybackParametersChanged(parameters: PlaybackParameters) = showButtons()
        })
        attachBoost(player.audioSessionId)
        calls = CallPauser(this, player)
        talewind.unloadBook = ::unload
        talewind.playing = ::playing
        talewind.widgetPressed = ::widgetPressed
        session = MediaLibrarySession.Builder(this, BookPlayer(player, settings), Controls())
            .setBitmapLoader(CacheBitmapLoader(DataSourceBitmapLoader(MoreExecutors.listeningDecorator(Executors.newSingleThreadExecutor()), bookDataSources(this))))
            .setCustomLayout(buttons())
            .apply {
                // Opens the app like its launcher icon does, so there's never a second copy of the screen.
                packageManager.getLaunchIntentForPackage(packageName)?.let {
                    setSessionActivity(PendingIntent.getActivity(this@PlaybackService, 0, it, PendingIntent.FLAG_IMMUTABLE))
                }
            }
            .build()
        scope.launch {
            settings.prefs.combine(talewind.supporter) { p, supporter -> p.copy(shortenSilences = p.shortenSilences && supporter) }.collect {
                showButtons()
                runCatching { boost?.enabled = it.boostVolume }
                player.setAudioAttributes(SOUND, !it.playAlong)
                val changed = speechSpeed.shortenPauses != it.shortenPauses || speechSpeed.shortenSilences != it.shortenSilences
                speechSpeed.shortenPauses = it.shortenPauses
                speechSpeed.shortenSilences = it.shortenSilences
                val shorten = it.shortenPauses || it.shortenSilences
                // The player only passes on a switch that moves.
                if (changed && player.skipSilenceEnabled == shorten) player.skipSilenceEnabled = !shorten
                player.skipSilenceEnabled = shorten
            }
        }
        scope.launch {
            while (true) {
                paceDownloads()
                calls.look(settings.now.playAlong)
                delay(500)
            }
        }
        scope.launch { talewind.libraryChanges.collect { readChapters(); edges.libraryChanged() } }
        scope.launch {
            var n = 0
            var chapter: UInt? = null
            while (true) {
                delay(SAVE_EVERY_MS)
                if (player.isPlaying) {
                    savePlace(send = ++n % SEND_EVERY_SAVES == 0)
                    noteListening(fresh = false)
                }
                if (player.isPlaying) talewind.widgets.refresh()
                if (player.isPlaying) talewind.watch.refresh()
                val now = chapterAt(chapters, player.bookPositionSecs)
                if (now != chapter) {
                    chapter = now
                    changedInCar(CarLibrary.CHAPTERS)
                }
            }
        }
    }

    private fun readChapters() {
        chapters = player.currentMediaItem?.bookId?.let(library::chapters) ?: emptyList()
        sleep.chapters = chapters
        showButtons()
    }

    private fun playing() = Playing(player.currentMediaItem?.bookId, player.bookPositionSecs, speechSpeed.realSpeed, isGoing)

    /** Playing or about to: what a pause button is for. */
    private val isGoing get() = player.playWhenReady && player.playbackState in listOf(Player.STATE_READY, Player.STATE_BUFFERING)

    private fun widgetPressed(button: WidgetButton): Boolean {
        if (player.mediaItemCount == 0) return false
        when (button) {
            WidgetButton.Back -> session?.player?.seekBack()
            WidgetButton.Forward -> session?.player?.seekForward()
            WidgetButton.Play -> Util.handlePlayPauseButtonAction(player)
        }
        return true
    }

    /** Lists that a car has open are read again. */
    private fun changedInCar(vararg lists: String) = lists.forEach { session?.notifyChildrenChanged(it, Int.MAX_VALUE, null) }

    private fun showButtons() {
        val now = listOf(settings.now.skipBackSecs, settings.now.skipForwardSecs, player.playbackParameters.speed, justBookmarked, chapters.size > 1)
        if (now == shownButtons) return
        shownButtons = now
        session?.setCustomLayout(buttons())
    }

    /** For the notification, the lock screen and cars. What doesn't fit is left out from the end, or goes in a car's "more" menu. */
    @OptIn(UnstableApi::class)
    private fun buttons(): List<CommandButton> {
        val speed = player.playbackParameters.speed
        val speedIcon = when (speed) {
            1f -> CommandButton.ICON_PLAYBACK_SPEED_1_0
            1.2f -> CommandButton.ICON_PLAYBACK_SPEED_1_2
            1.5f -> CommandButton.ICON_PLAYBACK_SPEED_1_5
            1.8f -> CommandButton.ICON_PLAYBACK_SPEED_1_8
            2f -> CommandButton.ICON_PLAYBACK_SPEED_2_0
            else -> CommandButton.ICON_PLAYBACK_SPEED
        }
        fun button(icon: Int, name: String, command: SessionCommand) = CommandButton.Builder(icon).setDisplayName(name).setSessionCommand(command).build()
        return skipButtons(settings.now) + listOfNotNull(
            button(speedIcon, "Speed ${speedText(speed)}", SPEED),
            if (justBookmarked) button(CommandButton.ICON_BOOKMARK_FILLED, "Bookmarked", BOOKMARK)
            else button(CommandButton.ICON_BOOKMARK_UNFILLED, "Add a bookmark", BOOKMARK),
            button(CommandButton.ICON_PREVIOUS, "Previous chapter", CHAPTER_BACK).takeIf { chapters.size > 1 },
            button(CommandButton.ICON_NEXT, "Next chapter", CHAPTER_FORWARD).takeIf { chapters.size > 1 },
        )
    }

    /** The next speed up, and after the fastest one back to normal. */
    private fun nextSpeed() {
        val now = player.playbackParameters.speed
        val speed = SPEEDS.firstOrNull { it > now + 0.01f && talewind.allowedSpeed(it) == it } ?: 1f
        player.setPlaybackSpeed(speed)
        talewind.saveSpeed(player.currentMediaItem?.bookId, speed)
    }

    private fun addBookmark() {
        val bookId = player.currentMediaItem?.bookId ?: return
        if (!written("a bookmark") { library.addBookmark(bookId, player.bookPositionSecs, null) }) return
        changedInCar(CarLibrary.BOOKMARKS)
        scope.launch {
            justBookmarked = true
            showButtons()
            delay(BOOKMARKED_SHOWN_MS)
            justBookmarked = false
            showButtons()
        }
    }

    private fun jumpToChapter(secs: Double?) {
        val bookId = player.currentMediaItem?.bookId ?: return
        if (secs == null) return
        written("the place before a jump") { library.setAutoBookmark(bookId, player.bookPositionSecs, BookmarkKind.SKIP) }
        player.seekToBookPosition(secs)
    }

    /**
     * Gets a book ready for a car or headphones. When it can't play, whoever asked is told why; there's no
     * screen of ours to say it on.
     */
    private fun choose(find: () -> Wanted?): ListenableFuture<MediaItemsWithStartPosition> {
        choosing?.cancel(true)
        return scope.future {
            try {
                val loaded = getReady(withContext(Dispatchers.IO) { find() } ?: throw CantStart("Couldn't find that book in Talewind."))
                player.setPlaybackSpeed(loaded.speed)
                MediaItemsWithStartPosition(loaded.items, loaded.startIndex, loaded.startMs)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                val why = when (e) {
                    is DownloadNeeded -> "The book is downloading. Play it again once that's done."
                    is ServerException, is NotReady, is CantStart -> e.message
                    else -> null
                } ?: "Couldn't start the book."
                startNotice.failed(why)
                session?.sendError(SessionError(SessionError.ERROR_UNKNOWN, why))
                throw e
            }
        }.also { choosing = it }
    }

    private suspend fun getReady(wanted: Wanted): LoadedBook {
        val inPlayer = player.currentMediaItem?.bookId == wanted.bookId
        // The saved place can be a few seconds old.
        if (inPlayer) savePlace(send = false)
        val book = library.book(wanted.bookId)
        if (inPlayer && wanted.atSecs != null && book != null) {
            written("the place before a jump") { library.setAutoBookmark(book.id, player.bookPositionSecs, BookmarkKind.SKIP) }
            val items = List(player.mediaItemCount, player::getMediaItemAt)
            return LoadedBook(book, items, wanted.atSecs, player.playbackParameters.speed)
        }
        // Not tied to this wait: a server that's away can hold a request for much longer.
        val loading = talewind.backgroundScope.async { runCatching { talewind.loader.load(wanted.bookId) } }
        val result = withTimeoutOrNull(START_WITHIN_MS) { loading.await() } ?: throw CantStart("The server isn't answering.")
        val loaded = result.getOrThrow() ?: throw CantStart("That book isn't in Talewind any more.")
        return wanted.atSecs?.let(loaded::from) ?: loaded
    }

    /** The message is for the person. */
    private class CantStart(message: String) : Exception(message)

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == Intent.ACTION_MEDIA_BUTTON && player.mediaItemCount == 0) startNotice.show()
        return super.onStartCommand(intent, flags, startId)
    }

    @OptIn(UnstableApi::class)
    override fun onUpdateNotification(session: MediaSession, startInForegroundRequired: Boolean) {
        if (startNotice.stays(startInForegroundRequired, player.playbackState == Player.STATE_IDLE)) return
        // Between two books the player is at its end. Out of the foreground, with the screen off, Android wouldn't
        // let the service back in for the next one. What's asked for here can also be a moment behind the player.
        val between = player.playWhenReady && goingOn?.isActive == true
        super.onUpdateNotification(session, startInForegroundRequired || awaitingShake || between || isGoing)
    }

    /** Skip buttons, showing the person's own intervals. */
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
    private inner class Controls : MediaLibrarySession.Callback {
        override fun onConnect(session: MediaSession, controller: MediaSession.ControllerInfo): MediaSession.ConnectionResult {
            val base = if (mayBrowse(controller)) MediaSession.ConnectionResult.DEFAULT_SESSION_AND_LIBRARY_COMMANDS else MediaSession.ConnectionResult.DEFAULT_SESSION_COMMANDS
            val commands = base.buildUpon().apply { COMMANDS.forEach(::add) }.build()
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
                SPEED -> nextSpeed()
                BOOKMARK -> addBookmark()
                CHAPTER_BACK -> jumpToChapter(previousChapterFrom(chapters, player.bookPositionSecs))
                CHAPTER_FORWARD -> jumpToChapter(nextChapterFrom(chapters, player.bookPositionSecs))
                else -> return Futures.immediateFuture(SessionResult(SessionError.ERROR_NOT_SUPPORTED))
            }
            return Futures.immediateFuture(SessionResult(SessionResult.RESULT_SUCCESS))
        }

        /** Cars, the phone itself and its assistant see what's in the library. Other apps can't, as it's nobody else's business. */
        private fun mayBrowse(controller: MediaSession.ControllerInfo): Boolean =
            controller.isTrusted || controller.packageName == packageName || runCatching {
                packageManager.getApplicationInfo(controller.packageName, 0).flags and ApplicationInfo.FLAG_SYSTEM != 0
            }.getOrDefault(false)

        override fun onGetLibraryRoot(session: MediaLibrarySession, browser: MediaSession.ControllerInfo, params: LibraryParams?): ListenableFuture<LibraryResult<MediaItem>> {
            val list = MediaConstants.EXTRAS_VALUE_CONTENT_STYLE_LIST_ITEM
            val extras = bundleOf(MediaConstants.EXTRAS_KEY_CONTENT_STYLE_BROWSABLE to list, MediaConstants.EXTRAS_KEY_CONTENT_STYLE_PLAYABLE to list)
            return Futures.immediateFuture(LibraryResult.ofItem(car.root, LibraryParams.Builder().setExtras(extras).build()))
        }

        override fun onGetItem(session: MediaLibrarySession, browser: MediaSession.ControllerInfo, mediaId: String): ListenableFuture<LibraryResult<MediaItem>> = scope.future {
            withContext(Dispatchers.IO) { car.item(mediaId) }?.let { LibraryResult.ofItem(it, null) } ?: LibraryResult.ofError(SessionError.ERROR_BAD_VALUE)
        }

        override fun onGetChildren(
            session: MediaLibrarySession,
            browser: MediaSession.ControllerInfo,
            parentId: String,
            page: Int,
            pageSize: Int,
            params: LibraryParams?,
        ): ListenableFuture<LibraryResult<ImmutableList<MediaItem>>> = scope.future {
            val current = playing()
            val items = withContext(Dispatchers.IO) { car.children(parentId, current) }
            if (items == null) LibraryResult.ofError(SessionError.ERROR_BAD_VALUE) else LibraryResult.ofItemList(items.page(page, pageSize), params)
        }

        override fun onSearch(session: MediaLibrarySession, browser: MediaSession.ControllerInfo, query: String, params: LibraryParams?): ListenableFuture<LibraryResult<Void>> {
            scope.launch {
                val count = withContext(Dispatchers.IO) { car.search(query) }.size
                session.notifySearchResultChanged(browser, query, count, params)
            }
            return Futures.immediateFuture(LibraryResult.ofVoid())
        }

        override fun onGetSearchResult(
            session: MediaLibrarySession,
            browser: MediaSession.ControllerInfo,
            query: String,
            page: Int,
            pageSize: Int,
            params: LibraryParams?,
        ): ListenableFuture<LibraryResult<ImmutableList<MediaItem>>> = scope.future {
            LibraryResult.ofItemList(withContext(Dispatchers.IO) { car.search(query) }.page(page, pageSize), params)
        }

        private fun List<MediaItem>.page(page: Int, size: Int) = drop((page.toLong() * size).coerceAtMost(this.size.toLong()).toInt()).take(size)

        /** Our own screens send whole books. Cars and the assistant send an entry of the library, or words to look for. */
        override fun onSetMediaItems(
            mediaSession: MediaSession,
            controller: MediaSession.ControllerInfo,
            mediaItems: List<MediaItem>,
            startIndex: Int,
            startPositionMs: Long,
        ): ListenableFuture<MediaItemsWithStartPosition> {
            if (mediaItems.all { it.localConfiguration != null }) {
                choosing?.cancel(true)
                return super.onSetMediaItems(mediaSession, controller, mediaItems, startIndex, startPositionMs)
            }
            val item = mediaItems.getOrNull(startIndex.coerceAtLeast(0)) ?: mediaItems.first()
            val query = item.requestMetadata.searchQuery
            val about = item.requestMetadata.extras
            return choose {
                if (query == null) car.wanted(item.mediaId)
                else car.spoken(query, about?.getString(MediaStore.EXTRA_MEDIA_TITLE), about?.getString(MediaStore.EXTRA_MEDIA_ARTIST))
            }
        }

        /** Play was pressed with nothing in the player: on headphones, in a car, or on the card that Android keeps after a restart. */
        override fun onPlaybackResumption(mediaSession: MediaSession, controller: MediaSession.ControllerInfo): ListenableFuture<MediaItemsWithStartPosition> = choose {
            val last = library.lastBook()
            // Android asks after every restart, just to show the card, so this never starts a download.
            if (last?.cloud == true && talewind.downloads.tracks(last.id) == null) throw CantStart("“${last.title}” isn't downloaded.")
            Wanted((last ?: throw CantStart("There's no book to go on with. Pick one in Talewind first.")).id, null)
        }

        /** Next and previous on headphones and in cars, which the session would refuse in a one-file book. */
        override fun onMediaButtonEvent(session: MediaSession, controllerInfo: MediaSession.ControllerInfo, intent: Intent): Boolean {
            val key = IntentCompat.getParcelableExtra(intent, Intent.EXTRA_KEY_EVENT, KeyEvent::class.java) ?: return false
            if (sleep.takesPress(key, intent)) return true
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
            sleep.bookChanged()
            readChapters()
            askForNext()
            changedInCar(CarLibrary.RECENT, CarLibrary.CHAPTERS, CarLibrary.BOOKMARKS)
        }

        override fun onPositionDiscontinuity(old: Player.PositionInfo, new: Player.PositionInfo, reason: Int) {
            if (reason != Player.DISCONTINUITY_REASON_AUTO_TRANSITION && !edges.ledTo(new)) sleep.moved()
        }

        override fun onPlaybackStateChanged(state: Int) {
            if (state != Player.STATE_ENDED) return
            // Play was pressed and no book could be started.
            if (player.mediaItemCount == 0) return player.pause()
            savePlace(send = true)
            talewind.libraryChanged()
            val sleeping = talewind.sleep.value is SleepTimer.EndOfChapters
            if (sleeping) talewind.sleep.value = SleepTimer.Off
            // The book is over, but the player would start by itself on whatever is loaded next.
            if (sleeping || !settings.now.run { autoplaySeries || autoplay }) player.pause() else playNext()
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

    /** Getting the next book ready, after one that ended. */
    private var goingOn: Job? = null

    private fun playNext() {
        val finished = player.currentMediaItem?.bookId ?: return
        val book = library.book(finished) ?: return player.pause()
        val prefs = settings.now
        // The player keeps the phone awake only while there's sound.
        val awake = getSystemService(PowerManager::class.java).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "talewind:next")
        awake.setReferenceCounted(false)
        awake.acquire(NEXT_WITHIN_MS)
        goingOn = scope.launch {
            val next = (if (prefs.autoplaySeries) nextInSeries(book, prefs.autoplayFinished) else null)
                ?: if (prefs.autoplay) library.nextBook(finished, prefs.sortIn(book.folderId), prefs.autoplayFinished) else null
            val loaded = try {
                next?.let { talewind.loader.load(it.id) }
            } catch (e: ServerException) {
                AppLog.w("Couldn't go on with book ${next?.id}", e)
                null
            } catch (e: NotReady) {
                null
            }
            // The person may have picked something else, or pressed pause, while it loaded.
            val waiting = player.playbackState == Player.STATE_ENDED && player.playWhenReady && player.currentMediaItem?.bookId == finished
            if (!waiting) return@launch
            if (loaded == null) player.pause() else player.open(loaded)
            talewind.libraryChanged()
        }.also { it.invokeOnCompletion { awake.release() } }
    }

    /** While the book plays, so that the next one is known at its end, even if the server is away by then. */
    private fun askForNext() {
        val id = player.currentMediaItem?.bookId ?: return
        if (!settings.now.autoplaySeries) return
        talewind.backgroundScope.launch(Dispatchers.IO) {
            val book = library.book(id)?.takeIf { it.remoteItem != null } ?: return@launch
            runCatching { talewind.servers.nextInSeries(book, settings.now.autoplayFinished) }
        }
    }

    /** The next book in the series, from the library or added to it from the server. */
    private suspend fun nextInSeries(book: Book, includeFinished: Boolean): Book? {
        val account = book.account ?: return null
        if (book.remoteItem == null) return null
        val servers = talewind.servers
        // Outlives the wait: a request can't be stopped halfway.
        val asking = talewind.backgroundScope.async(Dispatchers.IO) { runCatching { servers.nextInSeries(book, includeFinished) } }
        val inTime = withTimeoutOrNull(SERIES_WAIT_MS) { asking.await() }
        return withContext(Dispatchers.IO) {
            if (inTime?.isSuccess != true) {
                val known = servers.knownNext(book)
                library.books().firstOrNull { it.uri == known && talewind.downloads.tracks(it.id) != null }?.let { return@withContext it }
            }
            val item = (inTime ?: asking.await()).onFailure { AppLog.w("Couldn't ask for what follows book ${book.id}", it) }.getOrNull() ?: return@withContext null
            servers.noteSeries(account, listOf(item))
            library.addRemoteBook(account, item.id, item.title, item.author, item.durationSecs)
        }
    }

    /** Steps back a little after a pause, further after a longer one. */
    private fun rewindAfterPause(pausedMs: Long) {
        val at = player.bookPositionSecs
        val chapterStart = chapterAt(chapters, at)?.let { chapters[it.toInt()].start } ?: 0.0
        val rewind = smartRewind(at, chapterStart, pausedMs / 1000.0, settings.now.smartRewindSecs.toDouble())
        if (rewind > 0) player.seekToBookPosition((at - rewind).coerceAtLeast(edges.earliest(at)))
    }

    private inner class PlaceKeeper : Player.Listener {
        override fun onIsPlayingChanged(isPlaying: Boolean) {
            sleep.playingChanged()
            if (!isPlaying) savePlace(send = true)
        }

        override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
            if (!playWhenReady) {
                pausedAt = SystemClock.elapsedRealtime()
                return
            }
            val paused = pausedAt?.let { SystemClock.elapsedRealtime() - it } ?: 0
            pausedAt = null
            if (reason == Player.PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST) sleep.playPressed()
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

    /** Writes down what was listened to and when, for the listening history. */
    private inner class HistoryKeeper : Player.Listener {
        private var listening = false

        override fun onIsPlayingChanged(isPlaying: Boolean) {
            if (isPlaying || listening) noteListening(fresh = isPlaying)
            listening = isPlaying
        }

        override fun onPositionDiscontinuity(old: Player.PositionInfo, new: Player.PositionInfo, reason: Int) {
            // Playing on into the book's next file, or past a silence, is no jump.
            val jumped = reason == Player.DISCONTINUITY_REASON_SEEK || old.mediaItem?.bookId != new.mediaItem?.bookId
            if (!listening || !jumped) return
            noteListening(old.mediaItem, old.positionMs, fresh = false)
            noteListening(new.mediaItem, new.positionMs, fresh = true)
        }
    }

    private fun noteListening(fresh: Boolean) = noteListening(player.currentMediaItem, player.currentPosition, fresh)

    private fun noteListening(item: MediaItem?, positionMs: Long, fresh: Boolean) {
        val bookId = item?.bookId ?: return
        written("the listening history") { library.noteListening(bookId, item.startSecs + positionMs / 1000.0, System.currentTimeMillis() / 1000, fresh) }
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
        if (!written("the place in book $bookId") { library.savePosition(bookId, secs, durationSecs, System.currentTimeMillis() / 1000) } || !send) return
        talewind.hardcover.tell()
        val lib = library
        val client = lib.book(bookId)?.let(talewind.servers::clientFor) ?: return
        talewind.backgroundScope.launch {
            // Unsent progress stays marked in the library and goes out with the next send or sync.
            runCatching { client.pushProgress(lib, bookId) }.onFailure { AppLog.w("Couldn't send the place in book $bookId", it) }
            talewind.libraryChanged()
        }
    }

    /**
     * The player goes on when the library can't be written to, such as on a full phone: the book keeps playing, and the
     * next save may work. Says whether it did.
     */
    private inline fun written(what: String, write: () -> Unit): Boolean = try {
        write()
        true
    } catch (e: LibraryException) {
        AppLog.w("Couldn't save $what", e)
        false
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo) = session

    override fun onDestroy() {
        if (player.isPlaying) {
            savePlace(send = true)
            noteListening(fresh = false)
        }
        sleep.release()
        scope.cancel()
        talewind.sleep.value = SleepTimer.Off
        talewind.unloadBook = null
        talewind.playing = null
        talewind.widgetPressed = null
        talewind.widgets.refresh()
        talewind.watch.refresh()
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

        // After this, a next book that is on the phone plays without asking the server.
        const val SERIES_WAIT_MS = 2_000L
        const val NEXT_WITHIN_MS = 120_000L
        const val SEND_MOVE_AFTER_MS = 1_500L
        const val STALE_AFTER_MS = 30_000L
        const val BOOST_MILLIBELS = 600 // Twice the volume.
        val SKIP_BACK = SessionCommand("app.talewind.SKIP_BACK", Bundle.EMPTY)
        val SKIP_FORWARD = SessionCommand("app.talewind.SKIP_FORWARD", Bundle.EMPTY)
        val SPEED = SessionCommand("app.talewind.SPEED", Bundle.EMPTY)
        val BOOKMARK = SessionCommand("app.talewind.BOOKMARK", Bundle.EMPTY)
        val CHAPTER_BACK = SessionCommand("app.talewind.CHAPTER_BACK", Bundle.EMPTY)
        val CHAPTER_FORWARD = SessionCommand("app.talewind.CHAPTER_FORWARD", Bundle.EMPTY)
        val COMMANDS = listOf(SKIP_BACK, SKIP_FORWARD, SPEED, BOOKMARK, CHAPTER_BACK, CHAPTER_FORWARD)

        /** Up to 2× these have icons of their own, which is all a car shows of the button. */
        val SPEEDS = listOf(1f, 1.2f, 1.5f, 1.8f, 2f, 2.5f, 3f)
        const val BOOKMARKED_SHOWN_MS = 3_000L
        const val START_WITHIN_MS = 20_000L
    }
}
