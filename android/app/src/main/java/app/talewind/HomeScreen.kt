package app.talewind

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import coil3.compose.AsyncImage
import uniffi.talewind_core.Book

/** A book on the home screen, from the phone's library or only on a server. */
private class Tile(val key: String, val title: String, val author: String?, val series: String?, val progress: Float, val cover: @Composable (Modifier) -> Unit, val play: () -> Unit)

/** Covers to go on with: the books that are started, the one in the player first, and what the server suggests. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun HomeScreen(player: PlayerViewModel, servers: ServerViewModel, snackbar: SnackbarHostState, at: LazyListState, left: List<Place>, onGo: (Place) -> Unit, onConnect: () -> Unit) {
    val app = LocalContext.current.talewind
    val playing by player.ui.collectAsState()
    val changes by app.libraryChanges.collectAsState()
    val clients by app.servers.clients.collectAsState()
    val names by app.servers.seriesNames.collectAsState()
    val home by servers.home.collectAsState()
    LaunchedEffect(clients) { servers.loadHome() }
    val current = playing.book
    val books = remember(changes, current?.id) {
        val started = app.library.books().filter { it.lastPlayedAt != null && it.positionSecs >= 1 && !it.finished }.sortedByDescending { it.lastPlayedAt }
        (listOfNotNull(current?.takeIf { !it.finished }) + started).distinctBy(Book::id).take(MOST_STARTED)
    }
    fun serverTile(account: String, item: uniffi.talewind_core.ServerItem) = Tile(
        "$account:${item.id}", item.title, item.author, item.series, 0f,
        { m -> ServerCover(clients[account]?.coverUrl(item.id), m) },
        { player.playFromServer(account, item) },
    )
    val mine = books.map { b -> Tile(b.uri, b.title, b.author, names[b.uri], if (b.durationSecs > 0) (b.positionSecs / b.durationSecs).toFloat().coerceIn(0f, 1f) else 0f, { m -> Cover(b, m) }, { player.play(b) }) }
    val elsewhere = home.started.flatMap { (account, items) -> items.map { serverTile(account, it) } }
    // A book that was finished here can still be started in the server's last answer.
    val done = remember(changes) { app.library.books().filter { it.finished }.mapTo(HashSet()) { it.uri } }
    val started = (mine + elsewhere.filter { it.key !in done }).distinctBy(Tile::key)
    val suggested = home.account?.let { account -> home.suggested.map { s -> s.name to s.items.map { serverTile(account, it) } } }.orEmpty()
    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("Home") },
                actions = {
                    left.filter { it != Place.Settings }.forEach { p -> IconButton(onClick = { onGo(p) }) { Icon(p.icon, p.title) } }
                    SyncButton(player)
                    IconButton(onClick = onConnect) { Icon(Icons.Default.Cloud, "Connections") }
                    if (Place.Settings in left) IconButton(onClick = { onGo(Place.Settings) }) { Icon(Icons.Default.Settings, "Settings") }
                },
            )
        },
        snackbarHost = { SnackbarHost(snackbar) },
        bottomBar = { if (current != null) PlayerBar(player, playing) },
    ) { pad ->
        if (started.isEmpty() && suggested.isEmpty()) {
            Column(Modifier.padding(pad).fillMaxSize().padding(32.dp), Arrangement.spacedBy(12.dp, Alignment.CenterVertically), Alignment.CenterHorizontally) {
                Text("The books you're listening to show up here.", textAlign = TextAlign.Center)
                Button(onClick = { onGo(if (clients.isEmpty()) Place.Phone else Place.Library) }) { Text("Choose a book") }
                if (clients.isEmpty()) OutlinedButton(onClick = onConnect) { Text("Connect to a server") }
            }
            return@Scaffold
        }
        LazyColumn(Modifier.padding(pad).fillMaxSize(), state = at, contentPadding = PaddingValues(bottom = 16.dp)) {
            if (started.isNotEmpty()) item(key = "started") { Shelf("Continue listening", started) }
            items(suggested, key = { "shelf:${it.first}" }) { (name, tiles) -> Shelf(name, tiles) }
        }
    }
}

private const val MOST_STARTED = 20

@Composable
private fun Shelf(name: String, tiles: List<Tile>) {
    Text(name, Modifier.padding(horizontal = 16.dp, vertical = 8.dp).semantics { heading() }, style = MaterialTheme.typography.titleMedium)
    LazyRow(contentPadding = PaddingValues(horizontal = 10.dp)) {
        items(tiles, key = Tile::key) { t ->
            Column(Modifier.clip(RoundedCornerShape(10.dp)).clickable(onClickLabel = "Play", onClick = t.play).padding(6.dp).width(140.dp)) {
                Numbered(numberIn(t.series)) { t.cover(Modifier.size(140.dp).clip(RoundedCornerShape(8.dp))) }
                if (t.progress > 0) LinearProgressIndicator(
                    progress = { t.progress },
                    modifier = Modifier.fillMaxWidth().padding(top = 4.dp).semantics { contentDescription = "${(t.progress * 100).toInt()} percent listened" },
                )
                Text(t.title, Modifier.padding(top = 6.dp), maxLines = 2, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.titleSmall)
                (t.series ?: t.author)?.let { Text(it, maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodySmall) }
            }
        }
    }
}

@Composable
private fun ServerCover(url: String?, modifier: Modifier) {
    Box(modifier.background(MaterialTheme.colorScheme.surfaceVariant), contentAlignment = Alignment.Center) {
        Icon(Icons.Default.Headphones, contentDescription = null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
        AsyncImage(url, contentDescription = null, contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize())
    }
}

/** A cover with the book's number in its series on it. The text beside it says the same to a screen reader. */
@Composable
fun Numbered(number: String?, cover: @Composable () -> Unit) {
    Box {
        cover()
        if (number != null) Surface(
            Modifier.align(Alignment.TopStart).padding(3.dp).clearAndSetSemantics {},
            shape = RoundedCornerShape(6.dp),
            color = MaterialTheme.colorScheme.primaryContainer,
        ) {
            Text("#$number", Modifier.padding(horizontal = 5.dp, vertical = 1.dp), maxLines = 1, style = MaterialTheme.typography.labelSmall)
        }
    }
}
