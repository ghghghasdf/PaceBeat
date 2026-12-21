package com.pacebeat.app.ui.player

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.pacebeat.app.domain.model.*
import com.pacebeat.app.ui.components.*
import com.pacebeat.app.ui.library.statusLabel
import com.pacebeat.app.ui.viewmodel.PaceBeatViewModel
import java.util.Locale
import kotlin.math.roundToInt

@Composable
fun PlayerScreen(viewModel: PaceBeatViewModel, onLibrary: () -> Unit) {
    val state by viewModel.playbackState.collectAsStateWithLifecycle()
    val track = state.currentTrack
    if (track == null) {
        Column(
            Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(20.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center
        ) {
            Icon(Icons.Rounded.Headphones, null, Modifier.size(72.dp), tint = MaterialTheme.colorScheme.primary)
            Text("보관함에서 재생할 곡을 선택해 주세요", Modifier.padding(vertical = 20.dp))
            Button(onClick = onLibrary, modifier = Modifier.heightIn(min = 56.dp)) { Text("보관함으로") }
        }
        return
    }
    Column(Modifier.fillMaxSize()) {
        Column(
            Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            TargetCard(viewModel, state, track)
            TrackPosition(track, state, viewModel::seekTo)
            val full = state.targetBpm
            val half = halfLabel(full)
            val fast = state.activeMode == SpeedMatchMode.MATCH_180
            Button(
                onClick = viewModel::toggleSpeedMatchMode,
                modifier = Modifier.fillMaxWidth().heightIn(min = 96.dp),
                shape = MaterialTheme.shapes.large,
                contentPadding = PaddingValues(12.dp)
            ) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Text("$full 매칭 ↔ $half 매칭", style = MaterialTheme.typography.titleLarge)
                    val saved = if (track.preferredMatchMode != null) "곡별 저장됨" else "기본 설정"
                    Text("현재 ${if (fast) full.toString() else half} 매칭 · ${state.currentSpeed.speedLabel()} · $saved",
                        textAlign = TextAlign.Center)
                }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                RunningToggle("피치 유지", state.pitchLock, viewModel::togglePitchLock)
                RunningToggle("메트로놈", state.metronomeEnabled, viewModel::toggleMetronome, accent = true)
            }
            Card {
                Column(Modifier.padding(16.dp)) {
                    Volume("노래 볼륨", state.songVolume, viewModel::setSongVolume)
                    Volume("메트로놈 볼륨", state.metronomeVolume, viewModel::setMetronomeVolume)
                }
            }
            BeatAdjustment(track, viewModel)
        }
        Transport(state, viewModel)
    }
}

private fun halfLabel(target: Int) = if (target % 2 == 0) "${target / 2}" else "${target / 2.0}"

@Composable
private fun TargetCard(vm: PaceBeatViewModel, state: PlaybackUiState, track: Track) {
    val colors = MaterialTheme.colorScheme
    val target = state.targetBpm
    val match = vm.displayMatch(state)
    Card {
        Column(Modifier.fillMaxWidth().padding(12.dp), horizontalAlignment = Alignment.CenterHorizontally) {
            Text("목표 BPM", color = colors.onSurfaceVariant, style = MaterialTheme.typography.labelLarge)
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("$target", style = MaterialTheme.typography.displayLarge, color = colors.primary)
                Text(" BPM", style = MaterialTheme.typography.titleLarge)
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                for (delta in listOf(-5, -1, 1, 5)) {
                    FilledTonalButton(
                        onClick = { vm.adjustTargetBpm(delta) },
                        modifier = Modifier.weight(1f).heightIn(min = 56.dp),
                        contentPadding = PaddingValues(4.dp)
                    ) {
                        Text(if (delta > 0) "+$delta" else "$delta", style = MaterialTheme.typography.titleLarge)
                    }
                }
            }
            FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly) {
                for (value in listOf(160, 170, 175, 180, 185, 190)) {
                    FilterChip(
                        selected = target == value, onClick = { vm.setTargetBpm(value) },
                        modifier = Modifier.widthIn(min = 48.dp),
                        label = { Text("$value") }
                    )
                }
            }
            Surface(color = colors.secondaryContainer, shape = MaterialTheme.shapes.large) {
                Row(
                    Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    val mode = if (state.activeMode == SpeedMatchMode.MATCH_180) "$target" else halfLabel(target)
                    Text(
                        if (match == null) track.statusLabel()
                        else "원곡 ${match.rawBpm.roundToInt()} BPM → $mode 매칭 · ${state.currentSpeed.speedLabel()}",
                        Modifier.weight(1f, fill = false), style = MaterialTheme.typography.labelLarge
                    )
                    if (track.effectiveVariableTempo) VariableBadge()
                }
            }
            if (track.isVariableTempo) {
                val auto = !track.disableVariableTempo
                FilterChip(
                    selected = auto,
                    onClick = vm::toggleVariableTempoForCurrentTrack,
                    label = { Text(if (auto) "변박 자동조정 ON" else "고정 BPM 사용 중") },
                    colors = FilterChipDefaults.filterChipColors(
                        containerColor = colors.primaryContainer,
                        labelColor = colors.onPrimaryContainer,
                        selectedContainerColor = colors.tertiary,
                        selectedLabelColor = colors.onTertiary
                    )
                )
            }
        }
    }
}

private fun clock(ms: Long): String {
    val seconds = ms.coerceAtLeast(0) / 1000
    return String.format(Locale.US, "%02d:%02d", seconds / 60, seconds % 60)
}

@Composable
private fun TrackPosition(track: Track, state: PlaybackUiState, seek: (Long) -> Unit) {
    var drag by remember(track.id) { mutableStateOf<Float?>(null) }
    val duration = state.durationMs.takeIf { it > 0 } ?: track.durationMs.coerceAtLeast(0)
    val position = drag?.toLong() ?: state.positionMs
    Column {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Artwork(track.thumbnailUrl)
            Column {
                Text(track.title, style = MaterialTheme.typography.titleMedium)
                Text(track.artist.ifBlank { "알 수 없는 아티스트" }, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        Slider(
            value = position.toFloat(),
            onValueChange = { drag = it },
            onValueChangeFinished = { drag?.let { seek(it.toLong()) }; drag = null },
            valueRange = 0f..duration.coerceAtLeast(1).toFloat(),
            enabled = duration > 0,
            modifier = Modifier.semantics { contentDescription = "재생 위치"; stateDescription = clock(position) }
        )
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Text(clock(position), style = MaterialTheme.typography.labelLarge)
            Text(clock(duration), style = MaterialTheme.typography.labelLarge)
        }
    }
}

@Composable
private fun RowScope.RunningToggle(label: String, enabled: Boolean, toggle: () -> Unit, accent: Boolean = false) {
    val colors = MaterialTheme.colorScheme
    Surface(
        checked = enabled, onCheckedChange = { toggle() },
        modifier = Modifier.weight(1f).heightIn(min = 68.dp),
        shape = MaterialTheme.shapes.large,
        color = when {
            !enabled -> colors.surfaceContainerHigh
            accent -> colors.tertiary
            else -> colors.secondary
        }
    ) {
        Box(Modifier.padding(8.dp), contentAlignment = Alignment.Center) {
            Text("$label ${if (enabled) "ON" else "OFF"}", style = MaterialTheme.typography.titleMedium)
        }
    }
}

@Composable
private fun Volume(label: String, value: Float, change: (Float) -> Unit) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
        Text(label, style = MaterialTheme.typography.titleMedium)
        Text("${(value * 100).roundToInt()}%", color = MaterialTheme.colorScheme.primary)
    }
    Slider(value, change, Modifier.semantics { contentDescription = label })
}

@Composable
private fun BeatAdjustment(track: Track, vm: PaceBeatViewModel) {
    Card {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("박자 미세 보정", style = MaterialTheme.typography.titleMedium)
            val phase = if (track.halfBeatShift) "반박자 밀림" else "기본 박자"
            Text("$phase · ${track.beatOffsetMs}ms · 곡별 자동 저장", color = MaterialTheme.colorScheme.secondary)
            FilledTonalButton(onClick = vm::shiftHalfBeat, modifier = Modifier.fillMaxWidth().heightIn(min = 52.dp)) {
                Text(if (track.halfBeatShift) "반박자 밀기 해제" else "반박자 밀기 (+1/2)")
            }
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                for (delta in listOf(-10, 10)) {
                    OutlinedButton(onClick = { vm.adjustBeatOffsetMs(delta) },
                        modifier = Modifier.weight(1f).heightIn(min = 52.dp)) {
                        Text(if (delta > 0) "+10ms" else "-10ms")
                    }
                }
            }
            TextButton(onClick = vm::resetCurrentTrackAnalysisAdjustments, modifier = Modifier.fillMaxWidth()) {
                Text("원래 분석값으로 초기화")
            }
        }
    }
}

@Composable
private fun Transport(state: PlaybackUiState, vm: PaceBeatViewModel) {
    val colors = MaterialTheme.colorScheme
    Surface(color = colors.surface) {
        Row(
            Modifier.fillMaxWidth().padding(vertical = 8.dp),
            horizontalArrangement = Arrangement.SpaceEvenly,
            verticalAlignment = Alignment.CenterVertically
        ) {
            IconToggleButton(checked = state.shuffleEnabled, onCheckedChange = { vm.toggleShuffle() }) {
                Icon(Icons.Rounded.Shuffle, "셔플")
            }
            IconButton(onClick = vm::skipPrevious) { Icon(Icons.Rounded.SkipPrevious, "이전 곡", Modifier.size(36.dp)) }
            FilledIconButton(onClick = vm::togglePlayPause, modifier = Modifier.size(76.dp)) {
                when {
                    state.isBuffering -> CircularProgressIndicator(
                        Modifier.size(36.dp).semantics { contentDescription = "재생 준비 중" }, color = colors.onPrimary
                    )
                    state.isPlaying -> Icon(Icons.Rounded.Pause, "일시정지", Modifier.size(48.dp))
                    else -> Icon(Icons.Rounded.PlayArrow, "재생", Modifier.size(48.dp))
                }
            }
            IconButton(onClick = vm::skipNext) { Icon(Icons.Rounded.SkipNext, "다음 곡", Modifier.size(36.dp)) }
            val label = when (state.repeatMode) {
                RepeatMode.OFF -> "OFF"
                RepeatMode.ALL -> "전체"
                RepeatMode.ONE -> "한 곡"
            }
            IconButton(onClick = vm::cycleRepeatMode) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Icon(if (state.repeatMode == RepeatMode.ONE) Icons.Rounded.RepeatOne else Icons.Rounded.Repeat,
                        "반복", tint = if (state.repeatMode == RepeatMode.OFF) colors.onSurface else colors.primary)
                    Text(label, style = MaterialTheme.typography.labelSmall)
                }
            }
        }
    }
}
