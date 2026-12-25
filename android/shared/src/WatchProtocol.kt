package app.talewind.watch

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import kotlin.math.abs

// What the phone and the watch say to each other. Both apps are built with this file.

object WatchPath {
    /** From the watch: a [WatchDo] to carry out. */
    const val DO = "/talewind/do"

    /** From the watch: it's open and wants to know what's playing. */
    const val LOOK = "/talewind/look"

    /** From the phone, kept on the watch: a [WatchNow]. */
    const val NOW = "/talewind/now"

    /** From the phone: Android didn't let it start playing in the background. */
    const val OPEN_PHONE = "/talewind/open_phone"

    /** How the watch finds the phone that has Talewind. The same as in the phone's wear.xml. */
    const val PHONE = "talewind_phone"
}

enum class WatchDo { PlayOrPause, Back, Forward, Sleep;

    /** `sleep` is minutes, a number of chapters below zero, or 0 for off. */
    fun toBytes(sleep: Int = 0) = "$name $sleep".toByteArray()

    companion object {
        fun from(bytes: ByteArray): Pair<WatchDo, Int>? {
            val words = String(bytes).split(' ')
            val what = entries.find { it.name == words[0] } ?: return null
            return what to (words.getOrNull(1)?.toIntOrNull() ?: 0)
        }
    }
}

/** What the watch shows. */
data class WatchNow(
    /** Empty when there's no book yet. */
    val title: String,
    /** The chapter, or the author. */
    val line: String,
    val playing: Boolean,
    val positionSecs: Double,
    val durationSecs: Double,
    /** How fast the book really goes. */
    val speed: Float,
    val back: Int,
    val forward: Int,
    /** Seconds left, a number of chapters below zero, or 0 when it's off. */
    val sleep: Int,
) {
    /** How it is `secs` later if nobody touches anything. */
    fun after(secs: Double): WatchNow {
        if (!playing) return this
        val at = positionSecs + secs * speed
        return copy(positionSecs = if (durationSecs > 0) at.coerceAtMost(durationSecs) else at, sleep = if (sleep > 0) (sleep - secs.toInt()).coerceAtLeast(1) else sleep)
    }

    /** The clocks on the phone and the watch may differ a little. */
    fun sameAs(other: WatchNow): Boolean =
        copy(positionSecs = 0.0, sleep = 0, speed = 0f) == other.copy(positionSecs = 0.0, sleep = 0, speed = 0f) &&
            abs(positionSecs - other.positionSecs) < 3 && abs(speed - other.speed) < 0.1f &&
            (sleep > 0) == (other.sleep > 0) && if (sleep > 0) abs(sleep - other.sleep) < 4 else sleep == other.sleep

    /** `stamp` makes each one different, since the watch isn't told about one that's the same as before. */
    fun toBytes(stamp: Long): ByteArray = ByteArrayOutputStream().also { out ->
        DataOutputStream(out).run {
            writeInt(VERSION)
            writeUTF(title.take(LONGEST)); writeUTF(line.take(LONGEST))
            writeBoolean(playing)
            writeDouble(positionSecs); writeDouble(durationSecs); writeFloat(speed)
            writeInt(back); writeInt(forward); writeInt(sleep)
            writeLong(stamp)
        }
    }.toByteArray()

    companion object {
        private const val VERSION = 1
        private const val LONGEST = 200

        /** Null if the other app is of another version. */
        fun from(bytes: ByteArray): WatchNow? = try {
            DataInputStream(ByteArrayInputStream(bytes)).run {
                if (readInt() != VERSION) null
                else WatchNow(readUTF(), readUTF(), readBoolean(), readDouble(), readDouble(), readFloat(), readInt(), readInt(), readInt())
            }
        } catch (e: IOException) {
            null
        }
    }
}
