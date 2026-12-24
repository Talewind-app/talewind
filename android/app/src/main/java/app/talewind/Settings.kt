package app.talewind

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import uniffi.talewind_core.SortBy

enum class ThemeChoice(val label: String) { System("Same as phone"), Light("Light"), Dark("Dark") }

/** The app's colors. All but the standard ones are an extra of the Supporter app; see Colors.kt. */
enum class ColorChoice(val label: String, val hue: Float?) {
    Standard("Standard", null), Ocean("Ocean", 230f), Forest("Forest", 145f), Sunset("Sunset", 45f), Berry("Berry", 350f)
}

data class Prefs(
    val skipBackSecs: Int = 30,
    val skipForwardSecs: Int = 30,
    /** The most smart rewind steps back after a long break; 0 turns it off. */
    val smartRewindSecs: Int = 30,
    /** One speed for every book instead of one for each. */
    val globalSpeedOn: Boolean = false,
    val globalSpeed: Float = 1f,
    val boostVolume: Boolean = false,
    /** Above 2.5×, play the words slower and shorten the pauses to make up for it. */
    val shortenPauses: Boolean = true,
    val autoplay: Boolean = false,
    val autoplayFinished: Boolean = true,
    /** Start the last sleep timer again whenever playback resumes. */
    val autoSleep: Boolean = false,
    /** Minutes, [END_OF_CHAPTER], or 0 when no timer was ever set. */
    val lastSleep: Int = 0,
    /** The player's slider and times cover the chapter instead of the whole book. */
    val chapterContext: Boolean = true,
    val remainingTime: Boolean = true,
    val keepScreenOn: Boolean = false,
    val openPlayerOnLaunch: Boolean = false,
    /** Keep a server book on the phone once it's played. */
    val autoDownload: Boolean = true,
    val downloadOnWifiOnly: Boolean = true,
    val theme: ThemeChoice = ThemeChoice.System,
    val colors: ColorChoice = ColorChoice.Standard,
    val grid: Boolean = false,
    val rootSort: SortBy = SortBy.RECENT,
    val folderSort: SortBy = SortBy.TITLE,
) {
    fun sortIn(folder: Long?) = if (folder == null) rootSort else folderSort

    companion object { const val END_OF_CHAPTER = -1 }
}

/** The app's settings, saved as they change. */
class Settings(context: Context) {
    private val store = context.getSharedPreferences("settings", Context.MODE_PRIVATE)
    private val _prefs = MutableStateFlow(load())
    val prefs: StateFlow<Prefs> = _prefs
    val now: Prefs get() = _prefs.value

    fun update(change: (Prefs) -> Prefs) {
        val p = change(now)
        _prefs.value = p
        store.edit()
            .putInt("skipBack", p.skipBackSecs).putInt("skipForward", p.skipForwardSecs)
            .putInt("smartRewind", p.smartRewindSecs)
            .putBoolean("globalSpeedOn", p.globalSpeedOn).putFloat("globalSpeed", p.globalSpeed)
            .putBoolean("boost", p.boostVolume).putBoolean("shortenPauses", p.shortenPauses)
            .putBoolean("autoplay", p.autoplay).putBoolean("autoplayFinished", p.autoplayFinished)
            .putBoolean("autoSleep", p.autoSleep).putInt("lastSleep", p.lastSleep)
            .putBoolean("chapterContext", p.chapterContext).putBoolean("remainingTime", p.remainingTime)
            .putBoolean("keepScreenOn", p.keepScreenOn).putBoolean("openPlayer", p.openPlayerOnLaunch)
            .putBoolean("autoDownload", p.autoDownload).putBoolean("wifiOnly", p.downloadOnWifiOnly)
            .putString("theme", p.theme.name).putString("colors", p.colors.name).putBoolean("grid", p.grid)
            .putString("rootSort", p.rootSort.name).putString("folderSort", p.folderSort.name)
            .apply()
    }

    private fun load(): Prefs {
        val d = Prefs()
        fun sort(key: String, default: SortBy) = SortBy.entries.find { it.name == store.getString(key, null) } ?: default
        return Prefs(
            skipBackSecs = store.getInt("skipBack", d.skipBackSecs),
            skipForwardSecs = store.getInt("skipForward", d.skipForwardSecs),
            smartRewindSecs = store.getInt("smartRewind", d.smartRewindSecs),
            globalSpeedOn = store.getBoolean("globalSpeedOn", d.globalSpeedOn),
            globalSpeed = store.getFloat("globalSpeed", d.globalSpeed),
            boostVolume = store.getBoolean("boost", d.boostVolume),
            shortenPauses = store.getBoolean("shortenPauses", d.shortenPauses),
            autoplay = store.getBoolean("autoplay", d.autoplay),
            autoplayFinished = store.getBoolean("autoplayFinished", d.autoplayFinished),
            autoSleep = store.getBoolean("autoSleep", d.autoSleep),
            lastSleep = store.getInt("lastSleep", d.lastSleep),
            chapterContext = store.getBoolean("chapterContext", d.chapterContext),
            remainingTime = store.getBoolean("remainingTime", d.remainingTime),
            keepScreenOn = store.getBoolean("keepScreenOn", d.keepScreenOn),
            openPlayerOnLaunch = store.getBoolean("openPlayer", d.openPlayerOnLaunch),
            autoDownload = store.getBoolean("autoDownload", d.autoDownload),
            downloadOnWifiOnly = store.getBoolean("wifiOnly", d.downloadOnWifiOnly),
            theme = ThemeChoice.entries.find { it.name == store.getString("theme", null) } ?: d.theme,
            colors = ColorChoice.entries.find { it.name == store.getString("colors", null) } ?: d.colors,
            grid = store.getBoolean("grid", d.grid),
            rootSort = sort("rootSort", d.rootSort),
            folderSort = sort("folderSort", d.folderSort),
        )
    }
}
