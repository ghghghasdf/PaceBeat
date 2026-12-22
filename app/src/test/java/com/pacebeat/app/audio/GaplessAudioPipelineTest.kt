package com.pacebeat.app.audio

import android.content.Context
import android.content.ContextWrapper
import android.media.AudioFormat as AndroidAudioFormat
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.audio.AudioProcessingPipeline
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.audio.AudioProcessor.AudioFormat
import androidx.media3.common.audio.AudioProcessor.StreamMetadata
import androidx.media3.common.util.UnstableApi
import androidx.media3.common.util.Util
import androidx.media3.exoplayer.audio.AudioOutput
import androidx.media3.exoplayer.audio.AudioOutputProvider
import androidx.media3.exoplayer.audio.AudioSink
import com.google.common.collect.ImmutableList
import com.pacebeat.app.audio.MetronomeClickGenerator.Accent
import com.pacebeat.app.domain.model.AccentPattern
import com.pacebeat.app.domain.model.MetronomeConfig
import com.pacebeat.app.domain.model.MetronomeTick
import com.pacebeat.app.domain.model.SegmentPlaybackSpec
import java.lang.reflect.Proxy
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.roundToInt
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(UnstableApi::class)
class GaplessAudioPipelineTest {
    private val chain = PaceBeatAudioProcessorChain()
    private val metronome = chain.metronomeAudioProcessor
    private val pipeline = AudioProcessingPipeline(ImmutableList.copyOf(chain.audioProcessors))
    private val mono = AudioFormat(44_100, 1, C.ENCODING_PCM_16BIT)
    private val stereo = AudioFormat(48_000, 2, C.ENCODING_PCM_16BIT)
    private val mix = MetronomeConfig(
        targetBpm = 180, metronomeVolume = 1f, accentPattern = AccentPattern.UNIFORM_180
    )

    @After
    fun clearBridge() {
        PlaybackBridge.detach(metronome)
        PlaybackBridge.setCurrentPlan(null, MetronomeConfig())
    }

    private fun buffer(bytes: Int): ByteBuffer =
        ByteBuffer.allocateDirect(bytes).order(ByteOrder.nativeOrder())

    @Test
    fun monoDuplicatesBothEncodingsAndStereoBypasses() {
        val normalizer = StereoNormalizerAudioProcessor()
        for (encoding in listOf(C.ENCODING_PCM_16BIT, C.ENCODING_PCM_FLOAT)) {
            val format = AudioFormat(44_100, 2, encoding)
            assertSame(AudioFormat.NOT_SET, normalizer.configure(format))
            assertFalse(normalizer.isActive)
            assertEquals(format, normalizer.configure(AudioFormat(44_100, 1, encoding)))
            normalizer.flush(StreamMetadata.DEFAULT)
            val input = if (encoding == C.ENCODING_PCM_FLOAT) buffer(8).putFloat(-0.5f).putFloat(0.25f)
            else buffer(4).putShort(Short.MIN_VALUE).putShort(1234)
            input.flip()
            normalizer.queueInput(input)
            assertFalse(input.hasRemaining())
            val output = normalizer.output
            if (encoding == C.ENCODING_PCM_FLOAT) {
                assertArrayEquals(floatArrayOf(-0.5f, -0.5f, 0.25f, 0.25f), FloatArray(4) { output.float }, 0f)
            } else {
                assertArrayEquals(shortArrayOf(-32768, -32768, 1234, 1234), ShortArray(4) { output.short })
            }
            assertFalse(output.hasRemaining())
        }
    }

    @Test
    fun surroundMixAveragesEachSideAndClampsFloatPeaks() {
        val normalizer = StereoNormalizerAudioProcessor()
        assertEquals(stereo, normalizer.configure(AudioFormat(48_000, 6, C.ENCODING_PCM_16BIT)))
        normalizer.flush(StreamMetadata.DEFAULT)
        val pcm = buffer(12)
        for (value in shortArrayOf(300, -60, 600, -120, 900, -180)) pcm.putShort(value)
        pcm.flip()
        normalizer.queueInput(pcm)
        val stereoPcm = normalizer.output
        assertEquals(600, stereoPcm.short.toInt())
        assertEquals(-120, stereoPcm.short.toInt())

        normalizer.configure(AudioFormat(48_000, 3, C.ENCODING_PCM_FLOAT))
        normalizer.flush(StreamMetadata.DEFAULT)
        val floats = buffer(12).putFloat(1.5f).putFloat(-2f).putFloat(1f)
        floats.flip()
        normalizer.queueInput(floats)
        val out = normalizer.output
        assertEquals(1f, out.float, 0f)
        assertEquals(-1f, out.float, 0f)
    }

    @Test
    fun invalidChannelCountAndUnsupportedEncodingAreRejected() {
        val normalizer = StereoNormalizerAudioProcessor()
        val invalid = listOf(
            AudioFormat(48_000, 0, C.ENCODING_PCM_16BIT),
            AudioFormat(48_000, 2, C.ENCODING_PCM_8BIT)
        )
        for (format in invalid) {
            assertThrows(AudioProcessor.UnhandledAudioFormatException::class.java) {
                normalizer.configure(format)
            }
        }
    }

    private fun readStereo(): ShortArray {
        val out = pipeline.output
        return ShortArray(out.remaining() / 4) {
            val left = out.short
            assertEquals(left, out.short)
            left
        }
    }

    private fun render(frames: Int, format: AudioFormat = stereo): ShortArray {
        val input = buffer(frames * format.bytesPerFrame)
        pipeline.queueInput(input)
        assertFalse(input.hasRemaining())
        return readStereo()
    }

    private fun drain(): ShortArray {
        pipeline.queueEndOfStream()
        var samples = ShortArray(0)
        while (!pipeline.isEnded) {
            val chunk = readStereo()
            assertTrue(chunk.isNotEmpty() || pipeline.isEnded)
            samples += chunk
        }
        return samples
    }

    @Test
    fun sonicDrainsUsingTheActiveInputRateBeforeSwitchingFormatAndSpeed() {
        pipeline.reset()
        metronome.updateConfig(mix.copy(ticks = listOf(MetronomeTick(1_250_010L, true, 0))))
        assertEquals(stereo, pipeline.configure(mono))
        pipeline.flush(StreamMetadata.DEFAULT)
        val rendered = render(44_100, mono)
        chain.applyPlaybackParameters(PlaybackParameters(1.5f, 1f))
        assertEquals(stereo, pipeline.configure(stereo))
        val tail = drain()
        assertEquals(48_000.0, (rendered.size + tail.size).toDouble(), 1.0)
        pipeline.flush(StreamMetadata.DEFAULT)
        val after = render(24_000)
        assertEquals(8_000, after.indexOfFirst { it != 0.toShort() })
    }

    private fun schedule(speed: Float): TempoSchedule {
        val bpm = 180.0 / speed
        return TempoSchedule(listOf(SegmentPlaybackSpec(0L, 10_000L, bpm, bpm, 0, 1.0, speed, 1f)))
    }

    private fun assertCadence(samples: ShortArray, accentPeriod: Int) {
        val expected = ShortArray(samples.size)
        for (frame in samples.indices step 16_000) {
            val start = (maxOf(0, frame - 1)..minOf(samples.lastIndex, frame + 1))
                .firstOrNull { samples[it] != 0.toShort() } ?: error("Missing tick at $frame")
            val strong = accentPeriod > 1 && frame / 16_000 % accentPeriod == 0
            val accent = if (strong) Accent.STRONG else Accent.NORMAL
            val wave = MetronomeClickGenerator.generate(mix.sound, 48_000, accent)
            repeat(minOf(wave.size, samples.size - start)) {
                expected[start + it] = (wave[it] * Short.MAX_VALUE).roundToInt().toShort()
            }
        }
        assertArrayEquals(expected, samples)
    }

    private fun assertTransition(
        pattern: AccentPattern,
        accentPeriod: Int,
        drains: Int,
        boundary: Int,
        firstAUs: Long = 0L,
        firstBUs: Long = 2_500_000L,
        firstBIndex: Int = 2
    ) {
        val a = mix.copy(accentPattern = pattern, ticks = listOf(MetronomeTick(firstAUs, true, 0)))
        metronome.updateConfig(a)
        chain.applyPlaybackParameters(PlaybackParameters(1.4516f, 1f))
        assertEquals(stereo, pipeline.configure(mono))
        pipeline.flush(StreamMetadata.DEFAULT)
        val before = render(44_100, mono)
        val b = a.copy(ticks = List(2) { MetronomeTick(firstBUs + 555_567L * it, true, firstBIndex + it) })
        val speed = 1.6667f
        val firstFrames = schedule(speed).outputFramesBetween(0, firstBUs, 48_000)
        metronome.armGaplessTransition(GaplessTransitionSpec(2, b, 0L, firstFrames, firstBIndex, speed.toDouble()))
        assertEquals(stereo, pipeline.configure(stereo))
        chain.applyPlaybackParameters(PlaybackParameters(speed, 1f))
        val tailAndPad = drain()
        assertTrue(tailAndPad.size < accentPeriod * 16_000)
        assertEquals(boundary, before.size + tailAndPad.size)
        pipeline.flush(StreamMetadata.DEFAULT)
        repeat(drains - 1) {
            assertEquals(0, drain().size)
            pipeline.flush(StreamMetadata.DEFAULT)
        }
        val after = render(168_000) + drain()
        assertCadence(before + tailAndPad + after, accentPeriod)
    }

    @Test
    fun uniformOutroAndLongIntroKeepCadenceAcrossTwoDrains() {
        assertTransition(AccentPattern.UNIFORM_180, accentPeriod = 1, drains = 2, boundary = 40_001)
    }

    @Test
    fun alternatingBridgeMatchesTheNextFootAcrossTwoDrains() {
        assertTransition(AccentPattern.TWO_BEAT_LR, accentPeriod = 2, drains = 2, boundary = 56_001)
    }

    @Test
    fun fourBeatBridgeMatchesTheNextDownbeatAcrossThreeDrains() {
        assertTransition(AccentPattern.FOUR_BEAT_ACCENT, accentPeriod = 4, drains = 3, boundary = 88_001)
    }

    @Test
    fun firstTickAtZeroDoesNotDoubleFireWhenFractionalPadRoundsUp() {
        assertTransition(
            AccentPattern.FOUR_BEAT_ACCENT, accentPeriod = 4, drains = 3, boundary = 64_001,
            firstAUs = 25L, firstBUs = 0L, firstBIndex = 0
        )
    }

    @Test
    fun nonZeroStartMediaTimePreservesIntroLeadInTicks() {
        val a = mix.copy(ticks = listOf(MetronomeTick(0L, true, 0)))
        metronome.updateConfig(a)
        chain.applyPlaybackParameters(PlaybackParameters(1f, 1f))
        assertEquals(stereo, pipeline.configure(stereo))
        pipeline.flush(StreamMetadata.DEFAULT)
        val before = render(16_000)

        val bTicks = listOf(
            MetronomeTick(5_000L, true, 0),
            MetronomeTick(1_020_000L, true, 1),
            MetronomeTick(1_353_333L, true, 2)
        )
        val startUs = 20_000L
        val firstFrames = schedule(1f).outputFramesBetween(startUs, bTicks[1].mediaTimeUs, 48_000)
        metronome.armGaplessTransition(
            GaplessTransitionSpec(2, mix.copy(ticks = bTicks), startUs, firstFrames, bTicks[1].tickIndex, 1.0)
        )
        val tailAndPad = drain()
        pipeline.flush(StreamMetadata.DEFAULT)
        val after = render(72_000) + drain()
        assertCadence(before + tailAndPad + after, 1)
    }

    @Test
    fun editingTheFirstBeatDuringALongIntroKeepsTheRunnerUntilTheEditedBeat() {
        metronome.updateConfig(mix.copy(ticks = listOf(MetronomeTick(0, true, 0))))
        pipeline.configure(stereo)
        pipeline.flush(StreamMetadata.DEFAULT)
        val before = render(16_000)
        val next = mix.copy(ticks = listOf(MetronomeTick(2_500_000L, true, 0)))
        metronome.armGaplessTransition(GaplessTransitionSpec(2, next, 0L, 120_000.0, 0, 1.0))
        val pad = drain()
        pipeline.flush(StreamMetadata.DEFAULT)
        val intro = render(36_000)
        metronome.updateConfig(next.copy(ticks = listOf(
            MetronomeTick(100_000L, true, 0), MetronomeTick(2_833_334L, true, 1)
        )))
        val edited = render(104_000)
        assertCadence(before + pad + intro + edited, 1)
    }

    @Test
    fun changingTargetBpmDuringLongIntroKeepsLeadInUntilDelayedBeat() {
        val planA = TrackAudioPlan(1, "A", schedule(1.5f), listOf(MetronomeTick(0L, true, 0)), 180)
        val bTicks = listOf(
            MetronomeTick(3_000_000L, true, 0),
            MetronomeTick(3_500_000L, true, 1)
        )
        val planB180 = TrackAudioPlan(2, "B", schedule(1.5f), bTicks, 180)
        PlaybackBridge.attach(metronome)
        PlaybackBridge.setCurrentPlan(planA, mix)
        PlaybackBridge.setNextPlan(planB180)
        chain.applyPlaybackParameters(PlaybackParameters(1.5f, 1f))
        pipeline.configure(stereo)
        pipeline.flush(StreamMetadata.DEFAULT)
        val before = render(16_000)

        metronome.armGaplessTransition(
            GaplessTransitionSpec.scheduled(2, PlaybackBridge.buildConfigFor(planB180), 0L, 48_000, planB180.schedule)
        )
        val pad = drain()
        pipeline.flush(StreamMetadata.DEFAULT)
        // Advance 1.0s media time (= 32,000 output frames at 1.5x, i.e., 2 beats into the 3s intro).
        val introBefore = render(48_000)

        // Change target BPM 180 -> 150 (120 BPM song speed 1.5x -> 1.25x) while keeping identical media ticks!
        val sched150 = TempoSchedule(listOf(SegmentPlaybackSpec(0L, 10_000L, 120.0, 120.0, 0, 1.0, 1.25f, 1f)))
        val planB150 = TrackAudioPlan(2, "B", sched150, bTicks, 150)
        PlaybackBridge.promoteNextToCurrent(2, planB150, mix.copy(targetBpm = 150))
        chain.applyPlaybackParameters(PlaybackParameters(1.25f, 1f))
        val speedDrain = drain()
        pipeline.flush(StreamMetadata.DEFAULT)
        // Render remaining 2.0s+ media time at 1.25x (48,000 * 3 = 144,000 input frames -> ~115,200 output frames).
        val introAndFirstBeats = render(144_000) + drain()

        val afterChange = speedDrain + introAndFirstBeats
        val clicks = mutableListOf<Int>()
        var last = -2_400
        for (f in afterChange.indices) {
            if (afterChange[f] != 0.toShort() && f - last >= 2_400) {
                clicks += f
                last = f
            }
        }
        // At 150 BPM (19,200 frames/beat), lead-in ticks continue past the old 180 BPM cutoff (~48k) up to Track B's delayed beat (~77.7k) and into beat 2 (~96.9k).
        assertEquals(6, clicks.size)
        // First 3 lead-in intervals and Track B's musical interval are exact 150 BPM (19,200 frames).
        for (idx in listOf(1, 2, 3, 5)) {
            val interval = clicks[idx] - clicks[idx - 1]
            assertTrue("Expected 150 BPM interval (~19200) at index $idx, got $interval in $clicks", interval in 19_190..19_210)
        }
        // Final lead-in click fires well past the old 180 BPM cutoff without missing a beat or double-firing into beat 1.
        assertTrue("Expected lead-in click past old 180 BPM cutoff, got $clicks", clicks[3] > 55_000)
        val handoff = clicks[4] - clicks[3]
        assertTrue("Expected clean phase handoff into delayed beat 1, got $handoff in $clicks", handoff in 9_600..28_800)
        assertTrue(before.isNotEmpty() && pad.size >= 0 && introBefore.isNotEmpty())
    }

    @Test
    fun mutedRunnerResumesOnPhaseWithoutPaddingABeatlessNextTrack() {
        metronome.updateConfig(mix.copy(enabled = false, ticks = listOf(MetronomeTick(0, true, 0))))
        pipeline.configure(stereo)
        pipeline.flush(StreamMetadata.DEFAULT)
        assertTrue(render(8_000).all { it == 0.toShort() })
        metronome.armGaplessTransition(GaplessTransitionSpec(2, mix, 0L, null, 0, 1.0))
        assertEquals(0, drain().size)
        pipeline.flush(StreamMetadata.DEFAULT)
        metronome.updateConfig(mix)
        assertEquals(8_000, render(8_001).indexOfFirst { it != 0.toShort() })
    }

    private val current = TrackAudioPlan(1, "A", schedule(1f), listOf(MetronomeTick(0, true, 0)), 180)
    private val nextAtZero = TrackAudioPlan(2, "B", schedule(1f), listOf(MetronomeTick(0, true, 0)), 180)
    private var discontinuities = 0

    private fun configuredSink(
        next: TrackAudioPlan,
        first: TrackAudioPlan = current,
        settings: MetronomeConfig = mix,
        positionUs: () -> Long = { C.TIME_END_OF_SOURCE }
    ): PaceBeatAudioSink {
        PlaybackBridge.setCurrentPlan(first, settings)
        PlaybackBridge.setNextPlan(next)
        PlaybackBridge.attach(metronome)
        var params = PlaybackParameters.DEFAULT
        val delegate = Proxy.newProxyInstance(
            AudioSink::class.java.classLoader, arrayOf(AudioSink::class.java)
        ) { _, method, args ->
            when (method.name) {
                "configure", "setOutputStreamOffsetUs", "flush", "pause", "play" -> Unit
                "getCurrentPositionUs" -> positionUs()
                "getPlaybackParameters" -> params
                "setPlaybackParameters" -> { params = chain.applyPlaybackParameters(args[0] as PlaybackParameters) }
                "handleDiscontinuity" -> { discontinuities++ }
                "handleBuffer" -> true
                else -> error(method.name)
            }
        } as AudioSink
        val sink = PaceBeatAudioSink(delegate, chain)
        val raw = Format.Builder().setSampleMimeType(MimeTypes.AUDIO_RAW).setSampleRate(48_000)
            .setChannelCount(2).setPcmEncoding(C.ENCODING_PCM_16BIT).build()
        sink.configure(raw, 0, null)
        pipeline.configure(stereo)
        pipeline.flush(StreamMetadata.DEFAULT)
        return sink
    }

    private fun assertTransitionAfterFlush(seek: Boolean) {
        val first = current.copy(ticks = current.ticks + MetronomeTick(500_000, true, 1))
        val sink = configuredSink(nextAtZero, first)
        sink.setOutputStreamOffsetUs(1_000_000L)
        if (seek) {
            assertTrue(sink.handleBuffer(buffer(4), 1_000_000L, 1))
            render(6_000)
        }
        sink.flush()
        pipeline.flush(StreamMetadata.DEFAULT)
        assertTrue(sink.handleBuffer(buffer(4), if (seek) 1_500_000L else 1_000_000L, 1))
        val before = render(8_000)
        sink.setOutputStreamOffsetUs(2_000_000L)
        sink.handleDiscontinuity()
        assertTrue(sink.handleBuffer(buffer(4), 2_000_000L, 1))
        val pad = drain()
        assertEquals(8_000, pad.size)
        pipeline.flush(StreamMetadata.DEFAULT)
        assertCadence(before + pad + render(2_000), 1)
    }

    @Test
    fun rendererEnableFlushKeepsTheInitialStreamOffset() {
        assertTransitionAfterFlush(seek = false)
    }

    @Test
    fun seekingWithinATrackWithoutResendingItsOffsetStillAllowsGaplessTransition() {
        assertTransitionAfterFlush(seek = true)
    }

    private class FakeAudioOutput(private val config: AudioOutputProvider.OutputConfig) : AudioOutput {
        var playoutUs = 0L
        var writtenBytes = 0L
        var paused = false
        var released = false
        var rejectNextWrites = 0
        val samples = mutableListOf<Short>()

        override fun play() { paused = false }
        override fun pause() { paused = true }
        override fun write(buffer: ByteBuffer, encodedAccessUnitCount: Int, presentationTimeUs: Long): Boolean {
            if (rejectNextWrites > 0) {
                rejectNextWrites--
                return false
            }
            val count = buffer.remaining()
            writtenBytes += count
            while (buffer.remaining() >= 2) samples.add(buffer.short)
            return true
        }
        override fun flush() { playoutUs = 0L; writtenBytes = 0L }
        override fun stop() = Unit
        override fun release() { released = true }
        override fun setVolume(volume: Float) = Unit
        override fun isOffloadedPlayback() = false
        override fun getAudioSessionId() = config.audioSessionId
        override fun getSampleRate() = config.sampleRate
        override fun getBufferSizeInFrames() = (config.bufferSize / 4).toLong()
        override fun getPositionUs() = playoutUs
        override fun getPlaybackParameters() = PlaybackParameters.DEFAULT
        override fun isStalled() = false
        override fun addListener(listener: AudioOutput.Listener) = Unit
        override fun removeListener(listener: AudioOutput.Listener) = Unit
        override fun setPlaybackParameters(playbackParameters: PlaybackParameters) = Unit
        override fun setOffloadDelayPadding(delayInFrames: Int, paddingInFrames: Int) = Unit
        override fun setOffloadEndOfStream() = Unit
        override fun attachAuxEffect(effectId: Int) = Unit
        override fun setAuxEffectSendLevel(level: Float) = Unit
        override fun setPreferredDevice(audioDeviceInfo: android.media.AudioDeviceInfo?) = Unit
    }

    private class FakeAudioOutputProvider : AudioOutputProvider {
        var createdOutputs = 0
        lateinit var activeOutput: FakeAudioOutput

        override fun getFormatSupport(formatConfig: AudioOutputProvider.FormatConfig) =
            AudioOutputProvider.FormatSupport.Builder()
                .setFormatSupportLevel(AudioOutputProvider.FORMAT_SUPPORTED_DIRECTLY)
                .build()

        override fun getOutputConfig(formatConfig: AudioOutputProvider.FormatConfig): AudioOutputProvider.OutputConfig {
            val mask = when (formatConfig.format.channelCount) {
                1 -> AndroidAudioFormat.CHANNEL_OUT_MONO
                else -> AndroidAudioFormat.CHANNEL_OUT_STEREO
            }
            return AudioOutputProvider.OutputConfig.Builder()
                .setEncoding(formatConfig.format.pcmEncoding)
                .setSampleRate(formatConfig.format.sampleRate)
                .setChannelMask(mask)
                .setBufferSize(48_000)
                .setAudioSessionId(formatConfig.audioSessionId)
                .setAudioAttributes(formatConfig.audioAttributes)
                .build()
        }

        override fun getAudioOutput(config: AudioOutputProvider.OutputConfig): AudioOutput {
            createdOutputs++
            activeOutput = FakeAudioOutput(config)
            return activeOutput
        }

        override fun addListener(listener: AudioOutputProvider.Listener) = Unit
        override fun removeListener(listener: AudioOutputProvider.Listener) = Unit
        override fun release() = Unit
    }

    private fun feedRealSink(sink: PaceBeatAudioSink, bytes: Int, ptsUs: Long) {
        val buf = buffer(bytes)
        var attempts = 0
        while (!sink.handleBuffer(buf, ptsUs, 1)) {
            check(++attempts < 200) { "DefaultAudioSink did not accept buffer at $ptsUs" }
        }
    }

    private fun testContext(): Context = object : ContextWrapper(null) {
        override fun getApplicationContext(): Context = this
    }

    @Test
    fun realDefaultAudioSinkReusesOutputHoldsThroughPadHandlesSkippedPollAndNonZeroStartPts() {
        val fakeProvider = FakeAudioOutputProvider()
        val tracking = TrackingAudioOutputProvider(fakeProvider)
        val sink = PaceBeatAudioSink(testContext(), tracking, chain, enableFloatOutput = false)
        val offsetA = 1_000_000L
        val offsetB = 2_000_000L
        val bStartRelativeUs = 23_000L
        val next = TrackAudioPlan(2, "B", schedule(0.5f), listOf(MetronomeTick(bStartRelativeUs, true, 2)), 180)
        PlaybackBridge.setCurrentPlan(current, mix.copy(accentPattern = AccentPattern.FOUR_BEAT_ACCENT))
        PlaybackBridge.setNextPlan(next)
        PlaybackBridge.attach(metronome)

        val fmtA = Format.Builder().setSampleMimeType(MimeTypes.AUDIO_RAW).setSampleRate(44_100)
            .setChannelCount(1).setPcmEncoding(C.ENCODING_PCM_16BIT).build()
        val fmtB = Format.Builder().setSampleMimeType(MimeTypes.AUDIO_RAW).setSampleRate(48_000)
            .setChannelCount(2).setPcmEncoding(C.ENCODING_PCM_16BIT).build()

        // Mirrors BaseRenderer.enable(): configure + setOutputStreamOffsetUs BEFORE flush()!
        sink.configure(fmtA, 0, null)
        sink.setOutputStreamOffsetUs(offsetA)
        sink.flush()
        sink.play()
        // Feed 1.0s of 44.1 kHz mono (44,100 frames = 88,200 bytes) -> 48,000 stereo 48 kHz frames.
        feedRealSink(sink, 44_100 * 2, offsetA)

        // Transition to 48 kHz stereo Track B starting at non-zero trackRelativeUs (23 ms)!
        sink.setOutputStreamOffsetUs(offsetB)
        sink.handleDiscontinuity()
        sink.configure(fmtB, 0, null)
        feedRealSink(sink, 24_000 * 4, offsetB + bStartRelativeUs)

        // Output format normalized to 48kHz stereo PCM16 -> DefaultAudioSink reused AudioOutput!
        assertEquals(1, fakeProvider.createdOutputs)
        val out = fakeProvider.activeOutput
        // Total frames written for A (~48k) + pad (~48k for 4-beat alignment) + B (~48k at 0.5x = 96k? 24k/0.5=48k).
        val padStartUs = 1_000_000L
        val padEndUs = 2_000_000L

        // 1) Normal Track A playback
        out.playoutUs = 500_000L
        assertEquals(offsetA + 500_000L, sink.getCurrentPositionUs(false))

        // 2) Throughout the 1.0s pad (including pause/resume), position MUST stay < offsetB (never cross offsetB even though ptsB = offsetB + 23ms!)
        for (t in padStartUs until padEndUs step 50_000L) {
            out.playoutUs = t
            val pos = sink.getCurrentPositionUs(false)
            assertTrue("Expected pos < offsetB ($offsetB) during pad at $t, got $pos", pos < offsetB)
        }
        out.playoutUs = padStartUs + 500_000L
        sink.pause()
        assertEquals(offsetB - 1L, sink.getCurrentPositionUs(false))
        sink.play()
        assertEquals(offsetB - 1L, sink.getCurrentPositionUs(false))

        // 3) At exact checkpoint B (playoutUs == padEndUs), releases immediately to offsetB + bStartRelativeUs!
        out.playoutUs = padEndUs
        val atStartB = sink.getCurrentPositionUs(false)
        assertTrue("Expected release to >= offsetB + 23ms, got $atStartB", atStartB >= offsetB + bStartRelativeUs)

        // 4) Missed-pad poll test (reviewer F2 counterexample): 100ms pad at 1x, NEVER polled during the pad!
        val chain2 = PaceBeatAudioProcessorChain()
        val fake2 = FakeAudioOutputProvider()
        val realSink2 = PaceBeatAudioSink(testContext(), TrackingAudioOutputProvider(fake2), chain2, false)
        val offsetC = 3_000_000L
        // 180 BPM uniform: A has 43,200 frames (900ms = 2.7 beats) -> needs 4,800 frames (100ms) pad before B at tick 0!
        val nextC = TrackAudioPlan(3, "C", schedule(1f), listOf(MetronomeTick(0L, true, 0)), 180)
        PlaybackBridge.detach(metronome)
        PlaybackBridge.attach(chain2.metronomeAudioProcessor)
        PlaybackBridge.setCurrentPlan(current, mix)
        PlaybackBridge.setNextPlan(nextC)
        realSink2.configure(fmtB, 0, null)
        realSink2.setOutputStreamOffsetUs(offsetA)
        realSink2.flush()
        realSink2.play()
        feedRealSink(realSink2, 43_200 * 4, offsetA)
        realSink2.setOutputStreamOffsetUs(offsetC)
        realSink2.handleDiscontinuity()
        feedRealSink(realSink2, 24_000 * 4, offsetC)
        val out2 = fake2.activeOutput
        // Poll BEFORE pad (850ms), then SKIP the entire 100ms pad (900ms..1000ms) and poll directly at 1010ms!
        out2.playoutUs = 850_000L
        assertEquals(offsetA + 850_000L, realSink2.getCurrentPositionUs(false))
        out2.playoutUs = 1_010_000L
        val afterSkippedPad = realSink2.getCurrentPositionUs(false)
        assertEquals(offsetC + 10_000L, afterSkippedPad)
        PlaybackBridge.detach(chain2.metronomeAudioProcessor)
    }

    @Test
    fun editsBeforeArmingAndDuringPadStayCoherentBetweenSonicAndMetronome() {
        val fakeProvider = FakeAudioOutputProvider()
        val tracking = TrackingAudioOutputProvider(fakeProvider)
        val sink = PaceBeatAudioSink(testContext(), tracking, chain, enableFloatOutput = false)
        val offsetA = 1_000_000L
        val offsetB = 2_000_000L
        val fmtB = Format.Builder().setSampleMimeType(MimeTypes.AUDIO_RAW).setSampleRate(48_000)
            .setChannelCount(2).setPcmEncoding(C.ENCODING_PCM_16BIT).build()
        val planB1 = TrackAudioPlan(2, "B", schedule(1f), listOf(MetronomeTick(0L, true, 0)), 180)
        val planB2 = TrackAudioPlan(2, "B", schedule(1.5f), listOf(MetronomeTick(100_000L, true, 0)), 180)
        PlaybackBridge.attach(metronome)
        PlaybackBridge.setCurrentPlan(current, mix)
        PlaybackBridge.setNextPlan(planB1)

        sink.configure(fmtB, 0, null)
        sink.setOutputStreamOffsetUs(offsetA)
        sink.flush()
        sink.play()
        feedRealSink(sink, 8_000 * 4, offsetA)

        // Edit arrives AFTER setOutputStreamOffsetUs(offsetB) and BEFORE handleBuffer(B): both Sonic and Metronome snapshot planB2!
        sink.setOutputStreamOffsetUs(offsetB)
        sink.handleDiscontinuity()
        PlaybackBridge.setNextPlan(planB2)
        feedRealSink(sink, 16_000 * 4, offsetB)
        assertEquals(1.5f, sink.playbackParameters.speed, 0.0001f)

        // Now verify deferred edit during a forced partial-write retry with a 1,024-frame first buffer
        // at 48 kHz 1.5x (below Sonic's 1,476-frame threshold, so bufC1 produces zero PCM until bufC2 drains it!).
        val chain3 = PaceBeatAudioProcessorChain()
        val metro3 = chain3.metronomeAudioProcessor
        val fake3 = FakeAudioOutputProvider()
        val sink3 = PaceBeatAudioSink(testContext(), TrackingAudioOutputProvider(fake3), chain3, false)
        val planA3 = TrackAudioPlan(10, "A3", schedule(1f), listOf(MetronomeTick(0L, true, 0)), 180)
        val planC1 = TrackAudioPlan(
            11, "C", schedule(1.5f),
            listOf(MetronomeTick(0L, true, 0), MetronomeTick(500_000L, true, 1)), 180
        )
        val sched150 = TempoSchedule(listOf(SegmentPlaybackSpec(0L, 10_000L, 120.0, 120.0, 0, 1.0, 1.25f, 1f)))
        val planC2 = TrackAudioPlan(
            11, "C", sched150,
            listOf(MetronomeTick(100_000L, true, 0), MetronomeTick(600_000L, true, 1), MetronomeTick(1_100_000L, true, 2)), 150
        )
        val offsetC = 3_000_000L
        PlaybackBridge.detach(metronome)
        PlaybackBridge.attach(metro3)
        PlaybackBridge.setCurrentPlan(planA3, mix)
        PlaybackBridge.setNextPlan(planC1)
        sink3.configure(fmtB, 0, null)
        sink3.setOutputStreamOffsetUs(offsetA)
        sink3.flush()
        sink3.play()
        // Feed 8,000 frames of Track A (180 BPM beat 0 at frame 0; 8,000 frames remain until next beat at 16,000).
        feedRealSink(sink3, 8_000 * 4, offsetA)
        sink3.setOutputStreamOffsetUs(offsetC)
        sink3.handleDiscontinuity()
        // Force partial-write retries during pad draining so handleBuffer(bufC1) returns false before accepting!
        fake3.activeOutput.rejectNextWrites = 2
        val bufC1 = buffer(1_024 * 4) // 1,024 frames at 48 kHz 1.5x -> Sonic buffers without emitting PCM!
        assertFalse(sink3.handleBuffer(bufC1, offsetC, 1))
        // Mutate planC1 -> planC2 (speed 1.5x -> 1.25x, tick 0ms -> 100ms, targetBpm 180 -> 150) DURING the retry!
        PlaybackBridge.setNextPlan(planC2)
        var retries = 0
        while (!sink3.handleBuffer(bufC1, offsetC, 1)) check(++retries < 50)
        // Sonic accepted all 1,024 frames of bufC1 without emitting Track C PCM yet; speed is still 1.5x.
        assertEquals(1.5f, sink3.playbackParameters.speed, 0.0001f)
        val framesAfterBufC1 = fake3.activeOutput.samples.size / 2
        assertEquals(16_000, framesAfterBufC1) // Exactly 8,000 frames of A + 8,000 frames of pad!

        // Now feed bufC2: scheduleTempo switches Sonic to 1.25x, draining bufC1 at 1.5x FIRST under pinned planC1,
        // then flushing to planC2 (1.25x, 150 BPM, ticks at 100ms, 600ms, 1100ms)!
        val bufC1DurUs = Util.sampleCountToDurationUs(1_024L, 48_000)
        feedRealSink(sink3, 48_000 * 4, offsetC + bufC1DurUs)
        feedRealSink(sink3, 48_000 * 4, offsetC + bufC1DurUs + 1_000_000L)
        assertEquals(1.25f, sink3.playbackParameters.speed, 0.0001f)

        // Inspect actual rendered stereo PCM click positions!
        val monoOut = ShortArray(fake3.activeOutput.samples.size / 2) { fake3.activeOutput.samples[2 * it] }
        val clicks = mutableListOf<Int>()
        var last = -2_400
        for (f in monoOut.indices) {
            if (monoOut[f] != 0.toShort() && f - last >= 2_400) {
                clicks += f
                last = f
            }
        }
        // Click 0 at frame ~0 (Track A beat 0).
        // Click 1 at frame 16,000 (Track C beat 0 from pinned planC1, rendered during bufC1's Sonic drain at 1.5x).
        // Beat 0 MUST fire ONLY ONCE (deferred planC2's shifted beat 0 at 100ms must NOT double-fire ~77ms later!).
        assertTrue("Expected Track A beat 0 near frame 0, got clicks=$clicks head=${monoOut.take(8)}", clicks.isNotEmpty() && clicks[0] <= 1)
        assertTrue("Expected pinned planC1 beat 0 at frame ~16000, got ${clicks.getOrNull(1)} in $clicks", clicks.size >= 4 && clicks[1] in 15_999..16_001)
        // Next click after frame 16,000 must be planC2 beat 1 at 600ms (~frame 38,900), NOT a duplicate beat 0 (~frame 19,700)!
        assertTrue("Duplicate beat 0 detected! Expected next click near planC2 beat 1 (~38900), got ${clicks[2]} in $clicks", clicks[2] > 35_000)
        // Subsequent clicks follow deferred planC2 (ticks at 600ms, 1100ms at 1.25x -> 19,200-frame spacing!).
        val c2Interval = clicks[3] - clicks[2]
        assertTrue("Expected 150 BPM (19,200-frame) spacing under planC2, got $c2Interval in $clicks", c2Interval in 19_190..19_210)
        // Verify ordinary unpin (no deferred edit) consumes suppression immediately so a later MATCH_90 -> MATCH_180 mode switch does not skip ticks.
        val chain4 = PaceBeatAudioProcessorChain()
        val metro4 = chain4.metronomeAudioProcessor
        val fake4 = FakeAudioOutputProvider()
        val sink4 = PaceBeatAudioSink(testContext(), TrackingAudioOutputProvider(fake4), chain4, false)
        val match90Ticks = List(12) { MetronomeTick(it * 250_000L, it % 2 == 0, it) }
        val match180Ticks = List(6) { MetronomeTick(it * 500_000L, true, it) }
        val planB90 = TrackAudioPlan(12, "B90", schedule(1f), match90Ticks, 180)
        val planB180 = TrackAudioPlan(12, "B90", schedule(1f), match180Ticks, 180)
        PlaybackBridge.detach(metro3)
        PlaybackBridge.attach(metro4)
        PlaybackBridge.setCurrentPlan(planA3, mix)
        PlaybackBridge.setNextPlan(planB90)
        sink4.configure(fmtB, 0, null)
        sink4.setOutputStreamOffsetUs(offsetA)
        sink4.flush()
        sink4.play()
        feedRealSink(sink4, 16_000 * 4, offsetA)
        sink4.setOutputStreamOffsetUs(offsetB)
        sink4.handleDiscontinuity()
        // Ordinary transition with no deferred edit, then play 1.2s of MATCH_90 (consuming tick indices 0..4).
        feedRealSink(sink4, 4_800 * 4, offsetB)
        feedRealSink(sink4, 52_800 * 4, offsetB + 100_000L)
        // Switch MATCH_90 -> MATCH_180 (halving tickIndex: next beat at 1.5s has tickIndex=3 <= lastConsumedTickIndex=4).
        PlaybackBridge.promoteNextToCurrent(12, planB180, mix)
        val beforeSwitchSamples = fake4.activeOutput.samples.size / 2
        feedRealSink(sink4, 48_000 * 4, offsetB + 1_200_000L)
        val afterSwitch = ShortArray(fake4.activeOutput.samples.size / 2 - beforeSwitchSamples) {
            fake4.activeOutput.samples[2 * (beforeSwitchSamples + it)]
        }
        val firstAfterSwitch = afterSwitch.indexOfFirst { it != 0.toShort() }
        assertTrue(
            "MATCH_90 -> MATCH_180 must not skip beat at 1.5s (~14,400 frames after 1.2s), got $firstAfterSwitch",
            firstAfterSwitch in 14_000..14_800
        )
        PlaybackBridge.detach(metro4)
    }

    @Test
    fun sinkPreservesClickTailAndNextScheduleUntilASeekRestoresCurrentSlot() {
        val next = TrackAudioPlan(2, "B", schedule(2f), listOf(MetronomeTick(750_000, true, 2)), 180)
        val sink = configuredSink(next)
        sink.setOutputStreamOffsetUs(1_000_000L)
        assertTrue(sink.handleBuffer(buffer(4), 1_000_000L, 1))
        val before = render(16_200)

        sink.setOutputStreamOffsetUs(2_000_000L)
        sink.handleDiscontinuity()
        assertEquals(1, discontinuities)
        assertTrue(sink.handleBuffer(buffer(4), 2_100_000L, 1))
        assertSame(next.schedule, PlaybackBridge.renderedTempo?.schedule)
        sink.setPlaybackParameters(PlaybackParameters.DEFAULT)
        assertEquals(2f, sink.playbackParameters.speed, 0f)
        val pad = drain()
        assertEquals(200, pad.size)
        pipeline.flush(StreamMetadata.DEFAULT)
        val after = render(40_000)
        assertCadence(before + pad + after, 1)

        sink.flush()
        sink.setOutputStreamOffsetUs(1_000_000L)
        assertTrue(sink.handleBuffer(buffer(4), 1_000_000L, 1))
        assertSame(current.schedule, PlaybackBridge.renderedTempo?.schedule)
        assertEquals(1f, sink.playbackParameters.speed, 0f)
        pipeline.flush(StreamMetadata.DEFAULT)
        assertArrayEquals(before.copyOf(100), render(100))
        PlaybackBridge.setCurrentPlan(null, mix)
        sink.setPlaybackParameters(PlaybackParameters(1.25f))
        assertEquals(1.25f, sink.playbackParameters.speed, 0f)
    }
}
