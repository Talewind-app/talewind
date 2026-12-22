package app.talewind

import android.app.Application
import android.content.Context
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import uniffi.talewind_core.BookLibrary

class TalewindApp : Application() {
    lateinit var library: BookLibrary
        private set
    lateinit var absAccount: AbsAccount
        private set

    /** For work that must outlive a screen or the player, such as sending progress to a server. */
    val backgroundScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    override fun onCreate() {
        super.onCreate()
        library = BookLibrary.open(getDatabasePath("library.db").also { it.parentFile?.mkdirs() }.path)
        absAccount = AbsAccount(this)
    }
}

val Context.talewind: TalewindApp get() = applicationContext as TalewindApp
val Context.library: BookLibrary get() = talewind.library
