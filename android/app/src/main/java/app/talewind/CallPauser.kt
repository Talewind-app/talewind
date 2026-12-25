package app.talewind

import android.content.Context
import android.media.AudioManager
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.Player

val SOUND: AudioAttributes = AudioAttributes.Builder().setUsage(C.USAGE_MEDIA).setContentType(C.AUDIO_CONTENT_TYPE_SPEECH).build()

/**
 * Pauses the book for a call while it plays along with other sound. Otherwise Android tells the player to give way,
 * but then it would also have to for music. The phone's sound mode needs no permission.
 */
class CallPauser(context: Context, private val player: Player) {
    private val audio = context.getSystemService(AudioManager::class.java)
    private var inCall = false
    private var paused = false

    /** To be called a few times a second. */
    fun look(playAlong: Boolean) {
        val now = playAlong && audio.mode != AudioManager.MODE_NORMAL
        if (now && !inCall && player.playWhenReady) {
            player.pause()
            paused = true
        } else if (!now && inCall) {
            if (paused && playAlong) player.play()
            paused = false
        } else if (now && player.playWhenReady) {
            // Someone started it again during the call, so it's theirs to stop.
            paused = false
        }
        inCall = now
    }
}
