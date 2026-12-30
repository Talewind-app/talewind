package app.talewind

import android.net.Uri
import android.os.Build
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import uniffi.talewind_core.BookLibrary

/**
 * What the app shows instead of everything else when the library couldn't be opened ([TalewindApp.libraryProblem]).
 * Nothing that needs the library runs then, so nothing is cleaned up as if the library were empty.
 */
object LibraryTrouble {
    private const val MB = 1024 * 1024
    private const val LOG_CHARS = 40_000

    /** What to send, with private details taken out as far as that goes without the library's own names. */
    suspend fun report(app: TalewindApp, problem: String): String = withContext(Dispatchers.IO) {
        val files = app.getDatabasePath("library.db").let { db -> db.parentFile?.listFiles().orEmpty().filter { it.name.startsWith(db.name) } }
        val start = """
            == App and phone ==
            Talewind ${AppLog.build()}
            ${Build.MANUFACTURER} ${Build.MODEL}, Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})
            Free space: ${app.filesDir.usableSpace / MB} MB

            == The library couldn't be opened ==
        """.trimIndent() + "\n$problem\n" + files.sortedBy { it.name }.joinToString("\n") { "${it.name}: ${it.length()} bytes" }
        val secrets = runCatching {
            app.servers.all().values.flatMap { s ->
                (s.addresses + s.serverUrl).mapNotNull { Uri.parse(it).host } + s.username + s.userId + s.accessToken + listOfNotNull(s.serverId, s.refreshToken) + s.headers.map { it.value }
            }
        }.getOrDefault(emptyList())
        // A library in memory knows the rules, though not the names of the books. The log has books by number only.
        val log = runCatching { BookLibrary.open(":memory:").scrub(AppLog.read().takeLast(LOG_CHARS).substringAfter('\n'), secrets) }.getOrNull()
        start + if (log == null) "" else "\n\n== Talewind's log ==\n$log"
    }
}

@Composable
fun LibraryTroubleScreen(problem: String) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val report by produceState<String?>(null) { value = LibraryTrouble.report(context.talewind, problem) }
    var showAll by rememberSaveable { mutableStateOf(false) }
    var sending by remember { mutableStateOf(false) }
    var sent by remember { mutableStateOf<Sent?>(null) }
    val direct = BugReport.REPO.isNotEmpty() && BugReport.SERVICE.isNotEmpty()
    val words = "Talewind couldn't open its library when it started."
    Scaffold { pad ->
        LazyColumn(Modifier.padding(pad).fillMaxSize(), contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            item {
                Text("Talewind couldn't open your library", style = MaterialTheme.typography.headlineSmall, modifier = Modifier.semantics { heading() })
            }
            item {
                Text(
                    "This usually means the phone has run out of space. Free some space, then close Talewind and open it again.\n\n" +
                        "Nothing has been deleted: your books, places and downloads are as they were.\n\n" +
                        "If it keeps happening, please send a report. " +
                        if (direct) "It goes to a public page on GitHub, where anyone can read it. You don't need an account." else "You choose where it goes.",
                )
            }
            item {
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
                    Button(
                        enabled = report != null && !sending && sent !is Sent.Done,
                        onClick = {
                            val text = report ?: return@Button
                            if (!direct) return@Button BugReport.share(context, words, text)
                            sending = true
                            scope.launch {
                                sent = BugReport.send(words, text)
                                sending = false
                            }
                        },
                    ) { Text("Send a report") }
                    TextButton(onClick = { showAll = !showAll }) { Text(if (showAll) "Hide the report" else "See the report") }
                    if (sending || report == null) CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
                }
            }
            when (val result = sent) {
                is Sent.Done -> item { Text("Thank you! Your report is in.") }
                is Sent.Failed -> item { Text("It wasn't sent. ${result.why}") }
                null -> {}
            }
            if (showAll) {
                items(report?.lines().orEmpty()) { Text(it, style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace) }
            }
        }
    }
}
