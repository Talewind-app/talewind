package app.talewind

import android.app.Application
import uniffi.talewind_core.BookLibrary

class TalewindApp : Application() {
    lateinit var library: BookLibrary
        private set

    override fun onCreate() {
        super.onCreate()
        library = BookLibrary.open(getDatabasePath("library.db").also { it.parentFile?.mkdirs() }.path)
    }
}

val android.content.Context.library: BookLibrary get() = (applicationContext as TalewindApp).library
