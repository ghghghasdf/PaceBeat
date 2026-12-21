package com.pacebeat.app.audio

import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.audio.BaseAudioProcessor
import androidx.media3.common.util.UnstableApi
import com.pacebeat.app.audio.MetronomeClickGenerator.Accent
import com.pacebeat.app.domain.model.MetronomeConfig
import com.pacebeat.app.domain.model.MetronomeSound
import com.pacebeat.app.domain.model.MetronomeTick
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.roundToInt

@UnstableApi
class MetronomeAudioProcessor : BaseAudioProcessor() {
    private val config = AtomicReference(MetronomeConfig())
    private val requestedAnchorUs = AtomicLong(C.TIME_UNSET)
    @Volatile private var pendingSpeed = 1.0
    private var currentSpeed = 1.0

    private var pendingAnchorUs = 0L
    private var hasAnchor = false
    private var anchorUs = 0.0
    private var elapsedMediaFrames = 0.0
    private var currentMediaTimeUs = 0.0
    private var drainedDurationUs: Double? = null
    private var activeConfig: MetronomeConfig? = null
    private var nextTick = 0
    private var waveRate = 0
    private var waveSound: MetronomeSound? = null
    private var waves = emptyArray<FloatArray>()
    private val voices = arrayOfNulls<FloatArray>(8)
    private val positions = IntArray(voices.size)
    private var nextVoice = 0

    fun updateConfig(value: MetronomeConfig) {
        val previous = config.get()
        val ticks = if (previous.ticks == value.ticks) previous.ticks else value.ticks.toList()
        config.set(value.copy(ticks = ticks))
    }

    fun setSpeed(speed: Float) {
        pendingSpeed = speed.toDouble()
        // Until flush, Sonic still emits the previous speed's buffered PCM.
        if (!hasAnchor) currentSpeed = pendingSpeed
    }

    fun onAnchorMediaTimeUs(presentationTimeUs: Long) {
        requestedAnchorUs.set(presentationTimeUs.coerceAtLeast(0L))
    }

    internal fun onSonicDrain(inputBytes: Long) {
        val format = inputAudioFormat
        drainedDurationUs = inputBytes / format.bytesPerFrame * 1_000_000.0 / format.sampleRate
    }

    override fun onConfigure(inputAudioFormat: AudioProcessor.AudioFormat): AudioProcessor.AudioFormat {
        if (inputAudioFormat.encoding != C.ENCODING_PCM_16BIT &&
            inputAudioFormat.encoding != C.ENCODING_PCM_FLOAT
        ) {
            throw AudioProcessor.UnhandledAudioFormatException(inputAudioFormat)
        }
        return inputAudioFormat
    }

    override fun onFlush(streamMetadata: AudioProcessor.StreamMetadata) {
        currentSpeed = pendingSpeed
        if (hasAnchor) {
            // Sonic rounds its tail to whole output frames. Only the input length is exact.
            drainedDurationUs?.let { currentMediaTimeUs = anchorUs + it }
            anchorUs = currentMediaTimeUs
            elapsedMediaFrames = 0.0
        } else {
            pendingAnchorUs = streamMetadata.positionOffsetUs
        }
        drainedDurationUs = null
    }

    internal fun onSeekFlush() {
        requestedAnchorUs.set(C.TIME_UNSET)
        hasAnchor = false
        drainedDurationUs = null
        currentSpeed = pendingSpeed
        voices.fill(null)
        pendingAnchorUs = 0L
    }

    override fun onReset() {
        pendingSpeed = 1.0
        onSeekFlush()
        activeConfig = null
        waves = emptyArray()
        waveRate = 0
    }

    override fun queueInput(inputBuffer: ByteBuffer) {
        val format = inputAudioFormat
        val frames = inputBuffer.remaining() / format.bytesPerFrame
        if (frames == 0) return
        val snapshot = config.get()
        val speed = currentSpeed
        val requested = requestedAnchorUs.getAndSet(C.TIME_UNSET)
        val reanchor = !hasAnchor || requested != C.TIME_UNSET
        if (reanchor) {
            anchorUs = (if (requested != C.TIME_UNSET) requested else pendingAnchorUs).toDouble()
            currentMediaTimeUs = anchorUs
            elapsedMediaFrames = 0.0
            hasAnchor = true
            voices.fill(null)
        }
        if (reanchor || snapshot !== activeConfig) {
            if (reanchor || snapshot.ticks !== activeConfig?.ticks || snapshot.enabled != activeConfig?.enabled) {
                nextTick = lowerBound(snapshot.ticks, currentMediaTimeUs)
            }
            if (!snapshot.enabled) voices.fill(null)
            activeConfig = snapshot
        }
        if (waveRate != format.sampleRate || waveSound != snapshot.sound) {
            waveRate = format.sampleRate
            waveSound = snapshot.sound
            waves = Array(Accent.entries.size) {
                MetronomeClickGenerator.generate(snapshot.sound, waveRate, Accent.entries[it])
            }
        }

        val output = replaceOutputBuffer(frames * format.bytesPerFrame)
        val isFloat = format.encoding == C.ENCODING_PCM_FLOAT
        val ticks = snapshot.ticks
        repeat(frames) {
            // Scale the frame count, not a repeatedly rounded microsecond duration.
            elapsedMediaFrames += speed
            val nextFrameUs = anchorUs + elapsedMediaFrames * 1_000_000.0 / format.sampleRate
            var click = 0f
            if (snapshot.enabled) {
                while (nextTick < ticks.size && ticks[nextTick].mediaTimeUs < nextFrameUs) {
                    val accent = MetronomeClickGenerator.accentFor(ticks[nextTick++], snapshot.accentPattern)
                    voices[nextVoice] = waves[accent.ordinal]
                    positions[nextVoice] = 0
                    nextVoice = (nextVoice + 1) % voices.size
                }
                for (i in voices.indices) {
                    val voice = voices[i] ?: continue
                    click += voice[positions[i]++]
                    if (positions[i] == voice.size) voices[i] = null
                }
                click *= snapshot.metronomeVolume
            }
            repeat(format.channelCount) {
                if (isFloat) {
                    val mixed = inputBuffer.float * snapshot.songVolume + click
                    output.putFloat(mixed.coerceIn(-1f, 1f))
                } else {
                    val mixed = inputBuffer.short * snapshot.songVolume + click * Short.MAX_VALUE
                    output.putShort(mixed.roundToInt().coerceIn(-32768, 32767).toShort())
                }
            }
            currentMediaTimeUs = nextFrameUs
        }
        output.flip()
    }

    private fun lowerBound(ticks: List<MetronomeTick>, mediaTimeUs: Double): Int {
        var low = 0
        var high = ticks.size
        while (low < high) {
            val mid = (low + high) ushr 1
            if (ticks[mid].mediaTimeUs < mediaTimeUs) low = mid + 1 else high = mid
        }
        return low
    }
}
