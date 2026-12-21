package com.pacebeat.app.domain.contract

import com.pacebeat.app.domain.model.AccentPattern
import com.pacebeat.app.domain.model.AppReleaseInfo
import com.pacebeat.app.domain.model.AppSettings
import com.pacebeat.app.domain.model.BatchAnalysisProgress
import com.pacebeat.app.domain.model.BeatAnalysisResult
import com.pacebeat.app.domain.model.BpmMatchComputation
import com.pacebeat.app.domain.model.DefaultSpeedStrategy
import com.pacebeat.app.domain.model.LocalImportResult
import com.pacebeat.app.domain.model.MetronomeSound
import com.pacebeat.app.domain.model.MetronomeTick
import com.pacebeat.app.domain.model.PlaybackUiState
import com.pacebeat.app.domain.model.Playlist
import com.pacebeat.app.domain.model.PlaylistRefreshResult
import com.pacebeat.app.domain.model.PlaylistWithTracks
import com.pacebeat.app.domain.model.SpeedMatchMode
import com.pacebeat.app.domain.model.Track
import com.pacebeat.app.domain.model.TrackPlaybackPlan
import com.pacebeat.app.domain.model.UpdateUiState
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow

interface AudioFileAnalyzer {
    suspend fun analyzeFile(filePath: String): BeatAnalysisResult
}

interface BpmMatchCalculator {
    fun normalizeBpm(rawBpm: Double, targetBpm: Int): Pair<Double, Int>

    fun resolveDefaultMode(
        rawBpm: Double,
        targetBpm: Int,
        strategy: DefaultSpeedStrategy
    ): SpeedMatchMode

    fun computeMatch(
        rawBpm: Double,
        targetBpm: Int,
        mode: SpeedMatchMode,
        pitchLock: Boolean
    ): BpmMatchComputation

    fun computeMatchWithLockedOctave(
        rawBpm: Double,
        anchorBpm: Double,
        targetBpm: Int,
        mode: SpeedMatchMode,
        pitchLock: Boolean
    ): BpmMatchComputation

    fun computeMatchForTrack(
        track: Track,
        targetBpm: Int,
        strategy: DefaultSpeedStrategy,
        pitchLock: Boolean,
        positionMs: Long = 0L
    ): BpmMatchComputation

    fun bpmAtPosition(track: Track, positionMs: Long): Double

    fun buildMetronomeTicks(
        track: Track,
        targetBpm: Int,
        mode: SpeedMatchMode
    ): List<MetronomeTick>

    fun buildPlaybackPlan(
        track: Track,
        targetBpm: Int,
        strategy: DefaultSpeedStrategy,
        pitchLock: Boolean
    ): TrackPlaybackPlan
}

interface SettingsStore {
    val settings: Flow<AppSettings>
    suspend fun updateTargetBpm(bpm: Int)
    suspend fun updateDefaultSpeedStrategy(strategy: DefaultSpeedStrategy)
    suspend fun updateDefaultPitchLock(enabled: Boolean)
    suspend fun updateMetronomeEnabled(enabled: Boolean)
    suspend fun updateSongVolume(volume: Float)
    suspend fun updateMetronomeVolume(volume: Float)
    suspend fun updateMetronomeSound(sound: MetronomeSound)
    suspend fun updateAccentPattern(pattern: AccentPattern)
}

interface LibraryStore {
    val playlistsWithTracks: Flow<List<PlaylistWithTracks>>
    val allTracks: Flow<List<Track>>
    val batchProgress: StateFlow<BatchAnalysisProgress>

    fun observePlaylistWithTracks(playlistId: String): Flow<PlaylistWithTracks?>
    suspend fun getTrackById(trackId: String): Track?
    suspend fun importYouTubeUrl(url: String): Result<Playlist>
    suspend fun refreshYouTubePlaylist(playlistId: String): Result<PlaylistRefreshResult>
    suspend fun importLocalAudioUris(
        uris: List<String>,
        playlistName: String = "내 음원"
    ): Result<LocalImportResult>

    suspend fun deletePlaylist(playlistId: String)
    suspend fun removeTrackFromPlaylist(playlistId: String, trackId: String)
    suspend fun deleteTrack(trackId: String)
    fun startBatchCacheAndAnalyze(playlistId: String)
    fun cancelBatchAnalysis()
    suspend fun ensureTrackReady(trackId: String): Result<Track>
    suspend fun updateTrackPreferredMode(trackId: String, mode: SpeedMatchMode?)
    suspend fun updateTrackDisableVariableTempo(trackId: String, disabled: Boolean)
    suspend fun updateTrackBeatAdjustment(
        trackId: String,
        beatOffsetMs: Int,
        halfBeatShift: Boolean
    )

    suspend fun resetTrackToOriginalAnalysis(trackId: String)
    suspend fun getAudioCacheSizeBytes(): Long
    suspend fun clearAudioCache()
}

interface PlaybackController {
    val state: StateFlow<PlaybackUiState>

    fun playTracks(tracks: List<Track>, startIndex: Int)
    fun togglePlayPause()
    fun seekTo(positionMs: Long)
    fun skipNext()
    fun skipPrevious()
    fun toggleShuffle()
    fun cycleRepeatMode()
    fun setTargetBpm(bpm: Int)
    fun adjustTargetBpm(delta: Int)
    fun toggleSpeedMatchMode()
    fun togglePitchLock()
    fun toggleMetronome()
    fun setSongVolume(volume: Float)
    fun setMetronomeVolume(volume: Float)
    fun shiftHalfBeat()
    fun adjustBeatOffsetMs(deltaMs: Int)
    fun toggleVariableTempoForCurrentTrack()
    fun resetCurrentTrackAnalysisAdjustments()
    fun previewMetronomeSound(sound: MetronomeSound)
    fun clearError()
}

interface AppUpdater {
    val currentVersionName: String
    val state: StateFlow<UpdateUiState>
    fun checkForUpdates(silent: Boolean = false)
    fun downloadAndInstall(release: AppReleaseInfo)
    fun retryPendingInstall()
    fun dismissUpdateDialog()
    fun openUnknownSourcesSettings()
}
