package com.pacebeat.app.data.db

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.PrimaryKey
import com.pacebeat.app.domain.model.AnalysisStatus
import com.pacebeat.app.domain.model.Playlist
import com.pacebeat.app.domain.model.SpeedMatchMode
import com.pacebeat.app.domain.model.TempoSegment
import com.pacebeat.app.domain.model.Track
import com.pacebeat.app.domain.model.TrackSourceType
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

@Entity(tableName = "playlists")
data class PlaylistEntity(
    @PrimaryKey val id: String,
    val name: String,
    val sourceUrl: String?,
    val isLocalCollection: Boolean,
    val thumbnailUrl: String?,
    val createdAtMs: Long
)

@Entity(tableName = "tracks")
data class TrackEntity(
    @PrimaryKey val id: String,
    val title: String,
    val artist: String,
    val sourceType: TrackSourceType,
    val sourceUri: String,
    val thumbnailUrl: String?,
    val durationMs: Long,
    val cachedFilePath: String?,
    val analysisStatus: AnalysisStatus,
    val analysisError: String?,
    val detectedBpm: Double?,
    val isVariableTempo: Boolean,
    val tempoVariancePercent: Double,
    val beatsJson: String,
    val tempoSegmentsJson: String,
    val preferredMatchMode: SpeedMatchMode?,
    val beatOffsetMs: Int,
    val halfBeatShift: Boolean,
    val addedAtMs: Long,
    @ColumnInfo(defaultValue = "0") val disableVariableTempo: Boolean = false,
    @ColumnInfo(defaultValue = "0") val analysisVersion: Int = 0
)

@Entity(
    tableName = "playlist_tracks",
    primaryKeys = ["playlistId", "trackId"],
    indices = [Index("trackId"), Index("playlistId")],
    foreignKeys = [
        ForeignKey(PlaylistEntity::class, ["id"], ["playlistId"], onDelete = ForeignKey.CASCADE),
        ForeignKey(TrackEntity::class, ["id"], ["trackId"], onDelete = ForeignKey.CASCADE)
    ]
)
data class PlaylistTrackCrossRef(val playlistId: String, val trackId: String, val position: Int)

object TrackAnalysisCodec {
    fun encodeBeats(beats: List<Long>): String = Json.encodeToString(beats)
    fun decodeBeats(json: String?): List<Long> = decode(json)
    fun encodeSegments(segments: List<TempoSegment>): String = Json.encodeToString(segments)
    fun decodeSegments(json: String?): List<TempoSegment> = decode(json)

    private inline fun <reified T> decode(json: String?): List<T> = try {
        if (json.isNullOrBlank()) emptyList() else Json.decodeFromString<List<T>>(json)
    } catch (_: IllegalArgumentException) {
        emptyList()
    }
}

fun Playlist.toEntity() = PlaylistEntity(id, name, sourceUrl, isLocalCollection, thumbnailUrl, createdAtMs)
fun PlaylistEntity.toDomain() = Playlist(id, name, sourceUrl, isLocalCollection, thumbnailUrl, createdAtMs)

fun Track.toEntity() = TrackEntity(
    id, title, artist, sourceType, sourceUri, thumbnailUrl, durationMs, cachedFilePath,
    analysisStatus, analysisError, detectedBpm, isVariableTempo, tempoVariancePercent,
    TrackAnalysisCodec.encodeBeats(beatsMs), TrackAnalysisCodec.encodeSegments(tempoSegments),
    preferredMatchMode, beatOffsetMs, halfBeatShift, addedAtMs, disableVariableTempo, analysisVersion
)

fun TrackEntity.toDomain() = Track(
    id, title, artist, sourceType, sourceUri, thumbnailUrl, durationMs, cachedFilePath,
    analysisStatus, analysisError, detectedBpm, isVariableTempo, tempoVariancePercent,
    TrackAnalysisCodec.decodeBeats(beatsJson), TrackAnalysisCodec.decodeSegments(tempoSegmentsJson),
    preferredMatchMode, beatOffsetMs, halfBeatShift, disableVariableTempo, analysisVersion, addedAtMs
)
