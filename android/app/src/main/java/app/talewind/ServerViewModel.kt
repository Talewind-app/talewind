package app.talewind

import android.app.Application
import android.content.ActivityNotFoundException
import android.content.Intent
import android.net.Uri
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
import uniffi.talewind_core.AddressCheck
import uniffi.talewind_core.CodeSignIn
import uniffi.talewind_core.ServerClient
import uniffi.talewind_core.ServerException
import uniffi.talewind_core.ServerGroup
import uniffi.talewind_core.ServerGrouping
import uniffi.talewind_core.ServerHeader
import uniffi.talewind_core.ServerItem
import uniffi.talewind_core.ServerKind
import uniffi.talewind_core.ServerLibrary
import uniffi.talewind_core.ServerSeries
import uniffi.talewind_core.ServerSession
import uniffi.talewind_core.ServerShelf
import uniffi.talewind_core.browserSignIn
import uniffi.talewind_core.finishBrowserSignIn
import uniffi.talewind_core.serverAccountKind
import uniffi.talewind_core.serverSignIn

data class ServerUi(
    val kind: ServerKind,
    /** Null for a server that's being added. */
    val account: String? = null,
    /** The list of all the servers shows while this is true. */
    val listed: Boolean = false,
    /** The sign-in form shows while this is false. */
    val signedIn: Boolean = false,
    /** The address in use. */
    val server: String = "",
    /** All of them, the preferred one first. */
    val addresses: List<String> = emptyList(),
    val username: String = "",
    val headers: List<ServerHeader> = emptyList(),
    /** The code to enter elsewhere, while signing in that way. */
    val code: String? = null,
    val busy: Boolean = false,
    val error: String? = null,
    /** The error is about the Cloudflare Access settings. */
    val blockedByCloudflare: Boolean = false,
    /** While the connection settings are open. */
    val editing: Boolean = false,
    /** What came of trying the addresses, if they can't all be used. */
    val checks: List<AddressCheck>? = null,
    val libraries: List<ServerLibrary> = emptyList(),
    val libraryId: String? = null,
    val hasSeries: Boolean = false,
    val hasUnread: Boolean = false,
    /** Null while listing all the books. */
    val by: ServerGrouping? = null,
    /** While listing only the books that aren't started. */
    val unread: Boolean = false,
    /** Another number each time the list starts over. */
    val listing: Long = 0,
    val groups: List<ServerGroup> = emptyList(),
    val moreGroups: Boolean = false,
    /** The author or series that's open. */
    val group: ServerGroup? = null,
    val inProgress: List<ServerItem> = emptyList(),
    /** The ids of the books that are finished. */
    val finished: Set<String> = emptySet(),
    /** All the books, or those of the open author or series. */
    val items: List<ServerItem> = emptyList(),
    val hasMore: Boolean = false,
    val query: String = "",
    /** Null while not searching. */
    val results: List<ServerItem>? = null,
) {
    val listsGroups get() = by != null && group == null
}

/** `started` has the books in progress by account, and `suggested` what the server with `account` suggests. */
data class HomeShelves(val started: Map<String, List<ServerItem>> = emptyMap(), val account: String? = null, val suggested: List<ServerShelf> = emptyList())

/** Signing in to a server and browsing its libraries. */
class ServerViewModel(app: Application) : AndroidViewModel(app) {
    private val app = app.talewind
    private val servers = app.talewind.servers
    private val lib = app.library
    private val _ui = MutableStateFlow(start())
    val ui: StateFlow<ServerUi> = _ui
    private var nextPage = 0u
    private var nextGroups = 0u
    private var loading: Job? = null
    private var searching: Job? = null

    /** The list, or the sign-in form if there's nothing to list. */
    private fun start() = ServerUi(ServerKind.AUDIOBOOKSHELF, listed = servers.connections.value.isNotEmpty())

    private fun uiFor(account: String): ServerUi {
        val s = servers.session(account)
        val client = servers.client(account)
        val kind = s?.kind ?: serverAccountKind(account) ?: return start()
        // After signing out or a restore, what's still known saves some typing.
        if (s == null) return servers.hints()[account].let { ServerUi(kind, account, addresses = it?.addresses.orEmpty(), username = it?.username.orEmpty()) }
        return ServerUi(kind, account, false, client != null, s.serverUrl, s.addresses, s.username, s.headers, hasSeries = client?.hasSeries() == true, hasUnread = client?.hasUnread() == true)
    }

    private fun go(to: ServerUi) {
        loading?.cancel()
        searching?.cancel()
        _ui.value = to
        open()
    }

    fun showAll() = go(start())

    fun show(account: String) {
        servers.opened(account)
        go(uiFor(account))
    }

    /**
     * From the bar: the books or the series of the server used last, where they were left. With `top`,
     * because that's what shows already, it goes back to the start of them.
     */
    fun browse(series: Boolean, top: Boolean) {
        val by = if (series) ServerGrouping.SERIES else null
        val ui = _ui.value
        if (ui.listed || !ui.signedIn) {
            val account = servers.last ?: return showAll()
            servers.opened(account)
            go(uiFor(account).copy(by = by))
        } else if (top || series != (ui.by == ServerGrouping.SERIES)) {
            listBy(by)
        } else if (!ui.busy && ui.items.isEmpty() && ui.groups.isEmpty()) {
            // The server may be back since.
            retry()
        }
    }

    private val _home = MutableStateFlow(HomeShelves())
    /** What the servers have for the home screen. What was there stays until there's something newer. */
    val home: StateFlow<HomeShelves> = _home
    private var loadingHome: Job? = null

    /** Quietly: the home screen has the phone's own books too, and is there without the servers. */
    fun loadHome() {
        if (loadingHome?.isActive == true) return
        loadingHome = viewModelScope.launch {
            val clients = servers.clients.value
            _home.update { h -> h.copy(started = h.started.filterKeys { it in clients }, suggested = h.suggested.takeIf { h.account in clients }.orEmpty()) }
            clients.forEach { (account, client) ->
                launch {
                    val started = quietly { client.inProgress() } ?: return@launch
                    servers.noteSeries(account, started)
                    _home.update { it.copy(started = it.started + (account to started)) }
                }
            }
            val account = servers.last ?: return@launch
            val client = clients[account] ?: return@launch
            val library = _ui.value.takeIf { it.account == account }?.libraryId ?: quietly { client.libraries() }?.firstOrNull()?.id ?: return@launch
            val shelves = quietly { client.shelves(library) } ?: return@launch
            _home.update { it.copy(account = account, suggested = shelves) }
        }
    }

    private suspend fun <T> quietly(ask: () -> T): T? = withContext(Dispatchers.IO) { try { ask() } catch (e: ServerException) { null } }

    /** Shows the books of a series, as of the book in the player. */
    fun openSeries(account: String, series: ServerSeries) {
        loading?.cancel()
        searching?.cancel()
        servers.opened(account)
        _ui.update { if (it.account == account && it.signedIn) it.copy(listed = false, editing = false) else uiFor(account) }
        if (!_ui.value.signedIn) return
        startOver(series.libraryId, ServerGrouping.SERIES)
        _ui.update { it.copy(group = series.group) }
        run {
            loadPage()
            if (_ui.value.libraries.isEmpty()) call { it.libraries() }.let { all -> _ui.update { it.copy(libraries = all) } }
            loadInProgress()
        }
    }

    /** Shows the form for another server. */
    fun add(kind: ServerKind) = go(ServerUi(kind))

    /** Takes a server that's signed out off the list. */
    fun forget(account: String) {
        servers.forget(account)
        showAll()
    }

    fun signIn(addresses: List<String>, username: String, password: String, headers: List<ServerHeader>, onSignedIn: () -> Unit) {
        val kind = _ui.value.kind
        run {
            finish(withContext(Dispatchers.IO) { serverSignIn(kind, addresses, username, password, headers, servers.deviceId) }, onSignedIn)
        }
    }

    /** Signs in with a code that's entered on Plex's website or in Jellyfin. */
    fun signInWithCode(addresses: List<String>, headers: List<ServerHeader>, onSignedIn: () -> Unit) {
        val kind = _ui.value.kind
        // One Plex account can have several servers. Signing in again is for the same one.
        val have = (servers.all() - _ui.value.account.orEmpty()).values.mapNotNull { it.serverId }
        run {
            val signIn = withContext(Dispatchers.IO) { CodeSignIn.start(kind, addresses, headers, servers.deviceId, have) }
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

    /** Signs in on the page of the service that the server leaves that to. Talewind never sees the password. */
    fun signInWithBrowser(addresses: List<String>, headers: List<ServerHeader>) = run {
        val start = withContext(Dispatchers.IO) { browserSignIn(addresses, headers, servers.deviceId) }
        servers.browserSignIn = start.pending
        try {
            getApplication<Application>().startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(start.url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        } catch (e: ActivityNotFoundException) {
            _ui.update { it.copy(error = "You need a browser to sign in.") }
        }
    }

    /** Goes on where the browser left off. */
    fun finishInBrowser(url: String, onSignedIn: () -> Unit) {
        val pending = servers.browserSignIn ?: return
        // The service's answer works only once.
        servers.browserSignIn = null
        if (_ui.value.run { listed || signedIn || kind != ServerKind.AUDIOBOOKSHELF }) add(ServerKind.AUDIOBOOKSHELF)
        run { finish(withContext(Dispatchers.IO) { finishBrowserSignIn(pending, url) }, onSignedIn) }
    }

    fun cancelCode() { loading?.cancel() }

    private suspend fun finish(session: ServerSession, onSignedIn: () -> Unit) {
        val account = withContext(Dispatchers.IO) { servers.signedIn(session) }
        servers.opened(account)
        _ui.value = uiFor(account).copy(busy = true)
        onSignedIn()
        loadLibraries()
    }

    fun editConnection() {
        loading?.cancel()
        val now = uiFor(_ui.value.account ?: return)
        _ui.update { it.copy(server = now.server, addresses = now.addresses, headers = now.headers, editing = true, checks = null, error = null, blockedByCloudflare = false) }
    }

    /** Leaves the connection as it was. */
    fun stopEditing() {
        _ui.update { it.copy(editing = false, checks = null) }
        // Opening the settings cleared the error, if there was one.
        if (_ui.value.run { libraryId == null || items.isEmpty() && groups.isEmpty() }) retry()
    }

    /** What was tried is about something else than what's typed now. */
    fun connectionTyped() = _ui.update { it.copy(checks = null, error = null) }

    /**
     * Changes the addresses and headers of the server that's signed in, after trying them. If one can't be
     * used, that's shown first, and pressing save again keeps it: a home address doesn't answer elsewhere.
     */
    fun saveConnection(addresses: List<String>, headers: List<ServerHeader>) {
        val tried = _ui.value.checks
        run {
            // Plex knows its server's addresses itself.
            val checks = tried ?: if (_ui.value.kind == ServerKind.PLEX) emptyList() else call { it.checkAddresses(addresses, headers) }
            if (tried == null && checks.any { it.problem != null }) {
                _ui.update { it.copy(checks = checks) }
                return@run
            }
            call { it.setConnection(checks, headers) }
            _ui.update { it.copy(editing = false, checks = null) }
            loadLibraries()
        }
    }

    /** Stores the headers right away, apart from the addresses that may be changing too. */
    fun saveHeaders(headers: List<ServerHeader>) = run {
        call { it.setConnection(emptyList(), headers) }
        _ui.update { it.copy(headers = headers) }
    }

    fun signOut() {
        val account = _ui.value.account ?: return
        val client = servers.client(account) ?: return
        searching?.cancel()
        run {
            withContext(Dispatchers.IO) {
                // Best effort: signing out works without the server too.
                runCatching { client.syncAll(lib, null) }
                runCatching { client.signOut() }
                servers.signedOut(account, keep = lib.books().any { it.account == account })
                lib.clearPendingSync(account)
            }
            _ui.value = start()
        }
    }

    /** Loads the libraries when the screen opens, or again after an error. */
    fun open() {
        if (_ui.value.signedIn && !_ui.value.busy) run { if (_ui.value.libraries.isEmpty()) loadLibraries() else loadInProgress() }
    }

    fun select(libraryId: String) = list(libraryId, _ui.value.by, _ui.value.unread)

    /** Lists authors, series or, with null, the books: all of them or only the unread ones. */
    fun listBy(by: ServerGrouping?, unread: Boolean = false) = list(_ui.value.libraryId, by, unread)

    private fun list(libraryId: String?, by: ServerGrouping?, unread: Boolean) {
        searching?.cancel()
        startOver(libraryId, by, unread)
        // There's no library yet when the server couldn't be reached before.
        run { if (libraryId == null) loadLibraries() else loadPage() }
    }

    private fun startOver(libraryId: String?, by: ServerGrouping?, unread: Boolean = false) {
        nextPage = 0u
        nextGroups = 0u
        _ui.update {
            it.copy(
                libraryId = libraryId, by = by, unread = unread, listing = System.nanoTime(), groups = emptyList(), moreGroups = false, group = null,
                items = emptyList(), hasMore = false, query = "", results = null,
            )
        }
    }

    fun openGroup(group: ServerGroup) {
        searching?.cancel()
        nextPage = 0u
        _ui.update { it.copy(group = group, items = emptyList(), hasMore = false, query = "", results = null) }
        run { loadPage() }
    }

    /** Back to the list of authors or series, which is still there unless the series was opened from the player. */
    fun closeGroup() {
        loading?.cancel()
        nextPage = 0u
        _ui.update { it.copy(group = null, items = emptyList(), hasMore = false, error = null, blockedByCloudflare = false) }
        if (_ui.value.groups.isEmpty()) run { loadPage() }
    }

    fun loadMore() {
        val ui = _ui.value
        if (!ui.busy && if (ui.listsGroups) ui.moreGroups else ui.hasMore) run { loadPage() }
    }

    /** After an error: carries on where it stopped. */
    fun retry() {
        val ui = _ui.value
        when {
            ui.libraryId == null -> open()
            ui.query.isNotBlank() -> search(ui.query)
            else -> run { loadPage() }
        }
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
        startOver(chosen, _ui.value.by, _ui.value.unread)
        _ui.update { it.copy(libraries = libraries, error = if (chosen == null) "There's no audiobook library on this server." else null) }
        loadInProgress()
        if (chosen != null) loadPage()
    }

    private suspend fun loadInProgress() {
        val started = call { it.inProgress() }
        _ui.value.account?.let { servers.noteSeries(it, started) }
        val finished = call { it.finished() }.toSet()
        _ui.update { it.copy(inProgress = started, finished = finished) }
    }

    /** The next page of what's listed now. */
    private suspend fun loadPage() {
        val (libraryId, by, group) = _ui.value.run { Triple(libraryId ?: return, by, group) }
        val unread = _ui.value.unread
        if (by != null && group == null) {
            val page = call { it.groups(libraryId, by, nextGroups, PAGE_SIZE) }
            nextGroups++
            _ui.update { it.copy(groups = (it.groups + page.groups).distinctBy(ServerGroup::id), moreGroups = page.hasMore) }
            return
        }
        val page = call {
            if (by != null && group != null) it.groupItems(libraryId, by, group.id, nextPage, PAGE_SIZE)
            else if (unread) it.unread(libraryId, nextPage, PAGE_SIZE)
            else it.items(libraryId, nextPage, PAGE_SIZE)
        }
        nextPage++
        _ui.update { it.copy(items = (it.items + page.items).distinctBy(ServerItem::id), hasMore = page.hasMore) }
    }

    private suspend fun <T> call(block: (ServerClient) -> T): T {
        val client = _ui.value.account?.let(servers::client) ?: throw CancellationException("Signed out")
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
            _ui.update { ui -> ui.account?.let(::uiFor)?.copy(signedIn = false, error = e.message) ?: ui.copy(error = e.message) }
        } catch (e: ServerException) {
            _ui.update { it.copy(error = e.message, blockedByCloudflare = e is ServerException.CloudflareAccess) }
        }
    }

    private companion object { val PAGE_SIZE = 60u }
}
