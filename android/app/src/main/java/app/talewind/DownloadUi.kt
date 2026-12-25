package app.talewind

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.DownloadDone
import androidx.compose.material.icons.filled.ErrorOutline
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import uniffi.talewind_core.Book

@Composable
private fun stateOf(bookId: Long): DownloadState? {
    val states by LocalContext.current.talewind.downloads.states.collectAsState()
    return states[bookId]
}

@Composable
private fun describe(state: DownloadState): String {
    val prefs by LocalContext.current.talewind.settings.prefs.collectAsState()
    return when (state) {
        DownloadState.Waiting -> if (prefs.downloadOnWifiOnly) "waiting to download on Wi-Fi" else "waiting to download"
        DownloadState.Retrying -> "download broke off, trying again soon"
        is DownloadState.Running -> "downloading ${(state.fraction * 100).toInt()}%"
        DownloadState.Done -> "downloaded"
        is DownloadState.Failed -> "download failed"
    }
}

/** For a library row. Null when the book only streams or is a file on the phone. */
@Composable
fun downloadText(book: Book): String? = stateOf(book.id)?.let { describe(it) } ?: "in the cloud".takeIf { book.cloud }

/** The same for an episode, which has no number until it's played or downloaded. */
@Composable
fun episodeDownloadText(bookId: Long?): String? = bookId?.let { stateOf(it) }?.let { describe(it) }

/** On the player: keeps the book on the phone, or shows how far that is. */
@Composable
fun DownloadStatus(book: Book) {
    if (!book.downloadable) return
    val downloads = LocalContext.current.talewind.downloads
    val state = stateOf(book.id)
    var ask by remember { mutableStateOf(false) }
    val again = state == null || state is DownloadState.Failed
    TextButton(onClick = { if (again) downloads.request(book.id) else ask = true }) {
        DownloadIcon(state)
        Spacer(Modifier.width(6.dp))
        Text(state?.let { describe(it) }?.replaceFirstChar(Char::uppercase) ?: "Download", style = MaterialTheme.typography.bodySmall)
    }
    (state as? DownloadState.Failed)?.let { Text(it.why, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error) }
    if (ask) {
        val done = state == DownloadState.Done
        AlertDialog(
            onDismissRequest = { ask = false },
            title = { Text(if (done) "Remove the download?" else "Stop the download?") },
            text = {
                Text(
                    if (book.isEpisode) "The episode stays in its podcast with your place, and streams when you play it."
                    else "The book stays in your library with your place, and ${if (book.cloud) "downloads again when you play it" else "streams from the server"}."
                )
            },
            confirmButton = { TextButton(onClick = { ask = false; downloads.remove(book.id) }) { Text(if (done) "Remove" else "Stop") } },
            dismissButton = { TextButton(onClick = { ask = false }) { Text("Cancel") } },
        )
    }
}

@Composable
private fun DownloadIcon(state: DownloadState?) {
    val size = Modifier.size(18.dp)
    when (state) {
        is DownloadState.Running -> CircularProgressIndicator(progress = { state.fraction }, modifier = size, strokeWidth = 2.dp)
        DownloadState.Waiting, DownloadState.Retrying -> CircularProgressIndicator(size, strokeWidth = 2.dp)
        DownloadState.Done -> Icon(Icons.Default.DownloadDone, contentDescription = null, modifier = size)
        is DownloadState.Failed -> Icon(Icons.Default.ErrorOutline, contentDescription = null, modifier = size)
        null -> Icon(Icons.Default.Download, contentDescription = null, modifier = size)
    }
}

/** On a row of a server's library: downloads the book without playing it. `bookId` is null until it's in the library. */
@Composable
fun DownloadButton(title: String, bookId: Long?, onDownload: () -> Unit) {
    val state = bookId?.let { stateOf(it) }
    val again = state == null || state is DownloadState.Failed
    val label = if (again) "Download $title" else "$title, ${describe(state!!)}"
    IconButton(onClick = onDownload, enabled = again, modifier = Modifier.semantics { contentDescription = label }) { DownloadIcon(state) }
}

/** Asks once for notifications, when the first download starts or a podcast is followed: they show with the app closed. */
@Composable
fun AskForDownloadNotifications() {
    if (Build.VERSION.SDK_INT < 33) return
    val context = LocalContext.current
    val states by context.talewind.downloads.states.collectAsState()
    val asked = remember { context.getSharedPreferences("downloads", android.content.Context.MODE_PRIVATE) }
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {}
    val underway = states.values.any { it == DownloadState.Waiting || it == DownloadState.Retrying || it is DownloadState.Running }
    val changes by context.talewind.libraryChanges.collectAsState()
    val follows = remember(changes) { context.talewind.library.podcasts().isNotEmpty() }
    LaunchedEffect(underway || follows) {
        val allowed = ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
        if ((underway || follows) && !allowed && !asked.getBoolean("asked", false)) {
            asked.edit().putBoolean("asked", true).apply()
            launcher.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }
}
