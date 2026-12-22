package app.talewind

import android.content.Context
import android.content.Intent
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import android.provider.OpenableColumns
import uniffi.talewind_core.AudioFile
import uniffi.talewind_core.Chapter
import uniffi.talewind_core.isOneBook
import uniffi.talewind_core.playOrder
import uniffi.talewind_core.readChapters

/** Adds audio files to the library, keeping read access to them across restarts. Slow: run it off the main thread. */
object Importer {
    private class Tags(val title: String?, val author: String?, val album: String?, val durationSecs: Double, val cover: ByteArray?)

    private class Doc(val uri: Uri, val id: String, val name: String, val mime: String)

    /** What the file picker offers. Phones that don't know .m4b call it a plain file. */
    val PICKABLE = arrayOf("audio/*", "video/mp4", "application/octet-stream")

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

    /**
     * Adds a folder from the phone. Files that are the parts of one book become a volume; anything
     * else becomes a library folder with a book per file.
     */
    fun importFolder(context: Context, tree: Uri, folder: Long?, onProgress: (Int) -> Unit): Int {
        context.contentResolver.takePersistableUriPermission(tree, Intent.FLAG_GRANT_READ_URI_PERMISSION)
        val id = DocumentsContract.getTreeDocumentId(tree)
        val root = DocumentsContract.buildDocumentUriUsingTree(tree, id)
        val counter = Counter(onProgress)
        addFolder(context, tree, id, displayName(context, root), folder, counter)
        return counter.count
    }

    private class Counter(private val onProgress: (Int) -> Unit) {
        var count = 0
            private set
        fun add() = onProgress(++count)
    }

    private fun addFolder(context: Context, tree: Uri, docId: String, name: String, parent: Long?, counter: Counter) {
        val children = children(context, tree, docId)
        val folders = children.filter { it.mime == Document.MIME_TYPE_DIR }
        val unsorted = children.filter { isAudio(it.name, it.mime) }
        val audio = playOrder(unsorted.map { it.name }).map { unsorted[it.toInt()] }
        val image = children.filter { it.mime.startsWith("image/") }.let { all ->
            all.firstOrNull { it.name.startsWith("cover", ignoreCase = true) || it.name.startsWith("folder", ignoreCase = true) } ?: all.firstOrNull()
        }
        val lib = context.library
        val tags = audio.map { d -> readTags(context, d.uri).also { counter.add() } }

        val parts = isOneBook(audio.map { it.name }, tags.map { it.album.orEmpty() })
        if (parts && folders.isEmpty()) {
            addVolume(context, name, audio, tags, image, parent)
            return
        }
        if (audio.isEmpty() && folders.isEmpty()) return
        // A folder around a single book adds nothing.
        val into = if (folders.isEmpty() && audio.size == 1) {
            parent
        } else {
            lib.shelfFolder(name, parent) ?: lib.createFolder(name, parent)
        }
        if (parts) {
            addVolume(context, name, audio, tags, image, into)
        } else {
            audio.forEachIndexed { i, d ->
                val bookId = addFile(context, d.uri, d.name.substringBeforeLast('.'), tags[i], into)
                if (audio.size == 1) useFolderImage(context, bookId, image)
            }
        }
        for (f in playOrder(folders.map { it.name }).map { folders[it.toInt()] }) addFolder(context, tree, f.id, f.name, into, counter)
    }

    private fun addVolume(context: Context, name: String, audio: List<Doc>, tags: List<Tags>, image: Doc?, folder: Long?) {
        val files = audio.mapIndexed { i, d ->
            val t = tags[i]
            // Many books give every part the book's own title: the file names tell them apart.
            val title = t.title?.takeIf { own -> tags.count { it.title == own } == 1 } ?: d.name.substringBeforeLast('.')
            AudioFile(d.uri.toString(), title, t.durationSecs, readFileChapters(context, d.uri.toString(), t.durationSecs))
        }
        val book = context.library.addVolume(tags[0].album?.ifBlank { null } ?: name, tags[0].author, files, folder)
        tags.firstNotNullOfOrNull { it.cover }?.let { Covers.save(context, book.id, it) }
        useFolderImage(context, book.id, image)
    }

    private fun useFolderImage(context: Context, bookId: Long, image: Doc?) {
        if (image == null || Covers.has(context, bookId)) return
        runCatching { context.contentResolver.openInputStream(image.uri)?.use { Covers.save(context, bookId, it.readBytes()) } }
    }

    private fun addFile(context: Context, uri: Uri, name: String, tags: Tags, folder: Long?): Long {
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

    private fun readTags(context: Context, uri: Uri): Tags {
        val r = MediaMetadataRetriever()
        return try {
            r.setDataSource(context, uri)
            fun tag(key: Int) = r.extractMetadata(key)?.trim()?.ifEmpty { null }
            Tags(
                title = tag(MediaMetadataRetriever.METADATA_KEY_TITLE),
                author = tag(MediaMetadataRetriever.METADATA_KEY_ARTIST) ?: tag(MediaMetadataRetriever.METADATA_KEY_ALBUMARTIST),
                album = tag(MediaMetadataRetriever.METADATA_KEY_ALBUM),
                durationSecs = (tag(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L) / 1000.0,
                cover = r.embeddedPicture,
            )
        } catch (e: Exception) {
            Tags(null, null, null, 0.0, null)
        } finally {
            r.release()
        }
    }

    private fun isAudio(name: String, mime: String) = mime.startsWith("audio/") ||
        name.substringAfterLast('.', "").lowercase() in setOf("m4b", "m4a", "mp3", "ogg", "opus", "flac", "aac", "wav", "mp4")

    private fun children(context: Context, tree: Uri, docId: String): List<Doc> {
        val columns = arrayOf(Document.COLUMN_DOCUMENT_ID, Document.COLUMN_DISPLAY_NAME, Document.COLUMN_MIME_TYPE)
        val uri = DocumentsContract.buildChildDocumentsUriUsingTree(tree, docId)
        return context.contentResolver.query(uri, columns, null, null, null)?.use { c ->
            buildList {
                while (c.moveToNext()) {
                    val id = c.getString(0)
                    add(Doc(DocumentsContract.buildDocumentUriUsingTree(tree, id), id, c.getString(1) ?: "Untitled", c.getString(2) ?: ""))
                }
            }
        } ?: emptyList()
    }

    private fun displayName(context: Context, uri: Uri): String =
        context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
            if (it.moveToFirst()) it.getString(0) else null
        } ?: uri.lastPathSegment ?: "Untitled"
}

/** The folder already called `name` at this level, so importing the same folder twice doesn't double it. */
private fun uniffi.talewind_core.BookLibrary.shelfFolder(name: String, parent: Long?): Long? =
    shelf(parent, uniffi.talewind_core.SortBy.TITLE, uniffi.talewind_core.BookFilter.ALL, "").folders.firstOrNull { it.name == name }?.id
