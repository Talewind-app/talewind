package app.talewind

import android.content.Context
import android.net.Uri
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import org.json.JSONArray
import org.json.JSONObject
import uniffi.talewind_core.Book
import uniffi.talewind_core.ServerClient
import uniffi.talewind_core.ServerException
import uniffi.talewind_core.ServerHeader
import uniffi.talewind_core.ServerItem
import uniffi.talewind_core.ServerKind
import uniffi.talewind_core.ServerSeries
import uniffi.talewind_core.ServerSession
import uniffi.talewind_core.ServerSessionStore
import uniffi.talewind_core.newServerAccount
import uniffi.talewind_core.serverAccountKind
import java.io.IOException
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlin.concurrent.thread

/** The number in "Dune #1, Classics". */
fun numberIn(series: String?): String? = series?.let { Regex(" #([^,]+)").find(it)?.groupValues?.get(1) }

val ServerKind.label: String
    get() = when (this) {
        ServerKind.AUDIOBOOKSHELF -> "Audiobookshelf"
        ServerKind.JELLYFIN -> "Jellyfin"
        ServerKind.PLEX -> "Plex"
    }

/** What's remembered of a server that isn't signed in: enough to fill in the sign-in form, and nothing that opens the server. */
class ServerHint(val addresses: List<String>, val username: String, val userId: String, val serverId: String?) {
    constructor(s: ServerSession) : this(
        // An address can have a password in it too.
        s.addresses.ifEmpty { listOf(s.serverUrl) }.map { it.replace(Regex("//[^/]*@"), "//") }, s.username, s.userId, s.serverId,
    )

    constructor(j: JSONObject) : this(
        j.optJSONArray("addresses")?.let { a -> List(a.length(), a::getString) }.orEmpty(),
        j.optString("username"), j.optString("userId"), if (j.has("serverId")) j.getString("serverId") else null,
    )

    fun toJson(): JSONObject = JSONObject().put("addresses", JSONArray(addresses)).put("username", username).put("userId", userId).put("serverId", serverId)

    fun isOf(s: ServerSession) = userId == s.userId && serverId == s.serverId
}

/** A server on the list of connections. `name` tells it from the others. */
data class Connection(val account: String, val kind: ServerKind, val name: String, val address: String, val username: String, val signedIn: Boolean)

/**
 * The person's servers, any number of each kind. The sign-ins are kept encrypted with a key that never leaves
 * the Android Keystore. Each has an account id, which its books in the library have in their address.
 */
class ServerAccounts(context: Context) {
    // Named for the first kind there was, whose saved sign-in is still read from here.
    private val prefs = context.getSharedPreferences("audiobookshelf", Context.MODE_PRIVATE)
    private val sessions = HashMap<String, ServerSession>()
    private val stores = HashMap<String, Store>()
    private val _clients = MutableStateFlow<Map<String, ServerClient>>(emptyMap())
    private val _connections = MutableStateFlow<List<Connection>>(emptyList())

    /** One client per server for the whole app: refresh tokens change on use, so two copies would sign each other out. */
    val clients: StateFlow<Map<String, ServerClient>> = _clients

    /** Every server there is, also the ones that are signed out but still have books in the library. */
    val connections: StateFlow<List<Connection>> = _connections

    /** Tells servers this installation from others. It says nothing about the phone. */
    val deviceId: String by lazy {
        prefs.getString("device", null) ?: UUID.randomUUID().toString().also { prefs.edit().putString("device", it).apply() }
    }

    /** The address a browser came back with from a single sign-on, for the screen to go on with. */
    val browserCameBack = MutableStateFlow<String?>(null)

    /** What finishing that needs. Android may close the app while the browser is open. */
    var browserSignIn: String?
        get() = prefs.getString("browser", null)?.let { runCatching { Secrets.decrypt(it) }.getOrNull() }
        set(value) = prefs.edit().putString("browser", value?.let(Secrets::encrypt)).apply()

    init {
        for (key in prefs.all.keys.filter { it.startsWith("session") }) {
            val account = if (key == "session") FIRST else key.removePrefix("session_")
            load(account)?.let { activate(account, it) }
        }
        list()
    }

    fun client(account: String): ServerClient? = _clients.value[account]

    /** The server a book streams from; null for local books and while signed out. */
    fun clientFor(book: Book): ServerClient? = book.account?.let(::client)

    /** The server whose books were looked at last, or else any that's signed in. */
    val last: String? get() = prefs.getString("last", null)?.takeIf { it in _clients.value } ?: _connections.value.firstOrNull { it.signedIn }?.account

    fun opened(account: String) = prefs.edit().putString("last", account).apply()

    private val series = ConcurrentHashMap<String, List<ServerSeries>>()
    private val namesFile = context.getSharedPreferences("series", Context.MODE_PRIVATE)
    private val _seriesNames = MutableStateFlow(namesFile.all.mapValues { it.value.toString() })

    /** The series of books in the library by the book's address, as in "Dune #1", so that it shows without the server too. */
    val seriesNames: StateFlow<Map<String, String>> = _seriesNames

    fun noteSeries(account: String, items: List<ServerItem>) = noteSeries(items.mapNotNull { i -> i.series?.let { "$account:${i.id}" to it } })

    private fun noteSeries(names: List<Pair<String, String>>) {
        val new = names.filter { (book, name) -> _seriesNames.value[book] != name }
        if (new.isEmpty()) return
        _seriesNames.update { it + new }
        namesFile.edit().apply { new.forEach { (book, name) -> putString(book, name) } }.apply()
    }

    /** The series a book from a server is in, if that's been looked up. */
    fun knownSeries(book: Book): List<ServerSeries>? = series[book.uri]

    /** Asks the server for them; empty when it can't be reached. Not on the main thread. */
    fun seriesOf(book: Book): List<ServerSeries> {
        knownSeries(book)?.let { return it }
        val item = book.remoteItem ?: return emptyList()
        val found = try { clientFor(book)?.seriesOf(item) } catch (e: ServerException) { null } ?: return emptyList()
        series[book.uri] = found
        if (found.isNotEmpty()) noteSeries(listOf(book.uri to found.joinToString(", ") { s -> s.group.name + s.number?.let { " #$it" }.orEmpty() }))
        return found
    }

    private val nextFile = context.getSharedPreferences("next", Context.MODE_PRIVATE)
    private val nextBooks = ConcurrentHashMap<Pair<String, Boolean>, ServerItem>()

    /** The next book in the series of this one, asked once. Throws [ServerException]. Not on the main thread. */
    fun nextInSeries(book: Book, includeFinished: Boolean): ServerItem? {
        nextBooks[book.uri to includeFinished]?.let { return it }
        val item = book.remoteItem ?: return null
        val client = clientFor(book) ?: return null
        val next = client.nextInSeries(item, includeFinished)
        nextFile.edit().apply { if (next == null) remove(book.uri) else putString(book.uri, "${book.account}:${next.id}") }.apply()
        if (next != null) nextBooks[book.uri to includeFinished] = next
        return next
    }

    /** The address of the next book as the server last said, for when it's away. */
    fun knownNext(book: Book): String? = nextFile.getString(book.uri, null)

    /** What to call the server a book comes from. Null for local books. */
    fun nameFor(book: Book): String? = book.server?.let { kind -> _connections.value.firstOrNull { it.account == book.account }?.name ?: kind.label }

    @Synchronized
    fun session(account: String): ServerSession? = sessions[account]

    @Synchronized
    fun all(): Map<String, ServerSession> = sessions.toMap()

    /** The servers that are signed out, by account. */
    @Synchronized
    fun hints(): Map<String, ServerHint> = runCatching {
        val all = JSONObject(prefs.getString("signed_out", null) ?: return emptyMap())
        all.keys().asSequence().associateWith { ServerHint(all.getJSONObject(it)) }
    }.getOrDefault(emptyMap())

    private fun write(hints: Map<String, ServerHint>) {
        prefs.edit().putString("signed_out", JSONObject(hints.mapValues { it.value.toJson() }).toString()).commit()
    }

    /** What a request to `url` needs, which is nothing unless it's one of the servers. May refresh a token, so not on the main thread. */
    fun headersFor(url: String): Map<String, String> = try {
        likelyFor(url).firstNotNullOfOrNull { c -> c.requestHeaders(url).takeIf { it.isNotEmpty() } } ?: emptyMap()
    } catch (e: ServerException) {
        throw IOException(e.message, e)
    }

    /** `url` as it is on the address its server is at now, which may have changed since it was looked up. */
    fun currentUrl(url: String): String {
        val clients = likelyFor(url)
        return if (clients.firstOrNull()?.let { isAt(it, url) } == true) url else clients.firstNotNullOfOrNull { c -> c.currentUrl(url).takeIf { it != url } } ?: url
    }

    /** Two servers in different homes can have the same home address. The one that's using it now comes first. */
    private fun likelyFor(url: String) = _clients.value.values.sortedByDescending { isAt(it, url) }

    private fun isAt(client: ServerClient, url: String) = url.startsWith(client.serverUrl() + "/")

    /** The phone is on another network, where a server may be at another of its addresses. Not on the main thread. */
    fun networkChanged() = _clients.value.values.map { thread { it.findAddress() } }.forEach(Thread::join)

    /**
     * Keeps a new sign-in and returns its account. The same person on the same server gets the account they
     * had, so their books play again. Anyone else gets a new one: their progress is never mixed up.
     */
    @Synchronized
    fun signedIn(session: ServerSession): String {
        val hints = hints()
        val account = accountOf(session, sessions.mapValues { ServerHint(it.value) } + hints)
            ?: newServerAccount(session.kind, (sessions.keys + hints.keys).toList(), unique())
        write(account, session)
        write(hints - account)
        activate(account, session)
        list()
        return account
    }

    /** `keep` leaves the server on the list, for signing in again. */
    @Synchronized
    fun signedOut(account: String, keep: Boolean) {
        stores.remove(account)
        val session = sessions.remove(account)
        _clients.update { it - account }
        if (keep && session != null) write(hints() + (account to ServerHint(session)))
        prefs.edit().remove(key(account)).commit()
        list()
    }

    /** Takes a server that's signed out off the list. */
    @Synchronized
    fun forget(account: String) {
        write(hints() - account)
        list()
    }

    /**
     * The library now has the books of a backup, made when these servers had these accounts. The sign-ins on
     * this phone stay, under the accounts that the books have. The app has to start again after this.
     */
    @Synchronized
    fun restored(from: Map<String, ServerHint>) {
        val before = sessions.toMap()
        val now = HashMap<String, ServerSession>()
        for ((account, s) in before) accountOf(s, from)?.let { now[it] = s } ?: run {
            now[if (account in from) newServerAccount(s.kind, (from.keys + before.keys).toList(), unique()) else account] = s
        }
        stores.clear() // Nothing is stored under the old accounts from here on.
        val edit = prefs.edit()
        before.keys.forEach { edit.remove(key(it)) }
        now.forEach { (account, s) -> edit.putString(key(account), encrypted(s)) }
        edit.commit()
        write(from - now.keys)
    }

    private fun accountOf(s: ServerSession, among: Map<String, ServerHint>) =
        among.entries.firstOrNull { (account, hint) -> serverAccountKind(account) == s.kind && hint.isOf(s) }?.key

    private fun unique() = UUID.randomUUID().toString().take(8)

    private fun activate(account: String, session: ServerSession) {
        val s = Store(account)
        stores[account] = s
        sessions[account] = session
        _clients.update { it + (account to ServerClient(account, session, s)) }
    }

    /** Works out the list again. A name says no more than it takes to tell the servers apart. */
    private fun list() {
        val all = sessions.mapValues { ServerHint(it.value) } + hints()
        fun kind(account: String) = serverAccountKind(account)
        fun host(hint: ServerHint) = hint.addresses.firstOrNull()?.let { Uri.parse(it).host ?: it }.orEmpty()
        fun port(hint: ServerHint) = hint.addresses.firstOrNull()?.let { Uri.parse(it).port }?.takeIf { it > 0 }?.let { ":$it" }.orEmpty()
        _connections.value = all.mapNotNull { (account, hint) ->
            val kind = kind(account) ?: return@mapNotNull null
            val alike = all.filterKeys { kind(it) == kind }.values
            // The first of these that no other server of its kind has. Servers on one computer differ only in the port.
            val ways = listOf<(ServerHint) -> String>(::host, { host(it) + port(it) }, { "${it.username}, ${host(it)}" }, { "${it.username}, ${host(it)}${port(it)}" })
            val way = ways.firstOrNull { way -> alike.count { way(it) == way(hint) } == 1 } ?: ways.last()
            val name = if (alike.size == 1) kind.label else "${kind.label} (${way(hint)})"
            Connection(account, kind, name, hint.addresses.firstOrNull().orEmpty(), hint.username, account in sessions)
        }.sortedWith(compareBy({ it.kind }, { it.name }))
    }

    /** Takes new tokens from the client it was made for, and only while that client is the current one. */
    private inner class Store(private val account: String) : ServerSessionStore {
        override fun save(session: ServerSession) = synchronized(this@ServerAccounts) {
            if (stores[account] === this) {
                sessions[account] = session
                write(account, session)
                list()
            }
        }
    }

    private fun key(account: String) = if (account == FIRST) "session" else "session_$account"

    private fun write(account: String, s: ServerSession) {
        // commit: the server has already retired the old refresh token.
        prefs.edit().putString(key(account), encrypted(s)).commit()
    }

    private fun encrypted(s: ServerSession): String {
        val json = JSONObject()
            .put("server", s.serverUrl).put("addresses", JSONArray(s.addresses)).put("serverId", s.serverId)
            .put("userId", s.userId).put("username", s.username)
            .put("access", s.accessToken).put("refresh", s.refreshToken).put("device", s.deviceId)
            .put("headers", JSONArray(s.headers.map { JSONArray(listOf(it.name, it.value)) }))
        return Secrets.encrypt(json.toString())
    }

    /** Null when signed out, or when the key is gone (a backup restored on another phone). */
    private fun load(account: String): ServerSession? = runCatching {
        val j = JSONObject(Secrets.decrypt(prefs.getString(key(account), null) ?: return null))
        fun optional(name: String) = if (j.has(name)) j.getString(name) else null
        val server = j.getString("server")
        // Until version 4 "others" had Plex's addresses besides the one in use.
        val addresses = j.optJSONArray("addresses") ?: JSONArray().put(server).also { all ->
            j.optJSONArray("others")?.let { o -> repeat(o.length()) { all.put(o.getString(it)) } }
        }
        val headers = j.optJSONArray("headers") ?: JSONArray()
        ServerSession(
            kind = serverAccountKind(account) ?: return null,
            serverUrl = server,
            addresses = List(addresses.length(), addresses::getString),
            serverId = optional("serverId"),
            userId = j.getString("userId"),
            username = j.getString("username"),
            accessToken = j.getString("access"),
            refreshToken = optional("refresh"),
            headers = List(headers.length()) { i -> headers.getJSONArray(i).let { ServerHeader(it.getString(0), it.getString(1)) } },
            deviceId = optional("device") ?: deviceId,
        )
    }.getOrNull()

    private companion object {
        /** The account of the first Audiobookshelf server. Its sign-in is kept under the oldest name. */
        const val FIRST = "abs"
    }
}
