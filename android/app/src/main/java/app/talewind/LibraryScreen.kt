package app.talewind

import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.List
import androidx.compose.material.icons.automirrored.filled.MenuBook
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.DriveFileMove
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import coil3.compose.AsyncImage
import kotlinx.coroutines.delay
import sh.calvin.reorderable.ReorderableCollectionItemScope
import sh.calvin.reorderable.ReorderableItem
import sh.calvin.reorderable.rememberReorderableLazyGridState
import sh.calvin.reorderable.rememberReorderableLazyListState
import uniffi.talewind_core.Book
import uniffi.talewind_core.BookFilter
import uniffi.talewind_core.Folder
import uniffi.talewind_core.SortBy

private val sortNames = listOf(
    SortBy.RECENT to "Most recent", SortBy.TITLE to "Title", SortBy.AUTHOR to "Author",
    SortBy.ADDED to "Newest in library", SortBy.DURATION to "Longest", SortBy.MANUAL to "My order",
)
private val filterNames = listOf(
    BookFilter.ALL to "All", BookFilter.IN_PROGRESS to "In progress", BookFilter.NOT_STARTED to "Not started", BookFilter.FINISHED to "Finished",
)

/** What the library screen is asking about. */
private enum class Ask { NewFolder, FolderForSelection, Move, Rename, Combine, Delete, Genre, Hardcover, Pdfs, Ebook, Cue, Skip }

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun LibraryScreen(
    library: LibraryViewModel,
    player: PlayerViewModel,
    snackbar: SnackbarHostState,
    onOpenPodcasts: () -> Unit,
    onOpenMusic: () -> Unit,
    onOpenServer: () -> Unit,
    onOpenSettings: () -> Unit,
) {
    val ui by library.ui.collectAsState()
    val playing by player.ui.collectAsState()
    val prefs by LocalContext.current.talewind.settings.prefs.collectAsState()
    var ask by remember { mutableStateOf<Ask?>(null) }
    val music = LocalContext.current.talewind.music
    val hasMusic = listOf(music.server.collectAsState().value, music.phone.collectAsState().value).any { it != null }
    var askCloud by remember { mutableStateOf(false) }
    val app = LocalContext.current.talewind
    val changes by app.libraryChanges.collectAsState()
    val hasPodcasts = remember(changes) { app.library.podcasts().isNotEmpty() }
    val linked = LocalContext.current.talewind.linked
    val checking by linked.progress.collectAsState()
    val files = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { if (it.isNotEmpty()) library.importFiles(it) }
    val tree = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { it?.let(library::linkFolder) }
    PickAfterSignIn(tree::launch)
    BackHandler(enabled = ui.selecting || ui.query != null || ui.folder != null, onBack = library::back)

    Scaffold(
        topBar = {
            when {
                ui.selecting -> SelectionBar(ui, library, onAsk = { ask = it })
                ui.query != null -> SearchBar(ui.query.orEmpty(), library)
                else -> TopAppBar(
                    title = { Text(ui.folder?.name ?: "Library", maxLines = 1, overflow = TextOverflow.Ellipsis) },
                    navigationIcon = {
                        if (ui.folder != null) IconButton(onClick = library::back) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Back") }
                    },
                    actions = {
                        IconButton(onClick = { library.search("") }) { Icon(Icons.Default.Search, "Search") }
                        // Only for those who use them: this is a book player first.
                        if (hasPodcasts) IconButton(onClick = onOpenPodcasts) { Icon(Icons.Default.Podcasts, "Podcasts") }
                        if (hasMusic) IconButton(onClick = onOpenMusic) { Icon(Icons.Default.MusicNote, "Music") }
                        SortMenu(ui.sort, prefs.grid, library)
                        SyncButton(player)
                        IconButton(onClick = onOpenServer) { Icon(Icons.Default.Cloud, "Connections") }
                        IconButton(onClick = onOpenSettings) { Icon(Icons.Default.Settings, "Settings") }
                    },
                )
            }
        },
        floatingActionButton = {
            if (!ui.selecting) {
                Box {
                    var open by remember { mutableStateOf(false) }
                    FloatingActionButton(onClick = { open = true }) { Icon(Icons.Default.Add, "Add") }
                    DropdownMenu(open, onDismissRequest = { open = false }) {
                        MenuItem("Add files", Icons.Default.AudioFile) { open = false; files.launch(Importer.PICKABLE) }
                        MenuItem("Add a folder", Icons.Default.DriveFolderUpload) { open = false; tree.launch(null) }
                        MenuItem("Add a cloud folder", Icons.Default.CloudDownload) { open = false; askCloud = true }
                        MenuItem("Connect to a server", Icons.Default.Cloud) { open = false; onOpenServer() }
                        MenuItem("New library folder", Icons.Default.CreateNewFolder) { open = false; ask = Ask.NewFolder }
                        if (!hasPodcasts) MenuItem("Podcasts", Icons.Default.Podcasts) { open = false; onOpenPodcasts() }
                        if (!hasMusic) MenuItem("Music", Icons.Default.MusicNote) { open = false; onOpenMusic() }
                    }
                }
            }
        },
        snackbarHost = { SnackbarHost(snackbar) },
        bottomBar = { if (playing.book != null) PlayerBar(player, playing) },
    ) { pad ->
        Column(Modifier.padding(pad).fillMaxSize()) {
            val copying by LocalContext.current.talewind.opened.progress.collectAsState()
            copying?.let {
                LinearProgressIndicator(Modifier.fillMaxWidth())
                Text(it, Modifier.padding(horizontal = 16.dp, vertical = 4.dp), style = MaterialTheme.typography.bodySmall)
            }
            val adding = ui.importing ?: checking?.found
            if (adding != null) {
                LinearProgressIndicator(Modifier.fillMaxWidth())
                Row(Modifier.padding(start = 16.dp, end = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        if (ui.importing == null && checking?.cloud == true) "Listing books… $adding. They're only downloaded when you play them." else "Adding books… $adding",
                        Modifier.weight(1f).padding(vertical = 4.dp),
                        style = MaterialTheme.typography.bodySmall,
                    )
                    if (ui.importing == null) TextButton(onClick = linked::stop) { Text("Stop") }
                }
            }
            Row(Modifier.horizontalScroll(rememberScrollState()).padding(horizontal = 16.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (ui.linked.isNotEmpty()) FolderMenu(ui.linked, library)
                filterNames.forEach { (f, name) -> FilterChip(selected = ui.filter == f, onClick = { library.filter(f) }, label = { Text(name) }) }
            }
            // Not while listening, and each book only once.
            val unknown = ui.askAbout?.takeIf { !playing.isPlaying && ui.whole && !ui.selecting }
            if (unknown != null) AskGenre(unknown, library)
            if (ui.shelf.books.isEmpty() && ui.shelf.folders.isEmpty()) {
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    val plain = ui.query.isNullOrBlank() && ui.filter == BookFilter.ALL
                    Text(
                        when {
                            !plain -> "No books found"
                            ui.folder != null -> "This folder is empty"
                            ui.linked.isNotEmpty() -> "Open “Folders” to find a book. The ones you start or download show up here."
                            else -> "Tap + to add audiobooks or connect to Audiobookshelf, Jellyfin or Plex"
                        },
                        Modifier.padding(32.dp), textAlign = TextAlign.Center,
                    )
                }
            } else {
                val lib = LocalContext.current.library
                val current = playing.book?.id
                // The folders around the book in the player, so it can be found from the top.
                val around = remember(current, ui.shelf) {
                    generateSequence(current?.let(lib::book)?.folderId?.let(lib::folder)) { it.parentId?.let(lib::folder) }.mapTo(HashSet()) { it.id }
                }
                val inside = { f: Folder -> playing.book?.title.takeIf { f.id in around } }
                val onBook = { b: Book -> if (ui.selecting) library.toggle(b) else player.play(b) }
                val onFolder = { f: Folder -> if (ui.selecting) library.toggle(f) else library.openFolder(f) }
                // Room to scroll the last row clear of the + button.
                val room = PaddingValues(bottom = 88.dp)
                val folderItem = @Composable { f: Folder, handle: Handle? -> FolderItem(f, inside(f), prefs.grid, f.id in ui.folders, { onFolder(f) }, { library.toggle(f) }, handle) }
                val bookItem = @Composable { b: Book, handle: Handle? -> BookItem(b, b.id == current, prefs.grid, b.id in ui.books, { onBook(b) }, { library.toggle(b) }, handle) }
                val folders = ui.shelf.folders
                val books = ui.shelf.books
                if (prefs.grid) {
                    val state = rememberLazyGridState()
                    val drag = rememberReorderableLazyGridState(state) { from, to -> library.dragged(from.key, to.key) }
                    LazyVerticalGrid(GridCells.Adaptive(150.dp), state = state, contentPadding = room, modifier = Modifier.fillMaxSize()) {
                        items(folders, key = { "f${it.id}" }) { f ->
                            ReorderableItem(drag, "f${f.id}", enabled = ui.canArrange) { folderItem(f, if (ui.canArrange) ({ FolderHandle(f, folders, library) }) else null) }
                        }
                        items(books, key = { "b${it.id}" }) { b ->
                            ReorderableItem(drag, "b${b.id}", enabled = ui.canArrange) { bookItem(b, if (ui.canArrange) ({ BookHandle(b, books, library) }) else null) }
                        }
                    }
                } else {
                    val state = rememberLazyListState()
                    val drag = rememberReorderableLazyListState(state) { from, to -> library.dragged(from.key, to.key) }
                    LazyColumn(state = state, contentPadding = room, modifier = Modifier.fillMaxSize()) {
                        items(folders, key = { "f${it.id}" }) { f ->
                            ReorderableItem(drag, "f${f.id}", enabled = ui.canArrange) { folderItem(f, if (ui.canArrange) ({ FolderHandle(f, folders, library) }) else null) }
                        }
                        items(books, key = { "b${it.id}" }) { b ->
                            ReorderableItem(drag, "b${b.id}", enabled = ui.canArrange) { bookItem(b, if (ui.canArrange) ({ BookHandle(b, books, library) }) else null) }
                        }
                    }
                }
            }
        }
    }
    if (askCloud) CloudFolderDialog(onDone = { askCloud = false }, onPick = tree::launch)
    ask?.let { Question(it, ui, library, onDone = { ask = null }) }
}

@Composable
private fun AskGenre(book: Book, library: LibraryViewModel) {
    var choosing by remember(book.id) { mutableStateOf(false) }
    Card(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp)) {
        Text("What type of book is “${book.title}”?", Modifier.padding(start = 16.dp, end = 16.dp, top = 12.dp), style = MaterialTheme.typography.titleSmall)
        Text("Your listening stats show the types of books you listen to.", Modifier.padding(horizontal = 16.dp), style = MaterialTheme.typography.bodySmall)
        Row(Modifier.align(Alignment.End).padding(horizontal = 8.dp)) {
            TextButton(onClick = { library.setGenre(listOf(book.id), null) }) { Text("Skip") }
            TextButton(onClick = { choosing = true }) { Text("Choose") }
        }
    }
    if (choosing) GenreDialog(book.title, onDone = { choosing = false }) { library.setGenre(listOf(book.id), it) }
}

@Composable
private fun FolderMenu(shelves: List<LinkedShelf>, library: LibraryViewModel) {
    Box {
        var open by remember { mutableStateOf(false) }
        AssistChip(
            onClick = { open = true },
            label = { Text("Folders") },
            leadingIcon = { Icon(Icons.Default.FolderOpen, contentDescription = null, Modifier.size(18.dp)) },
            trailingIcon = { Icon(Icons.Default.ArrowDropDown, contentDescription = null, Modifier.size(18.dp)) },
        )
        DropdownMenu(open, onDismissRequest = { open = false }) {
            shelves.forEach { s -> MenuItem(s.folder.name, if (s.cloud) Icons.Default.Cloud else Icons.Default.PhoneAndroid) { open = false; library.openLinked(s) } }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun SearchBar(query: String, library: LibraryViewModel) {
    val focus = remember { FocusRequester() }
    LaunchedEffect(Unit) { focus.requestFocus() }
    TopAppBar(
        title = {
            TextField(
                value = query,
                onValueChange = library::search,
                placeholder = { Text("Title or author") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth().focusRequester(focus),
            )
        },
        navigationIcon = { IconButton(onClick = { library.search(null) }) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Close search") } },
    )
}

@Composable
private fun SortMenu(sort: SortBy, grid: Boolean, library: LibraryViewModel) {
    val settings = LocalContext.current.talewind.settings
    Box {
        var open by remember { mutableStateOf(false) }
        IconButton(onClick = { open = true }) { Icon(Icons.Default.SwapVert, "Sort and layout") }
        DropdownMenu(open, onDismissRequest = { open = false }) {
            sortNames.forEach { (by, name) ->
                MenuItem(name, if (by == sort) Icons.Default.Check else null) { open = false; library.sort(by) }
            }
            HorizontalDivider()
            MenuItem("List", if (!grid) Icons.Default.Check else null) { open = false; settings.update { it.copy(grid = false) } }
            MenuItem("Grid", if (grid) Icons.Default.Check else null) { open = false; settings.update { it.copy(grid = true) } }
        }
    }
}

@Composable
fun MenuItem(text: String, icon: ImageVector?, enabled: Boolean = true, onClick: () -> Unit) {
    DropdownMenuItem(
        text = { Text(text) },
        // An empty icon keeps the names lined up.
        leadingIcon = { if (icon != null) Icon(icon, contentDescription = null) else Spacer(Modifier.size(24.dp)) },
        enabled = enabled,
        onClick = onClick,
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun SelectionBar(ui: LibraryUi, library: LibraryViewModel, onAsk: (Ask) -> Unit) {
    val count = ui.books.size + ui.folders.size
    val book = ui.selectedBooks.singleOrNull()?.takeIf { ui.folders.isEmpty() }
    val connected by LocalContext.current.talewind.hardcover.username.collectAsState()
    TopAppBar(
        title = { Text("$count selected") },
        navigationIcon = { IconButton(onClick = library::clearSelection) { Icon(Icons.Default.Close, "Clear selection") } },
        actions = {
            IconButton(onClick = { onAsk(Ask.Move) }) { Icon(Icons.AutoMirrored.Filled.DriveFileMove, "Move") }
            IconButton(onClick = { onAsk(Ask.Delete) }) { Icon(Icons.Default.Delete, "Remove") }
            Box {
                var open by remember { mutableStateOf(false) }
                fun then(action: () -> Unit) = { open = false; action() }
                IconButton(onClick = { open = true }) { Icon(Icons.Default.MoreVert, "More") }
                DropdownMenu(open, onDismissRequest = { open = false }) {
                    if (ui.folders.isEmpty()) {
                        if (ui.selectedBooks.any { !it.finished }) MenuItem("Mark as finished", Icons.Default.Done, onClick = then { library.setFinished(true) })
                        if (ui.selectedBooks.any { it.finished }) MenuItem("Mark as unfinished", Icons.Default.RemoveDone, onClick = then { library.setFinished(false) })
                        if (ui.selectedBooks.any { it.downloadable }) {
                            MenuItem("Download", Icons.Default.Download, onClick = then { library.download() })
                            MenuItem("Remove download", Icons.Default.DeleteSweep, onClick = then { library.removeDownloads() })
                        }
                        MenuItem("Jump to start", Icons.Default.RestartAlt, onClick = then { library.jumpToStart() })
                    }
                    if (count == 1) MenuItem("Edit details", Icons.Default.Edit, onClick = then { onAsk(Ask.Rename) })
                    if (ui.folders.isEmpty()) MenuItem("Type of book", Icons.Default.Category, onClick = then { onAsk(Ask.Genre) })
                    if (ui.selectedBooks.isNotEmpty()) MenuItem("Skip the start and end", Icons.Default.ContentCut, onClick = then { onAsk(Ask.Skip) })
                    // Servers give their books' chapters.
                    if (book != null && book.remoteItem == null) MenuItem("Chapters from a .cue file", Icons.AutoMirrored.Filled.List, onClick = then { onAsk(Ask.Cue) })
                    if (book != null) MenuItem("PDFs", Icons.Default.PictureAsPdf, onClick = then { onAsk(Ask.Pdfs) })
                    if (book != null) MenuItem("Ebook", Icons.AutoMirrored.Filled.MenuBook, onClick = then { onAsk(Ask.Ebook) })
                    if (book != null && connected != null) MenuItem("Link to Hardcover", Icons.Default.Link, onClick = then { onAsk(Ask.Hardcover) })
                    MenuItem("Put in a new folder", Icons.Default.CreateNewFolder, onClick = then { onAsk(Ask.FolderForSelection) })
                    if (ui.books.size > 1 && ui.folders.isEmpty() && ui.selectedBooks.none { it.downloadable }) {
                        MenuItem("Combine into one book", Icons.Default.MergeType, onClick = then { onAsk(Ask.Combine) })
                    }
                    if (book?.isVolume == true && !book.cloud) MenuItem("Split into a folder", Icons.Default.CallSplit, onClick = then { library.splitVolume(book) })
                    MenuItem("Select all", Icons.Default.SelectAll, onClick = then { library.selectAll() })
                }
            }
        },
    )
}

@Composable
private fun Question(ask: Ask, ui: LibraryUi, library: LibraryViewModel, onDone: () -> Unit) {
    when (ask) {
        Ask.NewFolder -> TextDialog("New folder", "Name", "", "Create", onDone) { name, _ -> library.createFolder(name, withSelection = false) }
        Ask.FolderForSelection -> TextDialog("Put in a new folder", "Name", "", "Create", onDone) { name, _ -> library.createFolder(name, withSelection = true) }
        Ask.Combine -> TextDialog(
            "Combine into one book", "Title", ui.selectedBooks.firstOrNull()?.title.orEmpty(), "Combine", onDone,
            note = "They play in the order shown in the list, each as its own chapter.",
        ) { title, _ -> library.combine(title) }
        Ask.Skip -> {
            val books = remember { ui.books.toList() }
            SkipDialog(books) { onDone(); library.clearSelection() }
        }
        Ask.Cue -> ui.selectedBooks.singleOrNull()?.let { CueDialog(it) { onDone(); library.clearSelection() } } ?: onDone()
        Ask.Pdfs -> ui.selectedBooks.singleOrNull()?.let { PdfDialog(it) { onDone(); library.clearSelection() } } ?: onDone()
        Ask.Ebook -> ui.selectedBooks.singleOrNull()?.let { EbookDialog(it) { onDone(); library.clearSelection() } } ?: onDone()
        Ask.Hardcover -> ui.selectedBooks.singleOrNull()?.let { HardcoverLinkDialog(it) { onDone(); library.clearSelection() } } ?: onDone()
        Ask.Genre -> {
            val books = remember { ui.books.toList() }
            GenreDialog(ui.selectedBooks.singleOrNull()?.title ?: "Type of these ${books.size} books", onDone) { library.setGenre(books, it) }
        }
        Ask.Rename -> {
            val book = ui.selectedBooks.firstOrNull()
            val folder = ui.selectedFolders.firstOrNull()
            if (book != null) {
                TextDialog("Edit details", "Title", book.title, "Save", onDone, second = "Author", secondValue = book.author.orEmpty()) { title, author -> library.rename(book, title, author) }
            } else if (folder != null) {
                TextDialog("Rename folder", "Name", folder.name, "Save", onDone) { name, _ -> library.rename(folder, name) }
            } else {
                onDone()
            }
        }
        Ask.Move -> {
            val folders = remember { library.folderPaths().filter { it.id !in ui.folders } }
            AlertDialog(
                onDismissRequest = onDone,
                title = { Text("Move to") },
                text = {
                    LazyColumn {
                        item { TextButton(onClick = { library.moveSelection(null); onDone() }) { Text("Library") } }
                        items(folders, key = { it.id }) { f -> TextButton(onClick = { library.moveSelection(f.id); onDone() }) { Text(f.name) } }
                    }
                },
                confirmButton = { TextButton(onClick = onDone) { Text("Cancel") } },
            )
        }
        Ask.Delete -> {
            val what = if (ui.folders.isNotEmpty()) "Remove from the library?" else if (ui.books.size == 1) "Remove “${ui.selectedBooks.firstOrNull()?.title}”?" else "Remove ${ui.books.size} books?"
            val filled = ui.selectedFolders.any { it.bookCount > 0u }
            val opened = LocalContext.current.talewind.opened
            val copies = remember { ui.selectedBooks.any { opened.isCopy(it) } || filled && opened.any }
            AlertDialog(
                onDismissRequest = onDone,
                title = { Text(what) },
                text = { Text("Your place and bookmarks go too. " + if (copies) "So do Talewind's own copies of files that other apps opened or shared. All other audio files stay where they are." else "The audio files stay where they are.") },
                confirmButton = {
                    Row {
                        if (filled) TextButton(onClick = { library.deleteSelection(withContents = false); onDone() }) { Text("Folder only") }
                        TextButton(onClick = { library.deleteSelection(withContents = true); onDone() }) { Text(if (filled) "Everything" else "Remove") }
                    }
                },
                dismissButton = { TextButton(onClick = onDone) { Text("Cancel") } },
            )
        }
    }
}

/** Asks for a line of text, or two. Confirms only with something in the first. */
@Composable
fun TextDialog(
    title: String,
    label: String,
    value: String,
    confirm: String,
    onDone: () -> Unit,
    note: String? = null,
    second: String? = null,
    secondValue: String = "",
    allowEmpty: Boolean = false,
    onConfirm: (String, String) -> Unit,
) {
    var text by remember { mutableStateOf(value) }
    var other by remember { mutableStateOf(secondValue) }
    AlertDialog(
        onDismissRequest = onDone,
        title = { Text(title) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                note?.let { Text(it) }
                OutlinedTextField(text, { text = it }, label = { Text(label) }, modifier = Modifier.fillMaxWidth())
                second?.let { OutlinedTextField(other, { other = it }, label = { Text(it) }, modifier = Modifier.fillMaxWidth()) }
            }
        },
        confirmButton = {
            TextButton(enabled = allowEmpty || text.isNotBlank(), onClick = { onDone(); onConfirm(text.trim(), other.trim()) }) { Text(confirm) }
        },
        dismissButton = { TextButton(onClick = onDone) { Text("Cancel") } },
    )
}

private typealias Handle = @Composable () -> Unit

/** Folders stay above books, so each only trades places with its own kind. */
private fun LibraryViewModel.dragged(from: Any, to: Any) {
    val (a, b) = from as? String to to as? String
    if (a == null || b == null || a[0] != b[0]) return
    val (id, place) = a.drop(1).toLong() to b.drop(1).toLong()
    if (a[0] == 'f') moveFolder(id, place) else moveBook(id, place)
}

@Composable
private fun ReorderableCollectionItemScope.FolderHandle(f: Folder, all: List<Folder>, library: LibraryViewModel) =
    DragHandle(f.name, all.map { it.id }, f.id, library::moveFolder, library::arranged)

@Composable
private fun ReorderableCollectionItemScope.BookHandle(b: Book, all: List<Book>, library: LibraryViewModel) =
    DragHandle(b.title, all.map { it.id }, b.id, library::moveBook, library::arranged)

/** Screen readers can't drag, so they get the two moves as actions. */
@Composable
private fun ReorderableCollectionItemScope.DragHandle(name: String, all: List<Long>, id: Long, move: (Long, Long) -> Unit, onDone: () -> Unit) {
    val touch = LocalHapticFeedback.current
    val at = all.indexOf(id)
    fun step(label: String, to: Long?) = to?.let { CustomAccessibilityAction(label) { move(id, it); onDone(); true } }
    Box(
        Modifier.size(48.dp)
            .draggableHandle(onDragStarted = { touch.performHapticFeedback(HapticFeedbackType.LongPress) }, onDragStopped = onDone)
            .semantics {
                contentDescription = "Drag to move $name"
                customActions = listOfNotNull(step("Move up", all.getOrNull(at - 1)), step("Move down", all.getOrNull(at + 1)))
            },
        contentAlignment = Alignment.Center,
    ) { Icon(Icons.Default.DragHandle, contentDescription = null) }
}

@Composable
private fun FolderItem(f: Folder, playing: String?, grid: Boolean, selected: Boolean, onClick: () -> Unit, onLongClick: () -> Unit, handle: Handle?) {
    val count = if (f.bookCount == 1u) "1 book" else "${f.bookCount} books"
    LibraryItem(f.name, listOfNotNull(count, playing?.let { "in the player: $it" }).joinToString(" · "), f.progress.toFloat(), false, grid, selected, onClick, onLongClick, handle) { m ->
        Box(m.background(MaterialTheme.colorScheme.secondaryContainer), contentAlignment = Alignment.Center) {
            Icon(Icons.Default.Folder, "Folder", tint = MaterialTheme.colorScheme.onSecondaryContainer)
        }
    }
}

@Composable
private fun BookItem(b: Book, playing: Boolean, grid: Boolean, selected: Boolean, onClick: () -> Unit, onLongClick: () -> Unit, handle: Handle?) {
    val left = if (b.finished) "Finished" else if (b.positionSecs >= 1) "${duration(b.durationSecs - b.positionSecs)} left" else duration(b.durationSecs)
    LibraryItem(b.title, listOfNotNull("In the player".takeIf { playing }, b.author, left.takeIf { b.finished || b.durationSecs > 0 }, sourceAndSync(b), downloadText(b)).joinToString(" · "), progress(b), b.finished, grid, selected, onClick, onLongClick, handle) { m -> Cover(b, m) }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun LibraryItem(
    title: String,
    details: String,
    progress: Float,
    finished: Boolean,
    grid: Boolean,
    selected: Boolean,
    onClick: () -> Unit,
    onLongClick: () -> Unit,
    handle: Handle?,
    cover: @Composable (Modifier) -> Unit,
) {
    val color = if (selected) MaterialTheme.colorScheme.secondaryContainer else MaterialTheme.colorScheme.surface
    val touch = Modifier
        .combinedClickable(onClick = onClick, onLongClickLabel = "Select", onLongClick = onLongClick)
        .semantics { this.selected = selected }
    val bar = @Composable {
        if (progress > 0 && !finished) {
            LinearProgressIndicator(
                progress = { progress },
                modifier = Modifier.fillMaxWidth().padding(top = 4.dp).semantics { contentDescription = "${(progress * 100).toInt()} percent listened" },
            )
        }
    }
    if (grid) {
        Column(Modifier.padding(6.dp).clip(RoundedCornerShape(10.dp)).background(color).then(touch).padding(6.dp)) {
            Box {
                cover(Modifier.fillMaxWidth().aspectRatio(1f).clip(RoundedCornerShape(8.dp)))
                handle?.let { Box(Modifier.align(Alignment.TopEnd).background(color.copy(alpha = 0.8f), RoundedCornerShape(bottomStart = 8.dp))) { it() } }
            }
            Text(title, maxLines = 2, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.titleSmall, modifier = Modifier.padding(top = 6.dp))
            Text(details, maxLines = 2, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodySmall)
            bar()
        }
    } else {
        ListItem(
            modifier = touch,
            colors = ListItemDefaults.colors(containerColor = color),
            leadingContent = { cover(Modifier.size(56.dp).clip(RoundedCornerShape(6.dp))) },
            headlineContent = { Text(title, maxLines = 2, overflow = TextOverflow.Ellipsis) },
            supportingContent = {
                Column {
                    Text(details)
                    bar()
                }
            },
            trailingContent = if (selected) ({ Icon(Icons.Default.CheckCircle, contentDescription = null) }) else handle,
        )
    }
}

/** The book's cover, over a plain one that shows while it loads or when there is none. */
@Composable
fun Cover(book: Book, modifier: Modifier) {
    val context = LocalContext.current
    var fetched by remember(book.id) { mutableStateOf(false) }
    LaunchedEffect(book.id) {
        // Not for books that only scroll by.
        delay(300)
        if (Covers.fetch(context, book)) fetched = true
    }
    Box(modifier.background(MaterialTheme.colorScheme.surfaceVariant), contentAlignment = Alignment.Center) {
        Icon(Icons.Default.Headphones, contentDescription = null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
        AsyncImage(
            model = remember(book, fetched) { Covers.of(context, book) },
            contentDescription = null,
            contentScale = ContentScale.Crop,
            modifier = Modifier.fillMaxSize(),
        )
    }
}

private fun progress(b: Book) = if (b.durationSecs <= 0) 0f else (b.positionSecs / b.durationSecs).toFloat().coerceIn(0f, 1f)

fun duration(secs: Double): String {
    val minutes = (secs / 60).toLong().coerceAtLeast(0)
    return if (minutes >= 60) "${minutes / 60} h ${minutes % 60} min" else "$minutes min"
}
