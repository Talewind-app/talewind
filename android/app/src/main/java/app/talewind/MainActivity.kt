package app.talewind

import android.content.Intent
import android.graphics.Color
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.platform.LocalContext
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import uniffi.talewind_core.ServerGrouping

class MainActivity : ComponentActivity() {
    private val vm: PlayerViewModel by viewModels()
    private val library: LibraryViewModel by viewModels()
    private val servers: ServerViewModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        talewind.libraryProblem?.let { problem ->
            enableEdgeToEdge()
            return setContent { MaterialTheme(colorScheme = if (isSystemInDarkTheme()) darkColorScheme() else lightColorScheme()) { LibraryTroubleScreen(problem) } }
        }
        if (savedInstanceState == null) {
            OpenAudioActivity.handle(talewind, intent)
            PodcastWorker.handle(talewind, intent)
        }
        setContent {
            val prefs by talewind.settings.prefs.collectAsState()
            val dark = when (prefs.theme) {
                ThemeChoice.System -> isSystemInDarkTheme()
                ThemeChoice.Light -> false
                ThemeChoice.Dark -> true
            }
            LaunchedEffect(dark) {
                val bars = if (dark) SystemBarStyle.dark(Color.TRANSPARENT) else SystemBarStyle.light(Color.TRANSPARENT, Color.TRANSPARENT)
                enableEdgeToEdge(statusBarStyle = bars, navigationBarStyle = bars)
            }
            val supporter by talewind.supporter.collectAsState()
            val colors = if (supporter) prefs.colors else ColorChoice.Standard
            MaterialTheme(colorScheme = remember(colors, dark) { colorsOf(colors, dark) }) { TalewindRoot(vm, library, servers) }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        if (talewind.libraryProblem != null) return
        OpenAudioActivity.handle(talewind, intent)
        PodcastWorker.handle(talewind, intent)
    }

    override fun onResume() {
        super.onResume()
        if (talewind.libraryProblem != null) return
        // It may have been bought, or removed, while Talewind was in the background.
        talewind.supporter.value = Supporter.installed(this)
    }

    override fun onStart() {
        super.onStart()
        if (talewind.libraryProblem != null) return
        talewind.onScreen = true
        FreezeWatch.start()
        // The person may come back from allowing it.
        talewind.alarms.schedule()
        vm.syncWithServers()
        talewind.linked.check(asked = false)
        Genres.look(talewind)
        talewind.hardcover.tell()
    }

    override fun onStop() {
        talewind.onScreen = false
        FreezeWatch.stop()
        super.onStop()
    }
}

private enum class Screen { Home, Library, Server, Settings, Stats, Storage, Report, Podcasts, Music }

@Composable
fun TalewindRoot(vm: PlayerViewModel, library: LibraryViewModel, servers: ServerViewModel) {
    val snackbar = remember { SnackbarHostState() }
    var screen by rememberSaveable { mutableStateOf(Screen.Home) }
    val showPlayer by vm.showPlayer.collectAsState()
    val app = LocalContext.current.talewind
    if (inSmallWindow(vm)) {
        val ui by vm.ui.collectAsState()
        return SmallWindow(vm, ui)
    }
    for (source in listOf(vm.message, library.message, app.linked.message, app.clouds.message, app.opened.message, app.podcasts.message, app.music.message, app.backups.message)) {
        val message by source.collectAsState()
        LaunchedEffect(message) {
            message?.let {
                snackbar.showSnackbar(it)
                source.value = null
            }
        }
    }
    AskForDownloadNotifications()
    val opened by app.opened.toPlay.collectAsState()
    LaunchedEffect(opened) {
        val book = opened?.let(app.library::book) ?: return@LaunchedEffect
        app.opened.toPlay.value = null
        vm.showPlayer.value = true
        vm.play(book)
    }
    val pdf by app.pdfs.open.collectAsState()
    val ebook by app.ebooks.open.collectAsState()
    val podcast by app.podcasts.toOpen.collectAsState()
    LaunchedEffect(podcast) {
        if (podcast == null) return@LaunchedEffect
        vm.showPlayer.value = false
        screen = Screen.Podcasts
    }
    val cameBack by app.servers.browserCameBack.collectAsState()
    LaunchedEffect(cameBack) {
        val url = cameBack ?: return@LaunchedEffect
        app.servers.browserCameBack.value = null
        vm.showPlayer.value = false
        screen = Screen.Server
        servers.finishInBrowser(url) { vm.syncWithServers() }
    }
    OfferCrashReport { screen = Screen.Report }
    val toHome = { screen = Screen.Home }
    RingingAlarm()
    val server by servers.ui.collectAsState()
    val here = when (screen) {
        Screen.Home -> Place.Home
        Screen.Library -> Place.Phone
        Screen.Podcasts -> Place.Podcasts
        Screen.Music -> Place.Music
        // Not for the list of connections or a sign-in form.
        Screen.Server -> if (server.listed || !server.signedIn) null else if (server.by == ServerGrouping.SERIES) Place.Series else Place.Library
        Screen.Settings, Screen.Stats, Screen.Storage, Screen.Report -> Place.Settings
    }
    val (bar, left) = places(server.account.takeIf { server.signedIn }, here)
    val connect = { servers.showAll(); screen = Screen.Server }
    val scope = rememberCoroutineScope()
    val kept = rememberSaveableStateHolder()
    val homeAt = rememberLazyListState()
    val settingsAt = rememberScrollState()
    val go = { place: Place ->
        // Once more on the same place goes to the top of it, out of any folder, series or search.
        val again = place == here && !showPlayer
        vm.showPlayer.value = false
        screen = when (place) {
            Place.Home -> Screen.Home.also { if (again) scope.launch { homeAt.animateScrollToItem(0) } }
            Place.Library -> Screen.Server.also { servers.browse(series = false, top = again) }
            Place.Series -> Screen.Server.also { servers.browse(series = true, top = again) }
            Place.Phone -> Screen.Library.also { if (again) library.openFolder(null) }
            Place.Podcasts -> Screen.Podcasts
            Place.Music -> Screen.Music.also { app.music.findPhoneSongs() }
            Place.Settings -> Screen.Settings.also { if (again) scope.launch { settingsAt.animateScrollTo(0) } }
        }
    }
    val fullScreen by vm.fullScreen.collectAsState()
    val prefs by app.settings.prefs.collectAsState()
    val video by remember { vm.ui.map { it.videoAspect != null }.distinctUntilChanged() }.collectAsState(false)
    // Not where the page needs the whole screen, or over a report, which a stray tap would throw away.
    val showPlaces = pdf == null && ebook == null && screen != Screen.Report && !(showPlayer && fullScreen && video && prefs.showVideo)
    WithPlaces(showPlaces, bar, here.takeIf { !showPlayer }, go) {
        when {
            pdf != null -> pdf?.let { PdfScreen(it) }
            ebook != null -> ebook?.let { EbookScreen(it, vm) }
            screen == Screen.Report -> BugReportScreen(onBack = { screen = Screen.Settings })
            showPlayer -> PlayerScreen(vm, snackbar, onSeries = { book, series ->
                servers.openSeries(book.account.orEmpty(), series)
                vm.showPlayer.value = false
                screen = Screen.Server
            })
            screen == Screen.Server -> ServerScreen(servers, vm, snackbar, kept, onBack = toHome)
            screen == Screen.Settings -> SettingsScreen(vm, snackbar, settingsAt, onBack = toHome, onOpenStats = { screen = Screen.Stats }, onOpenStorage = { screen = Screen.Storage }, onReport = { screen = Screen.Report })
            screen == Screen.Storage -> StorageScreen(onBack = { screen = Screen.Settings })
            screen == Screen.Stats -> StatsScreen(onBack = { screen = Screen.Settings })
            screen == Screen.Podcasts -> PodcastsScreen(vm, snackbar, onBack = toHome)
            screen == Screen.Music -> MusicScreen(snackbar, onBack = toHome)
            screen == Screen.Library -> LibraryScreen(library, vm, snackbar, title = if (Place.Library in bar) Place.Phone.title else "Library", onBack = toHome, onGo = go, onConnect = connect)
            else -> HomeScreen(vm, servers, snackbar, homeAt, left, onGo = go, onConnect = connect)
        }
    }
}
