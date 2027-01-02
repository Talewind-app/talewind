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

/** How hard to shake the phone, as the push the sensor must feel in m/s². */
enum class ShakeStrength(val label: String, val push: Float) { Light("Light", 6f), Medium("Medium", 10f), Firm("Firm", 16f) }

data class Prefs(
    val skipBackSecs: Int = 30,
    val skipForwardSecs: Int = 30,
    /** The most smart rewind steps back after a long break; 0 turns it off. */
    val smartRewindSecs: Int = 30,
    /** One speed for every book instead of one for each. */
    val globalSpeedOn: Boolean = false,
    val globalSpeed: Float = 1f,
    val boostVolume: Boolean = false,
    /** Other apps' sound doesn't pause the book, and the book doesn't pause theirs. */
    val playAlong: Boolean = false,
    /** Above 2.5×, play the words slower and shorten the pauses to make up for it. */
    val shortenPauses: Boolean = true,
    /** At every speed, cut long silences short. An extra of the Supporter app. */
    val shortenSilences: Boolean = false,
    /** After a book from a server, go on with the next one in its series. */
    val autoplaySeries: Boolean = true,
    val autoplay: Boolean = false,
    val autoplayFinished: Boolean = true,
    /** Start the last sleep timer again whenever playback resumes. */
    val autoSleep: Boolean = false,
    /** Only between these hours of the day, which may go past midnight. */
    val autoSleepHoursOn: Boolean = false,
    val autoSleepFrom: Int = 21,
    val autoSleepUntil: Int = 6,
    /** Shaking the phone gives the sleep timer its full time again. */
    val shakeResetsSleep: Boolean = true,
    val shakeStrength: ShakeStrength = ShakeStrength.Medium,
    /** So does a press on the headphones while the sound fades, or pausing and playing. */
    val pressResetsSleep: Boolean = true,
    val sleepFadeSecs: Int = 30,
    val sleepChime: Boolean = false,
    val sleepBuzz: Boolean = true,
    /** How far to step back once a timed sleep timer has stopped the book. */
    val sleepRewindSecs: Int = 0,
    val alarmOn: Boolean = false,
    /** Minutes after midnight. */
    val alarmMinute: Int = 7 * 60,
    /** The days it goes off on, Monday in the lowest bit; 0 is once. */
    val alarmDays: Int = 0,
    /** Minutes, a number of chapters as [END_OF_CHAPTER] times that, or 0 when no timer was ever set. */
    val lastSleep: Int = 0,
    /** The player's slider and times cover the chapter instead of the whole book. */
    val chapterContext: Boolean = true,
    /** A thin bar for the whole book, under the one for the chapter. */
    val bookBar: Boolean = true,
    val remainingTime: Boolean = true,
    val keepScreenOn: Boolean = false,
    val openPlayerOnLaunch: Boolean = false,
    /** Off, video files only sound. */
    val showVideo: Boolean = true,
    /** Video goes on in a small window over other apps. */
    val smallWindow: Boolean = false,
    /** Keep a server book on the phone once it's played. */
    val autoDownload: Boolean = true,
    val downloadOnWifiOnly: Boolean = true,
    val theme: ThemeChoice = ThemeChoice.System,
    val colors: ColorChoice = ColorChoice.Standard,
    /** Listening goals; 0 is none. */
    val dailyGoalMins: Int = 0,
    val yearlyGoalBooks: Int = 0,
    /** In sp. */
    val ebookTextSize: Int = 18,
    val grid: Boolean = false,
    val rootSort: SortBy = SortBy.RECENT,
    val folderSort: SortBy = SortBy.TITLE,
) {
    fun sortIn(folder: Long?) = if (folder == null) rootSort else folderSort

    companion object {
        const val END_OF_CHAPTER = -1

        /** The lengths a skip button can have, in seconds. */
        val SKIPS = listOf(5, 10, 15, 20, 30, 45, 60, 90, 120)
    }
}

/** The app's settings, saved as they change. */
class Settings(context: Context, name: String = "settings") {
    private val store = context.getSharedPreferences(name, Context.MODE_PRIVATE)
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
            .putBoolean("boost", p.boostVolume).putBoolean("playAlong", p.playAlong).putBoolean("shortenPauses", p.shortenPauses).putBoolean("shortenSilences", p.shortenSilences)
            .putBoolean("autoplaySeries", p.autoplaySeries).putBoolean("autoplay", p.autoplay).putBoolean("autoplayFinished", p.autoplayFinished)
            .putBoolean("autoSleep", p.autoSleep).putInt("lastSleep", p.lastSleep)
            .putBoolean("autoSleepHoursOn", p.autoSleepHoursOn).putInt("autoSleepFrom", p.autoSleepFrom).putInt("autoSleepUntil", p.autoSleepUntil)
            .putBoolean("shakeResetsSleep", p.shakeResetsSleep).putString("shakeStrength", p.shakeStrength.name)
            .putBoolean("pressResetsSleep", p.pressResetsSleep).putInt("sleepFade", p.sleepFadeSecs)
            .putBoolean("sleepChime", p.sleepChime).putBoolean("sleepBuzz", p.sleepBuzz).putInt("sleepRewind", p.sleepRewindSecs)
            .putBoolean("alarmOn", p.alarmOn).putInt("alarmMinute", p.alarmMinute).putInt("alarmDays", p.alarmDays)
            .putBoolean("chapterContext", p.chapterContext).putBoolean("bookBar", p.bookBar).putBoolean("remainingTime", p.remainingTime)
            .putBoolean("keepScreenOn", p.keepScreenOn).putBoolean("openPlayer", p.openPlayerOnLaunch)
            .putBoolean("showVideo", p.showVideo).putBoolean("smallWindow", p.smallWindow)
            .putBoolean("autoDownload", p.autoDownload).putBoolean("wifiOnly", p.downloadOnWifiOnly)
            .putString("theme", p.theme.name).putString("colors", p.colors.name).putInt("ebookText", p.ebookTextSize).putBoolean("grid", p.grid)
            .putInt("dailyGoal", p.dailyGoalMins).putInt("yearlyGoal", p.yearlyGoalBooks)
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
            playAlong = store.getBoolean("playAlong", d.playAlong),
            shortenPauses = store.getBoolean("shortenPauses", d.shortenPauses),
            shortenSilences = store.getBoolean("shortenSilences", d.shortenSilences),
            autoplaySeries = store.getBoolean("autoplaySeries", d.autoplaySeries),
            autoplay = store.getBoolean("autoplay", d.autoplay),
            autoplayFinished = store.getBoolean("autoplayFinished", d.autoplayFinished),
            autoSleep = store.getBoolean("autoSleep", d.autoSleep),
            lastSleep = store.getInt("lastSleep", d.lastSleep),
            autoSleepHoursOn = store.getBoolean("autoSleepHoursOn", d.autoSleepHoursOn),
            autoSleepFrom = store.getInt("autoSleepFrom", d.autoSleepFrom),
            autoSleepUntil = store.getInt("autoSleepUntil", d.autoSleepUntil),
            shakeResetsSleep = store.getBoolean("shakeResetsSleep", d.shakeResetsSleep),
            shakeStrength = ShakeStrength.entries.find { it.name == store.getString("shakeStrength", null) } ?: d.shakeStrength,
            pressResetsSleep = store.getBoolean("pressResetsSleep", d.pressResetsSleep),
            sleepFadeSecs = store.getInt("sleepFade", d.sleepFadeSecs),
            sleepChime = store.getBoolean("sleepChime", d.sleepChime),
            sleepBuzz = store.getBoolean("sleepBuzz", d.sleepBuzz),
            sleepRewindSecs = store.getInt("sleepRewind", d.sleepRewindSecs),
            alarmOn = store.getBoolean("alarmOn", d.alarmOn),
            alarmMinute = store.getInt("alarmMinute", d.alarmMinute).coerceIn(0, 24 * 60 - 1),
            alarmDays = store.getInt("alarmDays", d.alarmDays) and 127,
            chapterContext = store.getBoolean("chapterContext", d.chapterContext),
            bookBar = store.getBoolean("bookBar", d.bookBar),
            remainingTime = store.getBoolean("remainingTime", d.remainingTime),
            keepScreenOn = store.getBoolean("keepScreenOn", d.keepScreenOn),
            openPlayerOnLaunch = store.getBoolean("openPlayer", d.openPlayerOnLaunch),
            showVideo = store.getBoolean("showVideo", d.showVideo),
            smallWindow = store.getBoolean("smallWindow", d.smallWindow),
            autoDownload = store.getBoolean("autoDownload", d.autoDownload),
            downloadOnWifiOnly = store.getBoolean("wifiOnly", d.downloadOnWifiOnly),
            theme = ThemeChoice.entries.find { it.name == store.getString("theme", null) } ?: d.theme,
            colors = ColorChoice.entries.find { it.name == store.getString("colors", null) } ?: d.colors,
            dailyGoalMins = store.getInt("dailyGoal", d.dailyGoalMins),
            yearlyGoalBooks = store.getInt("yearlyGoal", d.yearlyGoalBooks),
            ebookTextSize = store.getInt("ebookText", d.ebookTextSize),
            grid = store.getBoolean("grid", d.grid),
            rootSort = sort("rootSort", d.rootSort),
            folderSort = sort("folderSort", d.folderSort),
        )
    }
}
