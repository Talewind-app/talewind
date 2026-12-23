package app.talewind

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import org.json.JSONArray
import org.json.JSONObject
import uniffi.talewind_core.Book
import uniffi.talewind_core.ServerClient
import uniffi.talewind_core.ServerException
import uniffi.talewind_core.ServerHeader
import uniffi.talewind_core.ServerKind
import uniffi.talewind_core.ServerSession
import uniffi.talewind_core.ServerSessionStore
import java.io.IOException
import java.security.KeyStore
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

val ServerKind.label: String
    get() = when (this) {
        ServerKind.AUDIOBOOKSHELF -> "Audiobookshelf"
        ServerKind.JELLYFIN -> "Jellyfin"
        ServerKind.PLEX -> "Plex"
    }

/** The signed-in servers, one of each kind, kept encrypted with a key that never leaves the Android Keystore. */
class ServerAccounts(context: Context) {
    // Named for the first kind there was, whose saved sign-in is still read from here.
    private val prefs = context.getSharedPreferences("audiobookshelf", Context.MODE_PRIVATE)
    private val sessions = HashMap<ServerKind, ServerSession>()
    private val stores = HashMap<ServerKind, Store>()
    private val _clients = MutableStateFlow<Map<ServerKind, ServerClient>>(emptyMap())

    /** One client per server for the whole app: refresh tokens change on use, so two copies would sign each other out. */
    val clients: StateFlow<Map<ServerKind, ServerClient>> = _clients

    /** Tells servers this installation from others. It says nothing about the phone. */
    val deviceId: String by lazy {
        prefs.getString("device", null) ?: UUID.randomUUID().toString().also { prefs.edit().putString("device", it).apply() }
    }

    init { ServerKind.entries.forEach { kind -> load(kind)?.let(::activate) } }

    fun client(kind: ServerKind): ServerClient? = _clients.value[kind]

    /** The server a book streams from; null for local books and while signed out. */
    fun clientFor(book: Book): ServerClient? = book.server?.let(::client)

    @Synchronized
    fun session(kind: ServerKind): ServerSession? = sessions[kind]

    /** What a request to `url` needs, which is nothing unless it's one of the servers. May refresh a token, so not on the main thread. */
    fun headersFor(url: String): Map<String, String> = try {
        _clients.value.values.firstNotNullOfOrNull { c -> c.requestHeaders(url).takeIf { it.isNotEmpty() } } ?: emptyMap()
    } catch (e: ServerException) {
        throw IOException(e.message, e)
    }

    @Synchronized
    fun signedIn(session: ServerSession) {
        write(session)
        activate(session)
    }

    @Synchronized
    fun signedOut(kind: ServerKind) {
        stores.remove(kind)
        sessions.remove(kind)
        _clients.update { it - kind }
        prefs.edit().remove(key(kind)).apply()
    }

    private fun activate(session: ServerSession) {
        val s = Store()
        stores[session.kind] = s
        sessions[session.kind] = session
        _clients.update { it + (session.kind to ServerClient(session, s)) }
    }

    /** Takes new tokens from the client it was made for, and only while that client is the current one. */
    private inner class Store : ServerSessionStore {
        override fun save(session: ServerSession) = synchronized(this@ServerAccounts) {
            if (stores[session.kind] === this) {
                sessions[session.kind] = session
                write(session)
            }
        }
    }

    private fun key(kind: ServerKind) = if (kind == ServerKind.AUDIOBOOKSHELF) "session" else "session_${kind.name.lowercase()}"

    private fun write(s: ServerSession) {
        val json = JSONObject()
            .put("server", s.serverUrl).put("others", JSONArray(s.otherUrls)).put("serverId", s.serverId)
            .put("userId", s.userId).put("username", s.username)
            .put("access", s.accessToken).put("refresh", s.refreshToken).put("device", s.deviceId)
            .put("headers", JSONArray(s.headers.map { JSONArray(listOf(it.name, it.value)) }))
        val cipher = Cipher.getInstance(TRANSFORM).apply { init(Cipher.ENCRYPT_MODE, key()) }
        val bytes = cipher.iv + cipher.doFinal(json.toString().toByteArray())
        // commit: the server has already retired the old refresh token.
        prefs.edit().putString(key(s.kind), Base64.encodeToString(bytes, Base64.NO_WRAP)).commit()
    }

    /** Null when signed out, or when the key is gone (a backup restored on another phone). */
    private fun load(kind: ServerKind): ServerSession? = runCatching {
        val bytes = Base64.decode(prefs.getString(key(kind), null) ?: return null, Base64.NO_WRAP)
        val cipher = Cipher.getInstance(TRANSFORM).apply {
            init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, bytes, 0, IV_BYTES))
        }
        val j = JSONObject(String(cipher.doFinal(bytes, IV_BYTES, bytes.size - IV_BYTES)))
        fun optional(name: String) = if (j.has(name)) j.getString(name) else null
        val others = j.optJSONArray("others") ?: JSONArray()
        val headers = j.optJSONArray("headers") ?: JSONArray()
        ServerSession(
            kind = kind,
            serverUrl = j.getString("server"),
            otherUrls = List(others.length(), others::getString),
            serverId = optional("serverId"),
            userId = j.getString("userId"),
            username = j.getString("username"),
            accessToken = j.getString("access"),
            refreshToken = optional("refresh"),
            headers = List(headers.length()) { i -> headers.getJSONArray(i).let { ServerHeader(it.getString(0), it.getString(1)) } },
            deviceId = optional("device") ?: deviceId,
        )
    }.getOrNull()

    private fun key(): SecretKey {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (ks.getKey(KEY_ALIAS, null) as? SecretKey)?.let { return it }
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").run {
            init(
                KeyGenParameterSpec.Builder(KEY_ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .build(),
            )
            generateKey()
        }
    }

    private companion object {
        const val KEY_ALIAS = "audiobookshelf_session"
        const val TRANSFORM = "AES/GCM/NoPadding"
        const val IV_BYTES = 12
    }
}
