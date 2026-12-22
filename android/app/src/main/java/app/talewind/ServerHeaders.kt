package app.talewind

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.snapshots.SnapshotStateList
import androidx.compose.runtime.snapshots.toMutableStateList
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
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

    companion object {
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
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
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
    OutlinedTextField(
        value = value,
        onValueChange = onChange,
        label = { Text(label) },
        singleLine = true,
        visualTransformation = if (secret) PasswordVisualTransformation() else VisualTransformation.None,
        keyboardOptions = KeyboardOptions(autoCorrectEnabled = false, keyboardType = if (secret) KeyboardType.Password else KeyboardType.Ascii),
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
