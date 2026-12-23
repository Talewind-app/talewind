package app.talewind

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Cloud
import androidx.compose.material.icons.filled.PhoneAndroid
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalUriHandler
import uniffi.talewind_core.CloudKind
import uniffi.talewind_core.LinkedFolder

/** Where to find a cloud folder: in Dropbox, signed in to from here, or in another app. */
@Composable
fun CloudFolderDialog(onDone: () -> Unit, onPick: (Uri?) -> Unit) {
    val links = LocalUriHandler.current
    val context = LocalContext.current
    val clouds = context.talewind.clouds
    val accounts by clouds.accounts.collectAsState()
    val direct = clouds.offered.isNotEmpty()
    AlertDialog(
        onDismissRequest = onDone,
        title = { Text("Add a cloud folder") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                clouds.offered.forEach { kind ->
                    ListItem(
                        modifier = Modifier.clickable {
                            onDone()
                            if (kind in accounts) onPick(CloudDoc.top(kind).uri) else clouds.startSignIn(context, kind)
                        },
                        colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                        leadingContent = { Icon(Icons.Default.Cloud, null) },
                        headlineContent = { Text(kind.label) },
                        supportingContent = { Text(accounts[kind]?.ifEmpty { null } ?: if (kind in accounts) "Signed in" else "Sign in") },
                    )
                }
                Text(
                    if (direct) {
                        "Talewind only lists the books. They're downloaded when you play them.\n\n" +
                            "Using pCloud or another cloud? Install its app and sign in, then open the menu in the corner of Android's folder picker. " +
                            "If Android says it can't use a folder, open one inside it.\n\n" +
                            "Not in that menu? The free app Round Sync connects to many more, once “Enable Content Provider Preview” is on in its settings."
                    } else {
                        "With your cloud storage's app installed and signed in, open the menu in the corner of Android's folder picker, choose your cloud storage and then your audiobook folder. " +
                            "If Android says it can't use a folder, open one inside it. Talewind only lists the books. They're downloaded when you play them.\n\n" +
                            "Not in the menu? Some apps, Dropbox among them, don't share their folders. The free app Round Sync connects to " +
                            "Dropbox and many others. Turn on “Enable Content Provider Preview” in its settings, and they're in that menu too."
                    },
                )
            }
        },
        confirmButton = { TextButton(onClick = { onDone(); onPick(null) }) { Text(if (direct) "Another app" else "Choose a folder") } },
        dismissButton = {
            Row {
                TextButton(onClick = { runCatching { links.openUri("https://roundsync.com") } }) { Text("Round Sync") }
                TextButton(onClick = onDone) { Text("Cancel") }
            }
        },
    )
}

/** Once the browser has signed the person in, goes on to what they signed in for: picking a folder. */
@Composable
fun PickAfterSignIn(pick: (Uri?) -> Unit) {
    val clouds = LocalContext.current.talewind.clouds
    val kind by clouds.justSignedIn.collectAsState()
    LaunchedEffect(kind) {
        kind?.let {
            clouds.justSignedIn.value = null
            pick(CloudDoc.top(it).uri)
        }
    }
}

/** In the settings: accounts to sign in to and out of. */
@Composable
private fun CloudAccountSettings(pick: (Uri?) -> Unit) {
    val context = LocalContext.current
    val clouds = context.talewind.clouds
    val accounts by clouds.accounts.collectAsState()
    var asking by remember { mutableStateOf<CloudKind?>(null) }
    // An account stays listed even in a build that can't sign in to a new one.
    CloudKind.entries.filter { it in clouds.offered || it in accounts }.forEach { kind ->
        ListItem(
            modifier = Modifier.clickable { if (kind in accounts) asking = kind else clouds.startSignIn(context, kind) },
            headlineContent = { Text(kind.label) },
            supportingContent = { Text(accounts[kind]?.let { if (it.isEmpty()) "Signed in" else "Signed in as $it" } ?: "Sign in to add folders from it") },
        )
    }
    asking?.let { kind ->
        AlertDialog(
            onDismissRequest = { asking = null },
            title = { Text(kind.label) },
            text = { Text("If you sign out, books you've downloaded still play. Others wait until you sign in again.") },
            confirmButton = {
                Row {
                    TextButton(onClick = { asking = null; clouds.signOut(kind) }) { Text("Sign out") }
                    TextButton(onClick = { asking = null; pick(CloudDoc.top(kind).uri) }) { Text("Add a folder") }
                }
            },
            dismissButton = { TextButton(onClick = { asking = null }) { Text("Cancel") } },
        )
    }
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
    PickAfterSignIn(tree::launch)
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
    CloudAccountSettings(tree::launch)
    if (folders.isNotEmpty()) {
        ListItem(
            modifier = Modifier.clickable { if (progress == null) linked.check(asked = true) else linked.stop() },
            headlineContent = { Text(if (progress == null) "Check for new books" else "Checking… Tap to stop") },
            supportingContent = { Text(progress?.let { "${it.found} new so far" } ?: "Folders in the cloud are checked once a day.") },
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
