package com.pacebeat.app.audio

import android.content.Context
import android.content.ContextWrapper
import android.util.SparseBooleanArray
import androidx.annotation.OptIn
import androidx.media3.common.FlagSet
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import com.pacebeat.app.domain.bpm.BpmMatcher
import com.pacebeat.app.domain.contract.LibraryStore
import com.pacebeat.app.domain.contract.SettingsStore
import com.pacebeat.app.domain.model.AnalysisStatus
import com.pacebeat.app.domain.model.AppSettings
import com.pacebeat.app.domain.model.RepeatMode
import com.pacebeat.app.domain.model.TempoSegment
import com.pacebeat.app.domain.model.Track
import com.pacebeat.app.domain.model.TrackSourceType
import java.io.IOException
import java.lang.reflect.Proxy
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(UnstableApi::class)
@kotlin.OptIn(ExperimentalCoroutinesApi::class)
class GaplessPlaybackManagerTest {
    private inline fun <reified T> unused(): T = Proxy.newProxyInstance(
        T::class.java.classLoader, arrayOf(T::class.java)
    ) { _, method, _ -> error("Unexpected call to ${method.name}") } as T

    private class FakePlaylistPlayer(unused: Player) : Player by unused {
        val items = mutableListOf<MediaItem>()
        val calls = mutableListOf<String>()
        var position = 0L
        var length = 60_000L
        private var index = 0
        private var state = Player.STATE_IDLE
        private var ready = false
        private var parameters = PlaybackParameters.DEFAULT
        private lateinit var listener: Player.Listener

        override fun addListener(listener: Player.Listener) { this.listener = listener }
        override fun getCurrentMediaItem() = items.getOrNull(index)
        override fun getCurrentMediaItemIndex() = index
        override fun getMediaItemCount() = items.size
        override fun getCurrentPosition() = position
        override fun getDuration() = length
        override fun getPlaybackState() = state
        override fun getPlayWhenReady() = ready
        override fun setPlayWhenReady(playWhenReady: Boolean) { ready = playWhenReady }
        override fun isPlaying() = ready && state == Player.STATE_READY
        override fun getPlaybackParameters() = parameters
        override fun setPlaybackParameters(playbackParameters: PlaybackParameters) { parameters = playbackParameters }
        override fun release() = Unit

        override fun setMediaItems(mediaItems: List<MediaItem>, startIndex: Int, startPositionMs: Long) {
            items.clear()
            items.addAll(mediaItems)
            index = startIndex
            position = startPositionMs
            calls += "set ${mediaItems.single().mediaId}"
        }

        override fun addMediaItem(mediaItem: MediaItem) {
            val plan = checkNotNull(PlaybackBridge.peekNextPlan())
            assertEquals(plan.slotId, mediaItem.mediaMetadata.trackNumber)
            assertEquals(plan.trackId, mediaItem.mediaId)
            items.add(mediaItem)
            calls += "add ${mediaItem.mediaId}"
        }

        override fun removeMediaItem(mediaItemIndex: Int) {
            items.removeAt(mediaItemIndex)
            if (mediaItemIndex < index) index--
            calls += "remove $mediaItemIndex"
        }

        override fun prepare() {
            state = Player.STATE_READY
            calls += "prepare"
            emit(Player.EVENT_PLAYBACK_STATE_CHANGED)
        }

        override fun pause() {
            ready = false
            calls += "pause"
        }

        override fun seekTo(positionMs: Long) {
            position = positionMs
            calls += "seek $index $positionMs"
        }

        fun autoTransitionToNext(notifyListener: Boolean = true) {
            check(items.size == 2 && index == 0)
            index = 1
            position = 0L
            if (notifyListener) emit(Player.EVENT_MEDIA_ITEM_TRANSITION, Player.EVENT_POSITION_DISCONTINUITY)
        }

        fun end() {
            state = Player.STATE_ENDED
            position = length
            emit(Player.EVENT_PLAYBACK_STATE_CHANGED)
        }

        private fun flags(vararg keys: Int): FlagSet =
            FlagSet::class.java.getDeclaredConstructor(SparseBooleanArray::class.java)
                .apply { isAccessible = true }
                .newInstance(object : SparseBooleanArray() {
                    override fun get(key: Int) = key in keys
                    override fun size() = keys.size
                    override fun keyAt(index: Int) = keys[index]
                })

        override fun getAvailableCommands(): Player.Commands =
            Player.Commands::class.java.getDeclaredConstructor(FlagSet::class.java)
                .apply { isAccessible = true }
                .newInstance(flags(Player.COMMAND_SET_REPEAT_MODE, Player.COMMAND_SET_SHUFFLE_MODE))

        fun emit(vararg events: Int) {
            listener.onEvents(this, Player.Events(flags(*events)))
        }
    }

    private class Fixture(
        val scope: TestScope,
        val manager: PlaybackManager,
        val player: FakePlaylistPlayer,
        val tracks: MutableStateFlow<List<Track>>,
        val settings: MutableStateFlow<AppSettings>
    ) {
        val ui get() = manager.state.value
        val next get() = checkNotNull(PlaybackBridge.peekNextPlan())
        val currentSlot get() = checkNotNull(player.currentMediaItem?.mediaMetadata?.trackNumber)

        fun seek(position: Long = 55_000L) {
            manager.seekTo(position)
            scope.runCurrent()
        }
    }

    private fun withQueue(
        ids: List<String> = listOf("A", "B"),
        start: Int = 0,
        mode: RepeatMode = RepeatMode.OFF,
        prepareTrack: suspend MutableStateFlow<List<Track>>.(Track) -> Result<Track> = { Result.success(it) },
        verify: Fixture.() -> Unit
    ) = runTest {
        val tracks = MutableStateFlow(ids.map {
            Track(it, it, "", TrackSourceType.LOCAL, it, durationMs = 60_000L, detectedBpm = if (it == "A") 120.0 else 150.0)
        })
        val library = object : LibraryStore by unused<LibraryStore>() {
            override val allTracks = tracks
            override suspend fun getTrackById(trackId: String) = tracks.value.firstOrNull { it.id == trackId }
            override suspend fun ensureTrackReady(trackId: String) = tracks.prepareTrack(checkNotNull(getTrackById(trackId)))
            override suspend fun updateTrackBeatAdjustment(trackId: String, beatOffsetMs: Int, halfBeatShift: Boolean) {
                tracks.value = tracks.value.map {
                    if (it.id == trackId) it.copy(beatOffsetMs = beatOffsetMs, halfBeatShift = halfBeatShift) else it
                }
            }
        }
        val values = MutableStateFlow(AppSettings())
        val store = object : SettingsStore by unused<SettingsStore>() {
            override val settings = values
        }
        val context = object : ContextWrapper(null) {
            override fun getApplicationContext(): Context = this
        }
        val player = FakePlaylistPlayer(unused())
        val dispatcher = StandardTestDispatcher(testScheduler)
        Dispatchers.setMain(dispatcher)
        try {
            val manager = PlaybackManager(
                context, store, library, BpmMatcher(), backgroundScope, PaceBeatPlaybackService.QueuePlayer(player),
                useWakeLock = false, artworkDispatcher = dispatcher
            )
            repeat(mode.ordinal) { manager.cycleRepeatMode() }
            manager.playTracks(tracks.value, start)
            runCurrent()
            assertEquals(listOf("set ${ids[start]}", "prepare"), player.calls)
            player.calls.clear()
            Fixture(this, manager, player, tracks, values).verify()
            assertNull(manager.state.value.errorMessage)
        } finally {
            backgroundScope.cancel()
            runCurrent()
            Dispatchers.resetMain()
        }
    }

    @Test
    fun queuePlayerHidesAndIgnoresNativeRepeatAndShuffle() {
        val underlying = FakePlaylistPlayer(unused())
        val external = PaceBeatPlaybackService.QueuePlayer(underlying)
        assertTrue(underlying.availableCommands.contains(Player.COMMAND_SET_REPEAT_MODE))
        assertTrue(underlying.availableCommands.contains(Player.COMMAND_SET_SHUFFLE_MODE))
        assertFalse(external.availableCommands.contains(Player.COMMAND_SET_REPEAT_MODE))
        assertFalse(external.availableCommands.contains(Player.COMMAND_SET_SHUFFLE_MODE))
        external.setRepeatMode(Player.REPEAT_MODE_ONE)
        external.setShuffleModeEnabled(true)
    }

    @Test
    fun preloadIncludesFasterUpcomingSegmentInRemainingOutputTime() = withQueue {
        val variable = tracks.value.first().copy(
            detectedBpm = 180.0, isVariableTempo = true,
            tempoSegments = listOf(TempoSegment(0L, 40_000L, 180.0), TempoSegment(40_000L, 60_000L, 120.0))
        )
        tracks.value = listOf(variable, tracks.value.last())
        scope.runCurrent()
        seek(35_000L)
        assertEquals(1f, ui.currentSpeed, 0.0001f)
        assertEquals(1.5f, checkNotNull(PlaybackBridge.tempoSchedule).at(40_000L).parameters.speed, 0.0001f)
        assertEquals("B", next.trackId)
        assertEquals(listOf("seek 0 35000", "add B"), player.calls)
    }

    @Test
    fun pollQueuesAtTwentyOutputSecondsAndPromotesWithoutRestart() = withQueue {
        val oldSlot = currentSlot
        player.position = 29_997L
        scope.advanceTimeBy(100L)
        scope.runCurrent()
        assertNull(PlaybackBridge.peekNextPlan())
        player.position = 30_000L
        scope.advanceTimeBy(100L)
        scope.runCurrent()
        val queued = next
        assertEquals("B", queued.trackId)
        assertEquals(listOf("A", "B"), player.items.map { it.mediaId })
        player.autoTransitionToNext()
        scope.runCurrent()
        assertEquals(listOf("add B", "remove 0"), player.calls)
        assertEquals(1, player.mediaItemCount)
        assertEquals(queued.slotId, currentSlot)
        assertSame(queued.schedule, PlaybackBridge.tempoSchedule)
        assertNull(PlaybackBridge.buildConfigForSlot(oldSlot))
        assertNull(PlaybackBridge.peekNextPlan())
        assertEquals(1, ui.currentIndex)
        assertEquals("B", ui.currentTrack?.id)
        assertEquals(0L, ui.positionMs)
        assertEquals(1.2f, player.playbackParameters.speed, 0.0001f)
        assertTrue(ui.isPlaying)
    }

    @Test
    fun repeatOneUsesDistinctSlotsAndRequeuesShortTrackOnDiscontinuityAlone() = withQueue(mode = RepeatMode.ONE) {
        val first = currentSlot
        seek()
        val second = next.slotId
        assertTrue(second > first)
        assertEquals(listOf("A", "A"), player.items.map { it.mediaId })
        player.length = 10_000L
        player.autoTransitionToNext(notifyListener = false)
        player.emit(Player.EVENT_POSITION_DISCONTINUITY)
        scope.runCurrent()
        assertEquals(second, currentSlot)
        assertEquals(0, ui.currentIndex)
        assertTrue(next.slotId > second)
        assertEquals(listOf("seek 0 55000", "add A", "remove 0", "add A"), player.calls)
    }

    @Test
    fun repeatAllWrapsFromLastToFirst() = withQueue(start = 1, mode = RepeatMode.ALL) {
        seek()
        assertEquals("A", next.trackId)
        player.autoTransitionToNext()
        assertEquals(0, ui.currentIndex)
        assertEquals("A", player.items.single().mediaId)
        assertTrue(ui.isPlaying)
    }

    @Test
    fun repeatAllWrapsSingleTrack() = withQueue(listOf("A"), mode = RepeatMode.ALL) {
        seek()
        val queued = next
        assertTrue(currentSlot != queued.slotId)
        player.autoTransitionToNext()
        assertEquals(queued.slotId, currentSlot)
        assertSame(queued.schedule, PlaybackBridge.tempoSchedule)
        assertEquals(1, player.mediaItemCount)
    }

    @Test
    fun repeatOffLeavesFinalItemAlone() = withQueue(start = 1) {
        seek()
        player.end()
        scope.runCurrent()
        assertNull(PlaybackBridge.peekNextPlan())
        assertEquals(listOf("seek 0 55000"), player.calls)
        assertFalse(ui.isPlaying)
    }

    @Test
    fun repeatChangeReplacesOnlyUpcomingItem() = withQueue {
        seek()
        manager.cycleRepeatMode()
        manager.cycleRepeatMode()
        scope.runCurrent()
        assertEquals(RepeatMode.ONE, ui.repeatMode)
        assertEquals("A", next.trackId)
        assertEquals(listOf("seek 0 55000", "add B", "remove 1", "add A"), player.calls)
        assertTrue(ui.isPlaying)
    }

    @Test
    fun shuffleMakesOtherTrackEligibleThenRemovesItWhenDisabled() = withQueue(start = 1) {
        seek()
        manager.toggleShuffle()
        scope.runCurrent()
        assertEquals("A", next.trackId)
        manager.toggleShuffle()
        scope.runCurrent()
        assertNull(PlaybackBridge.peekNextPlan())
        assertEquals(listOf("seek 0 55000", "add A", "remove 1"), player.calls)
        assertEquals("B", player.items.single().mediaId)
        assertTrue(ui.isPlaying)
    }

    @Test
    fun deletionReplacesUpcomingTrackWithSurvivor() = withQueue(listOf("A", "B", "C")) {
        seek()
        tracks.value = tracks.value.filterNot { it.id == "B" }
        scope.runCurrent()
        assertEquals(listOf("seek 0 55000", "add B", "remove 1", "add C"), player.calls)
        assertEquals("C", next.trackId)
        assertTrue(ui.isPlaying)
        player.autoTransitionToNext()
        assertEquals("C", ui.currentTrack?.id)
        assertEquals(1, ui.currentIndex)
    }

    @Test
    fun metadataRefreshKeepsScheduleButCacheReplacementRequeues() = withQueue {
        seek()
        val initial = next
        val edited = tracks.value.last().copy(title = "Edited B", beatOffsetMs = 35)
        tracks.value = listOf(tracks.value.first(), edited)
        scope.runCurrent()
        assertSame(initial.schedule, next.schedule)
        assertEquals(initial.slotId, next.slotId)
        assertTrue(initial.ticks != next.ticks)
        tracks.value = listOf(tracks.value.first(), edited.copy(cachedFilePath = "/new.mp3"))
        scope.runCurrent()
        assertTrue(next.slotId > initial.slotId)
        assertEquals(listOf("seek 0 55000", "add B", "remove 1", "add B"), player.calls)
        player.autoTransitionToNext()
        assertEquals("Edited B", ui.currentTrack?.title)
    }

    @Test
    fun settingsRefreshBothSlotsWithoutReplacingMedia() = withQueue {
        seek()
        val queued = next
        settings.value = settings.value.copy(targetBpm = 165, defaultPitchLock = false)
        scope.runCurrent()
        assertEquals(165, PlaybackBridge.buildConfigForSlot(currentSlot)?.targetBpm)
        assertEquals(165, PlaybackBridge.buildConfigForSlot(queued.slotId)?.targetBpm)
        assertEquals(queued.slotId, next.slotId)
        assertTrue(queued.schedule !== next.schedule)
        val updated = next
        player.autoTransitionToNext()
        assertSame(updated.schedule, PlaybackBridge.tempoSchedule)
        assertFalse(ui.pitchLock)
        assertEquals(165, ui.targetBpm)
        assertEquals(listOf("seek 0 55000", "add B", "remove 0"), player.calls)
    }

    @Test
    fun failedPreloadIgnoresDownloadStatusEmissionsUntilCacheBecomesReady() {
        var attempts = 0
        withQueue(prepareTrack = { track ->
            if (track.id == "B" && ++attempts == 1) {
                value = listOf(value.first(), track.copy(analysisStatus = AnalysisStatus.DOWNLOADING))
                yield()
                value = listOf(value.first(), track.copy(analysisStatus = AnalysisStatus.ERROR))
                Result.failure(IOException("offline"))
            } else Result.success(track)
        }) {
            seek()
            scope.advanceTimeBy(500L)
            scope.runCurrent()
            assertEquals(AnalysisStatus.ERROR, ui.queue.last().analysisStatus)
            assertEquals(1, attempts)
            assertNull(PlaybackBridge.peekNextPlan())
            assertTrue(ui.isPlaying)
            val ready = tracks.value.last().copy(analysisStatus = AnalysisStatus.READY, cachedFilePath = "/ready.mp3")
            tracks.value = listOf(tracks.value.first(), ready)
            scope.runCurrent()
            assertEquals(2, attempts)
            assertEquals("B", next.trackId)
            assertEquals(listOf("seek 0 55000", "add B"), player.calls)
        }
    }

    @Test
    fun failedPreloadLeavesCurrentPlayingAndEndedLoadsNormally() {
        var attempts = 0
        withQueue(prepareTrack = {
            if (it.id == "B" && ++attempts == 1) Result.failure(IOException("offline")) else Result.success(it)
        }) {
            seek()
            assertNull(PlaybackBridge.peekNextPlan())
            assertNull(ui.errorMessage)
            assertEquals("A", player.items.single().mediaId)
            assertTrue(ui.isPlaying)
            scope.advanceTimeBy(500L)
            scope.runCurrent()
            assertEquals(1, attempts)
            player.end()
            scope.runCurrent()
            assertEquals(2, attempts)
            assertEquals(listOf("seek 0 55000", "set B", "prepare"), player.calls)
            assertEquals("B", ui.currentTrack?.id)
            assertTrue(ui.isPlaying)
        }
    }

    @Test
    fun seekPreservesQueuedItemAndCommitsBeforeSeekingInNewItem() = withQueue {
        seek()
        val queued = next
        seek(2_000L)
        assertSame(queued, next)
        player.autoTransitionToNext(notifyListener = false)
        assertFalse(manager.isStaleMedia("B"))
        seek(4_000L)
        assertEquals("B", ui.currentTrack?.id)
        assertEquals(4_000L, ui.positionMs)
        assertEquals(listOf("seek 0 55000", "add B", "seek 0 2000", "remove 0", "seek 0 4000"), player.calls)
    }

    @Test
    fun delayedPreloadAllowsLiveEditsAndCancelsOnDeletion() {
        val gate = CompletableDeferred<Unit>()
        var started = false
        withQueue(listOf("A", "B", "C"), prepareTrack = {
            if (it.id == "B") {
                started = true
                gate.await()
            }
            Result.success(it)
        }) {
            seek()
            assertTrue(started)
            manager.adjustBeatOffsetMs(25)
            scope.runCurrent()
            assertEquals(25, ui.currentTrack?.beatOffsetMs)
            tracks.value = tracks.value.filterNot { it.id == "B" }
            scope.runCurrent()
            gate.complete(Unit)
            scope.runCurrent()
            assertEquals("C", next.trackId)
            assertEquals(listOf("seek 0 55000", "add C"), player.calls)
        }
    }
}
