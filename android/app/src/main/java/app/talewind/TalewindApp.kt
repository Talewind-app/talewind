package app.talewind

import android.app.Application
import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import androidx.work.WorkManager
import coil3.ImageLoader
import coil3.PlatformContext
import coil3.SingletonImageLoader
import coil3.network.okhttp.OkHttpNetworkFetcherFactory
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import okhttp3.Call
import okhttp3.EventListener
import okhttp3.OkHttpClient
import uniffi.talewind_core.BookLibrary
import uniffi.talewind_core.LibraryException
import uniffi.talewind_core.SleepTimer
import java.io.IOException

/** Where a book is, and how fast it really goes when that's known: shortened pauses don't always reach the chosen speed. */
class Playing(val bookId: Long?, val positionSecs: Double, val realSpeed: Float?, val isPlaying: Boolean)

class TalewindApp : Application(), SingletonImageLoader.Factory {
    lateinit var library: BookLibrary
        private set

    /**
     * Why the library couldn't be opened, such as a full phone. Nothing after it in [onCreate] has run then, so
     * [MainActivity] shows only this, with a way to send a report. Null when all is well.
     */
    var libraryProblem: String? = null
        private set
    lateinit var servers: ServerAccounts
        private set

    lateinit var settings: Settings
        private set
    lateinit var downloads: Downloads
        private set
    lateinit var linked: LinkedFolders
        private set
    lateinit var opened: OpenedFiles
        private set
    lateinit var hardcover: Hardcover
        private set
    lateinit var pdfs: Pdfs
        private set
    lateinit var ebooks: Ebooks
        private set
    val clips by lazy { Clips(this) }

    /** Android can ask for cloud folders before [onCreate] has run. */
    val clouds by lazy { CloudAccounts(this) }
    val loader by lazy { BookLoader(this) }

    /** Whether the extras are unlocked. */
    val supporter by lazy { MutableStateFlow(Supporter.installed(this)) }

    /** The speed to play at: what was picked, within what's unlocked. The pick itself stays saved. */
    fun allowedSpeed(picked: Float) = if (supporter.value) picked else picked.coerceAtMost(Supporter.FREE_SPEED)

    /** Keeps a speed the person picked: for this book, or for all of them. */
    fun saveSpeed(bookId: Long?, speed: Float) {
        if (settings.now.globalSpeedOn) settings.update { it.copy(globalSpeed = speed) }
        else if (bookId != null) library.setSpeed(bookId, speed)
    }

    /** The sleep timer. The player service counts it down, so it works with the screen closed. */
    val sleep = MutableStateFlow<SleepTimer>(SleepTimer.Off)

    /** What's in the player right now. Set by the player service while it runs. */
    var playing: (() -> Playing)? = null

    val podcasts by lazy { PodcastFeeds(this) }
    val music by lazy { Music(this) }
    val backups by lazy { Backups(this) }
    val widgets by lazy { Widgets(this) }
    val watch by lazy { WatchLink(this) }
    val alarms by lazy { Alarms(this) }

    /** Hands a press on the widget to the player, or false when it has no book. Set by the player service while it runs. */
    var widgetPressed: ((WidgetButton) -> Boolean)? = null

    /** Takes a book out of the player, if it's in it. Set by the player service while it runs. */
    var unloadBook: ((Long) -> Unit)? = null

    /** Goes up whenever something in the library changed, so that open screens read it again. */
    val libraryChanges = MutableStateFlow(0)

    fun libraryChanged() = libraryChanges.update { it + 1 }

    /** The app is open in front of the person. */
    @Volatile var onScreen = false

    /** For work that must outlive a screen or the player, such as sending progress to a server. */
    val backgroundScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    override fun onCreate() {
        super.onCreate()
        AppLog.start(this)
        servers = ServerAccounts(this)
        library = try {
            BookLibrary.open(getDatabasePath("library.db").also { it.parentFile?.mkdirs() }.path)
        } catch (e: LibraryException) {
            // Going on with an empty library instead would clean up the downloads and copies of the books that aren't in it.
            AppLog.w("The library couldn't be opened", e)
            libraryProblem = e.message ?: "$e"
            return
        }
        followNetwork()
        settings = Settings(this)
        downloads = Downloads(this)
        linked = LinkedFolders(this)
        opened = OpenedFiles(this)
        opened.cleanUp()
        hardcover = Hardcover(this)
        pdfs = Pdfs(this)
        pdfs.cleanUp()
        ebooks = Ebooks(this)
        ebooks.cleanUp()
        widgets.follow()
        watch.follow()
        logDownloads()
        alarms.schedule()
        backgroundScope.launch { podcasts.schedule() }
    }

    /** Called right away too, for the network the app starts on. */
    private fun followNetwork() = getSystemService(ConnectivityManager::class.java).registerDefaultNetworkCallback(
        object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) { backgroundScope.launch { servers.networkChanged() } }
        },
    )

    /** Notes how downloads go, and why Android stopped them. */
    private fun logDownloads() {
        backgroundScope.launch {
            var before = downloads.states.value
            downloads.states.collect { now ->
                for ((id, state) in now) {
                    val old = before[id]
                    // Every tenth of a download is enough.
                    val same = if (state is DownloadState.Running && old is DownloadState.Running) (state.fraction * 10).toInt() == (old.fraction * 10).toInt() else state == old
                    if (!same) AppLog.i("Download of book $id: $state")
                }
                (before.keys - now.keys).forEach { AppLog.i("Download of book $it: removed") }
                before = now
            }
        }
        backgroundScope.launch {
            WorkManager.getInstance(this@TalewindApp).getWorkInfosForUniqueWorkFlow(Downloads.WORK)
                .map { all -> all.map { "${it.state}, tried ${it.runAttemptCount} times, last stopped for reason ${it.stopReason}" } }
                .distinctUntilChanged()
                .collect { if (it.isNotEmpty()) AppLog.i("Downloader: ${it.joinToString()}") }
        }
    }

    /** For everything fetched from a server outside the core and the player: covers and downloads. */
    val http by lazy {
        OkHttpClient.Builder()
            // A cover or file may have been looked up on another network.
            .addInterceptor { chain -> chain.proceed(chain.request().newBuilder().url(servers.currentUrl(chain.request().url.toString())).build()) }
            // Runs again for each redirect, so the headers never follow one to another site.
            .addNetworkInterceptor { chain ->
                val request = chain.request().newBuilder()
                val url = chain.request().url.toString()
                (music.headersFor(url) + servers.headersFor(url)).forEach { (name, value) -> request.header(name, value) }
                chain.proceed(request.build())
            }
            .eventListener(object : EventListener() {
                override fun callFailed(call: Call, ioe: IOException) {
                    if (!call.isCanceled()) AppLog.w("A cover or download broke off", ioe)
                }
            })
            .build()
    }

    override fun newImageLoader(context: PlatformContext): ImageLoader = ImageLoader.Builder(context)
        .components { add(OkHttpNetworkFetcherFactory(callFactory = { http })) }
        .build()
}

val Context.talewind: TalewindApp get() = applicationContext as TalewindApp
val Context.library: BookLibrary get() = talewind.library
