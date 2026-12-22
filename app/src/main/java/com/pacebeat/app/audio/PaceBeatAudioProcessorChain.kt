package com.pacebeat.app.audio

import androidx.media3.common.PlaybackParameters
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.audio.AudioProcessorChain
import androidx.media3.common.audio.SonicAudioProcessor
import androidx.media3.common.util.UnstableApi
import com.pacebeat.app.domain.log.DiagnosticLog

@UnstableApi
class PaceBeatAudioProcessorChain(
    val metronomeAudioProcessor: MetronomeAudioProcessor = MetronomeAudioProcessor(),
    private val outputSampleRateHz: Int = DEFAULT_OUTPUT_SAMPLE_RATE_HZ,
    private val normalizeToStereo: Boolean = true
) : AudioProcessorChain {
    companion object {
        const val DEFAULT_OUTPUT_SAMPLE_RATE_HZ = 48_000
    }

    private val stereoNormalizer = StereoNormalizerAudioProcessor()
    private val sonicAudioProcessor = SonicAudioProcessor()
    private val timedSonic = object : AudioProcessor by sonicAudioProcessor {
        private var pendingInputFormat = AudioProcessor.AudioFormat.NOT_SET
        private var activeInputFormat = AudioProcessor.AudioFormat.NOT_SET

        init {
            applyOutputRate()
        }

        private fun applyOutputRate() {
            if (outputSampleRateHz > 0) sonicAudioProcessor.setOutputSampleRateHz(outputSampleRateHz)
        }

        override fun configure(inputAudioFormat: AudioProcessor.AudioFormat): AudioProcessor.AudioFormat {
            applyOutputRate()
            val output = sonicAudioProcessor.configure(inputAudioFormat)
            pendingInputFormat = inputAudioFormat
            return output
        }

        override fun queueEndOfStream() {
            sonicAudioProcessor.queueEndOfStream()
            val format = activeInputFormat
            if (format.bytesPerFrame > 0 && format.sampleRate > 0) {
                val frames = sonicAudioProcessor.processedInputBytes / format.bytesPerFrame
                metronomeAudioProcessor.onSonicDrainDurationUs(frames * 1_000_000.0 / format.sampleRate)
            }
        }

        override fun flush(streamMetadata: AudioProcessor.StreamMetadata) {
            sonicAudioProcessor.flush(streamMetadata)
            activeInputFormat = pendingInputFormat
        }

        override fun reset() {
            sonicAudioProcessor.reset()
            applyOutputRate()
            pendingInputFormat = AudioProcessor.AudioFormat.NOT_SET
            activeInputFormat = AudioProcessor.AudioFormat.NOT_SET
        }
    }

    override fun getAudioProcessors(): Array<AudioProcessor> =
        if (normalizeToStereo) arrayOf(stereoNormalizer, timedSonic, metronomeAudioProcessor)
        else arrayOf(timedSonic, metronomeAudioProcessor)

    internal fun resolvedOutputSampleRate(inputSampleRate: Int): Int =
        if (outputSampleRateHz > 0) outputSampleRateHz else inputSampleRate

    internal fun scheduleTempo(
        trackRelativeUs: Long,
        sink: PaceBeatAudioSink,
        slotId: Int = 0,
        overrideSchedule: TempoSchedule? = null
    ): Long? {
        val schedule = overrideSchedule ?: PlaybackBridge.activeAudioSchedule(slotId) ?: return null
        val point = schedule.at(trackRelativeUs / 1_000L)
        // Only DefaultAudioSink can drain the previous Sonic output before changing its speed.
        if (sink.playbackParameters != point.parameters) {
            DiagnosticLog.recordAudioEvent(
                "Tempo",
                a = trackRelativeUs / 1_000L,
                b = point.startMs,
                c = point.bpm,
                d = point.parameters.speed.toDouble()
            )
            sink.applyScheduledParameters(point.parameters)
        }
        PlaybackBridge.publishTempo(point)
        return point.nextStartUs
    }

    override fun applyPlaybackParameters(params: PlaybackParameters): PlaybackParameters {
        DiagnosticLog.recordAudioEvent(
            "Audio",
            c = params.speed.toDouble(),
            d = params.pitch.toDouble()
        )
        sonicAudioProcessor.setSpeed(params.speed)
        sonicAudioProcessor.setPitch(params.pitch)
        metronomeAudioProcessor.setSpeed(params.speed)
        return params
    }

    override fun applySkipSilenceEnabled(skipSilenceEnabled: Boolean) = false

    override fun getMediaDuration(playoutDuration: Long) =
        sonicAudioProcessor.getMediaDuration(playoutDuration)

    override fun getSkippedOutputFrameCount() = 0L
}
