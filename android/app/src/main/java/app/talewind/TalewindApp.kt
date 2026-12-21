package app.talewind

import android.app.Application
import uniffi.talewind_core.Library

class TalewindApp : Application() {
    lateinit var library: Library
        private set

    override fun onCreate() {
        super.onCreate()
        library = Library.open(getDatabasePath("library.db").also { it.parentFile?.mkdirs() }.path)
    }
}

val android.content.Context.library: Library get() = (applicationContext as TalewindApp).library
