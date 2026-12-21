package com.pacebeat.app.ui.library

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.pacebeat.app.domain.model.*
import com.pacebeat.app.ui.components.*
import com.pacebeat.app.ui.viewmodel.PaceBeatViewModel
import kotlin.math.roundToInt

@Composable
fun PlaylistDetailScreen(viewModel: PaceBeatViewModel, playlistId: String, onBack: () -> Unit, onPlayer: () -> Unit) {
    val lists by viewModel.playlistsWithTracks.collectAsStateWithLifecycle()
    val batch by viewModel.batchProgress.collectAsStateWithLifecycle()
    val refreshingIds by viewModel.refreshingPlaylistIds.collectAsStateWithLifecycle()
    val isRefreshing = playlistId in refreshingIds
    val playing by viewModel.playbackState.collectAsStateWithLifecycle()
    var removing by remember { mutableStateOf<Track?>(null) }
    val entry = lists.firstOrNull { it.playlist.id == playlistId }
    val tracks = entry?.tracks.orEmpty()
    val running = batch.isRunning && batch.playlistId == playlistId
    LazyColumn(contentPadding = PaddingValues(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        item {
            Row(verticalAlignment = Alignment.CenterVertically) {
                IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Rounded.ArrowBack, "뒤로") }
                Text(
                    entry?.playlist?.name ?: "플레이리스트",
                    modifier = Modifier.weight(1f),
                    style = MaterialTheme.typography.titleLarge,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )
                if (entry != null && !entry.playlist.isLocalCollection && !entry.playlist.sourceUrl.isNullOrBlank()) {
                    FilledTonalButton(
                        onClick = { viewModel.refreshYouTubePlaylist(playlistId) },
                        enabled = !isRefreshing && !running
                    ) {
                        if (isRefreshing) {
                            CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
                        } else {
                            Icon(Icons.Rounded.Refresh, null, Modifier.size(20.dp))
                        }
                        Spacer(Modifier.width(6.dp))
                        Text("업데이트")
                    }
                }
            }
        }
        item {
            Button(
                onClick = {
                    if (running) viewModel.cancelBatchAnalysis()
                    else viewModel.startBatchCacheAndAnalyze(playlistId)
                },
                enabled = running || (!isRefreshing && !batch.isRunning && tracks.isNotEmpty()),
                colors = ButtonDefaults.buttonColors(
                    containerColor = if (running) MaterialTheme.colorScheme.tertiary else MaterialTheme.colorScheme.primary
                ),
                modifier = Modifier.fillMaxWidth().heightIn(min = 60.dp)
            ) {
                Text(when {
                    running -> "분석 중지"
                    batch.isRunning -> "다른 플레이리스트 분석 중"
                    else -> "전체 캐시 & BPM 분석"
                }, style = MaterialTheme.typography.titleMedium)
            }
            if (running) BatchStatus(batch)
            if (!batch.isRunning && batch.playlistId == playlistId && batch.failedTracks > 0) {
                val succeeded = batch.completedTracks - batch.failedTracks
                Surface(
                    modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
                    shape = MaterialTheme.shapes.medium,
                    color = MaterialTheme.colorScheme.surfaceContainerHigh
                ) {
                    Text(
                        "분석 결과 · 성공 ${succeeded}곡, 실패 ${batch.failedTracks}곡\n위 버튼을 눌러 다시 시도하세요.",
                        Modifier.padding(12.dp),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.tertiary
                    )
                }
            }
            if (entry != null && tracks.isEmpty()) Text("아직 곡이 없습니다", Modifier.padding(16.dp))
        }
        itemsIndexed(tracks) { index, track ->
            val active = track.id == playing.currentTrack?.id
            Surface(
                onClick = { viewModel.playTracks(tracks, index); onPlayer() },
                shape = MaterialTheme.shapes.medium,
                color = if (active) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surface
            ) {
                Row(Modifier.fillMaxWidth().padding(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        Artwork(track.thumbnailUrl, 44.dp)
                        Text(if (active) "선택 중" else "${index + 1}", style = MaterialTheme.typography.labelSmall)
                    }
                    Column(Modifier.weight(1f).padding(horizontal = 10.dp)) {
                        Text(track.title, style = MaterialTheme.typography.titleMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
                        Text(track.artist.ifBlank { "알 수 없는 아티스트" }, maxLines = 1,
                            overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            Text(track.statusLabel(), style = MaterialTheme.typography.labelLarge,
                                color = if (track.analysisStatus == AnalysisStatus.ERROR) MaterialTheme.colorScheme.error
                                    else MaterialTheme.colorScheme.secondary)
                            if (track.isVariableTempo) VariableBadge()
                            if (track.isCached) Icon(Icons.Rounded.OfflinePin, "캐시 완료", Modifier.size(18.dp))
                        }
                        if (track.analysisStatus == AnalysisStatus.ERROR) {
                            track.analysisError?.trim()?.takeIf { it.isNotEmpty() }?.let { error ->
                                Text(
                                    error, maxLines = 2, overflow = TextOverflow.Ellipsis,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.tertiary
                                )
                            }
                        }
                    }
                    IconButton(onClick = { removing = track }) {
                        Icon(Icons.Rounded.DeleteOutline, "플레이리스트에서 ${track.title} 제거")
                    }
                }
            }
        }
    }
    removing?.let { track ->
        ConfirmRemoval(
            "플레이리스트에서 곡 제거",
            "‘${track.title}’\n이 플레이리스트에서 제거할까요? 다른 플레이리스트에 포함되지 않은 곡이면 저장된 파일도 함께 삭제됩니다.",
            "제거",
            { removing = null }
        ) {
            viewModel.removeTrackFromPlaylist(playlistId, track.id)
        }
    }
}

internal fun Track.statusLabel() = when (analysisStatus) {
    AnalysisStatus.PENDING -> "분석 대기"
    AnalysisStatus.DOWNLOADING -> "다운로드 중"
    AnalysisStatus.ANALYZING -> "분석 중"
    AnalysisStatus.ERROR -> "오류"
    AnalysisStatus.READY -> detectedBpm?.let { "${it.roundToInt()} BPM" } ?: "분석 대기"
}

@Composable
internal fun BatchStatus(batch: BatchAnalysisProgress) {
    Column(Modifier.fillMaxWidth().padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text("분석 ${batch.completedTracks}/${batch.totalTracks} · ${batch.currentStage}",
            style = MaterialTheme.typography.labelLarge)
        LinearProgressIndicator(
            progress = { batch.completedTracks.toFloat() / batch.totalTracks.coerceAtLeast(1) },
            modifier = Modifier.fillMaxWidth()
        )
        Text(batch.currentTrackTitle, maxLines = 1, overflow = TextOverflow.Ellipsis)
        if (batch.failedTracks > 0) Text("실패 ${batch.failedTracks}곡", color = MaterialTheme.colorScheme.error)
    }
}
