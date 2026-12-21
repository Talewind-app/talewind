package app.talewind

import android.content.Context
import android.content.Intent
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.provider.OpenableColumns

/** Adds picked audio files to the library, keeping read access across restarts. */
object Importer {
    fun import(context: Context, uris: List<Uri>) {
        for (uri in uris) {
            runCatching {
                context.contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            val r = MediaMetadataRetriever()
            val (title, author, durationMs) = try {
                r.setDataSource(context, uri)
                Triple(
                    r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_TITLE),
                    r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_ARTIST),
                    r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L,
                )
            } catch (e: Exception) {
                Triple(null, null, 0L)
            } finally {
                r.release()
            }
            context.library.addBook(title ?: displayName(context, uri), author, uri.toString(), durationMs / 1000.0)
        }
    }

    private fun displayName(context: Context, uri: Uri): String =
        context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
            if (it.moveToFirst()) it.getString(0).substringBeforeLast('.') else null
        } ?: uri.lastPathSegment ?: "Untitled"
}
