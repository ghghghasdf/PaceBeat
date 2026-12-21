package com.pacebeat.app.audio

import androidx.media3.common.PlaybackParameters
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.audio.AudioProcessorChain
import androidx.media3.common.audio.SonicAudioProcessor
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.audio.AudioSink
import com.pacebeat.app.domain.log.DiagnosticLog

@UnstableApi
class PaceBeatAudioProcessorChain(
    val metronomeAudioProcessor: MetronomeAudioProcessor = MetronomeAudioProcessor()
) : AudioProcessorChain {
    private val sonicAudioProcessor = SonicAudioProcessor()
    private val timedSonic = object : AudioProcessor by sonicAudioProcessor {
        override fun queueEndOfStream() {
            sonicAudioProcessor.queueEndOfStream()
            metronomeAudioProcessor.onSonicDrain(sonicAudioProcessor.processedInputBytes)
        }

        override fun flush(streamMetadata: AudioProcessor.StreamMetadata) {
            sonicAudioProcessor.flush(streamMetadata)
        }
    }

    override fun getAudioProcessors(): Array<AudioProcessor> =
        arrayOf(timedSonic, metronomeAudioProcessor)

    internal fun scheduleTempo(trackRelativeUs: Long, sink: AudioSink): Long? {
        val point = PlaybackBridge.tempoSchedule?.at(trackRelativeUs / 1_000L) ?: return null
        // Only DefaultAudioSink can drain the previous Sonic output before changing its speed.
        if (sink.playbackParameters != point.parameters) {
            DiagnosticLog.recordAudioEvent(
                "Tempo",
                a = trackRelativeUs / 1_000L,
                b = point.startMs,
                c = point.bpm,
                d = point.parameters.speed.toDouble()
            )
            sink.playbackParameters = point.parameters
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
