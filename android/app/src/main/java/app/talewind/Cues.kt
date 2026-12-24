package app.talewind

import android.content.Context
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import uniffi.talewind_core.Book
import uniffi.talewind_core.CueFile
import java.io.IOException

/** .cue files are small. Anything longer than this is something else. */
private const val MOST_BYTES = 1_000_000

/** Reads a .cue file; null if it isn't one or can't be read. */
fun readCue(context: Context, uri: Uri, name: String): CueFile? = try {
    val data = context.contentResolver.openInputStream(uri)?.use { from ->
        val room = ByteArray(MOST_BYTES + 1)
        var size = 0
        while (size < room.size) {
            val n = from.read(room, size, room.size - size)
            if (n < 0) break
            size += n
        }
        room.copyOf(size)
    }
    data?.takeIf { it.size <= MOST_BYTES }?.let { CueFile(uri.toString(), name, it) }
} catch (e: IOException) {
    null
} catch (e: SecurityException) {
    null
}

/** Takes a book's chapters from .cue files, or goes back to its own. */
@Composable
fun CueDialog(book: Book, onDone: () -> Unit) {
    val context = LocalContext.current
    val app = context.talewind
    val scope = rememberCoroutineScope()
    var used by remember { mutableStateOf(app.library.cueInUse(book.id)) }
    var error by remember { mutableStateOf<String?>(null) }
    val pick = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        if (uris.isNotEmpty()) scope.launch {
            val fits = withContext(Dispatchers.IO) {
                val cues = uris.mapNotNull { readCue(context, it, Importer.displayName(context, it)) }
                val names = app.library.files(book.id).map { f -> runCatching { Importer.displayName(context, Uri.parse(f.uri)) }.getOrDefault(f.title + ".") }
                cues.isNotEmpty() && app.library.useCues(book.id, names, cues)
            }
            if (fits) {
                app.libraryChanged()
                onDone()
            } else {
                error = if (book.durationSecs > 0) "That doesn't fit this book. It may be for another recording." else "Download the book first. Talewind needs to know how long it is."
            }
        }
    }
    AlertDialog(
        onDismissRequest = onDone,
        title = { Text("Chapters from a .cue file") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(used?.let { "The chapters come from $it." } ?: "Some audiobooks come with a small .cue file that lists the chapters. One next to the book in a linked folder is found by itself.")
                error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            }
        },
        confirmButton = { TextButton(onClick = { error = null; pick.launch(arrayOf("*/*")) }) { Text(if (used == null) "Pick a file" else "Pick another") } },
        dismissButton = {
            if (used == null) TextButton(onClick = onDone) { Text("Cancel") }
            else TextButton(onClick = { app.library.dropCues(book.id); app.libraryChanged(); onDone() }) { Text("Use the book's own") }
        },
    )
}
