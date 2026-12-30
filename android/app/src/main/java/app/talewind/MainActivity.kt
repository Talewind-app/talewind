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
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.platform.LocalContext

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

private enum class Screen { Library, Server, Settings, Stats, Storage, Report, Podcasts, Music }

@Composable
fun TalewindRoot(vm: PlayerViewModel, library: LibraryViewModel, servers: ServerViewModel) {
    val snackbar = remember { SnackbarHostState() }
    var screen by rememberSaveable { mutableStateOf(Screen.Library) }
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
    val toLibrary = { screen = Screen.Library }
    RingingAlarm()
    when {
        pdf != null -> pdf?.let { PdfScreen(it) }
        ebook != null -> ebook?.let { EbookScreen(it, vm) }
        screen == Screen.Report -> BugReportScreen(onBack = { screen = Screen.Settings })
        showPlayer -> PlayerScreen(vm, snackbar)
        screen == Screen.Server -> ServerScreen(servers, vm, snackbar, onBack = toLibrary)
        screen == Screen.Settings -> SettingsScreen(vm, snackbar, onBack = toLibrary, onOpenStats = { screen = Screen.Stats }, onOpenStorage = { screen = Screen.Storage }, onReport = { screen = Screen.Report })
        screen == Screen.Storage -> StorageScreen(onBack = { screen = Screen.Settings })
        screen == Screen.Stats -> StatsScreen(onBack = { screen = Screen.Settings })
        screen == Screen.Podcasts -> PodcastsScreen(vm, snackbar, onBack = toLibrary)
        screen == Screen.Music -> MusicScreen(snackbar, onBack = toLibrary)
        else -> LibraryScreen(library, vm, snackbar, onOpenPodcasts = { screen = Screen.Podcasts }, onOpenMusic = { app.music.findPhoneSongs(); screen = Screen.Music }, onOpenServer = { servers.showAll(); screen = Screen.Server }, onOpenSettings = { screen = Screen.Settings })
    }
}
