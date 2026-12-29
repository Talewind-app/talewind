package app.talewind

import android.app.ActivityManager
import android.app.ApplicationExitInfo
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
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
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun BugReportScreen(onBack: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var words by rememberSaveable { mutableStateOf("") }
    var isIdea by rememberSaveable { mutableStateOf(false) }
    var withLog by rememberSaveable { mutableStateOf(true) }
    var showAll by rememberSaveable { mutableStateOf(false) }
    val collected by produceState<String?>(null, withLog) {
        value = null
        value = BugReport(context.talewind).collect(withLog)
    }
    // An idea needs no report, so none goes with it.
    val report = collected.takeUnless { isIdea }
    val public = BugReport.REPO.isNotEmpty()
    val direct = public && BugReport.SERVICE.isNotEmpty()
    var explain by remember { mutableStateOf(false) }
    var sending by remember { mutableStateOf(false) }
    var sent by remember { mutableStateOf<Sent?>(null) }
    fun send() {
        sending = true
        scope.launch {
            sent = BugReport.send(words.trim(), report)
            sending = false
        }
    }
    BackHandler(onBack = onBack)
    Scaffold(
        topBar = {
            TopAppBar(title = { Text("Send feedback") }, navigationIcon = { IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Back") } })
        },
    ) { pad ->
        LazyColumn(Modifier.padding(pad).consumeWindowInsets(pad).imePadding().fillMaxSize(), contentPadding = PaddingValues(bottom = 24.dp)) {
            item {
                if (public) {
                    SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth().padding(horizontal = 16.dp)) {
                        listOf("Problem", "Idea").forEachIndexed { i, label ->
                            SegmentedButton(isIdea == (i == 1), onClick = { isIdea = i == 1 }, shape = SegmentedButtonDefaults.itemShape(i, 2), enabled = !sending) { Text(label) }
                        }
                    }
                }
                OutlinedTextField(
                    words, { words = it.take(BugReport.WORDS_CHARS) },
                    Modifier.fillMaxWidth().padding(16.dp),
                    enabled = !sending,
                    label = { Text(if (isIdea) "What would you like?" else "What happened?") },
                    supportingText = { Text(if (isIdea) "What would it help you do?" else "What were you doing, and what did you expect instead?") },
                    minLines = 4,
                )
                if (!isIdea) {
                    ListItem(
                        modifier = Modifier.toggleable(withLog, enabled = !sending, role = Role.Switch, onValueChange = { withLog = it }),
                        headlineContent = { Text("Include the app's log") },
                        supportingContent = { Text("What Talewind did lately. It often shows the cause.") },
                        trailingContent = { Switch(withLog, onCheckedChange = null) },
                    )
                }
                val contents = if (isIdea) {
                    "Your words go with the versions of Talewind and Android, and nothing else."
                } else {
                    "The report also says which phone and version you have, how your downloads and syncing are doing, and why the app last closed. " +
                        "Talewind takes out sign-ins, server addresses, e-mail addresses, and the names of your books. " +
                        "Look it over before you send it, in case something slipped through."
                }
                val where = when {
                    direct -> "\n\nIt goes to a public page on GitHub, where anyone can read it, so leave out private details. You don't need an account."
                    public -> "\n\nIt goes to GitHub, where anyone can read it. You need a free GitHub account."
                    else -> ""
                }
                Text(contents + where, Modifier.padding(16.dp), style = MaterialTheme.typography.bodyMedium)
                Row(Modifier.padding(horizontal = 16.dp), horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
                    val ready = if (isIdea) words.isNotBlank() else report != null
                    Button(
                        onClick = {
                            when {
                                direct -> send()
                                public -> explain = true
                                else -> BugReport.share(context, words.trim(), report)
                            }
                        },
                        enabled = ready && !sending,
                    ) { Text(if (public && !direct) "Continue" else "Send") }
                    if (!isIdea) TextButton(onClick = { showAll = !showAll }) { Text(if (showAll) "Hide the report" else "See the report") }
                    if (sending || (!isIdea && report == null)) CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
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
            text = {
                Text(
                    if (isIdea) "Talewind opens GitHub with your words filled in. Submit them there, with a free GitHub account. They will be public."
                    else "Talewind copies the report and opens GitHub with your words filled in. Paste the report below them, then submit, with a free GitHub account. It will be public.",
                )
            },
            confirmButton = {
                TextButton(onClick = { explain = false; BugReport.openIssue(context, words.trim(), report) }) { Text(if (isIdea) "Open GitHub" else "Copy and open GitHub") }
            },
            dismissButton = { TextButton(onClick = { explain = false }) { Text("Cancel") } },
        )
    }
    when (val result = sent) {
        is Sent.Done -> AlertDialog(
            onDismissRequest = onBack,
            title = { Text("Thank you!") },
            text = { Text("Your feedback is in. You can follow it on GitHub.") },
            confirmButton = { TextButton(onClick = onBack) { Text("Done") } },
            dismissButton = {
                TextButton(onClick = {
                    try {
                        context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(result.url)))
                    } catch (e: ActivityNotFoundException) {
                        AppLog.w("Nothing opens web pages", e)
                    }
                    onBack()
                }) { Text("See it") }
            },
        )
        is Sent.Failed -> AlertDialog(
            onDismissRequest = { sent = null },
            title = { Text("It wasn't sent") },
            text = { Text("${result.why} Your words are still here, so you can try again, or submit it on GitHub yourself.") },
            confirmButton = { TextButton(onClick = { sent = null; send() }) { Text("Try again") } },
            dismissButton = { TextButton(onClick = { sent = null; explain = true }) { Text("Use GitHub") } },
        )
        null -> {}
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
