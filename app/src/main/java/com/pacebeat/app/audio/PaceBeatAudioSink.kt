package com.pacebeat.app.audio

import android.content.Context
import androidx.media3.common.C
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
        chain.scheduleTempo(trackRelativeUs, this)
        return super.handleBuffer(buffer, presentationTimeUs, encodedAccessUnitCount)
    }

    private fun onSeekFlush() {
        awaitingAnchor = true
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
        super.reset()
    }
}
