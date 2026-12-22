package com.pacebeat.app.domain.model

import kotlinx.serialization.Serializable

enum class TrackSourceType {
    YOUTUBE,
    LOCAL
}

enum class AnalysisStatus {
    PENDING,
    DOWNLOADING,
    ANALYZING,
    READY,
    ERROR
}

enum class SpeedMatchMode {
    /** Fast (>= 1.0x): targetBpm / normalizedBpm; 1 tick per normalized beat */
    MATCH_180,
    /** Half (<= 1.0x): (targetBpm / 2) / normalizedBpm; 2 ticks per normalized beat */
    MATCH_90
}

enum class DefaultSpeedStrategy {
    /** Always start in MATCH_180 (>= 1.0x) */
    FAST_FIRST,
    /** Pick MATCH_180 or MATCH_90 whichever speed ratio is closer to 1.0x */
    NATURAL_CLOSEST
}

enum class MetronomeSound {
    WOODBLOCK,
    ELECTRONIC_TICK,
    RIMSHOT
}

enum class AccentPattern {
    /** All ticks uniform at target BPM */
    UNIFORM_180,
    /** 2-beat alternating left/right foot accent */
    TWO_BEAT_LR,
    /** 4-beat strong downbeat accent */
    FOUR_BEAT_ACCENT
}

enum class RepeatMode {
    OFF,
    ALL,
    ONE
}

@Serializable
data class TempoSegment(
    val startMs: Long,
    val endMs: Long,
    val bpm: Double
)

@Serializable
data class BeatAnalysisResult(
    val detectedBpm: Double,
    val beatsMs: List<Long>,
    val tempoSegments: List<TempoSegment>,
    val isVariableTempo: Boolean,
    val tempoVariancePercent: Double,
    val durationMs: Long
)

data class Track(
    val id: String,
    val title: String,
    val artist: String,
    val sourceType: TrackSourceType,
    val sourceUri: String,
    val thumbnailUrl: String? = null,
    val durationMs: Long = 0L,
    val cachedFilePath: String? = null,
    val analysisStatus: AnalysisStatus = AnalysisStatus.PENDING,
    val analysisError: String? = null,
    val detectedBpm: Double? = null,
    val isVariableTempo: Boolean = false,
    val tempoVariancePercent: Double = 0.0,
    val beatsMs: List<Long> = emptyList(),
    val tempoSegments: List<TempoSegment> = emptyList(),
    /** Per-track override; null means follow global DefaultSpeedStrategy */
    val preferredMatchMode: SpeedMatchMode? = null,
    /** Per-track beat phase fine-tune offset in milliseconds */
    val beatOffsetMs: Int = 0,
    /** Per-track half-beat (+1/2) shift toggle */
    val halfBeatShift: Boolean = false,
    /** When true, ignore variable-tempo segments and keep a single fixed BPM */
    val disableVariableTempo: Boolean = false,
    /** Analyzer algorithm revision used to compute stored beats/segments */
    val analysisVersion: Int = 0,
    val addedAtMs: Long = 0L
) {
    val isCached: Boolean
        get() = !cachedFilePath.isNullOrBlank()

    val isAnalyzed: Boolean
        get() = analysisStatus == AnalysisStatus.READY && detectedBpm != null

    val effectiveVariableTempo: Boolean
        get() = isVariableTempo && !disableVariableTempo && tempoSegments.size >= 2
}

data class Playlist(
    val id: String,
    val name: String,
    val sourceUrl: String? = null,
    val isLocalCollection: Boolean = false,
    val thumbnailUrl: String? = null,
    val createdAtMs: Long = 0L
)

data class PlaylistWithTracks(
    val playlist: Playlist,
    val tracks: List<Track>
)

data class LocalImportResult(
    val tracks: List<Track>,
    val failedFileNames: List<String> = emptyList()
)

data class PlaylistRefreshResult(
    val playlist: Playlist,
    val addedCount: Int,
    val removedCount: Int,
    val totalCount: Int
)

data class AppSettings(
    val targetBpm: Int = 180,
    val defaultSpeedStrategy: DefaultSpeedStrategy = DefaultSpeedStrategy.FAST_FIRST,
    val defaultPitchLock: Boolean = true,
    val metronomeEnabled: Boolean = true,
    val songVolume: Float = 0.85f,
    val metronomeVolume: Float = 0.75f,
    val metronomeSound: MetronomeSound = MetronomeSound.WOODBLOCK,
    val accentPattern: AccentPattern = AccentPattern.TWO_BEAT_LR
)

data class BpmMatchComputation(
    val rawBpm: Double,
    val normalizedBpm: Double,
    /** Power of two k where normalizedBpm = rawBpm * 2^k */
    val octaveExponent: Int,
    val mode: SpeedMatchMode,
    val speed: Float,
    val pitch: Float,
    val targetBpm: Int
)

data class SegmentPlaybackSpec(
    val startMs: Long,
    val endMs: Long,
    val rawBpm: Double,
    val normalizedBpm: Double,
    val octaveExponent: Int,
    /** Effective runner metronome ticks per raw song beat (e.g., 0.5, 1.0, 2.0). */
    val ticksPerRawBeat: Double,
    val speed: Float,
    val pitch: Float
)

data class TrackPlaybackPlan(
    val mode: SpeedMatchMode,
    val targetBpm: Int,
    val pitchLock: Boolean,
    val segments: List<SegmentPlaybackSpec>,
    val ticks: List<MetronomeTick>
)

data class MetronomeTick(
    val mediaTimeUs: Long,
    /** True for primary song beat, false for half-beat subdivision tick in MATCH_90 */
    val isPrimaryBeat: Boolean,
    val tickIndex: Int
)

data class MetronomeConfig(
    val enabled: Boolean = true,
    val songVolume: Float = 0.85f,
    val metronomeVolume: Float = 0.75f,
    val sound: MetronomeSound = MetronomeSound.WOODBLOCK,
    val accentPattern: AccentPattern = AccentPattern.TWO_BEAT_LR,
    val ticks: List<MetronomeTick> = emptyList(),
    val targetBpm: Int = 0
)

data class BatchAnalysisProgress(
    val isRunning: Boolean = false,
    val playlistId: String? = null,
    val totalTracks: Int = 0,
    val completedTracks: Int = 0,
    val failedTracks: Int = 0,
    val currentTrackTitle: String = "",
    val currentStage: String = ""
)

data class PlaybackUiState(
    val currentTrack: Track? = null,
    val queue: List<Track> = emptyList(),
    val currentIndex: Int = -1,
    val isPlaying: Boolean = false,
    val isBuffering: Boolean = false,
    val positionMs: Long = 0L,
    val durationMs: Long = 0L,
    val targetBpm: Int = 180,
    val activeMode: SpeedMatchMode = SpeedMatchMode.MATCH_180,
    val currentSpeed: Float = 1.0f,
    val currentPitch: Float = 1.0f,
    val pitchLock: Boolean = true,
    val activeSegmentBpm: Double? = null,
    val metronomeEnabled: Boolean = true,
    val songVolume: Float = 0.85f,
    val metronomeVolume: Float = 0.75f,
    val shuffleEnabled: Boolean = false,
    val repeatMode: RepeatMode = RepeatMode.OFF,
    val errorMessage: String? = null
)

data class AppReleaseInfo(
    val versionTag: String,
    val title: String,
    val releaseNotes: String,
    val apkDownloadUrl: String,
    val apkSizeBytes: Long,
    val htmlUrl: String
)

sealed interface UpdateUiState {
    data object Idle : UpdateUiState
    data object Checking : UpdateUiState
    data class UpToDate(val currentVersion: String) : UpdateUiState
    data class Available(val release: AppReleaseInfo, val dismissed: Boolean = false) : UpdateUiState
    data class Downloading(val release: AppReleaseInfo, val progress: Float) : UpdateUiState
    data class ReadyToInstall(val release: AppReleaseInfo, val apkFilePath: String) : UpdateUiState
    data class PermissionRequired(val release: AppReleaseInfo, val apkFilePath: String) : UpdateUiState
    data class Error(val message: String) : UpdateUiState
}
