package app.talewind

import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color as Ink
import android.graphics.pdf.PdfRenderer
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.PictureAsPdf
import androidx.compose.material.icons.filled.ZoomIn
import androidx.compose.material.icons.filled.ZoomOut
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.Request
import uniffi.talewind_core.Book
import uniffi.talewind_core.BookPdf
import uniffi.talewind_core.NamedFile
import uniffi.talewind_core.ServerException
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.io.InputStream

/** PDFs that belong to books: from the folder or server the book is in, or picked by the person. */
class Pdfs(private val app: TalewindApp) {
    // Not backed up, like downloads.
    private val root = File(app.noBackupFilesDir, "pdfs")
    private val fetching = Mutex()

    /** The one that's open. */
    val open = MutableStateFlow<BookPdf?>(null)

    fun of(book: Book): List<BookPdf> = app.library.pdfs(book.id)

    /** Asks the book's server which PDFs it has. */
    suspend fun look(book: Book) = withContext(Dispatchers.IO) {
        val client = app.servers.clientFor(book) ?: return@withContext
        val item = book.remoteItem ?: return@withContext
        try {
            client.pdfs(item).takeIf { it.isNotEmpty() }?.let { app.library.notePdfs(book.id, it) }
        } catch (e: ServerException) {
            // Offline, say. The ones known from before are still there.
        }
    }

    suspend fun add(book: Book, uri: Uri) = withContext(Dispatchers.IO) {
        runCatching { app.contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION) }
        app.library.addPdf(book.id, NamedFile(uri.toString(), Importer.displayName(app, uri)))
    }

    fun remove(pdf: BookPdf) {
        app.library.removePdf(pdf.id)
        copyOf(pdf).delete()
    }

    /** Gets a book's PDFs onto the phone, so they open without a connection. One that fails is tried again when it's opened. */
    suspend fun keep(book: Book) {
        look(book)
        for (pdf in of(book)) runCatching { file(pdf).close() }
    }

    /** Copies for books or PDFs that are gone. */
    fun cleanUp() = app.backgroundScope.launch {
        val files = root.listFiles().orEmpty()
        if (files.isEmpty()) return@launch
        val known = app.library.allPdfs().map { it.id.toString() }.toHashSet()
        files.filter { it.name !in known }.forEach { it.delete() }
    }

    val bytes: Long get() = root.listFiles().orEmpty().sumOf { it.length() }

    private fun copyOf(pdf: BookPdf) = File(root, "${pdf.id}")

    suspend fun file(pdf: BookPdf): ParcelFileDescriptor = withContext(Dispatchers.IO) {
        fetching.withLock {
            val copy = copyOf(pdf)
            if (!copy.exists()) {
                if (pdf.uri.startsWith("content:")) {
                    // Files on the phone open where they are. From the cloud, they come as a stream.
                    val direct = app.contentResolver.openFileDescriptor(Uri.parse(pdf.uri), "r") ?: throw IOException("No answer")
                    if (canSeek(direct)) return@withLock direct
                    ParcelFileDescriptor.AutoCloseInputStream(direct).use { save(it, copy) }
                } else {
                    val book = app.library.book(pdf.bookId) ?: throw FileNotFoundException()
                    val url = app.servers.clientFor(book)?.pdfUrl(book.remoteItem.orEmpty(), pdf.uri) ?: throw IOException("Signed out")
                    app.http.newCall(Request.Builder().url(url).build()).execute().use { r ->
                        if (r.code == 404) throw FileNotFoundException()
                        if (!r.isSuccessful) throw IOException("HTTP ${r.code}")
                        save(r.body?.byteStream() ?: throw IOException("No answer"), copy)
                    }
                }
            }
            ParcelFileDescriptor.open(copy, ParcelFileDescriptor.MODE_READ_ONLY)
        }
    }

    private fun save(from: InputStream, to: File) {
        root.mkdirs()
        val part = File(root, "${to.name}.part")
        try {
            part.outputStream().use { from.copyTo(it) }
            if (!part.renameTo(to)) throw IOException("Couldn't keep the file")
        } finally {
            part.delete()
        }
    }
}

/** Whether a file can be read in place. From the cloud, they come as a stream. */
fun canSeek(fd: ParcelFileDescriptor) = try {
    Os.lseek(fd.fileDescriptor, 0, OsConstants.SEEK_SET)
    true
} catch (e: ErrnoException) {
    false
}

/** An open PDF. Android draws one page at a time. */
private class Pages(file: ParcelFileDescriptor) {
    private val pdf = PdfRenderer(file)
    private val oneAtATime = Mutex()
    private var closed = false
    val count = pdf.pageCount

    /** Height for a width of 1. Most PDFs have one size of page, so the first stands in until a page is drawn. */
    val shape: Float = if (count == 0) 1f else pdf.openPage(0).use { it.height.toFloat() / it.width }

    suspend fun draw(index: Int, width: Int): Bitmap? = withContext(Dispatchers.Default) {
        oneAtATime.withLock {
            if (closed) return@withLock null
            pdf.openPage(index).use { page ->
                val bitmap = Bitmap.createBitmap(width, (width.toLong() * page.height / page.width).toInt().coerceIn(1, 4 * width), Bitmap.Config.ARGB_8888)
                bitmap.eraseColor(Ink.WHITE)
                page.render(bitmap, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                bitmap
            }
        }
    }

    suspend fun close() = oneAtATime.withLock {
        closed = true
        pdf.close()
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun PdfScreen(pdf: BookPdf) {
    val app = LocalContext.current.talewind
    val close = { app.pdfs.open.value = null }
    BackHandler(onBack = close)
    var pages by remember { mutableStateOf<Pages?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var zoom by remember { mutableFloatStateOf(1f) }
    val list = rememberLazyListState(initialFirstVisibleItemIndex = pdf.page.toInt())
    LaunchedEffect(pdf.id) {
        try {
            val file = app.pdfs.file(pdf)
            pages = withContext(Dispatchers.IO) {
                try {
                    Pages(file)
                } catch (e: Exception) {
                    file.close()
                    throw e
                }
            }
        } catch (e: FileNotFoundException) {
            error = "This PDF is no longer there. It may have been moved or deleted."
        } catch (e: IllegalArgumentException) {
            error = "This PDF is no longer there. It may have been moved or deleted."
        } catch (e: SecurityException) {
            // Both a locked PDF and one that Android no longer lets Talewind read.
            error = "Talewind can't open this PDF. It may need a password."
        } catch (e: IOException) {
            error = if (pdf.uri.startsWith("content:")) "Couldn't read this PDF. The file may be damaged." else "Couldn't get this PDF from the server."
        }
    }
    DisposableEffect(pages) {
        val shown = pages
        onDispose { if (shown != null) app.backgroundScope.launch { shown.close() } }
    }
    val current by remember { derivedStateOf { list.firstVisibleItemIndex } }
    LaunchedEffect(current, pages) { if (pages != null) withContext(Dispatchers.IO) { app.library.setPdfPage(pdf.id, current.toUInt()) } }

    fun zoomTo(new: Float) {
        val before = zoom
        zoom = new.coerceIn(1f, 5f)
        // Stay at the same place in the page.
        list.dispatchRawDelta(list.firstVisibleItemScrollOffset * (zoom / before - 1))
    }
    Scaffold(topBar = {
        TopAppBar(
            title = {
                Column {
                    Text(pdf.name.substringBeforeLast('.'), maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.titleMedium)
                    pages?.let { Text("Page ${current + 1} of ${it.count}", style = MaterialTheme.typography.bodySmall) }
                }
            },
            navigationIcon = { IconButton(onClick = close) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Back") } },
            actions = {
                IconButton(onClick = { zoomTo(zoom / 1.5f) }, enabled = zoom > 1f) { Icon(Icons.Default.ZoomOut, "Smaller") }
                IconButton(onClick = { zoomTo(zoom * 1.5f) }, enabled = zoom < 5f) { Icon(Icons.Default.ZoomIn, "Larger") }
            },
        )
    }) { pad ->
        BoxWithConstraints(Modifier.padding(pad).fillMaxSize(), contentAlignment = Alignment.Center) {
            val space = maxWidth
            val open = pages
            when {
                error != null -> Text(error.orEmpty(), Modifier.padding(24.dp))
                open == null -> CircularProgressIndicator()
                else -> Box(
                    Modifier.fillMaxSize()
                        // Two fingers zoom; one scrolls, as in any list.
                        .pointerInput(Unit) {
                            awaitEachGesture {
                                awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
                                do {
                                    val event = awaitPointerEvent(PointerEventPass.Initial)
                                    if (event.changes.size > 1) {
                                        event.calculateZoom().let { if (it != 1f) zoomTo(zoom * it) }
                                        event.changes.forEach { it.consume() }
                                    }
                                } while (event.changes.any { it.pressed })
                            }
                        }
                        .horizontalScroll(rememberScrollState()),
                ) {
                    val width = space * zoom
                    // Sharper once zoomed in. More than this would take too much memory.
                    val pixels = with(LocalDensity.current) { space.toPx() * if (zoom > 1.2f) 2 else 1 }.toInt().coerceIn(1, 2400)
                    LazyColumn(Modifier.width(width).fillMaxHeight(), state = list, verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        items(open.count) { i -> Page(open, i, pixels) }
                    }
                }
            }
        }
    }
}

@Composable
private fun Page(pages: Pages, index: Int, pixels: Int) {
    var picture by remember { mutableStateOf<Bitmap?>(null) }
    LaunchedEffect(pixels) { runCatching { pages.draw(index, pixels) }.getOrNull()?.let { picture = it } }
    val shown = picture
    val shape = Modifier.fillMaxWidth().aspectRatio(if (shown == null) 1 / pages.shape else shown.width.toFloat() / shown.height)
    if (shown == null) Box(shape.background(Color.White)) else Image(shown.asImageBitmap(), "Page ${index + 1}", shape, contentScale = ContentScale.FillBounds)
}

/** The player's button, for books that have PDFs. */
@Composable
fun PdfButton(book: Book) {
    val pdfs = LocalContext.current.talewind.pdfs
    var all by remember(book.id) { mutableStateOf(pdfs.of(book)) }
    var asking by remember(book.id) { mutableStateOf(false) }
    LaunchedEffect(book.id) {
        pdfs.look(book)
        all = pdfs.of(book)
    }
    if (all.isEmpty()) return
    IconButton(onClick = { if (all.size == 1) pdfs.open.value = all[0] else asking = true }) { Icon(Icons.Default.PictureAsPdf, if (all.size == 1) "Open PDF" else "PDFs") }
    if (asking) PdfDialog(book) {
        asking = false
        all = pdfs.of(book)
    }
}

/** A book's PDFs, to open, add and remove. */
@Composable
fun PdfDialog(book: Book, onDone: () -> Unit) {
    val pdfs = LocalContext.current.talewind.pdfs
    val scope = rememberCoroutineScope()
    var all by remember { mutableStateOf(pdfs.of(book)) }
    LaunchedEffect(Unit) {
        pdfs.look(book)
        all = pdfs.of(book)
    }
    val pick = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) scope.launch {
            pdfs.add(book, uri)
            all = pdfs.of(book)
        }
    }
    AlertDialog(
        onDismissRequest = onDone,
        title = { Text("PDFs") },
        text = {
            if (all.isEmpty()) Text("Add the PDF that came with this book, to have it at hand while you listen.")
            LazyColumn {
                items(all, key = { it.id }) { pdf ->
                    ListItem(
                        modifier = Modifier.clickable(onClickLabel = "Open") { pdfs.open.value = pdf; onDone() },
                        colors = ListItemDefaults.colors(containerColor = AlertDialogDefaults.containerColor),
                        headlineContent = { Text(pdf.name) },
                        trailingContent = { IconButton(onClick = { pdfs.remove(pdf); all = pdfs.of(book) }) { Icon(Icons.Default.Delete, "Remove ${pdf.name} from this book") } },
                    )
                }
            }
        },
        confirmButton = { TextButton(onClick = onDone) { Text("Done") } },
        dismissButton = { TextButton(onClick = { pick.launch(arrayOf("application/pdf")) }) { Text("Add a PDF") } },
    )
}
