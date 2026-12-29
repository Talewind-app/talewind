package app.talewind

import android.Manifest
import android.content.ContentUris
import android.content.Context
import android.content.pm.PackageManager
import android.database.Cursor
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import androidx.core.content.ContextCompat
import uniffi.talewind_core.MusicAlbum
import uniffi.talewind_core.MusicAlbumPage
import uniffi.talewind_core.MusicArtist
import uniffi.talewind_core.MusicClient
import uniffi.talewind_core.MusicFound
import uniffi.talewind_core.MusicOrder
import uniffi.talewind_core.MusicSong
import uniffi.talewind_core.PhoneMusic
import uniffi.talewind_core.PhoneSong
import java.io.IOException

/** Where music comes from. The calls can take a while, and those to a server can fail. */
interface MusicSource {
    fun artists(): List<MusicArtist>
    fun artistAlbums(artistId: String): List<MusicAlbum>
    fun albums(order: MusicOrder, page: UInt, limit: UInt): MusicAlbumPage
    fun songs(albumId: String): List<MusicSong>
    fun search(query: String): MusicFound

    /** Null when there can be too many to list. */
    fun allSongs(): List<MusicSong>?
}

class ServerMusic(private val from: MusicClient) : MusicSource {
    override fun artists() = from.artists()
    override fun artistAlbums(artistId: String) = from.artistAlbums(artistId)
    override fun albums(order: MusicOrder, page: UInt, limit: UInt) = from.albums(order, page, limit)
    override fun songs(albumId: String) = from.songs(albumId)
    override fun search(query: String) = from.search(query)
    override fun allSongs() = null
}

/** The music files that Android knows about, read when they're first needed. */
class PhoneSongs(private val app: TalewindApp) : MusicSource {
    private val from: PhoneMusic by lazy { app.library.phoneMusic(read()) }

    override fun artists() = from.artists()
    override fun artistAlbums(artistId: String) = from.artistAlbums(artistId)
    override fun albums(order: MusicOrder, page: UInt, limit: UInt) = from.albums(order, page, limit)
    override fun songs(albumId: String) = from.songs(albumId)
    override fun search(query: String) = from.search(query)
    override fun allSongs() = from.allSongs()

    private fun read(): List<PhoneSong> {
        // Android 11 has more to tell.
        val more = if (Build.VERSION.SDK_INT >= 30) arrayOf(MediaStore.Audio.Media.ALBUM_ARTIST) else emptyArray()
        @Suppress("DEPRECATION") val path = MediaStore.Audio.Media.DATA
        val columns = arrayOf(
            MediaStore.Audio.Media._ID, path, MediaStore.Audio.Media.TITLE, MediaStore.Audio.Media.ARTIST, MediaStore.Audio.Media.ALBUM,
            MediaStore.Audio.Media.ALBUM_ID, MediaStore.Audio.Media.TRACK, MediaStore.Audio.Media.YEAR, MediaStore.Audio.Media.DURATION,
            MediaStore.Audio.Media.DATE_ADDED, MediaStore.Audio.Media.MIME_TYPE,
        ) + more
        // Leaves out ringtones, podcasts and what's in the Audiobooks folder.
        val rows = app.contentResolver.query(SONGS, columns, "${MediaStore.Audio.Media.IS_MUSIC} != 0", null, null)
            ?: throw IOException("Android didn't list the music.")
        return rows.use { c ->
            buildList {
                while (c.moveToNext()) add(
                    PhoneSong(
                        id = c.getLong(0), path = c.getString(1).orEmpty(), title = c.getString(2), artist = c.getString(3),
                        albumArtist = if (more.isEmpty()) null else c.getString(11), album = c.getString(4), albumId = c.getLong(5),
                        track = c.number(6), year = c.number(7), durationSecs = c.getLong(8) / 1000.0, addedAt = c.getLong(9), mimeType = c.getString(10),
                    ),
                )
            }
        }
    }

    private fun Cursor.number(column: Int) = getInt(column).takeIf { it > 0 }?.toUInt()

    companion object {
        private val SONGS: Uri = MediaStore.Audio.Media.EXTERNAL_CONTENT_URI
        private const val PREFIX = "phone:"

        val PERMISSION = if (Build.VERSION.SDK_INT >= 33) Manifest.permission.READ_MEDIA_AUDIO else Manifest.permission.READ_EXTERNAL_STORAGE

        fun allowed(context: Context) = ContextCompat.checkSelfPermission(context, PERMISSION) == PackageManager.PERMISSION_GRANTED

        fun has(id: String) = id.startsWith(PREFIX)

        /** The file of a song on the phone. */
        fun song(id: String): Uri = ContentUris.withAppendedId(SONGS, id.removePrefix(PREFIX).toLong())

        /** The picture of an album on the phone. There may be none. */
        fun cover(id: String): Uri = ContentUris.withAppendedId(Uri.parse("content://media/external/audio/albumart"), id.removePrefix(PREFIX).toLong())
    }
}
