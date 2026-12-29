package app.talewind

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.annotation.OptIn
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSourceBitmapLoader
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.datasource.ResolvingDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.session.CacheBitmapLoader
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaSessionService
import com.google.common.util.concurrent.MoreExecutors
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import uniffi.talewind_core.MusicClient
import uniffi.talewind_core.MusicSession
import uniffi.talewind_core.MusicSong
import uniffi.talewind_core.ServerHeader
import uniffi.talewind_core.musicSignIn
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors

/** What the music player is doing, for the screen. */
data class MusicNow(val song: MusicSong, val playing: Boolean, val waiting: Boolean, val hasNext: Boolean)

/**
 * Music on the phone and from a Subsonic server: the account, the lists and the player.
 *
 * It has nothing to do with the books' player. Songs have no saved places, no smart rewind and no speed,
 * so nothing here can touch a book. When one starts, Android's audio focus pauses the other.
 */
class Music(private val app: TalewindApp) {
    private val prefs = app.getSharedPreferences("music", Context.MODE_PRIVATE)
    private val _account = MutableStateFlow(load())
    private val _client = MutableStateFlow(_account.value?.let(::MusicClient))

    /** Null while signed out. */
    val client: StateFlow<MusicClient?> = _client
    val account: StateFlow<MusicSession?> = _account

    private val _server = MutableStateFlow(_client.value?.let(::ServerMusic))
    private val _phone = MutableStateFlow(if (PhoneSongs.allowed(app)) PhoneSongs(app) else null)

    /** Null while signed out. */
    val server: StateFlow<MusicSource?> = _server

    /** Null until the person lets Talewind read the phone's music. */
    val phone: StateFlow<MusicSource?> = _phone

    /** Whether the person last looked at the phone's music, not the server's. */
    var onPhone: Boolean
        get() = prefs.getBoolean(ON_PHONE, _client.value == null)
        set(value) = prefs.edit().putBoolean(ON_PHONE, value).apply()

    /** Lists the screens have already fetched, so that going back is instant. */
    private val seen = ConcurrentHashMap<String, Any>()

    private val _now = MutableStateFlow<MusicNow?>(null)
    val now: StateFlow<MusicNow?> = _now

    /** Why a song didn't play, shown once. */
    val message = MutableStateFlow<String?>(null)

    private var queue: List<MusicSong> = emptyList()

    /** Lives on the main thread, from the first song until signing out. */
    var player: ExoPlayer? = null
        private set

    /** Throws [uniffi.talewind_core.ServerException]. */
    suspend fun signIn(address: String, username: String, password: String, headers: List<ServerHeader>) {
        val session = withContext(Dispatchers.IO) {
            musicSignIn(address, username, password, headers).also { prefs.edit().putString(SESSION, Secrets.encrypt(write(it))).apply() }
        }
        seen.clear()
        _account.value = session
        _client.value = MusicClient(session).also { _server.value = ServerMusic(it) }
    }

    fun signOut() {
        prefs.edit().remove(SESSION).apply()
        if (queue.any { !PhoneSongs.has(it.id) }) stop()
        seen.clear()
        _server.value = null
        _client.value = null
        _account.value = null
    }

    /** Something from the server or the phone, kept under a name until the next sign-in or [forget]. */
    suspend fun <T : Any> fetch(from: MusicSource, name: String, ask: (MusicSource) -> T): T {
        val key = "${from is PhoneSongs} $name"
        @Suppress("UNCHECKED_CAST")
        (seen[key] as T?)?.let { return it }
        return withContext(Dispatchers.IO) { ask(from) }.also { if (from === _server.value || from === _phone.value) seen[key] = it }
    }

    /** Asks the server again, and looks for the phone's music again. */
    fun forget() {
        seen.clear()
        findPhoneSongs()
    }

    /** Files come and go, and reading the list is quick, so this runs each time the music is opened. */
    fun findPhoneSongs() {
        seen.keys.removeAll { it.startsWith("true ") }
        _phone.value = if (PhoneSongs.allowed(app)) PhoneSongs(app) else null
    }

    /** Plays these songs one after the other, without gaps where the files allow it. */
    fun play(songs: List<MusicSong>, first: Int) {
        val player = player ?: newPlayer().also { player = it }
        queue = songs
        player.setMediaItems(songs.map(::item), first, 0)
        player.prepare()
        player.play()
        app.startService(Intent(app, MusicService::class.java))
    }

    fun playOrPause() {
        val player = player ?: return
        if (player.playWhenReady && player.playbackState != Player.STATE_ENDED && player.playbackState != Player.STATE_IDLE) return player.pause()
        if (player.playbackState == Player.STATE_ENDED) player.seekToDefaultPosition(0)
        // Also tries again after an error.
        player.prepare()
        player.play()
        app.startService(Intent(app, MusicService::class.java))
    }

    fun stop() {
        app.stopService(Intent(app, MusicService::class.java))
        release()
    }

    /** Android put the service aside: lets go of the sound and the network, but keeps the list and the place in it. */
    fun rest(old: Player) {
        if (old !== player) return
        old.pause()
        old.stop()
    }

    private fun release() {
        player?.release()
        player = null
        queue = emptyList()
        _now.value = null
    }

    /** The extra headers for an address on the music server, none for others. */
    fun headersFor(url: String): Map<String, String> = _client.value?.requestHeaders(url).orEmpty()

    @OptIn(UnstableApi::class)
    private fun newPlayer(): ExoPlayer {
        val sound = AudioAttributes.Builder().setUsage(C.USAGE_MEDIA).setContentType(C.AUDIO_CONTENT_TYPE_MUSIC).build()
        return ExoPlayer.Builder(app)
            .setMediaSourceFactory(DefaultMediaSourceFactory(sources()))
            .setAudioAttributes(sound, /* handleAudioFocus = */ true)
            .setHandleAudioBecomingNoisy(true)
            .setWakeMode(C.WAKE_MODE_NETWORK)
            .build()
            .also { p ->
                p.addListener(object : Player.Listener {
                    override fun onEvents(player: Player, events: Player.Events) = show(p)
                    override fun onPlayerError(error: PlaybackException) {
                        // Not the error itself: it can hold the address, with the sign-in in it.
                        AppLog.w("A song didn't play: ${error.errorCodeName}")
                        val name = queue.getOrNull(p.currentMediaItemIndex)?.title
                        message.value = if (name == null) "Couldn't play the song." else "Couldn't play “$name”."
                    }
                })
            }
    }

    private fun show(p: ExoPlayer) {
        if (p !== player) return
        _now.value = queue.getOrNull(p.currentMediaItemIndex)?.let {
            val waiting = p.playWhenReady && p.playbackState == Player.STATE_BUFFERING
            MusicNow(it, p.isPlaying || waiting, waiting, p.hasNextMediaItem())
        }
    }

    /** Names songs and covers by their id: the real addresses hold the sign-in, and other apps can read these. */
    private fun item(song: MusicSong): MediaItem = MediaItem.Builder()
        .setMediaId(song.id)
        .setUri(address(SONG, song.id))
        .setMediaMetadata(
            MediaMetadata.Builder()
                .setTitle(song.title)
                .setArtist(song.artist)
                .setAlbumTitle(song.album)
                .setArtworkUri(song.cover?.let { address(COVER, it) })
                .setMediaType(MediaMetadata.MEDIA_TYPE_MUSIC)
                .build(),
        )
        .build()

    private fun address(kind: String, id: String): Uri = Uri.Builder().scheme(SCHEME).authority(kind).appendPath(id).build()

    /** Finds the real address for each connection. */
    @OptIn(UnstableApi::class)
    fun sources(): DataSource.Factory = ResolvingDataSource.Factory(DefaultDataSource.Factory(app, DefaultHttpDataSource.Factory().setUserAgent("Talewind"))) { spec ->
        val id = spec.uri.lastPathSegment.takeIf { spec.uri.scheme == SCHEME } ?: throw IOException("Not music")
        val isCover = spec.uri.authority == COVER
        if (PhoneSongs.has(id)) return@Factory spec.withUri(if (isCover) PhoneSongs.cover(id) else PhoneSongs.song(id))
        val from = _client.value ?: throw IOException("Signed out")
        val url = if (isCover) from.coverUrl(id) else from.streamUrl(id)
        spec.withUri(Uri.parse(url)).withAdditionalHeaders(from.requestHeaders(url))
    }

    private fun write(s: MusicSession) = JSONObject()
        .put("url", s.serverUrl).put("user", s.username).put("token", s.token).put("salt", s.salt)
        .put("headers", JSONArray(s.headers.flatMap { listOf(it.name, it.value) }))
        .toString()

    private fun load(): MusicSession? = runCatching {
        val j = JSONObject(Secrets.decrypt(prefs.getString(SESSION, null) ?: return null))
        val h = j.getJSONArray("headers")
        val headers = (0 until h.length() step 2).map { ServerHeader(h.getString(it), h.getString(it + 1)) }
        MusicSession(j.getString("url"), j.getString("user"), j.getString("token"), j.getString("salt"), headers)
    }.getOrNull()

    private companion object {
        const val SESSION = "session"
        const val ON_PHONE = "on_phone"
        const val SCHEME = "talewind-music"
        const val SONG = "song"
        const val COVER = "cover"
    }
}

/**
 * Keeps music going with the screen closed, and shows it in the notification and on the lock screen.
 * Only the app itself starts it, so headphones and cars that wake Talewind up still get the last book.
 */
class MusicService : MediaSessionService() {
    private var session: MediaSession? = null

    @OptIn(UnstableApi::class)
    override fun onCreate() {
        super.onCreate()
        val player = talewind.music.player ?: return stopSelf()
        session = MediaSession.Builder(this, player)
            // Two sessions of one app need different names.
            .setId("music")
            .setBitmapLoader(CacheBitmapLoader(DataSourceBitmapLoader(MoreExecutors.listeningDecorator(Executors.newSingleThreadExecutor()), talewind.music.sources())))
            .apply {
                packageManager.getLaunchIntentForPackage(packageName)?.let {
                    setSessionActivity(PendingIntent.getActivity(this@MusicService, 0, it, PendingIntent.FLAG_IMMUTABLE))
                }
            }
            .build()
            .also(::addSession)
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaSession? = session

    override fun onTaskRemoved(rootIntent: Intent?) {
        if (talewind.music.player?.isPlaying != true) stopSelf()
    }

    override fun onDestroy() {
        session?.run { release(); talewind.music.rest(player) }
        session = null
        super.onDestroy()
    }
}
