package app.talewind

import android.app.ActivityManager
import android.app.ApplicationExitInfo
import android.content.Context
import android.os.Build
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun BugReportScreen(onBack: () -> Unit) {
    val context = LocalContext.current
    var words by rememberSaveable { mutableStateOf("") }
    var withLog by rememberSaveable { mutableStateOf(true) }
    var showAll by rememberSaveable { mutableStateOf(false) }
    val report by produceState<String?>(null, withLog) {
        value = null
        value = BugReport(context.talewind).collect(withLog)
    }
    val public = BugReport.REPO.isNotEmpty()
    var explain by remember { mutableStateOf(false) }
    BackHandler(onBack = onBack)
    Scaffold(
        topBar = {
            TopAppBar(title = { Text("Report a problem") }, navigationIcon = { IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Back") } })
        },
    ) { pad ->
        LazyColumn(Modifier.padding(pad).consumeWindowInsets(pad).imePadding().fillMaxSize(), contentPadding = PaddingValues(bottom = 24.dp)) {
            item {
                OutlinedTextField(
                    words, { words = it },
                    Modifier.fillMaxWidth().padding(16.dp),
                    label = { Text("What happened?") },
                    supportingText = { Text("What were you doing, and what did you expect instead?") },
                    minLines = 4,
                )
                ListItem(
                    modifier = Modifier.toggleable(withLog, role = Role.Switch, onValueChange = { withLog = it }),
                    headlineContent = { Text("Include the app's log") },
                    supportingContent = { Text("What Talewind did lately. It often shows the cause.") },
                    trailingContent = { Switch(withLog, onCheckedChange = null) },
                )
                Text(
                    "The report also says which phone and version you have, how your downloads and syncing are doing, and why the app last closed. " +
                        "Talewind takes out sign-ins, server addresses, e-mail addresses, and the names of your books. " +
                        "Look it over before you send it, in case something slipped through." +
                        if (public) "\n\nReports go to GitHub, where anyone can read them. You need a free GitHub account." else "",
                    Modifier.padding(16.dp),
                    style = MaterialTheme.typography.bodyMedium,
                )
                Row(Modifier.padding(horizontal = 16.dp), horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
                    Button(onClick = { if (public) explain = true else report?.let { BugReport.share(context, words.trim(), it) } }, enabled = report != null) {
                        Text(if (public) "Continue" else "Send")
                    }
                    TextButton(onClick = { showAll = !showAll }) { Text(if (showAll) "Hide the report" else "See the report") }
                    if (report == null) CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
                }
                Spacer(Modifier.height(12.dp))
            }
            if (showAll) {
                items(report?.lines().orEmpty()) {
                    Text(it, Modifier.padding(horizontal = 16.dp), style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace)
                }
            }
        }
    }
    if (explain) {
        AlertDialog(
            onDismissRequest = { explain = false },
            title = { Text("Finish on GitHub") },
            text = { Text("Talewind copies the report and opens GitHub with your words filled in. Paste the report below them, then submit. It will be public.") },
            confirmButton = { TextButton(onClick = { explain = false; report?.let { BugReport.openIssue(context, words.trim(), it) } }) { Text("Copy and open GitHub") } },
            dismissButton = { TextButton(onClick = { explain = false }) { Text("Cancel") } },
        )
    }
}

/** After a crash or a freeze that ended the app, asks once whether to report it. */
@Composable
fun OfferCrashReport(onReport: () -> Unit) {
    val context = LocalContext.current
    var show by rememberSaveable { mutableStateOf(false) }
    LaunchedEffect(Unit) { if (withContext(Dispatchers.IO) { crashedSinceAsked(context) }) show = true }
    if (!show) return
    AlertDialog(
        onDismissRequest = { show = false },
        title = { Text("Talewind stopped working last time") },
        text = { Text("Sorry about that. A report helps to fix it. You can read it before you send it.") },
        confirmButton = { TextButton(onClick = { show = false; onReport() }) { Text("Report it") } },
        dismissButton = { TextButton(onClick = { show = false }) { Text("Not now") } },
    )
}

private fun crashedSinceAsked(context: Context): Boolean {
    val prefs = context.getSharedPreferences("reports", Context.MODE_PRIVATE)
    val asked = prefs.getLong("asked", 0)
    var last = AppLog.lastCrashAt()
    if (Build.VERSION.SDK_INT >= 30) {
        val bad = setOf(ApplicationExitInfo.REASON_ANR, ApplicationExitInfo.REASON_CRASH, ApplicationExitInfo.REASON_CRASH_NATIVE)
        val exits = context.getSystemService(ActivityManager::class.java).getHistoricalProcessExitReasons(null, 0, 8)
        last = maxOf(last, exits.filter { it.reason in bad }.maxOfOrNull { it.timestamp } ?: 0)
    }
    if (last <= asked) return false
    prefs.edit().putLong("asked", System.currentTimeMillis()).apply()
    return true
}
