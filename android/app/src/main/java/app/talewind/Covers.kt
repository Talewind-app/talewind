package app.talewind

import android.content.Context
import android.net.Uri
import uniffi.talewind_core.Book
import java.io.File

/** Covers of local books, one file per book. Server books use the server's own. */
object Covers {
    private fun file(context: Context, bookId: Long) = File(context.filesDir, "covers/$bookId")

    fun save(context: Context, bookId: Long, bytes: ByteArray) {
        file(context, bookId).apply { parentFile?.mkdirs() }.writeBytes(bytes)
    }

    fun has(context: Context, bookId: Long) = file(context, bookId).exists()

    fun delete(context: Context, bookId: Long) { file(context, bookId).delete() }

    /** Gives `to` the cover of `from`, for a volume made from other books. */
    fun copy(context: Context, from: Long, to: Long) {
        val source = file(context, from)
        if (from != to && source.exists()) source.copyTo(file(context, to), overwrite = true)
    }

    /** Where the book's cover is, or null if it has none. */
    fun of(context: Context, book: Book): String? {
        book.remoteItem?.let { return context.talewind.servers.clientFor(book)?.coverUrl(it) }
        return file(context, book.id).takeIf(File::exists)?.let { Uri.fromFile(it).toString() }
    }
}
