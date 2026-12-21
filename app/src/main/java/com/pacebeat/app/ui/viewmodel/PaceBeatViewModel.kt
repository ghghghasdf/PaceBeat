package com.pacebeat.app.ui.viewmodel

import android.content.Context
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.pacebeat.app.domain.contract.*
import com.pacebeat.app.domain.log.DiagnosticLog
import com.pacebeat.app.domain.model.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

class PaceBeatViewModel(
    private val settingsStore: SettingsStore,
    private val libraryStore: LibraryStore,
    playbackController: PlaybackController,
    private val bpmCalculator: BpmMatchCalculator,
    private val appUpdater: AppUpdater,
    private val diagnosticContext: Context? = null
) : ViewModel(), PlaybackController by playbackController {
    val settings = settingsStore.settings.stateIn(viewModelScope, SharingStarted.Eagerly, AppSettings())
    val playlistsWithTracks = libraryStore.playlistsWithTracks
        .stateIn(viewModelScope, SharingStarted.Lazily, emptyList())
    val allTracks = libraryStore.allTracks.stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())
    val batchProgress = libraryStore.batchProgress
    private val refreshingIds = MutableStateFlow<Set<String>>(emptySet())
    val refreshingPlaylistIds: StateFlow<Set<String>> = refreshingIds.asStateFlow()
    val playbackState = playbackController.state
    val updateState = appUpdater.state
    val currentVersionName = appUpdater.currentVersionName

    private val cacheBytes = MutableStateFlow(0L)
    val cacheSizeBytes = cacheBytes.asStateFlow()
    private val message = MutableStateFlow<String?>(null)
    val uiMessage = message.asStateFlow()
    private val importing = MutableStateFlow(false)
    val isImportingYouTube = importing.asStateFlow()

    private val cacheRefresh = Mutex()

    init {
        appUpdater.checkForUpdates(silent = true)
        batchProgress
            .distinctUntilChangedBy { it.completedTracks to it.isRunning }
            .onEach { refreshCacheSize() }
            .launchIn(viewModelScope)
        libraryStore.allTracks
            .map { tracks -> tracks.mapNotNull { it.cachedFilePath }.toSet() }
            .distinctUntilChanged()
            .onEach { refreshCacheSize() }
            .launchIn(viewModelScope)
    }

    private fun perform(fallback: String, action: suspend () -> Unit) {
        viewModelScope.launch {
            try {
                action()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                message.value = e.message?.trim()?.takeIf { it.isNotBlank() && it.length <= 160 } ?: fallback
            }
        }
    }

    fun consumeMessage() { message.value = null }
    fun notifyMessage(text: String) { message.value = text }

    fun buildDiagnosticReport(): String = DiagnosticLog.exportReport(
        appVersion = currentVersionName,
        settings = settings.value,
        playback = playbackState.value,
        allTracks = allTracks.value,
        context = diagnosticContext
    )

    fun checkForUpdates() = appUpdater.checkForUpdates()
    fun downloadAndInstallUpdate(release: AppReleaseInfo) = appUpdater.downloadAndInstall(release)
    fun retryPendingInstall() = appUpdater.retryPendingInstall()
    fun dismissUpdateDialog() = appUpdater.dismissUpdateDialog()
    fun openUnknownSourcesSettings() = appUpdater.openUnknownSourcesSettings()

    fun importYouTubeUrl(url: String, onSuccess: () -> Unit = {}) {
        if (url.isBlank() || !importing.compareAndSet(false, true)) return
        perform("유튜브 가져오기 실패 · URL과 공개 설정을 확인해 주세요") {
            try {
                val playlist = libraryStore.importYouTubeUrl(url.trim()).getOrThrow()
                message.value = "${playlist.name} 추가 완료"
                onSuccess()
            } finally {
                importing.value = false
            }
        }
    }

    fun importLocalUris(uris: List<String>) {
        if (uris.isEmpty()) return
        perform("음원을 가져오지 못했습니다") {
            val distinctUris = uris.distinct()
            val result = libraryStore.importLocalAudioUris(distinctUris).getOrThrow()
            val summary = "내 음원 ${result.tracks.size}곡 추가 완료"
            message.value = if (result.failedFileNames.isNotEmpty()) {
                val preview = result.failedFileNames.take(2).joinToString(", ")
                val extra = result.failedFileNames.size - minOf(2, result.failedFileNames.size)
                val failedText = if (extra > 0) "$preview 외 ${extra}곡" else preview
                "$summary · 건너뜀: $failedText"
            } else {
                summary
            }
        }
    }

    fun refreshYouTubePlaylist(playlistId: String) {
        refreshingIds.update { ids ->
            if (playlistId in ids) return
            ids + playlistId
        }
        perform("플레이리스트를 업데이트하지 못했습니다") {
            try {
                val (playlist, added, removed) = libraryStore.refreshYouTubePlaylist(playlistId).getOrThrow()
                if (removed > 0) refreshCacheSize()
                val name = "‘${playlist.name}’"
                message.value = when {
                    added > 0 && removed > 0 -> "$name 업데이트 완료 · ${added}곡 추가, ${removed}곡 제거"
                    added > 0 -> "$name 업데이트 완료 · 새 곡 ${added}곡 추가"
                    removed > 0 -> "$name 업데이트 완료 · ${removed}곡 제거"
                    else -> "${name}은 이미 최신 상태입니다"
                }
            } finally {
                refreshingIds.update { it - playlistId }
            }
        }
    }

    fun deletePlaylist(id: String) = perform("플레이리스트를 삭제하지 못했습니다") {
        libraryStore.deletePlaylist(id)
        refreshCacheSize()
    }

    fun removeTrackFromPlaylist(playlistId: String, trackId: String) = perform("곡을 제거하지 못했습니다") {
        libraryStore.removeTrackFromPlaylist(playlistId, trackId)
        refreshCacheSize()
    }

    fun startBatchCacheAndAnalyze(id: String) = libraryStore.startBatchCacheAndAnalyze(id)
    fun cancelBatchAnalysis() = libraryStore.cancelBatchAnalysis()

    fun refreshCacheSize() = perform("캐시 용량을 확인하지 못했습니다") {
        cacheRefresh.withLock {
            cacheBytes.value = withContext(Dispatchers.IO) { libraryStore.getAudioCacheSizeBytes() }
        }
    }

    fun clearCache() = perform("캐시를 비우지 못했습니다") {
        withContext(Dispatchers.IO) { libraryStore.clearAudioCache() }
        refreshCacheSize()
        message.value = "오디오 캐시를 비웠습니다"
    }

    fun updateDefaultSpeedStrategy(strategy: DefaultSpeedStrategy) = perform("배속 설정 저장 실패") {
        settingsStore.updateDefaultSpeedStrategy(strategy)
    }

    fun updateDefaultPitchLock(enabled: Boolean) = perform("피치 설정 저장 실패") {
        settingsStore.updateDefaultPitchLock(enabled)
    }

    fun updateMetronomeSound(sound: MetronomeSound) {
        previewMetronomeSound(sound)
        perform("메트로놈 사운드 저장 실패") { settingsStore.updateMetronomeSound(sound) }
    }

    fun updateAccentPattern(pattern: AccentPattern) = perform("강박 패턴 저장 실패") {
        settingsStore.updateAccentPattern(pattern)
    }

    fun displayMatch(state: PlaybackUiState): BpmMatchComputation? {
        val track = state.currentTrack ?: return null
        if (track.detectedBpm == null) return null
        return bpmCalculator.computeMatchForTrack(
            track, state.targetBpm, settings.value.defaultSpeedStrategy, state.pitchLock, state.positionMs
        )
    }

    class Factory(
        private val settingsStore: SettingsStore,
        private val libraryStore: LibraryStore,
        private val playbackController: PlaybackController,
        private val bpmCalculator: BpmMatchCalculator,
        private val appUpdater: AppUpdater,
        private val diagnosticContext: Context? = null
    ) : ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST")
        override fun <T : ViewModel> create(modelClass: Class<T>): T {
            require(modelClass.isAssignableFrom(PaceBeatViewModel::class.java))
            return PaceBeatViewModel(
                settingsStore, libraryStore, playbackController, bpmCalculator, appUpdater, diagnosticContext
            ) as T
        }
    }
}
