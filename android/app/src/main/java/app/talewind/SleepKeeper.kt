package app.talewind

import android.content.Context
import android.content.Intent
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.os.PowerManager
import android.os.SystemClock
import android.os.VibrationEffect
import android.os.Vibrator
import android.view.KeyEvent
import androidx.media3.common.Player
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import uniffi.talewind_core.BookmarkKind
import uniffi.talewind_core.Chapter
import uniffi.talewind_core.ShakeDetector
import uniffi.talewind_core.SleepTimer
import uniffi.talewind_core.inSleepHours
import uniffi.talewind_core.sleepChapterEnd
import uniffi.talewind_core.sleepChaptersLeft
import uniffi.talewind_core.sleepTimerTick
import uniffi.talewind_core.sleepVolume
import java.time.LocalTime
import kotlin.math.PI
import kotlin.math.exp
import kotlin.math.sin

/**
 * Runs the sleep timer for the player service: counts it down, fades out, stops the book, and starts
 * the timer over when the phone is shaken or an earbud is pressed.
 *
 * For [LISTEN_AFTER_MS] after the timer stopped the book, a shake or pressing play goes on from there
 * with a new timer. [listening] tells the service about that time, in which it has to stay awake.
 */
class SleepKeeper(
    private val context: Context,
    private val player: Player,
    private val scope: CoroutineScope,
    private val realSpeed: () -> Float,
    /** Seconds until a place in the book that will be skipped. */
    private val leftOutBefore: (Double) -> Double,
    private val listening: (Boolean) -> Unit,
) {
    private val settings = context.talewind.settings
    private val timer = context.talewind.sleep
    var chapters: List<Chapter> = emptyList()

    /** Where the end-of-chapter timer stops, in whole-book time. Null until it's worked out. */
    private var stopAt: Double? = null

    /** The timer as it was last counted down here, and not set by a person. */
    private var counted: SleepTimer? = null

    /** Seconds of listening until the timer stops the book, when that's known. */
    private var left: Double? = null
    private var chimed = false

    /** Where and in which book the timer just stopped, while a shake can still go on from there. */
    private class Stopped(val bookId: Long?, val at: Double, val timer: SleepTimer)
    private var stopped: Stopped? = null
    private var forgetting: Job? = null
    private var takenPress = 0
    private var takenAt = 0L

    private val awake = context.getSystemService(PowerManager::class.java).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "talewind:shake").apply { setReferenceCounted(false) }
    private val shaking = Shaking()

    /** Whether starting over changes anything: a chapter's end can only be put off when it's close and another follows. */
    private val canStartOver: Boolean
        get() = when (timer.value) {
            SleepTimer.Off -> false
            is SleepTimer.Countdown -> true
            is SleepTimer.EndOfChapters -> nearEnd && stopAt != null
        }
    private val nearEnd get() = left?.let { it <= maxOf(settings.now.sleepFadeSecs, NEAR_END_SECS) } == true

    init {
        scope.launch { loop() }
        scope.launch {
            var before: SleepTimer = SleepTimer.Off
            timer.collect { now ->
                if (before == SleepTimer.Off && now != SleepTimer.Off) {
                    forgetStop()
                    rememberPlace()
                }
                if (now != counted) {
                    counted = null
                    stopAt = null
                }
                before = now
                shaking.update()
            }
        }
        scope.launch { settings.prefs.collect { shaking.update() } }
    }

    fun bookChanged() {
        stopAt = null
    }

    fun moved() {
        stopAt = null
    }

    fun playingChanged() = shaking.update()

    /** Playback was started by a person. Comes before the book steps back a little for the pause. */
    fun playPressed() {
        val was = stopped?.takeIf { it.bookId == player.currentMediaItem?.bookId }
        val p = settings.now
        when {
            timer.value != SleepTimer.Off -> if (p.pressResetsSleep || autoStarts(p)) startOver(felt = false)
            was != null && p.pressResetsSleep -> goOn(was)
            autoStarts(p) -> timer.value = p.lastTimer()
        }
        forgetStop()
    }

    /**
     * One press on the headphones while the sound fades starts the timer over instead of pausing.
     * True when it did, and the press must do nothing else.
     */
    fun takesPress(key: KeyEvent, intent: Intent): Boolean {
        // The notification's own buttons carry the session's address: pause on the screen means pause.
        if (intent.data != null || key.keyCode !in PRESSES) return false
        val now = SystemClock.elapsedRealtime()
        // The release of a press that was taken, and the second half of a double press.
        if (key.keyCode == takenPress && now - takenAt < DOUBLE_PRESS_MS) return true
        if (key.action != KeyEvent.ACTION_DOWN || !settings.now.pressResetsSleep || !player.isPlaying || !nearEnd || !canStartOver) return false
        takenPress = key.keyCode
        takenAt = now
        startOver(felt = true)
        return true
    }

    fun release() {
        shaking.stop()
        forgetting?.cancel()
        if (awake.isHeld) awake.release()
    }

    private fun autoStarts(p: Prefs) = p.autoSleep && (!p.autoSleepHoursOn || inSleepHours(LocalTime.now().hour.toUInt(), p.autoSleepFrom.toUInt(), p.autoSleepUntil.toUInt()))

    /** Gives the running timer its full time again. `felt` lets the phone buzz to confirm it. */
    private fun startOver(felt: Boolean) {
        if (!canStartOver) return
        val again = settings.now.lastTimer()
        // The chapter that's about to end doesn't count.
        timer.value = if (again is SleepTimer.EndOfChapters) SleepTimer.EndOfChapters(again.count + 1u) else again
        stopAt = null
        left = null
        player.volume = 1f
        rememberPlace()
        if (felt) buzz()
    }

    private fun shaken() {
        val was = stopped
        when {
            player.isPlaying && canStartOver -> startOver(felt = true)
            was != null && was.bookId == player.currentMediaItem?.bookId -> {
                goOn(was)
                buzz()
                player.play() // Which ends the listening, once the player holds the service up again.
            }
        }
    }

    /** Back to where the timer stopped, without the rewind for having slept, and with the same timer again. */
    private fun goOn(was: Stopped) {
        if (was.at > player.bookPositionSecs) player.seekToBookPosition(was.at)
        timer.value = was.timer
    }

    /** The person is awake here, so this is the place to come back to in the morning. */
    private fun rememberPlace() {
        // The timer still has to stop the book when the phone is full.
        runCatching { player.currentMediaItem?.bookId?.let { context.library.setAutoBookmark(it, player.bookPositionSecs, BookmarkKind.SLEEP) } }
            .onFailure { AppLog.w("Couldn't keep the place the sleep timer stopped at", it) }
    }

    /** Counts the timer down while something plays, fading out over the last seconds. */
    private suspend fun loop() {
        while (true) {
            var wait = 1000L
            val chaptersLeft = (timer.value as? SleepTimer.EndOfChapters)?.count
            if (chaptersLeft != null && player.isPlaying) {
                val at = stopAt ?: sleepChapterEnd(chapters, player.bookPositionSecs, chaptersLeft).also { stopAt = it } ?: Double.MAX_VALUE
                // Shortened pauses go by several times faster than the rest, and chapters often end in one.
                wait = ((at - player.bookPositionSecs) / (player.playbackParameters.speed * 5) * 1000).toLong().coerceIn(20, 500)
            }
            delay(wait)
            if (!player.isPlaying) {
                // A pause during the fade keeps the timer where it is, and the next play may start it over.
                if (timer.value == SleepTimer.Off) player.setVolumeTo(1f)
                continue
            }
            when (val now = timer.value) {
                SleepTimer.Off -> left = null
                is SleepTimer.Countdown -> {
                    val tick = sleepTimerTick(now)
                    if (tick.shouldPause) {
                        val at = player.bookPositionSecs
                        stop(at, goTo = settings.now.sleepRewindSecs.takeIf { it > 0 }?.let { at - it })
                        continue
                    }
                    timer.value = tick.state
                    left = (tick.state as SleepTimer.Countdown).remainingSecs.toDouble()
                }
                is SleepTimer.EndOfChapters -> {
                    val at = stopAt
                    if (at != null && player.bookPositionSecs >= at - 0.05) {
                        // Just inside the next chapter, so that's where the book opens again.
                        stop(at + 0.01, goTo = at + 0.01)
                        continue
                    }
                    if (chapters.isNotEmpty()) {
                        val ahead = SleepTimer.EndOfChapters(minOf(now.count, sleepChaptersLeft(chapters, player.bookPositionSecs, at)))
                        if (ahead != now) {
                            counted = ahead
                            timer.value = ahead
                        }
                    }
                    // The last chapter ends with the book, which stops by itself.
                    val end = at ?: player.bookDurationSecs.takeIf { it > 0 }
                    left = end?.let { (it - player.bookPositionSecs - leftOutBefore(it)) / realSpeed() }
                }
            }
            val secs = left
            player.setVolumeTo(if (secs == null) 1f else sleepVolume(secs, settings.now.sleepFadeSecs.toDouble()))
            val soon = secs != null && secs <= NEAR_END_SECS
            if (soon && !chimed && settings.now.sleepChime) chime()
            chimed = soon
        }
    }

    private fun Player.setVolumeTo(v: Float) {
        if (volume != v) volume = v
    }

    /**
     * Time's up: stops the book, and listens a little longer for someone who's still awake, who goes
     * on from `at`. `goTo` is where the book is left otherwise, when that's another place.
     */
    private fun stop(at: Double, goTo: Double?) {
        val ended = settings.now.lastTimer()
        timer.value = SleepTimer.Off
        left = null
        // Before pausing, because the service leaves the foreground as soon as the player pauses.
        stopped = Stopped(player.currentMediaItem?.bookId, at, ended)
        awake.acquire(LISTEN_AFTER_MS + 1000)
        listening(true)
        // Moving first, because pausing saves the place, and a move this small while paused isn't saved.
        goTo?.let(player::seekToBookPosition)
        player.pause()
        player.volume = 1f
        shaking.update()
        forgetting?.cancel()
        forgetting = scope.launch {
            delay(LISTEN_AFTER_MS)
            forgetStop()
        }
    }

    private fun forgetStop() {
        if (stopped == null) return
        stopped = null
        forgetting?.cancel()
        if (awake.isHeld) awake.release()
        shaking.update()
        listening(false)
    }

    private fun buzz() {
        if (!settings.now.sleepBuzz) return
        @Suppress("DEPRECATION")
        val vibrator = context.getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator ?: return
        vibrator.vibrate(VibrationEffect.createOneShot(120, VibrationEffect.DEFAULT_AMPLITUDE))
    }

    /** Two soft falling notes, over the book. */
    private fun chime() {
        val rate = 44_100
        val sound = ShortArray(rate) { i ->
            val t = i / rate.toDouble()
            fun note(hz: Double, from: Double) = if (t < from) 0.0 else sin(2 * PI * hz * (t - from)) * exp(-6 * (t - from)) * minOf(1.0, (t - from) * 200)
            ((note(660.0, 0.0) + note(495.0, 0.3)) * 0.2 * Short.MAX_VALUE).toInt().toShort()
        }
        runCatching {
            val track = AudioTrack.Builder()
                .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION).build())
                .setAudioFormat(AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_16BIT).setSampleRate(rate).setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build())
                .setTransferMode(AudioTrack.MODE_STATIC)
                .setBufferSizeInBytes(sound.size * 2)
                .build()
            track.write(sound, 0, sound.size)
            track.play()
            scope.launch {
                try {
                    delay(1500)
                } finally {
                    track.release()
                }
            }
        }
    }

    /** Feels for shakes, only while one would do something: the sensor costs a little battery. */
    private inner class Shaking : SensorEventListener {
        private val sensors = context.getSystemService(SensorManager::class.java)
        private val sensor: Sensor? = sensors.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)
        private var detector: ShakeDetector? = null

        fun update() {
            val wanted = settings.now.shakeResetsSleep && (stopped != null || timer.value != SleepTimer.Off && player.isPlaying)
            if (!wanted) stop() else if (detector == null && sensor != null) {
                detector = ShakeDetector()
                sensors.registerListener(this, sensor, SensorManager.SENSOR_DELAY_GAME)
            }
        }

        fun stop() {
            sensors.unregisterListener(this)
            detector?.close()
            detector = null
        }

        override fun onSensorChanged(e: SensorEvent) {
            val hit = detector?.feel(e.values[0], e.values[1], e.values[2], e.timestamp / 1_000_000, settings.now.shakeStrength.push)
            if (hit == true) shaken()
        }

        override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}
    }

    private companion object {
        const val LISTEN_AFTER_MS = 120_000L
        const val NEAR_END_SECS = 30
        const val DOUBLE_PRESS_MS = 700L
        val PRESSES = setOf(KeyEvent.KEYCODE_HEADSETHOOK, KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, KeyEvent.KEYCODE_MEDIA_PAUSE)
    }
}

/** The last timer that was set, at its full length. */
fun Prefs.lastTimer(): SleepTimer = sleepTimerFor(lastSleep)

/** For a choice as it's kept in [Prefs.lastSleep]. */
fun sleepTimerFor(choice: Int): SleepTimer = when {
    choice == 0 -> SleepTimer.Off
    choice < 0 -> SleepTimer.EndOfChapters((choice / Prefs.END_OF_CHAPTER).toUInt())
    else -> SleepTimer.Countdown((choice * 60).toUInt())
}
