package com.pacebeat.app.audio

import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.audio.BaseAudioProcessor
import androidx.media3.common.util.UnstableApi
import androidx.media3.common.util.Util
import com.pacebeat.app.audio.MetronomeClickGenerator.Accent
import com.pacebeat.app.domain.log.DiagnosticLog
import com.pacebeat.app.domain.model.AccentPattern
import com.pacebeat.app.domain.model.MetronomeConfig
import com.pacebeat.app.domain.model.MetronomeSound
import com.pacebeat.app.domain.model.MetronomeTick
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.ceil
import kotlin.math.roundToInt
import kotlin.math.roundToLong

internal data class GaplessTransitionSpec(
    val slotId: Int,
    val nextConfig: MetronomeConfig,
    val nextStartMediaTimeUs: Long,
    val nextFirstTickOutputFrames: Double?,
    val nextFirstTickIndex: Int,
    val nextSpeed: Double,
    val outputSampleRate: Int = 0,
    val fallbackSchedule: TempoSchedule? = null,
    val pinUntilReleased: Boolean = false,
    val onPadScheduled: (padStartPlayoutUs: Long, padEndPlayoutUs: Long) -> Unit = { _, _ -> }
) {
    companion object {
        fun scheduled(
            slotId: Int,
            nextConfig: MetronomeConfig,
            nextStartMediaTimeUs: Long,
            outputSampleRate: Int,
            schedule: TempoSchedule,
            pinUntilReleased: Boolean = false,
            onPadScheduled: (Long, Long) -> Unit = { _, _ -> }
        ): GaplessTransitionSpec {
            val first = nextConfig.ticks.firstOrNull { it.mediaTimeUs >= nextStartMediaTimeUs }
            return GaplessTransitionSpec(
                slotId, nextConfig, nextStartMediaTimeUs,
                first?.let { schedule.outputFramesBetween(nextStartMediaTimeUs, it.mediaTimeUs, outputSampleRate) },
                first?.tickIndex ?: 0,
                schedule.at(nextStartMediaTimeUs / 1_000L).parameters.speed.toDouble(),
                outputSampleRate, schedule, pinUntilReleased, onPadScheduled
            )
        }
    }
}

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

    private var totalOutputFrames = 0L
    private var sinkWrittenFrames = 0L
    private var runnerActive = false
    private var lastTickOutputFrame = 0.0
    private var lastTickRunnerIndex = 0
    private var activeSlotId = 0
    private var leadInTickIndex = -1
    private var leadInCutoffFrame: Double? = null
    private var pinnedTimingConfig: MetronomeConfig? = null
    private var pinReleaseAfterMediaUs = C.TIME_UNSET
    private var lastConsumedTickIndex = Int.MIN_VALUE
    private var suppressConsumedOnNextGrid = false
    private val armedTransition = AtomicReference<GaplessTransitionSpec?>(null)
    private var pendingCommitTransition: GaplessTransitionSpec? = null
    private var eosHandled = false
    private var remainingPadFrames = 0L
    private var padTargetTickFrame: Double? = null
    private var padConfig: MetronomeConfig? = null
    private var renderedBuffer = AudioProcessor.EMPTY_BUFFER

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

    internal fun armGaplessTransition(spec: GaplessTransitionSpec) {
        armedTransition.set(spec)
    }

    internal fun releaseTransitionPinAfter(mediaTimeUs: Long) {
        if (pinnedTimingConfig != null) pinReleaseAfterMediaUs = mediaTimeUs
    }

    internal fun onSonicDrainDurationUs(durationUs: Double) {
        drainedDurationUs = durationUs
    }

    override fun onConfigure(inputAudioFormat: AudioProcessor.AudioFormat): AudioProcessor.AudioFormat {
        if (inputAudioFormat.encoding != C.ENCODING_PCM_16BIT &&
            inputAudioFormat.encoding != C.ENCODING_PCM_FLOAT
        ) {
            throw AudioProcessor.UnhandledAudioFormatException(inputAudioFormat)
        }
        return inputAudioFormat
    }

    override fun onQueueEndOfStream() {
        // Media3 can signal EOS again for each output chunk while upstream is ended.
        if (eosHandled) return
        eosHandled = true
        val spec = armedTransition.getAndSet(null) ?: return
        val rate = inputAudioFormat.sampleRate
        pendingCommitTransition = spec
        val mix = config.get()
        val targetBpm = spec.nextConfig.targetBpm.takeIf { it > 0 } ?: mix.targetBpm
        val firstTick = spec.nextFirstTickOutputFrames
        val padStartSinkFrame = sinkWrittenFrames
        val padFrames: Long
        if (runnerActive && targetBpm > 0 && rate > 0 && firstTick != null) {
            val period = 60.0 * rate / targetBpm
            val accentPeriod = when (mix.accentPattern) {
                AccentPattern.UNIFORM_180 -> 1L
                AccentPattern.TWO_BEAT_LR -> 2L
                AccentPattern.FOUR_BEAT_ACCENT -> 4L
            }
            while (lastTickOutputFrame + period < totalOutputFrames) {
                lastTickOutputFrame += period
                lastTickRunnerIndex++
            }
            val rawGap = lastTickOutputFrame + period - totalOutputFrames - firstTick
            // Find the earliest matching accent whose rounded gap is non-negative.
            val k0 = ceil((-rawGap - 0.5) / period).toLong()
            val nextIndex = lastTickRunnerIndex + 1L
            val k = k0 + Math.floorMod(spec.nextFirstTickIndex - (nextIndex + k0), accentPeriod)
            padFrames = (rawGap + k * period).roundToLong().coerceAtLeast(0L)
            padTargetTickFrame = totalOutputFrames + padFrames + firstTick
        } else {
            padFrames = 0L
            padTargetTickFrame = null
        }
        DiagnosticLog.recordAudioEvent(
            "Bridge",
            a = if (rate > 0) padFrames * 1_000L / rate else 0L,
            b = if (rate > 0) ((firstTick ?: 0.0) * 1_000.0 / rate).toLong() else 0L,
            c = if (targetBpm > 0) 60_000.0 / targetBpm else 0.0
        )
        if (padFrames > 0L && rate > 0) {
            val padStartUs = Util.sampleCountToDurationUs(padStartSinkFrame, rate)
            val padEndUs = Util.sampleCountToDurationUs(padStartSinkFrame + padFrames, rate)
            spec.onPadScheduled(padStartUs, padEndUs)
        }
        remainingPadFrames = padFrames
        padConfig = mix.copy(targetBpm = targetBpm)
        // The pipeline can signal EOS while it still holds Sonic's tail in our reusable buffer.
        if (remainingPadFrames > 0 && !renderedBuffer.hasRemaining()) emitPadChunk()
    }

    override fun getOutput(): ByteBuffer {
        val out = super.getOutput()
        if (out.hasRemaining() || remainingPadFrames == 0L) return out
        emitPadChunk()
        return super.getOutput()
    }

    override fun isEnded(): Boolean = super.isEnded() && remainingPadFrames == 0L

    private fun emitPadChunk() {
        val frames = minOf(remainingPadFrames, 4096L).toInt()
        render(null, frames, checkNotNull(padConfig))
        remainingPadFrames -= frames
    }

    private fun clearDrain() {
        eosHandled = false
        remainingPadFrames = 0L
        padConfig = null
        renderedBuffer = AudioProcessor.EMPTY_BUFFER
    }

    override fun onFlush(streamMetadata: AudioProcessor.StreamMetadata) {
        clearDrain()
        val committed = pendingCommitTransition
        if (committed != null) {
            pendingCommitTransition = null
            activeSlotId = committed.slotId
            val nextCfg = synchronized(PlaybackBridge) {
                if (!committed.pinUntilReleased) PlaybackBridge.onAudioEnterSlot(committed.slotId)
                val mix = if (PlaybackBridge.planForSlot(committed.slotId) != null) {
                    PlaybackBridge.currentMixSettings()
                } else config.get()
                // The grid must match the pad and Sonic speed already scheduled for this buffer.
                val live = mix.copy(
                    ticks = committed.nextConfig.ticks,
                    targetBpm = committed.nextConfig.targetBpm
                )
                config.set(live)
                live
            }
            pinnedTimingConfig = if (committed.pinUntilReleased) committed.nextConfig else null
            pinReleaseAfterMediaUs = C.TIME_UNSET
            lastConsumedTickIndex = Int.MIN_VALUE
            suppressConsumedOnNextGrid = false
            activeConfig = nextCfg
            requestedAnchorUs.set(C.TIME_UNSET)
            anchorUs = committed.nextStartMediaTimeUs.toDouble()
            currentMediaTimeUs = anchorUs
            elapsedMediaFrames = 0.0
            hasAnchor = true
            pendingSpeed = committed.nextSpeed
            currentSpeed = pendingSpeed
            nextTick = lowerBound(nextCfg.ticks, currentMediaTimeUs)
            setLeadIn(nextCfg, padTargetTickFrame)
            padTargetTickFrame = null
            drainedDurationUs = null
            return
        }
        val speedChanged = currentSpeed != pendingSpeed
        currentSpeed = pendingSpeed
        val unpinnedOnFlush = pinnedTimingConfig != null && pinReleaseAfterMediaUs != C.TIME_UNSET
        if (unpinnedOnFlush) {
            pinnedTimingConfig = null
            pinReleaseAfterMediaUs = C.TIME_UNSET
            suppressConsumedOnNextGrid = true
        }
        if (hasAnchor) {
            // Sonic rounds its tail to whole output frames. Only the input length is exact.
            drainedDurationUs?.let { currentMediaTimeUs = anchorUs + it }
            anchorUs = currentMediaTimeUs
            elapsedMediaFrames = 0.0
            if ((speedChanged || unpinnedOnFlush) && leadInTickIndex >= 0) {
                recomputeLeadIn(effectiveSnapshot(config.get()), inputAudioFormat.sampleRate)
            }
        } else {
            pendingAnchorUs = streamMetadata.positionOffsetUs
        }
        drainedDurationUs = null
    }

    private fun effectiveSnapshot(raw: MetronomeConfig): MetronomeConfig {
        val pinned = pinnedTimingConfig ?: return raw
        return raw.copy(ticks = pinned.ticks, targetBpm = pinned.targetBpm)
    }

    private fun recomputeLeadIn(snapshot: MetronomeConfig, rate: Int) {
        if (leadInTickIndex < 0) return
        nextTick = lowerBound(snapshot.ticks, currentMediaTimeUs)
        val firstUs = snapshot.ticks.getOrNull(nextTick)?.mediaTimeUs
        val targetFrame = if (firstUs != null && snapshot.targetBpm > 0 && rate > 0 && currentSpeed > 0.0) {
            val schedule = PlaybackBridge.activeAudioSchedule(activeSlotId)
            val remainingFrames = if (schedule != null) {
                schedule.outputFramesBetween(currentMediaTimeUs.roundToLong(), firstUs, rate)
            } else {
                (firstUs - currentMediaTimeUs) / 1_000_000.0 / currentSpeed * rate
            }
            totalOutputFrames + remainingFrames
        } else null
        setLeadIn(snapshot, targetFrame)
    }

    private fun setLeadIn(snapshot: MetronomeConfig, targetFrame: Double?) {
        if (nextTick < snapshot.ticks.size && snapshot.targetBpm > 0 && targetFrame != null) {
            leadInTickIndex = nextTick
            leadInCutoffFrame = targetFrame - 0.5 * (60.0 * inputAudioFormat.sampleRate / snapshot.targetBpm)
        } else clearLeadIn()
    }

    private fun clearLeadIn() {
        leadInTickIndex = -1
        leadInCutoffFrame = null
    }

    internal fun onSeekFlush() {
        clearDrain()
        armedTransition.set(null)
        pendingCommitTransition = null
        pinnedTimingConfig = null
        pinReleaseAfterMediaUs = C.TIME_UNSET
        lastConsumedTickIndex = Int.MIN_VALUE
        suppressConsumedOnNextGrid = false
        activeSlotId = 0
        padTargetTickFrame = null
        clearLeadIn()
        runnerActive = false
        totalOutputFrames = 0L
        lastTickOutputFrame = 0.0
        lastTickRunnerIndex = 0
        requestedAnchorUs.set(C.TIME_UNSET)
        hasAnchor = false
        drainedDurationUs = null
        currentSpeed = pendingSpeed
        voices.fill(null)
        pendingAnchorUs = 0L
    }

    internal fun onSinkReset() {
        sinkWrittenFrames = 0L
    }

    override fun onReset() {
        pendingSpeed = 1.0
        sinkWrittenFrames = 0L
        onSeekFlush()
        activeConfig = null
        waves = emptyArray()
        waveRate = 0
    }

    override fun queueInput(inputBuffer: ByteBuffer) {
        val format = inputAudioFormat
        val frames = inputBuffer.remaining() / format.bytesPerFrame
        if (frames == 0) return
        if (pinnedTimingConfig != null && pinReleaseAfterMediaUs != C.TIME_UNSET &&
            currentMediaTimeUs >= pinReleaseAfterMediaUs
        ) {
            pinnedTimingConfig = null
            pinReleaseAfterMediaUs = C.TIME_UNSET
            suppressConsumedOnNextGrid = true
        }
        val suppressConsumed = suppressConsumedOnNextGrid
        suppressConsumedOnNextGrid = false
        val snapshot = effectiveSnapshot(config.get())
        val requested = requestedAnchorUs.getAndSet(C.TIME_UNSET)
        val reanchor = !hasAnchor || requested != C.TIME_UNSET
        if (reanchor) {
            anchorUs = (if (requested != C.TIME_UNSET) requested else pendingAnchorUs).toDouble()
            currentMediaTimeUs = anchorUs
            elapsedMediaFrames = 0.0
            hasAnchor = true
            lastConsumedTickIndex = Int.MIN_VALUE
            voices.fill(null)
        }
        if (reanchor || snapshot !== activeConfig) {
            val gridChanged = snapshot.ticks !== activeConfig?.ticks
            val targetChanged = snapshot.targetBpm != activeConfig?.targetBpm
            if (reanchor || gridChanged || targetChanged || snapshot.enabled != activeConfig?.enabled) {
                nextTick = lowerBound(snapshot.ticks, currentMediaTimeUs)
                if (suppressConsumed && !reanchor && gridChanged) {
                    while (nextTick < snapshot.ticks.size &&
                        snapshot.ticks[nextTick].tickIndex <= lastConsumedTickIndex
                    ) {
                        nextTick++
                    }
                }
                if (reanchor) {
                    clearLeadIn()
                } else if ((gridChanged || targetChanged) && leadInTickIndex >= 0) {
                    recomputeLeadIn(snapshot, format.sampleRate)
                }
            }
            if (!snapshot.enabled) voices.fill(null)
            activeConfig = snapshot
        }
        render(inputBuffer, frames, snapshot)
    }

    private fun render(inputBuffer: ByteBuffer?, frames: Int, snapshot: MetronomeConfig) {
        val format = inputAudioFormat
        if (waveRate != format.sampleRate || waveSound != snapshot.sound) {
            waveRate = format.sampleRate
            waveSound = snapshot.sound
            waves = Array(Accent.entries.size) {
                MetronomeClickGenerator.generate(snapshot.sound, waveRate, Accent.entries[it])
            }
        }

        val output = replaceOutputBuffer(frames * format.bytesPerFrame)
        val isFloat = format.encoding == C.ENCODING_PCM_FLOAT
        val speed = currentSpeed
        val ticks = snapshot.ticks
        val period = if (snapshot.targetBpm > 0) 60.0 * format.sampleRate / snapshot.targetBpm else 0.0
        val padCutoff = padTargetTickFrame?.minus(0.5 * period) ?: Double.POSITIVE_INFINITY
        repeat(frames) {
            if (inputBuffer != null) {
                // Scale the frame count, not a repeatedly rounded microsecond duration.
                elapsedMediaFrames += speed
                val nextFrameUs = anchorUs + elapsedMediaFrames * 1_000_000.0 / format.sampleRate
                while (nextTick < ticks.size && ticks[nextTick].mediaTimeUs < nextFrameUs) {
                    val tick = ticks[nextTick++]
                    val fraction = (tick.mediaTimeUs - currentMediaTimeUs) / (nextFrameUs - currentMediaTimeUs)
                    lastTickOutputFrame = totalOutputFrames + fraction.coerceIn(0.0, 1.0)
                    lastTickRunnerIndex = tick.tickIndex
                    lastConsumedTickIndex = maxOf(lastConsumedTickIndex, tick.tickIndex)
                    runnerActive = true
                    clearLeadIn()
                    if (snapshot.enabled) trigger(tick, snapshot.accentPattern)
                }
                currentMediaTimeUs = nextFrameUs
            }
            if (runnerActive && period > 0.0) {
                val cutoff = when {
                    inputBuffer == null -> padCutoff
                    nextTick >= ticks.size -> Double.POSITIVE_INFINITY
                    nextTick == leadInTickIndex -> leadInCutoffFrame ?: Double.NEGATIVE_INFINITY
                    else -> Double.NEGATIVE_INFINITY
                }
                val limit = minOf(cutoff, totalOutputFrames + 1.0)
                while (lastTickOutputFrame + period < limit) {
                    lastTickOutputFrame += period
                    lastTickRunnerIndex++
                    if (snapshot.enabled) {
                        trigger(MetronomeTick(0L, true, lastTickRunnerIndex), snapshot.accentPattern)
                    }
                }
            }
            var click = 0f
            if (snapshot.enabled) {
                for (i in voices.indices) {
                    val voice = voices[i] ?: continue
                    click += voice[positions[i]++]
                    if (positions[i] == voice.size) voices[i] = null
                }
                click *= snapshot.metronomeVolume
            }
            repeat(format.channelCount) {
                if (isFloat) {
                    val mixed = (inputBuffer?.float ?: 0f) * snapshot.songVolume + click
                    output.putFloat(mixed.coerceIn(-1f, 1f))
                } else {
                    val music = inputBuffer?.short ?: 0.toShort()
                    val mixed = music * snapshot.songVolume + click * Short.MAX_VALUE
                    output.putShort(mixed.roundToInt().coerceIn(-32768, 32767).toShort())
                }
            }
            totalOutputFrames++
            sinkWrittenFrames++
        }
        output.flip()
        renderedBuffer = output
    }

    private fun trigger(tick: MetronomeTick, pattern: AccentPattern) {
        val accent = MetronomeClickGenerator.accentFor(tick, pattern)
        voices[nextVoice] = waves[accent.ordinal]
        positions[nextVoice] = 0
        nextVoice = (nextVoice + 1) % voices.size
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
