package app.talewind

import android.app.Application
import android.content.Context
import coil3.ImageLoader
import coil3.PlatformContext
import coil3.SingletonImageLoader
import coil3.network.okhttp.OkHttpNetworkFetcherFactory
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import okhttp3.OkHttpClient
import uniffi.talewind_core.BookLibrary
import uniffi.talewind_core.SleepTimer

/** Where a book is, and how fast it really goes when that's known: shortened pauses don't always reach the chosen speed. */
class Playing(val bookId: Long?, val positionSecs: Double, val realSpeed: Float?, val isPlaying: Boolean)

class TalewindApp : Application(), SingletonImageLoader.Factory {
    lateinit var library: BookLibrary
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

    val widgets by lazy { Widgets(this) }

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
        library = BookLibrary.open(getDatabasePath("library.db").also { it.parentFile?.mkdirs() }.path)
        servers = ServerAccounts(this)
        settings = Settings(this)
        downloads = Downloads(this)
        linked = LinkedFolders(this)
        opened = OpenedFiles(this)
        opened.cleanUp()
        hardcover = Hardcover(this)
        pdfs = Pdfs(this)
        pdfs.cleanUp()
        widgets.follow()
    }

    /** For everything fetched from a server outside the core and the player: covers and downloads. */
    val http by lazy {
        OkHttpClient.Builder()
            // Runs again for each redirect, so the headers never follow one to another site.
            .addNetworkInterceptor { chain ->
                val request = chain.request().newBuilder()
                servers.headersFor(chain.request().url.toString()).forEach { (name, value) -> request.header(name, value) }
                chain.proceed(request.build())
            }
            .build()
    }

    override fun newImageLoader(context: PlatformContext): ImageLoader = ImageLoader.Builder(context)
        .components { add(OkHttpNetworkFetcherFactory(callFactory = { http })) }
        .build()
}

val Context.talewind: TalewindApp get() = applicationContext as TalewindApp
val Context.library: BookLibrary get() = talewind.library
