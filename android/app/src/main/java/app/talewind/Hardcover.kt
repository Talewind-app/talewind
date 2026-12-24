package app.talewind

import android.content.Context
import android.content.pm.ApplicationInfo
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import coil3.compose.AsyncImage
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import uniffi.talewind_core.Book
import uniffi.talewind_core.HardcoverBook
import uniffi.talewind_core.HardcoverClient
import uniffi.talewind_core.HardcoverException
import uniffi.talewind_core.hardcoverQuery
import java.io.File

/** The person's account on hardcover.app, which hears about the books they linked to it. */
@OptIn(FlowPreview::class)
class Hardcover(private val app: TalewindApp) {
    private val store = app.getSharedPreferences("hardcover", Context.MODE_PRIVATE)
    @Volatile private var client: HardcoverClient? = null
    private val _username = MutableStateFlow<String?>(null)
    private val _problem = MutableStateFlow<String?>(null)
    private val news = MutableStateFlow(0)

    /** Null while not connected. */
    val username: StateFlow<String?> = _username

    /** Why the last books didn't get there. They're sent again later. */
    val problem: StateFlow<String?> = _problem

    init {
        // The key is gone in a backup restored on another phone.
        runCatching { store.getString("key", null)?.let(Secrets::decrypt) }.getOrNull()?.let {
            client = HardcoverClient(it, testAddress())
            _username.value = store.getString("username", null).orEmpty()
        }
        app.backgroundScope.launch { news.drop(1).debounce(WAIT_MS).collect { send() } }
        app.backgroundScope.launch { app.libraryChanges.drop(1).collect { tell() } }
    }

    /** A stand-in for Hardcover, only ever in test builds. */
    private fun testAddress(): String? {
        if (app.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE == 0) return null
        return File(app.filesDir, "hardcover-test-address").takeIf { it.exists() }?.readText()?.trim()
    }

    /** Something may have changed. Waits a moment for more. */
    fun tell() { if (client != null) news.update { it + 1 } }

    private fun send() {
        val c = client ?: return
        val problem = try {
            c.sendNews(app.library)
            null
        } catch (e: HardcoverException.Unreachable) {
            // Most likely offline.
            null
        } catch (e: HardcoverException) {
            e.message
        }
        if (client === c) _problem.value = problem
    }

    /** Throws a [HardcoverException] if the key doesn't work. */
    suspend fun connect(key: String) = withContext(Dispatchers.IO) {
        val c = HardcoverClient(key, testAddress())
        val name = c.username()
        store.edit().putString("key", Secrets.encrypt(key)).putString("username", name).apply()
        app.library.forgetSentToHardcover()
        client = c
        _problem.value = null
        _username.value = name
        tell()
    }

    /** Links stay, for when they connect again. */
    fun disconnect() {
        client = null
        store.edit().clear().apply()
        _username.value = null
        _problem.value = null
    }

    suspend fun search(query: String): List<HardcoverBook> = withContext(Dispatchers.IO) { client?.search(query).orEmpty() }

    fun link(book: Book, to: HardcoverBook?) {
        app.library.linkHardcover(book.id, to)
        tell()
    }

    private companion object { const val WAIT_MS = 5_000L }
}

@Composable
fun HardcoverSettings() {
    val hardcover = LocalContext.current.talewind.hardcover
    val username by hardcover.username.collectAsState()
    val problem by hardcover.problem.collectAsState()
    var connecting by remember { mutableStateOf(false) }
    if (username == null) {
        ListItem(
            modifier = Modifier.clickable { connecting = true },
            headlineContent = { Text("Connect to Hardcover") },
            supportingContent = { Text("Keeps your books on hardcover.app up to date as you listen.") },
        )
    } else {
        ListItem(
            headlineContent = { Text("Connected as $username") },
            supportingContent = {
                Column {
                    problem?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                    Text("To link a book, hold it in your library and open the menu. Only linked books are sent.")
                }
            },
            trailingContent = { TextButton(onClick = hardcover::disconnect) { Text("Disconnect") } },
        )
    }
    if (connecting) KeyDialog(hardcover) { connecting = false }
}

@Composable
private fun KeyDialog(hardcover: Hardcover, onDone: () -> Unit) {
    val scope = rememberCoroutineScope()
    val links = LocalUriHandler.current
    var key by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    AlertDialog(
        onDismissRequest = onDone,
        title = { Text("Connect to Hardcover") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                    ?: Text("Copy your API key from your account settings on Hardcover's website, and paste it here. Treat it like a password.")
                TextButton(onClick = { runCatching { links.openUri("https://hardcover.app/account/api") } }) { Text("Open Hardcover's website") }
                OutlinedTextField(
                    key, { key = it; error = null }, label = { Text("API key") }, singleLine = true, isError = error != null,
                    visualTransformation = PasswordVisualTransformation(), modifier = Modifier.fillMaxWidth(),
                )
            }
        },
        confirmButton = {
            TextButton(enabled = key.isNotBlank() && !busy, onClick = {
                busy = true
                scope.launch {
                    try {
                        hardcover.connect(key)
                        onDone()
                    } catch (e: HardcoverException) {
                        error = e.message
                    }
                    busy = false
                }
            }) { Text(if (busy) "Connecting…" else "Connect") }
        },
        dismissButton = { TextButton(onClick = onDone) { Text("Cancel") } },
    )
}

/** Finds the book on Hardcover. The person picks, as a wrong guess would end up on their shelves. */
@Composable
fun HardcoverLinkDialog(book: Book, onDone: () -> Unit) {
    val app = LocalContext.current.talewind
    val linked = remember { app.library.hardcoverLink(book.id) }
    var typed by remember { mutableStateOf(hardcoverQuery(book.title, book.author)) }
    var query by remember { mutableStateOf(typed) }
    var tries by remember { mutableIntStateOf(0) }
    var found by remember { mutableStateOf<List<HardcoverBook>?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(query, tries) {
        found = null
        error = null
        try {
            found = app.hardcover.search(query)
        } catch (e: HardcoverException) {
            error = e.message
        }
    }
    fun search() {
        query = typed.trim()
        tries++
    }
    AlertDialog(
        onDismissRequest = onDone,
        title = { Text("Link to Hardcover") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                linked?.let { Text("Linked to “${it.title}”" + it.author?.let { a -> " by $a" }.orEmpty() + ".") }
                OutlinedTextField(
                    typed, { typed = it }, label = { Text("Title or author") }, singleLine = true, modifier = Modifier.fillMaxWidth(),
                    trailingIcon = { IconButton(enabled = typed.isNotBlank(), onClick = { search() }) { Icon(Icons.Default.Search, "Search") } },
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search), keyboardActions = KeyboardActions(onSearch = { if (typed.isNotBlank()) search() }),
                )
                val books = found
                when {
                    error != null -> Text(error.orEmpty(), color = MaterialTheme.colorScheme.error)
                    books == null -> LinearProgressIndicator(Modifier.fillMaxWidth())
                    books.isEmpty() -> Text("Nothing found. Try only the title.")
                    else -> LazyColumn(Modifier.heightIn(max = 360.dp)) {
                        items(books, key = { it.id }) { b ->
                            ListItem(
                                modifier = Modifier.clickable { app.hardcover.link(book, b); onDone() },
                                colors = ListItemDefaults.colors(containerColor = AlertDialogDefaults.containerColor),
                                leadingContent = { AsyncImage(b.coverUrl, null, Modifier.size(40.dp, 56.dp)) },
                                headlineContent = { Text(b.title) },
                                supportingContent = b.author?.let { { Text(it) } },
                            )
                        }
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = onDone) { Text("Cancel") } },
        dismissButton = if (linked == null) null else ({ TextButton(onClick = { app.hardcover.link(book, null); onDone() }) { Text("Unlink") } }),
    )
}
