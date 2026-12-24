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
import androidx.media3.exoplayer.audio.SilenceSkippingAudioProcessor
import uniffi.talewind_core.SpeechStretch
import java.nio.ByteBuffer

/**
 * Changes the speed without changing the pitch. Up to 2× that's Media3's own Sonic. Above it Sonic
 * garbles speech, so the core's [SpeechStretch] takes over.
 */
@OptIn(UnstableApi::class)
class SpeechSpeed : AudioProcessorChain {
    /** Leaves short pauses alone and keeps some of a long one, so sentences and scenes still stand apart. */
    private val silences = SilenceSkippingAudioProcessor(
        /* minimumSilenceDurationUs = */ 350_000,
        /* silenceRetentionRatio = */ 0.1f,
        /* maxSilenceToKeepDurationUs = */ 700_000,
        /* minVolumeToKeepPercentage = */ 100,
        // Quieter than Media3's own, which takes the soft ends of words for silence.
        /* silenceThresholdLevel = */ 512,
    )
    private val sonic = SonicAudioProcessor()
    private val stretcher = Stretcher()

    override fun getAudioProcessors(): Array<AudioProcessor> = arrayOf(silences, sonic, stretcher)

    override fun applyPlaybackParameters(playbackParameters: PlaybackParameters): PlaybackParameters {
        val speed = playbackParameters.speed
        sonic.setSpeed(if (speed > FASTEST_FOR_SONIC) 1f else speed)
        stretcher.speed = if (speed > FASTEST_FOR_SONIC) speed else 1f
        return PlaybackParameters(speed)
    }

    /** Shorten silences at every speed. */
    @Volatile
    var shortenSilences = false

    /** At very high speeds: the words play slower than that, and shorter pauses make up for it. */
    @Volatile
    var shortenPauses = false

    /** Media3 has one switch, which is on when either of the two is. */
    override fun applySkipSilenceEnabled(skipSilenceEnabled: Boolean): Boolean {
        stretcher.shortenPauses = skipSilenceEnabled && shortenPauses
        silences.setEnabled(skipSilenceEnabled && shortenSilences)
        measured = null
        return skipSilenceEnabled
    }

    /** How fast the book really goes at this speed, once that's known. Any thread may ask. */
    val realSpeed: Float? get() = measured ?: stretcher.realSpeed

    @Volatile
    private var measured: Float? = null

    override fun getMediaDuration(playoutDuration: Long): Long {
        val media = withoutSilences(playoutDuration)
        if (silences.isActive && playoutDuration > MEASURE_AFTER_SECS * C.MICROS_PER_SECOND && stretcher.sampleRate > 0) {
            measured = (media + silences.skippedFrames * C.MICROS_PER_SECOND / stretcher.sampleRate).toFloat() / playoutDuration
        }
        return media
    }

    private fun withoutSilences(playoutDuration: Long) = when {
        stretcher.isActive -> stretcher.mediaDuration(playoutDuration)
        sonic.isActive -> sonic.getMediaDuration(playoutDuration)
        else -> playoutDuration
    }

    override fun getSkippedOutputFrameCount() = if (silences.isActive) silences.skippedFrames else 0L

    companion object {
        private const val FASTEST_FOR_SONIC = 2f
        const val MEASURE_AFTER_SECS = 20

        /** Up to this speed, pauses keep their share of the time. */
        const val CLEAR_WORDS = 2.5f
        private const val MOST_FROM_PAUSES = 1.2f

        /** The speed of the words when pauses are shortened: 2.5x at 3x. */
        fun wordsAt(speed: Float) = maxOf(minOf(speed, CLEAR_WORDS), speed / MOST_FROM_PAUSES)
    }
}

@OptIn(UnstableApi::class)
private class Stretcher : BaseAudioProcessor() {
    /** The player flushes this after every change, which is when it takes effect. */
    var speed = 1f
    var shortenPauses = false

    @Volatile
    var realSpeed: Float? = null
        private set
    var sampleRate = 0
        private set
    private var measuredSpeed = 1f
    private var measuredWords = 1f
    private var stretch: SpeechStretch? = null

    /** Sound on its way to the core, in batches: calling it for every little buffer is slow enough to stutter. */
    private var batch = ByteArray(0)
    private var waiting = 0
    private var ending = false
    private var endToGive = false
    private var playedFrames = 0L

    /** Frames played and how far into the sound that was, for the last few seconds. */
    private val places = ArrayDeque(listOf(0L to 0L))

    override fun onConfigure(inputAudioFormat: AudioFormat): AudioFormat {
        if (inputAudioFormat.encoding != C.ENCODING_PCM_16BIT) throw AudioProcessor.UnhandledAudioFormatException(inputAudioFormat)
        sampleRate = inputAudioFormat.sampleRate
        return inputAudioFormat
    }

    override fun isActive() = super.isActive() && speed != 1f

    override fun getDurationAfterProcessorApplied(durationUs: Long) = if (isActive) (durationUs / speed.toDouble()).toLong() else durationUs

    /** How much of the book went by in that much playing, in microseconds. Pauses and words don't go equally fast. */
    fun mediaDuration(playoutDuration: Long): Long {
        val rate = inputAudioFormat.sampleRate.toDouble()
        val played = playoutDuration * rate / C.MICROS_PER_SECOND
        val after = places.indexOfFirst { it.first > played }
        if (after < 0) return ((places.last().second + (played - places.last().first) * speed) * C.MICROS_PER_SECOND / rate).toLong()
        if (after == 0) return (playoutDuration * speed.toDouble()).toLong()
        val (fromPlayed, from) = places[after - 1]
        val (toPlayed, to) = places[after]
        return ((from + (to - from) * (played - fromPlayed) / (toPlayed - fromPlayed)) * C.MICROS_PER_SECOND / rate).toLong()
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
        val consumed = from.consumedFrames().toLong()
        if (sound.isNotEmpty()) places.addLast(playedFrames to consumed)
        while (places.size > 2 && places[1].first < playedFrames - KEEP_PLACES_SECS * outputAudioFormat.sampleRate) places.removeFirst()
        if (playedFrames > SpeechSpeed.MEASURE_AFTER_SECS * outputAudioFormat.sampleRate) realSpeed = consumed.toFloat() / playedFrames
        if (sound.isNotEmpty()) replaceOutputBuffer(sound.size).put(sound).flip()
    }

    override fun onFlush() {
        stretch?.close()
        val words = if (shortenPauses) SpeechSpeed.wordsAt(speed) else speed
        stretch = if (isActive) SpeechStretch(inputAudioFormat.sampleRate.toUInt(), inputAudioFormat.channelCount.toUInt(), speed, words) else null
        batch = if (isActive) ByteArray(inputAudioFormat.sampleRate / BATCHES_PER_SEC * inputAudioFormat.bytesPerFrame) else ByteArray(0)
        waiting = 0
        ending = false
        endToGive = false
        playedFrames = 0
        places.clear()
        places.addLast(0L to 0L)
        if (speed != measuredSpeed || words != measuredWords) realSpeed = null
        measuredSpeed = speed
        measuredWords = words
    }

    override fun onReset() {
        speed = 1f
        stretch?.close()
        stretch = null
    }

    private companion object {
        const val BATCHES_PER_SEC = 4
        const val KEEP_PLACES_SECS = 10
    }
}
