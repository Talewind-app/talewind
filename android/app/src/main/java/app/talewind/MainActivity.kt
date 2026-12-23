package app.talewind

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

    override fun onResume() {
        super.onResume()
        // It may have been bought, or removed, while Talewind was in the background.
        talewind.supporter.value = Supporter.installed(this)
    }

    override fun onStart() {
        super.onStart()
        talewind.onScreen = true
        FreezeWatch.start()
        vm.syncWithServers()
        talewind.linked.check(asked = false)
    }

    override fun onStop() {
        talewind.onScreen = false
        FreezeWatch.stop()
        super.onStop()
    }
}

private enum class Screen { Library, Server, Settings, Report }

@Composable
fun TalewindRoot(vm: PlayerViewModel, library: LibraryViewModel, servers: ServerViewModel) {
    val snackbar = remember { SnackbarHostState() }
    var screen by rememberSaveable { mutableStateOf(Screen.Library) }
    val showPlayer by vm.showPlayer.collectAsState()
    val app = LocalContext.current.talewind
    for (source in listOf(vm.message, library.message, app.linked.message, app.clouds.message)) {
        val message by source.collectAsState()
        LaunchedEffect(message) {
            message?.let {
                snackbar.showSnackbar(it)
                source.value = null
            }
        }
    }
    AskForDownloadNotifications()
    OfferCrashReport { screen = Screen.Report }
    val toLibrary = { screen = Screen.Library }
    when {
        screen == Screen.Report -> BugReportScreen(onBack = { screen = Screen.Settings })
        showPlayer -> PlayerScreen(vm, snackbar)
        screen == Screen.Server -> ServerScreen(servers, vm, snackbar, onBack = toLibrary)
        screen == Screen.Settings -> SettingsScreen(vm, snackbar, onBack = toLibrary, onReport = { screen = Screen.Report })
        else -> LibraryScreen(library, vm, snackbar, onOpenServer = { screen = Screen.Server }, onOpenSettings = { screen = Screen.Settings })
    }
}
