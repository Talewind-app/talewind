package app.talewind

import android.app.Activity
import android.content.ClipData
import android.content.ContentResolver
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.provider.OpenableColumns
import androidx.core.content.IntentCompat
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import uniffi.talewind_core.Book
import uniffi.talewind_core.playOrder
import java.io.File
import java.io.IOException

/**
 * Audio files that other apps open with Talewind or share with it. Most apps only lend a file for a moment,
 * so Talewind keeps a copy of those, for as long as the book is in the library.
 */
class OpenedFiles(private val app: TalewindApp) {
    // Not backed up, like downloads.
    private val root = File(app.noBackupFilesDir, "opened")
    private val oneAtATime = Mutex()

    /** What to show while files are being added. */
    val progress = MutableStateFlow<String?>(null)
    val message = MutableStateFlow<String?>(null)

    /** The book to open in the player, once it's in the library. */
    val toPlay = MutableStateFlow<Long?>(null)

    /** Whether there are any copies. */
    val any get() = !root.list().isNullOrEmpty()

    /** Whether the book plays from a copy, which goes when the book does. */
    fun isCopy(book: Book) = book.server == null && book.uri.removePrefix("volume:").startsWith("file:")

    fun sizeOf(book: Book): Long = app.library.files(book.id).map { Uri.parse(it.uri) }.filter { it.scheme == ContentResolver.SCHEME_FILE }.sumOf { File(it.path!!).length() }

    private class NoRoom : Exception()

    fun add(uris: List<Uri>, play: Boolean) = app.backgroundScope.launch {
        oneAtATime.withLock {
            try {
                val audio = uris.filter { Importer.isAudio(Importer.displayName(app, it), app.contentResolver.getType(it).orEmpty()) }
                val names = audio.map { Importer.displayName(app, it).substringBeforeLast('.') }
                val ids = playOrder(names).map { addOne(audio[it.toInt()], names[it.toInt()]) }
                when {
                    ids.isEmpty() -> message.value = "That isn't an audio file Talewind can play."
                    play -> toPlay.value = ids.first()
                    else -> message.value = if (ids.size == 1) "Added “${app.library.book(ids[0])?.title}” to your library." else "Added ${ids.size} books to your library."
                }
            } catch (e: NoRoom) {
                message.value = "There isn't enough space on your phone to add this."
            } catch (e: Exception) {
                message.value = "Couldn't read the file. Try adding it with the + button in your library."
            } finally {
                progress.value = null
                app.libraryChanged()
                Genres.look(app)
            }
        }
    }

    /** Deletes the copies of books that are no longer in the library. */
    fun cleanUp() = app.backgroundScope.launch {
        oneAtATime.withLock {
            val files = root.listFiles().orEmpty()
            if (files.isEmpty()) return@withLock
            val known = app.library.knownFiles().toHashSet()
            files.filter { Uri.fromFile(it).toString() !in known }.forEach { it.delete() }
        }
    }

    private fun addOne(uri: Uri, name: String): Long {
        inLibrary(uri)?.let { return it }
        val kept = if (app.contentResolver.persistedUriPermissions.any { it.uri == uri && it.isReadPermission }) uri else Uri.fromFile(copy(uri))
        return Importer.addFile(app, kept, name, Importer.readTags(app, kept), null)
    }

    /** The same file can have another address in each app: its name and size tell. */
    private fun inLibrary(uri: Uri): Long? {
        val name = Importer.displayName(app, uri)
        val size = sizeOf(uri) ?: return null
        val books = app.library.books().filter { it.server == null && !it.cloud && !it.isVolume }
        return books.firstOrNull { b ->
            val own = Uri.parse(b.uri)
            own == uri || own.lastPathSegment?.substringAfterLast('/')?.let { it == name || b.uri.startsWith("file:") && it.substringAfter('-') == name } == true && sizeOf(own) == size
        }?.id
    }

    private fun sizeOf(uri: Uri): Long? = runCatching {
        if (uri.scheme == ContentResolver.SCHEME_FILE) return File(uri.path!!).length()
        app.contentResolver.query(uri, arrayOf(OpenableColumns.SIZE), null, null, null)?.use {
            if (it.moveToFirst() && !it.isNull(0)) it.getLong(0).takeIf { n -> n > 0 } else null
        }
    }.getOrNull()

    private fun copy(uri: Uri): File {
        root.mkdirs()
        val name = Importer.displayName(app, uri)
        val size = sizeOf(uri)
        if (size != null && size > root.usableSpace - ROOM_LEFT) throw NoRoom()
        progress.value = "Copying “$name”…"
        val part = File(root, "copying")
        try {
            val from = app.contentResolver.openInputStream(uri) ?: throw IOException()
            from.use { input ->
                part.outputStream().use { out ->
                    val buffer = ByteArray(1 shl 18)
                    var done = 0L
                    var shown = -1L
                    while (true) {
                        val n = input.read(buffer)
                        if (n < 0) break
                        out.write(buffer, 0, n)
                        done += n
                        if (done shr 24 != shown) {
                            shown = done shr 24
                            if (root.usableSpace < ROOM_LEFT) throw NoRoom()
                            if (size != null) progress.value = "Copying “$name”… ${done * 100 / size}%"
                        }
                    }
                }
            }
            // The other app chooses the name, so it can't be a path. The number keeps two files of one name apart.
            val safe = name.map { if (it == '/' || it == '\\' || it.code < 32) '_' else it }.joinToString("").takeLast(80)
            val file = generateSequence(0) { it + 1 }.map { File(root, "$it-$safe") }.first { !it.exists() }
            if (!part.renameTo(file)) throw IOException()
            return file
        } finally {
            part.delete()
        }
    }
}

/** Takes files from other apps and hands them to the main screen. That one stays closed to other apps. */
class OpenAudioActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Other apps must not have Talewind open its own private files.
        val uris = urisOf(intent).filter { it.scheme == ContentResolver.SCHEME_CONTENT && it.authority?.startsWith(packageName) == false }.distinct()
        val play = intent.action == Intent.ACTION_VIEW
        for (uri in uris) runCatching { contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION) }
        val open = Intent(this, MainActivity::class.java).setAction(if (play) PLAY else ADD)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        if (uris.isNotEmpty()) {
            open.clipData = ClipData.newRawUri("", uris[0]).apply { uris.drop(1).forEach { addItem(ClipData.Item(it)) } }
            // The other app lends the files to this screen, and this passes them on to the next.
            open.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        try {
            startActivity(open)
        } catch (e: SecurityException) {
            talewind.opened.message.value = "The other app didn't let Talewind read the file."
            startActivity(Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        }
        finish()
    }

    private fun urisOf(i: Intent): List<Uri> = when (i.action) {
        Intent.ACTION_VIEW -> listOfNotNull(i.data)
        Intent.ACTION_SEND -> listOfNotNull(IntentCompat.getParcelableExtra(i, Intent.EXTRA_STREAM, Uri::class.java))
        Intent.ACTION_SEND_MULTIPLE -> IntentCompat.getParcelableArrayListExtra(i, Intent.EXTRA_STREAM, Uri::class.java).orEmpty()
        else -> emptyList()
    }

    companion object {
        const val PLAY = "app.talewind.PLAY_FILES"
        const val ADD = "app.talewind.ADD_FILES"

        fun handle(app: TalewindApp, i: Intent) {
            if (i.action != PLAY && i.action != ADD) return
            // Coming back from the recent apps brings the same files again.
            if (i.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY != 0) return
            val clip = i.clipData
            app.opened.add((0 until (clip?.itemCount ?: 0)).mapNotNull { clip?.getItemAt(it)?.uri }, play = i.action == PLAY)
        }
    }
}
