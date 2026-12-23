package app.talewind

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.colorResource
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp

@Composable
fun IconPicker(supporter: Boolean, onLocked: () -> Unit, onDismiss: () -> Unit) {
    val context = LocalContext.current
    var current by remember { mutableStateOf(AppIcons.current(context)) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("App icon") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                AppIcon.entries.chunked(2).forEach { row ->
                    Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        row.forEach { icon ->
                            val selected = icon == current
                            val locked = icon.supporter && !supporter
                            Column(
                                horizontalAlignment = Alignment.CenterHorizontally,
                                modifier = Modifier
                                    .weight(1f)
                                    .semantics(mergeDescendants = true) { this.selected = selected }
                                    .clickable(role = Role.RadioButton) {
                                        if (locked) {
                                            onLocked()
                                        } else {
                                            AppIcons.set(context, icon)
                                            current = icon
                                        }
                                    },
                            ) {
                                val shape = RoundedCornerShape(16.dp)
                                Box(
                                    Modifier
                                        .size(64.dp)
                                        .clip(shape)
                                        .background(colorResource(icon.background))
                                        .then(if (selected) Modifier.border(3.dp, MaterialTheme.colorScheme.primary, shape) else Modifier),
                                ) {
                                    Image(painterResource(icon.foreground), contentDescription = null, modifier = Modifier.fillMaxSize())
                                }
                                Text(if (locked) "${icon.label} (supporters)" else icon.label, style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(top = 4.dp))
                            }
                        }
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("Done") } },
    )
}
