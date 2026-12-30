package app.talewind

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.content.pm.ApplicationInfo
import android.net.Uri
import android.os.Binder
import android.os.ParcelFileDescriptor
import android.os.Process
import android.os.SystemClock
import androidx.core.app.NotificationManagerCompat
import okhttp3.Request
import uniffi.talewind_core.Book
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/**
 * Covers for car screens, which can't read the app's files or sign in to a server. Read-only, it only has the
 * covers of books in the library, and it only gives them to what may see the library anyway.
 */
class CoverProvider : ContentProvider() {
    /** Servers that didn't answer, and when. A list full of covers shouldn't wait for each one. */
    private val away = ConcurrentHashMap<String, Long>()

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
        val context = context ?: throw FileNotFoundException()
        if (!mayAsk(context)) throw FileNotFoundException("$uri")
        val book = uri.lastPathSegment?.toLongOrNull()?.let(context.library::book) ?: throw FileNotFoundException("$uri")
        val saved = if (book.remoteItem == null) Covers.file(context, book.id) else kept(context, book.id)
        if (saved.exists()) return ParcelFileDescriptor.open(saved, ParcelFileDescriptor.MODE_READ_ONLY)
        if (book.remoteItem == null) throw FileNotFoundException("$uri")
        // Fetched on another thread: the ones that calls come in on are few, and playing needs them too.
        return openPipeHelper(uri, "image/*", null, book) { out, _, _, _, wanted ->
            runCatching { ParcelFileDescriptor.AutoCloseOutputStream(out).use { it.write(fetch(context, wanted!!)) } }
        }
    }

    private fun fetch(context: Context, book: Book): ByteArray {
        val server = book.account
        if (away[server]?.let { SystemClock.elapsedRealtime() - it < TRY_AGAIN_MS } == true) throw IOException("The server is away")
        val url = Covers.of(context, book) ?: throw IOException("Signed out")
        val http = context.talewind.http.newBuilder().callTimeout(WAIT_SECS, TimeUnit.SECONDS).build()
        val bytes = try {
            http.newCall(Request.Builder().url(url).build()).execute().use { if (it.isSuccessful) it.body?.bytes() else null }
        } catch (e: IOException) {
            server?.let { away[it] = SystemClock.elapsedRealtime() }
            throw e
        } ?: throw IOException("No cover")
        val file = kept(context, book.id).apply { parentFile?.mkdirs() }
        val part = File.createTempFile("cover", null, file.parentFile)
        part.writeBytes(bytes)
        part.renameTo(file)
        return bytes
    }

    /**
     * Cars, the phone itself, and apps the person lets see their notifications, which is how a watch or a launcher
     * shows what's playing. To any other app the covers would say what's in the library, which is nobody else's
     * business. The same rule as for browsing the library in [PlaybackService].
     */
    private fun mayAsk(context: Context): Boolean {
        if (Binder.getCallingUid() == Process.myUid()) return true
        val asking = callingPackage ?: return false
        if (asking in CARS || asking in NotificationManagerCompat.getEnabledListenerPackages(context)) return true
        return runCatching { context.packageManager.getApplicationInfo(asking, 0).flags and ApplicationInfo.FLAG_SYSTEM != 0 }.getOrDefault(false)
    }

    /** In the cache, so Android may clear it. A book's number can go to another book later, hence the item in the address. */
    private fun kept(context: Context, bookId: Long): File {
        val item = context.library.book(bookId)?.let { it.uri }.orEmpty()
        return File(context.cacheDir, "car_covers/$bookId-${Integer.toHexString(item.hashCode())}")
    }

    override fun onCreate() = true
    override fun getType(uri: Uri) = "image/*"
    override fun query(uri: Uri, projection: Array<String>?, selection: String?, args: Array<String>?, order: String?) = null
    override fun insert(uri: Uri, values: ContentValues?) = null
    override fun update(uri: Uri, values: ContentValues?, selection: String?, args: Array<String>?) = 0
    override fun delete(uri: Uri, selection: String?, args: Array<String>?) = 0

    companion object {
        private const val WAIT_SECS = 8L
        private const val TRY_AGAIN_MS = 60_000L

        /** Android Auto isn't part of every phone's system: on some it comes from the Play Store. */
        private val CARS = setOf("com.google.android.projection.gearhead", "com.google.android.apps.automotive.templates.host")

        /** The address of the book's cover, or null if it has none. */
        fun uriOf(context: Context, book: Book): Uri? =
            if (book.remoteItem == null && !Covers.has(context, book.id)) null else Uri.parse("content://${context.packageName}.covers/${book.id}")
    }
}
