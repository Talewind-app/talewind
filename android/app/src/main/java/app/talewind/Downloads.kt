package app.talewind

import android.content.Context
import android.net.Uri
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import uniffi.talewind_core.Book
import uniffi.talewind_core.ServerTrack
import java.io.File
import java.util.concurrent.TimeUnit

sealed interface DownloadState {
    /** For its turn, or for a network it may use. */
    data object Waiting : DownloadState

    /** It broke off, and goes on by itself in a moment. */
    data object Retrying : DownloadState
    data class Running(val fraction: Float) : DownloadState
    data object Done : DownloadState
    data class Failed(val why: String) : DownloadState
}

/** How hard a download may work, so it never costs the person the sound of the book that's playing. */
enum class DownloadPace {
    /** Nothing is playing. */
    FULL,

    /** Something is playing. A slow phone can't keep the sound going next to a download at full speed. */
    GENTLE,

    /** The player is waiting for the server, or nearly, and needs the connection for itself. */
    HOLD,
}

/**
 * Server and cloud books kept on the phone. Each has a directory, whose files say how far it got, so downloads
 * carry on after the app or the phone restarts:
 * `wanted` while it's to be downloaded, `tracks` once it's known what's in it, `0.part` for a
 * file underway, `0` for a finished one, `tries` for how often a cloud file broke off, `done` when they all are, and `failed` with the reason.
 */
class Downloads(private val context: Context) {
    // Not backed up: books would use up the space Android gives an app's backup.
    private val root = File(context.noBackupFilesDir, "downloads")
    private val skipped = context.getSharedPreferences("downloads", Context.MODE_PRIVATE)
    private val _states = MutableStateFlow<Map<Long, DownloadState>>(emptyMap())
    val states: StateFlow<Map<Long, DownloadState>> = _states

    /** Kept up to date by the player. */
    val pace = MutableStateFlow(DownloadPace.FULL)

    init {
        val lib = context.library
        val found = HashMap<Long, DownloadState>()
        for (dir in root.listFiles().orEmpty()) {
            val id = dir.name.toLongOrNull()
            // Left behind when the app was stopped while it removed a book.
            if (id == null || lib.book(id)?.downloadable != true) dir.deleteRecursively() else read(id)?.let { found[id] = it }
        }
        _states.value = found
    }

    fun dir(bookId: Long) = File(root, "$bookId")

    private fun read(bookId: Long): DownloadState? {
        val d = dir(bookId)
        return when {
            File(d, "done").exists() -> DownloadState.Done
            File(d, "wanted").exists() -> DownloadState.Waiting
            File(d, "failed").exists() -> DownloadState.Failed(File(d, "failed").readText())
            else -> null
        }
    }

    fun set(bookId: Long, state: DownloadState) = _states.update { it + (bookId to state) }

    fun isWanted(bookId: Long) = File(dir(bookId), "wanted").exists()

    /** The next book to download, first come first served. */
    fun next(): Long? = root.listFiles().orEmpty().mapNotNull { d -> File(d, "wanted").takeIf(File::exists)?.let { d.name.toLong() to it.lastModified() } }
        .minByOrNull { it.second }?.first

    fun request(bookId: Long) {
        if (isWanted(bookId) || tracks(bookId) != null) return
        skipped.edit().remove("$bookId").apply()
        val d = dir(bookId).apply { mkdirs() }
        File(d, "failed").delete()
        setTries(bookId, 0)
        File(d, "done").delete()
        File(d, "wanted").createNewFile()
        set(bookId, DownloadState.Waiting)
        // One that's running gets to this book by itself. Replacing it could cost it what it has so far.
        if (synchronized(this) { underway == null }) start()
    }

    /** The book the worker is on. */
    private var underway: Long? = null

    /** The next book for the worker, or null when it's done. */
    fun takeNext(): Long? = synchronized(this) { next().also { underway = it } }

    /** The worker stops, and has to be started again for what's left. */
    fun letGo() = synchronized(this) { underway = null }

    /** How many times in a row a cloud file broke off without getting further. Kept in a file, as the app may be stopped too. */
    fun tries(bookId: Long): Int = runCatching { File(dir(bookId), "tries").readText().toInt() }.getOrDefault(0)

    fun setTries(bookId: Long, n: Int) {
        val file = File(dir(bookId), "tries")
        if (n == 0) file.delete() else if (dir(bookId).exists()) file.writeText("$n")
    }

    /** For a book that starts playing. Leaves alone one whose download the person removed. */
    fun requestWhilePlaying(book: Book) {
        if (context.talewind.settings.now.autoDownload && !skipped.contains("${book.id}")) request(book.id)
    }

    /** Stops a download or removes a finished one. The book stays in the library and streams, or downloads, again. */
    fun remove(bookId: Long) {
        if (_states.value[bookId] == null) return
        // Its next file would be missing.
        if (_states.value[bookId] == DownloadState.Done) context.talewind.unloadBook?.invoke(bookId)
        skipped.edit().putBoolean("$bookId", true).apply()
        erase(bookId)
    }

    /** For a book that leaves the library. Its number can go to another book later. */
    fun forget(bookId: Long) {
        skipped.edit().remove("$bookId").apply()
        if (_states.value[bookId] != null) erase(bookId)
    }

    private fun erase(bookId: Long) {
        val current = isWanted(bookId) && synchronized(this) { underway.let { it == null || it == bookId } }
        File(dir(bookId), "wanted").delete()
        _states.update { it - bookId }
        context.talewind.backgroundScope.launch { if (!isWanted(bookId)) dir(bookId).deleteRecursively() }
        if (current) start()
    }

    fun finish(bookId: Long) {
        File(dir(bookId), "done").createNewFile()
        File(dir(bookId), "wanted").delete()
        set(bookId, DownloadState.Done)
    }

    fun fail(bookId: Long, why: String) {
        if (!isWanted(bookId)) return
        File(dir(bookId), "failed").writeText(why)
        File(dir(bookId), "wanted").delete()
        set(bookId, DownloadState.Failed(why))
    }

    /** Runs the downloads that are waiting, now or as soon as there's a network they may use. */
    fun start() {
        val work = WorkManager.getInstance(context)
        if (next() == null) {
            work.cancelUniqueWork(WORK)
            return
        }
        val network = if (context.talewind.settings.now.downloadOnWifiOnly) NetworkType.UNMETERED else NetworkType.CONNECTED
        val request = OneTimeWorkRequestBuilder<DownloadWorker>()
            .setConstraints(Constraints.Builder().setRequiredNetworkType(network).build())
            .setBackoffCriteria(BackoffPolicy.LINEAR, 30, TimeUnit.SECONDS)
            .build()
        // Replaces one that's waiting for a retry or running, which loses nothing: files carry on where they were.
        work.enqueueUniqueWork(WORK, ExistingWorkPolicy.REPLACE, request)
    }

    fun saveTracks(bookId: Long, tracks: List<ServerTrack>) {
        val json = JSONArray(tracks.map { JSONObject().put("start", it.startSecs).put("duration", it.durationSecs) })
        File(dir(bookId), "tracks").writeText(json.toString())
    }

    /** The book's files on the phone, or null unless they're all there. */
    fun tracks(bookId: Long): List<ServerTrack>? {
        if (_states.value[bookId] != DownloadState.Done) return null
        val json = runCatching { JSONArray(File(dir(bookId), "tracks").readText()) }.getOrNull() ?: return null
        val files = List(json.length()) { File(dir(bookId), "$it") }
        if (files.isEmpty() || !files.all(File::exists)) return null
        return files.mapIndexed { i, f ->
            val t = json.getJSONObject(i)
            ServerTrack(Uri.fromFile(f).toString(), t.getDouble("start"), t.getDouble("duration"))
        }
    }

    private companion object { const val WORK = "downloads" }
}
