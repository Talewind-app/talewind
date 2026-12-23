package app.talewind

import android.content.Context
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors

/**
 * What Talewind did lately, kept in a file on the phone for bug reports. Android's own log forgets within hours.
 * Books go in by their number, never by name; [BugReport] takes out what slips through, such as addresses in errors.
 */
object AppLog {
    private const val TAG = "Talewind"
    private const val MAX_BYTES = 256 * 1024L
    private val writer = Executors.newSingleThreadExecutor { Thread(it, "log").apply { isDaemon = true } }
    private var dir: File? = null

    private val current get() = dir?.let { File(it, "log") }
    private val older get() = dir?.let { File(it, "log.old") }
    private val crash get() = dir?.let { File(it, "crash") }

    /** Also keeps the details of a crash, and then lets Android deal with it as usual. */
    fun start(context: Context) {
        dir = File(context.noBackupFilesDir, "log").apply { mkdirs() }
        val android = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, e ->
            runCatching { crash?.writeText("${stamp()} ${build()}, thread ${thread.name}\n${Log.getStackTraceString(e)}") }
            android?.uncaughtException(thread, e)
        }
        i("Started ${build()}")
    }

    fun i(text: String) = add('I', text, null)

    fun w(text: String, e: Throwable? = null) = add('W', text, e)

    private fun add(level: Char, text: String, e: Throwable?) {
        if (level == 'W') Log.w(TAG, text, e) else Log.i(TAG, text)
        val at = stamp()
        writer.execute {
            // A full disk must not take the app down.
            runCatching {
                val file = current ?: return@execute
                if (file.length() > MAX_BYTES) file.renameTo(older!!)
                file.appendText("$at $level $text\n" + if (e == null) "" else causes(e))
            }
        }
    }

    /** What went wrong and where, without the many lines of a whole stack trace. */
    private fun causes(e: Throwable) = generateSequence(e) { it.cause }.take(4).joinToString("") { c ->
        "    $c" + (c.stackTrace.firstOrNull { it.className.startsWith("app.talewind") }?.let { " at $it" } ?: "") + "\n"
    }

    /** The last lines, oldest first. */
    fun read(): String = writer.submit<String> { listOfNotNull(older, current).filter(File::exists).joinToString("") { it.readText() } }.get()

    fun lastCrash(): String? = crash?.takeIf(File::exists)?.readText()

    /** When the last crash was, or 0. */
    fun lastCrashAt(): Long = crash?.lastModified() ?: 0

    fun build() = "${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE}, ${BuildConfig.COMMIT}, ${BuildConfig.BUILD_TYPE})"

    private fun stamp() = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US).format(Date())
}

/**
 * Notes where the app hangs while it's in front of the person. Android only keeps that when the app is closed over it,
 * and waiting it out leaves no trace.
 */
object FreezeWatch {
    private const val EVERY_MS = 1_000L
    private const val FROZEN_AFTER_MS = 3_000L
    private val main = Handler(Looper.getMainLooper())
    private val watcher by lazy { Handler(HandlerThread("freezes").apply { start() }.looper) }

    // All of these belong to the watcher's thread.
    private var askedAt = 0L
    private var answered = true
    private var noted = false

    private val look = object : Runnable {
        override fun run() {
            val now = SystemClock.uptimeMillis()
            if (answered) {
                if (noted) AppLog.w("The app answers again")
                noted = false
                answered = false
                askedAt = now
                main.post { watcher.post { answered = true } }
            } else if (!noted && now - askedAt > FROZEN_AFTER_MS) {
                noted = true
                AppLog.w("The app is frozen for ${now - askedAt} ms at\n" + Looper.getMainLooper().thread.stackTrace.take(40).joinToString("\n") { "    at $it" })
            }
            watcher.postDelayed(this, EVERY_MS)
        }
    }

    fun start() = watcher.post {
        watcher.removeCallbacks(look)
        answered = true
        look.run()
    }

    fun stop() = watcher.post { watcher.removeCallbacks(look) }
}
