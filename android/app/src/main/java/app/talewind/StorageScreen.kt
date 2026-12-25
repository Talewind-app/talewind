package app.talewind

import android.text.format.Formatter
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import coil3.SingletonImageLoader
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import uniffi.talewind_core.Book
import java.io.File

private class BookSize(val book: Book, val bytes: Long)

private class Storage(val downloads: List<BookSize>, val copies: List<BookSize>, val library: Long, val pictures: Long, val free: Long) {
    val all = downloads.sumOf { it.bytes } + copies.sumOf { it.bytes } + library + pictures
    val finished = downloads.filter { it.book.finished }
}

private fun sizeOf(file: File): Long = file.walkBottomUp().filter { it.isFile }.sumOf { it.length() }

/** Pictures of server books, which are fetched again when they're needed. */
private fun pictures(app: TalewindApp) = File(app.cacheDir, "car_covers")

private fun read(app: TalewindApp): Storage {
    val books = app.library.books()
    val states = app.downloads.states.value
    val database = app.getDatabasePath("library.db")
    return Storage(
        downloads = states.keys.mapNotNull(app.library::book).map { BookSize(it, sizeOf(app.downloads.dir(it.id))) }.sortedByDescending { it.bytes },
        copies = books.filter(app.opened::isCopy).map { b -> BookSize(b, app.opened.sizeOf(b)) }.sortedByDescending { it.bytes },
        library = app.pdfs.bytes + app.ebooks.bytes + sizeOf(File(app.filesDir, "covers")) + database.parentFile?.listFiles().orEmpty().filter { it.name.startsWith(database.name) }.sumOf { it.length() },
        pictures = sizeOf(pictures(app)) + (SingletonImageLoader.get(app).diskCache?.size ?: 0),
        free = app.noBackupFilesDir.usableSpace,
    )
}

private sealed class Removal {
    class One(val item: BookSize) : Removal()
    data object Finished : Removal()
}

/** What Talewind keeps on the phone, and a way to make room. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun StorageScreen(onBack: () -> Unit) {
    BackHandler(onBack = onBack)
    val context = LocalContext.current
    val app = context.talewind
    val scope = rememberCoroutineScope()
    val states by app.downloads.states.collectAsState()
    val changes by app.libraryChanges.collectAsState()
    var cleared by remember { mutableIntStateOf(0) }
    // Not at every percent of a download.
    val downloads = states.mapValues { it.value == DownloadState.Done }
    val now by produceState<Storage?>(null, downloads, changes, cleared) { value = withContext(Dispatchers.IO) { read(app) } }
    var asked by remember { mutableStateOf<Removal?>(null) }
    fun size(bytes: Long) = Formatter.formatFileSize(context, bytes)

    Scaffold(
        topBar = {
            TopAppBar(title = { Text("Storage") }, navigationIcon = { IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Back to settings") } })
        },
    ) { pad ->
        val s = now ?: return@Scaffold
        LazyColumn(Modifier.padding(pad).fillMaxSize()) {
            item {
                Column(Modifier.padding(horizontal = 16.dp, vertical = 8.dp)) {
                    Text(size(s.all), style = MaterialTheme.typography.headlineMedium)
                    Text("used by Talewind, with ${size(s.free)} free on your phone", style = MaterialTheme.typography.bodyMedium)
                }
            }
            item { Heading("Downloads") }
            if (s.downloads.isEmpty()) item { Note("Nothing downloaded.") }
            if (s.finished.isNotEmpty()) item {
                TextButton(onClick = { asked = Removal.Finished }, Modifier.padding(horizontal = 4.dp)) { Text("Remove finished ones (${size(s.finished.sumOf { it.bytes })})") }
            }
            items(s.downloads, key = { "download ${it.book.id}" }) { d ->
                ListItem(
                    headlineContent = { Text(d.book.title) },
                    supportingContent = { Text(listOfNotNull(size(d.bytes), if (d.book.finished) "finished" else null, if (downloads[d.book.id] == false) "not complete" else null).joinToString(" · ")) },
                    trailingContent = { IconButton(onClick = { asked = Removal.One(d) }) { Icon(Icons.Default.Delete, "Remove the download of ${d.book.title}") } },
                )
            }
            if (s.copies.isNotEmpty()) {
                item { Heading("Files from other apps") }
                item { Note("Talewind's own copies. Each one goes when you remove its book from the library.") }
                items(s.copies, key = { "copy ${it.book.id}" }) { c -> ListItem(headlineContent = { Text(c.book.title) }, supportingContent = { Text(size(c.bytes)) }) }
            }
            item { Heading("Other") }
            item { ListItem(headlineContent = { Text("Library, covers, PDFs and ebooks") }, supportingContent = { Text(size(s.library)) }) }
            item {
                ListItem(
                    headlineContent = { Text("Pictures from servers") },
                    supportingContent = { Text("${size(s.pictures)}. They're fetched again when needed.") },
                    trailingContent = {
                        TextButton(enabled = s.pictures > 0, onClick = {
                            scope.launch {
                                withContext(Dispatchers.IO) {
                                    SingletonImageLoader.get(app).diskCache?.clear()
                                    pictures(app).deleteRecursively()
                                }
                                cleared++
                            }
                        }) { Text("Clear") }
                    },
                )
            }
            item { Note("Books you added from your own folders aren't counted: they stay where they are.") }
        }
    }

    asked?.let { a ->
        val books = when (a) {
            is Removal.One -> listOf(a.item)
            Removal.Finished -> now?.finished.orEmpty()
        }
        AlertDialog(
            onDismissRequest = { asked = null },
            title = { Text(if (a is Removal.One) "Remove the download of “${a.item.book.title}”?" else "Remove ${books.size} finished ${if (books.size == 1) "download" else "downloads"}?") },
            text = { Text("This frees ${size(books.sumOf { it.bytes })}. Your place and bookmarks stay, and you can download it again.".let { if (books.size == 1) it else it.replace("download it", "download them") }) },
            confirmButton = { TextButton(onClick = { books.forEach { app.downloads.remove(it.book.id) }; asked = null }) { Text("Remove") } },
            dismissButton = { TextButton(onClick = { asked = null }) { Text("Cancel") } },
        )
    }
}

@Composable
private fun Note(text: String) = Text(text, Modifier.padding(horizontal = 16.dp, vertical = 8.dp), style = MaterialTheme.typography.bodyMedium)
