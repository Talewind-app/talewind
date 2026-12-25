package app.talewind

import android.text.format.DateUtils
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Podcasts
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import coil3.compose.AsyncImage
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import uniffi.talewind_core.Episode
import uniffi.talewind_core.Podcast
import uniffi.talewind_core.PodcastException
import java.net.HttpURLConnection
import java.net.URL

/** Podcasts live apart from the books. An episode that's played gets a hidden place among them, so it plays like a book. */
class PodcastFeeds(private val app: TalewindApp) {
    val checking = MutableStateFlow(false)
    private val oneCheck = Mutex()

    /** Throws [PodcastException]. */
    suspend fun follow(address: String): Podcast = withContext(Dispatchers.IO) { app.library.followPodcast(address) }.also { app.libraryChanged() }

    fun unfollow(podcast: Podcast) {
        val played = app.library.unfollowPodcast(podcast.id)
        for (id in played) {
            app.unloadBook?.invoke(id)
            Covers.delete(app, id)
        }
        app.libraryChanged()
    }

    /** Looks for new episodes in all of them. One that can't be reached keeps what it has. */
    suspend fun check() = withContext(Dispatchers.IO) {
        if (!oneCheck.tryLock()) return@withContext
        checking.value = true
        try {
            val few = Semaphore(4)
            kotlinx.coroutines.coroutineScope {
                for (p in app.library.podcasts()) launch {
                    few.withPermit {
                        try {
                            app.library.refreshPodcast(p.id)
                        } catch (e: PodcastException) {
                            AppLog.w("Couldn't check podcast ${p.id}", e)
                        }
                    }
                }
            }
        } finally {
            checking.value = false
            oneCheck.unlock()
            app.libraryChanged()
        }
    }

    /** Fetches the picture for the lock screen, the widget and cars. */
    fun fetchCover(bookId: Long, picture: String) = app.backgroundScope.launch {
        if (Covers.has(app, bookId)) return@launch
        runCatching {
            val c = URL(picture).openConnection() as HttpURLConnection
            c.connectTimeout = 15_000
            c.readTimeout = 15_000
            val bytes = try { c.inputStream.use { it.readNBytesUpTo(MOST_BYTES) } } finally { c.disconnect() }
            // It may have been unfollowed while this was on its way.
            if (bytes != null && app.library.book(bookId) != null) {
                Covers.save(app, bookId, bytes)
                app.libraryChanged()
            }
        }.onFailure { AppLog.w("Couldn't fetch a podcast's picture: ${it.javaClass.simpleName}") }
    }

    private fun java.io.InputStream.readNBytesUpTo(most: Int): ByteArray? {
        val out = java.io.ByteArrayOutputStream()
        val part = ByteArray(16_384)
        while (true) {
            val n = read(part)
            if (n < 0) return out.toByteArray()
            out.write(part, 0, n)
            if (out.size() > most) return null
        }
    }

    private companion object { const val MOST_BYTES = 20 shl 20 }
}

@Composable
fun PodcastsScreen(vm: PlayerViewModel, snackbar: SnackbarHostState, onBack: () -> Unit) {
    val app = LocalContext.current.talewind
    var openId by rememberSaveable { mutableStateOf<Long?>(null) }
    val changes by app.libraryChanges.collectAsState()
    val podcasts by produceState<List<Podcast>?>(null, changes) { value = withContext(Dispatchers.IO) { app.library.podcasts() } }
    LaunchedEffect(Unit) { app.podcasts.check() }
    val open = podcasts?.find { it.id == openId }
    if (open != null) PodcastScreen(open, vm, snackbar) { openId = null }
    else PodcastList(podcasts, vm, snackbar, onBack) { openId = it }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun PodcastList(podcasts: List<Podcast>?, vm: PlayerViewModel, snackbar: SnackbarHostState, onBack: () -> Unit, onOpen: (Long) -> Unit) {
    BackHandler(onBack = onBack)
    val app = LocalContext.current.talewind
    val scope = rememberCoroutineScope()
    val checking by app.podcasts.checking.collectAsState()
    val playing by vm.ui.collectAsState()
    var adding by rememberSaveable { mutableStateOf(false) }
    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("Podcasts") },
                navigationIcon = { IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Back") } },
                actions = {
                    if (!podcasts.isNullOrEmpty()) IconButton(onClick = { scope.launch { app.podcasts.check() } }, enabled = !checking) { Icon(Icons.Default.Refresh, "Look for new episodes") }
                },
            )
        },
        floatingActionButton = { FloatingActionButton(onClick = { adding = true }) { Icon(Icons.Default.Add, "Follow a podcast") } },
        snackbarHost = { SnackbarHost(snackbar) },
        bottomBar = { if (playing.book != null) PlayerBar(vm, playing) },
    ) { pad ->
        Column(Modifier.padding(pad).fillMaxSize()) {
            if (checking && !podcasts.isNullOrEmpty()) LinearProgressIndicator(Modifier.fillMaxWidth())
            if (podcasts?.isEmpty() == true) {
                Column(Modifier.fillMaxSize().padding(32.dp), Arrangement.Center, Alignment.CenterHorizontally) {
                    Text("No podcasts yet", style = MaterialTheme.typography.titleMedium)
                    Text("Follow one with the address of its feed, or of its website.", style = MaterialTheme.typography.bodyMedium)
                }
            }
            LazyColumn(contentPadding = PaddingValues(bottom = 88.dp)) {
                items(podcasts.orEmpty(), key = { it.id }) { p ->
                    ListItem(
                        modifier = Modifier.clickable { onOpen(p.id) },
                        leadingContent = { Picture(p.picture, 56) },
                        headlineContent = { Text(p.title, maxLines = 2, overflow = TextOverflow.Ellipsis) },
                        supportingContent = { Text(listOfNotNull(p.author, p.latest?.let(::day)).joinToString(" · "), maxLines = 1, overflow = TextOverflow.Ellipsis) },
                        trailingContent = { if (p.fresh > 0u) Badge { Text("${p.fresh} new") } },
                    )
                }
            }
        }
    }
    if (adding) FollowDialog(onDismiss = { adding = false }) { adding = false; onOpen(it.id) }
}

@Composable
private fun FollowDialog(onDismiss: () -> Unit, onFollowed: (Podcast) -> Unit) {
    val app = LocalContext.current.talewind
    val scope = rememberCoroutineScope()
    var address by rememberSaveable { mutableStateOf("") }
    var problem by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Follow a podcast") },
        text = {
            OutlinedTextField(
                address, { address = it; problem = null }, Modifier.fillMaxWidth(), enabled = !busy, singleLine = true, isError = problem != null,
                label = { Text("Address of its feed or website") }, supportingText = { problem?.let { Text(it) } },
            )
        },
        confirmButton = {
            TextButton(enabled = !busy && address.isNotBlank(), onClick = {
                busy = true
                scope.launch {
                    try {
                        onFollowed(app.podcasts.follow(address))
                    } catch (e: PodcastException) {
                        problem = e.message
                    } finally {
                        busy = false
                    }
                }
            }) { Text(if (busy) "Looking…" else "Follow") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun PodcastScreen(podcast: Podcast, vm: PlayerViewModel, snackbar: SnackbarHostState, onBack: () -> Unit) {
    BackHandler(onBack = onBack)
    val app = LocalContext.current.talewind
    val playing by vm.ui.collectAsState()
    val changes by app.libraryChanges.collectAsState()
    // Read again when something else plays or stops, for the places in the list.
    val episodes by produceState<List<Episode>?>(null, podcast.id, changes, playing.book?.id, playing.isPlaying) {
        value = withContext(Dispatchers.IO) { app.library.episodes(podcast.id) }
    }
    // They keep their mark until this screen closes.
    DisposableEffect(podcast.id) { onDispose { app.library.podcastSeen(podcast.id); app.libraryChanged() } }
    var menu by remember { mutableStateOf(false) }
    var leaving by remember { mutableStateOf(false) }
    var expanded by rememberSaveable { mutableStateOf<Long?>(null) }
    var wholeAbout by rememberSaveable { mutableStateOf(false) }
    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(podcast.title, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                navigationIcon = { IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Back") } },
                actions = {
                    IconButton(onClick = { menu = true }) { Icon(Icons.Default.MoreVert, "More options") }
                    DropdownMenu(menu, onDismissRequest = { menu = false }) {
                        DropdownMenuItem(text = { Text("Unfollow") }, onClick = { menu = false; leaving = true })
                    }
                },
            )
        },
        snackbarHost = { SnackbarHost(snackbar) },
        bottomBar = { if (playing.book != null) PlayerBar(vm, playing) },
    ) { pad ->
        LazyColumn(Modifier.padding(pad).fillMaxSize()) {
            item {
                Row(Modifier.padding(16.dp), Arrangement.spacedBy(16.dp)) {
                    Picture(podcast.picture, 96)
                    Column {
                        podcast.author?.let { Text(it, style = MaterialTheme.typography.titleSmall) }
                        Text(
                            podcast.about, Modifier.clickable { wholeAbout = !wholeAbout }, style = MaterialTheme.typography.bodySmall,
                            maxLines = if (wholeAbout) Int.MAX_VALUE else 4, overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
                HorizontalDivider()
            }
            if (episodes?.isEmpty() == true) item { Text("This podcast has no episodes to play yet.", Modifier.padding(16.dp)) }
            items(episodes.orEmpty(), key = { it.id }) { e ->
                val current = e.bookId != null && e.bookId == playing.book?.id
                val goes = current && playing.isPlaying
                ListItem(
                    modifier = Modifier.clickable { expanded = if (expanded == e.id) null else e.id },
                    overlineContent = { Text(listOfNotNull(if (e.fresh) "New" else null, e.published?.let(::day)).joinToString(" · ")) },
                    headlineContent = { Text(e.title, maxLines = if (expanded == e.id) Int.MAX_VALUE else 2, overflow = TextOverflow.Ellipsis) },
                    supportingContent = {
                        Column {
                            val left = howLong(e)
                            if (left.isNotEmpty()) Text(left)
                            if (expanded == e.id && e.about.isNotEmpty()) Text(e.about, Modifier.padding(top = 8.dp))
                        }
                    },
                    trailingContent = {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            if (e.finished) Icon(Icons.Default.Check, "Finished", Modifier.size(20.dp))
                            IconButton(onClick = { if (goes) vm.pause() else app.library.bookOfEpisode(e.id)?.let(vm::play) }) {
                                if (goes) Icon(Icons.Default.Pause, "Pause ${e.title}") else Icon(Icons.Default.PlayArrow, "Play ${e.title}")
                            }
                        }
                    },
                )
            }
        }
    }
    if (leaving) AlertDialog(
        onDismissRequest = { leaving = false },
        title = { Text("Unfollow “${podcast.title}”?") },
        text = { Text("Its episodes leave Talewind, along with your places and bookmarks in them.") },
        confirmButton = { TextButton(onClick = { leaving = false; app.podcasts.unfollow(podcast); onBack() }) { Text("Unfollow") } },
        dismissButton = { TextButton(onClick = { leaving = false }) { Text("Cancel") } },
    )
}

@Composable
private fun Picture(address: String?, size: Int) {
    Box(Modifier.size(size.dp).clip(RoundedCornerShape(8.dp)).background(MaterialTheme.colorScheme.surfaceVariant), contentAlignment = Alignment.Center) {
        Icon(Icons.Default.Podcasts, contentDescription = null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
        AsyncImage(address, null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
    }
}

private fun howLong(e: Episode) = when {
    e.finished || e.durationSecs <= 0 -> if (e.durationSecs > 0) duration(e.durationSecs) else ""
    e.positionSecs >= 1 -> "${duration(e.durationSecs - e.positionSecs)} left"
    else -> duration(e.durationSecs)
}

private fun day(secs: Long): String = DateUtils.getRelativeTimeSpanString(secs * 1000, System.currentTimeMillis(), DateUtils.DAY_IN_MILLIS).toString()
