package app.talewind

import android.app.Application
import android.content.Context
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import uniffi.talewind_core.BookLibrary
import uniffi.talewind_core.SleepTimer

class TalewindApp : Application() {
    lateinit var library: BookLibrary
        private set
    lateinit var absAccount: AbsAccount
        private set

    lateinit var settings: Settings
        private set
    val loader by lazy { BookLoader(this) }

    /** The sleep timer. The player service counts it down, so it works with the screen closed. */
    val sleep = MutableStateFlow<SleepTimer>(SleepTimer.Off)

    /** Takes a book out of the player, if it's in it. Set by the player service while it runs. */
    var unloadBook: ((Long) -> Unit)? = null

    /** Goes up whenever something in the library changed, so that open screens read it again. */
    val libraryChanges = MutableStateFlow(0)

    fun libraryChanged() = libraryChanges.update { it + 1 }

    /** For work that must outlive a screen or the player, such as sending progress to a server. */
    val backgroundScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    override fun onCreate() {
        super.onCreate()
        library = BookLibrary.open(getDatabasePath("library.db").also { it.parentFile?.mkdirs() }.path)
        absAccount = AbsAccount(this)
        settings = Settings(this)
    }
}

val Context.talewind: TalewindApp get() = applicationContext as TalewindApp
val Context.library: BookLibrary get() = talewind.library
