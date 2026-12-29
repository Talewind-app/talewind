package app.talewind

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.provider.DocumentsContract
import android.util.Base64
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import org.json.JSONObject
import uniffi.talewind_core.CloudClient
import uniffi.talewind_core.CloudException
import uniffi.talewind_core.CloudKind
import uniffi.talewind_core.CloudSession
import uniffi.talewind_core.CloudSessionStore
import uniffi.talewind_core.cloudFinishSignIn
import uniffi.talewind_core.cloudKindOfRedirect
import uniffi.talewind_core.cloudSignInUrl
import uniffi.talewind_core.isBrowserSignIn
import java.security.SecureRandom

val CloudKind.label: String
    get() = when (this) {
        CloudKind.DROPBOX -> "Dropbox"
        CloudKind.ONE_DRIVE -> "OneDrive"
    }

/** Talewind's registration with the service; empty if this build has none. */
private val CloudKind.clientId: String
    get() = when (this) {
        CloudKind.DROPBOX -> BuildConfig.DROPBOX_APP_KEY
        CloudKind.ONE_DRIVE -> BuildConfig.ONEDRIVE_CLIENT_ID
    }

/**
 * Accounts that Talewind signed in to itself, one per service, because the service's own app doesn't
 * share its folders. [CloudProvider] puts them in Android's folder picker, so from there on they work
 * like any other cloud app.
 */
class CloudAccounts(private val app: TalewindApp) {
    private val prefs = app.getSharedPreferences("clouds", Context.MODE_PRIVATE)
    private val clients = HashMap<CloudKind, CloudClient>()
    private val stores = HashMap<CloudKind, Store>()
    private val _accounts = MutableStateFlow<Map<CloudKind, String>>(emptyMap())

    /** The signed-in accounts' e-mail addresses, which can be empty. */
    val accounts: StateFlow<Map<CloudKind, String>> = _accounts

    /** The services this build can sign in to. */
    val offered = CloudKind.entries.filter { it.clientId.isNotEmpty() }

    /** Set when a sign-in has just worked, for the screen to go on with. */
    val justSignedIn = MutableStateFlow<CloudKind?>(null)

    /** Something to tell the person, shown once. */
    val message = MutableStateFlow<String?>(null)

    init { CloudKind.entries.forEach { kind -> load(kind)?.let(::activate) } }

    @Synchronized
    fun client(kind: CloudKind): CloudClient? = clients[kind]

    /** Opens the service's own sign-in page in the browser. Talewind never sees the password. */
    fun startSignIn(context: Context, kind: CloudKind) {
        val verifier = random()
        val state = random()
        // Android may close the app while the browser is open.
        prefs.edit().putString(VERIFIER, verifier).putString(STATE, state).apply()
        try {
            context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(cloudSignInUrl(kind, kind.clientId, verifier, state))))
        } catch (e: ActivityNotFoundException) {
            message.value = "You need a browser to sign in."
        }
    }

    /** Takes the address the browser came back with. */
    fun finishSignIn(url: String) {
        val kind = cloudKindOfRedirect(url) ?: return
        val verifier = prefs.getString(VERIFIER, null) ?: return
        val state = prefs.getString(STATE, null) ?: return
        app.backgroundScope.launch {
            try {
                val session = cloudFinishSignIn(kind, kind.clientId, url, verifier, state)
                prefs.edit().remove(VERIFIER).remove(STATE).apply()
                synchronized(this@CloudAccounts) {
                    write(session)
                    activate(session)
                }
                rootsChanged()
                justSignedIn.value = kind
                app.linked.check(asked = false)
            } catch (e: CloudException) {
                message.value = e.message
            }
        }
    }

    fun signOut(kind: CloudKind) {
        val client = synchronized(this) {
            prefs.edit().remove(kind.name).apply()
            _accounts.update { it - kind }
            stores.remove(kind)
            clients.remove(kind)
        } ?: return
        rootsChanged()
        app.backgroundScope.launch { runCatching { client.signOut() } }
    }

    /** The folder picker keeps its list of drives until it's told. */
    private fun rootsChanged() = app.contentResolver.notifyChange(DocumentsContract.buildRootsUri(CloudProvider.AUTHORITY), null)

    @Synchronized
    private fun activate(session: CloudSession) {
        val store = Store()
        stores[session.kind] = store
        clients[session.kind] = CloudClient(session, store)
        _accounts.update { it + (session.kind to session.account) }
    }

    /** Takes new tokens, unless the person signed out or in again meanwhile. */
    private inner class Store : CloudSessionStore {
        override fun save(session: CloudSession) = synchronized(this@CloudAccounts) {
            // Not told by the refresh token: Microsoft sends a new one each time.
            if (stores[session.kind] === this) write(session)
        }
    }

    private fun write(s: CloudSession) {
        val json = JSONObject()
            .put("client", s.clientId).put("api", s.api).put("account", s.account)
            .put("access", s.accessToken).put("refresh", s.refreshToken).put("expires", s.expiresAt)
        prefs.edit().putString(s.kind.name, Secrets.encrypt(json.toString())).apply()
    }

    private fun load(kind: CloudKind): CloudSession? = runCatching {
        val j = JSONObject(Secrets.decrypt(prefs.getString(kind.name, null) ?: return null))
        CloudSession(
            kind = kind,
            clientId = j.getString("client"),
            api = j.getString("api"),
            account = j.getString("account"),
            accessToken = j.getString("access"),
            refreshToken = if (j.has("refresh")) j.getString("refresh") else null,
            expiresAt = if (j.has("expires")) j.getLong("expires") else null,
        )
    }.getOrNull()

    private fun random(): String {
        val bytes = ByteArray(32).also(SecureRandom()::nextBytes)
        return Base64.encodeToString(bytes, Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING)
    }

    private companion object {
        const val VERIFIER = "verifier"
        const val STATE = "state"
    }
}

/** Where the browser lands after a sign-in. Shows nothing, and brings Talewind back to the front. */
class CloudSignInActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        intent.dataString?.let { if (isBrowserSignIn(it)) talewind.servers.browserCameBack.value = it else talewind.clouds.finishSignIn(it) }
        packageManager.getLaunchIntentForPackage(packageName)?.let(::startActivity)
        finish()
    }
}
