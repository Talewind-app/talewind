package app.talewind

import android.text.format.DateFormat
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.EmojiEvents
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import java.time.format.TextStyle
import java.util.Locale
import kotlin.math.roundToInt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import uniffi.talewind_core.BookLibrary
import uniffi.talewind_core.BookTime
import uniffi.talewind_core.GenreTime
import uniffi.talewind_core.ListeningStreaks
import uniffi.talewind_core.Milestone
import uniffi.talewind_core.MilestoneKind

private enum class Span(val label: String) { Week("7 days"), Month("30 days"), Year("12 months") }

/** A bar of the chart. */
private data class Period(val start: LocalDate, val secs: Long)

private data class Stats(
    val span: Span,
    val periods: List<Period>,
    val books: List<BookTime>,
    val genres: List<GenreTime>,
    val today: Long,
    val finishedThisYear: Int,
    val milestones: List<Milestone>,
    /** Days in the span since listening was first counted. */
    val days: Long,
    val streaks: ListeningStreaks,
    val allTime: Long,
    val since: LocalDate?,
    val finished: Int,
)

private fun load(library: BookLibrary, span: Span): Stats {
    val zone = ZoneId.systemDefault()
    fun LocalDate.epoch() = atStartOfDay(zone).toEpochSecond()
    val today = LocalDate.now(zone)
    val tomorrow = today.plusDays(1)
    val month = today.withDayOfMonth(1)
    val starts = when (span) {
        Span.Week -> (6L downTo 0).map(today::minusDays)
        Span.Month -> (29L downTo 0).map(today::minusDays)
        Span.Year -> (11L downTo 0).map(month::minusMonths)
    }
    val time = library.listeningTime((starts + tomorrow).map { it.epoch() })
    // A clock that was wrong once can put the first day after today.
    val since = library.firstListenedAt()?.let { Instant.ofEpochSecond(it).atZone(zone).toLocalDate() }?.coerceAtMost(today)
    val allDays = generateSequence(since ?: today) { it.plusDays(1) }.takeWhile { it <= tomorrow }.map { it.epoch() }.toList()
    val streaks = library.listeningStreaks(allDays)
    val allTime = library.listeningTime(listOf(allDays.first(), allDays.last())).periods.sum()
    return Stats(
        span,
        starts.zip(time.periods, ::Period),
        time.books,
        time.genres,
        library.listeningTime(listOf(today.epoch(), tomorrow.epoch())).periods.sum(),
        library.finishedBetween(today.withDayOfYear(1).epoch(), tomorrow.epoch()).toInt(),
        library.milestones(allTime, streaks.longest),
        tomorrow.toEpochDay() - maxOf(since ?: today, starts.first()).toEpochDay(),
        streaks,
        allTime,
        since,
        library.books().count { it.finished },
    )
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun StatsScreen(onBack: () -> Unit) {
    val app = LocalContext.current.talewind
    val changes by app.libraryChanges.collectAsState()
    var span by rememberSaveable { mutableStateOf(Span.Week) }
    var chosen by rememberSaveable(span) { mutableStateOf<Int?>(null) }
    // The last ones stay on screen while others load.
    val stats by produceState<Stats?>(null, span, changes) { value = withContext(Dispatchers.IO) { load(app.library, span) } }
    BackHandler(onBack = onBack)
    Scaffold(
        topBar = {
            TopAppBar(title = { Text("Listening stats") }, navigationIcon = { IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Back to settings") } })
        },
    ) { pad ->
        val s = stats ?: return@Scaffold
        LazyColumn(Modifier.padding(pad).fillMaxSize()) {
            if (s.since == null) {
                item { Text("Nothing yet. Listen to a book, and the time you spend shows up here.", Modifier.padding(16.dp)) }
                return@LazyColumn
            }
            item {
                FlowRow(Modifier.padding(horizontal = 16.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Span.entries.forEach { FilterChip(selected = it == span, onClick = { span = it }, label = { Text(it.label) }) }
                }
            }
            item { Total(s, s.periods.getOrNull(chosen ?: -1)) }
            item { Bars(s, chosen, onChoose = { chosen = if (chosen == it) null else it }) }
            item { Goals(s) }
            if (s.genres.isNotEmpty()) {
                val all = s.genres.sumOf { it.secs }.coerceAtLeast(1)
                item { Title("Types of books in these ${s.span.label}") }
                items(s.genres, key = { "genre ${it.genre}" }) { g ->
                    Share(g.genre ?: "Unknown", listened(g.secs), g.secs.toFloat() / all, if (g.genre == null) "To set a type, hold a book in your library and open the menu." else null)
                }
            }
            item { Title("Milestones") }
            items(s.milestones, key = { "milestone ${it.kind}" }) { MilestoneRow(it) }
            item { Title("All together") }
            item { Fact("Days in a row", "${s.streaks.now}") }
            item { Fact("Most days in a row", "${s.streaks.longest}") }
            item { Fact("Finished books in your library", "${s.finished}") }
            item { Fact("Since ${DAY.format(s.since)}", listened(s.allTime)) }
            if (s.books.isNotEmpty()) {
                item { Title("Books in these ${s.span.label}") }
                items(s.books, key = { it.bookId ?: -1 }) { b -> Fact(b.title ?: "Books you've removed", listened(b.secs)) }
            }
            item { Text("This is the time you spent, not the length of what you heard: an hour at 2× counts as one hour.", Modifier.padding(16.dp), style = MaterialTheme.typography.bodySmall) }
        }
    }
}

/** Both are off until they're chosen. */
@Composable
private fun Goals(s: Stats) {
    val settings = LocalContext.current.talewind.settings
    val p by settings.prefs.collectAsState()
    Title("Goals")
    val days = listOf(10, 15, 20, 30, 45, 60, 90, 120, 180)
    Choice(
        "Every day", p.dailyGoalMins, listOf(0 to "Off") + days.map { it to duration(it * 60.0) },
        if (p.dailyGoalMins == 0) null else (p.dailyGoalMins * 60 - s.today).let { if (it <= 0) "Reached today, with ${listened(s.today)}" else "${listened(s.today)} today, ${duration(it + 59.0)} to go" },
    ) { v -> settings.update { it.copy(dailyGoalMins = v) } }
    if (p.dailyGoalMins > 0) Progress(s.today / (p.dailyGoalMins * 60f))
    val books = listOf(1, 2, 3, 4, 5, 6, 8, 10, 12, 15, 20, 24, 30, 40, 52, 75, 100)
    val left = p.yearlyGoalBooks - s.finishedThisYear
    Choice(
        "This year", p.yearlyGoalBooks, listOf(0 to "Off") + books.map { it to count(it, "book") },
        if (p.yearlyGoalBooks == 0) null else "${s.finishedThisYear} finished" + if (left <= 0) ", goal reached" else ", $left to go",
    ) { v -> settings.update { it.copy(yearlyGoalBooks = v) } }
    if (p.yearlyGoalBooks > 0) Progress(s.finishedThisYear.toFloat() / p.yearlyGoalBooks)
}

@Composable
private fun Progress(part: Float, modifier: Modifier = Modifier.padding(horizontal = 16.dp).padding(bottom = 8.dp)) =
    LinearProgressIndicator(progress = { part.coerceIn(0f, 1f) }, modifier = modifier.fillMaxWidth())

@Composable
private fun Share(name: String, value: String, part: Float, about: String?) = ListItem(
    headlineContent = { Text(name) },
    supportingContent = {
        Column {
            Progress(part, Modifier.padding(vertical = 4.dp))
            about?.let { Text(it) }
        }
    },
    trailingContent = { Text("${(part * 100).roundToInt()}% · $value", style = MaterialTheme.typography.bodyMedium) },
)

@Composable
private fun MilestoneRow(m: Milestone) {
    val reached = m.reached?.toInt()
    val next = m.next?.toInt()
    fun what(n: Int) = when (m.kind) {
        MilestoneKind.HOURS -> "${count(n, "hour")} listened"
        MilestoneKind.DAYS_IN_A_ROW -> "$n days in a row"
        MilestoneKind.BOOKS_FINISHED -> "${count(n, "book")} finished"
        MilestoneKind.TYPES_OF_BOOKS -> "$n types of books"
    }
    val tint = if (reached != null) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outline
    ListItem(
        leadingContent = { Icon(Icons.Default.EmojiEvents, if (reached != null) "Reached" else "Not reached yet", tint = tint) },
        headlineContent = { Text(what(reached ?: next ?: 0)) },
        supportingContent = if (next == null) null else ({
            Column {
                Progress(m.now.toFloat() / next.toFloat(), Modifier.padding(vertical = 4.dp))
                Text(if (reached != null) "Next: ${what(next)}, now at ${m.now}" else "Now at ${m.now}")
            }
        }),
    )
}

private fun count(n: Int, one: String) = if (n == 1) "1 $one" else "$n ${one}s"

/** The whole span, or the bar that was tapped. */
@Composable
private fun Total(s: Stats, chosen: Period?) {
    val secs = chosen?.secs ?: s.periods.sumOf { it.secs }
    Column(Modifier.padding(horizontal = 16.dp, vertical = 12.dp)) {
        Text(listened(secs), style = MaterialTheme.typography.headlineMedium)
        Text(
            if (chosen != null) name(chosen, s.span) else "${listened(secs / s.days.coerceAtLeast(1))} a day on average",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
private fun Bars(s: Stats, chosen: Int?, onChoose: (Int) -> Unit) {
    val most = s.periods.maxOf { it.secs }.coerceAtLeast(1)
    val line = MaterialTheme.colorScheme.outlineVariant
    Column(Modifier.padding(horizontal = 16.dp)) {
        Row(Modifier.fillMaxWidth().height(140.dp), horizontalArrangement = Arrangement.spacedBy(2.dp)) {
            s.periods.forEachIndexed { i, p ->
                Box(
                    Modifier.weight(1f).fillMaxHeight()
                        .selectable(selected = i == chosen, onClick = { onChoose(i) })
                        .semantics { contentDescription = "${name(p, s.span)}, ${listened(p.secs)}" },
                    contentAlignment = Alignment.BottomCenter,
                ) {
                    val color = MaterialTheme.colorScheme.primary
                    if (p.secs > 0) Box(
                        Modifier.widthIn(max = 24.dp).fillMaxWidth().fillMaxHeight((p.secs.toFloat() / most).coerceAtLeast(0.02f))
                            .background(if (chosen == null || chosen == i) color else color.copy(alpha = 0.4f), RoundedCornerShape(topStart = 4.dp, topEnd = 4.dp)),
                    )
                }
            }
        }
        HorizontalDivider(color = line)
        Row(Modifier.fillMaxWidth().padding(top = 4.dp), horizontalArrangement = Arrangement.spacedBy(2.dp)) {
            // Thirty dates don't fit, so each covers a stretch of six.
            val each = if (s.span == Span.Month) 6 else 1
            s.periods.chunked(each).forEach { Label(it.first(), s.span, Modifier.weight(1f)) }
        }
    }
}

@Composable
private fun Label(p: Period, span: Span, modifier: Modifier) {
    val text = when (span) {
        Span.Week -> p.start.dayOfWeek.getDisplayName(TextStyle.SHORT, Locale.getDefault())
        Span.Month -> SHORT_DAY.format(p.start)
        Span.Year -> p.start.month.getDisplayName(TextStyle.NARROW_STANDALONE, Locale.getDefault())
    }
    Text(
        text, modifier, maxLines = 1, softWrap = false,
        textAlign = if (span == Span.Month) null else TextAlign.Center,
        style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}

@Composable
private fun Title(text: String) = Text(
    text,
    Modifier.padding(start = 16.dp, end = 16.dp, top = 20.dp, bottom = 4.dp).semantics { heading() },
    style = MaterialTheme.typography.titleSmall,
    color = MaterialTheme.colorScheme.primary,
)

@Composable
private fun Fact(name: String, value: String) = ListItem(
    headlineContent = { Text(name, maxLines = 2, overflow = TextOverflow.Ellipsis) },
    trailingContent = { Text(value, style = MaterialTheme.typography.bodyMedium) },
)

/** In the order this language writes it, such as "Dec 24" or "24 Dec". */
private fun best(parts: String) = DateTimeFormatter.ofPattern(DateFormat.getBestDateTimePattern(Locale.getDefault(), parts))

private val DAY = DateTimeFormatter.ofLocalizedDate(FormatStyle.MEDIUM)
private val WEEKDAY = DateTimeFormatter.ofLocalizedDate(FormatStyle.FULL)
private val SHORT_DAY = best("MMMd")
private val MONTH = best("yMMMM")

private fun name(p: Period, span: Span) = (if (span == Span.Year) MONTH else WEEKDAY).format(p.start)

private fun listened(secs: Long) = if (secs in 1..59) "Under 1 min" else duration(secs.toDouble())
