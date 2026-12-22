package app.talewind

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
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.Logout
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import coil3.compose.AsyncImage
import uniffi.talewind_core.AbsItem

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AbsScreen(abs: AbsViewModel, player: PlayerViewModel, snackbar: SnackbarHostState, coverUrl: (String) -> String?, onBack: () -> Unit) {
    val ui by abs.ui.collectAsState()
    val playing by player.ui.collectAsState()
    var confirmSignOut by remember { mutableStateOf(false) }
    BackHandler(onBack = onBack)
    LaunchedEffect(Unit) { abs.open() }
    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("Audiobookshelf") },
                navigationIcon = { IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Back to library") } },
                actions = {
                    if (ui.signedIn) {
                        IconButton(onClick = { confirmSignOut = true }) { Icon(Icons.AutoMirrored.Filled.Logout, "Sign out") }
                    }
                },
            )
        },
        snackbarHost = { SnackbarHost(snackbar) },
        bottomBar = { if (playing.book != null) PlayerBar(player, playing) },
    ) { pad ->
        Column(Modifier.padding(pad).fillMaxSize()) {
            if (ui.busy) LinearProgressIndicator(Modifier.fillMaxWidth())
            if (ui.signedIn) {
                Browser(ui, abs, coverUrl, onPlay = player::playFromServer)
            } else {
                SignInForm(ui) { server, user, password -> abs.signIn(server, user, password, onSignedIn = player::syncWithServer) }
            }
        }
    }
    if (confirmSignOut) {
        AlertDialog(
            onDismissRequest = { confirmSignOut = false },
            title = { Text("Sign out of ${ui.server}?") },
            text = { Text("Books from this server stay in your library, but they won't play until you sign in again.") },
            confirmButton = { TextButton(onClick = { confirmSignOut = false; abs.signOut() }) { Text("Sign out") } },
            dismissButton = { TextButton(onClick = { confirmSignOut = false }) { Text("Cancel") } },
        )
    }
}

@Composable
private fun SignInForm(ui: AbsUi, onSignIn: (String, String, String) -> Unit) {
    var server by rememberSaveable { mutableStateOf(ui.server) }
    var username by rememberSaveable { mutableStateOf(ui.username) }
    var password by remember { mutableStateOf("") }
    val ready = !ui.busy && server.isNotBlank() && username.isNotBlank()
    val submit = { onSignIn(server, username.trim(), password) }
    Column(
        Modifier.fillMaxSize().imePadding().verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text("Sign in with the same address, username and password you use in the browser.")
        OutlinedTextField(
            value = server,
            onValueChange = { server = it },
            label = { Text("Server address") },
            placeholder = { Text("192.168.1.10:13378") },
            singleLine = true,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, imeAction = ImeAction.Next),
            modifier = Modifier.fillMaxWidth(),
        )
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
        ui.error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        Button(
            onClick = submit,
            enabled = ready,
            modifier = Modifier.fillMaxWidth(),
        ) { Text(if (ui.busy) "Signing in…" else "Sign in") }
    }
}

@Composable
private fun Browser(ui: AbsUi, abs: AbsViewModel, coverUrl: (String) -> String?, onPlay: (AbsItem) -> Unit) {
    if (ui.libraries.size > 1) {
        Row(
            Modifier.horizontalScroll(rememberScrollState()).padding(horizontal = 16.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            ui.libraries.forEach { l ->
                FilterChip(selected = l.id == ui.libraryId, onClick = { abs.select(l.id) }, label = { Text(l.name) })
            }
        }
    }
    OutlinedTextField(
        value = ui.query,
        onValueChange = abs::search,
        placeholder = { Text("Search this library") },
        leadingIcon = { Icon(Icons.Default.Search, contentDescription = null) },
        trailingIcon = {
            if (ui.query.isNotEmpty()) IconButton(onClick = { abs.search("") }) { Icon(Icons.Default.Close, "Clear search") }
        },
        singleLine = true,
        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
    )
    ui.error?.let {
        Row(Modifier.padding(horizontal = 16.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(it, color = MaterialTheme.colorScheme.error, modifier = Modifier.weight(1f))
            TextButton(onClick = { if (ui.libraries.isNotEmpty() && ui.libraryId != null) abs.select(ui.libraryId) else abs.open() }) { Text("Try again") }
        }
    }
    LazyColumn(Modifier.fillMaxSize()) {
        val results = ui.results
        if (results != null) {
            if (results.isEmpty()) item { Text("No books found", Modifier.padding(16.dp)) }
            books("result", results, coverUrl, onPlay)
        } else {
            if (ui.inProgress.isNotEmpty()) {
                item { SectionTitle("Continue listening") }
                books("started", ui.inProgress, coverUrl, onPlay)
                item { SectionTitle("All books") }
            }
            books("all", ui.items, coverUrl, onPlay)
            // After an error, wait for "Try again" instead of asking over and over.
            if (ui.hasMore && ui.error == null) {
                item(key = "more:${ui.items.size}") {
                    // Composed only once scrolled to: fetch the next page then.
                    LaunchedEffect(ui.busy) { abs.loadMore() }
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

private fun LazyListScope.books(section: String, books: List<AbsItem>, coverUrl: (String) -> String?, onPlay: (AbsItem) -> Unit) {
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
            supportingContent = { Text(listOfNotNull(b.author, hours(b.durationSecs)).joinToString(" · ")) },
        )
    }
}

private fun hours(secs: Double): String {
    val minutes = (secs / 60).toLong()
    return if (minutes >= 60) "${minutes / 60} h ${minutes % 60} min" else "$minutes min"
}
