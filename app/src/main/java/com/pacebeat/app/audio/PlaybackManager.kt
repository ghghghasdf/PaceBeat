package com.pacebeat.app.audio

import android.content.ComponentName
import android.content.Context
import android.media.AudioFormat
import android.media.AudioTrack
import android.net.Uri
import android.os.Looper
import androidx.annotation.OptIn
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.PlaybackException
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import com.pacebeat.app.domain.contract.BpmMatchCalculator
import com.pacebeat.app.domain.contract.LibraryStore
import com.pacebeat.app.domain.contract.PlaybackController
import com.pacebeat.app.domain.contract.SettingsStore
import com.pacebeat.app.domain.log.DiagnosticLog
import com.pacebeat.app.domain.model.AppSettings
import com.pacebeat.app.domain.model.MetronomeConfig
import com.pacebeat.app.domain.model.MetronomeSound
import com.pacebeat.app.domain.model.MetronomeTick
import com.pacebeat.app.domain.model.PlaybackUiState
import com.pacebeat.app.domain.model.RepeatMode
import com.pacebeat.app.domain.model.SpeedMatchMode
import com.pacebeat.app.domain.model.Track
import java.io.File
import kotlin.coroutines.resume
import kotlinx.coroutines.CancellationException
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

@OptIn(UnstableApi::class)
class PlaybackManager(
    context: Context,
    private val settingsStore: SettingsStore,
    private val libraryStore: LibraryStore,
    private val bpmCalculator: BpmMatchCalculator,
    scope: CoroutineScope
) : PlaybackController {
    private val app = context.applicationContext
    private val main = CoroutineScope(scope.coroutineContext + Dispatchers.Main.immediate)
    private val mutableState = MutableStateFlow(PlaybackUiState())
    override val state = mutableState.asStateFlow()
    private var ui: PlaybackUiState
        get() = mutableState.value
        set(value) { mutableState.value = value }

    private var controller: MediaController? = null
    private var preparation: Job? = null
    private var preview: Job? = null
    private var prepared = false
    private var settings = AppSettings()
    private val settingsWrites = Mutex()
    private val trackWrites = Mutex()
    private var order = emptyList<Int>()
    private var gridTrack: Track? = null
    private var ticks = emptyList<MetronomeTick>()

    private val listener = object : Player.Listener {
        override fun onEvents(player: Player, events: Player.Events) {
            if (!prepared || player.currentMediaItem?.mediaId != ui.currentTrack?.id) return
            syncPosition(player)
            if (events.contains(Player.EVENT_PLAYBACK_STATE_CHANGED) &&
                player.playbackState == Player.STATE_ENDED && player.playWhenReady
            ) {
                if (ui.repeatMode == RepeatMode.ONE) {
                    player.seekTo(0L)
                } else {
                    move(1)
                }
            }
        }

        override fun onPlayerError(error: PlaybackException) {
            playbackFailed(error)
        }
    }

    init {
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
            PlaybackBridge.activeTempo.collect { point ->
                if (prepared && point != null && point.schedule === PlaybackBridge.tempoSchedule) {
                    ui = ui.copy(
                        activeSegmentBpm = point.bpm,
                        currentSpeed = point.parameters.speed,
                        currentPitch = point.parameters.pitch
                    )
                }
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

    private suspend fun connect(): MediaController {
        controller?.takeIf { it.isConnected }?.let { return it }
        val token = SessionToken(app, ComponentName(app, PaceBeatPlaybackService::class.java))
        val future = MediaController.Builder(app, token)
            .setApplicationLooper(Looper.getMainLooper())
            .setListener(object : MediaController.Listener {
                override fun onDisconnected(controller: MediaController) {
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

    private fun stopCurrent() {
        preparation?.cancel()
        PlaybackBridge.setTempoSchedule(null)
        prepared = false
        controller?.stop()
        controller?.clearMediaItems()
    }

    private fun load(index: Int, playWhenReady: Boolean = true) {
        stopCurrent()
        val selected = ui.queue[index]
        ui = ui.copy(
            currentIndex = index, currentTrack = selected, positionMs = 0L,
            durationMs = selected.durationMs, isPlaying = false, isBuffering = true,
            activeSegmentBpm = null, pitchLock = settings.defaultPitchLock, errorMessage = null
        )
        preparation = main.launch(Dispatchers.Main) {
            try {
                val track = trackWrites.withLock {
                    val ready = libraryStore.ensureTrackReady(selected.id).getOrThrow()
                    ensureActive()
                    replaceTrack(ready)
                    ui = ui.copy(durationMs = ready.durationMs)
                    ready
                }
                val uri = track.cachedFilePath?.takeIf { it.isNotBlank() }?.let { Uri.fromFile(File(it)) }
                    ?: Uri.parse(track.sourceUri)
                val item = MediaItem.Builder().setMediaId(track.id).setUri(uri)
                    .setMediaMetadata(MediaMetadata.Builder().setTitle(track.title).setArtist(track.artist).build())
                    .build()
                val player = connect()
                ensureActive()
                player.setMediaItem(item)
                prepared = true
                refreshPlayback()
                player.playWhenReady = playWhenReady
                player.prepare()
            } catch (error: Exception) {
                ensureActive()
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
            }
        }
    }

    private fun reconcileQueue(tracks: List<Track>) {
        val previous = ui
        if (previous.queue.isEmpty()) return
        val latest = tracks.associateBy { it.id }
        val remap = IntArray(previous.queue.size) { -1 }
        val queue = buildList {
            previous.queue.forEachIndexed { index, track ->
                val updated = latest[track.id] ?: return@forEachIndexed
                remap[index] = size
                add(updated)
            }
        }
        if (queue == previous.queue) return
        if (queue.isEmpty()) {
            stopCurrent()
            order = emptyList()
            ui = previous.copy(
                queue = emptyList(), currentIndex = -1, currentTrack = null,
                isPlaying = false, isBuffering = false, positionMs = 0L, durationMs = 0L,
                activeSegmentBpm = null, errorMessage = null
            )
            refreshPlayback()
            return
        }

        val current = remap[previous.currentIndex]
        val successor = order.asSequence().dropWhile { it != previous.currentIndex }
            .map { remap[it] }.firstOrNull { it >= 0 }
        order = order.map { remap[it] }.filter { it >= 0 }
        if (current < 0 && successor == null && previous.repeatMode != RepeatMode.ALL) {
            stopCurrent()
            ui = previous.copy(
                queue = queue, currentIndex = -1, currentTrack = null,
                isPlaying = false, isBuffering = false, positionMs = 0L, durationMs = 0L,
                activeSegmentBpm = null, errorMessage = null
            )
            refreshPlayback()
            return
        }
        val index = successor ?: order.first()
        val track = queue[index]
        ui = previous.copy(queue = queue, currentIndex = index, currentTrack = track)
        if (current < 0) {
            load(index, playWhenReady = if (prepared) controller?.playWhenReady == true else previous.isBuffering)
        } else if (track != previous.currentTrack) {
            if (track.durationMs > 0) ui = ui.copy(durationMs = track.durationMs)
            if (prepared) refreshPlayback()
        }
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
        )
    }

    private fun refreshPlayback() {
        val track = ui.currentTrack?.takeIf { prepared }
        val match = track?.let {
            bpmCalculator.computeMatchForTrack(
                it, settings.targetBpm, settings.defaultSpeedStrategy, ui.pitchLock
            )
        }
        val rebuild = track?.disableVariableTempo != gridTrack?.disableVariableTempo ||
            track !== gridTrack || ui.targetBpm != settings.targetBpm || ui.activeMode != match?.mode
        if (rebuild) {
            gridTrack = track
            ticks = if (track != null && match != null) {
                bpmCalculator.buildMetronomeTicks(track, settings.targetBpm, match.mode)
            } else emptyList()
            if (track != null && match != null) {
                DiagnosticLog.record(
                    "Player",
                    "grid title=${track.title} bpm=${track.detectedBpm} target=${settings.targetBpm} " +
                        "mode=${match.mode} speed=${match.speed} var=${track.effectiveVariableTempo} " +
                        "offset=${track.beatOffsetMs}ms half=${track.halfBeatShift} ticks=${ticks.size}"
                )
            }
        }
        val schedule = if (track?.effectiveVariableTempo == true && match != null) {
            PlaybackBridge.tempoSchedule?.takeIf { !rebuild && it.pitchLock == ui.pitchLock }
                ?: TempoSchedule(
                    segments = track.tempoSegments,
                    anchorBpm = track.detectedBpm ?: settings.targetBpm.toDouble(),
                    targetBpm = settings.targetBpm,
                    mode = match.mode,
                    pitchLock = ui.pitchLock,
                    computeLockedMatch = bpmCalculator::computeMatchWithLockedOctave
                )
        } else null
        PlaybackBridge.setTempoSchedule(schedule)
        val point = PlaybackBridge.activeTempo.value ?: schedule?.at(ui.positionMs)
        val parameters = point?.parameters ?: match?.let { PlaybackParameters(it.speed, it.pitch) }
        ui = ui.copy(
            targetBpm = settings.targetBpm, activeMode = match?.mode ?: ui.activeMode,
            activeSegmentBpm = point?.bpm ?: match?.rawBpm,
            currentSpeed = parameters?.speed ?: 1f, currentPitch = parameters?.pitch ?: 1f,
            metronomeEnabled = settings.metronomeEnabled,
            songVolume = settings.songVolume, metronomeVolume = settings.metronomeVolume
        )
        PlaybackBridge.updateConfig(
            MetronomeConfig(
                settings.metronomeEnabled, settings.songVolume, settings.metronomeVolume,
                settings.metronomeSound, settings.accentPattern, ticks
            )
        )
        val player = controller ?: return
        if (schedule == null && parameters != null && player.playbackParameters != parameters) {
            player.playbackParameters = parameters
        }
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
        player.seekTo(positionMs.coerceAtLeast(0L))
        syncPosition(player)
    }

    private fun rebuildOrder() {
        val indices = ui.queue.indices.toList()
        order = if (ui.shuffleEnabled && indices.isNotEmpty()) {
            listOf(ui.currentIndex) + (indices - ui.currentIndex).shuffled()
        } else indices
    }

    private fun move(step: Int) {
        if (order.isEmpty()) return
        val next = order.indexOf(ui.currentIndex) + step
        when {
            next in order.indices -> load(order[next])
            ui.repeatMode == RepeatMode.ALL -> load(order[next.mod(order.size)])
            step < 0 -> seekTo(0L)
        }
    }

    override fun skipNext() = action { move(1) }
    override fun skipPrevious() = action { move(-1) }

    override fun toggleShuffle() = action {
        ui = ui.copy(shuffleEnabled = !ui.shuffleEnabled)
        rebuildOrder()
    }

    override fun cycleRepeatMode() = action {
        val modes = RepeatMode.entries
        ui = ui.copy(repeatMode = modes[(ui.repeatMode.ordinal + 1) % modes.size])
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
            track, settings.targetBpm, settings.defaultSpeedStrategy, ui.pitchLock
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
    }
}
