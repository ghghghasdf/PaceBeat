package com.pacebeat.app.audio

import android.content.Context
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.util.UnstableApi
import androidx.media3.common.util.Util
import androidx.media3.exoplayer.audio.AudioOutput
import androidx.media3.exoplayer.audio.AudioOutputProvider
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.AudioTrackAudioOutputProvider
import androidx.media3.exoplayer.audio.DefaultAudioSink
import androidx.media3.exoplayer.audio.ForwardingAudioOutput
import androidx.media3.exoplayer.audio.ForwardingAudioSink
import com.pacebeat.app.domain.log.DiagnosticLog
import java.nio.ByteBuffer
import java.util.ArrayDeque

@UnstableApi
internal class PlayoutClock {
    @Volatile var lastPlayoutUs: Long = 0L
        private set
    @Volatile var writtenFrames: Long = 0L
        private set
    @Volatile var sampleRate: Int = 0
        private set
    @Volatile var frameBytes: Int = 0
        private set
    @Volatile var outputGeneration: Long = 0L
        private set

    fun onNewOutput(config: AudioOutputProvider.OutputConfig) {
        val channels = Integer.bitCount(config.channelMask)
        sampleRate = config.sampleRate
        frameBytes = if (channels > 0 && Util.isEncodingLinearPcm(config.encoding)) {
            Util.getPcmFrameSize(config.encoding, channels)
        } else 0
        lastPlayoutUs = 0L
        writtenFrames = 0L
        outputGeneration++
    }

    fun onWrite(bytesWritten: Int) {
        val fb = frameBytes
        if (fb > 0 && bytesWritten > 0) writtenFrames += bytesWritten / fb
    }

    fun onPosition(positionUs: Long) {
        lastPlayoutUs = positionUs
    }

    fun onFlush() {
        lastPlayoutUs = 0L
        writtenFrames = 0L
        outputGeneration++
    }

    fun currentPlayoutUs(): Long {
        val sr = sampleRate
        val writtenUs = if (sr > 0) Util.sampleCountToDurationUs(writtenFrames, sr) else Long.MAX_VALUE
        return minOf(lastPlayoutUs, writtenUs)
    }
}

@UnstableApi
internal class TrackingAudioOutputProvider(
    private val delegate: AudioOutputProvider,
    val clock: PlayoutClock = PlayoutClock()
) : AudioOutputProvider by delegate {
    override fun getAudioOutput(config: AudioOutputProvider.OutputConfig): AudioOutput {
        val output = delegate.getAudioOutput(config)
        clock.onNewOutput(config)
        return object : ForwardingAudioOutput(output) {
            override fun write(buffer: ByteBuffer, encodedAccessUnitCount: Int, presentationTimeUs: Long): Boolean {
                val start = buffer.position()
                val consumed = super.write(buffer, encodedAccessUnitCount, presentationTimeUs)
                clock.onWrite(buffer.position() - start)
                return consumed
            }

            override fun getPositionUs(): Long {
                val pos = super.getPositionUs()
                clock.onPosition(pos)
                return pos
            }

            override fun flush() {
                clock.onFlush()
                super.flush()
            }

            override fun release() {
                clock.onFlush()
                super.release()
            }
        }
    }
}

@UnstableApi
class PaceBeatAudioSink internal constructor(
    sink: AudioSink,
    private val chain: PaceBeatAudioProcessorChain,
    private val playoutClock: PlayoutClock? = null
) : ForwardingAudioSink(sink) {
    constructor(context: Context, chain: PaceBeatAudioProcessorChain, enableFloatOutput: Boolean) : this(
        context,
        TrackingAudioOutputProvider(AudioTrackAudioOutputProvider.Builder(context).build()),
        chain,
        enableFloatOutput
    )

    internal constructor(
        context: Context,
        outputProvider: TrackingAudioOutputProvider,
        chain: PaceBeatAudioProcessorChain,
        enableFloatOutput: Boolean = false
    ) : this(
        DefaultAudioSink.Builder(context)
            .setAudioOutputProvider(outputProvider)
            .setAudioProcessorChain(chain)
            .setEnableFloatOutput(enableFloatOutput)
            .setEnableAudioOutputPlaybackParameters(false)
            .build(),
        chain,
        outputProvider.clock
    )

    private data class PadHold(
        val holdMediaTimeUs: Long,
        val padStartPlayoutUs: Long,
        val padEndPlayoutUs: Long,
        val generation: Long
    )

    private val padHolds = ArrayDeque<PadHold>()
    private val metronome = chain.metronomeAudioProcessor
    private var outputStreamOffsetUs = 0L
    private var hasStreamOffset = false
    private var pendingNextSlotId: Int? = null
    private var pinnedTransitionSchedule: TempoSchedule? = null
    private var sinkSlotId = 0
    private var awaitingAnchor = true
    private var pcm = AudioProcessor.AudioFormat.NOT_SET
    private var inputStart = 0
    private var partLimit = 0
    private var partTimeUs = C.TIME_UNSET

    override fun configure(inputFormat: Format, specifiedBufferSize: Int, outputChannels: IntArray?) {
        super.configure(inputFormat, specifiedBufferSize, outputChannels)
        pcm = if (inputFormat.sampleMimeType == MimeTypes.AUDIO_RAW) {
            AudioProcessor.AudioFormat(inputFormat)
        } else AudioProcessor.AudioFormat.NOT_SET
    }

    override fun setOutputStreamOffsetUs(outputStreamOffsetUs: Long) {
        val normalized = if (outputStreamOffsetUs == C.TIME_UNSET) 0L else outputStreamOffsetUs
        if (!awaitingAnchor && hasStreamOffset && normalized != this.outputStreamOffsetUs) {
            pendingNextSlotId = PlaybackBridge.peekNextPlan()?.slotId
        }
        this.outputStreamOffsetUs = normalized
        hasStreamOffset = true
        super.setOutputStreamOffsetUs(outputStreamOffsetUs)
    }

    override fun setPlaybackParameters(playbackParameters: PlaybackParameters) {
        // ExoPlayer may resend the previous period's parameters after our schedule has advanced.
        if (!PlaybackBridge.hasActiveSchedule()) super.setPlaybackParameters(playbackParameters)
    }

    internal fun applyScheduledParameters(playbackParameters: PlaybackParameters) {
        super.setPlaybackParameters(playbackParameters)
    }

    override fun getCurrentPositionUs(sourceEnded: Boolean): Long {
        val raw = super.getCurrentPositionUs(sourceEnded)
        if (raw == C.TIME_END_OF_SOURCE) return raw
        val clock = playoutClock ?: return raw
        val gen = clock.outputGeneration
        val playoutUs = clock.currentPlayoutUs()
        while (padHolds.isNotEmpty()) {
            val head = padHolds.peekFirst()!!
            if (head.generation != gen || playoutUs >= head.padEndPlayoutUs) {
                padHolds.removeFirst()
            } else {
                break
            }
        }
        val hold = padHolds.peekFirst() ?: return raw
        if (playoutUs < hold.padStartPlayoutUs) return raw
        // Hold below the incoming period's stream offset until playout crosses checkpoint B.
        return minOf(raw, (hold.holdMediaTimeUs - 1L).coerceAtLeast(0L))
    }

    private fun armTransition(plan: TrackAudioPlan, config: com.pacebeat.app.domain.model.MetronomeConfig, trackRelativeUs: Long) {
        sinkSlotId = plan.slotId
        pinnedTransitionSchedule = plan.schedule
        val holdMediaTimeUs = outputStreamOffsetUs
        val gen = playoutClock?.outputGeneration ?: 0L
        val rate = chain.resolvedOutputSampleRate(
            pcm.sampleRate.takeIf { it > 0 } ?: PaceBeatAudioProcessorChain.DEFAULT_OUTPUT_SAMPLE_RATE_HZ
        )
        metronome.armGaplessTransition(
            GaplessTransitionSpec.scheduled(
                slotId = plan.slotId,
                nextConfig = config,
                nextStartMediaTimeUs = trackRelativeUs,
                outputSampleRate = rate,
                schedule = plan.schedule,
                pinUntilReleased = true,
                onPadScheduled = { padStartUs, padEndUs ->
                    if (padEndUs > padStartUs) {
                        padHolds.addLast(PadHold(holdMediaTimeUs, padStartUs, padEndUs, gen))
                    }
                }
            )
        )
    }

    override fun handleBuffer(buffer: ByteBuffer, presentationTimeUs: Long, encodedAccessUnitCount: Int): Boolean {
        val trackRelativeUs = (presentationTimeUs - outputStreamOffsetUs).coerceAtLeast(0L)
        val nextSlotId = pendingNextSlotId
        if (nextSlotId != null || awaitingAnchor) {
            DiagnosticLog.recordAudioEvent(
                "Sink",
                a = trackRelativeUs / 1_000L,
                b = presentationTimeUs / 1_000L,
                c = (outputStreamOffsetUs / 1_000L).toDouble()
            )
            pendingNextSlotId = null
            val snapshot = nextSlotId?.let(PlaybackBridge::snapshotSlot)
            if (snapshot != null) {
                armTransition(snapshot.first, snapshot.second, trackRelativeUs)
            } else {
                if (nextSlotId != null) onSeekFlush()
                pinnedTransitionSchedule = null
                sinkSlotId = 0
                hasStreamOffset = true
                metronome.onAnchorMediaTimeUs(trackRelativeUs)
                awaitingAnchor = false
            }
        }
        val limit = buffer.limit()
        if (partTimeUs == C.TIME_UNSET) inputStart = buffer.position()
        while (true) {
            if (partTimeUs == C.TIME_UNSET) {
                val offsetUs = if (buffer.position() == inputStart) 0L else
                    (buffer.position() - inputStart) / pcm.bytesPerFrame * 1_000_000L / pcm.sampleRate
                partTimeUs = presentationTimeUs + offsetUs
                val boundaryUs = chain.scheduleTempo(
                    trackRelativeUs + offsetUs, this, sinkSlotId, pinnedTransitionSchedule
                )
                partLimit = limit
                if (boundaryUs != null && pcm.sampleRate > 0 && pcm.bytesPerFrame > 0) {
                    // First frame at or after the cut, always relative to the original buffer PTS.
                    val frames = ((boundaryUs - trackRelativeUs) * pcm.sampleRate + 999_999) / 1_000_000
                    if (frames < (limit - inputStart) / pcm.bytesPerFrame) {
                        partLimit = inputStart + frames.toInt() * pcm.bytesPerFrame
                    }
                }
            }
            // DefaultAudioSink requires the identical buffer, limit and PTS on a partial-write retry.
            buffer.limit(partLimit)
            try {
                if (!super.handleBuffer(buffer, partTimeUs, encodedAccessUnitCount)) return false
            } finally {
                buffer.limit(limit)
            }
            partTimeUs = C.TIME_UNSET
            if (partLimit == limit) {
                if (pinnedTransitionSchedule != null) {
                    val bufEndMediaUs = if (pcm.bytesPerFrame > 0 && pcm.sampleRate > 0) {
                        val bufFrames = (limit - inputStart) / pcm.bytesPerFrame
                        trackRelativeUs + Util.sampleCountToDurationUs(bufFrames.toLong(), pcm.sampleRate)
                    } else trackRelativeUs
                    pinnedTransitionSchedule = null
                    metronome.releaseTransitionPinAfter(bufEndMediaUs)
                    PlaybackBridge.commitAudioSlot(sinkSlotId)
                }
                return true
            }
            buffer.position(partLimit)
        }
    }

    private fun onSeekFlush() {
        awaitingAnchor = true
        partTimeUs = C.TIME_UNSET
        metronome.onSeekFlush()
    }

    override fun handleDiscontinuity() {
        if (pendingNextSlotId != null) partTimeUs = C.TIME_UNSET else onSeekFlush()
        super.handleDiscontinuity()
    }

    private fun clearStream() {
        pendingNextSlotId = null
        pinnedTransitionSchedule = null
        padHolds.clear()
        sinkSlotId = 0
        PlaybackBridge.onAudioFlush()
        metronome.onSinkReset()
        onSeekFlush()
    }

    override fun flush() {
        clearStream()
        super.flush()
    }

    override fun reset() {
        clearStream()
        hasStreamOffset = false
        outputStreamOffsetUs = 0L
        pcm = AudioProcessor.AudioFormat.NOT_SET
        super.reset()
    }
}
