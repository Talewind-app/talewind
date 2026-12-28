package app.talewind

import android.content.ClipData
import android.content.Context
import android.net.Uri
import android.content.Intent
import android.media.MediaPlayer
import androidx.annotation.OptIn
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.core.content.FileProvider
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.Clock
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSourceBitmapLoader
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.TransferListener
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.transformer.Composition
import androidx.media3.transformer.DefaultAssetLoaderFactory
import androidx.media3.transformer.DefaultDecoderFactory
import androidx.media3.transformer.EditedMediaItem
import androidx.media3.transformer.EditedMediaItemSequence
import androidx.media3.transformer.ExportException
import androidx.media3.transformer.ExportResult
import androidx.media3.transformer.Transformer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import uniffi.talewind_core.Book
import uniffi.talewind_core.ServerException
import java.io.File
import java.io.IOException
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/** Files and http as usual, plus the sign-in and extra headers on requests to the servers and only there. */
@OptIn(UnstableApi::class)
fun bookDataSources(context: Context): DataSource.Factory {
    val http = DefaultHttpDataSource.Factory().setUserAgent("Talewind")
    // Podcasts are often passed on from https to http and back, to count their listeners.
    val web = DefaultHttpDataSource.Factory().setUserAgent("Talewind").setAllowCrossProtocolRedirects(true)
    return DataSource.Factory { ServerOrWeb(context, DefaultDataSource(context, http.createDataSource()), DefaultDataSource(context, web.createDataSource())) }
}

@OptIn(UnstableApi::class)
private class ServerOrWeb(private val context: Context, private val server: DataSource, private val web: DataSource) : DataSource {
    private var used: DataSource = web

    override fun addTransferListener(listener: TransferListener) {
        server.addTransferListener(listener)
        web.addTransferListener(listener)
    }

    override fun open(spec: DataSpec): Long {
        // Runs on a loading thread for every connection, so a long book outlives its hourly tokens.
        val servers = context.talewind.servers
        val url = servers.currentUrl(spec.uri.toString())
        val headers = servers.headersFor(url)
        used = if (headers.isEmpty()) web else server
        return used.open(if (headers.isEmpty()) spec else spec.withUri(Uri.parse(url)).withAdditionalHeaders(headers))
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int) = used.read(buffer, offset, length)
    override fun getUri() = used.uri
    override fun getResponseHeaders() = used.responseHeaders
    override fun close() = used.close()
}

/** Cuts short pieces out of books, as sound files that any app can take. */
@OptIn(UnstableApi::class)
class Clips(private val app: TalewindApp) {
    private val folder = File(app.cacheDir, "clips")

    /** Throws [ServerException], [NotReady] or [IOException]. */
    suspend fun make(book: Book, from: Double, to: Double): File {
        val loaded = app.loader.load(book.id) ?: throw IOException("The book is gone")
        val file = withContext(Dispatchers.IO) {
            folder.mkdirs()
            // An app that got a clip may still be sending it.
            folder.listFiles().orEmpty().filter { it.lastModified() < System.currentTimeMillis() - KEEP_MS }.forEach { it.delete() }
            val name = book.title.replace(Regex("[^\\p{L}\\p{N} ]"), "").trim().take(60).trim().ifEmpty { "Clip" }
            File(folder, "$name ${clock(from).replace(':', '.')} ${(to - from).toInt()}s.m4a")
        }
        val parts = loaded.items.mapIndexedNotNull { i, item ->
            val start = item.startSecs
            val end = loaded.items.getOrNull(i + 1)?.startSecs ?: Double.MAX_VALUE
            if (end <= from || start >= to) return@mapIndexedNotNull null
            val piece = MediaItem.ClippingConfiguration.Builder().setStartPositionMs(((from - start).coerceAtLeast(0.0) * 1000).toLong())
            if (to < end) piece.setEndPositionMs(((to - start) * 1000).toLong())
            EditedMediaItem.Builder(item.buildUpon().setClippingConfiguration(piece.build()).build()).setRemoveVideo(true).build()
        }
        if (parts.isEmpty()) throw IOException("Nothing there")
        export(Composition.Builder(EditedMediaItemSequence.Builder(parts).build()).build(), file)
        return file
    }

    private suspend fun export(what: Composition, to: File) = withContext(Dispatchers.Main) {
        suspendCancellableCoroutine { waiting ->
            val sources = DefaultMediaSourceFactory(app).setDataSourceFactory(bookDataSources(app))
            val transformer = Transformer.Builder(app)
                .setAudioMimeType(MimeTypes.AUDIO_AAC)
                .setAssetLoaderFactory(DefaultAssetLoaderFactory(app, DefaultDecoderFactory(app), Clock.DEFAULT, sources, DataSourceBitmapLoader(app)))
                .addListener(object : Transformer.Listener {
                    override fun onCompleted(composition: Composition, result: ExportResult) = waiting.resume(Unit)
                    override fun onError(composition: Composition, result: ExportResult, e: ExportException) {
                        to.delete()
                        waiting.resumeWithException(IOException(e))
                    }
                })
                .build()
            transformer.start(what, to.path)
            waiting.invokeOnCancellation {
                app.mainExecutor.execute {
                    transformer.cancel()
                    to.delete()
                }
            }
        }
    }

    fun share(context: Context, book: Book, from: Double, clip: File) {
        val uri = FileProvider.getUriForFile(app, "${app.packageName}.shared", clip)
        val send = Intent(Intent.ACTION_SEND).setType("audio/mp4")
            .putExtra(Intent.EXTRA_STREAM, uri)
            .putExtra(Intent.EXTRA_TEXT, "From “${book.title}”" + book.author?.let { " by $it" }.orEmpty() + ", at ${clock(from)}")
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        send.clipData = ClipData.newRawUri(null, uri)
        context.startActivity(Intent.createChooser(send, "Share clip"))
    }

    private companion object {
        const val KEEP_MS = 24 * 60 * 60 * 1000L
    }
}

private val LENGTHS = listOf(15 to "15 seconds", 30 to "30 seconds", 60 to "1 minute", 120 to "2 minutes")
const val CLIP_SECS = 30

/** Picks where a clip starts and how long it is, to listen to and to share. */
@Composable
fun ClipPanel(book: Book, durationSecs: Double, startSecs: Double, onListen: () -> Unit, onDone: () -> Unit) {
    val context = LocalContext.current
    val clips = context.talewind.clips
    val scope = rememberCoroutineScope()
    val latest = (durationSecs - 5).coerceAtLeast(0.0)
    var from by remember { mutableDoubleStateOf(startSecs.coerceIn(0.0, latest)) }
    var length by remember { mutableIntStateOf(CLIP_SECS) }
    var making by remember { mutableStateOf<Job?>(null) }
    var made by remember { mutableStateOf<File?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var playing by remember { mutableStateOf<MediaPlayer?>(null) }

    fun stop() {
        playing?.release()
        playing = null
    }
    fun change(edit: () -> Unit) {
        stop()
        making?.cancel()
        making = null
        made = null
        error = null
        edit()
    }
    fun withClip(use: (File) -> Unit) {
        made?.let { return use(it) }
        error = null
        making = scope.launch {
            try {
                val clip = clips.make(book, from, minOf(from + length, durationSecs))
                made = clip
                use(clip)
            } catch (e: ServerException) {
                error = e.message
            } catch (e: NotReady) {
                error = e.message
            } catch (e: IOException) {
                error = "Couldn't make this clip. If the book is on a server, check the connection."
            }
            making = null
        }
    }
    DisposableEffect(Unit) { onDispose { stop() } }

    Text("Share a clip", Modifier.padding(horizontal = 16.dp), style = MaterialTheme.typography.titleLarge)
    Column(Modifier.verticalScroll(rememberScrollState()).padding(16.dp).padding(bottom = 16.dp), Arrangement.spacedBy(12.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("Starts at ${clock(from)}", Modifier.weight(1f))
            OutlinedButton(onClick = { change { from = (from - STEP_SECS).coerceAtLeast(0.0) } }, enabled = from > 0) { Text("5 s earlier") }
            OutlinedButton(onClick = { change { from = (from + STEP_SECS).coerceAtMost(latest) } }, enabled = from < latest) { Text("5 s later") }
        }
        Row(Modifier.horizontalScroll(rememberScrollState()), Arrangement.spacedBy(8.dp)) {
            LENGTHS.forEach { (secs, name) -> FilterChip(selected = length == secs, onClick = { change { length = secs } }, label = { Text(name) }) }
        }
        error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            Button(enabled = making == null, onClick = { withClip { stop(); clips.share(context, book, from, it); onDone() } }) { Text("Share") }
            TextButton(enabled = making == null, onClick = {
                if (playing != null) stop() else withClip { clip ->
                    onListen()
                    playing = runCatching {
                        MediaPlayer().apply {
                            setDataSource(clip.path)
                            setOnCompletionListener { stop() }
                            prepare()
                            start()
                        }
                    }.getOrNull()
                }
            }) { Text(if (playing != null) "Stop" else "Listen first") }
            if (making != null) {
                CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
                Text("Making the clip…")
            }
        }
    }
}

private const val STEP_SECS = 5.0
