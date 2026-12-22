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
    private val abs: AbsViewModel by viewModels()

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
            MaterialTheme(colorScheme = if (dark) darkColorScheme() else lightColorScheme()) { TalewindRoot(vm, library, abs) }
        }
    }

    override fun onStart() {
        super.onStart()
        vm.syncWithServer()
    }
}

private enum class Screen { Library, Server, Settings }

@Composable
fun TalewindRoot(vm: PlayerViewModel, library: LibraryViewModel, abs: AbsViewModel) {
    val account = LocalContext.current.talewind.absAccount
    val snackbar = remember { SnackbarHostState() }
    var screen by rememberSaveable { mutableStateOf(Screen.Library) }
    val showPlayer by vm.showPlayer.collectAsState()
    for (source in listOf(vm.message, library.message)) {
        val message by source.collectAsState()
        LaunchedEffect(message) {
            message?.let {
                snackbar.showSnackbar(it)
                source.value = null
            }
        }
    }
    val toLibrary = { screen = Screen.Library }
    when {
        showPlayer -> PlayerScreen(vm, snackbar)
        screen == Screen.Server -> AbsScreen(abs, vm, snackbar, coverUrl = { account.client.value?.coverUrl(it) }, onBack = toLibrary)
        screen == Screen.Settings -> SettingsScreen(vm, onBack = toLibrary)
        else -> LibraryScreen(library, vm, snackbar, onOpenServer = { screen = Screen.Server }, onOpenSettings = { screen = Screen.Settings })
    }
}
