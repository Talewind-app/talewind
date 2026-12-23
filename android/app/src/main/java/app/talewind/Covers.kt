package app.talewind

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import uniffi.talewind_core.Book
import java.io.ByteArrayOutputStream
import java.io.File

/** Covers of local books, one file per book. Server books use the server's own. */
object Covers {
    private fun file(context: Context, bookId: Long) = File(context.filesDir, "covers/$bookId")

    fun save(context: Context, bookId: Long, bytes: ByteArray) {
        file(context, bookId).apply { parentFile?.mkdirs() }.writeBytes(smaller(bytes))
    }

    /** Pictures can be several MB each, which adds up over thousands of books. */
    private fun smaller(bytes: ByteArray): ByteArray = runCatching {
        if (bytes.size <= BIG_BYTES) return bytes
        val size = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, size)
        val side = maxOf(size.outWidth, size.outHeight)
        val options = BitmapFactory.Options().apply {
            // Close to the wanted size, so a huge picture doesn't fill the memory first.
            inSampleSize = (side / MAX_SIDE).coerceAtLeast(1).takeHighestOneBit()
            inDensity = maxOf(side / inSampleSize, MAX_SIDE)
            inTargetDensity = MAX_SIDE
        }
        val picture = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options) ?: return bytes
        val made = ByteArrayOutputStream().also { picture.compress(Bitmap.CompressFormat.JPEG, 85, it) }.toByteArray()
        if (made.size < bytes.size) made else bytes
    }.getOrDefault(bytes)

    private const val BIG_BYTES = 200_000
    private const val MAX_SIDE = 1000

    fun has(context: Context, bookId: Long) = file(context, bookId).exists()

    fun delete(context: Context, bookId: Long) { file(context, bookId).delete() }

    /** Gives `to` the cover of `from`, for a volume made from other books. */
    fun copy(context: Context, from: Long, to: Long) {
        val source = file(context, from)
        if (from != to && source.exists()) source.copyTo(file(context, to), overwrite = true)
    }

    /** Fetches the picture next to a cloud book, if it has no cover yet. Slow, and only worth it for books on screen. */
    suspend fun fetch(context: Context, book: Book): Boolean = withContext(Dispatchers.IO) {
        if (!book.cloud || has(context, book.id)) return@withContext false
        val image = context.library.cloudCover(book.id) ?: return@withContext false
        fewAtATime.withPermit { Importer.useImage(context, book.id, Uri.parse(image)) }
        has(context, book.id)
    }

    private val fewAtATime = Semaphore(3)

    /** Where the book's cover is, or null if it has none. */
    fun of(context: Context, book: Book): String? {
        book.remoteItem?.let { return context.talewind.servers.clientFor(book)?.coverUrl(it) }
        return file(context, book.id).takeIf(File::exists)?.let { Uri.fromFile(it).toString() }
    }
}
