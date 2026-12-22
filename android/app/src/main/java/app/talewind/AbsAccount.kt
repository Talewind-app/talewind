package app.talewind

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.json.JSONObject
import uniffi.talewind_core.AbsClient
import uniffi.talewind_core.AbsSession
import uniffi.talewind_core.AbsSessionStore
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** The signed-in Audiobookshelf account, kept encrypted with a key that never leaves the Android Keystore. */
class AbsAccount(context: Context) {
    private val prefs = context.getSharedPreferences("audiobookshelf", Context.MODE_PRIVATE)
    private val _client = MutableStateFlow<AbsClient?>(null)

    /** The one client for the whole app: refresh tokens change on use, so two copies would sign each other out. */
    val client: StateFlow<AbsClient?> = _client

    @Volatile
    var session: AbsSession? = null
        private set
    private var store: Store? = null

    init { load()?.let(::activate) }

    @Synchronized
    fun signedIn(session: AbsSession) {
        write(session)
        activate(session)
    }

    @Synchronized
    fun signedOut() {
        store = null
        session = null
        _client.value = null
        prefs.edit().clear().apply()
    }

    private fun activate(session: AbsSession) {
        val s = Store()
        store = s
        this.session = session
        _client.value = AbsClient(session, s)
    }

    /** Takes new tokens from the client it was made for, and only while that client is the current one. */
    private inner class Store : AbsSessionStore {
        override fun save(session: AbsSession) = synchronized(this@AbsAccount) {
            if (store === this) {
                this@AbsAccount.session = session
                write(session)
            }
        }
    }

    private fun write(s: AbsSession) {
        val json = JSONObject()
            .put("server", s.serverUrl).put("userId", s.userId).put("username", s.username)
            .put("access", s.accessToken).put("refresh", s.refreshToken)
        val cipher = Cipher.getInstance(TRANSFORM).apply { init(Cipher.ENCRYPT_MODE, key()) }
        val bytes = cipher.iv + cipher.doFinal(json.toString().toByteArray())
        // commit: the server has already retired the old refresh token.
        prefs.edit().putString("session", Base64.encodeToString(bytes, Base64.NO_WRAP)).commit()
    }

    /** Null when signed out, or when the key is gone (a backup restored on another phone). */
    private fun load(): AbsSession? = runCatching {
        val bytes = Base64.decode(prefs.getString("session", null) ?: return null, Base64.NO_WRAP)
        val cipher = Cipher.getInstance(TRANSFORM).apply {
            init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, bytes, 0, IV_BYTES))
        }
        val j = JSONObject(String(cipher.doFinal(bytes, IV_BYTES, bytes.size - IV_BYTES)))
        AbsSession(
            serverUrl = j.getString("server"),
            userId = j.getString("userId"),
            username = j.getString("username"),
            accessToken = j.getString("access"),
            refreshToken = if (j.has("refresh")) j.getString("refresh") else null,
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
