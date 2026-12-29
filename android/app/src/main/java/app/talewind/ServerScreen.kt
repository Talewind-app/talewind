package app.talewind

import android.content.Intent
import android.net.Uri
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.LazyListState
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
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.CloudDone
import androidx.compose.material.icons.filled.CloudOff
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.autofill.ContentType
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalAutofillManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.contentType
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import coil3.compose.AsyncImage
import uniffi.talewind_core.ServerGroup
import uniffi.talewind_core.ServerGrouping
import uniffi.talewind_core.ServerItem
import uniffi.talewind_core.ServerKind

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ServerScreen(servers: ServerViewModel, player: PlayerViewModel, snackbar: SnackbarHostState, onBack: () -> Unit) {
    val ui by servers.ui.collectAsState()
    val accounts = LocalContext.current.talewind.servers
    val clients by accounts.clients.collectAsState()
    val connections by accounts.connections.collectAsState()
    val playing by player.ui.collectAsState()
    val app = LocalContext.current.talewind
    val changes by app.libraryChanges.collectAsState()
    // The library's number for each of this server's books that's already in it.
    val library = remember(changes, ui.account) { app.library.books().filter { it.account != null && it.account == ui.account }.associate { it.remoteItem to it.id } }
    var confirmSignOut by remember { mutableStateOf(false) }
    val group = ui.group
    val back = if (group != null) servers::closeGroup else if (!ui.listed && connections.isNotEmpty()) servers::showAll else onBack
    BackHandler(onBack = back)
    LaunchedEffect(Unit) { servers.open() }
    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(group?.name ?: connections.firstOrNull { !ui.listed && it.account == ui.account }?.name ?: if (ui.listed) "Connections" else "Add a server", maxLines = 1, overflow = TextOverflow.Ellipsis) },
                navigationIcon = {
                    IconButton(onClick = back) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, if (group == null && (ui.listed || connections.isEmpty())) "Back to library" else if (group == null) "Back to connections" else if (ui.by == ServerGrouping.SERIES) "Back to series" else "Back to authors")
                    }
                },
                actions = {
                    SyncButton(player)
                    if (ui.signedIn) {
                        IconButton(onClick = servers::editConnection) { Icon(Icons.Default.Edit, "Connection settings") }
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
            if (ui.listed) return@Column Connections(connections, servers)
            // A server that's there already stays the kind it is.
            if (ui.account == null) Row(
                Modifier.horizontalScroll(rememberScrollState()).padding(horizontal = 16.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                ServerKind.entries.forEach { kind ->
                    FilterChip(selected = kind == ui.kind, onClick = { if (kind != ui.kind) servers.add(kind) }, label = { Text(kind.label) })
                }
            }
            if (ui.signedIn) {
                Browser(ui, servers, coverUrl = { clients[ui.account]?.coverUrl(it) }, library = library, onPlay = { player.playFromServer(ui.account.orEmpty(), it) }, onDownload = { player.downloadFromServer(ui.account.orEmpty(), it) })
            } else {
                key(ui.kind, ui.account) { SignInForm(ui, servers, onForget = ui.account?.takeIf { library.isEmpty() && it !in clients }?.let { { servers.forget(it) } }, onSignedIn = { player.syncWithServers() }) }
            }
        }
    }
    if (ui.editing) ConnectionDialog(ui, servers)
    if (confirmSignOut) {
        AlertDialog(
            onDismissRequest = { confirmSignOut = false },
            title = { Text("Sign out of ${ui.server}?") },
            text = { Text("Books from this server stay in your library, but they won't play until you sign in again. Your other servers stay signed in.") },
            confirmButton = { TextButton(onClick = { confirmSignOut = false; servers.signOut() }) { Text("Sign out") } },
            dismissButton = { TextButton(onClick = { confirmSignOut = false }) { Text("Cancel") } },
        )
    }
}

/** All the servers. Tapping one opens it. */
@Composable
private fun Connections(connections: List<Connection>, servers: ServerViewModel) {
    LazyColumn(Modifier.fillMaxSize()) {
        items(connections, key = { it.account }) { c ->
            ListItem(
                headlineContent = { Text(c.name) },
                supportingContent = { Text(listOf(c.username, c.address, if (c.signedIn) "" else "signed out").filter { it.isNotBlank() }.joinToString(" · ")) },
                leadingContent = { Icon(if (c.signedIn) Icons.Default.CloudDone else Icons.Default.CloudOff, contentDescription = null) },
                modifier = Modifier.clickable { servers.show(c.account) },
            )
        }
        item(key = "add") {
            ListItem(
                headlineContent = { Text("Add a server") },
                supportingContent = { Text("Audiobookshelf, Jellyfin or Plex. You can have several of each.") },
                leadingContent = { Icon(Icons.Default.Add, contentDescription = null) },
                modifier = Modifier.clickable { servers.add(ServerKind.AUDIOBOOKSHELF) },
            )
        }
    }
}

@Composable
private fun SignInForm(ui: ServerUi, servers: ServerViewModel, onForget: (() -> Unit)?, onSignedIn: () -> Unit) {
    var server by rememberSaveable { mutableStateOf(ui.addresses.firstOrNull() ?: ui.server) }
    var second by rememberSaveable { mutableStateOf(ui.addresses.drop(1).firstOrNull().orEmpty()) }
    var username by rememberSaveable { mutableStateOf(ui.username) }
    var password by remember { mutableStateOf("") }
    val headers = rememberHeaderFields(ui.headers)
    var showHeaders by rememberSaveable { mutableStateOf(ui.headers.isNotEmpty()) }
    LaunchedEffect(ui.blockedByCloudflare) {
        if (ui.blockedByCloudflare) showHeaders = true
    }
    val plex = ui.kind == ServerKind.PLEX
    val ready = !ui.busy && server.isNotBlank() && username.isNotBlank()
    // The phone's password manager offers to save the password once the server has accepted it, and at no other time.
    val autofill = LocalAutofillManager.current
    DisposableEffect(autofill) { onDispose { autofill?.cancel() } }
    val submit = { servers.signIn(listOf(server, second), username.trim(), password, headers.toHeaders()) { autofill?.commit(); onSignedIn() } }
    val useCode = { autofill?.cancel(); servers.signInWithCode(listOf(server, second), headers.toHeaders(), onSignedIn) }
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
        AddressField(ui.kind, server, first = true, last = plex) { server = it }
        if (!plex) {
            AddressField(ui.kind, second, first = false) { second = it }
            OutlinedTextField(
                value = username,
                onValueChange = { username = it },
                label = { Text("Username") },
                singleLine = true,
                keyboardOptions = KeyboardOptions(autoCorrectEnabled = false, imeAction = ImeAction.Next),
                modifier = Modifier.fillMaxWidth().semantics { contentType = ContentType.Username },
            )
            SecretField(
                "Password", password, { password = it }, Modifier.semantics { contentType = ContentType.Password }, imeAction = ImeAction.Done,
                keyboardActions = KeyboardActions(onDone = { defaultKeyboardAction(ImeAction.Done); if (ready) submit() }),
            )
        }
        ui.error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        if (plex) {
            Button(onClick = useCode, enabled = !ui.busy, modifier = Modifier.fillMaxWidth()) { Text("Sign in with Plex") }
        } else {
            Button(onClick = submit, enabled = ready, modifier = Modifier.fillMaxWidth()) { Text(if (ui.busy) "Signing in…" else "Sign in") }
        }
        if (ui.kind == ServerKind.AUDIOBOOKSHELF) {
            OutlinedButton(onClick = { autofill?.cancel(); servers.signInWithBrowser(listOf(server, second), headers.toHeaders()) }, enabled = !ui.busy && server.isNotBlank(), modifier = Modifier.fillMaxWidth()) {
                Text("Use single sign-on")
            }
        }
        if (ui.kind == ServerKind.JELLYFIN) {
            OutlinedButton(onClick = useCode, enabled = !ui.busy && server.isNotBlank(), modifier = Modifier.fillMaxWidth()) { Text("Use Quick Connect") }
        }
        TextButton(onClick = { showHeaders = !showHeaders }) {
            Icon(if (showHeaders) Icons.Default.ExpandLess else Icons.Default.ExpandMore, contentDescription = null)
            Text("Cloudflare and custom headers", Modifier.padding(start = 6.dp))
        }
        if (showHeaders) HeaderForm(headers, "They're kept with this server once you've signed in.")
        if (onForget != null) TextButton(onClick = onForget) { Text("Forget this server") }
    }
}

@Composable
private fun AddressField(kind: ServerKind, value: String, first: Boolean, last: Boolean = false, problem: String? = null, onChange: (String) -> Unit) {
    val port = when (kind) {
        ServerKind.AUDIOBOOKSHELF -> 13378
        ServerKind.JELLYFIN -> 8096
        ServerKind.PLEX -> 32400
    }
    val hint = if (first) null else "If the server has one address at home and another for when you're out, put the home address first. Talewind switches by itself."
    OutlinedTextField(
        value = value,
        onValueChange = onChange,
        label = { Text(if (!first) "Second address (optional)" else if (kind == ServerKind.PLEX) "Server address (optional)" else "Server address") },
        placeholder = { Text(if (first) "192.168.1.10:$port" else "books.example.com") },
        supportingText = (problem ?: hint)?.let { { Text(it) } },
        isError = problem != null,
        singleLine = true,
        keyboardOptions = KeyboardOptions(autoCorrectEnabled = false, keyboardType = KeyboardType.Uri, imeAction = if (last) ImeAction.Done else ImeAction.Next),
        modifier = Modifier.fillMaxWidth(),
    )
}

/** Changes the addresses and headers of a server that's already signed in. */
@Composable
private fun ConnectionDialog(ui: ServerUi, servers: ServerViewModel) {
    var server by rememberSaveable { mutableStateOf(ui.addresses.firstOrNull() ?: ui.server) }
    var second by rememberSaveable { mutableStateOf(ui.addresses.drop(1).firstOrNull().orEmpty()) }
    val headers = rememberHeaderFields(ui.headers)
    val typed = listOf(server, second).filter { it.isNotBlank() }
    LaunchedEffect(typed, headers.toHeaders()) { if (ui.checks != null || ui.error != null) servers.connectionTyped() }
    fun problem(address: String) = ui.checks?.getOrNull(typed.indexOf(address))?.problem
    AlertDialog(
        onDismissRequest = servers::stopEditing,
        title = { Text("Connection settings") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                if (ui.kind != ServerKind.PLEX) {
                    AddressField(ui.kind, server, first = true, problem = problem(server)) { server = it }
                    AddressField(ui.kind, second, first = false, problem = problem(second)) { second = it }
                }
                if (ui.checks != null) {
                    Text(
                        "An address that only works at home, or only when you're out, is fine to save.",
                        style = MaterialTheme.typography.bodyMedium,
                        modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                    )
                }
                HeaderForm(headers, "They're kept with this server.", onChange = { servers.saveHeaders(headers.saved()) })
            }
        },
        confirmButton = {
            // Under the fields it could be out of sight.
            Column(horizontalAlignment = Alignment.End) {
                ui.error?.let { Text(it, color = MaterialTheme.colorScheme.error, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite }) }
                Row {
                    TextButton(onClick = servers::stopEditing) { Text("Cancel") }
                    TextButton(onClick = { servers.saveConnection(typed, headers.toHeaders()) }, enabled = !ui.busy && (typed.isNotEmpty() || ui.kind == ServerKind.PLEX)) {
                        Text(if (ui.busy) "Checking…" else if (ui.checks != null) "Save anyway" else "Save")
                    }
                }
            }
        },
    )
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
    if (ui.group == null) Finder(ui, servers)
    ui.error?.let {
        Row(Modifier.padding(horizontal = 16.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(it, color = MaterialTheme.colorScheme.error, modifier = Modifier.weight(1f))
            TextButton(onClick = servers::editConnection) { Text("Edit") }
            TextButton(onClick = servers::retry) { Text("Try again") }
        }
    }
    // Coming back from an author, the list is where it was.
    val groupsAt = rememberSaveable(ui.account, ui.libraryId, ui.by, saver = LazyListState.Saver) { LazyListState() }
    val booksAt = rememberSaveable(ui.account, ui.libraryId, ui.by, ui.group?.id, saver = LazyListState.Saver) { LazyListState() }
    val results = ui.results
    val listsGroups = results == null && ui.listsGroups
    LazyColumn(Modifier.fillMaxSize(), state = if (listsGroups) groupsAt else booksAt) {
        if (results != null) {
            if (results.isEmpty()) item { Text("No books found", Modifier.padding(16.dp)) }
            books("result", results, coverUrl, library, onPlay, onDownload)
            return@LazyColumn
        }
        val more = if (listsGroups) ui.moreGroups else ui.hasMore
        val count = if (listsGroups) ui.groups.size else ui.items.size
        if (listsGroups) {
            groups(ui.groups, servers::openGroup)
        } else {
            if (ui.by == null && ui.inProgress.isNotEmpty()) {
                item { SectionTitle("Continue listening") }
                books("started", ui.inProgress, coverUrl, library, onPlay, onDownload)
                item { SectionTitle("All books") }
            }
            books("all", ui.items, coverUrl, library, onPlay, onDownload)
        }
        // After an error, wait for "Try again" instead of asking over and over.
        if (more && ui.error == null) {
            item(key = "more:$count") {
                // Composed only once scrolled to: fetch the next page then.
                LaunchedEffect(ui.busy) { servers.loadMore() }
                Box(Modifier.fillMaxWidth().padding(16.dp), contentAlignment = Alignment.Center) { CircularProgressIndicator() }
            }
        } else if (ui.by != null && count == 0 && !ui.busy && ui.error == null) {
            item { Text(if (!listsGroups) "No audiobooks here" else if (ui.by == ServerGrouping.SERIES) "No series in this library" else "No authors in this library", Modifier.padding(16.dp)) }
        }
    }
}

/** What to list: the library, a search, and all the books or the authors or series. */
@Composable
private fun Finder(ui: ServerUi, servers: ServerViewModel) {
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
    if (ui.libraryId != null) Row(Modifier.padding(horizontal = 16.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        val choices = listOfNotNull(null to "Books", ServerGrouping.AUTHOR to "Authors", (ServerGrouping.SERIES to "Series").takeIf { ui.hasSeries })
        choices.forEach { (by, label) ->
            FilterChip(selected = by == ui.by && ui.results == null, onClick = { servers.listBy(by) }, label = { Text(label) })
        }
    }
}

private fun LazyListScope.groups(groups: List<ServerGroup>, onOpen: (ServerGroup) -> Unit) {
    items(groups, key = { "group:${it.id}" }) { g ->
        ListItem(
            modifier = Modifier.clickable(onClickLabel = "Show books") { onOpen(g) },
            headlineContent = { Text(g.name) },
            supportingContent = g.books?.toInt()?.let { n -> { Text(if (n == 1) "1 book" else "$n books") } },
        )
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
            supportingContent = { Text(listOfNotNull(b.seriesNumber?.let { "Book $it" }, b.author, b.durationSecs.takeIf { it > 0 }?.let(::hours)).joinToString(" · ")) },
        )
    }
}

private fun hours(secs: Double): String {
    val minutes = (secs / 60).toLong()
    return if (minutes >= 60) "${minutes / 60} h ${minutes % 60} min" else "$minutes min"
}
