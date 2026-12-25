package app.talewind

import android.content.ClipboardManager
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.ContentPaste
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.snapshots.SnapshotStateList
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import uniffi.talewind_core.ServerHeader

private const val CLIENT_ID = "CF-Access-Client-Id"
private const val CLIENT_SECRET = "CF-Access-Client-Secret"

/** The Cloudflare Access token and any other headers, as they're being typed. */
class HeaderFields(id: String, secret: String, others: List<Pair<String, String>>) {
    var clientId by mutableStateOf(id)
    var clientSecret by mutableStateOf(secret)
    val others: SnapshotStateList<Pair<String, String>> = others.toMutableStateList()

    constructor(headers: List<ServerHeader>) : this(
        headers.valueOf(CLIENT_ID),
        headers.valueOf(CLIENT_SECRET),
        headers.filterNot { it.isNamed(CLIENT_ID) || it.isNamed(CLIENT_SECRET) }.map { it.name to it.value },
    )

    fun toHeaders(): List<ServerHeader> = buildList {
        bare(clientId, CLIENT_ID).takeIf { it.isNotEmpty() }?.let { add(ServerHeader(CLIENT_ID, it)) }
        bare(clientSecret, CLIENT_SECRET).takeIf { it.isNotEmpty() }?.let { add(ServerHeader(CLIENT_SECRET, it)) }
        others.forEach { (name, value) -> if (name.isNotBlank() || value.isNotBlank()) add(ServerHeader(name, value)) }
    }

    /** Fills in the headers from text with one "Name: value" on each line, and leaves other lines out. Returns how many it found. */
    fun paste(text: String): Int {
        val found = text.lines().mapNotNull { line ->
            val (name, value) = HEADER_LINE.matchEntire(line.trim())?.destructured ?: return@mapNotNull null
            // A web address isn't a header.
            if (value.startsWith("//")) null else name to value
        }
        for ((name, value) in found) when {
            name.equals(CLIENT_ID, ignoreCase = true) -> clientId = value
            name.equals(CLIENT_SECRET, ignoreCase = true) -> clientSecret = value
            else -> {
                val i = others.indexOfFirst { it.first.trim().equals(name, ignoreCase = true) }
                if (i >= 0) others[i] = name to value else others.add(name to value)
            }
        }
        return found.size
    }

    companion object {
        private val HEADER_LINE = Regex("([A-Za-z0-9!#$%&'*+.^_`|~-]+)\\s*:\\s*(\\S.*)")

        /** Cloudflare's copy button puts the header's name in front of the value. */
        private fun bare(typed: String, name: String) = typed.trim().let {
            if (it.startsWith("$name:", ignoreCase = true)) it.substring(name.length + 1).trim() else it
        }

        private fun ServerHeader.isNamed(other: String) = name.equals(other, ignoreCase = true)
        private fun List<ServerHeader>.valueOf(name: String) = firstOrNull { it.isNamed(name) }?.value.orEmpty()

        val Saver = listSaver<HeaderFields, String>(
            save = { f -> listOf(f.clientId, f.clientSecret) + f.others.flatMap { listOf(it.first, it.second) } },
            restore = { l -> HeaderFields(l[0], l[1], l.drop(2).chunked(2).map { it[0] to it[1] }) },
        )
    }
}

@Composable
fun rememberHeaderFields(headers: List<ServerHeader>): HeaderFields =
    rememberSaveable(saver = HeaderFields.Saver) { HeaderFields(headers) }

@Composable
fun HeaderForm(fields: HeaderFields) {
    val context = LocalContext.current
    var pasted by remember { mutableStateOf<Int?>(null) }
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text("Type the headers in, or copy them from a note with one on each line, like “Name: value”, and paste them all at once.", style = MaterialTheme.typography.bodySmall)
        OutlinedButton(onClick = {
            val clip = context.getSystemService(ClipboardManager::class.java).primaryClip
            pasted = fields.paste(clip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.coerceToText(context)?.toString().orEmpty())
        }) {
            Icon(Icons.Default.ContentPaste, contentDescription = null)
            Text("Paste headers", Modifier.padding(start = 6.dp))
        }
        pasted?.let {
            Text(
                when (it) {
                    0 -> "No headers found in what you copied. Each one needs its own line, like “Name: value”."
                    1 -> "Filled in 1 header."
                    else -> "Filled in $it headers."
                },
                style = MaterialTheme.typography.bodySmall,
                modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
            )
        }
        Text("Cloudflare Access", style = MaterialTheme.typography.titleSmall, modifier = Modifier.semantics { heading() })
        Text(
            "For a server behind Cloudflare Access. Make a service token in Cloudflare Zero Trust, and allow it with a Service Auth policy.",
            style = MaterialTheme.typography.bodySmall,
        )
        Field("Client ID", fields.clientId) { fields.clientId = it }
        Field("Client Secret", fields.clientSecret, secret = true) { fields.clientSecret = it }
        Text("Other headers", style = MaterialTheme.typography.titleSmall, modifier = Modifier.semantics { heading() })
        Text("Sent with every request to this server.", style = MaterialTheme.typography.bodySmall)
        fields.others.forEachIndexed { i, (name, value) ->
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Field("Header name", name) { fields.others[i] = it to value }
                    Field("Value", value) { fields.others[i] = name to it }
                }
                IconButton(onClick = { fields.others.removeAt(i) }) { Icon(Icons.Default.Delete, "Remove header ${i + 1}") }
            }
        }
        TextButton(onClick = { fields.others.add("" to "") }) {
            Icon(Icons.Default.Add, contentDescription = null)
            Text("Add header", Modifier.padding(start = 6.dp))
        }
    }
}

@Composable
private fun Field(label: String, value: String, secret: Boolean = false, onChange: (String) -> Unit) {
    if (secret) return SecretField(label, value, onChange)
    OutlinedTextField(
        value = value,
        onValueChange = onChange,
        label = { Text(label) },
        singleLine = true,
        keyboardOptions = KeyboardOptions(autoCorrectEnabled = false, keyboardType = KeyboardType.Ascii),
        modifier = Modifier.fillMaxWidth(),
    )
}

/** Changes the headers of a server that's already signed in. */
@Composable
fun HeaderDialog(headers: List<ServerHeader>, onSave: (List<ServerHeader>) -> Unit, onDone: () -> Unit) {
    val fields = rememberHeaderFields(headers)
    AlertDialog(
        onDismissRequest = onDone,
        title = { Text("Connection settings") },
        text = { Column(Modifier.verticalScroll(rememberScrollState())) { HeaderForm(fields) } },
        confirmButton = { TextButton(onClick = { onDone(); onSave(fields.toHeaders()) }) { Text("Save") } },
        dismissButton = { TextButton(onClick = onDone) { Text("Cancel") } },
    )
}
