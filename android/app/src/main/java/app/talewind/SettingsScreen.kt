package app.talewind

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingsScreen(player: PlayerViewModel, snackbar: SnackbarHostState, onBack: () -> Unit, onReport: () -> Unit) {
    val app = LocalContext.current.talewind
    val settings = app.settings
    val p by settings.prefs.collectAsState()
    val supporter by app.supporter.collectAsState()
    var showIcons by remember { mutableStateOf(false) }
    var showSupporter by remember { mutableStateOf(false) }
    BackHandler(onBack = onBack)
    Scaffold(
        topBar = {
            TopAppBar(title = { Text("Settings") }, navigationIcon = { IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Back to library") } })
        },
        snackbarHost = { SnackbarHost(snackbar) },
    ) { pad ->
        Column(Modifier.padding(pad).fillMaxSize().verticalScroll(rememberScrollState())) {
            Heading("Library folders")
            LinkedFolderSettings()

            Heading("Skipping")
            val seconds = listOf(5, 10, 15, 20, 30, 45, 60, 90, 120).map { it to "$it seconds" }
            Choice("Skip back", p.skipBackSecs, seconds) { v -> settings.update { it.copy(skipBackSecs = v) } }
            Choice("Skip forward", p.skipForwardSecs, seconds) { v -> settings.update { it.copy(skipForwardSecs = v) } }
            Choice(
                "Smart rewind", p.smartRewindSecs, listOf(0 to "Off") + listOf(10, 20, 30, 45, 60).map { it to "Up to $it seconds" },
                "Steps back when you resume, further after a longer break.",
            ) { v -> settings.update { it.copy(smartRewindSecs = v) } }

            Heading("Playback")
            Toggle("One speed for all books", p.globalSpeedOn, onChange = player::globalSpeedChanged)
            Toggle("Boost volume", p.boostVolume, "Doubles the volume. Take care of your hearing.") { v -> settings.update { it.copy(boostVolume = v) } }
            Toggle("Play the next book", p.autoplay, "When a book ends, go on with the next one in the same folder.") { v -> settings.update { it.copy(autoplay = v) } }
            if (p.autoplay) Toggle("Include finished books", p.autoplayFinished) { v -> settings.update { it.copy(autoplayFinished = v) } }
            Toggle("Restart the sleep timer", p.autoSleep, "Starts your last sleep timer again whenever you press play.") { v -> settings.update { it.copy(autoSleep = v) } }

            Heading("Downloads")
            Toggle("Download server books you play", p.autoDownload, "Keeps the whole book on your phone, so it plays without a connection.") { v -> settings.update { it.copy(autoDownload = v) } }
            Toggle("Download on Wi-Fi only", p.downloadOnWifiOnly) { v ->
                settings.update { it.copy(downloadOnWifiOnly = v) }
                app.downloads.start()
            }

            Heading("Player screen")
            Toggle("Show chapter progress", p.chapterContext, "The slider covers the chapter instead of the whole book.") { v -> settings.update { it.copy(chapterContext = v) } }
            Toggle("Show time left", p.remainingTime) { v -> settings.update { it.copy(remainingTime = v) } }
            Toggle("Keep the screen on", p.keepScreenOn, "While the player fills the screen.") { v -> settings.update { it.copy(keepScreenOn = v) } }
            Toggle("Open the player at launch", p.openPlayerOnLaunch) { v -> settings.update { it.copy(openPlayerOnLaunch = v) } }

            Heading("Appearance")
            Choice("Theme", p.theme, ThemeChoice.entries.map { it to it.label }) { v -> settings.update { it.copy(theme = v) } }
            val colors = ColorChoice.entries.map { it to if (supporter || it == ColorChoice.Standard) it.label else "${it.label} (supporters)" }
            Choice("Colors", if (supporter) p.colors else ColorChoice.Standard, colors) { v ->
                if (supporter || v == ColorChoice.Standard) settings.update { it.copy(colors = v) } else showSupporter = true
            }
            ListItem(modifier = Modifier.clickable { showIcons = true }, headlineContent = { Text("App icon") })

            Heading("Help")
            ListItem(
                modifier = Modifier.clickable(onClick = onReport),
                headlineContent = { Text("Report a problem") },
                supportingContent = { Text("Tell what went wrong, and send it with the details that help to fix it.") },
            )

            Heading("Support Talewind")
            if (supporter) {
                ListItem(headlineContent = { Text("You're a supporter") }, supportingContent = { Text("Thank you! Speeds above 2×, extra colors and extra app icons are unlocked.") })
            } else {
                ListItem(
                    modifier = Modifier.clickable { showSupporter = true },
                    headlineContent = { Text("Become a supporter") },
                    supportingContent = { Text("Pay once to say thanks, and get speeds above 2×, extra colors and extra app icons.") },
                )
            }
        }
    }
    if (showIcons) IconPicker(supporter, onLocked = { showIcons = false; showSupporter = true }, onDismiss = { showIcons = false })
    if (showSupporter) SupporterDialog(onDismiss = { showSupporter = false })
}

@Composable
private fun Heading(text: String) = Text(
    text,
    Modifier.padding(start = 16.dp, end = 16.dp, top = 20.dp, bottom = 4.dp).semantics { heading() },
    style = MaterialTheme.typography.titleSmall,
    color = MaterialTheme.colorScheme.primary,
)

@Composable
private fun Toggle(title: String, on: Boolean, about: String? = null, onChange: (Boolean) -> Unit) {
    ListItem(
        modifier = Modifier.toggleable(on, role = Role.Switch, onValueChange = onChange),
        headlineContent = { Text(title) },
        supportingContent = about?.let { { Text(it) } },
        trailingContent = { Switch(on, onCheckedChange = null) },
    )
}

@Composable
private fun <T> Choice(title: String, value: T, options: List<Pair<T, String>>, about: String? = null, onPick: (T) -> Unit) {
    var open by remember { mutableStateOf(false) }
    ListItem(
        modifier = Modifier.clickable { open = true },
        headlineContent = { Text(title) },
        supportingContent = about?.let { { Text(it) } },
        trailingContent = {
            Text(options.firstOrNull { it.first == value }?.second ?: "$value")
            DropdownMenu(open, onDismissRequest = { open = false }) {
                options.forEach { (v, name) -> DropdownMenuItem(text = { Text(name) }, onClick = { open = false; onPick(v) }) }
            }
        },
    )
}
