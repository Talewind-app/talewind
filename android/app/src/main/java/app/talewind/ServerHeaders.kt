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
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.Lock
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
import uniffi.talewind_core.readHeader
import uniffi.talewind_core.readHeaders

/** The extra headers of a server: the saved ones, and the one that's being typed. */
class HeaderFields(rows: List<Pair<String, String>>, draft: Pair<String, String>? = null, editing: Int? = null) {
    val rows: SnapshotStateList<Pair<String, String>> = rows.toMutableStateList()

    /** Null unless a header is being added or changed. */
    var draft by mutableStateOf(draft)

    /** The place in `rows` of the header that's being changed. */
    var editing by mutableStateOf(editing)
        private set

    fun saved(): List<ServerHeader> = rows.map { (name, value) -> ServerHeader(name, value) }

    /** With the one that's being typed, in case it wasn't saved before going on. */
    fun toHeaders(): List<ServerHeader> =
        if (draft.let { it == null || it.first.isBlank() && it.second.isBlank() }) saved()
        else HeaderFields(rows, draft, editing).apply { save() }.saved()

    fun add() {
        editing = null
        draft = "" to ""
    }

    fun change(i: Int) {
        editing = i
        draft = rows[i]
    }

    fun stop() {
        editing = null
        draft = null
    }

    fun remove(i: Int) {
        stop()
        rows.removeAt(i)
    }

    /** Keeps what was typed. A header that's there already gets the new value. */
    fun save() {
        val header = draft?.let { readHeader(it.first, it.second) }?.let { it.name to it.value } ?: return
        editing?.let { rows[it] = header } ?: put(header)
        stop()
    }

    private fun put(header: Pair<String, String>) {
        val i = rows.indexOfFirst { it.isNamed(header.first) }
        if (i >= 0) rows[i] = header else rows.add(header)
    }

    /** Adds the headers from text with one "Name: value" on each line, and leaves other lines out. Returns how many it found. */
    fun paste(text: String): Int {
        val found = readHeaders(text).map { it.name to it.value }
        if (found.isNotEmpty()) stop()
        found.forEach(::put)
        return found.size
    }

    companion object {
        private fun Pair<String, String>.isNamed(name: String) = first.trim().equals(name, ignoreCase = true)

        val Saver = listSaver<HeaderFields, String>(
            save = { f -> listOf(f.editing?.toString().orEmpty(), if (f.draft == null) "" else "typing", f.draft?.first.orEmpty(), f.draft?.second.orEmpty()) + f.rows.flatMap { listOf(it.first, it.second) } },
            restore = { l -> HeaderFields(l.drop(4).chunked(2).map { it[0] to it[1] }, if (l[1].isEmpty()) null else l[2] to l[3], l[0].toIntOrNull()) },
        )
    }
}

@Composable
fun rememberHeaderFields(headers: List<ServerHeader>): HeaderFields =
    rememberSaveable(saver = HeaderFields.Saver) { HeaderFields(headers.map { it.name to it.value }) }

/** `kept` says when the headers are stored, and `onChange` stores them if that's right away. */
@Composable
fun HeaderForm(fields: HeaderFields, kept: String, onChange: () -> Unit = {}) {
    val context = LocalContext.current
    var pasted by remember { mutableStateOf<Int?>(null) }
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text("Extra headers", style = MaterialTheme.typography.titleSmall, modifier = Modifier.semantics { heading() })
        Text("Sent with every request to this server. If it has a home address too, they only go to the other one. $kept", style = MaterialTheme.typography.bodySmall)
        fields.rows.forEachIndexed { i, (name, _) ->
            if (i != fields.editing) Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Default.Lock, contentDescription = null, modifier = Modifier.size(18.dp))
                Column(Modifier.weight(1f).padding(start = 12.dp)) {
                    Text(name)
                    Text("Saved, value hidden", style = MaterialTheme.typography.bodySmall)
                }
                IconButton(onClick = { fields.change(i) }) { Icon(Icons.Default.Edit, "Change $name") }
                IconButton(onClick = { pasted = null; fields.remove(i); onChange() }) { Icon(Icons.Default.Delete, "Remove $name") }
            }
        }
        val draft = fields.draft
        if (draft != null) {
            val (name, value) = draft
            Field("Header name", name) { fields.draft = it to value }
            Field("Header value", value, secret = name.contains("secret", ignoreCase = true)) { fields.draft = name to it }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = { fields.save(); onChange() }, enabled = readHeader(name, value).run { this.name.isNotEmpty() && this.value.isNotEmpty() }) { Text("Save header") }
                TextButton(onClick = fields::stop) { Text("Cancel") }
            }
        } else {
            OutlinedButton(onClick = { pasted = null; fields.add() }) {
                Icon(Icons.Default.Add, contentDescription = null)
                Text("Add a header", Modifier.padding(start = 6.dp))
            }
            OutlinedButton(onClick = {
                val clip = context.getSystemService(ClipboardManager::class.java).primaryClip
                val found = fields.paste(clip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.coerceToText(context)?.toString().orEmpty())
                pasted = found
                if (found > 0) onChange()
            }) {
                Icon(Icons.Default.ContentPaste, contentDescription = null)
                Text("Paste headers", Modifier.padding(start = 6.dp))
            }
        }
        pasted?.let {
            Text(
                when (it) {
                    0 -> "No headers found in what you copied. Each one needs its own line, like “Name: value”."
                    1 -> "Added 1 header."
                    else -> "Added $it headers."
                },
                style = MaterialTheme.typography.bodySmall,
                modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
            )
        }
        Text("Paste takes several at once, with one “Name: value” on each line.", style = MaterialTheme.typography.bodySmall)
        Text("Cloudflare Access", style = MaterialTheme.typography.titleSmall, modifier = Modifier.semantics { heading() })
        Text(
            "For a server behind Cloudflare Access. Make a service token in Cloudflare Zero Trust and allow it with a Service Auth policy. Then add two headers: CF-Access-Client-Id with its Client ID, and CF-Access-Client-Secret with its Client Secret.",
            style = MaterialTheme.typography.bodySmall,
        )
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
