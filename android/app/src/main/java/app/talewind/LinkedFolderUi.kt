package app.talewind

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Row
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Cloud
import androidx.compose.material.icons.filled.PhoneAndroid
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalUriHandler
import uniffi.talewind_core.LinkedFolder

/** Explains which cloud apps can share a folder, before Android's picker opens. */
@Composable
fun CloudFolderDialog(onDone: () -> Unit, onPick: () -> Unit) {
    val links = LocalUriHandler.current
    AlertDialog(
        onDismissRequest = onDone,
        title = { Text("Add a cloud folder") },
        text = {
            Text(
                "Next, open the menu in the corner of Android's folder picker, choose your cloud storage and then your audiobook folder. " +
                    "Books are downloaded when you play them.\n\n" +
                    "Not in the menu? Some apps, Dropbox among them, don't share their folders. The free app Round Sync connects to " +
                    "Dropbox, pCloud and many others. Turn on “Enable Content Provider Preview” in its settings, and they're in that menu too.",
            )
        },
        confirmButton = { TextButton(onClick = { onDone(); onPick() }) { Text("Choose a folder") } },
        dismissButton = {
            Row {
                TextButton(onClick = { runCatching { links.openUri("https://roundsync.com") } }) { Text("Round Sync") }
                TextButton(onClick = onDone) { Text("Cancel") }
            }
        },
    )
}

/** In the settings: the folders that are checked for new books. */
@Composable
fun LinkedFolderSettings() {
    val linked = LocalContext.current.talewind.linked
    val folders by linked.folders.collectAsState()
    val problems by linked.problems.collectAsState()
    val progress by linked.progress.collectAsState()
    var asking by remember { mutableStateOf<LinkedFolder?>(null) }
    val tree = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { it?.let { uri -> linked.add(uri, null) } }
    folders.forEach { f ->
        ListItem(
            modifier = Modifier.clickable(onClickLabel = "Remove") { asking = f },
            leadingContent = { Icon(if (f.cloud) Icons.Default.Cloud else Icons.Default.PhoneAndroid, if (f.cloud) "In the cloud" else "On this phone") },
            headlineContent = { Text(f.name) },
            supportingContent = problems[f.id]?.let { { Text(it, color = MaterialTheme.colorScheme.error) } },
        )
    }
    ListItem(
        modifier = Modifier.clickable { tree.launch(null) },
        headlineContent = { Text("Add a folder") },
        supportingContent = { Text("Books you put in it later show up by themselves.") },
    )
    if (folders.isNotEmpty()) {
        ListItem(
            modifier = Modifier.clickable(enabled = progress == null) { linked.check(asked = true) },
            headlineContent = { Text(if (progress == null) "Check for new books" else "Checking…") },
        )
    }
    asking?.let { f ->
        AlertDialog(
            onDismissRequest = { asking = null },
            title = { Text("Remove “${f.name}”?") },
            text = { Text("Talewind stops checking this folder. Its books can stay in your library, or go along with your place and bookmarks in them. Your files aren't touched.") },
            confirmButton = {
                Row {
                    TextButton(onClick = { asking = null; linked.remove(f, withBooks = false) }) { Text("Keep books") }
                    TextButton(onClick = { asking = null; linked.remove(f, withBooks = true) }) { Text("Remove books") }
                }
            },
            dismissButton = { TextButton(onClick = { asking = null }) { Text("Cancel") } },
        )
    }
}
