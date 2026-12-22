package com.pacebeat.app.audio

import android.content.Context
import android.content.ContextWrapper
import android.graphics.Bitmap
import android.util.SparseBooleanArray
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.FlagSet
import androidx.media3.common.Format
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.common.audio.AudioProcessingPipeline
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.util.BitmapLoader
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.audio.AudioSink
import com.google.common.collect.ImmutableList
import com.google.common.util.concurrent.SettableFuture
import com.pacebeat.app.data.local.artworkFile
import com.pacebeat.app.data.local.deleteArtworkIfOrphaned
import com.pacebeat.app.data.local.localTrackId
import com.pacebeat.app.domain.bpm.BpmMatcher
import com.pacebeat.app.domain.contract.BpmMatchCalculator
import com.pacebeat.app.domain.contract.LibraryStore
import com.pacebeat.app.domain.contract.SettingsStore
import com.pacebeat.app.domain.model.AccentPattern
import com.pacebeat.app.domain.model.AppSettings
import com.pacebeat.app.domain.model.DefaultSpeedStrategy.FAST_FIRST
import com.pacebeat.app.domain.model.MetronomeConfig
import com.pacebeat.app.domain.model.MetronomeSound
import com.pacebeat.app.domain.model.MetronomeTick
import com.pacebeat.app.domain.model.PlaybackUiState
import com.pacebeat.app.domain.model.RepeatMode
import com.pacebeat.app.domain.model.TempoSegment
import com.pacebeat.app.domain.model.Track
import com.pacebeat.app.domain.model.TrackSourceType
import java.lang.reflect.Proxy
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

@OptIn(UnstableApi::class)
class ArtworkUriTest {
    @get:Rule val folder = TemporaryFolder()

    @Test fun restoringReusesCoverAndOnlyOrphanedCoversAreDeleted() = runTest {
        val id = localTrackId(null)
        folder.newFolder("artwork")
        val cover = folder.newFile("artwork/$id.img")
        val restored = localTrackId(id)
        assertEquals(cover, artworkFile(folder.root, restored))
        deleteArtworkIfOrphaned(folder.root, restored) { true }
        assertTrue(cover.isFile)
        deleteArtworkIfOrphaned(folder.root, restored) { false }
        assertFalse(cover.exists())
    }

    @Test fun missingArtworkCancelsPendingCoverButSameArtworkDoesNot() {
        val delegate = Proxy.newProxyInstance(
            BitmapLoader::class.java.classLoader, arrayOf(BitmapLoader::class.java)
        ) { _, method, args ->
            check(method.name == "loadBitmapFromMetadata")
            val metadata = args!![0] as MediaMetadata
            if (metadata.artworkData == null) null else SettableFuture.create<Bitmap>()
        } as BitmapLoader
        val loader = InvalidatingBitmapLoader(delegate)
        val covered = MediaMetadata.Builder().setArtworkData(byteArrayOf(1), null).build()
        val first = checkNotNull(loader.loadBitmapFromMetadata(covered))
        val concurrent = checkNotNull(loader.loadBitmapFromMetadata(covered))
        assertFalse(first.isDone)
        assertFalse(concurrent.isDone)
        val empty = checkNotNull(loader.loadBitmapFromMetadata(MediaMetadata.EMPTY))
        assertTrue(empty.isDone)
        assertTrue(runCatching { empty.get() }.isFailure)
        assertTrue(first.isCancelled)
        assertTrue(concurrent.isCancelled)
        val reloaded = checkNotNull(loader.loadBitmapFromMetadata(covered))
        assertFalse(reloaded.isDone)
        // Even after a future completes before the switch, missing artwork returns a non-null done future so Media3 clears queued callbacks.
        (reloaded as SettableFuture<Bitmap>).set(null)
        val afterComplete = checkNotNull(loader.loadBitmapFromMetadata(MediaMetadata.EMPTY))
        assertTrue(afterComplete.isDone)
        assertTrue(runCatching { afterComplete.get() }.isFailure)
    }

    private val track = Track("id", "song", "artist", TrackSourceType.LOCAL, "song.mp3")

    @Test fun validThumbnailsBypassExtraction() {
        val file = folder.newFile("cover art.img")
        val uri = file.toPath().toUri().toString()
        val audio = folder.newFile("song.mp3")
        for (url in listOf("https://i.ytimg.com/vi/id/default.jpg", "content://albums/1", uri, file.path)) {
            val input = track.copy(thumbnailUrl = url, cachedFilePath = audio.path)
            val result = resolveArtworkUri(input, { it }, { it.toPath().toUri().toString() }) {
                error("Unexpected extraction")
            }
            assertEquals(if (url == file.path) uri else url, result)
        }
    }

    @Test fun evictedAndMissingCoversRequireReadableAudioForExtraction() {
        val audio = folder.newFile("song.mp3")
        val cover = folder.newFile("cover.img")
        val uri = cover.toPath().toUri().toString()
        assertTrue(cover.delete())
        fun resolve(input: Track) = resolveArtworkUri(input, { it }, { it.path }) { "embedded:${it.id}" }
        for (url in listOf(uri, cover.path, null, "  ")) {
            val input = track.copy(thumbnailUrl = url)
            assertEquals("embedded:id", resolve(input.copy(cachedFilePath = audio.path)))
            assertEquals(null, resolve(input))
        }
    }
}

@OptIn(UnstableApi::class)
class MetronomeAudioProcessorTest {
    private val config = MetronomeConfig(songVolume = 1f, metronomeVolume = 1f)

    private fun processor(
        settings: MetronomeConfig,
        channels: Int = 1,
        encoding: Int = C.ENCODING_PCM_16BIT
    ) = MetronomeAudioProcessor().apply {
        updateConfig(settings)
        configure(AudioProcessor.AudioFormat(48_000, channels, encoding))
        flush(AudioProcessor.StreamMetadata.DEFAULT)
    }

    private fun samples(
        processor: MetronomeAudioProcessor,
        frames: Int,
        channels: Int = 1,
        music: Short = 0
    ): ShortArray {
        val count = frames * channels
        val input = ByteBuffer.allocateDirect(count * 2).order(ByteOrder.nativeOrder())
        repeat(count) { input.putShort(music) }
        input.flip()
        processor.queueInput(input)
        assertFalse(input.hasRemaining())
        val output = processor.output
        assertEquals(count * 2, output.remaining())
        return ShortArray(count) { output.short }
    }

    @Test
    fun silentStereoStartsOnBothBeatFramesAcrossBuffers() {
        val p = processor(config.copy(ticks = listOf(
            MetronomeTick(500_000, true, 0), MetronomeTick(1_000_000, true, 1)
        )), channels = 2)
        val pcm = samples(p, 23_999, 2) + samples(p, 24_001, 2) + samples(p, 10, 2)
        assertTrue((0 until 24_000 * 2).all { pcm[it] == 0.toShort() })
        for (frame in listOf(24_000, 48_000)) {
            val start = (frame - 2..frame + 1).first { pcm[2 * it] != 0.toShort() }
            assertTrue(abs(start - frame) <= 1)
        }
        assertTrue((pcm.indices step 2).all { pcm[it] == pcm[it + 1] })
    }

    @Test
    fun speedScalesTickPositionButNotItsWaveform() {
        val outputs = listOf(1.5f to 19_200, 0.75f to 38_400).map { (speed, expected) ->
            val p = processor(config.copy(ticks = listOf(MetronomeTick(600_000, true, 0))))
            PaceBeatAudioProcessorChain(p).applyPlaybackParameters(PlaybackParameters(speed, speed))
            val pcm = samples(p, expected + 2_000)
            val start = pcm.indexOfFirst { it != 0.toShort() }
            assertTrue("speed=$speed start=$start", abs(start - expected) <= 1)
            pcm.copyOfRange(start, start + 1_800)
        }
        assertArrayEquals(outputs.first(), outputs.last())
    }

    @Test
    fun drainingSonicAt750msPreservesTheNextBeatAtFrame8000() {
        assertSpeedTransition(1f, 1.5f, drainBeat = 35_760, nextBeat = 8_000)
    }

    @Test
    fun returningToNormalSpeedDrainsSonicBeforeSwitchingToBypass() {
        assertSpeedTransition(1.5f, 1f, drainBeat = 23_840, nextBeat = 12_000)
    }

    @Test
    fun switchingBetweenActiveSonicSpeedsKeepsTheOldClockThroughDrain() {
        assertSpeedTransition(1.2f, 1.5f, drainBeat = 29_800, nextBeat = 8_000)
    }

    private fun assertSpeedTransition(from: Float, to: Float, drainBeat: Int, nextBeat: Int) {
        val chain = PaceBeatAudioProcessorChain(normalizeToStereo = false)
        // Place ticks inside the expected frames, away from the rounding edge of 1.2f.
        chain.metronomeAudioProcessor.updateConfig(config.copy(ticks = listOf(
            MetronomeTick(745_010, true, 0), MetronomeTick(1_000_010, true, 1)
        )))
        chain.applyPlaybackParameters(PlaybackParameters(from, 1f))
        val pipeline = AudioProcessingPipeline(ImmutableList.copyOf(chain.audioProcessors))
        pipeline.configure(AudioProcessor.AudioFormat(48_000, 1, C.ENCODING_PCM_16BIT))
        pipeline.flush(AudioProcessor.StreamMetadata.DEFAULT)
        chain.metronomeAudioProcessor.onAnchorMediaTimeUs(0)
        val input = ByteBuffer.allocateDirect(36_000 * 2).order(ByteOrder.nativeOrder())
        pipeline.queueInput(input)
        assertFalse(input.hasRemaining())
        val before = pipeline.output
        val rendered = ShortArray(before.remaining() / 2) { before.short }

        chain.applyPlaybackParameters(PlaybackParameters(to, 1f))
        pipeline.queueEndOfStream()
        val tail = pipeline.output
        val drained = ShortArray(tail.remaining() / 2) { tail.short }
        assertTrue(pipeline.isEnded)
        if (from != 1f) assertTrue(rendered.size <= drainBeat)
        assertEquals(drainBeat, (rendered + drained).indexOfFirst { it != 0.toShort() })

        pipeline.flush(AudioProcessor.StreamMetadata(0L))
        input.rewind()
        pipeline.queueInput(input)
        val after = pipeline.output
        assertEquals(0.toShort(), after.getShort((nextBeat - 1) * 2))
        assertTrue(after.getShort(nextBeat * 2) != 0.toShort())
    }

    private fun variableTrack(anchor: Double, vararg bpms: Double) = Track(
        "id", "track", "", TrackSourceType.LOCAL, "song.wav",
        detectedBpm = anchor, durationMs = bpms.size * 1_000L, isVariableTempo = true,
        tempoSegments = bpms.mapIndexed { i, bpm -> TempoSegment(i * 1_000L, (i + 1) * 1_000L, bpm) }
    )

    private fun renderDice(ticks: List<MetronomeTick>): List<ShortArray> {
        val chain = PaceBeatAudioProcessorChain(normalizeToStereo = false)
        chain.metronomeAudioProcessor.updateConfig(config.copy(ticks = ticks))
        val speeds = listOf(180f / 131, 180f / 183, 180f / 131)
        chain.applyPlaybackParameters(PlaybackParameters(speeds.first(), 1f))
        val pipeline = AudioProcessingPipeline(ImmutableList.copyOf(chain.audioProcessors))
        pipeline.configure(AudioProcessor.AudioFormat(48_000, 1, C.ENCODING_PCM_16BIT))
        fun output(): ShortArray {
            val buffer = pipeline.output
            return ShortArray(buffer.remaining() / 2) { buffer.short }
        }
        return speeds.indices.map { i ->
            pipeline.flush(AudioProcessor.StreamMetadata.DEFAULT)
            val input = ByteBuffer.allocateDirect(48_000 * 2).order(ByteOrder.nativeOrder())
            pipeline.queueInput(input)
            assertFalse(input.hasRemaining())
            val rendered = output()
            speeds.getOrNull(i + 1)?.let { chain.applyPlaybackParameters(PlaybackParameters(it, 1f)) }
            pipeline.queueEndOfStream()
            val drained = output()
            assertTrue(pipeline.isEnded)
            rendered + drained
        }
    }

    @Test
    fun repeatedSonicDrainsStartOnTheExactMediaFrameDespiteFractionalOutputLengths() {
        val rendered = renderDice(listOf(MetronomeTick(1_000_013, true, 0), MetronomeTick(2_000_023, true, 1)))
        assertEquals(0, rendered[1].indexOfFirst { it != 0.toShort() })
        assertEquals(0, rendered[2].indexOfFirst { it != 0.toShort() })
    }

    @Test
    fun diceTransitionsKeepTheRunnerCadenceThroughBothSonicDrains() {
        val plan = BpmMatcher().buildPlaybackPlan(
            variableTrack(131.0, 131.0, 91.5, 131.0), 180, FAST_FIRST, true
        )
        val pcm = renderDice(plan.ticks).reduce { a, b -> a + b }
        assertEquals(8, plan.ticks.size)
        for (i in 0 until 8) {
            val expected = i * 16_000
            val start = (maxOf(0, expected - 2)..expected + 2).first { pcm[it] != 0.toShort() }
            assertTrue("tick $i at frame $start", abs(start - expected) <= 1)
        }
    }

    @Test
    fun scheduleKeepsTheTrackOctaveAcrossTheTargetBpm() {
        val track = variableTrack(180.0, 179.0, 181.0)
        val schedule = TempoSchedule(BpmMatcher().buildPlaybackPlan(track, 180, FAST_FIRST, true).segments)
        assertEquals(180f / 179f, schedule.at(999).parameters.speed, 0f)
        assertEquals(180f / 181f, schedule.at(1_000).parameters.speed, 0f)
    }

    @Test
    fun variableTempoAppliesBeforeTheFirstBufferAtTheTrackRelativeBoundary() {
        val track = variableTrack(120.0, 120.0, 150.0)
        val schedule = TempoSchedule(BpmMatcher().buildPlaybackPlan(track, 180, FAST_FIRST, false).segments)
        val chain = PaceBeatAudioProcessorChain()
        val changes = mutableListOf<PlaybackParameters>()
        val atInput = mutableListOf<PlaybackParameters>()
        val delegate = Proxy.newProxyInstance(
            AudioSink::class.java.classLoader, arrayOf(AudioSink::class.java)
        ) { _, method, args ->
            when (method.name) {
                "getPlaybackParameters" -> changes.lastOrNull() ?: PlaybackParameters.DEFAULT
                "setPlaybackParameters" -> changes.add(args[0] as PlaybackParameters)
                "setOutputStreamOffsetUs" -> Unit
                "handleBuffer" -> {
                    atInput.add(changes.lastOrNull() ?: PlaybackParameters.DEFAULT)
                    true
                }
                else -> error(method.name)
            }
        } as AudioSink
        val sink = PaceBeatAudioSink(delegate, chain)
        val offset = 10_000_000L
        sink.setOutputStreamOffsetUs(offset)
        PlaybackBridge.setTempoSchedule(schedule)
        try {
            val input = ByteBuffer.allocateDirect(2).order(ByteOrder.nativeOrder())
            for (time in listOf(999_999L, 1_000_000L, 1_000_001L)) {
                sink.handleBuffer(input, offset + time, 1)
            }
            val first = PlaybackParameters(1.5f, 1.5f)
            val second = PlaybackParameters(1.2f, 1.2f)
            assertEquals(listOf(first, second, second), atInput)
            assertEquals(listOf(first, second), changes)
            assertEquals(150.0, PlaybackBridge.renderedTempo!!.bpm, 0.0)

            val edited = PlaybackUiState(positionMs = 999, songVolume = 0.5f).atPlaybackHead(schedule)
            assertEquals(120.0, edited.activeSegmentBpm!!, 0.0)
            assertEquals(1.5f, edited.currentSpeed, 0f)
            assertEquals(1.5f, edited.currentPitch, 0f)
            val crossed = edited.copy(positionMs = 1_000).atPlaybackHead(schedule)
            assertEquals(150.0, crossed.activeSegmentBpm!!, 0.0)
            assertEquals(1.2f, crossed.currentSpeed, 0f)
            assertEquals(1.2f, crossed.currentPitch, 0f)

            val fixed = track.copy(disableVariableTempo = true)
            PlaybackBridge.setTempoSchedule(TempoSchedule(
                BpmMatcher().buildPlaybackPlan(fixed, 180, FAST_FIRST, false).segments
            ))
            sink.handleBuffer(input, offset + 1_100_000, 1)
            assertEquals(first, atInput.last())
            PlaybackBridge.setTempoSchedule(schedule)
            sink.handleBuffer(input, offset + 1_200_000, 1)
            assertEquals(second, atInput.last())
        } finally {
            PlaybackBridge.setTempoSchedule(null)
        }
    }

    @Test
    fun sinkSplitsAtBoundaryFrameAndRetriesEachPartialWriteWithItsOwnTimestamp() {
        val track = variableTrack(120.0, 120.0, 150.0)
        val schedule = TempoSchedule(BpmMatcher().buildPlaybackPlan(track, 180, FAST_FIRST, true).segments)
        val offset = 10_000_000L
        val input = ByteBuffer.allocateDirect(200).order(ByteOrder.nativeOrder())
        input.position(8)
        val writes = mutableListOf<Triple<Long, Int, Float>>()
        var parameters = PlaybackParameters.DEFAULT
        val delegate = Proxy.newProxyInstance(
            AudioSink::class.java.classLoader, arrayOf(AudioSink::class.java)
        ) { _, method, args ->
            when (method.name) {
                "configure", "setOutputStreamOffsetUs" -> Unit
                "getPlaybackParameters" -> parameters
                "setPlaybackParameters" -> { parameters = args[0] as PlaybackParameters }
                "handleBuffer" -> {
                    val buffer = args[0] as ByteBuffer
                    assertTrue(input === buffer)
                    writes.add(Triple(args[1] as Long - offset, buffer.remaining(), parameters.speed))
                    buffer.position(buffer.position() + minOf(64, buffer.remaining()))
                    !buffer.hasRemaining()
                }
                else -> error(method.name)
            }
        } as AudioSink
        val sink = PaceBeatAudioSink(delegate, PaceBeatAudioProcessorChain())
        sink.configure(Format.Builder().setSampleMimeType(MimeTypes.AUDIO_RAW)
            .setSampleRate(48_000).setChannelCount(2).setPcmEncoding(C.ENCODING_PCM_16BIT).build(), 0, null)
        sink.setOutputStreamOffsetUs(offset)
        PlaybackBridge.setTempoSchedule(schedule)
        try {
            assertFalse(sink.handleBuffer(input, offset + 999_500, 1))
            assertEquals(72, input.position())
            assertEquals(200, input.limit())
            assertFalse(sink.handleBuffer(input, offset + 999_500, 1))
            assertEquals(168, input.position())
            assertEquals(200, input.limit())
            assertTrue(sink.handleBuffer(input, offset + 999_500, 1))
            assertFalse(input.hasRemaining())
            assertEquals(listOf(
                Triple(999_500L, 96, 1.5f), Triple(999_500L, 32, 1.5f),
                Triple(1_000_000L, 96, 1.2f), Triple(1_000_000L, 32, 1.2f)
            ), writes)
        } finally {
            PlaybackBridge.setTempoSchedule(null)
        }
    }

    @Test
    fun match90SubdivisionIsQuieterAndLowerPitchedThanPrimary() {
        val p = processor(config.copy(ticks = listOf(
            MetronomeTick(0, true, 0), MetronomeTick(333_334, false, 1)
        )))
        val pcm = samples(p, 18_000)
        val primary = pcm.copyOfRange(0, 2_000)
        val secondary = pcm.copyOfRange(16_000, 18_000)
        assertTrue(secondary.max() > 0)
        assertTrue(primary.max() > secondary.max())
        assertTrue(primary.indexOfFirst { it < 0 } < secondary.indexOfFirst { it < 0 })
    }

    @Test
    fun pcm16GainsMixIndependentlyAndSaturateBothSigns() {
        val grid = config.copy(ticks = listOf(MetronomeTick(0, true, 0)))
        val click = samples(processor(grid), 100)
        val scaled = samples(processor(grid.copy(songVolume = 0.25f, metronomeVolume = 0.5f)), 100, music = 8_000)
        for (i in scaled.indices) {
            assertEquals(2_000f + 0.5f * click[i], scaled[i].toFloat(), 1f)
        }
        assertEquals(Short.MAX_VALUE, samples(processor(grid), 100, music = 32_000).max())
        assertEquals(Short.MIN_VALUE, samples(processor(grid), 100, music = -32_000).min())
    }

    @Test
    fun floatChannelsKeepMusicGainAndResumeAtCurrentGridWithoutReconfiguring() {
        val grid = config.copy(songVolume = 0.5f, ticks = listOf(
            MetronomeTick(0, true, 0), MetronomeTick(10_000, true, 1)
        ))
        val p = processor(grid.copy(enabled = false), channels = 3, encoding = C.ENCODING_PCM_FLOAT)
        assertTrue(p.isActive)
        fun render(frames: Int): ByteBuffer {
            val input = ByteBuffer.allocateDirect(frames * 12).order(ByteOrder.nativeOrder())
            repeat(frames) { input.putFloat(-1f).putFloat(0f).putFloat(1f) }
            input.flip()
            p.queueInput(input)
            return p.output
        }
        val music = render(480)
        repeat(480) {
            assertEquals(-0.5f, music.float, 0f)
            assertEquals(0f, music.float, 0f)
            assertEquals(0.5f, music.float, 0f)
        }
        p.updateConfig(grid.copy(accentPattern = AccentPattern.UNIFORM_180))
        val mixed = render(200)
        var clipped = false
        repeat(200) {
            val left = mixed.float
            val click = mixed.float
            val right = mixed.float
            assertEquals((click - 0.5f).coerceAtLeast(-1f), left, 0.00001f)
            assertEquals((click + 0.5f).coerceAtMost(1f), right, 0.00001f)
            clipped = clipped || right == 1f
        }
        assertTrue(clipped)
    }

    @Test
    fun liveHalfBeatAndOffsetChangesUseThePlayingMediaClock() {
        val track = Track(
            "id", "song", "", TrackSourceType.LOCAL, "song.wav", durationMs = 1_500,
            detectedBpm = 120.0, beatsMs = listOf(0, 500, 1_000)
        )
        fun grid(track: Track) = config.copy(ticks = BpmMatcher().buildPlaybackPlan(
            track, 180, FAST_FIRST, true
        ).ticks)
        val p = processor(grid(track))
        p.setSpeed(1.5f)
        samples(p, 12_000)
        val shifted = track.copy(halfBeatShift = true)
        p.updateConfig(grid(shifted))
        assertEquals(12_000, samples(p, 14_400).indexOfFirst { it != 0.toShort() })
        p.updateConfig(grid(shifted.copy(beatOffsetMs = -50)))
        assertEquals(12_000, samples(p, 12_100).indexOfFirst { it != 0.toShort() })
    }

    @Test
    fun forwardAndBackwardSeekClearVoicesAndRepositionTheCursor() {
        val p = processor(config.copy(ticks = listOf(
            MetronomeTick(0, true, 0), MetronomeTick(1_000_000, true, 1)
        )))
        val first = samples(p, 10)
        p.onAnchorMediaTimeUs(900_000)
        p.flush(AudioProcessor.StreamMetadata.DEFAULT)
        assertEquals(4_800, samples(p, 5_000).indexOfFirst { it != 0.toShort() })
        p.onAnchorMediaTimeUs(0)
        assertArrayEquals(first, samples(p, 10))
        p.onSeekFlush()
        p.flush(AudioProcessor.StreamMetadata(750_000))
        assertEquals(12_000, samples(p, 12_100).indexOfFirst { it != 0.toShort() })
    }

    @Test
    fun overlappingClicksBothContributeToTheSameFrame() {
        val tick = MetronomeTick(0, true, 0)
        val grid = config.copy(metronomeVolume = 0.25f, ticks = listOf(tick))
        val single = samples(processor(grid), 100)
        val pair = samples(processor(grid.copy(ticks = listOf(tick, tick))), 100)
        for (i in pair.indices) assertEquals(2f * single[i], pair[i].toFloat(), 1f)
    }

    @Test
    fun everySoundAndAccentIsFiniteBoundedAndAudibleAtBothRates() {
        for (sound in MetronomeSound.entries) {
            for (rate in listOf(44_100, 48_000)) {
                for (accent in MetronomeClickGenerator.Accent.entries) {
                    val wave = MetronomeClickGenerator.generate(sound, rate, accent)
                    assertTrue(wave.isNotEmpty() && wave.all { it in -1f..1f })
                    assertTrue(wave.maxOf { abs(it) } > 0f)
                    assertEquals(wave.size * 2, MetronomeClickGenerator.toPcm16(wave).size)
                }
            }
        }
    }

    @Test
    fun uniformMatch90UsesTheSameClickForBeatAndSubdivision() {
        val p = processor(config.copy(accentPattern = AccentPattern.UNIFORM_180, ticks = listOf(
            MetronomeTick(0, true, 0), MetronomeTick(100_000, false, 1)
        )))
        val primary = samples(p, 4_800)
        val secondary = samples(p, 4_800)
        assertTrue(primary.max() > 0)
        assertArrayEquals(primary, secondary)
    }

    @Test
    fun trimmedFirstBeatKeepsTheOriginalMusicalDownbeats() {
        val ticks = List(4) { MetronomeTick(it * 100_000L, true, it + 1) }
        fun peaks(pattern: AccentPattern): List<Short> {
            val p = processor(config.copy(accentPattern = pattern, ticks = ticks))
            return List(4) { samples(p, 4_800).max() }
        }
        val normal = peaks(AccentPattern.UNIFORM_180).first()
        val two = peaks(AccentPattern.TWO_BEAT_LR)
        val four = peaks(AccentPattern.FOUR_BEAT_ACCENT)
        val strong = four.last()
        assertTrue(strong > normal)
        assertEquals(listOf(normal, strong, normal, strong), two)
        assertEquals(listOf(normal, normal, normal, strong), four)
    }

    @Test
    fun accentPatternsProduceUniformAlternatingAndDownbeatPeaks() {
        val grid = config.copy(ticks = List(4) { MetronomeTick(it * 100_000L, true, it) })
        for (pattern in AccentPattern.entries) {
            val pcm = samples(processor(grid.copy(accentPattern = pattern)), 19_200)
            val peaks = List(4) { i -> pcm.copyOfRange(i * 4_800, (i + 1) * 4_800).max() }
            assertTrue(peaks.all { it > 0 })
            when (pattern) {
                AccentPattern.UNIFORM_180 -> assertTrue(peaks.all { it == peaks[0] })
                AccentPattern.TWO_BEAT_LR -> {
                    assertTrue(peaks[0] > peaks[1])
                    assertEquals(peaks.take(2), peaks.drop(2))
                }
                AccentPattern.FOUR_BEAT_ACCENT -> {
                    assertTrue(peaks[0] > peaks[1])
                    assertTrue(peaks.drop(1).all { it == peaks[1] })
                }
            }
        }
    }
}

@OptIn(UnstableApi::class)
@kotlin.OptIn(ExperimentalCoroutinesApi::class)
class PlaybackQueueTest {
    private inline fun <reified T> unused(): T = Proxy.newProxyInstance(
        T::class.java.classLoader, arrayOf(T::class.java)
    ) { _, method, _ -> error("Unexpected call to ${method.name}") } as T

    private class QueuePlayer(unused: Player) : Player by unused {
        val calls = mutableListOf<String>()
        private lateinit var listener: Player.Listener
        private var item: MediaItem? = null
        private var state = Player.STATE_IDLE
        private var ready = false
        private var parameters = PlaybackParameters.DEFAULT

        override fun addListener(listener: Player.Listener) { this.listener = listener }
        override fun getCurrentMediaItem() = item
        override fun getCurrentPosition() = 0L
        override fun getDuration() = 60_000L
        override fun getPlaybackState() = state
        override fun getPlayWhenReady() = ready
        override fun isPlaying() = ready && state == Player.STATE_READY
        override fun getPlaybackParameters() = parameters
        override fun setPlaybackParameters(playbackParameters: PlaybackParameters) { parameters = playbackParameters }
        override fun release() = Unit

        override fun setMediaItems(mediaItems: List<MediaItem>, startIndex: Int, startPositionMs: Long) {
            item = mediaItems.single()
            calls += "setMediaItems ${item?.mediaId} $startIndex $startPositionMs"
        }

        override fun setPlayWhenReady(playWhenReady: Boolean) {
            ready = playWhenReady
            calls += "playWhenReady $playWhenReady"
        }

        override fun prepare() {
            state = Player.STATE_READY
            calls += "prepare"
        }

        override fun pause() {
            ready = false
            calls += "pause"
        }

        override fun stop() { calls += "stop" }
        override fun clearMediaItems() { calls += "clearMediaItems" }
        override fun seekToDefaultPosition() { calls += "seekToDefaultPosition" }
        override fun seekToDefaultPosition(mediaItemIndex: Int) { calls += "seekToDefaultPosition $mediaItemIndex" }
        override fun seekTo(positionMs: Long) { calls += "seekTo $positionMs" }
        override fun seekTo(mediaItemIndex: Int, positionMs: Long) { calls += "seekTo $mediaItemIndex $positionMs" }
        override fun play() { calls += "play" }

        fun end() {
            state = Player.STATE_ENDED
            // The mock Android jar's SparseBooleanArray never retains flags.
            val flags = FlagSet::class.java.getDeclaredConstructor(SparseBooleanArray::class.java)
                .apply { isAccessible = true }
                .newInstance(object : SparseBooleanArray() {
                    override fun get(key: Int) = key == Player.EVENT_PLAYBACK_STATE_CHANGED
                })
            listener.onEvents(this, Player.Events(flags))
        }
    }

    private fun withQueue(
        ids: List<String> = listOf("A", "B"),
        start: Int = 0,
        mode: RepeatMode = RepeatMode.OFF,
        prepareTrack: suspend (Track) -> Result<Track> = { Result.success(it) },
        check: TestScope.(PlaybackManager, QueuePlayer, MutableStateFlow<List<Track>>) -> Unit
    ) = runTest {
        val tracks = MutableStateFlow(ids.map {
            Track(it, it, "", TrackSourceType.LOCAL, it, durationMs = 60_000L, detectedBpm = 120.0)
        })
        val library = object : LibraryStore by unused<LibraryStore>() {
            override val allTracks = tracks
            override suspend fun getTrackById(trackId: String) = tracks.value.firstOrNull { it.id == trackId }
            override suspend fun ensureTrackReady(trackId: String) =
                prepareTrack(checkNotNull(getTrackById(trackId)))
        }
        val settings = object : SettingsStore by unused<SettingsStore>() {
            override val settings = flowOf(AppSettings())
        }
        val context = object : ContextWrapper(null) {
            override fun getApplicationContext(): Context = this
        }
        val player = QueuePlayer(unused())
        val dispatcher = StandardTestDispatcher(testScheduler)
        Dispatchers.setMain(dispatcher)
        try {
            val manager = PlaybackManager(
                context, settings, library, BpmMatcher(), backgroundScope, player,
                useWakeLock = false, artworkDispatcher = dispatcher
            )
            repeat(mode.ordinal) { manager.cycleRepeatMode() }
            manager.playTracks(tracks.value, start)
            runCurrent()
            assertEquals(mode, manager.state.value.repeatMode)
            assertEquals(null, manager.state.value.errorMessage)
            assertEquals(listOf("setMediaItems ${ids[start]} 0 0", "playWhenReady true", "prepare"), player.calls)
            player.calls.clear()
            check(manager, player, tracks)
            assertEquals(null, manager.state.value.errorMessage)
        } finally {
            backgroundScope.cancel()
            runCurrent()
            Dispatchers.resetMain()
        }
    }

    @Test
    fun endedAdvancesWithoutPausingOrEmptyingTimeline() = withQueue { manager, player, _ ->
        player.end()
        runCurrent()
        assertEquals(1, manager.state.value.currentIndex)
        assertEquals(listOf("setMediaItems B 0 0", "playWhenReady true", "prepare"), player.calls)
    }

    @Test
    fun repeatAllWrapsAfterLastTrack() = withQueue(start = 1, mode = RepeatMode.ALL) { manager, player, _ ->
        player.end()
        runCurrent()
        assertEquals(0, manager.state.value.currentIndex)
        assertEquals(listOf("setMediaItems A 0 0", "playWhenReady true", "prepare"), player.calls)
    }

    @Test
    fun repeatAllRestartsSingleTrack() = withQueue(listOf("A"), mode = RepeatMode.ALL) { manager, player, _ ->
        player.end()
        runCurrent()
        assertEquals(0, manager.state.value.currentIndex)
        assertEquals(listOf("setMediaItems A 0 0", "playWhenReady true", "prepare"), player.calls)
    }

    @Test
    fun repeatOneSeeksAndPlaysInPlace() = withQueue(mode = RepeatMode.ONE) { manager, player, _ ->
        player.end()
        runCurrent()
        assertEquals(0, manager.state.value.currentIndex)
        assertEquals(listOf("seekTo 0", "play"), player.calls)
    }

    @Test
    fun manualSkipPausesOutgoingTrackWithoutClearingIt() = withQueue { manager, player, _ ->
        assertTrue(player.isPlaying)
        manager.skipNext()
        runCurrent()
        assertEquals(listOf("pause", "setMediaItems B 0 0", "playWhenReady true", "prepare"), player.calls)
    }

    @Test
    fun externalPlayWaitsForPendingSkipAndRetriesAfterCancellation() {
        var attempts = 0
        withQueue(prepareTrack = { track ->
            if (track.id == "B" && ++attempts == 1) awaitCancellation()
            Result.success(track)
        }) { manager, player, _ ->
            val external = PaceBeatPlaybackService.QueuePlayer(player)
            manager.skipNext()
            runCurrent()
            assertEquals("B", manager.state.value.currentTrack?.id)
            assertEquals("A", player.currentMediaItem?.mediaId)
            external.play()
            runCurrent()
            assertTrue(manager.state.value.isBuffering)
            assertEquals(1, attempts)
            assertEquals(listOf("pause"), player.calls)

            manager.togglePlayPause()
            runCurrent()
            assertFalse(manager.state.value.isBuffering)
            external.play()
            runCurrent()
            assertEquals(listOf("pause", "setMediaItems B 0 0", "playWhenReady true", "prepare"), player.calls)
            player.calls.clear()
            external.play()
            assertEquals(listOf("play"), player.calls)
        }
    }

    @Test
    fun externalPlayWhenReadyRetriesFailedSkipInsteadOfResumingPreviousItem() {
        var attempts = 0
        withQueue(prepareTrack = { track ->
            if (track.id == "B" && ++attempts == 1) Result.failure(IllegalStateException("unavailable"))
            else Result.success(track)
        }) { manager, player, _ ->
            val external = PaceBeatPlaybackService.QueuePlayer(player)
            manager.skipNext()
            runCurrent()
            assertEquals("unavailable", manager.state.value.errorMessage)
            assertEquals("B", manager.state.value.currentTrack?.id)
            assertEquals("A", player.currentMediaItem?.mediaId)
            external.playWhenReady = true
            runCurrent()
            assertEquals(listOf("pause", "setMediaItems B 0 0", "playWhenReady true", "prepare"), player.calls)
            player.calls.clear()
            external.playWhenReady = true
            assertEquals(listOf("playWhenReady true"), player.calls)
        }
    }

    @Test
    fun externalPlayButtonSequenceDuringAutoAdvanceBufferingDoesNotRestartEndedTrack() {
        var releaseNext: kotlinx.coroutines.CompletableDeferred<Track>? = null
        withQueue(prepareTrack = { track ->
            if (track.id == "B") {
                val gate = kotlinx.coroutines.CompletableDeferred<Track>()
                releaseNext = gate
                Result.success(gate.await())
            } else Result.success(track)
        }) { manager, player, _ ->
            val external = PaceBeatPlaybackService.QueuePlayer(player)
            player.end()
            runCurrent()
            assertEquals("B", manager.state.value.currentTrack?.id)
            assertEquals("A", player.currentMediaItem?.mediaId)
            assertEquals(Player.STATE_ENDED, player.playbackState)
            assertTrue(player.playWhenReady)
            assertTrue(manager.state.value.isBuffering)

            // Mirrors Media3 Util.handlePlayButtonAction() when underlying player is STATE_ENDED.
            external.seekToDefaultPosition()
            external.seekToDefaultPosition(0)
            external.seekTo(1_000L)
            external.seekTo(0, 1_000L)
            external.prepare()
            external.play()
            runCurrent()
            assertEquals(emptyList<String>(), player.calls)

            val trackB = manager.state.value.currentTrack!!
            releaseNext!!.complete(trackB)
            runCurrent()
            assertEquals(listOf("setMediaItems B 0 0", "playWhenReady true", "prepare"), player.calls)
            player.calls.clear()

            external.seekToDefaultPosition()
            external.seekTo(500L)
            external.play()
            assertEquals(listOf("seekToDefaultPosition", "seekTo 500", "play"), player.calls)
        }
    }

    @Test
    fun emptyQueueStopsAndClearsPlayer() = withQueue { manager, player, tracks ->
        tracks.value = emptyList()
        runCurrent()
        assertTrue(manager.state.value.queue.isEmpty())
        assertEquals(listOf("stop", "clearMediaItems"), player.calls)
    }

    @Test
    fun deletedEntriesAreSkippedBeforeAndAfterTheLibraryEmission() = runTest {
        val queue = listOf("A", "B", "C", "D", "E").map {
            Track(it, it, "", TrackSourceType.LOCAL, it)
        }
        val tracks = MutableStateFlow(queue)
        val attempts = mutableListOf<String>()
        val library = object : LibraryStore by unused<LibraryStore>() {
            override val allTracks = tracks
            override suspend fun getTrackById(trackId: String) =
                tracks.value.firstOrNull { it.id == trackId && it.id != "C" }

            override suspend fun ensureTrackReady(trackId: String): Result<Track> {
                attempts.add(trackId)
                if (getTrackById(trackId) == null) return Result.failure(IllegalStateException("deleted"))
                awaitCancellation()
            }
        }
        val settings = object : SettingsStore by unused<SettingsStore>() {
            override val settings = flowOf(AppSettings())
        }
        val context = object : ContextWrapper(null) {
            override fun getApplicationContext(): Context = this
        }
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        try {
            val manager = PlaybackManager(context, settings, library, unused<BpmMatchCalculator>(), backgroundScope)
            manager.playTracks(queue, 0)
            runCurrent()
            val updated = queue.first().copy(beatOffsetMs = 10)
            tracks.value = listOf(updated) + queue.drop(2)
            runCurrent()
            assertEquals(tracks.value, manager.state.value.queue)
            assertEquals(updated, manager.state.value.currentTrack)
            manager.skipNext()
            runCurrent()
            assertEquals(listOf("A", "C", "D"), attempts)
            assertEquals("D", manager.state.value.currentTrack?.id)
            assertEquals(1, manager.state.value.currentIndex)
            tracks.value = listOf(updated, queue.last())
            runCurrent()
            assertEquals("E", manager.state.value.currentTrack?.id)
            tracks.value = emptyList()
            runCurrent()
            assertTrue(manager.state.value.queue.isEmpty())
            assertEquals(-1, manager.state.value.currentIndex)
            assertFalse(manager.state.value.isBuffering)
            assertEquals(null, manager.state.value.errorMessage)
        } finally {
            backgroundScope.cancel()
            runCurrent()
            Dispatchers.resetMain()
        }
    }

    @Test
    fun deletingFinalActiveTrackStopsWhenRepeatOffAndWrapsWhenRepeatAll() = runTest {
        val queue = listOf("A", "B").map { Track(it, it, "", TrackSourceType.LOCAL, it) }
        val tracks = MutableStateFlow(queue)
        val library = object : LibraryStore by unused<LibraryStore>() {
            override val allTracks = tracks
            override suspend fun getTrackById(trackId: String) = tracks.value.firstOrNull { it.id == trackId }
            override suspend fun ensureTrackReady(trackId: String): Result<Track> = awaitCancellation()
        }
        val settings = object : SettingsStore by unused<SettingsStore>() {
            override val settings = flowOf(AppSettings())
        }
        val context = object : ContextWrapper(null) {
            override fun getApplicationContext(): Context = this
        }
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        try {
            val manager = PlaybackManager(context, settings, library, unused<BpmMatchCalculator>(), backgroundScope)
            manager.playTracks(queue, 1)
            runCurrent()
            assertEquals("B", manager.state.value.currentTrack?.id)

            // Repeat OFF: deleting final active track B stops cleanly without wrapping to A.
            tracks.value = listOf(queue.first())
            runCurrent()
            assertEquals(null, manager.state.value.currentTrack)
            assertEquals(-1, manager.state.value.currentIndex)
            assertFalse(manager.state.value.isBuffering)

            // Subsequent mutations of surviving track A must keep reconciling without throwing.
            val analyzedA = queue.first().copy(detectedBpm = 120.0)
            val adjustedA = analyzedA.copy(beatOffsetMs = 25)
            tracks.value = listOf(analyzedA)
            runCurrent()
            assertEquals(listOf(analyzedA), manager.state.value.queue)
            assertEquals(-1, manager.state.value.currentIndex)
            assertEquals(null, manager.state.value.currentTrack)
            assertEquals(null, manager.state.value.errorMessage)
            tracks.value = listOf(adjustedA)
            runCurrent()
            assertEquals(listOf(adjustedA), manager.state.value.queue)
            assertEquals(-1, manager.state.value.currentIndex)
            assertEquals(null, manager.state.value.errorMessage)

            // Repeat ALL: deleting final active track B wraps to A.
            tracks.value = queue
            manager.cycleRepeatMode()
            manager.playTracks(queue, 1)
            runCurrent()
            assertEquals("B", manager.state.value.currentTrack?.id)
            tracks.value = listOf(queue.first())
            runCurrent()
            assertEquals("A", manager.state.value.currentTrack?.id)
            assertEquals(0, manager.state.value.currentIndex)
        } finally {
            backgroundScope.cancel()
            runCurrent()
            Dispatchers.resetMain()
        }
    }
}
