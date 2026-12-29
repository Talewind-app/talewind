package app.talewind

import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.Logout
import androidx.compose.material.icons.filled.Clear
import androidx.compose.material.icons.filled.MusicNote
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Shuffle
import androidx.compose.material.icons.filled.SkipNext
import androidx.compose.material.icons.filled.SkipPrevious
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.snapshots.SnapshotStateList
import androidx.compose.runtime.toMutableStateList
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.autofill.ContentType
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalAutofillManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.contentType
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import coil3.compose.AsyncImage
import coil3.request.ImageRequest
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import uniffi.talewind_core.MusicAlbum
import uniffi.talewind_core.MusicOrder
import uniffi.talewind_core.MusicSong

/** An artist or album that's open. */
private data class Opened(val isAlbum: Boolean, val id: String, val name: String)

private val OpenedSaver = listSaver<SnapshotStateList<Opened>, String>(
    save = { all -> all.flatMap { listOf(it.isAlbum.toString(), it.id, it.name) } },
    restore = { all -> all.chunked(3).map { (album, id, name) -> Opened(album.toBoolean(), id, name) }.toMutableStateList() },
)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun MusicScreen(snackbar: SnackbarHostState, onBack: () -> Unit) {
    val music = LocalContext.current.talewind.music
    var onPhone by rememberSaveable { mutableStateOf(music.onPhone) }
    val source by (if (onPhone) music.phone else music.server).collectAsState()
    val opened = rememberSaveable(saver = OpenedSaver) { mutableStateListOf() }
    var tab by rememberSaveable { mutableIntStateOf(0) }
    var query by rememberSaveable { mutableStateOf<String?>(null) }
    var leaving by remember { mutableStateOf(false) }
    /** Goes up to ask the server again. */
    var round by remember { mutableIntStateOf(0) }
    val here = opened.lastOrNull()
    val back = {
        when {
            opened.isNotEmpty() -> opened.removeAt(opened.lastIndex).let {}
            query != null -> query = null
            else -> onBack()
        }
    }
    BackHandler(onBack = back)
    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    val typed = query
                    if (here == null && typed != null && source != null) SearchField(typed) { query = it }
                    else Text(here?.name ?: "Music", maxLines = 1, overflow = TextOverflow.Ellipsis)
                },
                navigationIcon = { IconButton(onClick = back) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Back") } },
                actions = {
                    if (source != null && here == null && query == null) {
                        IconButton(onClick = { query = "" }) { Icon(Icons.Default.Search, "Search music") }
                        IconButton(onClick = { music.forget(); round++ }) { Icon(Icons.Default.Refresh, "Refresh") }
                        if (!onPhone) IconButton(onClick = { leaving = true }) { Icon(Icons.AutoMirrored.Filled.Logout, "Sign out") }
                    }
                },
            )
        },
        bottomBar = { MusicBar(music) },
        snackbarHost = { SnackbarHost(snackbar) },
    ) { padding ->
        Column(Modifier.padding(padding).fillMaxSize()) {
            val open: (Opened) -> Unit = { opened.add(it) }
            val typed = query
            val from = source
            if (from == null || (here == null && typed == null)) Row(Modifier.padding(horizontal = 16.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                val choose = { phone: Boolean -> onPhone = phone; music.onPhone = phone; opened.clear(); query = null }
                FilterChip(onPhone, onClick = { choose(true) }, label = { Text("On this phone") })
                FilterChip(!onPhone, onClick = { choose(false) }, label = { Text("Music server") })
            }
            when {
                from == null -> if (onPhone) PhonePermission(music) else MusicSignIn(music)
                here != null && here.isAlbum -> AlbumSongs(here, from, music)
                here != null -> Asking(from, "artist ${here.id}", { it.artistAlbums(here.id) }) { albums ->
                    AlbumList(albums, showArtist = false, onOpen = open)
                }
                typed != null -> Found(typed.trim(), from, music, open)
                else -> {
                    val tabs = listOfNotNull("Artists", "Albums", "New", "Songs".takeIf { onPhone })
                    val shown = tab.coerceAtMost(tabs.lastIndex)
                    TabRow(shown) {
                        tabs.forEachIndexed { i, name -> Tab(shown == i, onClick = { tab = i }, text = { Text(name) }) }
                    }
                    key(shown, round, from) {
                        when (shown) {
                            0 -> Asking(from, "artists", { it.artists() }) { artists ->
                                if (artists.isEmpty()) Nothing(none(onPhone))
                                LazyColumn(Modifier.fillMaxSize()) {
                                    items(artists) { a ->
                                        Entry(a.name, a.albums?.let { if (it == 1u) "1 album" else "$it albums" }, a.cover) { open(Opened(false, a.id, a.name)) }
                                    }
                                }
                            }
                            1 -> AllAlbums(MusicOrder.NAME, from, music, open)
                            2 -> AllAlbums(MusicOrder.NEWEST, from, music, open)
                            else -> AllSongs(from, music)
                        }
                    }
                }
            }
        }
    }
    if (leaving) AlertDialog(
        onDismissRequest = { leaving = false },
        title = { Text("Sign out of the music server?") },
        text = { Text("Your books aren't affected.") },
        confirmButton = { TextButton(onClick = { leaving = false; opened.clear(); query = null; music.signOut() }) { Text("Sign out") } },
        dismissButton = { TextButton(onClick = { leaving = false }) { Text("Cancel") } },
    )
}

@Composable
private fun SearchField(text: String, onChange: (String) -> Unit) {
    TextField(
        text, onChange,
        placeholder = { Text("Search music") },
        singleLine = true,
        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
        trailingIcon = { if (text.isNotEmpty()) IconButton(onClick = { onChange("") }) { Icon(Icons.Default.Clear, "Clear") } },
        colors = TextFieldDefaults.colors(
            focusedContainerColor = Color.Transparent, unfocusedContainerColor = Color.Transparent,
            focusedIndicatorColor = Color.Transparent, unfocusedIndicatorColor = Color.Transparent,
        ),
        modifier = Modifier.fillMaxWidth(),
    )
}

/** Asks the server for something and shows it, or why that didn't work. */
@Composable
private fun <T : Any> Asking(from: MusicSource, name: String, ask: (MusicSource) -> T, show: @Composable (T) -> Unit) {
    val music = LocalContext.current.talewind.music
    var tries by remember(from, name) { mutableIntStateOf(0) }
    var answer by remember(from, name) { mutableStateOf<Result<T>?>(null) }
    LaunchedEffect(from, name, tries) {
        answer = null
        answer = try {
            Result.success(music.fetch(from, name, ask))
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Result.failure(e)
        }
    }
    answer?.fold(onSuccess = { show(it) }, onFailure = { Problem(it) { tries++ } }) ?: Waiting()
}

@Composable
private fun Waiting() = Box(Modifier.fillMaxWidth().padding(32.dp), contentAlignment = Alignment.Center) { CircularProgressIndicator() }

@Composable
private fun Nothing(text: String) = Text(text, Modifier.padding(24.dp), color = MaterialTheme.colorScheme.onSurfaceVariant)

@Composable
private fun Problem(e: Throwable, onRetry: () -> Unit) = Column(Modifier.padding(24.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
    Text(e.message ?: "That didn't work.", color = MaterialTheme.colorScheme.error)
    Button(onClick = onRetry) { Text("Try again") }
}

@Composable
private fun Entry(title: String, below: String?, cover: String?, onClick: () -> Unit) = ListItem(
    modifier = Modifier.clickable(onClick = onClick),
    leadingContent = { MusicCover(cover, 48) },
    headlineContent = { Text(title, maxLines = 1, overflow = TextOverflow.Ellipsis) },
    supportingContent = below?.let { { Text(it, maxLines = 1, overflow = TextOverflow.Ellipsis) } },
)

private fun MusicAlbum.below(showArtist: Boolean) = listOfNotNull(artist.takeIf { showArtist }, year?.toString()).joinToString(" · ").ifEmpty { null }

@Composable
private fun AlbumList(albums: List<MusicAlbum>, showArtist: Boolean, onOpen: (Opened) -> Unit) = LazyColumn(Modifier.fillMaxSize()) {
    items(albums) { a -> Entry(a.name, a.below(showArtist), a.cover) { onOpen(Opened(true, a.id, a.name)) } }
}

/** All albums, read a page at a time as the person scrolls. */
@Composable
private fun AllAlbums(order: MusicOrder, from: MusicSource, music: Music, onOpen: (Opened) -> Unit) {
    val albums = remember { mutableStateListOf<MusicAlbum>() }
    var page by remember { mutableIntStateOf(0) }
    var more by remember { mutableStateOf(true) }
    var problem by remember { mutableStateOf<Throwable?>(null) }
    var tries by remember { mutableIntStateOf(0) }
    LazyColumn(Modifier.fillMaxSize()) {
        items(albums) { a -> Entry(a.name, a.below(showArtist = true), a.cover) { onOpen(Opened(true, a.id, a.name)) } }
        val e = problem
        if (e != null) {
            item { Problem(e) { problem = null; tries++ } }
        } else if (more) {
            item(key = "more") {
                Waiting()
                LaunchedEffect(page, tries) {
                    try {
                        val next = music.fetch(from, "albums $order $page") { it.albums(order, page.toUInt(), ALBUMS_AT_ONCE) }
                        albums += next.albums
                        more = next.hasMore
                        page++
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        problem = e
                    }
                }
            }
        } else if (albums.isEmpty()) {
            item { Nothing(none(from is PhoneSongs)) }
        }
    }
}

private fun none(onPhone: Boolean) =
    if (onPhone) "No music on this phone yet.  Files that are in your book library don't show up here." else "No music on this server yet."

@Composable
private fun AllSongs(from: MusicSource, music: Music) = Asking(from, "songs", { it.allSongs().orEmpty() }) { songs ->
    val now by music.now.collectAsState()
    if (songs.isEmpty()) return@Asking Nothing(none(from is PhoneSongs))
    LazyColumn(Modifier.fillMaxSize()) {
        item {
            Button(onClick = { music.play(songs.shuffled(), 0) }, Modifier.padding(16.dp)) {
                Icon(Icons.Default.Shuffle, null)
                Text("Shuffle all")
            }
        }
        itemsIndexed(songs) { i, s -> SongRow(s, null, s.artist, now?.song?.id == s.id) { music.play(songs, i) } }
    }
}

/** Asks to read the phone's music. After two refusals Android stops asking, and only its settings help. */
@Composable
private fun PhonePermission(music: Music) {
    val context = LocalContext.current
    var refused by rememberSaveable { mutableStateOf(false) }
    val ask = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { if (it) music.forget() else refused = true }
    // The person may come back from Android's settings.
    LifecycleResumeEffect(Unit) {
        if (PhoneSongs.allowed(context)) music.forget()
        onPauseOrDispose {}
    }
    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text("Play the MP3s and other music files on this phone.  Android asks you to allow it first.  Your audiobooks stay in the library.")
        Button(onClick = { ask.launch(PhoneSongs.PERMISSION) }) { Text("Find my music") }
        if (refused) {
            Text("Talewind isn't allowed to read the music.  If Android doesn't ask again, allow it in the app's settings, under Permissions.")
            TextButton(onClick = {
                context.startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", context.packageName, null)))
            }) { Text("Open the app's settings") }
        }
    }
}

@Composable
private fun Found(query: String, from: MusicSource, music: Music, onOpen: (Opened) -> Unit) {
    // Waits for a pause in the typing.
    var asked by remember { mutableStateOf(query) }
    LaunchedEffect(query) { delay(400); asked = query }
    if (asked.isEmpty()) return Nothing("Find artists, albums and songs.")
    Asking(from, "search $asked", { it.search(asked) }) { found ->
        if (found.artists.isEmpty() && found.albums.isEmpty() && found.songs.isEmpty()) return@Asking Nothing("Nothing found.")
        val now by music.now.collectAsState()
        LazyColumn(Modifier.fillMaxSize()) {
            if (found.artists.isNotEmpty()) item { MusicHeading("Artists") }
            items(found.artists) { a -> Entry(a.name, null, a.cover) { onOpen(Opened(false, a.id, a.name)) } }
            if (found.albums.isNotEmpty()) item { MusicHeading("Albums") }
            items(found.albums) { a -> Entry(a.name, a.below(showArtist = true), a.cover) { onOpen(Opened(true, a.id, a.name)) } }
            if (found.songs.isNotEmpty()) item { MusicHeading("Songs") }
            itemsIndexed(found.songs) { i, s -> SongRow(s, null, s.artist, now?.song?.id == s.id) { music.play(found.songs, i) } }
        }
    }
}

@Composable
private fun MusicHeading(text: String) =
    Text(text, Modifier.padding(start = 16.dp, top = 16.dp, bottom = 4.dp), style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.primary)

@Composable
private fun AlbumSongs(album: Opened, from: MusicSource, music: Music) = Asking(from, "album ${album.id}", { it.songs(album.id) }) { songs ->
    val now by music.now.collectAsState()
    val discs = songs.distinctBy { it.disc }.size > 1
    // On a collection, every song says whose it is.
    val various = songs.distinctBy { it.artist }.size > 1
    LazyColumn(Modifier.fillMaxSize()) {
        item {
            Row(Modifier.fillMaxWidth().padding(16.dp), horizontalArrangement = Arrangement.spacedBy(16.dp), verticalAlignment = Alignment.CenterVertically) {
                MusicCover(songs.firstOrNull()?.cover, 112)
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    songs.firstOrNull()?.artist?.takeIf { !various }?.let { Text(it, style = MaterialTheme.typography.titleMedium) }
                    Text("${if (songs.size == 1) "1 song" else "${songs.size} songs"} · ${clock(songs.sumOf { it.durationSecs })}", color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Button(onClick = { music.play(songs, 0) }, enabled = songs.isNotEmpty()) {
                        Icon(Icons.Default.PlayArrow, null)
                        Text("Play album")
                    }
                }
            }
        }
        itemsIndexed(songs) { i, s ->
            if (discs && (i == 0 || songs[i - 1].disc != s.disc)) MusicHeading("Disc ${s.disc}")
            SongRow(s, s.track?.toString() ?: "", s.artist.takeIf { various }, now?.song?.id == s.id) { music.play(songs, i) }
        }
    }
}

@Composable
private fun SongRow(song: MusicSong, number: String?, below: String?, current: Boolean, onClick: () -> Unit) = ListItem(
    modifier = Modifier.clickable(onClickLabel = "Play", onClick = onClick),
    leadingContent = {
        if (number == null) MusicCover(song.cover, 48)
        else Box(Modifier.widthIn(min = 24.dp), contentAlignment = Alignment.Center) {
            if (current) Icon(Icons.Default.MusicNote, "Now playing", tint = MaterialTheme.colorScheme.primary) else Text(number)
        }
    },
    headlineContent = {
        Text(
            song.title, maxLines = 1, overflow = TextOverflow.Ellipsis,
            color = if (current) MaterialTheme.colorScheme.primary else Color.Unspecified, fontWeight = if (current) FontWeight.Bold else null,
        )
    },
    supportingContent = below?.let { { Text(it, maxLines = 1, overflow = TextOverflow.Ellipsis) } },
    trailingContent = { if (song.durationSecs > 0) Text(clock(song.durationSecs)) },
)

@Composable
private fun MusicCover(cover: String?, size: Int) {
    val context = LocalContext.current
    val client by context.talewind.music.client.collectAsState()
    Box(Modifier.size(size.dp).clip(RoundedCornerShape(8.dp)).background(MaterialTheme.colorScheme.surfaceVariant), contentAlignment = Alignment.Center) {
        Icon(Icons.Default.MusicNote, contentDescription = null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
        if (cover == null) return@Box
        if (PhoneSongs.has(cover)) return@Box AsyncImage(PhoneSongs.cover(cover), null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
        val from = client ?: return@Box
        val request = remember(from, cover) {
            // The address holds the sign-in, so the picture is kept under its own name.
            val name = "music ${context.talewind.music.account.value?.serverUrl} $cover"
            ImageRequest.Builder(context).data(from.coverUrl(cover)).memoryCacheKey(name).diskCacheKey(name).build()
        }
        AsyncImage(request, null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
    }
}

/** What's playing, with its buttons. Nothing when there's no music on. */
@Composable
private fun MusicBar(music: Music) {
    val now by music.now.collectAsState()
    val playing = now ?: return
    var at by remember { mutableFloatStateOf(0f) }
    var dragging by remember { mutableStateOf<Float?>(null) }
    LaunchedEffect(playing) {
        while (true) {
            at = (music.player?.currentPosition ?: 0) / 1000f
            if (!playing.playing) break
            delay(500)
        }
    }
    Surface(tonalElevation = 3.dp) {
        Column(Modifier.navigationBarsPadding().padding(horizontal = 12.dp, vertical = 8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                MusicCover(playing.song.cover, 48)
                Column(Modifier.weight(1f)) {
                    Text(playing.song.title, maxLines = 1, overflow = TextOverflow.Ellipsis, fontWeight = FontWeight.Bold)
                    playing.song.artist?.let { Text(it, maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodySmall) }
                }
                IconButton(onClick = { music.player?.seekToPrevious() }) { Icon(Icons.Default.SkipPrevious, "Previous song") }
                FilledIconButton(onClick = music::playOrPause) {
                    if (playing.playing) Icon(Icons.Default.Pause, "Pause music") else Icon(Icons.Default.PlayArrow, "Play music")
                }
                IconButton(onClick = { music.player?.seekToNextMediaItem() }, enabled = playing.hasNext) { Icon(Icons.Default.SkipNext, "Next song") }
            }
            val length = playing.song.durationSecs.toFloat()
            if (length > 0) Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                val shown = (dragging ?: at).coerceIn(0f, length)
                Text(clock(shown.toDouble()), style = MaterialTheme.typography.bodySmall)
                Slider(
                    shown, { dragging = it }, Modifier.weight(1f).semantics { contentDescription = "Place in the song" }, valueRange = 0f..length,
                    onValueChangeFinished = {
                        dragging?.let { music.player?.seekTo((it * 1000).toLong()); at = it }
                        dragging = null
                    },
                )
                Text(clock(length.toDouble()), style = MaterialTheme.typography.bodySmall)
            }
        }
    }
}

@Composable
private fun MusicSignIn(music: Music) {
    var server by rememberSaveable { mutableStateOf("") }
    var username by rememberSaveable { mutableStateOf("") }
    var password by remember { mutableStateOf("") }
    val headers = rememberHeaderFields(emptyList())
    var showHeaders by rememberSaveable { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var problem by remember { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()
    val autofill = LocalAutofillManager.current
    DisposableEffect(autofill) { onDispose { autofill?.cancel() } }
    val ready = !busy && server.isNotBlank() && username.isNotBlank()
    val submit: () -> Unit = {
        busy = true
        problem = null
        scope.launch {
            try {
                music.signIn(server, username.trim(), password, headers.toHeaders())
                autofill?.commit()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                problem = e.message ?: "Couldn't sign in."
            } finally {
                busy = false
            }
        }
    }
    Column(Modifier.fillMaxSize().imePadding().verticalScroll(rememberScrollState()).padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text("Play music from your own server: Navidrome, or another one that works with Subsonic apps.  Sign in with the address, username and password you use in the browser.")
        OutlinedTextField(
            server, { server = it }, Modifier.fillMaxWidth(), label = { Text("Server address") }, placeholder = { Text("music.example.com") }, singleLine = true,
            keyboardOptions = KeyboardOptions(autoCorrectEnabled = false, keyboardType = KeyboardType.Uri, imeAction = ImeAction.Next),
        )
        OutlinedTextField(
            username, { username = it }, Modifier.fillMaxWidth().semantics { contentType = ContentType.Username }, label = { Text("Username") }, singleLine = true,
            keyboardOptions = KeyboardOptions(autoCorrectEnabled = false, imeAction = ImeAction.Next),
        )
        SecretField(
            "Password", password, { password = it }, Modifier.semantics { contentType = ContentType.Password }, imeAction = ImeAction.Done,
            keyboardActions = KeyboardActions(onDone = { defaultKeyboardAction(ImeAction.Done); if (ready) submit() }),
        )
        problem?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        if (showHeaders) HeaderForm(headers, "They're kept with this server once you've signed in.") else TextButton(onClick = { showHeaders = true }) { Text("Extra headers, such as for Cloudflare Access") }
        Button(onClick = submit, enabled = ready) { Text(if (busy) "Signing in…" else "Sign in") }
    }
}

private const val ALBUMS_AT_ONCE = 100u
