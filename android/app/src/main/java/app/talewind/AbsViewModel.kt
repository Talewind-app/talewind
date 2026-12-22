package app.talewind

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import uniffi.talewind_core.AbsClient
import uniffi.talewind_core.AbsException
import uniffi.talewind_core.AbsItem
import uniffi.talewind_core.AbsLibrary
import uniffi.talewind_core.absSignIn

data class AbsUi(
    /** The sign-in form shows while this is false. */
    val signedIn: Boolean = false,
    val server: String = "",
    val username: String = "",
    val busy: Boolean = false,
    val error: String? = null,
    val libraries: List<AbsLibrary> = emptyList(),
    val libraryId: String? = null,
    val inProgress: List<AbsItem> = emptyList(),
    val items: List<AbsItem> = emptyList(),
    val hasMore: Boolean = false,
    val query: String = "",
    /** Null while not searching. */
    val results: List<AbsItem>? = null,
)

/** Signing in to Audiobookshelf and browsing its libraries. */
class AbsViewModel(app: Application) : AndroidViewModel(app) {
    private val account = app.talewind.absAccount
    private val lib = app.library
    private val _ui = MutableStateFlow(signedOutUi().copy(signedIn = account.client.value != null))
    val ui: StateFlow<AbsUi> = _ui
    private var nextPage = 0u
    private var loading: Job? = null
    private var searching: Job? = null

    private fun signedOutUi() = AbsUi(server = account.session?.serverUrl ?: "", username = account.session?.username ?: "")

    fun signIn(server: String, username: String, password: String, onSignedIn: () -> Unit) {
        val previous = account.session
        run {
            val session = withContext(Dispatchers.IO) {
                absSignIn(server, username, password).also { new ->
                    // Progress waiting for one account must not go to another.
                    if (previous != null && (previous.userId != new.userId || previous.serverUrl != new.serverUrl)) lib.clearPendingSync()
                    account.signedIn(new)
                }
            }
            _ui.value = AbsUi(signedIn = true, server = session.serverUrl, username = session.username, busy = true)
            onSignedIn()
            loadLibraries()
        }
    }

    fun signOut() {
        val client = account.client.value ?: return
        searching?.cancel()
        run {
            withContext(Dispatchers.IO) {
                // Best effort: signing out works without the server too.
                runCatching { client.syncAll(lib, null) }
                runCatching { client.signOut() }
                account.signedOut()
                lib.clearPendingSync()
            }
            _ui.value = AbsUi(server = client.serverUrl())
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
        _ui.update { it.copy(libraries = libraries, libraryId = chosen) }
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
        _ui.update { it.copy(items = (if (first) page.items else it.items + page.items).distinctBy(AbsItem::id), hasMore = page.hasMore) }
    }

    private suspend fun <T> call(block: (AbsClient) -> T): T {
        val client = account.client.value ?: throw CancellationException("Signed out")
        return withContext(Dispatchers.IO) { block(client) }
    }

    /** One thing at a time: a new action replaces the one still loading. */
    private fun run(block: suspend () -> Unit) {
        loading?.cancel()
        _ui.update { it.copy(busy = true, error = null) }
        val job = viewModelScope.launch(start = kotlinx.coroutines.CoroutineStart.LAZY) { guarded(block) }
        loading = job
        job.invokeOnCompletion { if (loading === job) _ui.update { it.copy(busy = false) } }
        job.start()
    }

    private suspend fun guarded(block: suspend () -> Unit) {
        try {
            block()
        } catch (e: AbsException.SessionExpired) {
            // Keeps the saved account, so its unsent progress survives signing in again.
            _ui.value = signedOutUi().copy(error = e.message)
        } catch (e: AbsException) {
            _ui.update { it.copy(error = e.message) }
        }
    }

    private companion object { val PAGE_SIZE = 60u }
}
