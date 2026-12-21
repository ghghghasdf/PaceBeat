package com.pacebeat.app.data

import com.pacebeat.app.data.db.*
import com.pacebeat.app.data.repository.PlaylistGenerations
import com.pacebeat.app.domain.model.AnalysisStatus
import com.pacebeat.app.domain.model.SpeedMatchMode
import com.pacebeat.app.domain.model.Track
import com.pacebeat.app.domain.model.TrackSourceType
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

class PlaylistRefreshTest {
    private val playlist = PlaylistEntity("one", "One", "url", false, null, 10L)
    private val dao = MemoryDao()

    private fun track(id: String) =
        Track(id, id, "", TrackSourceType.YOUTUBE, id, cachedFilePath = "/cache/$id").toEntity()

    @Test
    fun incompleteSnapshotKeepsExistingOrderAndAddsOnlyNewSongs() = runTest {
        dao.saveCollection(playlist, listOf(track("a"), track("b")))
        val paths = dao.replaceCollectionAndDeleteOrphans(
            playlist, listOf(track("b"), track("c"), track("c")), pruneRemoved = false
        )
        assertEquals(listOf("a", "b", "c"), dao.trackIds("one"))
        assertTrue(paths.isEmpty())
        assertNotNull(dao.getTrack("a"))
    }

    @Test
    fun deleteAndReimportWithSameTimestampRejectsInFlightRefresh() {
        val versions = PlaylistGenerations()
        versions.bump(playlist.id)
        val expected = versions[playlist.id]
        versions.bump(playlist.id)
        versions.bump(playlist.id)
        val reimport = playlist.copy(name = "Reimported")
        val failure = runCatching {
            versions.checkCurrent(reimport, playlist.createdAtMs, expected)
        }.exceptionOrNull()
        assertTrue(failure is IllegalStateException)
    }

    @Test
    fun completeReplacementDeletesOnlyUnsharedRowsAndReturnsOnlyTheirPaths() = runTest {
        dao.saveCollection(playlist, listOf(track("shared"), track("old"), track("keep")))
        dao.saveCollection(playlist.copy(id = "two"), listOf(track("shared")))
        val paths = dao.replaceCollectionAndDeleteOrphans(
            playlist.copy(createdAtMs = 20L), listOf(track("keep"), track("new")), pruneRemoved = true
        )
        assertEquals(listOf("keep", "new"), dao.trackIds("one"))
        assertEquals(10L, dao.getPlaylist("one")?.createdAtMs)
        assertEquals(listOf("/cache/old"), paths)
        assertNull(dao.getTrack("old"))
        assertNotNull(dao.getTrack("shared"))
        assertNotNull(dao.getTrack("keep"))
    }

    private class MemoryDao : PaceBeatDao {
        private val lists = mutableMapOf<String, PlaylistEntity>()
        private val rows = mutableMapOf<String, TrackEntity>()
        private val refs = mutableListOf<PlaylistTrackCrossRef>()

        override suspend fun getPlaylist(id: String) = lists[id]
        override suspend fun getTrack(id: String) = rows[id]
        override suspend fun trackIds(id: String) =
            refs.filter { it.playlistId == id }.sortedBy { it.position }.map { it.trackId }
        override suspend fun upsertPlaylist(playlist: PlaylistEntity) { lists[playlist.id] = playlist }
        override suspend fun insertTracks(tracks: List<TrackEntity>) {
            tracks.forEach { rows.putIfAbsent(it.id, it) }
        }
        override suspend fun deleteCrossRefs(id: String) { refs.removeAll { it.playlistId == id } }
        override suspend fun upsertCrossRefs(refs: List<PlaylistTrackCrossRef>) { this.refs.addAll(refs) }
        override suspend fun countPlaylistsForTrack(trackId: String) = refs.count { it.trackId == trackId }
        override suspend fun deleteTrack(id: String) { rows.remove(id) }

        override fun observePlaylists() = error("unused")
        override fun observeTracks() = error("unused")
        override fun observeCrossRefs() = error("unused")
        override suspend fun updateStatus(id: String, status: AnalysisStatus, error: String?) = error("unused")
        override suspend fun reconcileInterruptedStatuses() = error("unused")
        override suspend fun updateCachedPath(id: String, path: String?) = error("unused")
        override suspend fun updateAnalysis(
            id: String, bpm: Double, variable: Boolean, variance: Double,
            beats: String, segments: String, duration: Long, analysisVersion: Int
        ) = error("unused")
        override suspend fun updatePreferredMode(id: String, mode: SpeedMatchMode?) = error("unused")
        override suspend fun updateBeatAdjustment(id: String, offset: Int, shift: Boolean) = error("unused")
        override suspend fun updateDisableVariableTempo(trackId: String, disabled: Boolean) = error("unused")
        override suspend fun resetAdjustments(trackId: String) = error("unused")
        override suspend fun deletePlaylist(id: String) = error("unused")
        override suspend fun deleteCrossRef(playlistId: String, trackId: String) = error("unused")
        override suspend fun localPaths() = error("unused")
        override suspend fun cachedPaths() = error("unused")
        override suspend fun clearCachedPath(path: String) = error("unused")
    }
}
