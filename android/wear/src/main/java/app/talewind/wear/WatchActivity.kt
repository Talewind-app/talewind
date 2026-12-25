package app.talewind.wear

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.viewModels
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Bedtime
import androidx.compose.material.icons.filled.FastForward
import androidx.compose.material.icons.filled.FastRewind
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.wear.compose.foundation.lazy.ScalingLazyColumn
import androidx.wear.compose.foundation.lazy.items
import androidx.wear.compose.material.*
import app.talewind.watch.WatchDo
import app.talewind.watch.WatchNow
import kotlinx.coroutines.delay

class WatchActivity : ComponentActivity() {
    private val link: PhoneLink by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent { MaterialTheme { WatchApp(link) } }
    }

    override fun onStart() {
        super.onStart()
        link.start()
    }

    override fun onStop() {
        link.stop()
        super.onStop()
    }
}

@Composable
fun WatchApp(link: PhoneLink) {
    val phone by link.phone.collectAsState()
    val message by link.message.collectAsState()
    var sleeping by rememberSaveable { mutableStateOf(false) }
    LaunchedEffect(message) {
        if (message != null) {
            delay(4000)
            link.message.value = null
        }
    }
    Scaffold(timeText = { TimeText() }) {
        val shown = phone
        when {
            message != null -> Notice(message.orEmpty())
            shown is Phone.Away -> Notice("Can't reach Talewind on your phone.", "Try again") { link.start() }
            shown !is Phone.Here -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { CircularProgressIndicator() }
            shown.now.title.isEmpty() -> Notice("Pick a book in Talewind on your phone.")
            sleeping -> SleepChoices(shown.now, onDone = { sleeping = false }) { link.tell(WatchDo.Sleep, it) }
            else -> Player(shown.now, link::tell) { sleeping = true }
        }
    }
}

@Composable
private fun Notice(text: String, action: String? = null, onAction: () -> Unit = {}) {
    Column(Modifier.fillMaxSize().padding(horizontal = 24.dp), Arrangement.Center, Alignment.CenterHorizontally) {
        Text(text, textAlign = TextAlign.Center)
        if (action != null) CompactChip(onClick = onAction, label = { Text(action) }, modifier = Modifier.padding(top = 8.dp))
    }
}

@Composable
private fun Player(now: WatchNow, tell: (WatchDo) -> Unit, onSleep: () -> Unit) {
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        if (now.durationSecs > 0) CircularProgressIndicator(
            progress = (now.positionSecs / now.durationSecs).toFloat().coerceIn(0f, 1f),
            modifier = Modifier.fillMaxSize().padding(2.dp), startAngle = 300f, endAngle = 240f, strokeWidth = 4.dp,
        )
        Column(Modifier.fillMaxSize().padding(horizontal = 22.dp), Arrangement.Center, Alignment.CenterHorizontally) {
            Text(now.title, style = MaterialTheme.typography.title3, maxLines = 1, overflow = TextOverflow.Ellipsis, textAlign = TextAlign.Center)
            Text(now.line, style = MaterialTheme.typography.caption2, maxLines = 1, overflow = TextOverflow.Ellipsis, textAlign = TextAlign.Center)
            Row(Modifier.padding(vertical = 6.dp), Arrangement.spacedBy(6.dp), Alignment.CenterVertically) {
                Button(onClick = { tell(WatchDo.Back) }, Modifier.size(ButtonDefaults.SmallButtonSize + 6.dp), colors = ButtonDefaults.secondaryButtonColors()) { Icon(Icons.Default.FastRewind, "Back ${now.back} seconds") }
                Button(onClick = { tell(WatchDo.PlayOrPause) }) { Icon(if (now.playing) Icons.Default.Pause else Icons.Default.PlayArrow, if (now.playing) "Pause" else "Play") }
                Button(onClick = { tell(WatchDo.Forward) }, Modifier.size(ButtonDefaults.SmallButtonSize + 6.dp), colors = ButtonDefaults.secondaryButtonColors()) { Icon(Icons.Default.FastForward, "Forward ${now.forward} seconds") }
            }
            CompactChip(
                onClick = onSleep, colors = ChipDefaults.secondaryChipColors(),
                icon = { Icon(Icons.Default.Bedtime, "Sleep timer", Modifier.size(ChipDefaults.SmallIconSize)) },
                label = { Text(if (now.sleep == 0) time(now.positionSecs) else sleepText(now.sleep), maxLines = 1) },
            )
        }
    }
}

/** Minutes, or a number of chapters below zero, as on the phone. */
private val SLEEP_CHOICES = listOf(5, 10, 15, 30, 45, 60, -1, -2, -3)

@Composable
private fun SleepChoices(now: WatchNow, onDone: () -> Unit, onPick: (Int) -> Unit) {
    BackHandler(onBack = onDone)
    fun pick(choice: Int) { onPick(choice); onDone() }
    ScalingLazyColumn(Modifier.fillMaxSize()) {
        item { ListHeader { Text("Sleep timer") } }
        if (now.sleep != 0) item { Chip(onClick = { pick(0) }, label = { Text("Turn off") }, secondaryLabel = { Text(sleepText(now.sleep)) }, modifier = Modifier.fillMaxWidth()) }
        items(SLEEP_CHOICES) { c ->
            Chip(onClick = { pick(c) }, label = { Text(if (c > 0) "$c minutes" else if (c == -1) "End of chapter" else "${-c} chapters") }, colors = ChipDefaults.secondaryChipColors(), modifier = Modifier.fillMaxWidth())
        }
    }
}

private fun sleepText(sleep: Int) = when {
    sleep > 0 -> time(sleep.toDouble())
    sleep == -1 -> "End of chapter"
    else -> "${-sleep} chapters"
}

private fun time(secs: Double): String {
    val s = secs.toLong()
    return if (s >= 3600) "%d:%02d:%02d".format(s / 3600, s / 60 % 60, s % 60) else "%d:%02d".format(s / 60, s % 60)
}
