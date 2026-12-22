package app.talewind

import android.app.Application
import android.content.ComponentName
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.guava.await
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import uniffi.talewind_core.AbsException
import uniffi.talewind_core.AbsItem
import uniffi.talewind_core.Book
import uniffi.talewind_core.SleepTimer
import uniffi.talewind_core.resumePosition
import uniffi.talewind_core.sleepTimerTick

data class PlayerUi(
    val book: Book? = null,
    val isPlaying: Boolean = false,
    val positionSecs: Double = 0.0,
    val durationSecs: Double = 0.0,
    val speed: Float = 1f,
    val sleep: SleepTimer = SleepTimer.Off,
)

class PlayerViewModel(app: Application) : AndroidViewModel(app) {
    private val lib = app.library
    private val account = app.talewind.absAccount
    val books = MutableStateFlow(lib.books())
    private val _ui = MutableStateFlow(PlayerUi())
    val ui: StateFlow<PlayerUi> = _ui

    /** Something to tell the person, shown once. */
    val message = MutableStateFlow<String?>(null)
    private var controller: MediaController? = null
    private var opening: Job? = null
    private var syncing: Job? = null

    init {
        viewModelScope.launch {
            val token = SessionToken(app, ComponentName(app, PlaybackService::class.java))
            controller = MediaController.Builder(app, token).buildAsync().await().also { c ->
                c.addListener(object : Player.Listener {
                    override fun onIsPlayingChanged(isPlaying: Boolean) {
                        _ui.value = _ui.value.copy(isPlaying = isPlaying)
                    }

                    override fun onPlayerError(error: PlaybackException) {
                        // The core's own words (such as an expired sign-in) are nested inside the player's error.
                        val cause = generateSequence<Throwable>(error) { it.cause }.firstOrNull { it is AbsException }
                        message.value = cause?.message ?: "Couldn't play this book (${error.errorCodeName})."
                    }
                })
                // The service may still be playing from before this screen existed.
                c.currentMediaItem?.bookId?.let(lib::book)?.let {
                    _ui.value = _ui.value.copy(book = it, speed = it.speed, isPlaying = c.isPlaying)
                }
            }
            syncWithServer()
            tickLoop()
        }
    }

    fun refresh() { books.value = lib.books() }

    /** Trades progress with Audiobookshelf for every server book, so the library shows where you really are. */
    fun syncWithServer() {
        val client = account.client.value ?: return
        val c = controller ?: return
        if (syncing?.isActive == true) return
        val loaded = c.currentMediaItem?.bookId // The controller may only be asked on the main thread.
        syncing = viewModelScope.launch {
            try {
                withContext(Dispatchers.IO) { client.syncAll(lib, loaded) }
            } catch (e: AbsException.SessionExpired) {
                message.value = e.message
            } catch (e: AbsException) {
                // Away from home, most likely: unsent progress waits for the next sync.
            }
            refresh()
        }
    }

    /** Adds a book from the server to the library and plays it. */
    fun playFromServer(item: AbsItem) {
        val book = lib.addRemoteBook(item.id, item.title, item.author, item.durationSecs)
        refresh()
        play(book)
    }

    fun play(book: Book) {
        val c = controller ?: return
        opening?.cancel()
        if (_ui.value.book?.id == book.id && c.playbackState != Player.STATE_IDLE && c.playbackState != Player.STATE_ENDED) {
            c.play()
            return
        }
        val itemId = book.remoteItem
        if (itemId == null) {
            // Rows on screen can be older than the saved place.
            val current = lib.book(book.id) ?: return
            start(c, current, localBookItems(current))
            return
        }
        val client = account.client.value
        if (client == null) {
            message.value = "Sign in to Audiobookshelf to play this book."
            return
        }
        opening = viewModelScope.launch {
            try {
                val tracks = withContext(Dispatchers.IO) { client.tracks(itemId) }
                val current = withContext(Dispatchers.IO) {
                    try { client.syncBook(lib, book.id) } catch (e: AbsException) { lib.book(book.id) }
                } ?: return@launch
                start(c, current, serverBookItems(current, tracks, client.coverUrl(itemId)))
            } catch (e: AbsException) {
                message.value = e.message
            }
        }
    }

    private fun start(c: MediaController, book: Book, items: List<MediaItem>) {
        c.setMediaItems(items)
        c.seekToBookPosition(resumePosition(book, SMART_REWIND_SECS))
        c.setPlaybackSpeed(book.speed)
        c.prepare()
        c.play()
        _ui.value = _ui.value.copy(book = book, speed = book.speed)
        refresh()
    }

    fun togglePlay() {
        val c = controller ?: return
        if (c.isPlaying) c.pause() else _ui.value.book?.let(::play)
    }

    fun skip(secs: Int) { controller?.run { seekToBookPosition(bookPositionSecs + secs) } }
    fun seekTo(secs: Double) { controller?.seekToBookPosition(secs) }

    fun setSpeed(speed: Float) {
        controller?.setPlaybackSpeed(speed)
        _ui.value.book?.let { lib.setSpeed(it.id, speed) }
        _ui.value = _ui.value.copy(speed = speed)
    }

    fun setSleep(minutes: Int?) {
        _ui.value = _ui.value.copy(
            sleep = if (minutes == null) SleepTimer.Off else SleepTimer.Countdown((minutes * 60).toUInt()),
        )
    }

    fun addBookmark() {
        val b = _ui.value.book ?: return
        lib.addBookmark(b.id, _ui.value.positionSecs, null)
    }

    fun delete(book: Book) { lib.deleteBook(book.id); refresh() }

    private suspend fun tickLoop() {
        var n = 0
        while (true) {
            delay(1000)
            val c = controller ?: continue
            // The service saves the place, so the progress bars in the list follow from the library.
            if (++n % 5 == 0) refresh()
            _ui.value = _ui.value.copy(positionSecs = c.bookPositionSecs, durationSecs = c.bookDurationSecs)
            if (c.isPlaying) {
                val r = sleepTimerTick(_ui.value.sleep)
                _ui.value = _ui.value.copy(sleep = r.state)
                if (r.shouldPause) c.pause()
            }
        }
    }

    override fun onCleared() {
        controller?.release()
    }

    companion object { const val SMART_REWIND_SECS = 5.0 }
}
