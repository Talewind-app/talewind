package app.talewind

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.LibraryBooks
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow

/** The places in the bar that's on nearly every screen, the player included. */
enum class Place(val title: String, val icon: ImageVector) {
    Library("Library", Icons.AutoMirrored.Filled.LibraryBooks),
    Podcasts("Podcasts", Icons.Default.Podcasts),
    Music("Music", Icons.Default.MusicNote),
    Servers("Servers", Icons.Default.Cloud),
    Settings("Settings", Icons.Default.Settings),
}

@Composable
fun hasPodcasts(): Boolean {
    val app = LocalContext.current.talewind
    val changes by app.libraryChanges.collectAsState()
    return remember(changes) { app.library.podcasts().isNotEmpty() }
}

@Composable
fun hasMusic(): Boolean {
    val music = LocalContext.current.talewind.music
    val server by music.server.collectAsState()
    val phone by music.phone.collectAsState()
    return server != null || phone != null
}

/**
 * Puts the bar below [content], or beside it when the screen is wider than it's high, where height is scarce.
 *
 * [here] is null in the player, which isn't one of the places. The content stays where it is in the
 * tree whether the bar shows or not, so it keeps its state when the phone turns or the keyboard opens.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun WithPlaces(show: Boolean, here: Place?, onGo: (Place) -> Unit, content: @Composable () -> Unit) {
    val podcasts = hasPodcasts()
    val music = hasMusic()
    // Podcasts and music only for those who use them: this is a book player first.
    val places = Place.entries.filter {
        it == here || when (it) {
            Place.Podcasts -> podcasts
            Place.Music -> music
            else -> true
        }
    }
    val wide = LocalConfiguration.current.run { screenWidthDp > screenHeightDp }
    // The keyboard needs the room.
    val below = show && !wide && !WindowInsets.isImeVisible
    val beside = show && wide
    val taken = when {
        below -> NavigationBarDefaults.windowInsets.only(WindowInsetsSides.Bottom)
        beside -> NavigationRailDefaults.windowInsets.only(WindowInsetsSides.Start)
        else -> WindowInsets(0)
    }
    Row(Modifier.fillMaxSize()) {
        if (beside) NavigationRail {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                places.forEach { p -> NavigationRailItem(p == here, { onGo(p) }, { Icon(p.icon, null) }, label = { PlaceName(p) }) }
            }
        }
        Column(Modifier.weight(1f)) {
            Box(Modifier.weight(1f).consumeWindowInsets(taken)) { content() }
            if (below) NavigationBar {
                places.forEach { p -> NavigationBarItem(p == here, { onGo(p) }, { Icon(p.icon, null) }, label = { PlaceName(p) }) }
            }
        }
    }
}

@Composable
private fun PlaceName(place: Place) = Text(place.title, maxLines = 1, overflow = TextOverflow.Ellipsis)
