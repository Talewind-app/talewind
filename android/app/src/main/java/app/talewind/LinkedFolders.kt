package app.talewind

import android.content.Intent
import android.net.Uri
import android.os.SystemClock
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import uniffi.talewind_core.AudioFile
import uniffi.talewind_core.Folder
import uniffi.talewind_core.LinkedFolder
import uniffi.talewind_core.NamedFile
import uniffi.talewind_core.SeenEntry
import uniffi.talewind_core.isOneBook
import uniffi.talewind_core.isOneBookByName
import uniffi.talewind_core.playOrder
import java.io.IOException

/** The library folder that holds what was found in a linked folder. */
data class LinkedShelf(val folder: Folder, val cloud: Boolean)

/**
 * Folders that Talewind keeps checking for new books. They come from Android's folder picker, so they
 * can be on the phone or in any app that shares its folders there, such as a cloud storage app.
 *
 * Files that are the parts of one book become a volume; anything else becomes a library folder with
 * a book per file.
 */
class LinkedFolders(private val app: TalewindApp) {
    private val lib = app.library
    private val oneAtATime = Mutex()

    private val _folders = MutableStateFlow(lib.linkedFolders())
    val folders: StateFlow<List<LinkedFolder>> = _folders

    /** Books found so far in a check the person is waiting for. */
    private val _progress = MutableStateFlow<Progress?>(null)
    val progress: StateFlow<Progress?> = _progress

    class Progress(val found: Int, val cloud: Boolean)

    /** Why a folder couldn't be checked the last time, by its id. */
    private val _problems = MutableStateFlow<Map<Long, String>>(emptyMap())
    val problems: StateFlow<Map<Long, String>> = _problems

    /** Something to tell the person, shown once. */
    val message = MutableStateFlow<String?>(null)

    @Volatile private var removing: Long? = null

    private class Removed : Exception()

    @Volatile private var stopping = false

    private class Stopped : Exception()

    /** The message is for the person. */
    private class CloudProblem(message: String) : IOException(message)

    /** Links a folder the person picked and adds its books, to the library folder `into` or the top level. */
    fun add(tree: Uri, into: Long?) {
        app.backgroundScope.launch {
            val link = try {
                // Talewind's own provider needs no permission, and Android has none to keep for it.
                if (tree.authority != CloudProvider.AUTHORITY) {
                    app.contentResolver.takePersistableUriPermission(tree, Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
                val root = DocumentsContract.buildDocumentUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree))
                val name = runCatching { Importer.displayName(app, root) }.getOrNull() ?: "Audiobooks"
                lib.linkFolder(tree.toString(), name, tree.authority !in ON_PHONE, into)
            } catch (e: SecurityException) {
                message.value = "The app this folder is in doesn't let Talewind keep using it."
                return@launch
            }
            _folders.value = lib.linkedFolders()
            checkAll(listOf(link), asked = true)
            replaceLost(link)
        }
    }

    /** After a restore on another phone, the folder with this name that can't be opened any more is the same one. */
    private suspend fun replaceLost(link: LinkedFolder) = oneAtATime.withLock {
        val allowed = app.contentResolver.persistedUriPermissions.filter { it.isReadPermission }.map { it.uri.toString() }
        val lost = lib.linkedFolders().filter { it.id != link.id && it.name == link.name && Uri.parse(it.uri).authority != CloudProvider.AUTHORITY && it.uri !in allowed }
        for (old in lost) {
            lib.unlinkFolder(old.id, false)
            _problems.update { it - old.id }
        }
        if (lost.isNotEmpty()) _folders.value = lib.linkedFolders()
    }

    /** The library folders made for linked folders. The library screen keeps them in a menu of their own. */
    fun shelves(): List<LinkedShelf> = lib.linkedFolders().mapNotNull { link ->
        val tree = Uri.parse(link.uri)
        val top = DocumentsContract.buildDocumentUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree)).toString()
        lib.seenFolder(link.id, top)?.let(lib::folder)?.let { LinkedShelf(it, link.cloud) }
    }.distinctBy { it.folder.id }

    /** Ends the check that's going on. The books it found stay. */
    fun stop() {
        stopping = true
        _progress.value = null
    }

    /** Looks for new books. Unless it's `asked` for, only in folders that weren't checked just now, or today for the cloud. */
    fun check(asked: Boolean) {
        app.backgroundScope.launch {
            val now = System.currentTimeMillis() / 1000
            // Every folder inside a cloud folder is another question over the internet.
            val due = lib.linkedFolders().filter { asked || (it.checkedAt ?: 0) < now - if (it.cloud) CHECK_CLOUD_EVERY_SECS else CHECK_EVERY_SECS }
            if (due.isNotEmpty()) checkAll(due, asked)
        }
    }

    /** Stops checking a folder. Its books go too, or stay and keep playing from where they are. */
    fun remove(link: LinkedFolder, withBooks: Boolean) {
        app.backgroundScope.launch {
            removing = link.id
            oneAtATime.withLock {
                val removed = lib.unlinkFolder(link.id, withBooks)
                removing = null
                removed.forEach { id ->
                    unload(id)
                    Covers.delete(app, id)
                    app.downloads.forget(id)
                }
                if (withBooks) runCatching { app.contentResolver.releasePersistableUriPermission(Uri.parse(link.uri), Intent.FLAG_GRANT_READ_URI_PERMISSION) }
            }
            _problems.update { it - link.id }
            _folders.value = lib.linkedFolders()
            app.libraryChanged()
        }
    }

    private suspend fun checkAll(links: List<LinkedFolder>, asked: Boolean) = oneAtATime.withLock {
        stopping = false
        var found = 0
        var stopped = false
        var problem: String? = null
        var shownAt = SystemClock.elapsedRealtime()
        for (link in links) {
            // A first look that was cut short can go on by itself, and is worth showing too.
            val show = { if ((asked || link.checkedAt == null) && !stopping) _progress.value = Progress(found, link.cloud) }
            show()
            val scan = Scan(link) {
                found++
                show()
                // A big folder takes minutes, so its books show up along the way.
                if (SystemClock.elapsedRealtime() - shownAt > SHOW_EVERY_MS) {
                    shownAt = SystemClock.elapsedRealtime()
                    app.libraryChanged()
                }
            }
            try {
                scan.run()
                lib.setLinkChecked(link.id, System.currentTimeMillis() / 1000)
                _problems.update { it - link.id }
            } catch (e: Removed) {
                continue
            } catch (e: Stopped) {
                // Counts as checked, or it would start again the next time the app opens.
                lib.setLinkChecked(link.id, System.currentTimeMillis() / 1000)
                stopped = true
                break
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // Providers are other apps: whatever goes wrong in them ends up here.
                AppLog.w("Couldn't read all of linked folder ${link.id}", e)
                val why = when (e) {
                    is SecurityException -> "Talewind can no longer open “${link.name}”. Add it again."
                    is CloudProblem -> "Couldn't read all of “${link.name}”. ${e.message}"
                    else -> "Couldn't read all of “${link.name}”."
                }
                _problems.update { it + (link.id to why) }
                problem = why
            }
        }
        _progress.value = null
        _folders.value = lib.linkedFolders()
        if (found > 0 || asked) app.libraryChanged()
        if (found > 0) Genres.look(app)
        if (stopped) {
            message.value = "Stopped. “Check for new books” in the settings finds the rest."
        } else if (asked) message.value = problem ?: if (found == 0) "No new books found." else (if (found == 1) "Added 1 book." else "Added $found books.") + if (shelves().isNotEmpty()) " Find them under “Folders”." else ""
    }

    /** The player belongs to the main thread. */
    private suspend fun unload(bookId: Long) = withContext(Dispatchers.Main) { app.unloadBook?.invoke(bookId) }

    /** One look through a linked folder. */
    private inner class Scan(private val link: LinkedFolder, private val onBook: () -> Unit) {
        private val tree = Uri.parse(link.uri)
        private val seen = lib.seenEntries(link.id).associate { it.uri to it.folderId }
        private val known = lib.knownFiles().toHashSet()

        suspend fun run() {
            val id = DocumentsContract.getTreeDocumentId(tree)
            val top = Doc(DocumentsContract.buildDocumentUriUsingTree(tree, id), id, link.name, Document.MIME_TYPE_DIR)
            look(top, null, children(top))
        }

        private fun stopIfRemoved() {
            if (removing == link.id) throw Removed()
            if (stopping) throw Stopped()
        }

        /** A library folder for a folder found here, made only once a book needs it. */
        private inner class Place(private val dir: Doc, private val around: Place?) {
            val id: Long by lazy {
                val parent = around?.id ?: link.folderId?.takeIf { lib.folder(it) != null }
                val made = seen[dir.uri.toString()] ?: lib.folderNamed(dir.name, parent) ?: lib.createFolder(dir.name, parent)
                lib.markSeen(link.id, listOf(SeenEntry(dir.uri.toString(), made)))
                made
            }
        }

        private suspend fun look(dir: Doc, around: Place?, children: List<Doc>) {
            stopIfRemoved()
            val folders = children.filter { it.mime == Document.MIME_TYPE_DIR }.inPlayOrder()
            val audio = children.filter { Importer.isAudio(it.name, it.mime) }.inPlayOrder()
            val place = Place(dir, around)
            if (audio.any { it.uri.toString() !in seen }) {
                val image = children.filter { it.mime.startsWith("image/") }.let { all ->
                    all.firstOrNull { it.name.startsWith("cover", ignoreCase = true) || it.name.startsWith("folder", ignoreCase = true) } ?: all.firstOrNull()
                }
                addBooks(dir, audio, image, around, if (folders.isEmpty()) null else place, place)
                lib.markSeen(link.id, audio.map { SeenEntry(it.uri.toString(), null) })
            }
            if (audio.isNotEmpty()) {
                val pdfs = children.filter { it.mime == "application/pdf" || it.name.endsWith(".pdf", ignoreCase = true) }
                if (pdfs.isNotEmpty()) lib.notePdfsBeside(audio.map { it.named() }, pdfs.map { it.named() })
            }
            val cues = children.filter { it.name.endsWith(".cue", ignoreCase = true) }
            if (audio.isNotEmpty() && cues.isNotEmpty() && lib.hasNewCues(cues.map { it.uri.toString() })) {
                lib.noteCuesBeside(audio.map { it.named() }, cues.mapNotNull { readCue(app, it.uri, it.name) })
            }
            // Most of the time goes into waiting for answers, so a few folders are asked for together.
            for (some in folders.chunked(AT_ONCE)) {
                val inside = coroutineScope { some.map { async { children(it) } }.awaitAll() }
                some.zip(inside).forEach { (f, docs) -> look(f, place, docs) }
            }
        }

        /** `mixed` is the place for a book whose files share their folder with other folders. */
        private suspend fun addBooks(dir: Doc, audio: List<Doc>, image: Doc?, around: Place?, mixed: Place?, own: Place) {
            if (link.cloud) lib.moveToCloud(audio.map { it.uri.toString() }.filter { it !in seen && it in known })
            val new = audio.filter { it.uri.toString().let { uri -> uri !in seen && uri !in known } }
            if (new.isEmpty()) return
            val names = audio.map { it.name }
            val tags = if (link.cloud) null else audio.map { Importer.readTags(app, it.uri) }
            val parts = if (tags == null) isOneBookByName(names) else isOneBook(names, tags.map { it.album.orEmpty() })
            // A folder around a single book adds nothing.
            val outside = { if (mixed != null) mixed.id else around?.id ?: link.folderId?.takeIf { lib.folder(it) != null } }

            if (parts) {
                val files = if (tags == null) audio.map { it.unread() } else Importer.audioFiles(app, audio.map { it.uri to it.name }, tags)
                if (new.size == audio.size) {
                    val book = if (tags == null) {
                        lib.addCloudBook(dir.name, files, outside())
                    } else {
                        lib.addVolume(tags[0].album?.ifBlank { null } ?: dir.name, tags[0].author, files, outside())
                    }
                    tags?.firstNotNullOfOrNull { it.cover }?.let { Covers.save(app, book.id, it) }
                    cover(book.id, image)
                    onBook()
                    return
                }
                // The rest of a book that was still being copied. Of a removed book, nothing comes back.
                val book = lib.bookWithin(audio.map { it.uri.toString() }) ?: return
                if (lib.files(book.id).size == audio.size - new.size) {
                    unload(book.id)
                    lib.setFiles(book.id, files)
                    if (book.cloud) app.downloads.forget(book.id)
                    onBook()
                    return
                }
            }
            val into = if (audio.size == 1) outside() else own.id
            for (d in new) {
                stopIfRemoved()
                val id = if (tags == null) {
                    lib.addCloudBook(d.name.substringBeforeLast('.'), listOf(d.unread()), into).id
                } else {
                    Importer.addFile(app, d.uri, d.name.substringBeforeLast('.'), tags[audio.indexOf(d)], into)
                }
                if (audio.size == 1) cover(id, image)
                onBook()
            }
        }

        private fun cover(bookId: Long, image: Doc?) {
            if (image == null) return
            if (link.cloud) lib.setCloudCover(bookId, image.uri.toString()) else Importer.useImage(app, bookId, image.uri)
        }

        /** Lists a folder. Throws if the provider can't, so that a half-read folder isn't taken for the whole one. */
        private suspend fun children(dir: Doc): List<Doc> {
            // One lost answer shouldn't end the look through a folder of thousands. Our own drives try again themselves.
            if (link.cloud && tree.authority != CloudProvider.AUTHORITY) repeat(2) {
                try {
                    return list(dir.id)
                } catch (e: IOException) {
                    stopIfRemoved()
                    delay(3_000)
                }
            }
            return list(dir.id)
        }

        private suspend fun list(docId: String): List<Doc> {
            val columns = arrayOf(Document.COLUMN_DOCUMENT_ID, Document.COLUMN_DISPLAY_NAME, Document.COLUMN_MIME_TYPE)
            val uri = DocumentsContract.buildChildDocumentsUriUsingTree(tree, docId)
            val giveUpAt = SystemClock.elapsedRealtime() + LISTING_TIMEOUT_MS
            while (true) {
                val cursor = app.contentResolver.query(uri, columns, null, null, null) ?: throw IOException("No answer")
                cursor.use { c ->
                    // Cloud apps may answer with what they have, even an error, while they fetch the rest.
                    if (c.extras?.getBoolean(DocumentsContract.EXTRA_LOADING) != true) {
                        c.extras?.getString(DocumentsContract.EXTRA_ERROR)?.let { throw if (tree.authority == CloudProvider.AUTHORITY) CloudProblem(it) else IOException(it) }
                        return buildList {
                            while (c.moveToNext()) {
                                val id = c.getString(0)
                                add(Doc(DocumentsContract.buildDocumentUriUsingTree(tree, id), id, c.getString(1) ?: "Untitled", c.getString(2) ?: ""))
                            }
                        }
                    }
                }
                if (SystemClock.elapsedRealtime() > giveUpAt) throw IOException("Took too long")
                stopIfRemoved()
                delay(500)
            }
        }
    }

    private class Doc(val uri: Uri, val id: String, val name: String, val mime: String) {
        fun named() = NamedFile(uri.toString(), name)
        fun unread() = AudioFile(uri.toString(), name.substringBeforeLast('.'), 0.0, emptyList())
    }

    private fun List<Doc>.inPlayOrder() = playOrder(map { it.name }).map { this[it.toInt()] }

    private companion object {
        /** Android's own storage: files there open as they are. Everything else is downloaded first. */
        val ON_PHONE = setOf(
            "com.android.externalstorage.documents",
            "com.android.providers.downloads.documents",
            "com.android.providers.media.documents",
        )
        const val CHECK_EVERY_SECS = 15 * 60
        const val CHECK_CLOUD_EVERY_SECS = 24 * 60 * 60
        const val SHOW_EVERY_MS = 5_000
        const val AT_ONCE = 6
        const val LISTING_TIMEOUT_MS = 60_000
    }
}
