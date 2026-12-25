package app.talewind

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.provider.OpenableColumns
import uniffi.talewind_core.AudioFile
import uniffi.talewind_core.Book
import uniffi.talewind_core.Chapter
import uniffi.talewind_core.ServerTrack
import uniffi.talewind_core.playOrder
import uniffi.talewind_core.readChapters
import java.io.ByteArrayOutputStream
import java.io.File

/** Adds audio files to the library, keeping read access to them across restarts. Slow: run it off the main thread. */
object Importer {
    class Tags(val title: String?, val author: String?, val album: String?, val durationSecs: Double, val cover: ByteArray?)

    /** What the file picker offers. Phones that don't know .m4b call it a plain file. */
    val PICKABLE = arrayOf("audio/*", "video/*", "application/octet-stream")

    fun importFiles(context: Context, picked: List<Uri>, folder: Long?, onProgress: (Int) -> Unit): Int {
        val uris = picked.filter { isAudio(displayName(context, it), context.contentResolver.getType(it).orEmpty()) }
        val names = uris.map { displayName(context, it).substringBeforeLast('.') }
        var added = 0
        for (i in playOrder(names)) {
            val uri = uris[i.toInt()]
            runCatching {
                context.contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            addFile(context, uri, names[i.toInt()], readTags(context, uri), folder)
            onProgress(++added)
        }
        return added
    }

    /** The files of one book. Reads their chapters. */
    fun audioFiles(context: Context, files: List<Pair<Uri, String>>, tags: List<Tags>): List<AudioFile> = files.mapIndexed { i, (uri, name) ->
        val t = tags[i]
        // Many books give every part the book's own title: the file names tell them apart.
        val title = t.title?.takeIf { own -> tags.count { it.title == own } == 1 } ?: name.substringBeforeLast('.')
        AudioFile(uri.toString(), title, t.durationSecs, readFileChapters(context, uri.toString(), t.durationSecs))
    }

    /** Learns about a cloud book from its downloaded files, and returns them as the player needs them. */
    fun readDownloaded(context: Context, book: Book, downloaded: List<File>): List<ServerTrack> {
        val lib = context.library
        val files = lib.files(book.id)
        val local = downloaded.map(Uri::fromFile)
        val tags = local.map { readTags(context, it) }
        val read = audioFiles(context, local.mapIndexed { i, uri -> uri to files[i].title + "." }, tags).mapIndexed { i, f -> f.copy(uri = files[i].uri) }
        lib.setCloudDetails(book.id, tags[0].title, tags[0].author, read)
        Genres.ofFile(context.talewind, local.first())?.let { lib.noteGenre(book.id, it) }
        if (!Covers.has(context, book.id)) tags.firstNotNullOfOrNull { it.cover }?.let { Covers.save(context, book.id, it) }
        var start = 0.0
        return read.map { f -> ServerTrack(f.uri, start, f.durationSecs).also { start += f.durationSecs } }
    }

    /** Takes a picture from the book's folder as its cover, if it has none. */
    fun useImage(context: Context, bookId: Long, image: Uri) {
        if (Covers.has(context, bookId)) return
        runCatching { context.contentResolver.openInputStream(image)?.use { Covers.save(context, bookId, it.readBytes()) } }
    }

    fun addFile(context: Context, uri: Uri, name: String, tags: Tags, folder: Long?): Long {
        val lib = context.library
        val known = lib.books().any { it.uri == uri.toString() }
        val book = lib.addBook(tags.title ?: name, tags.author, uri.toString(), tags.durationSecs)
        if (known) return book.id
        if (folder != null) lib.moveItems(listOf(book.id), emptyList(), folder)
        lib.setChapters(book.id, readFileChapters(context, book.uri, tags.durationSecs))
        tags.cover?.let { Covers.save(context, book.id, it) }
        return book.id
    }

    fun readFileChapters(context: Context, uri: String, durationSecs: Double): List<Chapter> = runCatching {
        // The core closes the file.
        val fd = context.contentResolver.openFileDescriptor(Uri.parse(uri), "r")?.detachFd() ?: return emptyList()
        readChapters(fd, durationSecs)
    }.getOrDefault(emptyList())

    fun saveEmbeddedCover(context: Context, bookId: Long, uri: String) {
        readTags(context, Uri.parse(uri)).cover?.let { Covers.save(context, bookId, it) }
    }

    fun readTags(context: Context, uri: Uri): Tags {
        val r = MediaMetadataRetriever()
        return try {
            r.setDataSource(context, uri)
            fun tag(key: Int) = r.extractMetadata(key)?.trim()?.ifEmpty { null }
            Tags(
                title = tag(MediaMetadataRetriever.METADATA_KEY_TITLE),
                author = tag(MediaMetadataRetriever.METADATA_KEY_ARTIST) ?: tag(MediaMetadataRetriever.METADATA_KEY_ALBUMARTIST),
                album = tag(MediaMetadataRetriever.METADATA_KEY_ALBUM),
                durationSecs = (tag(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L) / 1000.0,
                cover = r.embeddedPicture ?: stillOf(r),
            )
        } catch (e: Exception) {
            Tags(null, null, null, 0.0, null)
        } finally {
            r.release()
        }
    }

    /** A moment from a video, a little way in as many start black. */
    private fun stillOf(r: MediaMetadataRetriever): ByteArray? {
        if (r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_HAS_VIDEO) != "yes") return null
        val ms = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0
        val frame = r.getFrameAtTime(ms * 1000 / 10) ?: return null
        return ByteArrayOutputStream().also { frame.compress(Bitmap.CompressFormat.JPEG, 85, it) }.toByteArray()
    }

    /** Or video, which plays too. */
    fun isAudio(name: String, mime: String) = mime.startsWith("audio/") ||
        name.substringAfterLast('.', "").lowercase() in setOf("m4b", "m4a", "mp3", "ogg", "opus", "flac", "aac", "wav", "mp4", "m4v", "mov", "mkv", "webm")

    fun displayName(context: Context, uri: Uri): String =
        context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
            if (it.moveToFirst()) it.getString(0) else null
        } ?: uri.lastPathSegment ?: "Untitled"
}
