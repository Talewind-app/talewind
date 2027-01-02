package app.talewind

import android.app.Application
import android.content.ComponentName
import android.view.SurfaceView
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.guava.await
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import uniffi.talewind_core.Book
import uniffi.talewind_core.Bookmark
import uniffi.talewind_core.BookmarkKind
import uniffi.talewind_core.Chapter
import uniffi.talewind_core.ListeningSession
import uniffi.talewind_core.ServerClient
import uniffi.talewind_core.ServerException
import uniffi.talewind_core.ServerItem
import uniffi.talewind_core.SleepTimer
import uniffi.talewind_core.chapterAt
import kotlin.math.abs

data class PlayerUi(
    val book: Book? = null,
    val chapters: List<Chapter> = emptyList(),
    /** Which of [chapters] is playing. */
    val chapter: Int? = null,
    /** Playing or about to, so the button offers to pause. */
    val isPlaying: Boolean = false,
    /** Asked to play, and there's no sound yet. */
    val isStarting: Boolean = false,
    val positionSecs: Double = 0.0,
    val durationSecs: Double = 0.0,
    val speed: Float = 1f,
    /** How fast the book has really been going lately, for the time left. */
    val realSpeed: Float = 1f,
    val sleep: SleepTimer = SleepTimer.Off,
    /** How wide the video is for its height; null for a book without video. */
    val videoAspect: Float? = null,
)

class PlayerViewModel(app: Application) : AndroidViewModel(app) {
    private val lib = app.library
    private val servers = app.talewind.servers
    private val settings = app.talewind.settings
    private val _ui = MutableStateFlow(PlayerUi())
    val ui: StateFlow<PlayerUi> = _ui

    /** Something to tell the person, shown once. */
    val message = MutableStateFlow<String?>(null)

    /** The full player covers the screen. */
    val showPlayer = MutableStateFlow(false)
    /** A video covers even the player. */
    val fullScreen = MutableStateFlow(false)
    private var controller: MediaController? = null

    /** Asked for before the player was there. */
    private var waiting: Book? = null
    private var opening: Job? = null

    /** A book is on its way to the player. */
    private var loading = false
        set(value) {
            field = value
            showPlaying()
        }
    private val _syncing = MutableStateFlow(false)
    val syncing: StateFlow<Boolean> = _syncing

    init {
        viewModelScope.launch { app.talewind.sleep.collect { _ui.value = _ui.value.copy(sleep = it) } }
        viewModelScope.launch { app.talewind.libraryChanges.collect { reread() } }
        // The last book waits in the player bar, ready to go on.
        lib.lastBook()?.let {
            show(it)
            if (settings.now.openPlayerOnLaunch) showPlayer.value = true
        }
        viewModelScope.launch {
            val token = SessionToken(app, ComponentName(app, PlaybackService::class.java))
            controller = MediaController.Builder(app, token).buildAsync().await().also { c ->
                c.addListener(object : Player.Listener {
                    override fun onEvents(player: Player, events: Player.Events) = showPlaying()

                    override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
                        // The service moves on to the next book by itself.
                        val id = mediaItem?.bookId ?: return
                        if (id != _ui.value.book?.id) lib.book(id)?.let(::show)
                    }

                    /** The speed can change from a car's screen too. */
                    override fun onPlaybackParametersChanged(parameters: PlaybackParameters) {
                        if (c.currentMediaItem != null && c.currentMediaItem?.bookId == _ui.value.book?.id) _ui.value = _ui.value.copy(speed = parameters.speed)
                    }

                    override fun onPlayerError(error: PlaybackException) {
                        // The core's own words (such as an expired sign-in) are nested inside the player's error.
                        val cause = generateSequence<Throwable>(error) { it.cause }.firstOrNull { it is ServerException }
                        message.value = cause?.message ?: whyNotPlayed(error)
                    }
                })
                // The service may still be playing from before this screen existed.
                c.currentMediaItem?.bookId?.let(lib::book)?.let {
                    show(it)
                    showPlaying()
                }
            }
            waiting?.let(::play)
            waiting = null
            syncWithServers()
            tickLoop()
        }
    }

    private fun showPlaying() {
        val c = controller ?: return
        val going = c.playWhenReady && c.playbackSuppressionReason == Player.PLAYBACK_SUPPRESSION_REASON_NONE
        val starting = loading || going && c.playbackState == Player.STATE_BUFFERING
        val video = if (c.currentMediaItem?.bookId == _ui.value.book?.id) c.currentTracks.videoAspect() else null
        _ui.value = _ui.value.copy(isPlaying = starting || going && c.playbackState == Player.STATE_READY, isStarting = starting, videoAspect = video)
    }

    private fun whyNotPlayed(error: PlaybackException) = when {
        error.errorCode in listOf(
            PlaybackException.ERROR_CODE_PARSING_CONTAINER_MALFORMED,
            PlaybackException.ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED,
            PlaybackException.ERROR_CODE_DECODING_FAILED,
            PlaybackException.ERROR_CODE_DECODING_FORMAT_UNSUPPORTED,
        ) -> "Couldn't play this book. The file is damaged, or it's a kind Talewind can't play."
        // A missing file in a folder the person added comes as an unspecified error.
        _ui.value.book?.server == null && error.errorCode in listOf(
            PlaybackException.ERROR_CODE_IO_FILE_NOT_FOUND,
            PlaybackException.ERROR_CODE_IO_NO_PERMISSION,
            PlaybackException.ERROR_CODE_IO_UNSPECIFIED,
        ) -> "Couldn't open this book's file. It may have been moved or deleted."
        else -> "Couldn't play this book (${error.errorCodeName})."
    }

    fun refresh() = getApplication<TalewindApp>().libraryChanged()

    private fun show(book: Book) {
        val speed = getApplication<TalewindApp>().allowedSpeed(if (settings.now.globalSpeedOn) settings.now.globalSpeed else book.speed)
        _ui.value = _ui.value.copy(book = book, speed = speed, positionSecs = book.positionSecs, durationSecs = book.durationSecs)
        showChapters()
    }

    private fun showChapters() {
        val chapters = _ui.value.book?.let { lib.chapters(it.id) } ?: emptyList()
        _ui.value = _ui.value.copy(chapters = chapters, chapter = chapterAt(chapters, _ui.value.positionSecs)?.toInt())
    }

    /** Picks up changes made elsewhere, such as a new title or a removed book. */
    private fun reread() {
        val shown = _ui.value.book ?: return
        val now = lib.book(shown.id)
        if (now == null) {
            showPlayer.value = false
            _ui.value = PlayerUi(sleep = _ui.value.sleep)
            return
        }
        _ui.value = _ui.value.copy(book = now)
        if (controller?.currentMediaItem == null) _ui.value = _ui.value.copy(positionSecs = now.positionSecs)
        showChapters()
    }

    /**
     * Trades progress with the servers for every server book, so the library shows where you really are.
     * `asked` is for the sync button, which says how it went.
     */
    fun syncWithServers(asked: Boolean = false) {
        val clients = servers.clients.value.values
        val c = controller ?: return
        if (clients.isEmpty() || !_syncing.compareAndSet(false, true)) return
        val loaded = c.currentMediaItem?.bookId // The controller may only be asked on the main thread.
        viewModelScope.launch {
            var problem: ServerException? = null
            var from = ""
            try {
                // Side by side, so a server that's away doesn't keep the others waiting.
                coroutineScope {
                    for (client in clients) launch {
                        try {
                            withContext(Dispatchers.IO) { client.syncAll(lib, loaded) }
                            loaded?.let(lib::book)?.takeIf { it.account == client.account() }?.let { syncLoaded(c, client, it) }
                        } catch (e: ServerException) {
                            AppLog.w("Couldn't sync with ${client.kind().label}", e)
                            problem = e
                            from = servers.connections.value.takeIf { clients.size > 1 }?.firstOrNull { it.account == client.account() }?.let { "${it.name}: " }.orEmpty()
                        }
                    }
                }
            } finally {
                _syncing.value = false
            }
            refresh()
            when {
                asked -> message.value = problem?.let { from + it.message } ?: "Progress synced."
                // Any other trouble is most likely being away from home: unsent progress waits for the next sync.
                problem is ServerException.SessionExpired || problem is ServerException.CloudflareAccess -> message.value = from + problem?.message
            }
        }
    }

    /** The book in the player: playing here it's the latest anywhere, and paused it may have moved on elsewhere. */
    private suspend fun syncLoaded(c: MediaController, client: ServerClient, book: Book) {
        if (c.currentMediaItem?.bookId != book.id) return
        if (c.isPlaying) {
            lib.savePosition(book.id, c.bookPositionSecs, c.bookDurationSecs, System.currentTimeMillis() / 1000)
            withContext(Dispatchers.IO) { client.pushProgress(lib, book.id) }
            return
        }
        val now = withContext(Dispatchers.IO) { client.syncBook(lib, book.id) }
        val moved = !now.finished && abs(now.positionSecs - book.positionSecs) > 2
        if (moved && !c.isPlaying && c.currentMediaItem?.bookId == book.id) c.seekToBookPosition(now.positionSecs)
    }

    /** Adds a book from a server to the library and plays it. */
    fun playFromServer(account: String, item: ServerItem) {
        play(add(account, item))
    }

    /** Adds a book from a server to the library and downloads it, without playing it. */
    fun downloadFromServer(account: String, item: ServerItem) = getApplication<TalewindApp>().downloads.request(add(account, item).id)

    private fun add(account: String, item: ServerItem): Book =
        lib.addRemoteBook(account, item.id, item.title, item.author, item.durationSecs).also {
            servers.noteSeries(account, listOf(item))
            refresh()
            Genres.look(getApplication())
        }

    fun play(book: Book) {
        val c = controller
        if (c == null) {
            waiting = book
            show(book)
            return
        }
        stopOpening()
        if (c.currentMediaItem?.bookId == book.id && c.playbackState != Player.STATE_IDLE && c.playbackState != Player.STATE_ENDED) {
            c.play()
            return
        }
        loading = true
        opening = viewModelScope.launch {
            try {
                open(c, book.id)
            } catch (e: DownloadNeeded) {
                loading = false
                message.value = e.message
                playOnceDownloaded(c, book.id)
            } catch (e: ServerException) {
                AppLog.w("Couldn't play book ${book.id}", e)
                message.value = e.message
            } catch (e: NotReady) {
                message.value = e.message
            }
            loading = false // Not reached when cancelled: stopOpening has seen to it.
        }
    }

    private fun stopOpening() {
        opening?.cancel()
        loading = false
    }

    private suspend fun open(c: MediaController, bookId: Long) {
        val loaded = getApplication<TalewindApp>().loader.load(bookId) ?: return
        c.open(loaded)
        show(loaded.book)
        refresh()
    }

    /** Playing anything else calls this off, and so does a long wait or leaving the app: sound would come as a surprise. */
    private suspend fun playOnceDownloaded(c: MediaController, bookId: Long) {
        val app = getApplication<TalewindApp>()
        val state = withTimeoutOrNull(AUTO_PLAY_WITHIN_MS) {
            app.downloads.states.map { it[bookId] }.first { it == null || it == DownloadState.Done || it is DownloadState.Failed }
        }
        when (state) {
            DownloadState.Done -> if (app.onScreen) {
                try {
                    open(c, bookId)
                } catch (e: NotReady) { // Its download was removed at the last moment.
                    message.value = e.message
                }
            }
            is DownloadState.Failed -> message.value = state.why
            else -> {}
        }
    }

    fun togglePlay() {
        val c = controller ?: return
        if (_ui.value.isPlaying) {
            stopOpening()
            c.pause()
        } else {
            _ui.value.book?.let(::play)
        }
    }

    fun pause() { controller?.pause() }
    fun showVideoOn(view: SurfaceView) { controller?.setVideoSurfaceView(view) }

    /** Does nothing if the video has moved on to another view. */
    fun stopVideoOn(view: SurfaceView) { controller?.clearVideoSurfaceView(view) }

    fun skipBack() = move { it - settings.now.skipBackSecs }
    fun skipForward() = move { it + settings.now.skipForwardSecs }

    /** Goes to a place the person picked, and bookmarks the one they left. */
    fun jumpTo(secs: Double) {
        val b = _ui.value.book ?: return
        lib.setAutoBookmark(b.id, _ui.value.positionSecs, BookmarkKind.SKIP)
        move { secs }
    }

    /** Plays a book, or moves it to `secs` if that's given. One that isn't in the player yet then plays from there. */
    fun listenFrom(bookId: Long, secs: Double?) {
        val current = _ui.value.book?.takeIf { it.id == bookId }
        when {
            current != null && secs != null -> jumpTo(secs)
            current != null -> play(current)
            else -> {
                if (secs != null) lib.book(bookId)?.let { lib.savePosition(bookId, secs, it.durationSecs, System.currentTimeMillis() / 1000) }
                lib.book(bookId)?.let(::play)
            }
        }
    }

    fun nextChapter() {
        nextChapterFrom(_ui.value.chapters, _ui.value.positionSecs)?.let(::jumpTo)
    }

    /** Back to the start of the chapter, or to the one before when it has only just started. */
    fun previousChapter() {
        previousChapterFrom(_ui.value.chapters, _ui.value.positionSecs)?.let(::jumpTo)
    }

    /** Moves within the book. One that isn't loaded yet starts playing from there. */
    private fun move(to: (Double) -> Double) {
        val c = controller ?: return
        val book = _ui.value.book ?: return
        val loaded = c.currentMediaItem?.bookId == book.id
        val end = _ui.value.durationSecs.takeIf { it > 0 } ?: Double.MAX_VALUE
        val target = to(if (loaded) c.bookPositionSecs else _ui.value.positionSecs).coerceIn(0.0, end)
        if (loaded) {
            c.seekToBookPosition(target)
            showPosition(c)
        } else {
            lib.savePosition(book.id, target, _ui.value.durationSecs, System.currentTimeMillis() / 1000)
            play(book)
        }
    }

    /** Straight from the player. The controller only guesses between updates, which is off while pauses are shortened. */
    private fun playing() = getApplication<TalewindApp>().playing?.invoke()?.takeIf { it.bookId == _ui.value.book?.id }

    private fun showPosition(c: Player, at: Double = c.bookPositionSecs) {
        _ui.value = _ui.value.copy(
            positionSecs = at,
            realSpeed = playing()?.realSpeed ?: _ui.value.speed,
            durationSecs = c.bookDurationSecs.takeIf { it > 0 } ?: _ui.value.durationSecs,
            chapter = chapterAt(_ui.value.chapters, at)?.toInt(),
        )
    }

    fun setSpeed(speed: Float) {
        controller?.setPlaybackSpeed(speed)
        getApplication<TalewindApp>().saveSpeed(_ui.value.book?.id, speed)
        _ui.value = _ui.value.copy(speed = speed)
    }

    /** After switching between one speed for all books and one for each. */
    fun globalSpeedChanged(on: Boolean) {
        settings.update { it.copy(globalSpeedOn = on, globalSpeed = if (on) _ui.value.speed else it.globalSpeed) }
        val book = _ui.value.book?.let { lib.book(it.id) } ?: return
        val speed = getApplication<TalewindApp>().allowedSpeed(if (on) settings.now.globalSpeed else book.speed)
        controller?.setPlaybackSpeed(speed)
        _ui.value = _ui.value.copy(speed = speed)
    }

    /** `choice` is minutes, a number of chapters as [Prefs.END_OF_CHAPTER] times that, or null for off. */
    fun setSleep(choice: Int?) {
        getApplication<TalewindApp>().sleep.value = if (choice == null) SleepTimer.Off else sleepTimerFor(choice)
        if (choice != null) settings.update { it.copy(lastSleep = choice) }
    }

    /** Gives the timer its full time again. Whoever does that is awake, so it's the place to come back to. */
    fun startSleepOver() {
        getApplication<TalewindApp>().sleep.value = settings.now.lastTimer()
        _ui.value.book?.let { lib.setAutoBookmark(it.id, _ui.value.positionSecs, BookmarkKind.SLEEP) }
    }

    fun addSleep(minutes: Int) = getApplication<TalewindApp>().sleep.update { now ->
        if (now is SleepTimer.Countdown) SleepTimer.Countdown(now.remainingSecs + (minutes * 60).toUInt()) else now
    }

    fun addBookmark(): Bookmark? = _ui.value.book?.let { lib.addBookmark(it.id, _ui.value.positionSecs, null) }
    fun bookmarks(): List<Bookmark> = _ui.value.book?.let { lib.bookmarks(it.id) } ?: emptyList()
    fun history(): List<ListeningSession> = _ui.value.book?.let { lib.listeningHistory(it.id, HISTORY_SHOWN) } ?: emptyList()
    fun setNote(bookmark: Bookmark, note: String) = lib.setBookmarkNote(bookmark.id, note.trim().ifEmpty { null })
    fun deleteBookmark(bookmark: Bookmark) = lib.deleteBookmark(bookmark.id)

    private suspend fun tickLoop() {
        var n = 0
        while (true) {
            delay(500)
            val c = controller ?: continue
            if (c.currentMediaItem?.bookId != _ui.value.book?.id) continue
            showPosition(c, playing()?.positionSecs ?: c.bookPositionSecs)
            // The service saves the place, so the progress bars in the list follow from the library.
            if (c.isPlaying && ++n % 20 == 0) refresh()
        }
    }

    override fun onCleared() {
        controller?.release()
    }

    private companion object {
        const val HISTORY_SHOWN = 50u
        const val AUTO_PLAY_WITHIN_MS = 10 * 60_000L
    }
}
