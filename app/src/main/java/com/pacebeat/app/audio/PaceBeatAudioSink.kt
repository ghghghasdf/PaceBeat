package com.pacebeat.app.audio

import android.content.Context
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.DefaultAudioSink
import androidx.media3.exoplayer.audio.ForwardingAudioSink
import com.pacebeat.app.domain.log.DiagnosticLog
import java.nio.ByteBuffer

@UnstableApi
class PaceBeatAudioSink internal constructor(
    sink: AudioSink,
    private val chain: PaceBeatAudioProcessorChain
) : ForwardingAudioSink(sink) {
    constructor(context: Context, chain: PaceBeatAudioProcessorChain, enableFloatOutput: Boolean) : this(
        DefaultAudioSink.Builder(context)
            .setAudioProcessorChain(chain)
            .setEnableFloatOutput(enableFloatOutput)
            .setEnableAudioOutputPlaybackParameters(false)
            .build(),
        chain
    )

    private val metronome = chain.metronomeAudioProcessor
    private var outputStreamOffsetUs = 0L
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
        this.outputStreamOffsetUs = if (outputStreamOffsetUs == C.TIME_UNSET) 0L else outputStreamOffsetUs
        super.setOutputStreamOffsetUs(outputStreamOffsetUs)
    }

    override fun handleBuffer(buffer: ByteBuffer, presentationTimeUs: Long, encodedAccessUnitCount: Int): Boolean {
        val trackRelativeUs = (presentationTimeUs - outputStreamOffsetUs).coerceAtLeast(0L)
        if (awaitingAnchor) {
            DiagnosticLog.recordAudioEvent(
                "Sink",
                a = trackRelativeUs / 1_000L,
                b = presentationTimeUs / 1_000L,
                c = (outputStreamOffsetUs / 1_000L).toDouble()
            )
            metronome.onAnchorMediaTimeUs(trackRelativeUs)
            awaitingAnchor = false
        }
        val limit = buffer.limit()
        if (partTimeUs == C.TIME_UNSET) inputStart = buffer.position()
        while (true) {
            if (partTimeUs == C.TIME_UNSET) {
                val offsetUs = if (buffer.position() == inputStart) 0L else
                    (buffer.position() - inputStart) / pcm.bytesPerFrame * 1_000_000L / pcm.sampleRate
                partTimeUs = presentationTimeUs + offsetUs
                val boundaryUs = chain.scheduleTempo(trackRelativeUs + offsetUs, this)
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
            if (partLimit == limit) return true
            buffer.position(partLimit)
        }
    }

    private fun onSeekFlush() {
        awaitingAnchor = true
        partTimeUs = C.TIME_UNSET
        metronome.onSeekFlush()
    }

    override fun handleDiscontinuity() {
        onSeekFlush()
        super.handleDiscontinuity()
    }

    override fun flush() {
        onSeekFlush()
        super.flush()
    }

    override fun reset() {
        onSeekFlush()
        outputStreamOffsetUs = 0L
        pcm = AudioProcessor.AudioFormat.NOT_SET
        super.reset()
    }
}
