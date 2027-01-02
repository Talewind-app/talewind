package app.talewind

import android.text.format.DateUtils
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.automirrored.filled.List
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import uniffi.talewind_core.bookmarksAsText
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import uniffi.talewind_core.Book
import uniffi.talewind_core.Bookmark
import uniffi.talewind_core.BookmarkKind
import uniffi.talewind_core.ListeningSession
import uniffi.talewind_core.ServerSeries
import uniffi.talewind_core.SleepTimer
import uniffi.talewind_core.chapterAt
import kotlin.math.roundToInt

private enum class Panel { Chapters, Bookmarks, History, Speed, Sleep, Skips, Clip }

/** The small player at the bottom of the other screens. Tapping it opens the full one. */
@Composable
fun PlayerBar(vm: PlayerViewModel, ui: PlayerUi) {
    val book = ui.book ?: return
    Surface(tonalElevation = 3.dp) {
        Column(Modifier.navigationBarsPadding()) {
            LinearProgressIndicator(
                progress = { if (ui.durationSecs > 0) (ui.positionSecs / ui.durationSecs).toFloat().coerceIn(0f, 1f) else 0f },
                modifier = Modifier.fillMaxWidth().clearAndSetSemantics {},
            )
            Row(
                Modifier.fillMaxWidth().clickable(onClickLabel = "Open player") { vm.showPlayer.value = true }.padding(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Cover(book, Modifier.size(48.dp).clip(RoundedCornerShape(6.dp)))
                Column(Modifier.weight(1f).padding(horizontal = 12.dp)) {
                    Text(book.title, maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.titleSmall)
                    val chapter = ui.chapter?.let { chapterName(ui, it) }
                    (chapter ?: book.author)?.let { Text(it, maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodySmall) }
                }
                SkipButton(false, vm::skipBack)
                IconButton(onClick = vm::togglePlay) {
                    PlayPauseIcon(ui, 32.dp)
                }
            }
        }
    }
}

/** A ring around it means the book is starting. Pressing it then calls that off. */
@Composable
fun PlayPauseIcon(ui: PlayerUi, size: Dp) {
    Box(contentAlignment = Alignment.Center) {
        Icon(
            if (ui.isPlaying) Icons.Default.Pause else Icons.Default.PlayArrow,
            if (ui.isPlaying) "Pause" else "Play",
            Modifier.size(size).semantics { if (ui.isStarting) stateDescription = "Starting" },
        )
        if (ui.isStarting) CircularProgressIndicator(Modifier.size(size + 8.dp).clearAndSetSemantics {}, color = LocalContentColor.current, strokeWidth = 2.dp)
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun PlayerScreen(vm: PlayerViewModel, snackbar: SnackbarHostState, onSeries: (Book, ServerSeries) -> Unit) {
    val ui by vm.ui.collectAsState()
    val prefs by LocalContext.current.talewind.settings.prefs.collectAsState()
    val book = ui.book ?: return
    var panel by remember { mutableStateOf<Panel?>(null) }
    var noteFor by remember { mutableStateOf<Bookmark?>(null) }
    var clipFrom by remember { mutableDoubleStateOf(0.0) }
    val supporter by LocalContext.current.talewind.supporter.collectAsState()
    var showSupporter by remember { mutableStateOf(false) }
    val video = ui.videoAspect?.takeIf { prefs.showVideo }
    val fullScreen by vm.fullScreen.collectAsState()
    if (video != null) SmallWindowOnLeaving(prefs.smallWindow && ui.isPlaying, video)
    if (video != null && fullScreen) return FullScreenVideo(vm, ui, prefs, video)
    val close = { vm.showPlayer.value = false }
    BackHandler(onBack = close)
    val view = LocalView.current
    DisposableEffect(prefs.keepScreenOn) {
        view.keepScreenOn = prefs.keepScreenOn
        onDispose { view.keepScreenOn = false }
    }
    Scaffold(
        topBar = {
            TopAppBar(
                title = {},
                navigationIcon = { IconButton(onClick = close) { Icon(Icons.Default.KeyboardArrowDown, "Close player") } },
                actions = {
                    PdfButton(book)
                    EbookButton(book)
                    IconButton(onClick = { panel = Panel.History }) { Icon(Icons.Default.History, "Listening history") }
                    IconButton(onClick = { noteFor = vm.addBookmark() }) { Icon(Icons.Default.BookmarkAdd, "Add bookmark") }
                    IconButton(onClick = { panel = Panel.Bookmarks }) { Icon(Icons.Default.Bookmarks, "Bookmarks") }
                },
            )
        },
        snackbarHost = { SnackbarHost(snackbar) },
    ) { pad ->
        BoxWithConstraints(Modifier.padding(pad).fillMaxSize().padding(horizontal = 24.dp)) {
            if (maxWidth > maxHeight) {
                Row(horizontalArrangement = Arrangement.spacedBy(24.dp), verticalAlignment = Alignment.CenterVertically) {
                    Artwork(vm, ui, video, Modifier.weight(1f).fillMaxHeight())
                    Column(Modifier.weight(1.2f).verticalScroll(rememberScrollState())) { Details(vm, ui, prefs, wide = true, onSeries, onPanel = { panel = it }) }
                }
            } else {
                Column {
                    Artwork(vm, ui, video, Modifier.weight(1f).fillMaxWidth())
                    Details(vm, ui, prefs, wide = false, onSeries, onPanel = { panel = it })
                }
            }
        }
    }
    panel?.let { p ->
        ModalBottomSheet(onDismissRequest = { panel = null }) {
            when (p) {
                Panel.Chapters -> ChapterList(vm, ui, onDone = { panel = null })
                Panel.Bookmarks -> BookmarkList(vm, onJump = { vm.jumpTo(it); panel = null }, onEdit = { panel = null; noteFor = it }, supporter, onClip = {
                    if (supporter) { clipFrom = it; panel = Panel.Clip } else { panel = null; showSupporter = true }
                })
                Panel.History -> HistoryList(vm, ui, onJump = { vm.jumpTo(it); panel = null })
                Panel.Speed -> SpeedPanel(vm, ui)
                Panel.Sleep -> SleepPanel(vm, ui, onDone = { panel = null })
                Panel.Skips -> SkipPanel(prefs)
                Panel.Clip -> ui.book?.let { ClipPanel(it, ui.durationSecs, clipFrom, onListen = vm::pause, onDone = { panel = null }) }
            }
        }
    }
    if (showSupporter) SupporterDialog(onDismiss = { showSupporter = false })
    noteFor?.let { b ->
        TextDialog(
            "Bookmark at ${clock(b.timeSecs)}", "Note", b.note.orEmpty(), "Save", onDone = { noteFor = null },
            note = "Saved. Add a note if you like.", allowEmpty = true,
        ) { note, _ -> vm.setNote(b, note) }
    }
}

@Composable
private fun Artwork(vm: PlayerViewModel, ui: PlayerUi, video: Float?, modifier: Modifier) {
    Box(modifier.padding(vertical = 8.dp), contentAlignment = Alignment.Center) {
        if (video != null) VideoArtwork(vm, ui, video) else ui.book?.let { Cover(it, Modifier.aspectRatio(1f).clip(RoundedCornerShape(16.dp))) }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun Details(vm: PlayerViewModel, ui: PlayerUi, prefs: Prefs, wide: Boolean, onSeries: (Book, ServerSeries) -> Unit, onPanel: (Panel) -> Unit) {
    val book = ui.book ?: return
    Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
        ui.chapter?.let {
            Text(chapterName(ui, it), style = MaterialTheme.typography.titleMedium, maxLines = 2, overflow = TextOverflow.Ellipsis, textAlign = TextAlign.Center)
        }
        Text(book.title, style = MaterialTheme.typography.titleLarge, maxLines = 2, overflow = TextOverflow.Ellipsis, textAlign = TextAlign.Center)
        book.author?.let { Text(it, style = MaterialTheme.typography.bodyMedium, maxLines = 1, overflow = TextOverflow.Ellipsis) }
        // In a low window the play button comes first.
        if (!wide) SeriesButtons(book, onSeries)
        SyncStatus(vm, book)
        DownloadStatus(book)
        Timeline(vm, ui, prefs)
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly, verticalAlignment = Alignment.CenterVertically) {
            val several = ui.chapters.size > 1
            IconButton(onClick = vm::previousChapter, enabled = several) { Icon(Icons.Default.SkipPrevious, "Previous chapter", Modifier.size(32.dp)) }
            SkipButton(false, vm::skipBack, big = true)
            FilledIconButton(onClick = vm::togglePlay, modifier = Modifier.size(72.dp)) {
                PlayPauseIcon(ui, 44.dp)
            }
            SkipButton(true, vm::skipForward, big = true)
            IconButton(onClick = vm::nextChapter, enabled = several && (ui.chapter ?: 0) < ui.chapters.lastIndex) {
                Icon(Icons.Default.SkipNext, "Next chapter", Modifier.size(32.dp))
            }
        }
        if (wide) SeriesButtons(book, onSeries)
        // Wraps, as large text doesn't fit beside each other on a small phone.
        FlowRow(Modifier.fillMaxWidth().padding(vertical = 12.dp), horizontalArrangement = Arrangement.SpaceEvenly) {
            TextButton(onClick = { onPanel(Panel.Speed) }) { Text(speedText(ui.speed), Modifier.semantics { contentDescription = "Speed, ${speedText(ui.speed)}" }) }
            TextButton(onClick = { onPanel(Panel.Sleep) }) {
                Icon(Icons.Default.Bedtime, sleepLabel(ui.sleep))
                sleepText(ui.sleep)?.let { Text(it, Modifier.padding(start = 6.dp).clearAndSetSemantics {}) }
            }
            TextButton(onClick = { onPanel(Panel.Skips) }) {
                Text("Skips", Modifier.semantics { contentDescription = "Skip lengths, back ${prefs.skipBackSecs} and forward ${prefs.skipForwardSecs} seconds" }, softWrap = false)
            }
            TextButton(onClick = { onPanel(Panel.Chapters) }, enabled = ui.chapters.isNotEmpty()) {
                Icon(Icons.AutoMirrored.Filled.List, contentDescription = null)
                Text("Chapters", Modifier.padding(start = 6.dp), softWrap = false)
            }
        }
    }
}

/** Leads to the series of the book. It can be in several, but there's no room for more than two. */
@Composable
private fun SeriesButtons(book: Book, onSeries: (Book, ServerSeries) -> Unit) = seriesOf(book).take(2).forEach { s ->
    TextButton(onClick = { onSeries(book, s) }) {
        Text(listOfNotNull(s.group.name, s.number?.let { "book $it" }).joinToString(", "), Modifier.weight(1f, fill = false), maxLines = 1, overflow = TextOverflow.Ellipsis)
        Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, "Show the series", Modifier.size(18.dp))
    }
}

/** The series of a book from a server. Empty until the server has answered, and for other books. */
@Composable
fun seriesOf(book: Book?): List<ServerSeries> {
    val accounts = LocalContext.current.talewind.servers
    val clients by accounts.clients.collectAsState()
    var found by remember(book?.uri, clients) { mutableStateOf(book?.let(accounts::knownSeries).orEmpty()) }
    LaunchedEffect(book?.uri, clients) { if (book?.account != null && found.isEmpty()) found = withContext(Dispatchers.IO) { accounts.seriesOf(book) } }
    return found
}

/** The slider and times, over the chapter or the whole book as the person chose. */
@Composable
fun Timeline(vm: PlayerViewModel, ui: PlayerUi, prefs: Prefs, onMove: () -> Unit = {}) {
    val chapter = ui.chapter?.let(ui.chapters::getOrNull)?.takeIf { prefs.chapterContext && it.duration > 0 }
    val start = chapter?.start ?: 0.0
    val length = (chapter?.duration ?: ui.durationSecs).coerceAtLeast(1.0)
    // While the slider is held it follows the finger, and the book moves once it's let go.
    var held by remember { mutableStateOf<Float?>(null) }
    val at = held?.toDouble() ?: (ui.positionSecs - start).coerceIn(0.0, length)
    Slider(
        value = at.toFloat(),
        onValueChange = { held = it; onMove() },
        onValueChangeFinished = { held?.let { vm.jumpTo(start + it.toDouble().coerceAtMost(length - 0.05)) }; held = null },
        valueRange = 0f..length.toFloat(),
        modifier = Modifier.semantics {
            contentDescription = if (chapter != null) "Place in the chapter" else "Place in the book"
            stateDescription = "${clock(at)} of ${clock(length)}"
        },
    )
    Row(Modifier.fillMaxWidth()) {
        Text(clock(at), style = MaterialTheme.typography.bodySmall)
        val middle = if (chapter != null) {
            "Chapter ${ui.chapter + 1} of ${ui.chapters.size} · ${duration((ui.durationSecs - ui.positionSecs) / ui.realSpeed)} left"
        } else {
            "${(100 * at / length).toInt()}%"
        }
        Text(middle, Modifier.weight(1f).padding(horizontal = 8.dp), textAlign = TextAlign.Center, style = MaterialTheme.typography.bodySmall)
        Text(if (prefs.remainingTime) "-${clock((length - at) / ui.realSpeed)}" else clock(length), style = MaterialTheme.typography.bodySmall)
    }
    if (chapter != null && prefs.bookBar && ui.chapters.size > 1) BookBar(ui, start + at)
}

/** How far the whole book is, with a gap where each chapter starts. */
@Composable
private fun BookBar(ui: PlayerUi, at: Double) {
    val length = ui.durationSecs.coerceAtLeast(1.0)
    val done = (at / length).toFloat().coerceIn(0f, 1f)
    val played = MaterialTheme.colorScheme.primary
    val rest = MaterialTheme.colorScheme.surfaceContainerHighest
    Canvas(
        Modifier.padding(vertical = 8.dp).fillMaxWidth().height(4.dp).semantics {
            contentDescription = "Whole book"
            stateDescription = "${(100 * done).toInt()}%"
        },
    ) {
        val gap = 2.dp.toPx()
        // With very many chapters the bar would be mostly gaps, so it has none.
        val starts = if (size.width / ui.chapters.size < 3 * gap) emptyList() else ui.chapters.drop(1).map { (it.start / length).toFloat() * size.width }
        val edges = listOf(0f) + starts + size.width
        edges.zipWithNext().forEachIndexed { i, (from, next) ->
            val to = if (i < starts.size) next - gap else next
            // Chapters shorter than the gap have nothing to show.
            if (to > from) {
                drawRect(rest, Offset(from, 0f), Size(to - from, size.height))
                val until = (done * size.width).coerceAtMost(to)
                if (until > from) drawRect(played, Offset(from, 0f), Size(until - from, size.height))
            }
        }
    }
}

/** Skips by the person's own interval, which the icon shows. */
@Composable
fun SkipButton(forward: Boolean, onClick: () -> Unit, big: Boolean = false) {
    val prefs by LocalContext.current.talewind.settings.prefs.collectAsState()
    val secs = if (forward) prefs.skipForwardSecs else prefs.skipBackSecs
    val icon = when (secs) {
        5 -> if (forward) Icons.Default.Forward5 else Icons.Default.Replay5
        10 -> if (forward) Icons.Default.Forward10 else Icons.Default.Replay10
        30 -> if (forward) Icons.Default.Forward30 else Icons.Default.Replay30
        else -> null
    }
    val label = if (forward) "Forward $secs seconds" else "Back $secs seconds"
    IconButton(onClick = onClick, modifier = if (big) Modifier.size(56.dp) else Modifier) {
        if (icon != null) {
            Icon(icon, label, Modifier.size(if (big) 40.dp else 28.dp))
        } else {
            Text(if (forward) "+$secs" else "-$secs", Modifier.semantics { contentDescription = label }, style = MaterialTheme.typography.titleMedium)
        }
    }
}

@Composable
private fun ChapterList(vm: PlayerViewModel, ui: PlayerUi, onDone: () -> Unit) {
    val list = rememberLazyListState(initialFirstVisibleItemIndex = ((ui.chapter ?: 0) - 2).coerceAtLeast(0))
    PanelTitle("Chapters")
    LazyColumn(state = list) {
        itemsIndexed(ui.chapters) { i, c ->
            val current = i == ui.chapter
            ListItem(
                modifier = Modifier.clickable(onClickLabel = "Play from here") { vm.jumpTo(c.start + 0.01); onDone() },
                headlineContent = { Text(chapterName(ui, i), fontWeight = if (current) FontWeight.Bold else null) },
                supportingContent = { Text("Starts at ${clock(c.start)}") },
                leadingContent = if (current) ({ Icon(Icons.Default.PlayArrow, "Playing now") }) else ({ Spacer(Modifier.size(24.dp)) }),
                trailingContent = { Text(clock(c.duration)) },
            )
        }
    }
}

@Composable
private fun BookmarkList(vm: PlayerViewModel, onJump: (Double) -> Unit, onEdit: (Bookmark) -> Unit, supporter: Boolean, onClip: (Double) -> Unit) {
    var marks by remember { mutableStateOf(vm.bookmarks()) }
    PanelTitle("Bookmarks")
    // Whoever wants to share something has just heard it.
    TextButton(onClick = { onClip(vm.ui.value.positionSecs - CLIP_SECS) }, Modifier.padding(horizontal = 4.dp)) {
        Icon(Icons.Default.Share, null, Modifier.padding(end = 8.dp))
        Text("Share a clip of what you just heard" + if (supporter) "" else " (supporters)")
    }
    val context = LocalContext.current
    if (marks.any { it.kind.madeBy == null }) {
        TextButton(
            onClick = {
                val ui = vm.ui.value
                ui.book?.let { b -> bookmarksAsText(b.title, b.author, marks, ui.chapters)?.let { shareNotes(context, b.title, it) } }
            },
            Modifier.padding(horizontal = 4.dp),
        ) {
            Icon(Icons.Default.Description, null, Modifier.padding(end = 8.dp))
            Text("Share your bookmarks and notes")
        }
    }
    if (marks.isEmpty()) Text("No bookmarks in this book yet.", Modifier.padding(16.dp).padding(bottom = 24.dp))
    LazyColumn {
        items(marks, key = { it.id }) { b ->
            val automatic = b.kind.madeBy
            ListItem(
                modifier = Modifier.clickable(onClickLabel = "Play from here") { onJump(b.timeSecs) },
                headlineContent = { Text(clock(b.timeSecs)) },
                supportingContent = (b.note ?: automatic)?.let { { Text(it) } },
                trailingContent = {
                    Row {
                        IconButton(onClick = { onClip(b.timeSecs) }) { Icon(Icons.Default.Share, "Share a clip from ${clock(b.timeSecs)}") }
                        if (automatic == null) IconButton(onClick = { onEdit(b) }) { Icon(Icons.Default.Edit, "Edit note") }
                        IconButton(onClick = { vm.deleteBookmark(b); marks = vm.bookmarks() }) { Icon(Icons.Default.Delete, "Delete bookmark") }
                    }
                },
            )
        }
    }
}

/** When this book was played, newest first. A sitting opens to places about five minutes apart, to find the last one still remembered. */
@Composable
private fun HistoryList(vm: PlayerViewModel, ui: PlayerUi, onJump: (Double) -> Unit) {
    val sittings = remember { vm.history() }
    // Sittings never share a start, so that's what tells them apart.
    var open by rememberSaveable { mutableStateOf(sittings.firstOrNull()?.startedAt) }
    PanelTitle("Listening history")
    if (sittings.isEmpty()) Text("Nothing yet. Once you've listened to this book for a while, you can come back here to a place from before.", Modifier.padding(16.dp).padding(bottom = 24.dp))
    LazyColumn {
        sittings.forEach { s ->
            val isOpen = open == s.startedAt
            item(key = s.startedAt) {
                val context = LocalContext.current
                ListItem(
                    modifier = Modifier.clickable(onClickLabel = if (isOpen) "Hide places" else "Show places") { open = if (isOpen) null else s.startedAt },
                    headlineContent = { Text(DateUtils.formatDateRange(context, s.startedAt * 1000, s.marks.last().at * 1000, WHEN)) },
                    supportingContent = { Text("${clock(s.marks.first().positionSecs)} to ${clock(s.marks.last().positionSecs)}") },
                    trailingContent = { Icon(if (isOpen) Icons.Default.ExpandLess else Icons.Default.ExpandMore, contentDescription = null) },
                )
            }
            if (isOpen) {
                items(s.marks, key = { "${s.startedAt} ${it.at}" }) { m ->
                    val context = LocalContext.current
                    ListItem(
                        modifier = Modifier.clickable(onClickLabel = "Play from here") { onJump(m.positionSecs) },
                        leadingContent = { Spacer(Modifier.size(8.dp)) },
                        headlineContent = { Text(DateUtils.formatDateTime(context, m.at * 1000, DateUtils.FORMAT_SHOW_TIME)) },
                        supportingContent = chapterAt(ui.chapters, m.positionSecs)?.let { { Text(chapterName(ui, it.toInt()), maxLines = 1, overflow = TextOverflow.Ellipsis) } },
                        trailingContent = { Text(clock(m.positionSecs)) },
                    )
                }
            }
        }
    }
}

private val ListeningSession.startedAt get() = marks.first().at
private const val WHEN = DateUtils.FORMAT_SHOW_WEEKDAY or DateUtils.FORMAT_SHOW_DATE or DateUtils.FORMAT_SHOW_TIME or DateUtils.FORMAT_ABBREV_ALL

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun SpeedPanel(vm: PlayerViewModel, ui: PlayerUi) {
    val supporter by LocalContext.current.talewind.supporter.collectAsState()
    var showSupporter by remember { mutableStateOf(false) }
    val fastest = if (supporter) 4f else Supporter.FREE_SPEED
    // Steps of 0.05, without the crumbs of adding floats.
    fun set(speed: Float) {
        val step = ((speed * 20).roundToInt() / 20f).coerceIn(0.5f, 4f)
        if (step > fastest) showSupporter = true else vm.setSpeed(step)
    }
    PanelTitle("Speed ${speedText(ui.speed)}")
    Column(Modifier.padding(16.dp).padding(bottom = 24.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = { set(ui.speed - 0.05f) }) { Icon(Icons.Default.Remove, "Slower") }
            Slider(ui.speed.coerceAtMost(fastest), ::set, Modifier.weight(1f).semantics { contentDescription = "Speed" }, valueRange = 0.5f..fastest)
            IconButton(onClick = { set(ui.speed + 0.05f) }) { Icon(Icons.Default.Add, "Faster") }
        }
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            listOf(0.75f, 1f, 1.25f, 1.5f, 1.75f, 2f, 2.5f, 3f).forEach { s ->
                FilterChip(selected = s == ui.speed, onClick = { set(s) }, label = { Text(speedText(s) + if (s > fastest) " (supporters)" else "") })
            }
        }
    }
    if (showSupporter) SupporterDialog(onDismiss = { showSupporter = false })
}

/** How far the skip buttons go, everywhere: here, on the lock screen, in the widget and on a watch. */
@Composable
private fun SkipPanel(prefs: Prefs) {
    val settings = LocalContext.current.talewind.settings
    PanelTitle("Skip lengths")
    Column(Modifier.verticalScroll(rememberScrollState()).padding(horizontal = 16.dp).padding(bottom = 24.dp)) {
        SkipChoice("Back", prefs.skipBackSecs) { v -> settings.update { it.copy(skipBackSecs = v) } }
        SkipChoice("Forward", prefs.skipForwardSecs) { v -> settings.update { it.copy(skipForwardSecs = v) } }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun SkipChoice(title: String, secs: Int, onPick: (Int) -> Unit) {
    Text(title, Modifier.padding(top = 8.dp), style = MaterialTheme.typography.titleMedium)
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Prefs.SKIPS.forEach { s ->
            FilterChip(selected = s == secs, onClick = { onPick(s) }, label = { Text("$s s", Modifier.semantics { contentDescription = "$title $s seconds" }) })
        }
    }
}

private const val MOST_SLEEP_CHAPTERS = 10

@Composable
private fun SleepPanel(vm: PlayerViewModel, ui: PlayerUi, onDone: () -> Unit) {
    var custom by remember { mutableStateOf("") }
    fun pick(choice: Int?) { vm.setSleep(choice); onDone() }
    PanelTitle(sleepLabel(ui.sleep))
    Column(Modifier.verticalScroll(rememberScrollState()).padding(horizontal = 8.dp).padding(bottom = 24.dp).imePadding()) {
        if (ui.sleep is SleepTimer.Countdown) {
            TextButton(onClick = { vm.startSleepOver(); onDone() }) { Text("Start over") }
            TextButton(onClick = { vm.addSleep(5); onDone() }) { Text("Add 5 minutes") }
        }
        if (ui.sleep != SleepTimer.Off) TextButton(onClick = { pick(null) }) { Text("Turn off") }
        TextButton(onClick = { pick(Prefs.END_OF_CHAPTER) }) { Text(if (ui.chapters.size > 1) "End of chapter" else "End of book") }
        val several = 2..minOf(ui.chapters.size - (ui.chapter ?: 0), MOST_SLEEP_CHAPTERS)
        if (!several.isEmpty()) {
            Row(Modifier.horizontalScroll(rememberScrollState()).padding(horizontal = 12.dp), Arrangement.spacedBy(8.dp), Alignment.CenterVertically) {
                Text("After", style = MaterialTheme.typography.labelLarge)
                several.forEach { n -> FilterChip(selected = ui.sleep == SleepTimer.EndOfChapters(n.toUInt()), onClick = { pick(Prefs.END_OF_CHAPTER * n) }, label = { Text("$n chapters") }) }
            }
        }
        listOf(5, 10, 15, 30, 45, 60).forEach { m -> TextButton(onClick = { pick(m) }) { Text(if (m == 60) "1 hour" else "$m minutes") } }
        Row(Modifier.padding(horizontal = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            OutlinedTextField(
                custom, { t -> custom = t.filter(Char::isDigit).take(3) },
                label = { Text("Minutes") }, singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                modifier = Modifier.width(140.dp),
            )
            val minutes = custom.toIntOrNull()?.takeIf { it > 0 }
            TextButton(enabled = minutes != null, onClick = { minutes?.let(::pick) }) { Text("Start") }
        }
    }
}

@Composable
private fun PanelTitle(text: String) = Text(text, Modifier.padding(horizontal = 16.dp, vertical = 8.dp), style = MaterialTheme.typography.titleLarge)

private fun chapterName(ui: PlayerUi, index: Int) = ui.chapters.getOrNull(index)?.title?.ifBlank { null } ?: "Chapter ${index + 1}"

/** What made an automatic bookmark; null for the person's own. */
val BookmarkKind.madeBy get() = when (this) {
    BookmarkKind.USER -> null
    BookmarkKind.SKIP -> "Before your last jump"
    BookmarkKind.SLEEP -> "When the sleep timer was last set"
}

fun speedText(s: Float) = "%.2f".format(s).trimEnd('0').trimEnd('.', ',') + "×"

private fun sleepText(s: SleepTimer) = when (s) {
    is SleepTimer.Countdown -> clock(s.remainingSecs.toDouble())
    is SleepTimer.EndOfChapters -> if (s.count > 1u) "${s.count} chapters" else "Chapter"
    SleepTimer.Off -> null
}

private fun sleepLabel(s: SleepTimer) = when (s) {
    is SleepTimer.Countdown -> "Sleep timer, ${s.remainingSecs.toInt() / 60 + 1} minutes left"
    is SleepTimer.EndOfChapters -> if (s.count > 1u) "Sleep timer, after ${s.count} chapters" else "Sleep timer, end of chapter"
    SleepTimer.Off -> "Sleep timer"
}

fun clock(secs: Double): String {
    val t = secs.toLong().coerceAtLeast(0)
    return if (t >= 3600) "%d:%02d:%02d".format(t / 3600, t / 60 % 60, t % 60) else "%d:%02d".format(t / 60, t % 60)
}
