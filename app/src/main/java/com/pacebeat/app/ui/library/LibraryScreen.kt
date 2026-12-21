package com.pacebeat.app.ui.library

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.LibraryMusic
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.pacebeat.app.domain.model.Playlist
import com.pacebeat.app.ui.components.Artwork
import com.pacebeat.app.ui.components.ConfirmRemoval
import com.pacebeat.app.ui.viewmodel.PaceBeatViewModel

@Composable
fun LibraryScreen(viewModel: PaceBeatViewModel, openPlaylist: (String) -> Unit) {
    val playlists by viewModel.playlistsWithTracks.collectAsStateWithLifecycle()
    val batch by viewModel.batchProgress.collectAsStateWithLifecycle()
    val refreshingIds by viewModel.refreshingPlaylistIds.collectAsStateWithLifecycle()
    val importing by viewModel.isImportingYouTube.collectAsStateWithLifecycle()
    var showUrl by rememberSaveable { mutableStateOf(false) }
    var removing by remember { mutableStateOf<Playlist?>(null) }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        viewModel.importLocalUris(uris.map { it.toString() })
    }
    LazyColumn(
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        item {
            Text("PaceBeat", style = MaterialTheme.typography.headlineLarge, fontWeight = FontWeight.Black,
                color = MaterialTheme.colorScheme.primary)
        }
        item {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(
                    onClick = { showUrl = true }, modifier = Modifier.weight(1.2f).heightIn(min = 60.dp),
                    contentPadding = PaddingValues(8.dp)
                ) { Text("+ 유튜브 플리 추가") }
                FilledTonalButton(
                    onClick = { picker.launch(arrayOf("audio/*")) },
                    modifier = Modifier.weight(1f).heightIn(min = 60.dp), contentPadding = PaddingValues(8.dp)
                ) { Text("+ 내 음원 추가") }
            }
        }
        if (batch.isRunning) item {
            Surface(
                onClick = { batch.playlistId?.let(openPlaylist) },
                shape = MaterialTheme.shapes.medium, color = MaterialTheme.colorScheme.primaryContainer
            ) { BatchStatus(batch) }
        }
        item { Text("플레이리스트  ${playlists.size}", style = MaterialTheme.typography.titleMedium) }
        if (playlists.isEmpty()) item {
            Column(Modifier.fillMaxWidth().padding(vertical = 48.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                Icon(Icons.Rounded.LibraryMusic, null, Modifier.size(56.dp), tint = MaterialTheme.colorScheme.secondary)
                Spacer(Modifier.height(16.dp))
                Text("첫 러닝 음악을 추가해 보세요", style = MaterialTheme.typography.titleMedium)
                Text("음원을 추가한 뒤 플레이리스트에서\n전체 캐시 & BPM 분석을 시작하세요.",
                    Modifier.padding(top = 8.dp), color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        items(playlists, key = { it.playlist.id }) { entry ->
            val list = entry.playlist
            Card(onClick = { openPlaylist(list.id) }) {
                Row(Modifier.fillMaxWidth().padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
                    Artwork(list.thumbnailUrl ?: entry.tracks.firstOrNull()?.thumbnailUrl, 64.dp)
                    Column(Modifier.weight(1f).padding(horizontal = 12.dp)) {
                        Text(list.name, style = MaterialTheme.typography.titleMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
                        Text("${entry.tracks.size}곡 · 분석 완료 ${entry.tracks.count { it.isAnalyzed }}곡",
                            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.secondary)
                    }
                    if (!list.isLocalCollection && !list.sourceUrl.isNullOrBlank()) {
                        val isRefreshing = list.id in refreshingIds
                        IconButton(
                            onClick = { viewModel.refreshYouTubePlaylist(list.id) },
                            enabled = !isRefreshing && !(batch.isRunning && batch.playlistId == list.id)
                        ) {
                            if (isRefreshing) {
                                CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
                            } else {
                                Icon(Icons.Rounded.Refresh, contentDescription = "${list.name} 플레이리스트 업데이트")
                            }
                        }
                    }
                    IconButton(onClick = { removing = list }) {
                        Icon(Icons.Rounded.DeleteOutline, "${list.name} 플레이리스트 삭제")
                    }
                }
            }
        }
    }
    removing?.let {
        ConfirmRemoval("플레이리스트 삭제", "‘${it.name}’을 삭제할까요?", "삭제", { removing = null }) {
            viewModel.deletePlaylist(it.id)
        }
    }
    if (showUrl) {
        YouTubeDialog(importing, dismiss = { showUrl = false }) { url ->
            viewModel.importYouTubeUrl(url) { showUrl = false }
        }
    }
}

@Composable
private fun YouTubeDialog(importing: Boolean, dismiss: () -> Unit, submit: (String) -> Unit) {
    var url by rememberSaveable { mutableStateOf("") }
    AlertDialog(
        onDismissRequest = { if (!importing) dismiss() },
        title = { Text("유튜브 플리 추가") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text("공개 또는 일부 공개 플레이리스트 및 단일 영상 URL 지원")
                OutlinedTextField(url, { url = it }, label = { Text("유튜브 URL 붙여넣기") },
                    enabled = !importing, singleLine = true)
                if (importing) LinearProgressIndicator(Modifier.fillMaxWidth())
            }
        },
        dismissButton = { TextButton(onClick = dismiss, enabled = !importing) { Text("취소") } },
        confirmButton = {
            Button(onClick = { submit(url) }, enabled = url.isNotBlank() && !importing) {
                Text(if (importing) "가져오는 중…" else "추가")
            }
        }
    )
}
