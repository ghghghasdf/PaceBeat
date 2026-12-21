package com.pacebeat.app.dsp

import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import com.pacebeat.app.domain.contract.AudioFileAnalyzer
import com.pacebeat.app.domain.log.DiagnosticLog
import com.pacebeat.app.domain.model.BeatAnalysisResult
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.roundToLong
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

class AndroidAudioDecoder(
    private val analyzer: BeatAnalyzer = BeatAnalyzer()
) : AudioFileAnalyzer {
    private companion object {
        const val RATE = 22050
        const val TIMEOUT_US = 10000L
    }

    override suspend fun analyzeFile(filePath: String): BeatAnalysisResult = withContext(Dispatchers.Default) {
        val session = analyzer.StreamingSession(RATE)
        val pcm = MonoBuffer(session)
        withContext(Dispatchers.IO) { decode(filePath, pcm) }
        val result = session.finish()
        DiagnosticLog.record(
            "Analyzer",
            "bpm=${"%.2f".format(result.detectedBpm)} var=${result.isVariableTempo} " +
                "spread=${"%.2f".format(result.tempoVariancePercent)}% dur=${result.durationMs}ms " +
                "segs=${result.tempoSegments.size} firstBeats=${result.beatsMs.take(5)}"
        )
        result
    }

    private suspend fun decode(path: String, pcm: MonoBuffer) {
        val extractor = MediaExtractor()
        try {
            extractor.setDataSource(path)
            val index = (0 until extractor.trackCount).firstOrNull {
                extractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true
            } ?: error("No audio track")
            extractor.selectTrack(index)
            val format = extractor.getTrackFormat(index)
            val mime = requireNotNull(format.getString(MediaFormat.KEY_MIME))
            val delay = if (format.containsKey(MediaFormat.KEY_ENCODER_DELAY)) {
                format.getInteger(MediaFormat.KEY_ENCODER_DELAY)
            } else 0
            if (delay in 1..8192) {
                pcm.trimFrames = delay.toLong()
                // Own the trim here rather than asking MediaCodec to apply it too.
                format.setInteger(MediaFormat.KEY_ENCODER_DELAY, 0)
            } else if (format.containsKey(MediaFormat.KEY_ENCODER_DELAY)) {
                format.setInteger(MediaFormat.KEY_ENCODER_DELAY, 0)
            }
            val srcRate = if (format.containsKey(MediaFormat.KEY_SAMPLE_RATE)) {
                format.getInteger(MediaFormat.KEY_SAMPLE_RATE)
            } else 0
            DiagnosticLog.record("Decoder", "mime=$mime rate=$srcRate encoderDelay=$delay")
            val codec = MediaCodec.createDecoderByType(mime)
            try {
                codec.configure(format, null, null, 0)
                codec.start()
                drain(extractor, codec, pcm)
            } finally {
                codec.release()
            }
        } finally {
            extractor.release()
        }
    }

    private suspend fun drain(extractor: MediaExtractor, codec: MediaCodec, pcm: MonoBuffer) {
        val info = MediaCodec.BufferInfo()
        var ended = false
        while (true) {
            currentCoroutineContext().ensureActive()
            if (!ended) {
                val input = codec.dequeueInputBuffer(TIMEOUT_US)
                if (input >= 0) {
                    val bytes = extractor.readSampleData(checkNotNull(codec.getInputBuffer(input)), 0)
                    if (bytes < 0) {
                        codec.queueInputBuffer(input, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                        ended = true
                    } else {
                        codec.queueInputBuffer(input, 0, bytes, extractor.sampleTime, 0)
                        extractor.advance()
                    }
                }
            }
            val output = codec.dequeueOutputBuffer(info, if (ended) TIMEOUT_US else 0L)
            if (output < 0) continue
            try {
                if (info.size > 0 && info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0) {
                    val data = checkNotNull(codec.getOutputBuffer(output)).order(ByteOrder.nativeOrder())
                    data.limit(info.offset + info.size)
                    data.position(info.offset)
                    pcm.append(data, codec.getOutputFormat(output), info.presentationTimeUs)
                }
            } finally {
                codec.releaseOutputBuffer(output, false)
            }
            if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) break
        }
        pcm.flush()
    }

    private class MonoBuffer(private val session: BeatAnalyzer.StreamingSession) {
        private val chunk = FloatArray(4096)
        private var size = 0
        private var phase = 0
        private var sum = 0.0

        var trimFrames = 0L
        private var leading = true

        fun append(data: ByteBuffer, format: MediaFormat, presentationTimeUs: Long) {
            val channels = format.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
            val rate = format.getInteger(MediaFormat.KEY_SAMPLE_RATE)
            require(rate > 0 && channels > 0)
            if (leading && presentationTimeUs < 0) {
                trimFrames = maxOf(trimFrames, (-presentationTimeUs.toDouble() * rate / 1_000_000).roundToLong())
            }
            val encoding = if (format.containsKey(MediaFormat.KEY_PCM_ENCODING)) {
                format.getInteger(MediaFormat.KEY_PCM_ENCODING)
            } else AudioFormat.ENCODING_PCM_16BIT
            while (data.hasRemaining()) {
                var mono = 0.0
                repeat(channels) {
                    mono += when (encoding) {
                        AudioFormat.ENCODING_PCM_16BIT -> data.short.toDouble()
                        AudioFormat.ENCODING_PCM_FLOAT -> data.float * 32768.0
                        AudioFormat.ENCODING_PCM_8BIT -> ((data.get().toInt() and 255) - 128) * 256.0
                        AudioFormat.ENCODING_PCM_24BIT_PACKED -> {
                            data.get()
                            data.short.toDouble()
                        }
                        AudioFormat.ENCODING_PCM_32BIT -> data.int / 65536.0
                        else -> error("Unsupported PCM encoding $encoding")
                    }
                }
                if (trimFrames > 0) {
                    trimFrames--
                    continue
                }
                leading = false
                mono /= channels
                // Integrate fractional source frames across codec buffer boundaries.
                var remaining = RATE
                while (remaining > 0) {
                    val weight = minOf(rate - phase, remaining)
                    sum += mono * weight
                    phase += weight
                    remaining -= weight
                    if (phase == rate) {
                        chunk[size++] = (sum / rate / 32768.0).toFloat()
                        if (size == chunk.size) flush()
                        phase = 0
                        sum = 0.0
                    }
                }
            }
        }

        fun flush() {
            session.append(chunk, size)
            size = 0
        }
    }
}
