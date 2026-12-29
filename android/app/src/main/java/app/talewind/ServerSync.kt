package app.talewind

import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CloudDone
import androidx.compose.material.icons.filled.CloudUpload
import androidx.compose.material.icons.filled.Sync
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay
import uniffi.talewind_core.Book

/** While a book plays its place changes all the time, and goes out every half minute. Longer than this is late. */
private const val LATE_AFTER_SECS = 120

private fun isLate(book: Book, now: Long) = book.syncPending && now - (book.lastSyncedAt ?: 0) > LATE_AFTER_SECS

/** Whether the server knows your place in this book. Null for local books. */
private fun syncText(book: Book, now: Long): String? {
    if (book.server == null) return null
    val at = book.lastSyncedAt ?: return "not synced yet"
    val ago = ago(now - at)
    return if (isLate(book, now)) "waiting to sync, last synced $ago" else "synced $ago"
}

private fun ago(secs: Long) = when {
    secs < 60 -> "just now"
    secs < 3600 -> "${secs / 60} min ago"
    secs < 86_400 -> "${secs / 3600} h ago"
    secs < 172_800 -> "yesterday"
    else -> "${secs / 86_400} days ago"
}

/** The time in seconds, moving along so that "5 min ago" doesn't stand still. */
@Composable
private fun now(): Long = produceState(System.currentTimeMillis() / 1000) {
    while (true) {
        delay(15_000)
        value = System.currentTimeMillis() / 1000
    }
}.value.coerceAtLeast(System.currentTimeMillis() / 1000)

/** For a library row: the server a book comes from, and whether its place is synced. Null for local books. */
@Composable
fun sourceAndSync(book: Book): String? = if (book.server == null) null else {
    val servers = LocalContext.current.talewind.servers
    // Their names change as servers come and go.
    servers.connections.collectAsState().value
    "${servers.nameFor(book)}, ${syncText(book, now())}"
}

/** Syncs every server book now. Shows only when signed in to a server. */
@Composable
fun SyncButton(player: PlayerViewModel) {
    val clients by LocalContext.current.talewind.servers.clients.collectAsState()
    val syncing by player.syncing.collectAsState()
    if (clients.isEmpty()) return
    IconButton(onClick = { player.syncWithServers(asked = true) }, enabled = !syncing) {
        if (syncing) {
            CircularProgressIndicator(Modifier.size(20.dp).semantics { contentDescription = "Syncing" }, strokeWidth = 2.dp)
        } else {
            Icon(Icons.Default.Sync, "Sync progress with your servers")
        }
    }
}

/** On the player: whether the server knows this place. Tap to sync now. */
@Composable
fun SyncStatus(player: PlayerViewModel, book: Book) {
    val now = now()
    val text = syncText(book, now) ?: return
    val syncing by player.syncing.collectAsState()
    TextButton(onClick = { player.syncWithServers(asked = true) }, enabled = !syncing) {
        val waiting = book.lastSyncedAt == null || isLate(book, now)
        Icon(if (waiting) Icons.Default.CloudUpload else Icons.Default.CloudDone, contentDescription = null, modifier = Modifier.size(18.dp))
        Spacer(Modifier.width(6.dp))
        Text(if (syncing) "Syncing…" else text.replaceFirstChar(Char::uppercase), style = MaterialTheme.typography.bodySmall)
    }
}
