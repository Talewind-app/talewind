package app.talewind

import android.app.Application
import android.content.ComponentName
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.Player
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.guava.await
import kotlinx.coroutines.launch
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
    val books = MutableStateFlow(lib.books())
    private val _ui = MutableStateFlow(PlayerUi())
    val ui: StateFlow<PlayerUi> = _ui
    private var controller: MediaController? = null

    init {
        viewModelScope.launch {
            val token = SessionToken(app, ComponentName(app, PlaybackService::class.java))
            controller = MediaController.Builder(app, token).buildAsync().await().also {
                it.addListener(object : Player.Listener {
                    override fun onIsPlayingChanged(isPlaying: Boolean) {
                        _ui.value = _ui.value.copy(isPlaying = isPlaying)
                        if (!isPlaying) savePosition()
                    }
                })
            }
            tickLoop()
        }
    }

    fun refresh() { books.value = lib.books() }

    fun play(book: Book) {
        val c = controller ?: return
        if (_ui.value.book?.id == book.id) { c.play(); return }
        savePosition()
        val item = MediaItem.Builder()
            .setUri(book.uri)
            .setMediaId(book.id.toString())
            .setMediaMetadata(MediaMetadata.Builder().setTitle(book.title).setArtist(book.author).build())
            .build()
        c.setMediaItem(item, (resumePosition(book, SMART_REWIND_SECS) * 1000).toLong())
        c.setPlaybackSpeed(book.speed)
        c.prepare()
        c.play()
        _ui.value = _ui.value.copy(book = book, speed = book.speed)
    }

    fun togglePlay() { controller?.run { if (isPlaying) pause() else play() } }
    fun skip(secs: Int) { controller?.run { seekTo((currentPosition + secs * 1000L).coerceAtLeast(0)) } }
    fun seekTo(secs: Double) { controller?.seekTo((secs * 1000).toLong()) }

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
            _ui.value = _ui.value.copy(
                positionSecs = c.currentPosition / 1000.0,
                durationSecs = c.duration.takeIf { it > 0 }?.div(1000.0) ?: 0.0,
            )
            if (c.isPlaying) {
                val r = sleepTimerTick(_ui.value.sleep)
                _ui.value = _ui.value.copy(sleep = r.state)
                if (r.shouldPause) c.pause()
                if (++n % 10 == 0) savePosition()
            }
        }
    }

    private fun savePosition() {
        val b = _ui.value.book ?: return
        val c = controller ?: return
        lib.savePosition(b.id, c.currentPosition / 1000.0, c.duration.coerceAtLeast(0) / 1000.0, System.currentTimeMillis() / 1000)
    }

    override fun onCleared() {
        savePosition()
        controller?.release()
    }

    companion object { const val SMART_REWIND_SECS = 5.0 }
}
