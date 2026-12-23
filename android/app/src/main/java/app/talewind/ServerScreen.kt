package app.talewind

import android.content.Intent
import android.net.Uri
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.Logout
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.CloudDone
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Security
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import coil3.compose.AsyncImage
import uniffi.talewind_core.ServerItem
import uniffi.talewind_core.ServerKind

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ServerScreen(servers: ServerViewModel, player: PlayerViewModel, snackbar: SnackbarHostState, onBack: () -> Unit) {
    val ui by servers.ui.collectAsState()
    val accounts = LocalContext.current.talewind.servers
    val clients by accounts.clients.collectAsState()
    val playing by player.ui.collectAsState()
    val app = LocalContext.current.talewind
    val changes by app.libraryChanges.collectAsState()
    // The library's number for each of this server's books that's already in it.
    val library = remember(changes, ui.kind) { app.library.books().filter { it.server == ui.kind }.associate { it.remoteItem to it.id } }
    var confirmSignOut by remember { mutableStateOf(false) }
    var editHeaders by remember { mutableStateOf(false) }
    BackHandler(onBack = onBack)
    LaunchedEffect(Unit) { servers.open() }
    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("Servers") },
                navigationIcon = { IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Back to library") } },
                actions = {
                    SyncButton(player)
                    if (ui.signedIn) {
                        IconButton(onClick = { editHeaders = true }) { Icon(Icons.Default.Security, "Cloudflare and connection settings") }
                        IconButton(onClick = { confirmSignOut = true }) { Icon(Icons.AutoMirrored.Filled.Logout, "Sign out") }
                    }
                },
            )
        },
        snackbarHost = { SnackbarHost(snackbar) },
        bottomBar = { if (playing.book != null) PlayerBar(player, playing) },
    ) { pad ->
        Column(Modifier.padding(pad).consumeWindowInsets(pad).fillMaxSize()) {
            if (ui.busy && ui.code == null) LinearProgressIndicator(Modifier.fillMaxWidth())
            Row(
                Modifier.horizontalScroll(rememberScrollState()).padding(horizontal = 16.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                ServerKind.entries.forEach { kind ->
                    FilterChip(
                        selected = kind == ui.kind,
                        onClick = { servers.show(kind) },
                        label = { Text(kind.label) },
                        leadingIcon = if (kind in clients) ({ Icon(Icons.Default.CloudDone, "Signed in", Modifier.size(18.dp)) }) else null,
                    )
                }
            }
            if (ui.signedIn) {
                Browser(ui, servers, coverUrl = { clients[ui.kind]?.coverUrl(it) }, library = library, onPlay = { player.playFromServer(ui.kind, it) }, onDownload = { player.downloadFromServer(ui.kind, it) })
            } else {
                key(ui.kind) { SignInForm(ui, servers, onSignedIn = { player.syncWithServers() }) }
            }
        }
    }
    if (editHeaders) HeaderDialog(ui.headers, onSave = servers::setHeaders, onDone = { editHeaders = false })
    if (confirmSignOut) {
        AlertDialog(
            onDismissRequest = { confirmSignOut = false },
            title = { Text("Sign out of ${ui.server}?") },
            text = { Text("Books from this server stay in your library, but they won't play until you sign in again.") },
            confirmButton = { TextButton(onClick = { confirmSignOut = false; servers.signOut() }) { Text("Sign out") } },
            dismissButton = { TextButton(onClick = { confirmSignOut = false }) { Text("Cancel") } },
        )
    }
}

@Composable
private fun SignInForm(ui: ServerUi, servers: ServerViewModel, onSignedIn: () -> Unit) {
    var server by rememberSaveable { mutableStateOf(ui.server) }
    var username by rememberSaveable { mutableStateOf(ui.username) }
    var password by remember { mutableStateOf("") }
    val headers = rememberHeaderFields(ui.headers)
    var showHeaders by rememberSaveable { mutableStateOf(ui.headers.isNotEmpty()) }
    LaunchedEffect(ui.blockedByCloudflare) { if (ui.blockedByCloudflare) showHeaders = true }
    val plex = ui.kind == ServerKind.PLEX
    val ready = !ui.busy && server.isNotBlank() && username.isNotBlank()
    val submit = { servers.signIn(server, username.trim(), password, headers.toHeaders(), onSignedIn) }
    val useCode = { servers.signInWithCode(server, headers.toHeaders(), onSignedIn) }
    Column(
        Modifier.fillMaxSize().imePadding().verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        ui.code?.let {
            CodeCard(ui.kind, it, onCancel = servers::cancelCode)
            return@Column
        }
        Text(
            if (plex) "Sign in with your Plex account. Talewind finds your server by itself. Audiobooks are read from Plex's music libraries, and Plex only keeps your place in ones with “Store track progress” turned on."
            else "Sign in with the same address, username and password you use in the browser.",
        )
        OutlinedTextField(
            value = server,
            onValueChange = { server = it },
            label = { Text(if (plex) "Server address (optional)" else "Server address") },
            placeholder = {
                Text(
                    when (ui.kind) {
                        ServerKind.AUDIOBOOKSHELF -> "192.168.1.10:13378"
                        ServerKind.JELLYFIN -> "192.168.1.10:8096"
                        ServerKind.PLEX -> "192.168.1.10:32400"
                    },
                )
            },
            singleLine = true,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, imeAction = if (plex) ImeAction.Done else ImeAction.Next),
            modifier = Modifier.fillMaxWidth(),
        )
        if (!plex) {
            OutlinedTextField(
                value = username,
                onValueChange = { username = it },
                label = { Text("Username") },
                singleLine = true,
                keyboardOptions = KeyboardOptions(autoCorrectEnabled = false, imeAction = ImeAction.Next),
                modifier = Modifier.fillMaxWidth(),
            )
            OutlinedTextField(
                value = password,
                onValueChange = { password = it },
                label = { Text("Password") },
                singleLine = true,
                visualTransformation = PasswordVisualTransformation(),
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, imeAction = ImeAction.Done),
                keyboardActions = KeyboardActions(onDone = { defaultKeyboardAction(ImeAction.Done); if (ready) submit() }),
                modifier = Modifier.fillMaxWidth(),
            )
        }
        ui.error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        if (plex) {
            Button(onClick = useCode, enabled = !ui.busy, modifier = Modifier.fillMaxWidth()) { Text("Sign in with Plex") }
        } else {
            Button(onClick = submit, enabled = ready, modifier = Modifier.fillMaxWidth()) { Text(if (ui.busy) "Signing in…" else "Sign in") }
        }
        if (ui.kind == ServerKind.JELLYFIN) {
            OutlinedButton(onClick = useCode, enabled = !ui.busy && server.isNotBlank(), modifier = Modifier.fillMaxWidth()) { Text("Use Quick Connect") }
        }
        TextButton(onClick = { showHeaders = !showHeaders }) {
            Icon(if (showHeaders) Icons.Default.ExpandLess else Icons.Default.ExpandMore, contentDescription = null)
            Text("Cloudflare and custom headers", Modifier.padding(start = 6.dp))
        }
        if (showHeaders) HeaderForm(headers)
    }
}

/** The code to enter elsewhere. The screen moves on by itself once that's done. */
@Composable
private fun CodeCard(kind: ServerKind, code: String, onCancel: () -> Unit) {
    val context = LocalContext.current
    Text(
        if (kind == ServerKind.PLEX) "Enter this code at plex.tv/link while signed in to your Plex account:"
        else "In Jellyfin, open your profile, choose Quick Connect and enter this code:",
    )
    SelectionContainer {
        // Read out letter by letter.
        Text(code, style = MaterialTheme.typography.displayMedium, modifier = Modifier.semantics { contentDescription = code.toList().joinToString(" ") })
    }
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
        Text("Waiting for the code…")
    }
    if (kind == ServerKind.PLEX) {
        Button(
            onClick = { runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://www.plex.tv/link/"))) } },
            modifier = Modifier.fillMaxWidth(),
        ) { Text("Open plex.tv/link") }
    }
    TextButton(onClick = onCancel) { Text("Cancel") }
}

@Composable
private fun Browser(ui: ServerUi, servers: ServerViewModel, coverUrl: (String) -> String?, library: Map<String?, Long>, onPlay: (ServerItem) -> Unit, onDownload: (ServerItem) -> Unit) {
    if (ui.libraries.size > 1) {
        Row(
            Modifier.horizontalScroll(rememberScrollState()).padding(horizontal = 16.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            ui.libraries.forEach { l ->
                FilterChip(selected = l.id == ui.libraryId, onClick = { servers.select(l.id) }, label = { Text(l.name) })
            }
        }
    }
    OutlinedTextField(
        value = ui.query,
        onValueChange = servers::search,
        placeholder = { Text("Search this library") },
        leadingIcon = { Icon(Icons.Default.Search, contentDescription = null) },
        trailingIcon = {
            if (ui.query.isNotEmpty()) IconButton(onClick = { servers.search("") }) { Icon(Icons.Default.Close, "Clear search") }
        },
        singleLine = true,
        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
    )
    ui.error?.let {
        Row(Modifier.padding(horizontal = 16.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(it, color = MaterialTheme.colorScheme.error, modifier = Modifier.weight(1f))
            TextButton(onClick = { if (ui.libraryId != null) servers.select(ui.libraryId) else servers.open() }) { Text("Try again") }
        }
    }
    LazyColumn(Modifier.fillMaxSize()) {
        val results = ui.results
        if (results != null) {
            if (results.isEmpty()) item { Text("No books found", Modifier.padding(16.dp)) }
            books("result", results, coverUrl, library, onPlay, onDownload)
        } else {
            if (ui.inProgress.isNotEmpty()) {
                item { SectionTitle("Continue listening") }
                books("started", ui.inProgress, coverUrl, library, onPlay, onDownload)
                item { SectionTitle("All books") }
            }
            books("all", ui.items, coverUrl, library, onPlay, onDownload)
            // After an error, wait for "Try again" instead of asking over and over.
            if (ui.hasMore && ui.error == null) {
                item(key = "more:${ui.items.size}") {
                    // Composed only once scrolled to: fetch the next page then.
                    LaunchedEffect(ui.busy) { servers.loadMore() }
                    Box(Modifier.fillMaxWidth().padding(16.dp), contentAlignment = Alignment.Center) { CircularProgressIndicator() }
                }
            }
        }
    }
}

@Composable
private fun SectionTitle(text: String) {
    Text(
        text,
        style = MaterialTheme.typography.titleMedium,
        modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp).semantics { heading() },
    )
}

private fun LazyListScope.books(section: String, books: List<ServerItem>, coverUrl: (String) -> String?, library: Map<String?, Long>, onPlay: (ServerItem) -> Unit, onDownload: (ServerItem) -> Unit) {
    items(books, key = { "$section:${it.id}" }) { b ->
        ListItem(
            modifier = Modifier.clickable(onClickLabel = "Play") { onPlay(b) },
            leadingContent = {
                AsyncImage(
                    model = coverUrl(b.id),
                    contentDescription = null,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.size(56.dp).clip(RoundedCornerShape(6.dp)),
                )
            },
            headlineContent = { Text(b.title) },
            trailingContent = { DownloadButton(b.title, library[b.id]) { onDownload(b) } },
            supportingContent = { Text(listOfNotNull(b.author, b.durationSecs.takeIf { it > 0 }?.let(::hours)).joinToString(" · ")) },
        )
    }
}

private fun hours(secs: Double): String {
    val minutes = (secs / 60).toLong()
    return if (minutes >= 60) "${minutes / 60} h ${minutes % 60} min" else "$minutes min"
}
