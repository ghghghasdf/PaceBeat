package com.pacebeat.app.audio

import android.content.ComponentName
import android.content.Context
import android.media.AudioFormat
import android.media.AudioTrack
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Looper
import android.os.PowerManager
import androidx.annotation.OptIn
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import com.pacebeat.app.data.local.artworkFile
import com.pacebeat.app.data.local.cacheArtwork
import com.pacebeat.app.domain.contract.BpmMatchCalculator
import com.pacebeat.app.domain.contract.LibraryStore
import com.pacebeat.app.domain.contract.PlaybackController
import com.pacebeat.app.domain.contract.SettingsStore
import com.pacebeat.app.domain.log.DiagnosticLog
import com.pacebeat.app.domain.model.AnalysisStatus
import com.pacebeat.app.domain.model.AppSettings
import com.pacebeat.app.domain.model.MetronomeConfig
import com.pacebeat.app.domain.model.MetronomeSound
import com.pacebeat.app.domain.model.PlaybackUiState
import com.pacebeat.app.domain.model.RepeatMode
import com.pacebeat.app.domain.model.SpeedMatchMode
import com.pacebeat.app.domain.model.Track
import com.pacebeat.app.domain.model.TrackPlaybackPlan
import java.io.File
import java.net.URI
import kotlin.coroutines.resume
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.guava.await
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

internal fun resolveArtworkUri(track: Track, extractLocalArtwork: (Track) -> Uri?): Uri? =
    resolveArtworkUri(track, Uri::parse, Uri::fromFile, extractLocalArtwork)

internal fun <T> resolveArtworkUri(
    track: Track,
    parse: (String) -> T,
    fromFile: (File) -> T,
    extractLocalArtwork: (Track) -> T?
): T? {
    val url = track.thumbnailUrl.orEmpty().trim()
    when {
        url.startsWith("https://") || url.startsWith("http://") || url.startsWith("content://") ->
            return parse(url)
        url.startsWith("file://") -> {
            val file = runCatching { File(URI(url)) }.getOrNull()
            if (file?.isFile == true) return parse(url)
        }
        url.startsWith("/") -> {
            val file = File(url)
            if (file.isFile) return fromFile(file)
        }
    }
    val audio = track.cachedFilePath?.let { File(it) } ?: return null
    return if (audio.isFile && audio.canRead()) extractLocalArtwork(track) else null
}

internal fun PlaybackUiState.atPlaybackHead(schedule: TempoSchedule?): PlaybackUiState {
    val point = schedule?.at(positionMs)
    return copy(
        activeSegmentBpm = point?.bpm,
        currentSpeed = point?.parameters?.speed ?: 1f,
        currentPitch = point?.parameters?.pitch ?: 1f
    )
}

internal class PlaybackQueue(val ui: PlaybackUiState, val order: List<Int>) {
    fun reconcileQueue(tracks: List<Track>): PlaybackQueue {
        if (ui.queue.isEmpty()) return this
        val latest = tracks.associateBy { it.id }
        val remap = IntArray(ui.queue.size) { -1 }
        val queue = buildList {
            ui.queue.forEachIndexed { index, track ->
                val updated = latest[track.id] ?: return@forEachIndexed
                remap[index] = size
                add(updated)
            }
        }
        if (queue == ui.queue) return this
        fun survivingIndex(index: Int) = remap.getOrNull(index)?.takeIf { it >= 0 }
        val remaining = order.mapNotNull(::survivingIndex)
        if (queue.isNotEmpty() && ui.currentIndex !in ui.queue.indices) {
            return PlaybackQueue(ui.copy(queue = queue, currentIndex = -1, currentTrack = null), remaining)
        }

        val index = survivingIndex(ui.currentIndex)
            ?: order.asSequence().dropWhile { it != ui.currentIndex }.firstNotNullOfOrNull(::survivingIndex)
            ?: remaining.firstOrNull()?.takeIf { ui.repeatMode == RepeatMode.ALL }
        val updated = if (index == null) {
            ui.copy(
                queue = queue, currentIndex = -1, currentTrack = null,
                isPlaying = false, isBuffering = false, positionMs = 0L, durationMs = 0L,
                activeSegmentBpm = null, errorMessage = null
            )
        } else {
            ui.copy(queue = queue, currentIndex = index, currentTrack = queue[index])
        }
        return PlaybackQueue(updated, remaining)
    }
}

@OptIn(UnstableApi::class)
class PlaybackManager internal constructor(
    context: Context,
    private val settingsStore: SettingsStore,
    private val libraryStore: LibraryStore,
    private val bpmCalculator: BpmMatchCalculator,
    scope: CoroutineScope,
    private var controller: Player?,
    private val useWakeLock: Boolean = true,
    private val artworkDispatcher: CoroutineDispatcher = Dispatchers.IO
) : PlaybackController {
    constructor(
        context: Context,
        settingsStore: SettingsStore,
        libraryStore: LibraryStore,
        bpmCalculator: BpmMatchCalculator,
        scope: CoroutineScope
    ) : this(context, settingsStore, libraryStore, bpmCalculator, scope, null)

    private val app = context.applicationContext
    private val main = CoroutineScope(scope.coroutineContext + Dispatchers.Main.immediate)
    private val mutableState = MutableStateFlow(PlaybackUiState())
    override val state = mutableState.asStateFlow()
    private var ui: PlaybackUiState
        get() = mutableState.value
        set(value) { mutableState.value = value }

    private var preparation: Job? = null
    private var preview: Job? = null
    private var prepared = false
    private var settings = AppSettings()
    private val settingsWrites = Mutex()
    private val trackWrites = Mutex()
    private var order = emptyList<Int>()
    private var gridTrack: Track? = null
    private var lastPlan: TrackPlaybackPlan? = null
    private var nextSlotCounter = 0
    private var currentSlotId = 0
    private var preloadJob: Job? = null
    private var preloadTargetKey: Pair<Int, String>? = null
    private var failedPreload: FailedPreload? = null
    private var queuedNext: QueuedNext? = null

    private data class FailedPreload(
        val currentSlotId: Int,
        val queueIndex: Int,
        val trackId: String,
        val sourceUri: String,
        val cachedFilePath: String?,
        val wasReady: Boolean
    ) {
        fun matches(slot: Int, index: Int?, target: Track?) =
            currentSlotId == slot && queueIndex == index && target != null && trackId == target.id &&
                sourceUri == target.sourceUri && cachedFilePath == target.cachedFilePath &&
                (wasReady || target.analysisStatus != AnalysisStatus.READY)
    }

    private data class QueuedNext(
        val slotId: Int,
        val queueIndex: Int,
        val track: Track,
        val plan: TrackPlaybackPlan,
        val audioPlan: TrackAudioPlan
    )

    private fun allocateSlotId(): Int = ++nextSlotCounter

    private val listener = object : Player.Listener {
        override fun onEvents(player: Player, events: Player.Events) {
            if (prepared) commitIfTransitioned(player)
            val ended = events.contains(Player.EVENT_PLAYBACK_STATE_CHANGED) &&
                player.playbackState == Player.STATE_ENDED
            val mediaId = player.currentMediaItem?.mediaId
            if (ended) {
                DiagnosticLog.record(
                    "Player",
                    "STATE_ENDED title=${ui.currentTrack?.title} repeat=${ui.repeatMode} " +
                        "index=${ui.currentIndex}/${ui.queue.size} playWhenReady=${player.playWhenReady} " +
                        "prepared=$prepared mediaIdMatch=${mediaId == ui.currentTrack?.id}"
                )
            }
            if (!prepared || mediaId != ui.currentTrack?.id) return
            syncPosition(player)
            if (ended && player.playWhenReady) {
                if (ui.repeatMode == RepeatMode.ONE) {
                    player.seekTo(0L)
                    player.play()
                } else {
                    move(1)
                }
            }
        }

        override fun onPlayerError(error: PlaybackException) {
            DiagnosticLog.record("Player", "onPlayerError ${error.errorCodeName}")
            playbackFailed(error)
        }
    }

    init {
        controller?.addListener(listener)
        action {
            libraryStore.allTracks.collect(::reconcileQueue)
        }
        action {
            settingsStore.settings.collect { incoming ->
                if (settings.defaultPitchLock != incoming.defaultPitchLock) {
                    ui = ui.copy(pitchLock = incoming.defaultPitchLock)
                }
                settings = incoming
                refreshPlayback()
            }
        }
        main.launch {
            PlaybackBridge.controller = this@PlaybackManager
            try {
                state.map { it.isPlaying }.distinctUntilChanged().collectLatest { playing ->
                    while (playing && isActive) {
                        delay(POLL_MS)
                        if (prepared) controller?.let(::syncPosition)
                    }
                }
            } finally {
                if (PlaybackBridge.controller === this@PlaybackManager) {
                    PlaybackBridge.controller = null
                    PlaybackBridge.setTempoSchedule(null)
                }
                controller?.release()
            }
        }
    }

    private fun connectedPlayer() = controller?.takeIf { it !is MediaController || it.isConnected }

    private suspend fun connect(): Player {
        connectedPlayer()?.let { return it }
        val token = SessionToken(app, ComponentName(app, PaceBeatPlaybackService::class.java))
        val future = MediaController.Builder(app, token)
            .setApplicationLooper(Looper.getMainLooper())
            .setListener(object : MediaController.Listener {
                override fun onDisconnected(controller: MediaController) {
                    DiagnosticLog.record("Player", "onDisconnected")
                    if (this@PlaybackManager.controller === controller) {
                        this@PlaybackManager.controller = null
                        playbackFailed(IllegalStateException("재생 서비스 연결이 끊겼습니다."))
                    }
                }
            })
            .buildAsync()
        val connected = try {
            future.await()
        } catch (error: Exception) {
            MediaController.releaseFuture(future)
            throw error
        }
        connected.addListener(listener)
        controller = connected
        return connected
    }

    private fun action(block: suspend () -> Unit) {
        main.launch {
            try {
                block()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                ui = ui.copy(errorMessage = error.message ?: "작업을 완료하지 못했습니다.")
            }
        }
    }

    private fun playbackFailed(error: Exception) {
        failedPreload = null
        cancelQueuedNext(removeFromPlayer = false)
        PlaybackBridge.setTempoSchedule(null)
        prepared = false
        ui = ui.copy(isPlaying = false, isBuffering = false, errorMessage = error.message ?: "재생 실패")
    }

    override fun playTracks(tracks: List<Track>, startIndex: Int) {
        if (tracks.isEmpty()) return
        val queue = tracks.toList()
        action {
            ui = ui.copy(queue = queue, currentIndex = startIndex.coerceIn(queue.indices))
            rebuildOrder()
            load(ui.currentIndex)
        }
    }

    private fun resetPreparation() {
        preparation?.cancel()
        failedPreload = null
        cancelQueuedNext(removeFromPlayer = false)
        PlaybackBridge.setTempoSchedule(null)
        prepared = false
    }

    private fun stopCurrent() {
        DiagnosticLog.record("Player", "stopCurrent")
        resetPreparation()
        controller?.stop()
        controller?.clearMediaItems()
    }

    private fun beginTransition() {
        resetPreparation()
        val player = connectedPlayer() ?: return
        if (player.playbackState != Player.STATE_ENDED && (player.isPlaying || player.playWhenReady)) {
            player.pause()
        }
    }

    private fun acquirePrepWakeLock(): PowerManager.WakeLock? {
        if (!useWakeLock) return null
        return runCatching {
            app.getSystemService(PowerManager::class.java)
                ?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "PaceBeat:TrackPrep")
                ?.apply { acquire(120_000L) }
        }.getOrNull()
    }

    private fun load(index: Int, playWhenReady: Boolean = true) {
        beginTransition()
        val selected = ui.queue[index]
        DiagnosticLog.record("Player", "load start title=${selected.title} index=$index play=$playWhenReady")
        ui = ui.copy(
            currentIndex = index, currentTrack = selected, positionMs = 0L,
            durationMs = selected.durationMs, isPlaying = false, isBuffering = true,
            activeSegmentBpm = null, pitchLock = settings.defaultPitchLock, errorMessage = null
        )
        preparation = main.launch(Dispatchers.Main) {
            val wakeLock = acquirePrepWakeLock()
            try {
                val track = trackWrites.withLock {
                    val ready = libraryStore.ensureTrackReady(selected.id).getOrThrow()
                    ensureActive()
                    replaceTrack(ready)
                    ui = ui.copy(durationMs = ready.durationMs)
                    ready
                }
                val slotId = allocateSlotId()
                val item = buildMediaItem(track, artworkUri(track), slotId)
                val player = connect()
                ensureActive()
                player.setMediaItems(listOf(item), 0, 0L)
                currentSlotId = slotId
                prepared = true
                refreshPlayback()
                player.playWhenReady = playWhenReady
                player.prepare()
                DiagnosticLog.record("Player", "load ready title=${track.title}")
            } catch (error: Exception) {
                ensureActive()
                DiagnosticLog.record("Player", "load failed title=${selected.title} ${error.javaClass.simpleName}")
                val deleted = try {
                    libraryStore.getTrackById(selected.id) == null
                } catch (lookupError: Exception) {
                    ensureActive()
                    playbackFailed(lookupError)
                    return@launch
                }
                ensureActive()
                if (deleted) {
                    reconcileQueue(ui.queue.filterNot { it.id == selected.id })
                } else {
                    playbackFailed(error)
                }
            } finally {
                runCatching { if (wakeLock?.isHeld == true) wakeLock.release() }
            }
        }
    }

    private suspend fun artworkUri(track: Track) = withContext(artworkDispatcher) {
        runCatching { resolveArtworkUri(track, ::extractLocalArtwork) }.getOrNull()
    }

    private fun buildMediaItem(track: Track, artworkUri: Uri?, slotId: Int): MediaItem {
        val uri = track.cachedFilePath?.takeIf { it.isNotBlank() }?.let { Uri.fromFile(File(it)) }
            ?: Uri.parse(track.sourceUri)
        val metadata = MediaMetadata.Builder()
            .setTitle(track.title)
            .setArtist(track.artist)
            .setArtworkUri(artworkUri)
            .setTrackNumber(slotId)
            .build()
        return MediaItem.Builder().setMediaId(track.id).setUri(uri).setMediaMetadata(metadata).build()
    }

    private fun extractLocalArtwork(track: Track): Uri? {
        val target = artworkFile(app.cacheDir, track.id)
        if (target.isFile) return Uri.fromFile(target)
        val retriever = MediaMetadataRetriever()
        try {
            retriever.setDataSource(checkNotNull(track.cachedFilePath))
            return retriever.cacheArtwork(target)
        } finally {
            retriever.release()
        }
    }

    private fun reconcileQueue(tracks: List<Track>) {
        val previous = ui
        val updated = PlaybackQueue(previous, order).reconcileQueue(tracks)
        if (updated.ui === previous) return
        order = updated.order
        val track = updated.ui.currentTrack
        if (track == null) {
            val stop = updated.ui.queue.isEmpty() || previous.currentIndex in previous.queue.indices
            if (stop) stopCurrent()
            ui = updated.ui
            if (stop) refreshPlayback()
            return
        }
        ui = updated.ui
        if (track.id != previous.currentTrack?.id) {
            load(ui.currentIndex, playWhenReady = if (prepared) controller?.playWhenReady == true else previous.isBuffering)
        } else {
            if (track != previous.currentTrack && track.durationMs > 0) ui = ui.copy(durationMs = track.durationMs)
            reconcileNext(track != previous.currentTrack)
        }
    }

    private fun resolveNextQueueIndex(): Int? {
        if (order.isEmpty() || ui.currentIndex !in ui.queue.indices) return null
        if (ui.repeatMode == RepeatMode.ONE) return ui.currentIndex
        val next = order.indexOf(ui.currentIndex) + 1
        return when {
            next in order.indices -> order[next]
            ui.repeatMode == RepeatMode.ALL -> order[next.mod(order.size)]
            else -> null
        }
    }

    private fun reconcileNext(currentChanged: Boolean = false) {
        val index = resolveNextQueueIndex()
        val target = index?.let { ui.queue[it] }
        if (failedPreload?.matches(currentSlotId, index, target) == false) failedPreload = null
        val next = queuedNext
        var refresh = currentChanged
        if (next != null && index != null && target != null && target.id == next.track.id &&
            target.cachedFilePath == next.track.cachedFilePath
        ) {
            queuedNext = next.copy(queueIndex = index)
            if (target != next.track) refresh = true
        } else if (next != null || (preloadJob != null && preloadTargetKey != (index to target?.id))) {
            cancelQueuedNext(removeFromPlayer = true)
        }
        if (prepared && refresh) refreshPlayback()
        connectedPlayer()?.let(::maybePreloadNext)
    }

    private fun cancelPreloadJob() {
        preloadJob?.cancel()
        preloadJob = null
        preloadTargetKey = null
    }

    private fun removeUpcomingItems(player: Player) {
        while (player.mediaItemCount > 1) player.removeMediaItem(player.mediaItemCount - 1)
    }

    private fun cancelQueuedNext(removeFromPlayer: Boolean) {
        cancelPreloadJob()
        val old = queuedNext
        queuedNext = null
        PlaybackBridge.clearNextPlan(old?.slotId)
        if (removeFromPlayer && old != null) {
            val player = connectedPlayer() ?: return
            if (player.currentMediaItemIndex == 0) removeUpcomingItems(player)
        }
    }

    private fun buildNext(slotId: Int, index: Int, track: Track, previous: QueuedNext? = null): QueuedNext {
        val plan = bpmCalculator.buildPlaybackPlan(
            track, settings.targetBpm, settings.defaultSpeedStrategy, settings.defaultPitchLock
        )
        val schedule = previous?.audioPlan?.schedule?.takeIf { previous.plan.segments == plan.segments }
            ?: TempoSchedule(plan.segments)
        val audioPlan = TrackAudioPlan(slotId, track.id, schedule, plan.ticks, plan.targetBpm)
        return QueuedNext(slotId, index, track, plan, audioPlan)
    }

    private fun maybePreloadNext(player: Player) {
        if (!prepared || !player.playWhenReady || player.playbackState != Player.STATE_READY) return
        val duration = player.duration.takeIf { it > 0L } ?: ui.currentTrack?.durationMs ?: 0L
        if (duration <= 0L) return
        val position = player.currentPosition.coerceAtLeast(0L)
        val schedule = PlaybackBridge.tempoSchedule
        val remainingOutputMs = if (schedule != null) {
            schedule.outputFramesBetween(position * 1_000L, duration * 1_000L, 1_000).toLong()
        } else {
            ((duration - position).coerceAtLeast(0L) / ui.currentSpeed.coerceAtLeast(0.25f)).toLong()
        }
        if (remainingOutputMs > PRELOAD_LEAD_MS) return
        val nextIndex = resolveNextQueueIndex()
        if (nextIndex == null) {
            if (queuedNext != null || preloadJob != null) cancelQueuedNext(removeFromPlayer = true)
            return
        }
        val nextTrack = ui.queue[nextIndex]
        if (queuedNext?.queueIndex == nextIndex && queuedNext?.track?.id == nextTrack.id) return
        val key = nextIndex to nextTrack.id
        if (failedPreload?.matches(currentSlotId, nextIndex, nextTrack) == true) return
        if (preloadJob?.isActive == true && preloadTargetKey == key) return
        cancelQueuedNext(removeFromPlayer = true)
        val expectedCurrentSlotId = currentSlotId
        preloadTargetKey = key
        preloadJob = main.launch(Dispatchers.Main) {
            val wakeLock = acquirePrepWakeLock()
            try {
                val ready = libraryStore.ensureTrackReady(nextTrack.id).getOrThrow()
                ensureActive()
                val entry = ui.queue.getOrNull(nextIndex) ?: return@launch
                if (entry.id != ready.id) return@launch
                if (entry != ready) {
                    replaceTrack(ready)
                    if (ui.currentTrack?.id == ready.id) refreshPlayback()
                }
                val artworkUri = artworkUri(ready)
                ensureActive()
                if (!prepared || currentSlotId != expectedCurrentSlotId || resolveNextQueueIndex() != nextIndex) {
                    return@launch
                }
                val latest = ui.queue.getOrNull(nextIndex)?.takeIf { it.id == ready.id } ?: return@launch
                val activePlayer = connectedPlayer() ?: return@launch
                if (activePlayer.currentMediaItemIndex != 0) return@launch
                val slotId = allocateSlotId()
                val next = buildNext(slotId, nextIndex, latest)
                val item = buildMediaItem(latest, artworkUri, slotId)
                PlaybackBridge.setNextPlan(next.audioPlan)
                try {
                    removeUpcomingItems(activePlayer)
                    activePlayer.addMediaItem(item)
                } catch (error: Exception) {
                    PlaybackBridge.clearNextPlan(slotId)
                    throw error
                }
                queuedNext = next
                DiagnosticLog.record("Player", "preload queued title=${latest.title} index=$nextIndex slot=$slotId")
            } catch (error: Exception) {
                ensureActive()
                if (currentSlotId == expectedCurrentSlotId) {
                    val latest = ui.queue.getOrNull(nextIndex)?.takeIf { it.id == nextTrack.id } ?: nextTrack
                    failedPreload = FailedPreload(
                        expectedCurrentSlotId, nextIndex, nextTrack.id, nextTrack.sourceUri,
                        latest.cachedFilePath, nextTrack.analysisStatus == AnalysisStatus.READY
                    )
                }
                DiagnosticLog.record("Player", "preload failed title=${nextTrack.title} ${error.javaClass.simpleName}")
            } finally {
                runCatching { if (wakeLock?.isHeld == true) wakeLock.release() }
                if (preloadJob == coroutineContext[Job]) {
                    preloadJob = null
                    preloadTargetKey = null
                }
            }
        }
    }

    private fun commitIfTransitioned(player: Player) {
        val next = queuedNext ?: return
        val item = player.currentMediaItem ?: return
        val slotId = item.mediaMetadata.trackNumber
        if (player.currentMediaItemIndex > 0 && item.mediaId == next.track.id &&
            (slotId == null || slotId == next.slotId)
        ) commitGaplessTransition(player)
    }

    private fun commitGaplessTransition(player: Player) {
        val next = queuedNext ?: return
        failedPreload = null
        queuedNext = null
        cancelPreloadJob()
        val index = if (ui.queue.getOrNull(next.queueIndex)?.id == next.track.id) next.queueIndex
            else ui.queue.indexOfFirst { it.id == next.track.id }
        val track = ui.queue.getOrNull(index) ?: next.track
        currentSlotId = next.slotId
        while (player.currentMediaItemIndex > 0 && player.mediaItemCount > 1) player.removeMediaItem(0)
        val promoted = if (track == next.track) next else buildNext(next.slotId, index, track, next)
        PlaybackBridge.promoteNextToCurrent(next.slotId, promoted.audioPlan, mixConfig())
        ui = ui.copy(
            currentIndex = index, currentTrack = track, positionMs = player.currentPosition.coerceAtLeast(0L),
            durationMs = player.duration.takeIf { it > 0L } ?: track.durationMs,
            pitchLock = settings.defaultPitchLock, isPlaying = player.isPlaying,
            isBuffering = player.playbackState == Player.STATE_BUFFERING, errorMessage = null
        )
        gridTrack = track
        lastPlan = promoted.plan
        DiagnosticLog.record("Player", "gapless transition title=${track.title} index=$index slot=${next.slotId}")
        refreshPlayback(promoted.plan)
        syncPosition(player)
    }

    private fun replaceTrack(track: Track) {
        ui = ui.copy(
            queue = ui.queue.map { if (it.id == track.id) track else it },
            currentTrack = if (ui.currentTrack?.id == track.id) track else ui.currentTrack
        )
    }

    private fun syncPosition(player: Player) {
        val track = ui.currentTrack ?: return
        val position = player.currentPosition.coerceAtLeast(0L)
        ui = ui.copy(
            positionMs = position, durationMs = player.duration.takeIf { it > 0L } ?: track.durationMs,
            isPlaying = player.isPlaying, isBuffering = player.playbackState == Player.STATE_BUFFERING
        ).atPlaybackHead(PlaybackBridge.tempoSchedule)
        maybePreloadNext(player)
    }

    private fun mixConfig() = MetronomeConfig(
        settings.metronomeEnabled, settings.songVolume, settings.metronomeVolume,
        settings.metronomeSound, settings.accentPattern, emptyList(), settings.targetBpm
    )

    private fun refreshPlayback(promotedPlan: TrackPlaybackPlan? = null) {
        val track = ui.currentTrack?.takeIf { prepared }
        val plan = promotedPlan ?: track?.let {
            bpmCalculator.buildPlaybackPlan(it, settings.targetBpm, settings.defaultSpeedStrategy, ui.pitchLock)
        }
        val previous = lastPlan
        val currentSchedule = PlaybackBridge.tempoSchedule
        val schedule = if (track != null && plan != null) {
            currentSchedule?.takeIf {
                track.id == gridTrack?.id && track.disableVariableTempo == gridTrack?.disableVariableTempo &&
                    previous != null && plan.targetBpm == previous.targetBpm && plan.mode == previous.mode &&
                    plan.pitchLock == previous.pitchLock && plan.segments == previous.segments
            } ?: TempoSchedule(plan.segments)
        } else null
        val changed = promotedPlan != null || schedule !== currentSchedule
        val currentAudioPlan = if (track != null && plan != null && schedule != null) {
            TrackAudioPlan(currentSlotId, track.id, schedule, plan.ticks, plan.targetBpm)
        } else null
        PlaybackBridge.setCurrentPlan(currentAudioPlan, mixConfig())
        queuedNext?.let { next ->
            val latest = ui.queue.getOrNull(next.queueIndex)?.takeIf { it.id == next.track.id } ?: next.track
            val updated = buildNext(next.slotId, next.queueIndex, latest, next)
            queuedNext = updated
            PlaybackBridge.setNextPlan(updated.audioPlan)
        }
        val head = ui.atPlaybackHead(schedule)
        if (track != null && plan != null && (changed || track != gridTrack)) {
            DiagnosticLog.record(
                "Player",
                "grid title=${track.title} pos=${head.positionMs}ms bpm=${head.activeSegmentBpm} target=${plan.targetBpm} " +
                    "mode=${plan.mode} speed=${head.currentSpeed} renderedBpm=${PlaybackBridge.renderedTempo?.bpm} " +
                    "segments=${plan.segments.size} " +
                    "range=${plan.segments.minOf { it.speed }}..${plan.segments.maxOf { it.speed }} " +
                    "var=${track.effectiveVariableTempo} offset=${track.beatOffsetMs}ms " +
                    "half=${track.halfBeatShift} ticks=${plan.ticks.size}"
            )
        }
        gridTrack = track
        lastPlan = plan
        ui = head.copy(
            targetBpm = settings.targetBpm, activeMode = plan?.mode ?: ui.activeMode,
            metronomeEnabled = settings.metronomeEnabled,
            songVolume = settings.songVolume, metronomeVolume = settings.metronomeVolume
        )
        val player = controller ?: return
        if (changed && schedule != null && (promotedPlan != null || track?.effectiveVariableTempo == false)) {
            val parameters = schedule.at(head.positionMs).parameters
            if (player.playbackParameters != parameters) player.playbackParameters = parameters
        }
    }

    internal fun isStaleMedia(playerMediaId: String?): Boolean =
        ui.currentIndex >= 0 && (!prepared || (playerMediaId != ui.currentTrack?.id && playerMediaId != queuedNext?.track?.id))

    internal fun interceptExternalPlay(playerMediaId: String?): Boolean {
        if (!isStaleMedia(playerMediaId)) return false
        if (!ui.isBuffering) load(ui.currentIndex)
        return true
    }

    override fun togglePlayPause() = action {
        val player = controller
        when {
            ui.currentIndex < 0 -> return@action
            !prepared && ui.isBuffering -> {
                preparation?.cancel()
                ui = ui.copy(isBuffering = false)
            }
            !prepared || player == null -> load(ui.currentIndex)
            player.playbackState == Player.STATE_ENDED -> {
                player.seekTo(0L)
                player.play()
            }
            player.playWhenReady -> player.pause()
            else -> player.play()
        }
    }

    override fun seekTo(positionMs: Long) = action {
        if (!prepared) return@action
        val player = controller ?: return@action
        commitIfTransitioned(player)
        player.seekTo(positionMs.coerceAtLeast(0L))
        syncPosition(player)
    }

    private fun rebuildOrder() {
        val indices = ui.queue.indices.toList()
        order = if (ui.shuffleEnabled && ui.currentIndex in ui.queue.indices) {
            listOf(ui.currentIndex) + (indices - ui.currentIndex).shuffled()
        } else if (ui.shuffleEnabled) {
            indices.shuffled()
        } else indices
    }

    private fun move(step: Int) {
        val next = order.indexOf(ui.currentIndex) + step
        val target = when {
            order.isEmpty() -> null
            next in order.indices -> order[next]
            ui.repeatMode == RepeatMode.ALL -> order[next.mod(order.size)]
            else -> null
        }
        DiagnosticLog.record("Player", "move step=$step from=${ui.currentIndex} target=$target repeat=${ui.repeatMode}")
        if (target != null) load(target)
        else if (step < 0 && order.isNotEmpty()) seekTo(0L)
    }

    override fun skipNext() = action { move(1) }
    override fun skipPrevious() = action { move(-1) }

    override fun toggleShuffle() = action {
        ui = ui.copy(shuffleEnabled = !ui.shuffleEnabled)
        rebuildOrder()
        reconcileNext()
    }

    override fun cycleRepeatMode() = action {
        val modes = RepeatMode.entries
        ui = ui.copy(repeatMode = modes[(ui.repeatMode.ordinal + 1) % modes.size])
        reconcileNext()
    }

    private fun editSettings(write: suspend SettingsStore.() -> Unit) = action {
        settingsWrites.withLock { settingsStore.write() }
    }

    override fun setTargetBpm(bpm: Int) = editSettings { updateTargetBpm(bpm.coerceAtLeast(1)) }
    override fun adjustTargetBpm(delta: Int) = editSettings {
        updateTargetBpm((settings.first().targetBpm + delta).coerceAtLeast(1))
    }

    override fun togglePitchLock() = action {
        ui = ui.copy(pitchLock = !ui.pitchLock)
        refreshPlayback()
    }

    override fun toggleMetronome() = editSettings { updateMetronomeEnabled(!settings.first().metronomeEnabled) }
    override fun setSongVolume(volume: Float) = editSettings { updateSongVolume(volume.coerceIn(0f, 1f)) }
    override fun setMetronomeVolume(volume: Float) = editSettings { updateMetronomeVolume(volume.coerceIn(0f, 1f)) }

    private fun editTrack(write: suspend LibraryStore.(Track) -> Unit) = action {
        val id = ui.currentTrack?.id ?: return@action
        trackWrites.withLock {
            val track = libraryStore.getTrackById(id) ?: return@withLock
            libraryStore.write(track)
            val updated = libraryStore.getTrackById(id) ?: return@withLock
            replaceTrack(updated)
            if (ui.currentTrack?.id == id) refreshPlayback()
        }
    }

    override fun toggleSpeedMatchMode() = editTrack { track ->
        val mode = bpmCalculator.computeMatchForTrack(
            track, settings.targetBpm, settings.defaultSpeedStrategy, ui.pitchLock, ui.positionMs
        ).mode
        updateTrackPreferredMode(
            track.id, if (mode == SpeedMatchMode.MATCH_180) SpeedMatchMode.MATCH_90 else SpeedMatchMode.MATCH_180
        )
    }

    override fun shiftHalfBeat() = editTrack {
        updateTrackBeatAdjustment(it.id, it.beatOffsetMs, !it.halfBeatShift)
    }

    override fun adjustBeatOffsetMs(deltaMs: Int) = editTrack {
        updateTrackBeatAdjustment(it.id, it.beatOffsetMs + deltaMs, it.halfBeatShift)
    }

    override fun toggleVariableTempoForCurrentTrack() = editTrack {
        updateTrackDisableVariableTempo(it.id, !it.disableVariableTempo)
    }

    override fun resetCurrentTrackAnalysisAdjustments() = editTrack { resetTrackToOriginalAnalysis(it.id) }
    override fun clearError() = action { ui = ui.copy(errorMessage = null) }

    override fun previewMetronomeSound(sound: MetronomeSound) = action {
        preview?.cancel()
        preview = main.launch {
            try {
                withContext(Dispatchers.IO) { previewClick(sound) }
            } catch (error: Exception) {
                ensureActive()
                ui = ui.copy(errorMessage = error.message ?: "미리 듣기 실패")
            }
        }
    }

    private suspend fun previewClick(sound: MetronomeSound) {
        val sampleRate = 48_000
        val wave = MetronomeClickGenerator.generate(sound, sampleRate)
        val bytes = MetronomeClickGenerator.toPcm16(wave)
        val output = AudioTrack.Builder()
            .setAudioFormat(
                AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(sampleRate).setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build()
            )
            .setTransferMode(AudioTrack.MODE_STATIC)
            .setBufferSizeInBytes(bytes.size)
            .build()
        try {
            check(output.write(bytes, 0, bytes.size) == bytes.size)
            suspendCancellableCoroutine { done ->
                output.setPlaybackPositionUpdateListener(object : AudioTrack.OnPlaybackPositionUpdateListener {
                    override fun onMarkerReached(track: AudioTrack) = done.resume(Unit)
                    override fun onPeriodicNotification(track: AudioTrack) = Unit
                })
                check(output.setNotificationMarkerPosition(wave.size) == AudioTrack.SUCCESS)
                output.play()
            }
        } finally {
            output.release()
        }
    }

    private companion object {
        const val POLL_MS = 100L
        const val PRELOAD_LEAD_MS = 20_000L
    }
}
