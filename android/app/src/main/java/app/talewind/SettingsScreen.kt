package app.talewind

import android.text.format.DateFormat
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import java.time.LocalTime
import java.time.format.DateTimeFormatter

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingsScreen(player: PlayerViewModel, snackbar: SnackbarHostState, at: ScrollState, onBack: () -> Unit, onOpenStats: () -> Unit, onOpenStorage: () -> Unit, onReport: () -> Unit) {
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
        Column(Modifier.padding(pad).fillMaxSize().verticalScroll(at)) {
            ListItem(
                modifier = Modifier.clickable(onClick = onOpenStats),
                headlineContent = { Text("Listening stats") },
                supportingContent = { Text("Your listening time, goals, milestones and types of books.") },
            )

            Heading("Library folders")
            LinkedFolderSettings()

            Heading("Skipping")
            val seconds = Prefs.SKIPS.map { it to "$it seconds" }
            Choice("Skip back", p.skipBackSecs, seconds) { v -> settings.update { it.copy(skipBackSecs = v) } }
            Choice("Skip forward", p.skipForwardSecs, seconds) { v -> settings.update { it.copy(skipForwardSecs = v) } }
            Choice(
                "Smart rewind", p.smartRewindSecs, listOf(0 to "Off") + listOf(10, 20, 30, 45, 60).map { it to "Up to $it seconds" },
                "Steps back when you resume, further after a longer break.",
            ) { v -> settings.update { it.copy(smartRewindSecs = v) } }

            Heading("Playback")
            Toggle("One speed for all books", p.globalSpeedOn, onChange = player::globalSpeedChanged)
            Toggle("Boost volume", p.boostVolume, "Doubles the volume. Take care of your hearing.") { v -> settings.update { it.copy(boostVolume = v) } }
            Toggle("Play along with other sound", p.playAlong, "The book goes on beside music or rain sounds from another app. Calls still pause it.") { v -> settings.update { it.copy(playAlong = v) } }
            Toggle(
                if (supporter) "Shorten silences" else "Shorten silences (supporters)", supporter && p.shortenSilences,
                "Cuts long silences short at every speed. The words themselves don't get faster.",
            ) { v -> if (supporter) settings.update { it.copy(shortenSilences = v) } else showSupporter = true }
            Toggle("Shorten pauses above 2.5×", p.shortenPauses, "Keeps the words clearer: at 3× they play at 2.5×, and shorter pauses make up the difference.") { v -> settings.update { it.copy(shortenPauses = v) } }
            Toggle("Continue a series", p.autoplaySeries, "When a book from Audiobookshelf ends, go on with the next one in its series.") { v -> settings.update { it.copy(autoplaySeries = v) } }
            Toggle("Play the next book", p.autoplay, "When a book ends, go on with the next one in the same folder.") { v -> settings.update { it.copy(autoplay = v) } }
            if (p.autoplaySeries || p.autoplay) Toggle("Include finished books", p.autoplayFinished) { v -> settings.update { it.copy(autoplayFinished = v) } }

            Heading("Sleep timer")
            SleepSettings(p, settings)

            Heading("Alarm")
            AlarmSettings(p, settings)

            Heading("Downloads")
            Toggle("Download server books you play", p.autoDownload, "Keeps the whole book on your phone, so it plays without a connection.") { v -> settings.update { it.copy(autoDownload = v) } }
            Toggle("Download on Wi-Fi only", p.downloadOnWifiOnly) { v ->
                settings.update { it.copy(downloadOnWifiOnly = v) }
                app.downloads.start()
            }

            ListItem(
                modifier = Modifier.clickable(onClick = onOpenStorage),
                headlineContent = { Text("Storage") },
                supportingContent = { Text("See what takes up space, and remove downloads.") },
            )

            Heading("Backup")
            BackupSettings()

            Heading("Hardcover")
            HardcoverSettings()

            Heading("Player screen")
            Toggle("Show chapter progress", p.chapterContext, "The slider covers the chapter instead of the whole book.") { v -> settings.update { it.copy(chapterContext = v) } }
            if (p.chapterContext) Toggle("Show the whole book too", p.bookBar, "A thin bar under the slider, with a gap between chapters.") { v -> settings.update { it.copy(bookBar = v) } }
            Toggle("Show time left", p.remainingTime) { v -> settings.update { it.copy(remainingTime = v) } }
            Toggle("Keep the screen on", p.keepScreenOn, "While the player fills the screen.") { v -> settings.update { it.copy(keepScreenOn = v) } }
            Toggle("Open the player at launch", p.openPlayerOnLaunch) { v -> settings.update { it.copy(openPlayerOnLaunch = v) } }

            Heading("Video")
            Toggle("Show video", p.showVideo, "Turn it off to only hear video files.") { v -> settings.update { it.copy(showVideo = v) } }
            if (p.showVideo) Toggle("Small window", p.smallWindow, "A playing video stays on top when you go to another app.") { v -> settings.update { it.copy(smallWindow = v) } }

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
                headlineContent = { Text("Send feedback") },
                supportingContent = { Text("Report a problem or suggest an idea.") },
            )

            Heading("Support Talewind")
            if (supporter) {
                ListItem(headlineContent = { Text("You're a supporter") }, supportingContent = { Text("Thank you! Speeds above 2×, shorter silences, extra colors and extra app icons are unlocked.") })
            } else {
                ListItem(
                    modifier = Modifier.clickable { showSupporter = true },
                    headlineContent = { Text("Become a supporter") },
                    supportingContent = { Text("Pay once to say thanks, and get speeds above 2×, shorter silences, extra colors and extra app icons.") },
                )
            }
        }
    }
    if (showIcons) IconPicker(supporter, onLocked = { showIcons = false; showSupporter = true }, onDismiss = { showIcons = false })
    if (showSupporter) SupporterDialog(onDismiss = { showSupporter = false })
}

@Composable
private fun SleepSettings(p: Prefs, settings: Settings) {
    Toggle("Shake to start over", p.shakeResetsSleep, "Gives the timer its full time again. Up to 2 minutes after it stopped the book, a shake plays on.") { v -> settings.update { it.copy(shakeResetsSleep = v) } }
    if (p.shakeResetsSleep) Choice("How hard to shake", p.shakeStrength, ShakeStrength.entries.map { it to it.label }) { v -> settings.update { it.copy(shakeStrength = v) } }
    Toggle(
        "Earbud press to start over", p.pressResetsSleep,
        "In the last 30 seconds, or while the sound fades, one press starts the timer over instead of pausing. At other times, pause and play again.",
    ) { v -> settings.update { it.copy(pressResetsSleep = v) } }
    if (p.shakeResetsSleep || p.pressResetsSleep) Toggle("Vibrate when it starts over", p.sleepBuzz) { v -> settings.update { it.copy(sleepBuzz = v) } }
    Choice("Fade out", p.sleepFadeSecs, listOf(0 to "Off", 5 to "5 seconds", 15 to "15 seconds", 30 to "30 seconds", 60 to "1 minute", 120 to "2 minutes")) { v -> settings.update { it.copy(sleepFadeSecs = v) } }
    Toggle("Chime before it stops", p.sleepChime, "A soft sound when 30 seconds are left.") { v -> settings.update { it.copy(sleepChime = v) } }
    Choice(
        "Rewind when it stops", p.sleepRewindSecs, listOf(0 to "Off", 30 to "30 seconds", 60 to "1 minute", 120 to "2 minutes", 300 to "5 minutes", 600 to "10 minutes"),
        "For what you missed while falling asleep. An end-of-chapter timer always leaves you at the next chapter.",
    ) { v -> settings.update { it.copy(sleepRewindSecs = v) } }
    Toggle("Start by itself", p.autoSleep, "Starts your last sleep timer again whenever you press play.") { v -> settings.update { it.copy(autoSleep = v) } }
    if (p.autoSleep) {
        Toggle("Only at certain hours", p.autoSleepHoursOn) { v -> settings.update { it.copy(autoSleepHoursOn = v) } }
        if (p.autoSleepHoursOn) {
            val format = DateTimeFormatter.ofPattern(if (DateFormat.is24HourFormat(LocalContext.current)) "HH:mm" else "h a")
            val hours = (0..23).map { it to LocalTime.of(it, 0).format(format) }
            Choice("From", p.autoSleepFrom, hours) { v -> settings.update { it.copy(autoSleepFrom = v) } }
            Choice("Until", p.autoSleepUntil, hours) { v -> settings.update { it.copy(autoSleepUntil = v) } }
        }
    }
}

@Composable
fun Heading(text: String) = Text(
    text,
    Modifier.padding(start = 16.dp, end = 16.dp, top = 20.dp, bottom = 4.dp).semantics { heading() },
    style = MaterialTheme.typography.titleSmall,
    color = MaterialTheme.colorScheme.primary,
)

@Composable
fun Toggle(title: String, on: Boolean, about: String? = null, onChange: (Boolean) -> Unit) {
    ListItem(
        modifier = Modifier.toggleable(on, role = Role.Switch, onValueChange = onChange),
        headlineContent = { Text(title) },
        supportingContent = about?.let { { Text(it) } },
        trailingContent = { Switch(on, onCheckedChange = null) },
    )
}

@Composable
fun <T> Choice(title: String, value: T, options: List<Pair<T, String>>, about: String? = null, onPick: (T) -> Unit) {
    var open by remember { mutableStateOf(false) }
    ListItem(
        modifier = Modifier.clickable { open = true },
        headlineContent = { Text(title) },
        supportingContent = about?.let { { Text(it) } },
        trailingContent = {
            Text(options.firstOrNull { it.first == value }?.second ?: "$value")
            // Long lists open at the choice that's set.
            val row = with(LocalDensity.current) { 48.dp.roundToPx() }
            val scroll = remember(open) { ScrollState((options.indexOfFirst { it.first == value } - 2).coerceAtLeast(0) * row) }
            DropdownMenu(open, onDismissRequest = { open = false }, scrollState = scroll) {
                options.forEach { (v, name) -> DropdownMenuItem(text = { Text(name) }, onClick = { open = false; onPick(v) }) }
            }
        },
    )
}
