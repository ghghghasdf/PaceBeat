package com.pacebeat.app.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import coil.compose.AsyncImage
import com.pacebeat.app.domain.model.PlaybackUiState
import java.util.Locale

internal fun Float.speedLabel() = String.format(Locale.US, "%.2fx", this)

@Composable
internal fun Artwork(url: String?, size: Dp = 52.dp) {
    Box(
        Modifier.size(size).clip(RoundedCornerShape(12.dp))
            .background(MaterialTheme.colorScheme.secondaryContainer),
        contentAlignment = Alignment.Center
    ) {
        Icon(Icons.Rounded.MusicNote, null, tint = MaterialTheme.colorScheme.secondary)
        if (!url.isNullOrBlank()) {
            AsyncImage(url, null, Modifier.matchParentSize(), contentScale = ContentScale.Crop)
        }
    }
}

@Composable
internal fun VariableBadge() {
    Surface(shape = RoundedCornerShape(6.dp), color = MaterialTheme.colorScheme.tertiary) {
        Text("변박", Modifier.padding(horizontal = 6.dp, vertical = 2.dp), style = MaterialTheme.typography.labelMedium)
    }
}

@Composable
fun MiniPlayerBar(
    state: PlaybackUiState,
    onOpen: () -> Unit,
    onPlayPause: () -> Unit,
    onNext: () -> Unit
) {
    val track = state.currentTrack ?: return
    Surface(
        onClick = onOpen,
        modifier = Modifier.fillMaxWidth().padding(horizontal = 8.dp),
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        shape = RoundedCornerShape(18.dp)
    ) {
        Row(Modifier.padding(8.dp), verticalAlignment = Alignment.CenterVertically) {
            Artwork(track.thumbnailUrl, 46.dp)
            Column(Modifier.weight(1f).padding(horizontal = 10.dp)) {
                Text(track.title, maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.titleMedium)
                Text(
                    "${state.targetBpm} BPM · ${state.currentSpeed.speedLabel()}",
                    color = MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.labelLarge
                )
            }
            if (state.metronomeEnabled) {
                Icon(Icons.Rounded.GraphicEq, "메트로놈 켜짐", tint = MaterialTheme.colorScheme.tertiary)
            }
            IconButton(onClick = onPlayPause) {
                if (state.isPlaying) Icon(Icons.Rounded.Pause, "일시정지")
                else Icon(Icons.Rounded.PlayArrow, "재생")
            }
            IconButton(onClick = onNext) { Icon(Icons.Rounded.SkipNext, "다음 곡") }
        }
    }
}

@Composable
internal fun ConfirmRemoval(title: String, detail: String, action: String, dismiss: () -> Unit, confirm: () -> Unit) {
    AlertDialog(
        onDismissRequest = dismiss,
        title = { Text(title) },
        text = { Text(detail) },
        dismissButton = { TextButton(onClick = dismiss) { Text("취소") } },
        confirmButton = {
            TextButton(onClick = { confirm(); dismiss() }) {
                Text(action, color = MaterialTheme.colorScheme.error)
            }
        }
    )
}
