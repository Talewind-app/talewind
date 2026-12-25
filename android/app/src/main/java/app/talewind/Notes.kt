package app.talewind

import android.content.ClipData
import android.content.Context
import android.content.Intent
import androidx.core.content.FileProvider
import java.io.File

/** Hands a book's bookmarks to another app as a text file. */
fun shareNotes(context: Context, title: String, text: String) {
    // Only the latest is kept, as it can be made again at any time.
    val folder = File(context.cacheDir, "notes").apply { deleteRecursively(); mkdirs() }
    val name = title.replace(Regex("[^\\p{L}\\p{N} ]"), "").trim().take(60).trim().ifEmpty { "Book" }
    val file = File(folder, "$name bookmarks.txt").apply { writeText(text) }
    val uri = FileProvider.getUriForFile(context, "${context.packageName}.shared", file)
    val send = Intent(Intent.ACTION_SEND).setType("text/plain")
        .putExtra(Intent.EXTRA_STREAM, uri)
        .putExtra(Intent.EXTRA_SUBJECT, "Bookmarks from “$title”")
        .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    send.clipData = ClipData.newRawUri(null, uri)
    context.startActivity(Intent.createChooser(send, "Share bookmarks"))
}
