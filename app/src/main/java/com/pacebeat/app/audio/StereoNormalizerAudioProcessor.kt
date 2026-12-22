package com.pacebeat.app.audio

import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.audio.BaseAudioProcessor
import androidx.media3.common.util.UnstableApi
import java.nio.ByteBuffer
import kotlin.math.roundToInt

@UnstableApi
class StereoNormalizerAudioProcessor : BaseAudioProcessor() {
    override fun onConfigure(inputAudioFormat: AudioProcessor.AudioFormat): AudioProcessor.AudioFormat {
        val encoding = inputAudioFormat.encoding
        if (inputAudioFormat.channelCount <= 0 ||
            (encoding != C.ENCODING_PCM_16BIT && encoding != C.ENCODING_PCM_FLOAT)
        ) {
            throw AudioProcessor.UnhandledAudioFormatException(inputAudioFormat)
        }
        if (inputAudioFormat.channelCount == 2) return AudioProcessor.AudioFormat.NOT_SET
        return AudioProcessor.AudioFormat(inputAudioFormat.sampleRate, 2, encoding)
    }

    override fun queueInput(inputBuffer: ByteBuffer) {
        val channels = inputAudioFormat.channelCount
        val frames = inputBuffer.remaining() / inputAudioFormat.bytesPerFrame
        val output = replaceOutputBuffer(frames * outputAudioFormat.bytesPerFrame)
        val isFloat = inputAudioFormat.encoding == C.ENCODING_PCM_FLOAT
        if (channels == 1) {
            repeat(frames) {
                if (isFloat) {
                    val sample = inputBuffer.float
                    output.putFloat(sample).putFloat(sample)
                } else {
                    val sample = inputBuffer.short
                    output.putShort(sample).putShort(sample)
                }
            }
        } else {
            repeat(frames) {
                var left = 0.0
                var right = 0.0
                repeat(channels) { channel ->
                    val sample = if (isFloat) inputBuffer.float.toDouble() else inputBuffer.short.toDouble()
                    if (channel % 2 == 0) left += sample else right += sample
                }
                left /= (channels + 1) / 2
                right /= channels / 2
                if (isFloat) {
                    output.putFloat(left.toFloat().coerceIn(-1f, 1f))
                    output.putFloat(right.toFloat().coerceIn(-1f, 1f))
                } else {
                    output.putShort(left.roundToInt().coerceIn(-32768, 32767).toShort())
                    output.putShort(right.roundToInt().coerceIn(-32768, 32767).toShort())
                }
            }
        }
        output.flip()
    }
}
