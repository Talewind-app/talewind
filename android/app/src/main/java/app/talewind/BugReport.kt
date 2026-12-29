package app.talewind

import android.app.ActivityManager
import android.app.ApplicationExitInfo
import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import androidx.annotation.RequiresApi
import androidx.core.content.FileProvider
import androidx.work.WorkManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONException
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.TimeUnit

/** How sending a report went. */
sealed interface Sent {
    /** Its issue on GitHub. */
    data class Done(val url: String) : Sent
    data class Failed(val why: String) : Sent
}

/**
 * Puts together what's needed to find out why something went wrong. It leaves the phone only when the person sends it,
 * after they could read all of it.
 */
class BugReport(private val app: TalewindApp) {
    /** Everything but the person's own words, with private details taken out. */
    suspend fun collect(withLog: Boolean): String = withContext(Dispatchers.IO) {
        val parts = buildList {
            add("App and phone" to ::phone)
            add("Settings" to { app.settings.now.toString() })
            add("Library" to ::library)
            add("Servers and sync" to ::servers)
            add("Downloads" to ::downloads)
            if (Build.VERSION.SDK_INT >= 30) add("Why the app closed lately" to ::exits)
            add("Last crash" to { AppLog.lastCrash() ?: "None" })
        }
        val secrets = secrets()
        // One part that fails must not cost the rest: the trouble may well be in there.
        fun read(part: () -> String) = app.library.scrub(runCatching(part).getOrElse { "Couldn't be read: $it" }.trim(), secrets)
        val report = StringBuilder(parts.joinToString("\n\n") { (title, part) -> "== $title ==\n" + read(part).take(PART_CHARS) })
        if (withLog) {
            // The latest lines count most. Talewind's own log says more, so Android's gets what it leaves.
            val room = (REPORT_CHARS - report.length).coerceAtLeast(0)
            val own = lastLines(read(AppLog::read), room * 2 / 3)
            report.append("\n\n== Talewind's log ==\n").append(own)
            report.append("\n\n== Android's log of Talewind ==\n").append(lastLines(read(::androidLog), room - own.length))
        }
        report.toString()
    }

    private fun lastLines(text: String, chars: Int) = if (text.length <= chars) text else text.takeLast(chars).substringAfter('\n')

    private fun phone(): String {
        val power = app.getSystemService(PowerManager::class.java)
        val network = app.getSystemService(ConnectivityManager::class.java).let { it.getNetworkCapabilities(it.activeNetwork) }
        val connection = when {
            network == null -> "none"
            network.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "Wi-Fi"
            network.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "mobile"
            else -> "other"
        }
        return """
            Talewind ${AppLog.build()}, supporter: ${app.supporter.value}
            ${Build.MANUFACTURER} ${Build.MODEL}, Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT}), ${Build.SUPPORTED_ABIS.firstOrNull()}
            Time: ${time(System.currentTimeMillis())}
            Free space: ${app.filesDir.usableSpace / MB} MB
            Connection: $connection, metered: ${network?.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED) == false}, VPN: ${network?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true}
            Battery saver: ${power.isPowerSaveMode}, free from battery limits: ${power.isIgnoringBatteryOptimizations(app.packageName)}
        """.trimIndent()
    }

    private fun library(): String {
        val books = app.library.books()
        val local = books.count { it.server == null && !it.cloud }
        val folders = app.library.linkedFolders().map { f ->
            val state = if (f.id in app.linked.problems.value) "couldn't be read" else "fine"
            "Linked folder ${f.id}: cloud ${f.cloud}, from ${Uri.parse(f.uri).authority}, last checked ${f.checkedAt?.let { time(it * 1000) }}, $state"
        }
        return (listOf("${books.size} books: $local on the phone, ${books.count { it.cloud }} in the cloud, ${books.count { it.server != null }} from servers") + folders).joinToString("\n")
    }

    private fun servers(): String {
        val books = app.library.books().groupBy { it.account }
        val servers = app.servers.clients.value.keys.map { account ->
            val session = app.servers.session(account)
            val own = books[account].orEmpty()
            val synced = own.mapNotNull { it.lastSyncedAt }.maxOrNull()?.let { time(it * 1000) }
            "${session?.kind?.label}: ${session?.serverUrl?.substringBefore(':')}, ${session?.addresses?.size} addresses, ${session?.headers?.size} extra headers, ${own.size} books, " +
                "${own.count { it.syncPending }} waiting to sync, last synced $synced"
        }
        val clouds = app.clouds.accounts.value.keys.map { "${it.label}: signed in" }
        return (servers + clouds).ifEmpty { listOf("Not signed in anywhere") }.joinToString("\n")
    }

    private fun downloads(): String {
        val (done, rest) = app.downloads.states.value.entries.partition { it.value == DownloadState.Done }
        val books = rest.map { (id, state) ->
            val from = app.library.book(id)?.let { it.server?.label ?: "cloud" }
            val files = app.downloads.dir(id).listFiles().orEmpty().sortedBy { it.name }.joinToString { "${it.name} ${it.length()}" }
            "Book $id from $from: $state. Files and bytes: $files"
        }
        val work = WorkManager.getInstance(app).getWorkInfosForUniqueWork(Downloads.WORK).get(5, TimeUnit.SECONDS).map {
            val next = it.nextScheduleTimeMillis.takeIf { at -> at in 1 until Long.MAX_VALUE }?.let(::time)
            "Downloader: ${it.state}, tried ${it.runAttemptCount} times, last stopped for reason ${it.stopReason}, next try $next"
        }
        return (listOf("${done.size} finished, pace ${app.downloads.pace.value}") + books + work).joinToString("\n")
    }

    /** Android's own notes on why it ended the app, with where it hung if it stopped answering. */
    @RequiresApi(30)
    private fun exits(): String {
        val all = app.getSystemService(ActivityManager::class.java).getHistoricalProcessExitReasons(null, 0, 8)
        val lines = all.map { "${time(it.timestamp)}: ${reason(it)}, importance ${it.importance}, ${it.rss / 1024} MB. ${it.description.orEmpty()}" }
        val hung = all.firstOrNull { it.reason == ApplicationExitInfo.REASON_ANR }?.let { exit ->
            val trace = exit.traceInputStream?.bufferedReader()?.use { it.readText() }.orEmpty()
            // The trace covers every thread. The one that hung is called "main".
            "\nWhere it stopped answering at ${time(exit.timestamp)}:\n" + trace.substringAfter("\n\"main\"", "").substringBefore("\n\n").take(PART_CHARS)
        }
        return (lines + listOfNotNull(hung)).ifEmpty { listOf("Nothing noted") }.joinToString("\n")
    }

    @RequiresApi(30)
    private fun reason(exit: ApplicationExitInfo) = when (exit.reason) {
        ApplicationExitInfo.REASON_ANR -> "stopped answering"
        ApplicationExitInfo.REASON_CRASH -> "crashed"
        ApplicationExitInfo.REASON_CRASH_NATIVE -> "crashed in native code"
        ApplicationExitInfo.REASON_LOW_MEMORY -> "Android needed the memory"
        ApplicationExitInfo.REASON_EXCESSIVE_RESOURCE_USAGE -> "used too much"
        ApplicationExitInfo.REASON_USER_REQUESTED -> "closed by the person or an update"
        ApplicationExitInfo.REASON_EXIT_SELF -> "ended itself"
        else -> "reason ${exit.reason}"
    }

    /** An app only gets to see its own lines. */
    private fun androidLog(): String {
        val process = ProcessBuilder("logcat", "-d", "-v", "threadtime", "-t", "1500").redirectErrorStream(true).start()
        return process.inputStream.bufferedReader().use { it.readText() }
    }

    /** What only this phone knows to be private. */
    private fun secrets(): List<String> {
        val servers = app.servers.clients.value.keys.mapNotNull(app.servers::session).flatMap { s ->
            val hosts = (s.addresses + s.serverUrl).mapNotNull { Uri.parse(it).host }
            hosts + s.username + s.userId + s.accessToken + listOfNotNull(s.serverId, s.refreshToken) + s.headers.map { it.value }
        }
        val music = app.music.account.value?.let { listOfNotNull(Uri.parse(it.serverUrl).host, it.username, it.token, it.salt) + it.headers.map { h -> h.value } }.orEmpty()
        return servers + music + app.clouds.accounts.value.values + listOfNotNull(app.hardcover.username.value)
    }

    private fun time(ms: Long) = SimpleDateFormat("yyyy-MM-dd HH:mm:ss Z", Locale.US).format(Date(ms))

    companion object {
        private const val MB = 1024 * 1024
        private const val PART_CHARS = 8_000

        /** GitHub takes 65,536 characters in an issue, and the person's words go in it too. */
        private const val REPORT_CHARS = 58_000

        /** GitHub refuses long addresses, and signing in on the way makes this one longer still. */
        private const val ADDRESS_CHARS = 3_000

        /** Where reports go, as owner/name on GitHub. Empty leaves it to the person, in Android's share menu. */
        const val REPO = BuildConfig.REPORT_REPO

        /** What puts reports on GitHub without an account. Empty leaves submitting them to the person. */
        const val SERVICE = BuildConfig.FEEDBACK_SERVICE

        /** The service takes no more. */
        const val WORDS_CHARS = 5_000

        // Apart from the app's own client, which adds the sign-ins of the person's servers.
        private val client by lazy { OkHttpClient.Builder().callTimeout(30, TimeUnit.SECONDS).build() }

        /** Sends a report, or an idea when [report] is null, and gives the address of the issue it became. */
        suspend fun send(words: String, report: String?): Sent = withContext(Dispatchers.IO) {
            val body = JSONObject()
                .put("kind", if (report == null) "idea" else "problem")
                .put("words", words)
                .put("report", report.orEmpty().take(REPORT_CHARS))
                .put("app", version())
            val request = Request.Builder().url(SERVICE).post(body.toString().toRequestBody("application/json".toMediaType())).build()
            try {
                client.newCall(request).execute().use { response ->
                    val url = if (response.isSuccessful) JSONObject(response.body?.string().orEmpty()).optString("url") else ""
                    when {
                        url.startsWith("https://github.com/") -> Sent.Done(url)
                        response.code == 429 -> Sent.Failed("Talewind got too many reports today.")
                        else -> Sent.Failed("The service that takes reports isn't working right now.").also { AppLog.w("Feedback was refused: ${response.code}") }
                    }
                }
            } catch (e: IOException) {
                AppLog.w("Feedback couldn't be sent", e)
                Sent.Failed("Talewind couldn't reach the service that takes reports. Check your connection.")
            } catch (e: JSONException) {
                AppLog.w("Feedback got a strange answer", e)
                Sent.Failed("The service that takes reports isn't working right now.")
            }
        }

        private fun version() = "Talewind ${AppLog.build()}, Android ${Build.VERSION.RELEASE}"

        /**
         * Opens a new issue on GitHub with the person's words in it, and copies the report for them to paste, since it's
         * too long for an address. An idea has no report. Nothing is sent until they submit it there.
         */
        fun openIssue(context: Context, words: String, report: String?) {
            // A fence inside would end the block, and the rest would show as formatted text.
            var short = words
            while (Uri.encode(short).length > ADDRESS_CHARS) short = short.take(short.length * 3 / 4)
            val rest = if (short == words) "" else "$words\n\n"
            val details = report?.let { "<details><summary>Report from the app</summary>\n\n```text\n${it.replace("```", "'''")}\n```\n\n</details>\n" }.orEmpty()
            val copied = rest + details
            if (copied.isNotEmpty()) context.getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("Talewind report", copied))
            val paste = if (copied.isEmpty()) "" else "Paste the rest below this line. Talewind has copied it for you.\n\n"
            val body = "$short\n\n${version()}\n\n$paste"
            val title = (if (report == null) "Idea: " else "") + words.lineSequence().first().take(80).ifBlank { "Problem report" }
            val address = Uri.parse("https://github.com/$REPO/issues/new").buildUpon()
                .appendQueryParameter("title", title).appendQueryParameter("body", body).build()
            try {
                context.startActivity(Intent(Intent.ACTION_VIEW, address))
            } catch (e: ActivityNotFoundException) {
                share(context, words, report)
            }
        }

        /** Opens the share menu with the report as a file. */
        fun share(context: Context, words: String, report: String?) {
            val file = File(context.cacheDir, "reports/talewind-report.txt").apply { parentFile?.mkdirs() }
            file.writeText("What happened:\n${words.ifBlank { "(nothing written)" }}\n\n${report.orEmpty()}\n")
            val uri = FileProvider.getUriForFile(context, "${context.packageName}.shared", file)
            val send = Intent(Intent.ACTION_SEND)
                .setType("text/plain")
                .putExtra(Intent.EXTRA_SUBJECT, "Talewind ${BuildConfig.VERSION_NAME} feedback")
                .putExtra(Intent.EXTRA_TEXT, words)
                .putExtra(Intent.EXTRA_STREAM, uri)
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            send.clipData = ClipData.newRawUri(null, uri)
            context.startActivity(Intent.createChooser(send, "Send the report"))
        }
    }
}
