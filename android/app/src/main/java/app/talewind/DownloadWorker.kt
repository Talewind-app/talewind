package app.talewind

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.pm.ServiceInfo
import android.net.Uri
import android.os.CancellationSignal
import android.os.OperationCanceledException
import android.os.ParcelFileDescriptor
import android.os.Process
import android.provider.DocumentsContract.Document
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.work.CoroutineWorker
import androidx.work.ForegroundInfo
import androidx.work.WorkerParameters
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.Request
import uniffi.talewind_core.Book
import uniffi.talewind_core.CloudClient
import uniffi.talewind_core.CloudException
import uniffi.talewind_core.ServerException
import uniffi.talewind_core.ServerTrack
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.util.concurrent.Executors

/** Downloads the waiting books one after another, in the background and with the app closed. */
class DownloadWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    private val app = context.talewind
    private val downloads = app.downloads

    /** Something a retry won't fix. The message is for the person. */
    private class GiveUp(message: String) : Exception(message)

    override suspend fun doWork(): Result = oneAtATime.withLock {
        withContext(quietly) {
            try {
                work()
            } finally {
                downloads.letGo()
            }
        }
    }

    private suspend fun work(): Result {
        while (true) {
            val id = downloads.takeNext() ?: break
            val book = app.library.book(id)
            if (book == null) {
                downloads.forget(id)
                continue
            }
            try {
                // Android can refuse this when the app isn't open. The download goes on, in shorter turns.
                runCatching { setForeground(info(book.title, 0f)) }
                when {
                    book.cloud -> downloadFromCloud(book)
                    book.isEpisode -> downloadEpisode(book)
                    else -> download(book)
                }
                if (downloads.isWanted(id)) {
                    downloads.finish(id)
                    app.pdfs.keep(book)
                }
            } catch (e: CancellationException) {
                if (downloads.isWanted(id)) downloads.set(id, DownloadState.Waiting)
                throw e
            } catch (e: GiveUp) {
                downloads.fail(id, e.message.orEmpty())
            } catch (e: ServerException.Unreachable) {
                if (downloads.isWanted(id)) downloads.set(id, DownloadState.Retrying)
                return Result.retry()
            } catch (e: ServerException) {
                downloads.fail(id, e.message.orEmpty())
            } catch (e: IOException) {
                if (book.cloud && runAttemptCount >= CLOUD_RETRIES) {
                    downloads.fail(id, "Couldn't get this book from your cloud storage. Check that its app is still signed in and that the files are still there.")
                    continue
                }
                // The core's own words, such as an expired sign-in, come wrapped.
                val cause = e.cause as? ServerException
                if (cause != null && cause !is ServerException.Unreachable) {
                    downloads.fail(id, cause.message.orEmpty())
                } else {
                    if (downloads.isWanted(id)) downloads.set(id, DownloadState.Retrying)
                    return Result.retry()
                }
            }
        }
        return Result.success()
    }

    private suspend fun downloadEpisode(book: Book) {
        val episode = app.library.episodeOfBook(book.id) ?: throw GiveUp("This episode is gone.")
        downloads.set(book.id, DownloadState.Running(0f))
        downloads.saveTracks(book.id, listOf(ServerTrack(episode.audio, 0.0, 0.0)))
        val file = File(downloads.dir(book.id), "0")
        if (!file.exists()) fetch(episode.audio, file) { progress(book, it.toFloat()) }
    }

    private suspend fun download(book: Book) {
        val client = app.servers.clientFor(book) ?: throw GiveUp("Sign in to ${app.servers.nameFor(book)} to download this book.")
        val item = book.remoteItem ?: throw GiveUp("This book isn't on a server.")
        downloads.set(book.id, DownloadState.Running(0f))
        // Kept with the book, so it has its chapters offline even if it was never played.
        if (app.library.chapters(book.id).isEmpty()) {
            runCatching { client.chapters(item) }.getOrNull()?.takeIf { it.isNotEmpty() }?.let { app.library.setChapters(book.id, it) }
        }
        val tracks = client.tracks(item)
        downloads.saveTracks(book.id, tracks)
        // Time stands in for size, which isn't known for later files. Files without a length count alike.
        val lengths = tracks.map { if (it.durationSecs > 0) it.durationSecs else 1.0 }
        var before = 0.0
        tracks.forEachIndexed { i, t ->
            val file = File(downloads.dir(book.id), "$i")
            if (!file.exists()) fetch(t.url, file) { part -> progress(book, ((before + part * lengths[i]) / lengths.sum()).toFloat()) }
            before += lengths[i]
        }
    }

    /** Copies the files out of the app that shares them, then reads what they say about the book. */
    private suspend fun downloadFromCloud(book: Book) {
        val files = app.library.files(book.id)
        downloads.set(book.id, DownloadState.Running(0f))
        val sizes = files.map { patiently { ownCloud(it.uri)?.let { (cloud, path) -> inCloud { cloud.file(path).size } } ?: inProvider { sizeOf(Uri.parse(it.uri)) } } }
        // Files whose size the app doesn't know count alike.
        val weights = if (sizes.all { it != null }) sizes.map { it!!.toDouble() } else sizes.map { 1.0 }
        val local = files.indices.map { File(downloads.dir(book.id), "$it") }
        val toCome = sizes.indices.filter { !local[it].exists() }.sumOf { sizes[it] ?: 0 }
        if (toCome > downloads.dir(book.id).usableSpace - ROOM_LEFT) throw GiveUp("There isn't enough space on your phone.")
        var before = 0.0
        files.forEachIndexed { i, f ->
            if (!local[i].exists()) {
                val onProgress = { part: Double -> progress(book, ((before + part * weights[i]) / weights.sum()).toFloat()) }
                val own = ownCloud(f.uri)
                if (own == null) {
                    copyStubbornly(book, Uri.parse(f.uri), sizes[i], local[i], onProgress)
                } else {
                    patiently { fetch(inCloud { own.first.downloadUrl(own.second) }, local[i], onProgress) }
                }
            }
            before += weights[i]
        }
        if (!downloads.isWanted(book.id)) return
        downloads.saveTracks(book.id, Importer.readDownloaded(app, book, local))
        app.libraryChanged()
    }

    /** The account and path of a file in an account Talewind signed in to itself; null for other apps' files. */
    private fun ownCloud(uri: String): Pair<CloudClient, String>? {
        val doc = CloudDoc.of(Uri.parse(uri)) ?: return null
        val client = app.clouds.client(doc.kind) ?: throw GiveUp("Sign in to ${doc.kind.label} in the settings to download this book.")
        return client to doc.path
    }

    private inline fun <T> inCloud(action: () -> T): T = try {
        action()
    } catch (e: CloudException.Unreachable) {
        throw IOException(e)
    } catch (e: CloudException) {
        throw GiveUp(e.message.orEmpty())
    }

    /** Cloud apps that were asleep refuse at first, while they connect. */
    private suspend fun <T> patiently(action: suspend () -> T): T {
        repeat(4) {
            try {
                return action()
            } catch (e: IOException) {
                delay(2000)
            }
        }
        return action()
    }

    /** Providers are other apps, and fail in ways of their own. */
    private inline fun <T> inProvider(action: () -> T): T = try {
        action()
    } catch (e: SecurityException) {
        throw GiveUp("Talewind can no longer open the folder this book is in. Add the folder again.")
    } catch (e: OperationCanceledException) {
        throw IOException(e)
    } catch (e: CancellationException) {
        throw e
    } catch (e: RuntimeException) {
        throw IOException(e)
    }

    private fun sizeOf(uri: Uri): Long? {
        val cursor = app.contentResolver.query(uri, arrayOf(Document.COLUMN_SIZE), null, null, null) ?: throw IOException("No answer")
        return cursor.use {
            if (!it.moveToFirst()) throw IOException("The file is gone")
            if (it.isNull(0)) null else it.getLong(0).takeIf { size -> size > 0 }
        }
    }

    /**
     * Copies a file out of another app, again when it breaks off. Gives up once that keeps happening at the same
     * place, or every time from the start, rather than fetching the same megabytes over and over.
     */
    private suspend fun copyStubbornly(book: Book, uri: Uri, size: Long?, file: File, onProgress: (Double) -> Unit) {
        while (true) {
            // Counted before it starts, so being stopped by Android halfway counts too.
            val tries = downloads.tries(book.id) + 1
            // Not with the file open: pCloud closes every file 15 seconds after it was opened.
            if (downloads.pace.value == DownloadPace.HOLD) downloads.pace.first { it != DownloadPace.HOLD }
            if (tries > MAX_TRIES) throw GiveUp(brokeOff(File(file.path + ".part"), size, null))
            downloads.setTries(book.id, tries)
            try {
                copy(uri, size, file, onProgress) { downloads.setTries(book.id, 0) }
                downloads.setTries(book.id, 0)
                return
            } catch (e: IOException) {
                Log.w("Talewind", "Cloud file broke off", e)
                val fruitless = downloads.tries(book.id)
                if (fruitless == 0) continue
                if (fruitless >= MAX_TRIES) throw GiveUp(brokeOff(File(file.path + ".part"), size, e))
                if (downloads.isWanted(book.id)) downloads.set(book.id, DownloadState.Retrying)
                // Cloud apps that were asleep refuse at first, while they connect.
                delay(WAIT_MS * fruitless * fruitless)
            }
        }
    }

    private fun brokeOff(part: File, size: Long?, why: IOException?): String {
        val at = if (size != null && part.length() > 0) " at ${part.length() * 100 / size}%" else ""
        val said = why?.message?.takeIf { it.isNotBlank() }?.let { " ($it)" }.orEmpty()
        return "The download kept breaking off$at, so Talewind stopped trying$said. Check that your cloud's app is signed in and can open this book, then download it again."
    }

    /** Goes on where it broke off if the other app allows that, and starts over if it doesn't. */
    private suspend fun copy(uri: Uri, size: Long?, file: File, onProgress: (Double) -> Unit, onFurther: () -> Unit) = coroutineScope {
        val part = File(file.path + ".part")
        val version = File(file.path + ".version")
        val signal = CancellationSignal()
        var input: ParcelFileDescriptor? = null
        // Opening and reading block, so stopping the download has to pull the file out from under them, on another thread.
        val stop = launch(Dispatchers.IO) { try { awaitCancellation() } finally { signal.cancel(); runCatching { input?.close() } } }
        try {
            inProvider {
                val now = versionOf(uri)
                val source = app.contentResolver.openFileDescriptor(uri, "r", signal) ?: throw IOException("No answer")
                input = source
                var written = 0L
                ParcelFileDescriptor.AutoCloseInputStream(source).use { from ->
                    // Only the same file can be joined to what's there already.
                    val have = if (now != null && version.exists() && version.readText() == now) part.length() else 0
                    val movable = moveTo(source, if (size != null && have < size) have else 0)
                    val start = if (movable && size != null && have < size) have else 0
                    if (now != null) version.writeText(now) else version.delete()
                    written = start
                    var counted = !movable || now == null
                    FileOutputStream(part, start > 0).use { out ->
                        val buffer = ByteArray(128 * 1024)
                        while (true) {
                            currentCoroutineContext().ensureActive()
                            giveWay(buffer.size)
                            val n = from.read(buffer)
                            if (n < 0) break
                            out.write(buffer, 0, n)
                            written += n
                            if (!counted && written - start > FURTHER_BYTES) {
                                counted = true
                                onFurther()
                            }
                            if (size != null) onProgress((written.toDouble() / size).coerceAtMost(1.0))
                        }
                        out.fd.sync()
                    }
                }
                if (written == 0L || (size != null && written < size)) throw IOException("Cut off")
            }
            if (!part.renameTo(file)) throw IOException("Couldn't keep the file")
            version.delete()
        } catch (e: IOException) {
            currentCoroutineContext().ensureActive()
            throw e
        } finally {
            stop.cancel()
        }
    }

    /** Whether reading can start at `position`. Some apps only hand files out from start to end, through a pipe. */
    private fun moveTo(file: ParcelFileDescriptor, position: Long): Boolean = try {
        Os.lseek(file.fileDescriptor, position, OsConstants.SEEK_SET) == position
    } catch (e: ErrnoException) {
        false
    }

    /** Tells one version of a file from another, as well as the app that has it can; null if it doesn't know the size. */
    private fun versionOf(uri: Uri): String? =
        app.contentResolver.query(uri, arrayOf(Document.COLUMN_SIZE, Document.COLUMN_LAST_MODIFIED), null, null, null)?.use {
            if (!it.moveToFirst() || it.isNull(0)) null else "${it.getLong(0)}/${it.getString(1)}"
        }

    private suspend fun fetch(url: String, file: File, onProgress: (Double) -> Unit) = coroutineScope {
        val part = File(file.path + ".part")
        val version = File(file.path + ".version")
        val have = part.length()
        val request = Request.Builder().url(url).header("Accept-Encoding", "identity").header("User-Agent", "Talewind")
        if (have > 0) {
            request.header("Range", "bytes=$have-")
            // If the file was replaced on the server, it starts over instead of joining two halves.
            if (version.exists()) request.header("If-Range", version.readText())
        }
        val call = app.http.newCall(request.build())
        // Reading blocks, so stopping the download has to close the connection under it.
        // On another thread, since this one is the one that's blocked.
        val stop = launch(Dispatchers.IO) { try { awaitCancellation() } finally { call.cancel() } }
        try {
            call.execute().use { response ->
                if (response.code == 416) {
                    part.delete()
                    throw IOException("The file changed")
                }
                if (response.code == 404) throw GiveUp("It's no longer on the server.")
                if (response.code in 400..499 && response.code != 408 && response.code != 429) throw GiveUp("The server refused the download (${response.code}).")
                if (!response.isSuccessful) throw IOException("HTTP ${response.code}")
                val resumed = response.code == 206
                val done = if (resumed) have else 0
                val body = response.body ?: throw IOException("No answer")
                val total = body.contentLength().takeIf { it >= 0 }?.plus(done)
                if (total != null && total - done > file.parentFile!!.usableSpace - ROOM_LEFT) throw GiveUp("There isn't enough space on your phone.")
                if (!resumed) {
                    val v = response.header("Last-Modified") ?: response.header("ETag")
                    if (v != null) version.writeText(v) else version.delete()
                }
                var written = done
                FileOutputStream(part, resumed).use { out ->
                    val input = body.byteStream()
                    val buffer = ByteArray(128 * 1024)
                    while (true) {
                        currentCoroutineContext().ensureActive()
                        giveWay(buffer.size)
                        val n = input.read(buffer)
                        if (n < 0) break
                        out.write(buffer, 0, n)
                        written += n
                        if (total != null && total > 0) onProgress(written.toDouble() / total)
                    }
                    out.fd.sync()
                }
                if (total != null && written != total) throw IOException("Cut off")
                if (!part.renameTo(file)) throw IOException("Couldn't keep the file")
                version.delete()
            }
        } catch (e: IOException) {
            currentCoroutineContext().ensureActive() // A stopped download fails like a lost connection.
            throw e
        } finally {
            stop.cancel()
        }
    }

    /** Waits as long as the player needs before the next [bytes] are read. */
    private suspend fun giveWay(bytes: Int) {
        if (downloads.pace.value == DownloadPace.HOLD) downloads.pace.first { it != DownloadPace.HOLD }
        if (downloads.pace.value == DownloadPace.GENTLE) delay(bytes * 1000L / GENTLE_BYTES_PER_SEC)
    }

    private var shownAt = 0L

    private fun progress(book: Book, fraction: Float) {
        val now = System.currentTimeMillis()
        if (now - shownAt < 2000 || !downloads.isWanted(book.id)) return
        shownAt = now
        downloads.set(book.id, DownloadState.Running(fraction))
        // Without permission for notifications the library still shows it.
        runCatching { app.getSystemService(NotificationManager::class.java).notify(NOTIFICATION, info(book.title, fraction).notification) }
    }

    override suspend fun getForegroundInfo() = info("", 0f)

    private fun info(title: String, fraction: Float): ForegroundInfo {
        app.getSystemService(NotificationManager::class.java)
            .createNotificationChannel(NotificationChannel(CHANNEL, "Downloads", NotificationManager.IMPORTANCE_LOW))
        val percent = (fraction * 100).toInt()
        val notification = NotificationCompat.Builder(app, CHANNEL)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle("Downloading $title")
            .setContentText("$percent%")
            .setProgress(100, percent, false)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .apply {
                app.packageManager.getLaunchIntentForPackage(app.packageName)?.let {
                    setContentIntent(PendingIntent.getActivity(app, 0, it, PendingIntent.FLAG_IMMUTABLE))
                }
            }
            .build()
        return ForegroundInfo(NOTIFICATION, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
    }

    private companion object {
        /** One thread that lets everything else go first, above all the player's. */
        val quietly = Executors.newSingleThreadExecutor { work ->
            Thread({
                Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND)
                work.run()
            }, "downloads")
        }.asCoroutineDispatcher()

        /** A replaced worker can still be stopping when the next one starts. */
        val oneAtATime = Mutex()
        const val CHANNEL = "downloads"
        const val NOTIFICATION = 4001
        const val GENTLE_BYTES_PER_SEC = 1024 * 1024
        const val CLOUD_RETRIES = 3
        const val MAX_TRIES = 5
        const val WAIT_MS = 2000L
        const val FURTHER_BYTES = 1024 * 1024
    }
}

internal const val ROOM_LEFT = 200L * 1024 * 1024
