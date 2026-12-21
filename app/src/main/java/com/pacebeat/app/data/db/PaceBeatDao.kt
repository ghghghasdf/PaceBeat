package com.pacebeat.app.data.db

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Transaction
import androidx.room.Upsert
import com.pacebeat.app.domain.model.AnalysisStatus
import com.pacebeat.app.domain.model.SpeedMatchMode
import kotlinx.coroutines.flow.Flow

private suspend fun PaceBeatDao.writeCollection(
    playlist: PlaylistEntity,
    tracks: List<TrackEntity>,
    ids: Set<String>
) {
    val previous = getPlaylist(playlist.id)
    upsertPlaylist(playlist.copy(createdAtMs = previous?.createdAtMs ?: playlist.createdAtMs))
    insertTracks(tracks)
    deleteCrossRefs(playlist.id)
    upsertCrossRefs(ids.mapIndexed { position, id -> PlaylistTrackCrossRef(playlist.id, id, position) })
}

@Dao
interface PaceBeatDao {
    @Query("SELECT * FROM playlists ORDER BY createdAtMs DESC")
    fun observePlaylists(): Flow<List<PlaylistEntity>>

    @Query("SELECT * FROM tracks ORDER BY addedAtMs DESC")
    fun observeTracks(): Flow<List<TrackEntity>>

    @Query("SELECT * FROM playlist_tracks ORDER BY position")
    fun observeCrossRefs(): Flow<List<PlaylistTrackCrossRef>>

    @Query("SELECT * FROM tracks WHERE id = :id")
    suspend fun getTrack(id: String): TrackEntity?

    @Query("SELECT * FROM playlists WHERE id = :id")
    suspend fun getPlaylist(id: String): PlaylistEntity?

    @Query("SELECT trackId FROM playlist_tracks WHERE playlistId = :id ORDER BY position")
    suspend fun trackIds(id: String): List<String>

    @Upsert
    suspend fun upsertPlaylist(playlist: PlaylistEntity)

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertTracks(tracks: List<TrackEntity>)

    @Upsert
    suspend fun upsertCrossRefs(refs: List<PlaylistTrackCrossRef>)

    @Transaction
    suspend fun saveCollection(playlist: PlaylistEntity, tracks: List<TrackEntity>) {
        val existing = if (playlist.isLocalCollection) trackIds(playlist.id) else emptyList()
        writeCollection(playlist, tracks, tracks.mapTo(existing.toMutableSet()) { it.id })
    }

    @Transaction
    suspend fun replaceCollectionAndDeleteOrphans(
        playlist: PlaylistEntity,
        tracks: List<TrackEntity>,
        pruneRemoved: Boolean
    ): List<String> {
        val previousIds = trackIds(playlist.id)
        val finalIds = if (pruneRemoved) linkedSetOf<String>() else previousIds.toMutableSet()
        tracks.mapTo(finalIds) { it.id }
        writeCollection(playlist, tracks, finalIds)
        return if (pruneRemoved) deleteOrphanTracks(previousIds.filterNot { it in finalIds }) else emptyList()
    }

    @Query("UPDATE tracks SET analysisStatus = :status, analysisError = :error WHERE id = :id")
    suspend fun updateStatus(id: String, status: AnalysisStatus, error: String?)

    @Query("""
        UPDATE tracks SET analysisStatus = CASE WHEN detectedBpm IS NULL THEN 'PENDING' ELSE 'READY' END,
        analysisError = NULL WHERE analysisStatus IN ('DOWNLOADING', 'ANALYZING')
    """)
    suspend fun reconcileInterruptedStatuses()

    @Query("UPDATE tracks SET cachedFilePath = :path WHERE id = :id")
    suspend fun updateCachedPath(id: String, path: String?)

    @Query("""
        UPDATE tracks SET analysisStatus = 'READY', analysisError = NULL, detectedBpm = :bpm,
        isVariableTempo = :variable, tempoVariancePercent = :variance, beatsJson = :beats,
        tempoSegmentsJson = :segments, durationMs = :duration, analysisVersion = :analysisVersion WHERE id = :id
    """)
    suspend fun updateAnalysis(
        id: String, bpm: Double, variable: Boolean, variance: Double,
        beats: String, segments: String, duration: Long, analysisVersion: Int
    )

    @Query("UPDATE tracks SET preferredMatchMode = :mode WHERE id = :id")
    suspend fun updatePreferredMode(id: String, mode: SpeedMatchMode?)

    @Query("UPDATE tracks SET beatOffsetMs = :offset, halfBeatShift = :shift WHERE id = :id")
    suspend fun updateBeatAdjustment(id: String, offset: Int, shift: Boolean)

    @Query("UPDATE tracks SET disableVariableTempo = :disabled WHERE id = :trackId")
    suspend fun updateDisableVariableTempo(trackId: String, disabled: Boolean)

    @Query("""
        UPDATE tracks SET preferredMatchMode = NULL, beatOffsetMs = 0, halfBeatShift = 0,
        disableVariableTempo = 0 WHERE id = :trackId
    """)
    suspend fun resetAdjustments(trackId: String)

    @Query("DELETE FROM playlists WHERE id = :id")
    suspend fun deletePlaylist(id: String)

    @Query("DELETE FROM playlist_tracks WHERE playlistId = :id")
    suspend fun deleteCrossRefs(id: String)

    @Query("DELETE FROM playlist_tracks WHERE playlistId = :playlistId AND trackId = :trackId")
    suspend fun deleteCrossRef(playlistId: String, trackId: String): Int

    @Query("SELECT COUNT(*) FROM playlist_tracks WHERE trackId = :trackId")
    suspend fun countPlaylistsForTrack(trackId: String): Int

    @Transaction
    suspend fun removeTrackFromPlaylist(playlistId: String, trackId: String): String? {
        if (deleteCrossRef(playlistId, trackId) == 0 || countPlaylistsForTrack(trackId) != 0) return null
        return deleteTrackAndGetPath(trackId)
    }

    @Transaction
    suspend fun deletePlaylistAndOrphans(playlistId: String): List<String> {
        val ids = trackIds(playlistId)
        deletePlaylist(playlistId)
        return deleteOrphanTracks(ids)
    }

    @Transaction
    suspend fun deleteOrphanTracks(ids: List<String>): List<String> {
        return ids.mapNotNull { id ->
            if (countPlaylistsForTrack(id) == 0) deleteTrackAndGetPath(id) else null
        }
    }

    @Transaction
    suspend fun deleteTrackAndGetPath(trackId: String): String? {
        val path = getTrack(trackId)?.cachedFilePath
        deleteTrack(trackId)
        return path
    }

    @Query("DELETE FROM tracks WHERE id = :id")
    suspend fun deleteTrack(id: String)

    @Query("SELECT DISTINCT cachedFilePath FROM tracks WHERE sourceType = 'LOCAL' AND cachedFilePath IS NOT NULL")
    suspend fun localPaths(): List<String>

    @Query("SELECT DISTINCT cachedFilePath FROM tracks WHERE sourceType = 'YOUTUBE' AND cachedFilePath IS NOT NULL")
    suspend fun cachedPaths(): List<String>

    @Query("UPDATE tracks SET cachedFilePath = NULL WHERE sourceType = 'YOUTUBE' AND cachedFilePath = :path")
    suspend fun clearCachedPath(path: String)
}
