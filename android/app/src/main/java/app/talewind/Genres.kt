package app.talewind

import android.media.MediaMetadataRetriever
import android.net.Uri
import androidx.compose.foundation.clickable
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import uniffi.talewind_core.ServerException
import uniffi.talewind_core.ServerKind
import uniffi.talewind_core.bookGenres

/** Finds out what type each book is, from its file or its server. */
object Genres {
    private val looking = Mutex()

    /** Looks at the books that are new since the last time, in the background. */
    fun look(app: TalewindApp) = app.backgroundScope.launch {
        // Books may have been added since the look before this one started.
        looking.withLock {
            val unreachable = HashSet<ServerKind>()
            // A cloud book is read once it's downloaded.
            val books = app.library.booksWithoutLook().filter { !it.cloud }
            for (b in books) {
                val server = b.server
                val tags = if (server == null) {
                    // A file on a card that's out, say, gets another chance.
                    ofFile(app, Uri.parse(app.library.files(b.id).firstOrNull()?.uri ?: continue)) ?: continue
                } else {
                    if (server in unreachable) continue
                    val client = app.servers.clientFor(b) ?: continue
                    try {
                        client.genres(b.remoteItem ?: continue)
                    } catch (e: ServerException.NotFound) {
                        emptyList()
                    } catch (e: ServerException) {
                        unreachable += server
                        continue
                    }
                }
                app.library.noteGenre(b.id, tags)
            }
            if (books.isNotEmpty()) app.libraryChanged()
        }
    }

    /** Null when the file can't be read. */
    fun ofFile(app: TalewindApp, uri: Uri): List<String>? {
        val r = MediaMetadataRetriever()
        return try {
            r.setDataSource(app, uri)
            listOfNotNull(r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_GENRE))
        } catch (e: Exception) {
            null
        } finally {
            r.release()
        }
    }
}

/** Asks what type of book it is. Null means the person would rather not say. */
@Composable
fun GenreDialog(title: String, onDone: () -> Unit, onPick: (String?) -> Unit) {
    val genres = remember { bookGenres() }
    AlertDialog(
        onDismissRequest = onDone,
        title = { Text(title) },
        text = {
            LazyColumn {
                items(genres) { g ->
                    ListItem(
                        modifier = Modifier.clickable { onPick(g); onDone() },
                        colors = ListItemDefaults.colors(containerColor = AlertDialogDefaults.containerColor),
                        headlineContent = { Text(g) },
                    )
                }
            }
        },
        confirmButton = { TextButton(onClick = { onPick(null); onDone() }) { Text("Unknown") } },
        dismissButton = { TextButton(onClick = onDone) { Text("Cancel") } },
    )
}
