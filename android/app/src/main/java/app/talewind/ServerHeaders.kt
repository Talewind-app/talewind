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

/** The extra headers, as they're being typed: each a name and a value. */
class HeaderFields(rows: List<Pair<String, String>>) {
    val rows: SnapshotStateList<Pair<String, String>> = rows.toMutableStateList()

    fun toHeaders(): List<ServerHeader> =
        rows.filter { (name, value) -> name.isNotBlank() || value.isNotBlank() }.map { (name, value) -> ServerHeader(name.trim(), bare(value, name.trim())) }

    val hasCloudflare get() = CLOUDFLARE.all { name -> rows.any { it.isNamed(name) } }

    /** Adds the two headers Cloudflare Access asks for, ready for their values. */
    fun addCloudflare() {
        rows.removeAll { it.first.isBlank() && it.second.isBlank() }
        CLOUDFLARE.forEach { name -> if (rows.none { it.isNamed(name) }) rows.add(name to "") }
    }

    /** Fills in the headers from text with one "Name: value" on each line, and leaves other lines out. Returns how many it found. */
    fun paste(text: String): Int {
        val found = text.lines().mapNotNull { line ->
            val (name, value) = HEADER_LINE.matchEntire(line.trim())?.destructured ?: return@mapNotNull null
            // A web address isn't a header.
            if (value.startsWith("//")) null else name to value
        }
        for (header in found) {
            val i = rows.indexOfFirst { it.isNamed(header.first) }
            if (i >= 0) rows[i] = header else rows.add(header)
        }
        return found.size
    }

    companion object {
        private val CLOUDFLARE = listOf("CF-Access-Client-Id", "CF-Access-Client-Secret")
        private val HEADER_LINE = Regex("([A-Za-z0-9!#$%&'*+.^_`|~-]+)\\s*:\\s*(\\S.*)")

        /** Cloudflare's copy button puts the header's name in front of the value. */
        private fun bare(typed: String, name: String) = typed.trim().let {
            if (name.isNotEmpty() && it.startsWith("$name:", ignoreCase = true)) it.substring(name.length + 1).trim() else it
        }

        private fun Pair<String, String>.isNamed(name: String) = first.trim().equals(name, ignoreCase = true)

        val Saver = listSaver<HeaderFields, String>(
            save = { f -> f.rows.flatMap { listOf(it.first, it.second) } },
            restore = { l -> HeaderFields(l.chunked(2).map { it[0] to it[1] }) },
        )
    }
}

@Composable
fun rememberHeaderFields(headers: List<ServerHeader>): HeaderFields =
    rememberSaveable(saver = HeaderFields.Saver) { HeaderFields(headers.map { it.name to it.value }) }

@Composable
fun HeaderForm(fields: HeaderFields) {
    val context = LocalContext.current
    var pasted by remember { mutableStateOf<Int?>(null) }
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text("Extra headers", style = MaterialTheme.typography.titleSmall, modifier = Modifier.semantics { heading() })
        Text("Sent with every request to this server. If it has a home address too, they only go to the other one.", style = MaterialTheme.typography.bodySmall)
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
        fields.rows.forEachIndexed { i, (name, value) ->
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Field("Header ${i + 1} name", name) { fields.rows[i] = it to value }
                    Field("Header ${i + 1} value", value, secret = name.contains("secret", ignoreCase = true)) { fields.rows[i] = name to it }
                }
                IconButton(onClick = { fields.rows.removeAt(i) }) { Icon(Icons.Default.Delete, "Remove header ${i + 1}") }
            }
        }
        TextButton(onClick = { fields.rows.add("" to "") }) {
            Icon(Icons.Default.Add, contentDescription = null)
            Text("Add header", Modifier.padding(start = 6.dp))
        }
        Text("Cloudflare Access", style = MaterialTheme.typography.titleSmall, modifier = Modifier.semantics { heading() })
        Text(
            "For a server behind Cloudflare Access. Make a service token in Cloudflare Zero Trust, allow it with a Service Auth policy, and put its Client ID and Client Secret in as the values of two headers.",
            style = MaterialTheme.typography.bodySmall,
        )
        if (!fields.hasCloudflare) TextButton(onClick = fields::addCloudflare) {
            Icon(Icons.Default.Add, contentDescription = null)
            Text("Add the two Cloudflare headers", Modifier.padding(start = 6.dp))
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
