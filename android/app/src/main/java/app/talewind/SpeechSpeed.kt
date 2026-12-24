package app.talewind

import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.audio.AudioProcessor.AudioFormat
import androidx.media3.common.audio.AudioProcessorChain
import androidx.media3.common.audio.BaseAudioProcessor
import androidx.media3.common.audio.SonicAudioProcessor
import androidx.media3.common.util.UnstableApi
import uniffi.talewind_core.SpeechStretch
import java.nio.ByteBuffer

/**
 * Changes the speed without changing the pitch. Up to 2× that's Media3's own Sonic. Above it Sonic
 * garbles speech, so the core's [SpeechStretch] takes over.
 */
@OptIn(UnstableApi::class)
class SpeechSpeed : AudioProcessorChain {
    private val sonic = SonicAudioProcessor()
    private val stretcher = Stretcher()

    override fun getAudioProcessors(): Array<AudioProcessor> = arrayOf(sonic, stretcher)

    override fun applyPlaybackParameters(playbackParameters: PlaybackParameters): PlaybackParameters {
        val speed = playbackParameters.speed
        sonic.setSpeed(if (speed > FASTEST_FOR_SONIC) 1f else speed)
        stretcher.speed = if (speed > FASTEST_FOR_SONIC) speed else 1f
        return PlaybackParameters(speed)
    }

    override fun applySkipSilenceEnabled(skipSilenceEnabled: Boolean) = false

    override fun getMediaDuration(playoutDuration: Long) = when {
        stretcher.isActive -> stretcher.mediaDuration(playoutDuration)
        sonic.isActive -> sonic.getMediaDuration(playoutDuration)
        else -> playoutDuration
    }

    override fun getSkippedOutputFrameCount() = 0L

    private companion object {
        const val FASTEST_FOR_SONIC = 2f
    }
}

@OptIn(UnstableApi::class)
private class Stretcher : BaseAudioProcessor() {
    /** The player flushes this after every change, which is when it takes effect. */
    var speed = 1f
    private var stretch: SpeechStretch? = null

    /** Sound on its way to the core, in batches: calling it for every little buffer is slow enough to stutter. */
    private var batch = ByteArray(0)
    private var waiting = 0
    private var ending = false
    private var endToGive = false
    private var playedFrames = 0L
    private var consumedFrames = 0L

    override fun onConfigure(inputAudioFormat: AudioFormat): AudioFormat {
        if (inputAudioFormat.encoding != C.ENCODING_PCM_16BIT) throw AudioProcessor.UnhandledAudioFormatException(inputAudioFormat)
        return inputAudioFormat
    }

    override fun isActive() = super.isActive() && speed != 1f

    override fun getDurationAfterProcessorApplied(durationUs: Long) = if (isActive) (durationUs / speed.toDouble()).toLong() else durationUs

    /** How much of the book went by in that much playing, going by what was really played so far. */
    fun mediaDuration(playoutDuration: Long): Long {
        val enough = playedFrames >= MIN_FRAMES_TO_MEASURE
        return (playoutDuration * if (enough) consumedFrames.toDouble() / playedFrames else speed.toDouble()).toLong()
    }

    override fun queueInput(inputBuffer: ByteBuffer) {
        if (!inputBuffer.hasRemaining()) return
        val taken = minOf(inputBuffer.remaining(), batch.size - waiting)
        inputBuffer.get(batch, waiting, taken)
        waiting += taken
        if (waiting == batch.size) stretch?.let { give(it, pushBatch(it)) }
    }

    /** Media3 can call this again and again until the end came out. */
    override fun onQueueEndOfStream() {
        if (!ending) endToGive = stretch != null
        ending = true
    }

    /** The end waits until it's asked for: until then the player may still be reading from the buffer it would go in. */
    override fun getOutput(): ByteBuffer {
        if (endToGive) stretch?.let { give(it, pushBatch(it) + it.finish()) }
        endToGive = false
        return super.getOutput()
    }

    override fun isEnded() = super.isEnded() && !endToGive

    private fun pushBatch(to: SpeechStretch): ByteArray {
        val sound = batch.copyOf(waiting)
        waiting = 0
        return to.push(sound)
    }

    private fun give(from: SpeechStretch, sound: ByteArray) {
        playedFrames += sound.size / outputAudioFormat.bytesPerFrame
        consumedFrames = from.consumedFrames().toLong()
        if (sound.isNotEmpty()) replaceOutputBuffer(sound.size).put(sound).flip()
    }

    override fun onFlush() {
        stretch?.close()
        stretch = if (isActive) SpeechStretch(inputAudioFormat.sampleRate.toUInt(), inputAudioFormat.channelCount.toUInt(), speed) else null
        batch = if (isActive) ByteArray(inputAudioFormat.sampleRate / BATCHES_PER_SEC * inputAudioFormat.bytesPerFrame) else ByteArray(0)
        waiting = 0
        ending = false
        endToGive = false
        playedFrames = 0
        consumedFrames = 0
    }

    override fun onReset() {
        speed = 1f
        stretch?.close()
        stretch = null
    }

    private companion object {
        const val BATCHES_PER_SEC = 4
        const val MIN_FRAMES_TO_MEASURE = 1024
    }
}
