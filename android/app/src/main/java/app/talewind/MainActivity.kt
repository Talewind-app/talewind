package app.talewind

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.colorResource
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import uniffi.talewind_core.Book
import uniffi.talewind_core.SleepTimer

class MainActivity : ComponentActivity() {
    private val vm: PlayerViewModel by viewModels()
    private val abs: AbsViewModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent { MaterialTheme(colorScheme = darkColorScheme()) { TalewindRoot(vm, abs) } }
    }

    override fun onStart() {
        super.onStart()
        vm.syncWithServer()
    }
}

@Composable
fun TalewindRoot(vm: PlayerViewModel, abs: AbsViewModel) {
    val account = LocalContext.current.talewind.absAccount
    val message by vm.message.collectAsState()
    val snackbar = remember { SnackbarHostState() }
    var showServer by rememberSaveable { mutableStateOf(false) }
    LaunchedEffect(message) {
        message?.let {
            snackbar.showSnackbar(it)
            vm.message.value = null
        }
    }
    if (showServer) {
        AbsScreen(abs, vm, snackbar, coverUrl = { account.client.value?.coverUrl(it) }, onBack = { showServer = false })
    } else {
        TalewindScreen(vm, snackbar, onOpenServer = { showServer = true })
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun TalewindScreen(vm: PlayerViewModel, snackbar: SnackbarHostState, onOpenServer: () -> Unit) {
    val context = LocalContext.current
    val books by vm.books.collectAsState()
    val ui by vm.ui.collectAsState()
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        Importer.import(context, uris)
        vm.refresh()
    }
    var showIcons by remember { mutableStateOf(false) }
    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("Library") },
                actions = {
                    IconButton(onClick = onOpenServer) { Icon(Icons.Default.Cloud, contentDescription = "Audiobookshelf server") }
                    IconButton(onClick = { showIcons = true }) { Icon(Icons.Default.Palette, contentDescription = "App icon") }
                },
            )
        },
        floatingActionButton = {
            FloatingActionButton(onClick = { picker.launch(arrayOf("audio/*")) }) {
                Icon(Icons.Default.Add, contentDescription = "Import audiobooks")
            }
        },
        snackbarHost = { SnackbarHost(snackbar) },
        bottomBar = { if (ui.book != null) PlayerBar(vm, ui) },
    ) { pad ->
        if (books.isEmpty()) {
            Box(Modifier.padding(pad).fillMaxSize(), contentAlignment = Alignment.Center) {
                Text("Tap + to import audiobooks, or the cloud to connect to Audiobookshelf", Modifier.padding(32.dp), textAlign = TextAlign.Center)
            }
        }
        LazyColumn(Modifier.padding(pad)) {
            items(books, key = { it.id }) { BookRow(it, onPlay = { vm.play(it) }, onDelete = { vm.delete(it) }) }
        }
    }
    if (showIcons) IconPicker(onDismiss = { showIcons = false })
}

@Composable
fun IconPicker(onDismiss: () -> Unit) {
    val context = LocalContext.current
    var current by remember { mutableStateOf(AppIcons.current(context)) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("App icon") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                AppIcon.entries.chunked(2).forEach { row ->
                    Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        row.forEach { icon ->
                            val selected = icon == current
                            Column(
                                horizontalAlignment = Alignment.CenterHorizontally,
                                modifier = Modifier
                                    .weight(1f)
                                    .semantics(mergeDescendants = true) { this.selected = selected }
                                    .clickable(role = Role.RadioButton) {
                                        AppIcons.set(context, icon)
                                        current = icon
                                    },
                            ) {
                                val shape = RoundedCornerShape(16.dp)
                                Box(
                                    Modifier
                                        .size(64.dp)
                                        .clip(shape)
                                        .background(colorResource(icon.background))
                                        .then(if (selected) Modifier.border(3.dp, MaterialTheme.colorScheme.primary, shape) else Modifier),
                                ) {
                                    Image(painterResource(icon.foreground), contentDescription = null, modifier = Modifier.fillMaxSize())
                                }
                                Text(icon.label, style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(top = 4.dp))
                            }
                        }
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("Done") } },
    )
}

@Composable
fun BookRow(book: Book, onPlay: () -> Unit, onDelete: () -> Unit) {
    ListItem(
        modifier = Modifier.clickable(onClick = onPlay),
        headlineContent = { Text(book.title) },
        supportingContent = {
            Column {
                val source = if (book.remoteItem != null) "Audiobookshelf" else null
                listOfNotNull(book.author, source).takeIf { it.isNotEmpty() }?.let { Text(it.joinToString(" · ")) }
                LinearProgressIndicator(progress = { progress(book) }, modifier = Modifier.fillMaxWidth().padding(top = 4.dp))
            }
        },
        trailingContent = {
            IconButton(onClick = onDelete) { Icon(Icons.Default.Delete, contentDescription = "Remove ${book.title}") }
        },
    )
}

private fun progress(b: Book) = if (b.durationSecs <= 0) 0f else (b.positionSecs / b.durationSecs).toFloat().coerceIn(0f, 1f)

@Composable
fun PlayerBar(vm: PlayerViewModel, ui: PlayerUi) {
    var showSleep by remember { mutableStateOf(false) }
    Surface(tonalElevation = 3.dp) {
        Column(Modifier.padding(12.dp)) {
            Text(ui.book?.title ?: "", style = MaterialTheme.typography.titleMedium)
            Slider(
                value = ui.positionSecs.toFloat(),
                onValueChange = { vm.seekTo(it.toDouble()) },
                valueRange = 0f..ui.durationSecs.toFloat().coerceAtLeast(1f),
            )
            Text("${fmt(ui.positionSecs)} / ${fmt(ui.durationSecs)}")
            Row(verticalAlignment = Alignment.CenterVertically) {
                IconButton(onClick = { vm.skip(-30) }) { Icon(Icons.Default.Replay30, "Back 30 seconds") }
                IconButton(onClick = vm::togglePlay) {
                    Icon(if (ui.isPlaying) Icons.Default.Pause else Icons.Default.PlayArrow, if (ui.isPlaying) "Pause" else "Play")
                }
                IconButton(onClick = { vm.skip(30) }) { Icon(Icons.Default.Forward30, "Forward 30 seconds") }
                TextButton(onClick = { vm.setSpeed(nextSpeed(ui.speed)) }) { Text("${ui.speed}x") }
                IconButton(onClick = { showSleep = true }) { Icon(Icons.Default.Bedtime, sleepLabel(ui.sleep)) }
                IconButton(onClick = vm::addBookmark) { Icon(Icons.Default.BookmarkAdd, "Add bookmark") }
            }
        }
    }
    if (showSleep) {
        AlertDialog(
            onDismissRequest = { showSleep = false },
            title = { Text("Sleep timer") },
            text = {
                Column {
                    listOf(null, 5, 15, 30, 60).forEach { m ->
                        TextButton(onClick = { vm.setSleep(m); showSleep = false }) { Text(m?.let { "$it minutes" } ?: "Off") }
                    }
                }
            },
            confirmButton = {},
        )
    }
}

private val speeds = listOf(0.75f, 1f, 1.25f, 1.5f, 1.75f, 2f)
private fun nextSpeed(s: Float) = speeds[(speeds.indexOf(s) + 1) % speeds.size]
private fun sleepLabel(s: SleepTimer) = when (s) {
    is SleepTimer.Countdown -> "Sleep timer, ${s.remainingSecs.toInt() / 60 + 1} minutes left"
    SleepTimer.EndOfChapter -> "Sleep timer, end of chapter"
    SleepTimer.Off -> "Sleep timer off"
}
private fun fmt(s: Double): String {
    val t = s.toLong(); return if (t >= 3600) "%d:%02d:%02d".format(t / 3600, t / 60 % 60, t % 60) else "%d:%02d".format(t / 60, t % 60)
}
