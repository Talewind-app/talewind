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
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Density

/**
 * The places in the bar that's on nearly every screen, the player included. Library and Series are those
 * of the server used last. `Phone` has what's on this phone, and is called Library while there's no server.
 */
enum class Place(val title: String, val icon: ImageVector) {
    Home("Home", Icons.Default.Home),
    Library("Library", Icons.AutoMirrored.Filled.LibraryBooks),
    Series("Series", Icons.Default.CollectionsBookmark),
    Phone("On phone", Icons.Default.PhoneAndroid),
    Podcasts("Podcasts", Icons.Default.Podcasts),
    Music("Music", Icons.Default.MusicNote),
    Settings("Settings", Icons.Default.Settings),
}

private const val MOST_PLACES = 5

/** The places for the bar, and those that don't fit, for the top of the home screen. `open` is the server that's being browsed. */
@Composable
fun places(open: String?, here: Place?): Pair<List<Place>, List<Place>> {
    val accounts = LocalContext.current.talewind.servers
    val clients by accounts.clients.collectAsState()
    val server = remember(clients, open) { clients[open ?: accounts.last] }
    val podcasts = hasPodcasts()
    val music = hasMusic()
    val all = Place.entries.filter {
        when (it) {
            Place.Library -> server != null
            Place.Series -> server?.hasSeries() == true
            // Only for those who use them: this is a book player first.
            Place.Podcasts -> podcasts || it == here
            Place.Music -> music || it == here
            else -> true
        }
    }
    return all.take(MOST_PLACES) to all.drop(MOST_PLACES)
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
fun WithPlaces(show: Boolean, places: List<Place>, here: Place?, onGo: (Place) -> Unit, content: @Composable () -> Unit) {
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
                places.forEach { p -> NavigationRailItem(p == here, { onGo(p) }, { Icon(p.icon, null) }, label = { PlaceName(p, places) }) }
            }
        }
        Column(Modifier.weight(1f)) {
            Box(Modifier.weight(1f).consumeWindowInsets(taken)) { content() }
            if (below) NavigationBar {
                places.forEach { p -> NavigationBarItem(p == here, { onGo(p) }, { Icon(p.icon, null) }, label = { PlaceName(p, places) }) }
            }
        }
    }
}

@Composable
private fun PlaceName(place: Place, among: List<Place>) {
    // Five names side by side have no room to double in size.
    val density = LocalDensity.current
    CompositionLocalProvider(LocalDensity provides Density(density.density, density.fontScale.coerceAtMost(1.3f))) {
        Text(if (place == Place.Phone && Place.Library !in among) Place.Library.title else place.title, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}
