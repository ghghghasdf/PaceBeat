package com.pacebeat.app.data.repository

import android.content.Context
import android.media.MediaMetadataRetriever
import android.net.Uri
import com.pacebeat.app.data.db.PaceBeatDao
import com.pacebeat.app.data.db.PlaylistEntity
import com.pacebeat.app.data.db.TrackAnalysisCodec
import com.pacebeat.app.data.db.toDomain
import com.pacebeat.app.data.db.toEntity
import com.pacebeat.app.data.local.LocalAudioImporter
import com.pacebeat.app.data.local.deleteArtworkIfOrphaned
import com.pacebeat.app.data.youtube.YouTubeExtractorService
import com.pacebeat.app.domain.contract.AudioFileAnalyzer
import com.pacebeat.app.domain.contract.LibraryStore
import com.pacebeat.app.domain.model.AnalysisStatus
import com.pacebeat.app.domain.model.BatchAnalysisProgress
import com.pacebeat.app.domain.model.LocalImportResult
import com.pacebeat.app.domain.model.Playlist
import com.pacebeat.app.domain.model.PlaylistRefreshResult
import com.pacebeat.app.domain.model.PlaylistWithTracks
import com.pacebeat.app.domain.model.SpeedMatchMode
import com.pacebeat.app.domain.model.Track
import com.pacebeat.app.domain.model.TrackSourceType
import java.io.File
import java.io.IOException
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

const val CURRENT_ANALYSIS_VERSION = 6

internal class PlaylistGenerations {
    private val playlistGenerations = ConcurrentHashMap<String, Long>()
    private val counter = AtomicLong()

    operator fun get(id: String): Long? = playlistGenerations[id]

    fun bump(id: String) {
        playlistGenerations[id] = counter.incrementAndGet()
    }

    fun checkCurrent(current: PlaylistEntity?, originalCreatedAtMs: Long, expectedGen: Long?) {
        check(current != null && current.createdAtMs == originalCreatedAtMs && this[current.id] == expectedGen) {
            "플레이리스트가 변경되어 업데이트를 취소했습니다."
        }
    }
}

class LibraryRepository(
    context: Context,
    private val dao: PaceBeatDao,
    private val youtubeService: YouTubeExtractorService,
    private val localImporter: LocalAudioImporter,
    private val analyzer: AudioFileAnalyzer,
    private val appScope: CoroutineScope
) : LibraryStore {
    private val cache = File(context.filesDir, "audio_cache")
    private val localAudio = File(context.filesDir, "local_audio")
    private val cacheDir = context.cacheDir
    private val trackLocks = ConcurrentHashMap<String, Mutex>()
    private fun trackLock(id: String) = trackLocks.computeIfAbsent(id) { Mutex() }
    private val deletionLock = Mutex()
    private val generations = PlaylistGenerations()
    private val reconciliation = appScope.launch(Dispatchers.IO) { dao.reconcileInterruptedStatuses() }
    private val progress = MutableStateFlow(BatchAnalysisProgress())
    private var batch: Job? = null
    private var batchPlaylistId: String? = null
    private var deletingPlaylistId: String? = null
    private val refreshingIds = mutableSetOf<String>()
    override val batchProgress = progress.asStateFlow()

    override val allTracks = dao.observeTracks().map { rows -> rows.map { it.toDomain() } }
        .flowOn(Dispatchers.Default)

    override val playlistsWithTracks = combine(
        dao.observePlaylists(), allTracks, dao.observeCrossRefs()
    ) { playlists, tracks, refs ->
        val byId = tracks.associateBy { it.id }
        val groups = refs.groupBy { it.playlistId }
        playlists.map { playlist ->
            PlaylistWithTracks(playlist.toDomain(), groups[playlist.id].orEmpty().mapNotNull { byId[it.trackId] })
        }
    }.flowOn(Dispatchers.Default)

    override fun observePlaylistWithTracks(playlistId: String) =
        playlistsWithTracks.map { playlists -> playlists.find { it.playlist.id == playlistId } }

    override suspend fun getTrackById(trackId: String) = dao.getTrack(trackId)?.toDomain()

    private suspend fun <T> result(block: suspend () -> T): Result<T> = try {
        Result.success(withContext(Dispatchers.IO) { block() })
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Result.failure(e)
    }

    override suspend fun importYouTubeUrl(url: String) = result {
        val (playlist, tracks) = youtubeService.fetchPlaylistOrVideo(url)
        saveImport(playlist, tracks)
        playlist
    }

    private suspend fun saveImport(playlist: Playlist, tracks: List<Track>) = deletionLock.withLock {
        withContext(NonCancellable) {
            dao.saveCollection(playlist.toEntity(), tracks.map { it.toEntity() })
            generations.bump(playlist.id)
        }
    }

    override suspend fun refreshYouTubePlaylist(playlistId: String) = result {
        val unavailable = "업데이트할 수 없는 플레이리스트입니다."
        val (sourceUrl, originalCreatedAtMs, expectedGen) = deletionLock.withLock {
            val existing = checkNotNull(dao.getPlaylist(playlistId)) { unavailable }
            val url = existing.sourceUrl
            check(!existing.isLocalCollection && !url.isNullOrBlank()) { unavailable }
            Triple(url, existing.createdAtMs, generations[playlistId])
        }
        synchronized(this@LibraryRepository) {
            check(!(batch?.isCompleted == false && batchPlaylistId == playlistId)) {
                "분석 중인 플레이리스트는 완료 후 업데이트해 주세요."
            }
            check(refreshingIds.add(playlistId)) { "이미 업데이트 중인 플레이리스트입니다." }
        }
        try {
            val snapshot = youtubeService.fetchPlaylistSnapshot(sourceUrl)
            val fetched = snapshot.collection
            val updated = fetched.playlist.copy(id = playlistId, sourceUrl = sourceUrl)
            deletionLock.withLock {
                generations.checkCurrent(dao.getPlaylist(playlistId), originalCreatedAtMs, expectedGen)
                val previousIds = dao.trackIds(playlistId).toSet()
                val newIds = fetched.tracks.map { it.id }.toSet()
                val added = (newIds - previousIds).size
                val candidateRemovedIds = if (snapshot.isComplete) previousIds.filterNot { it in newIds } else emptyList()
                removeFiles(candidateRemovedIds) {
                    dao.replaceCollectionAndDeleteOrphans(
                        updated.toEntity(), fetched.tracks.map { it.toEntity() }, pruneRemoved = snapshot.isComplete
                    ).also { generations.bump(playlistId) }
                }
                val removed = candidateRemovedIds.size
                PlaylistRefreshResult(updated, added, removed, previousIds.size + added - removed)
            }
        } finally {
            synchronized(this@LibraryRepository) { refreshingIds.remove(playlistId) }
        }
    }

    override suspend fun importLocalAudioUris(uris: List<String>, playlistName: String) = result {
        require(uris.isNotEmpty()) { "음원을 선택하세요." }
        val playlist = Playlist(
            id = "local_${UUID.nameUUIDFromBytes(playlistName.toByteArray())}",
            name = playlistName, isLocalCollection = true, createdAtMs = System.currentTimeMillis()
        )
        val tracks = mutableListOf<Track>()
        val failed = mutableListOf<String>()
        try {
            uris.distinct().forEach { uriString ->
                currentCoroutineContext().ensureActive()
                val uri = Uri.parse(uriString)
                try {
                    tracks += localImporter.importAudio(uri)
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    failed += runCatching { localImporter.displayName(uri) }.getOrDefault("알 수 없는 파일")
                }
            }
            check(tracks.isNotEmpty()) {
                val names = failed.take(2).joinToString(", ")
                if (names.isNotBlank()) "선택한 음원을 읽을 수 없습니다 ($names)."
                else "선택한 음원을 읽을 수 없습니다. 파일과 접근 권한을 확인하세요."
            }
            saveImport(playlist, tracks)
            LocalImportResult(tracks.toList(), failed.toList())
        } catch (e: Exception) {
            tracks.forEach {
                deleteArtworkIfOrphaned(cacheDir, it.id) { false }
                it.cachedFilePath?.let { path -> File(path).delete() }
            }
            throw e
        }
    }

    override suspend fun deletePlaylist(playlistId: String) = withContext(Dispatchers.IO) {
        deletionLock.withLock {
            val job = synchronized(this@LibraryRepository) {
                deletingPlaylistId = playlistId
                batch.takeIf { batchPlaylistId == playlistId }
            }
            try {
                job?.cancelAndJoin()
                synchronized(this@LibraryRepository) {
                    if (job != null && batch === job) progress.value = BatchAnalysisProgress()
                }
                removeFiles(dao.trackIds(playlistId)) {
                    dao.deletePlaylistAndOrphans(playlistId).also { generations.bump(playlistId) }
                }
            } finally {
                synchronized(this@LibraryRepository) { deletingPlaylistId = null }
            }
        }
    }

    override suspend fun removeTrackFromPlaylist(playlistId: String, trackId: String) =
        withContext(Dispatchers.IO) {
            deletionLock.withLock {
                removeFiles(listOf(trackId)) { listOfNotNull(dao.removeTrackFromPlaylist(playlistId, trackId)) }
            }
        }

    override suspend fun deleteTrack(trackId: String) = withContext(Dispatchers.IO) {
        deletionLock.withLock {
            removeFiles(listOf(trackId)) { listOfNotNull(dao.deleteTrackAndGetPath(trackId)) }
        }
    }

    private suspend fun removeFiles(ids: List<String>, deleteRows: suspend () -> List<String>) {
        val locks = ids.map(::trackLock)
        val held = mutableListOf<Mutex>()
        try {
            // Never hold another song's lock while waiting for an active download.
            while (true) {
                for (lock in locks) {
                    if (!lock.tryLock()) break
                    held.add(lock)
                }
                if (held.size == locks.size) break
                val busy = locks[held.size]
                held.forEach { it.unlock() }
                held.clear()
                busy.withLock { }
            }
            withContext(NonCancellable) {
                val failed = deleteRows().map(::File).filter {
                    (it.parentFile == cache || it.parentFile == localAudio) && it.isFile && !it.delete()
                }
                ids.forEach { id ->
                    deleteArtworkIfOrphaned(cacheDir, id) { dao.getTrack(id) != null }
                }
                if (failed.isNotEmpty()) throw IOException("일부 음원 파일을 삭제할 수 없습니다.")
            }
        } finally {
            held.forEach { it.unlock() }
        }
    }

    @Synchronized
    override fun startBatchCacheAndAnalyze(playlistId: String) {
        if (batch?.isCompleted == false || deletingPlaylistId == playlistId || playlistId in refreshingIds) return
        batchPlaylistId = playlistId
        batch = appScope.launch(Dispatchers.IO) {
            progress.value = BatchAnalysisProgress(isRunning = true, playlistId = playlistId)
            try {
                val ids = dao.trackIds(playlistId)
                progress.update { it.copy(totalTracks = ids.size) }
                for (id in ids) {
                    currentCoroutineContext().ensureActive()
                    val ready = prepare(id) { title, stage ->
                        progress.update { it.copy(currentTrackTitle = title, currentStage = stage) }
                    }
                    progress.update {
                        it.copy(
                            completedTracks = it.completedTracks + 1,
                            failedTracks = it.failedTracks + if (ready.isFailure) 1 else 0
                        )
                    }
                }
            } finally {
                progress.update { it.copy(isRunning = false, currentTrackTitle = "", currentStage = "") }
            }
        }
    }

    @Synchronized
    override fun cancelBatchAnalysis() {
        batch?.cancel()
    }

    override suspend fun ensureTrackReady(trackId: String) = prepare(trackId) { _, _ -> }

    private fun needsReanalysis(track: Track, file: File?): Boolean {
        if (!track.isAnalyzed || track.analysisVersion < CURRENT_ANALYSIS_VERSION) return true
        val analyzedEnd = maxOf(
            track.tempoSegments.lastOrNull()?.endMs ?: 0L,
            track.beatsMs.lastOrNull() ?: 0L
        )
        if (track.durationMs > 0L && analyzedEnd < track.durationMs - 15_000L) return true
        if (file != null && track.durationMs in 715_000L..725_000L) {
            val actualDuration = readFileDurationMs(file)
            if (actualDuration != null && actualDuration > track.durationMs + 5_000L) return true
        }
        return false
    }

    private fun readFileDurationMs(file: File): Long? {
        val retriever = MediaMetadataRetriever()
        return try {
            retriever.setDataSource(file.absolutePath)
            retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull()
        } catch (_: Exception) {
            null
        } finally {
            retriever.release()
        }
    }

    private suspend fun prepare(id: String, stage: (String, String) -> Unit): Result<Track> = result {
        reconciliation.join()
        trackLock(id).withLock {
            val track = checkNotNull(getTrackById(id)) { "곡을 찾을 수 없습니다." }
            var file = track.cachedFilePath?.let(::File)?.takeIf { it.isFile && it.length() > 0 }
            if (file != null && !needsReanalysis(track, file)) return@withLock track
            try {
                if (file == null) {
                    if (track.isCached) dao.updateCachedPath(id, null)
                    stage(track.title, "다운로드 중...")
                    dao.updateStatus(id, AnalysisStatus.DOWNLOADING, null)
                    file = when (track.sourceType) {
                        TrackSourceType.YOUTUBE -> youtubeService.downloadAudioToCache(track.sourceUri, cache, id)
                        TrackSourceType.LOCAL -> {
                            val restored = try {
                                localImporter.importAudio(Uri.parse(track.sourceUri), track.id)
                            } catch (e: Exception) {
                                throw IOException("원본 음원을 열 수 없습니다. 파일을 다시 추가하세요.", e)
                            }
                            File(checkNotNull(restored.cachedFilePath))
                        }
                    }
                    withContext(NonCancellable) { dao.updateCachedPath(id, file.absolutePath) }
                }
                if (!needsReanalysis(track, file)) {
                    dao.updateStatus(id, AnalysisStatus.READY, null)
                } else {
                    stage(track.title, "박자 분석 중...")
                    dao.updateStatus(id, AnalysisStatus.ANALYZING, null)
                    val analysis = analyzer.analyzeFile(file.absolutePath)
                    currentCoroutineContext().ensureActive()
                    dao.updateAnalysis(
                        id, analysis.detectedBpm, analysis.isVariableTempo, analysis.tempoVariancePercent,
                        TrackAnalysisCodec.encodeBeats(analysis.beatsMs),
                        TrackAnalysisCodec.encodeSegments(analysis.tempoSegments), analysis.durationMs,
                        CURRENT_ANALYSIS_VERSION
                    )
                }
                checkNotNull(getTrackById(id))
            } catch (e: CancellationException) {
                withContext(NonCancellable) {
                    val status = if (track.isAnalyzed) AnalysisStatus.READY else AnalysisStatus.PENDING
                    dao.updateStatus(id, status, null)
                }
                throw e
            } catch (e: Exception) {
                dao.updateStatus(id, AnalysisStatus.ERROR, e.message ?: "음원 준비 실패")
                throw e
            }
        }
    }

    override suspend fun updateTrackPreferredMode(trackId: String, mode: SpeedMatchMode?) =
        dao.updatePreferredMode(trackId, mode)

    override suspend fun updateTrackDisableVariableTempo(trackId: String, disabled: Boolean) =
        dao.updateDisableVariableTempo(trackId, disabled)

    override suspend fun updateTrackBeatAdjustment(trackId: String, beatOffsetMs: Int, halfBeatShift: Boolean) =
        dao.updateBeatAdjustment(trackId, beatOffsetMs, halfBeatShift)

    override suspend fun resetTrackToOriginalAnalysis(trackId: String) = dao.resetAdjustments(trackId)

    override suspend fun getAudioCacheSizeBytes() = withContext(Dispatchers.IO) {
        val local = dao.localPaths().toSet()
        cache.listFiles().orEmpty().filter { it.isFile && it.absolutePath !in local }.sumOf { it.length() }
    }

    override suspend fun clearAudioCache() = withContext(Dispatchers.IO) {
        deletionLock.withLock {
            val files = if (cache.exists()) cache.listFiles() ?: throw IOException("캐시를 열 수 없습니다.")
                else emptyArray()
            val local = dao.localPaths().toSet()
            var failed = false
            for (file in files.toSet() + dao.cachedPaths().map(::File)) {
                if (file.parentFile != cache || file.absolutePath in local) continue
                trackLock(file.nameWithoutExtension).withLock {
                    withContext(NonCancellable) {
                        if (file.isFile && !file.delete()) failed = true
                        if (!file.exists()) dao.clearCachedPath(file.absolutePath)
                    }
                }
            }
            if (failed) throw IOException("일부 캐시 파일을 삭제할 수 없습니다.")
        }
    }
}
