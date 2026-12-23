package app.talewind

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import uniffi.talewind_core.CodeSignIn
import uniffi.talewind_core.ServerClient
import uniffi.talewind_core.ServerException
import uniffi.talewind_core.ServerHeader
import uniffi.talewind_core.ServerItem
import uniffi.talewind_core.ServerKind
import uniffi.talewind_core.ServerLibrary
import uniffi.talewind_core.ServerSession
import uniffi.talewind_core.serverSignIn

data class ServerUi(
    val kind: ServerKind,
    /** The sign-in form shows while this is false. */
    val signedIn: Boolean = false,
    val server: String = "",
    val username: String = "",
    val headers: List<ServerHeader> = emptyList(),
    /** The code to enter elsewhere, while signing in that way. */
    val code: String? = null,
    val busy: Boolean = false,
    val error: String? = null,
    /** The error is about the Cloudflare Access settings. */
    val blockedByCloudflare: Boolean = false,
    val libraries: List<ServerLibrary> = emptyList(),
    val libraryId: String? = null,
    val inProgress: List<ServerItem> = emptyList(),
    val items: List<ServerItem> = emptyList(),
    val hasMore: Boolean = false,
    val query: String = "",
    /** Null while not searching. */
    val results: List<ServerItem>? = null,
)

/** Signing in to a server and browsing its libraries. */
class ServerViewModel(app: Application) : AndroidViewModel(app) {
    private val servers = app.talewind.servers
    private val lib = app.library
    private val _ui = MutableStateFlow(uiFor(servers.clients.value.keys.minByOrNull { it.ordinal } ?: ServerKind.AUDIOBOOKSHELF))
    val ui: StateFlow<ServerUi> = _ui
    private var nextPage = 0u
    private var loading: Job? = null
    private var searching: Job? = null

    private fun uiFor(kind: ServerKind): ServerUi {
        val s = servers.session(kind)
        return ServerUi(kind, servers.client(kind) != null, s?.serverUrl.orEmpty(), s?.username.orEmpty(), s?.headers.orEmpty())
    }

    fun show(kind: ServerKind) {
        if (kind == _ui.value.kind) return
        loading?.cancel()
        searching?.cancel()
        _ui.value = uiFor(kind)
        open()
    }

    fun signIn(server: String, username: String, password: String, headers: List<ServerHeader>, onSignedIn: () -> Unit) {
        val kind = _ui.value.kind
        run {
            finish(withContext(Dispatchers.IO) { serverSignIn(kind, server, username, password, headers, servers.deviceId) }, onSignedIn)
        }
    }

    /** Signs in with a code that's entered on Plex's website or in Jellyfin. */
    fun signInWithCode(server: String, headers: List<ServerHeader>, onSignedIn: () -> Unit) {
        val kind = _ui.value.kind
        run {
            val signIn = withContext(Dispatchers.IO) { CodeSignIn.start(kind, server, headers, servers.deviceId) }
            _ui.update { it.copy(code = signIn.code()) }
            while (true) {
                delay(2000)
                val session = withContext(Dispatchers.IO) {
                    // The connection can drop for a moment while the person is in the browser.
                    try { signIn.poll() } catch (e: ServerException.Unreachable) { null }
                } ?: continue
                finish(session, onSignedIn)
                return@run
            }
        }
    }

    fun cancelCode() { loading?.cancel() }

    private suspend fun finish(session: ServerSession, onSignedIn: () -> Unit) {
        val previous = servers.session(session.kind)
        withContext(Dispatchers.IO) {
            // Progress waiting for one account must not go to another. The same one can have a new address.
            if (previous != null && (previous.userId != session.userId || previous.serverId != session.serverId)) lib.clearPendingSync(session.kind)
            servers.signedIn(session)
        }
        _ui.value = uiFor(session.kind).copy(busy = true)
        onSignedIn()
        loadLibraries()
    }

    /** Changes the headers of the server that's signed in. */
    fun setHeaders(headers: List<ServerHeader>) {
        run {
            call { it.setHeaders(headers) }
            _ui.update { it.copy(headers = servers.session(it.kind)?.headers.orEmpty()) }
            loadLibraries()
        }
    }

    fun signOut() {
        val kind = _ui.value.kind
        val client = servers.client(kind) ?: return
        searching?.cancel()
        run {
            withContext(Dispatchers.IO) {
                // Best effort: signing out works without the server too.
                runCatching { client.syncAll(lib, null) }
                runCatching { client.signOut() }
                servers.signedOut(kind)
                lib.clearPendingSync(kind)
            }
            _ui.value = ServerUi(kind, server = client.serverUrl())
        }
    }

    /** Loads the libraries when the screen opens, or again after an error. */
    fun open() {
        if (_ui.value.signedIn && !_ui.value.busy) run { if (_ui.value.libraries.isEmpty()) loadLibraries() else loadInProgress() }
    }

    fun select(libraryId: String) {
        searching?.cancel()
        _ui.update { it.copy(libraryId = libraryId, items = emptyList(), hasMore = false, query = "", results = null) }
        run { loadPage(first = true) }
    }

    fun loadMore() {
        if (_ui.value.hasMore && !_ui.value.busy) run { loadPage(first = false) }
    }

    fun search(query: String) {
        searching?.cancel()
        _ui.update { it.copy(query = query, results = if (query.isBlank()) null else it.results) }
        val libraryId = _ui.value.libraryId
        if (query.isBlank() || libraryId == null) return
        searching = viewModelScope.launch {
            delay(400)
            guarded {
                val found = call { it.search(libraryId, query.trim()) }
                _ui.update { it.copy(results = found, error = null) }
            }
        }
    }

    private suspend fun loadLibraries() {
        val libraries = call { it.libraries() }
        val chosen = libraries.firstOrNull()?.id
        _ui.update { it.copy(libraries = libraries, libraryId = chosen, error = if (chosen == null) "There's no audiobook library on this server." else null) }
        loadInProgress()
        if (chosen != null) loadPage(first = true)
    }

    private suspend fun loadInProgress() {
        val started = call { it.inProgress() }
        _ui.update { it.copy(inProgress = started) }
    }

    private suspend fun loadPage(first: Boolean) {
        val libraryId = _ui.value.libraryId ?: return
        if (first) nextPage = 0u
        val page = call { it.items(libraryId, nextPage, PAGE_SIZE) }
        nextPage++
        _ui.update { it.copy(items = (if (first) page.items else it.items + page.items).distinctBy(ServerItem::id), hasMore = page.hasMore) }
    }

    private suspend fun <T> call(block: (ServerClient) -> T): T {
        val client = servers.client(_ui.value.kind) ?: throw CancellationException("Signed out")
        return withContext(Dispatchers.IO) { block(client) }
    }

    /** One thing at a time: a new action replaces the one still loading. */
    private fun run(block: suspend () -> Unit) {
        loading?.cancel()
        _ui.update { it.copy(busy = true, error = null, blockedByCloudflare = false) }
        val job = viewModelScope.launch(start = CoroutineStart.LAZY) { guarded(block) }
        loading = job
        job.invokeOnCompletion { if (loading === job) _ui.update { it.copy(busy = false, code = null) } }
        job.start()
    }

    private suspend fun guarded(block: suspend () -> Unit) {
        try {
            block()
        } catch (e: ServerException.SessionExpired) {
            // Keeps the saved account, so its unsent progress survives signing in again.
            _ui.update { uiFor(it.kind).copy(signedIn = false, error = e.message) }
        } catch (e: ServerException) {
            _ui.update { it.copy(error = e.message, blockedByCloudflare = e is ServerException.CloudflareAccess) }
        }
    }

    private companion object { val PAGE_SIZE = 60u }
}
