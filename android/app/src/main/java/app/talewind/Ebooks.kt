package app.talewind

import android.content.Intent
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.ParcelFileDescriptor
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.animateScrollBy
import androidx.compose.foundation.interaction.collectIsDraggedAsState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.List
import androidx.compose.material.icons.automirrored.filled.MenuBook
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.RecordVoiceOver
import androidx.compose.material.icons.filled.TextDecrease
import androidx.compose.material.icons.filled.TextIncrease
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withLink
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import uniffi.talewind_core.Book
import uniffi.talewind_core.BookEbook
import uniffi.talewind_core.Ebook
import uniffi.talewind_core.EbookBlock
import uniffi.talewind_core.EbookException
import uniffi.talewind_core.EbookRun
import uniffi.talewind_core.EbookSpot
import uniffi.talewind_core.EbookTimes
import uniffi.talewind_core.NamedFile
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException

/** The ebooks that go with audiobooks. The person picks one for a book, and it stays where it is. */
class Ebooks(private val app: TalewindApp) {
    // Only for files that can't be read in place, such as those in cloud storage. Not backed up, like downloads.
    private val root = File(app.noBackupFilesDir, "ebooks")

    /** The book whose ebook is open. */
    val open = MutableStateFlow<Long?>(null)

    fun of(book: Book): BookEbook? = app.library.ebook(book.id)

    /** Opens the file first, so that one that can't be read never replaces one that can. */
    suspend fun set(book: Book, uri: Uri) = withContext(Dispatchers.IO) {
        val part = File(root, "${book.id}.new")
        try {
            read(uri, part).close()
            runCatching { app.contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION) }
            copyOf(book.id).delete()
            if (part.exists()) part.renameTo(copyOf(book.id))
            app.library.setEbook(book.id, NamedFile(uri.toString(), Importer.displayName(app, uri)))
        } finally {
            part.delete()
        }
    }

    fun remove(book: Book) {
        app.library.removeEbook(book.id)
        copyOf(book.id).delete()
    }

    suspend fun read(ebook: BookEbook): Ebook = withContext(Dispatchers.IO) {
        val copy = copyOf(ebook.bookId)
        if (copy.exists()) Ebook.open(copy.path) else read(Uri.parse(ebook.uri), copy)
    }

    private fun read(uri: Uri, copy: File): Ebook {
        val file = app.contentResolver.openFileDescriptor(uri, "r") ?: throw IOException("No answer")
        if (canSeek(file)) return Ebook.openFd(file.detachFd())
        root.mkdirs()
        val part = File(root, "${copy.name}.part")
        try {
            ParcelFileDescriptor.AutoCloseInputStream(file).use { from -> part.outputStream().use { from.copyTo(it) } }
            if (!part.renameTo(copy)) throw IOException("Couldn't keep the file")
        } finally {
            part.delete()
        }
        return Ebook.open(copy.path)
    }

    /** When its sentences are spoken in the book's audio, or null if it doesn't say or it's about other audio. */
    suspend fun times(ebook: Ebook, bookId: Long): EbookTimes? = withContext(Dispatchers.IO) {
        val book = app.library.book(bookId) ?: return@withContext null
        ebook.times(app.library.files(bookId), app.library.chapters(bookId), book.durationSecs)
    }

    private fun copyOf(bookId: Long) = File(root, "$bookId")

    /** Copies for books that are gone. */
    fun cleanUp() = app.backgroundScope.launch {
        val files = root.listFiles().orEmpty()
        if (files.isEmpty()) return@launch
        val known = app.library.booksWithEbooks().map { it.toString() }.toHashSet()
        files.filter { it.name !in known }.forEach { it.delete() }
    }

    val bytes: Long get() = root.listFiles().orEmpty().sumOf { it.length() }
}

private fun problem(e: Exception): String = when (e) {
    is EbookException -> e.message.orEmpty()
    is FileNotFoundException, is IllegalArgumentException -> "This ebook is no longer there. It may have been moved or deleted."
    is SecurityException -> "Android no longer lets Talewind read this ebook. Add it again."
    else -> "Couldn't get this ebook. Check your connection and try again."
}

private fun whyNot(ebook: Ebook) =
    if (ebook.hasTimes()) "This ebook has times for its sentences, but they're for another recording than this audiobook."
    else "This ebook doesn't say when its sentences are spoken, so Talewind can't follow along. That needs an EPUB with synchronized narration (media overlays)."

private val TEXT_SIZES = 12..36

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun EbookScreen(bookId: Long, vm: PlayerViewModel) {
    val app = LocalContext.current.talewind
    val close = { app.ebooks.open.value = null }
    BackHandler(onBack = close)
    val saved = remember(bookId) { app.library.ebook(bookId) } ?: return LaunchedEffect(Unit) { close() }
    var ebook by remember { mutableStateOf<Ebook?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var part by remember { mutableStateOf(saved.part) }
    var blocks by remember { mutableStateOf<List<EbookBlock>?>(null) }
    var goTo by remember { mutableStateOf(saved.block) }
    var choosing by remember { mutableStateOf(false) }
    val list = remember(blocks) { LazyListState(goTo.toInt().coerceAtMost((blocks?.size ?: 1) - 1).coerceAtLeast(0)) }
    val scope = rememberCoroutineScope()
    val ui by vm.ui.collectAsState()
    val prefs by app.settings.prefs.collectAsState()

    var times by remember { mutableStateOf<EbookTimes?>(null) }
    var following by rememberSaveable { mutableStateOf(true) }
    var explaining by remember { mutableStateOf(false) }
    LaunchedEffect(bookId) {
        try {
            val read = app.ebooks.read(saved)
            times = app.ebooks.times(read, bookId)
            ebook = read
        } catch (e: Exception) {
            error = problem(e)
        }
    }
    DisposableEffect(ebook) {
        val shown = ebook
        val shownTimes = times
        onDispose { shown?.close(); shownTimes?.close() }
    }
    LaunchedEffect(ebook, part) {
        val open = ebook ?: return@LaunchedEffect
        blocks = null
        blocks = withContext(Dispatchers.IO) { runCatching { open.part(part) }.getOrDefault(emptyList()) }
    }
    val current by remember(list) { derivedStateOf { list.firstVisibleItemIndex } }
    LaunchedEffect(current, blocks) {
        if (blocks != null) withContext(Dispatchers.IO) { app.library.setEbookPlace(bookId, part, current.toUInt()) }
    }
    fun open(newPart: UInt, block: UInt) {
        goTo = block
        if (newPart == part) scope.launch { list.scrollToItem(block.toInt()) } else part = newPart
    }

    // What's being read aloud, if this book is in the player.
    val spot by remember { derivedStateOf { if (ebook != null && ui.book?.id == bookId) times?.at(ui.positionSecs) else null } }
    LaunchedEffect(spot, following) { spot?.let { if (following && it.part != part) open(it.part, 0u) } }
    val dragged by list.interactionSource.collectIsDraggedAsState()
    LaunchedEffect(dragged) { if (dragged) following = false }
    // Where the sentence is in its block, once that's on screen.
    var lines by remember(list) { mutableStateOf<Pair<EbookSpot, ClosedFloatingPointRange<Float>>?>(null) }
    LaunchedEffect(spot, blocks, following, prefs.ebookTextSize) {
        val now = spot?.takeIf { following && it.part == part } ?: return@LaunchedEffect
        val index = blocks?.indexOfFirst { b -> b is EbookBlock.Text && b.runs.any { it.spoken == now.sentence } }?.takeIf { it >= 0 } ?: return@LaunchedEffect
        if (list.layoutInfo.visibleItemsInfo.none { it.index == index }) list.scrollToItem(index)
        val place = snapshotFlow { lines }.first { it?.first == now }!!.second
        val top = (list.layoutInfo.visibleItemsInfo.find { it.index == index } ?: return@LaunchedEffect).offset + place.start
        val height = list.layoutInfo.viewportSize.height
        // Not at every sentence: a page that keeps moving is hard to read.
        if (top < 0 || top + place.endInclusive - place.start > height * 0.8f) list.animateScrollBy(top - height * 0.2f)
    }
    val listenFrom = times?.let { t ->
        { sentence: String ->
            t.startOf(part, sentence)?.let { following = true; vm.listenFrom(bookId, it) }
            Unit
        }
    }

    val contents = remember(ebook) { ebook?.contents().orEmpty() }
    val count = ebook?.partCount() ?: 0u
    Scaffold(topBar = {
        TopAppBar(
            title = {
                Column {
                    Text(ebook?.title() ?: saved.name.substringBeforeLast('.'), maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.titleMedium)
                    contents.lastOrNull { it.part <= part }?.let { Text(it.title, maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodySmall) }
                }
            },
            navigationIcon = { IconButton(onClick = close) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Back") } },
            actions = {
                val playing = ui.book?.id == bookId && ui.isPlaying
                IconButton(onClick = { if (playing) vm.pause() else vm.listenFrom(bookId, null) }) { if (playing) Icon(Icons.Default.Pause, "Pause") else Icon(Icons.Default.PlayArrow, "Play") }
                if (ebook != null) IconButton(onClick = { if (times == null) explaining = true else following = !following }) {
                    val on = times != null && following
                    Icon(
                        Icons.Default.RecordVoiceOver,
                        if (times == null) "Why the text doesn't follow the audio" else if (on) "Stop following the audio" else "Follow the audio",
                        tint = if (on) MaterialTheme.colorScheme.primary else LocalContentColor.current.copy(alpha = if (times == null) 0.4f else 1f),
                    )
                }
                IconButton(onClick = { app.settings.update { it.copy(ebookTextSize = (it.ebookTextSize - 2).coerceIn(TEXT_SIZES)) } }, enabled = prefs.ebookTextSize > TEXT_SIZES.first) { Icon(Icons.Default.TextDecrease, "Smaller text") }
                IconButton(onClick = { app.settings.update { it.copy(ebookTextSize = (it.ebookTextSize + 2).coerceIn(TEXT_SIZES)) } }, enabled = prefs.ebookTextSize < TEXT_SIZES.last) { Icon(Icons.Default.TextIncrease, "Larger text") }
                if (contents.isNotEmpty()) IconButton(onClick = { choosing = true }) { Icon(Icons.AutoMirrored.Filled.List, "Contents") }
            },
        )
    }) { pad ->
        Box(Modifier.padding(pad).fillMaxSize(), contentAlignment = Alignment.TopCenter) {
            val shown = blocks
            val open = ebook
            when {
                error != null -> Text(error.orEmpty(), Modifier.align(Alignment.Center).padding(24.dp))
                open == null || shown == null -> CircularProgressIndicator(Modifier.align(Alignment.Center))
                // Lines get hard to read when they're as wide as a tablet.
                else -> LazyColumn(Modifier.widthIn(max = 640.dp).fillMaxSize(), state = list, contentPadding = PaddingValues(horizontal = 24.dp, vertical = 16.dp)) {
                    itemsIndexed(shown) { _, block ->
                        val now = spot?.takeIf { s -> s.part == part && block is EbookBlock.Text && block.runs.any { it.spoken == s.sentence } }
                        Block(open, block, prefs.ebookTextSize, now?.sentence, listenFrom) { if (now != null) lines = now to it }
                    }
                    item {
                        Row(Modifier.fillMaxWidth().padding(vertical = 16.dp), horizontalArrangement = Arrangement.SpaceBetween) {
                            TextButton(onClick = { following = false; open(part - 1u, 0u) }, enabled = part > 0u) { Text("Previous") }
                            TextButton(onClick = { following = false; open(part + 1u, 0u) }, enabled = part + 1u < count) { Text("Next") }
                        }
                    }
                }
            }
        }
    }
    if (explaining) ebook?.let { e ->
        AlertDialog(
            onDismissRequest = { explaining = false },
            title = { Text("The text can't follow the audio") },
            text = { Text(whyNot(e)) },
            confirmButton = { TextButton(onClick = { explaining = false }) { Text("OK") } },
        )
    }
    if (choosing) ModalBottomSheet(onDismissRequest = { choosing = false }) {
        val now = contents.indexOfLast { it.part <= part }
        LazyColumn(state = rememberLazyListState(initialFirstVisibleItemIndex = now.coerceAtLeast(0))) {
            itemsIndexed(contents) { i, entry ->
                Text(
                    entry.title,
                    Modifier.fillMaxWidth().clickable {
                        choosing = false
                        following = false
                        scope.launch {
                            val at = entry.anchor?.let { a -> withContext(Dispatchers.IO) { ebook?.placeOf(entry.part, a) } } ?: 0u
                            open(entry.part, at)
                        }
                    }.padding(start = 24.dp + 16.dp * entry.level.toInt().coerceAtMost(4), end = 24.dp, top = 14.dp, bottom = 14.dp),
                    color = if (i == now) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface,
                )
            }
        }
    }
}

private fun styled(runs: List<EbookRun>, reading: String?, mark: Color, onListen: ((String) -> Unit)?): AnnotatedString = buildAnnotatedString {
    fun add(r: EbookRun) = withStyle(SpanStyle(fontWeight = if (r.bold) FontWeight.Bold else null, fontStyle = if (r.italic) FontStyle.Italic else null)) { append(r.text) }
    var i = 0
    while (i < runs.size) {
        val sentence = runs[i].spoken
        if (sentence == null || onListen == null) { add(runs[i++]); continue }
        // The whole sentence is one link, also when part of it is in italics.
        val end = (i until runs.size).firstOrNull { runs[it].spoken != sentence } ?: runs.size
        withLink(LinkAnnotation.Clickable(sentence) { onListen(sentence) }) {
            withStyle(SpanStyle(background = if (sentence == reading) mark else Color.Unspecified)) { runs.subList(i, end).forEach(::add) }
        }
        i = end
    }
}

/** From the top of the line where the sentence starts to the bottom of the one where it ends. */
private fun linesOf(sentence: String, runs: List<EbookRun>, layout: TextLayoutResult): ClosedFloatingPointRange<Float> {
    val first = runs.indexOfFirst { it.spoken == sentence }
    val last = runs.indexOfLast { it.spoken == sentence }
    val start = runs.take(first).sumOf { it.text.length }
    val end = runs.take(last + 1).sumOf { it.text.length } - 1
    return layout.getLineTop(layout.getLineForOffset(start))..layout.getLineBottom(layout.getLineForOffset(end.coerceAtLeast(start)))
}

@Composable
private fun Block(ebook: Ebook, block: EbookBlock, size: Int, reading: String?, onListen: ((String) -> Unit)?, onPlaced: (ClosedFloatingPointRange<Float>) -> Unit) = when (block) {
    is EbookBlock.Text -> {
        val heading = block.heading.toInt()
        val mark = MaterialTheme.colorScheme.primaryContainer
        val listen by rememberUpdatedState(onListen)
        var layout by remember(block) { mutableStateOf<TextLayoutResult?>(null) }
        LaunchedEffect(reading, layout) { layout?.let { if (reading != null) onPlaced(linesOf(reading, block.runs, it)) } }
        val scale = when (heading) { 0 -> 1f; 1 -> 1.6f; 2 -> 1.4f; 3 -> 1.2f; else -> 1.1f }
        Text(
            remember(block, reading, mark, onListen == null) { styled(block.runs, reading, mark, if (onListen == null) null else { s -> listen?.invoke(s) }) },
            Modifier.fillMaxWidth()
                .padding(start = if (block.quote) 24.dp else 0.dp, top = if (heading > 0) 16.dp else 0.dp, bottom = 12.dp)
                .then(if (heading > 0) Modifier.semantics { heading() } else Modifier),
            style = TextStyle(
                color = MaterialTheme.colorScheme.onSurface,
                fontFamily = FontFamily.Serif,
                fontSize = (size * scale).sp,
                lineHeight = (size * scale * 1.5f).sp,
                fontWeight = if (heading > 0) FontWeight.Bold else null,
            ),
            onTextLayout = { layout = it },
        )
    }
    is EbookBlock.Picture -> {
        val picture by produceState<ImageBitmap?>(null, block) { value = withContext(Dispatchers.IO) { runCatching { picture(ebook.picture(block.path)) }.getOrNull() } }
        val shown = picture
        if (shown != null) {
            Image(shown, block.about, Modifier.fillMaxWidth().padding(bottom = 12.dp).heightIn(max = 560.dp), contentScale = ContentScale.Fit)
        } else {
            Text(block.about.orEmpty(), Modifier.padding(bottom = 12.dp), style = MaterialTheme.typography.bodySmall)
        }
    }
    EbookBlock.Line -> HorizontalDivider(Modifier.padding(horizontal = 64.dp, vertical = 20.dp))
}

private fun picture(bytes: ByteArray): ImageBitmap? {
    val size = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeByteArray(bytes, 0, bytes.size, size)
    val options = BitmapFactory.Options().apply { inSampleSize = (maxOf(size.outWidth, size.outHeight) / 1600).coerceAtLeast(1) }
    return BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)?.asImageBitmap()
}

/** The player's button, for books that have an ebook. */
@Composable
fun EbookButton(book: Book) {
    val ebooks = LocalContext.current.talewind.ebooks
    if (remember(book.id) { ebooks.of(book) } == null) return
    IconButton(onClick = { ebooks.open.value = book.id }) { Icon(Icons.AutoMirrored.Filled.MenuBook, "Open ebook") }
}

/** A book's ebook, to open, replace and remove. */
@Composable
fun EbookDialog(book: Book, onDone: () -> Unit) {
    val ebooks = LocalContext.current.talewind.ebooks
    val scope = rememberCoroutineScope()
    var now by remember { mutableStateOf(ebooks.of(book)) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    val pick = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) scope.launch {
            busy = true
            error = null
            try {
                ebooks.set(book, uri)
            } catch (e: Exception) {
                error = problem(e)
            }
            now = ebooks.of(book)
            busy = false
        }
    }
    val choose = { pick.launch(arrayOf("application/epub+zip", "application/octet-stream")) }
    AlertDialog(
        onDismissRequest = onDone,
        title = { Text("Ebook") },
        text = {
            Column {
                val ebook = now
                Text(ebook?.name ?: "Add this book's EPUB file, to read it in Talewind.")
                error?.let { Text(it, Modifier.padding(top = 12.dp), color = MaterialTheme.colorScheme.error) }
                if (busy) LinearProgressIndicator(Modifier.fillMaxWidth().padding(top = 12.dp))
                if (ebook != null) Row {
                    TextButton(onClick = choose, enabled = !busy) { Text("Replace") }
                    TextButton(onClick = { ebooks.remove(book); now = null }, enabled = !busy) { Text("Remove") }
                }
            }
        },
        confirmButton = {
            if (now == null) TextButton(onClick = choose, enabled = !busy) { Text("Add an EPUB") }
            else TextButton(onClick = { ebooks.open.value = book.id; onDone() }, enabled = !busy) { Text("Open") }
        },
        dismissButton = { TextButton(onClick = onDone) { Text("Done") } },
    )
}
