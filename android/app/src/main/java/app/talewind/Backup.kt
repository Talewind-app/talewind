package app.talewind

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.text.format.DateUtils
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ListItem
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import uniffi.talewind_core.BackupException
import uniffi.talewind_core.BackupInfo
import uniffi.talewind_core.Book
import uniffi.talewind_core.ServerHeader
import uniffi.talewind_core.ServerKind
import uniffi.talewind_core.readBackup
import java.io.File
import java.io.IOException
import java.time.LocalDate
import kotlin.system.exitProcess

/** What a backup says about a server: enough to fill in the sign-in form, and nothing that opens the server. */
class ServerHint(val addresses: List<String>, val username: String, val userId: String, val serverId: String?, val headerNames: List<String>) {
    val headers get() = headerNames.map { ServerHeader(it, "") }
}

/** Saves the library, the settings and the servers' addresses to a file the person keeps where they like, and puts them back. */
class Backups(private val app: TalewindApp) {
    private val prefs = app.getSharedPreferences("backup", Context.MODE_PRIVATE)
    private val folder get() = File(app.cacheDir, "backup")

    /** What's going on, or null. */
    private val _busy = MutableStateFlow<String?>(null)
    val busy: StateFlow<String?> = _busy

    /** A backup that was picked and waits for the person's yes. */
    private val _picked = MutableStateFlow<BackupInfo?>(null)
    val picked: StateFlow<BackupInfo?> = _picked

    /** Something to tell the person, shown once. After a restore the app starts again, so that one is kept until then. */
    val message = MutableStateFlow(prefs.getString("message", null)).also { if (it.value != null) prefs.edit().remove("message").apply() }

    fun save(to: Uri) = work("Saving…") {
        val file = File(folder, "new.zip")
        app.library.saveBackup(file.path, settings().toString(), System.currentTimeMillis() / 1000)
        // Without the t, a shorter file could keep the end of the one it replaces.
        (app.contentResolver.openOutputStream(to, "wt") ?: throw IOException("nothing to write to")).use { out -> file.inputStream().use { it.copyTo(out) } }
        message.value = "Backup saved."
    }

    fun pick(from: Uri) = work("Reading the backup…") {
        val file = File(folder, "picked.zip")
        (app.contentResolver.openInputStream(from) ?: throw IOException("nothing to read")).use { input -> file.outputStream().use { input.copyTo(it) } }
        _picked.value = readBackup(file.path)
    }

    fun cancel() {
        _picked.value = null
        folder.deleteRecursively()
    }

    fun restore() {
        val info = _picked.value ?: return
        _picked.value = null
        work("Restoring…") {
            val all = parse(info.settings)
            // First, as nothing has changed yet if they turn out to be broken.
            val settings = all.optJSONObject("settings")
            if (settings != null) {
                write("restoring", settings)
                try { Settings(app, "restoring") } finally { app.deleteSharedPreferences("restoring") }
            }
            // The player writes down where it was when it lets go of a book.
            withContext(Dispatchers.Main) { app.playing?.invoke()?.bookId?.let { app.unloadBook?.invoke(it) } }
            val gone = app.library.restoreBackup(File(folder, "picked.zip").path)
            for (id in gone) {
                Covers.delete(app, id)
                app.downloads.forget(id)
                app.downloads.dir(id).deleteRecursively()
            }
            // Copies, by numbers that can belong to other files now.
            for (copies in listOf("pdfs", "ebooks")) File(app.noBackupFilesDir, copies).deleteRecursively()
            val missing = app.library.books().filterNot(::canOpen).map { it.id }
            app.library.awaitFiles(missing)
            if (settings != null) write("settings", settings)
            val hints = all.optJSONObject("servers") ?: JSONObject()
            for (kind in ServerKind.entries) {
                val now = app.servers.session(kind) ?: continue
                val then = hints.optJSONObject(kind.name)?.let(::hintOf) ?: continue
                if (now.userId != then.userId || now.serverId != then.serverId) app.library.clearPendingSync(kind)
                hints.remove(kind.name)
            }
            val said = "Your backup is restored." + when {
                missing.isEmpty() -> ""
                missing.size == 1 -> " One book needs its file: add it or its folder again, and it goes on from your place."
                else -> " ${missing.size} books need their files: add them or their folder again, and they go on from your place."
            }
            prefs.edit().putString("servers", hints.toString()).putString("message", said).commit()
            folder.deleteRecursively()
            startAgain()
        }
    }

    /** Null once the person has signed in to that server again. */
    fun hint(kind: ServerKind): ServerHint? = runCatching { hintOf(JSONObject(prefs.getString("servers", null) ?: return null).getJSONObject(kind.name)) }.getOrNull()

    fun forgetHint(kind: ServerKind) {
        val all = JSONObject(prefs.getString("servers", null) ?: return)
        all.remove(kind.name)
        prefs.edit().putString("servers", all.toString()).apply()
    }

    private fun work(what: String, block: suspend () -> Unit) {
        if (!_busy.compareAndSet(null, what)) return
        app.backgroundScope.launch {
            try {
                folder.mkdirs()
                block()
            } catch (e: BackupException) {
                AppLog.w("A backup didn't work: ${e.javaClass.simpleName}")
                message.value = when (e) {
                    is BackupException.NotABackup -> "That file isn't a Talewind backup."
                    is BackupException.Damaged -> "That backup is damaged, so nothing was changed."
                    is BackupException.TooNew -> "That backup was made by a newer Talewind. Update the app first."
                    is BackupException.Failed -> "That didn't work. Check that your phone has space left."
                }
            } catch (e: Exception) {
                // The place it's kept in is another app, so anything can go wrong there.
                AppLog.w("A backup didn't work: ${e.javaClass.simpleName}")
                message.value = "Talewind couldn't use that file. Try again, or pick another place."
            } finally {
                if (_picked.value == null) folder.deleteRecursively()
                _busy.value = null
            }
        }
    }

    /** Everything open still shows the old library, and so does the player. */
    private fun startAgain() {
        val open = app.packageManager.getLaunchIntentForPackage(app.packageName)
        if (open != null) app.startActivity(open.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK))
        exitProcess(0)
    }

    private fun canOpen(book: Book): Boolean {
        if (book.server != null) return true
        return app.library.files(book.id).map { it.uri }.ifEmpty { listOf(book.uri) }.all { text ->
            val uri = Uri.parse(text)
            when {
                uri.scheme == "file" -> uri.path?.let { File(it).exists() } == true
                // Any phone finds these at the same address, once it's signed in.
                uri.authority == CloudProvider.AUTHORITY -> CloudDoc.of(uri)?.let { app.clouds.client(it.kind) } != null
                else -> app.checkUriPermission(uri, android.os.Process.myPid(), android.os.Process.myUid(), Intent.FLAG_GRANT_READ_URI_PERMISSION) == PackageManager.PERMISSION_GRANTED
            }
        }
    }

    private fun settings(): JSONObject {
        val all = JSONObject()
        for ((key, value) in app.getSharedPreferences("settings", Context.MODE_PRIVATE).all) {
            when (value) {
                is Boolean -> all.put(key, JSONArray().put("b").put(value))
                is Int -> all.put(key, JSONArray().put("i").put(value))
                is Float -> all.put(key, JSONArray().put("f").put(value.toDouble()))
                is String -> all.put(key, JSONArray().put("s").put(value))
            }
        }
        val servers = JSONObject()
        for (kind in ServerKind.entries) {
            val s = app.servers.session(kind)
            val hint = if (s == null) hint(kind) else ServerHint(s.addresses.ifEmpty { listOf(s.serverUrl) }, s.username, s.userId, s.serverId, s.headers.map { it.name })
            if (hint != null) servers.put(
                kind.name,
                JSONObject()
                    // An address can have a password in it too.
                    .put("addresses", JSONArray(hint.addresses.map { it.replace(Regex("//[^/]*@"), "//") }))
                    .put("username", hint.username).put("userId", hint.userId).put("serverId", hint.serverId)
                    .put("headers", JSONArray(hint.headerNames)),
            )
        }
        return JSONObject().put("settings", all).put("servers", servers)
    }

    private fun parse(text: String) = try { JSONObject(text) } catch (e: org.json.JSONException) { throw BackupException.Damaged() }

    private fun write(name: String, all: JSONObject) {
        val edit = app.getSharedPreferences(name, Context.MODE_PRIVATE).edit().clear()
        for (key in all.keys()) {
            val (type, value) = all.getJSONArray(key).let { it.getString(0) to it }
            when (type) {
                "b" -> edit.putBoolean(key, value.getBoolean(1))
                "i" -> edit.putInt(key, value.getInt(1))
                "f" -> edit.putFloat(key, value.getDouble(1).toFloat())
                "s" -> edit.putString(key, value.getString(1))
            }
        }
        edit.commit()
    }

    private fun hintOf(j: JSONObject): ServerHint {
        fun list(name: String) = j.optJSONArray(name)?.let { a -> List(a.length(), a::getString) }.orEmpty()
        return ServerHint(list("addresses"), j.optString("username"), j.optString("userId"), if (j.has("serverId")) j.getString("serverId") else null, list("headers"))
    }
}

@Composable
fun BackupSettings() {
    val backups = LocalContext.current.talewind.backups
    val busy by backups.busy.collectAsState()
    val picked by backups.picked.collectAsState()
    val save = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/zip")) { it?.let(backups::save) }
    val open = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { it?.let(backups::pick) }
    ListItem(
        modifier = Modifier.clickable(enabled = busy == null) { save.launch("Talewind backup ${LocalDate.now()}.zip") },
        headlineContent = { Text("Save a backup") },
        supportingContent = {
            Text(
                busy ?: ("Your library, places, bookmarks, podcasts and settings in one file, on this phone or in an app like Google Drive. " +
                    "It has no audio, and no passwords for your servers. A paid podcast's address works like a password, so keep the file to yourself."),
            )
        },
    )
    ListItem(
        // Some places call a zip file something else.
        modifier = Modifier.clickable(enabled = busy == null) { open.launch(arrayOf("application/zip", "application/x-zip-compressed", "application/octet-stream")) },
        headlineContent = { Text("Restore a backup") },
        supportingContent = { Text("Puts everything back, here or on a new phone.") },
    )
    picked?.let { info ->
        val day = DateUtils.formatDateTime(LocalContext.current, info.madeAt * 1000, DateUtils.FORMAT_SHOW_DATE or DateUtils.FORMAT_SHOW_YEAR or DateUtils.FORMAT_SHOW_TIME)
        fun some(n: UInt, one: String, more: String) = "$n ${if (n == 1u) one else more}"
        AlertDialog(
            onDismissRequest = backups::cancel,
            title = { Text("Restore this backup?") },
            text = {
                Text(
                    "It's from $day, with ${some(info.books, "book", "books")}, ${some(info.bookmarks, "bookmark", "bookmarks")} and ${some(info.podcasts, "podcast", "podcasts")}.\n\n" +
                        "It replaces the library and settings that are in Talewind now. Your audio files stay where they are. Talewind starts again when it's done.",
                )
            },
            confirmButton = { TextButton(onClick = backups::restore) { Text("Restore") } },
            dismissButton = { TextButton(onClick = backups::cancel) { Text("Cancel") } },
        )
    }
}
