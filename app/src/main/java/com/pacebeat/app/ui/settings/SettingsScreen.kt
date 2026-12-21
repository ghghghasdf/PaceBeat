package com.pacebeat.app.ui.settings

import android.content.ClipData
import android.content.ClipboardManager
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.pacebeat.app.domain.model.*
import com.pacebeat.app.ui.components.ConfirmRemoval
import com.pacebeat.app.ui.viewmodel.PaceBeatViewModel
import java.util.Locale

@Composable
fun SettingsScreen(viewModel: PaceBeatViewModel) {
    val settings by viewModel.settings.collectAsStateWithLifecycle()
    val bytes by viewModel.cacheSizeBytes.collectAsStateWithLifecycle()
    var confirm by rememberSaveable { mutableStateOf(false) }
    LaunchedEffect(viewModel) { viewModel.refreshCacheSize() }
    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        Text("설정", style = MaterialTheme.typography.headlineMedium)
        Options("기본 배속 전략") {
            Option("1배속 이상 우선", settings.defaultSpeedStrategy == DefaultSpeedStrategy.FAST_FIRST,
                "목표 BPM에 맞춰 원곡과 같거나 빠르게 시작합니다.") {
                viewModel.updateDefaultSpeedStrategy(DefaultSpeedStrategy.FAST_FIRST)
            }
            Option("자연 배속 자동", settings.defaultSpeedStrategy == DefaultSpeedStrategy.NATURAL_CLOSEST,
                "목표와 절반 템포 중 원래 속도에 더 가까운 배속을 선택합니다.") {
                viewModel.updateDefaultSpeedStrategy(DefaultSpeedStrategy.NATURAL_CLOSEST)
            }
        }
        Card {
            Row(
                Modifier.fillMaxWidth().toggleable(settings.defaultPitchLock, role = Role.Switch,
                    onValueChange = viewModel::updateDefaultPitchLock).padding(16.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text("기본 피치 유지", Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
                Switch(settings.defaultPitchLock, onCheckedChange = null)
            }
        }
        Options("메트로놈 사운드") {
            MetronomeSound.entries.forEach { sound ->
                val label = when (sound) {
                    MetronomeSound.WOODBLOCK -> "우드블록"
                    MetronomeSound.ELECTRONIC_TICK -> "전자 틱"
                    MetronomeSound.RIMSHOT -> "림샷"
                }
                Option(label, settings.metronomeSound == sound) { viewModel.updateMetronomeSound(sound) }
            }
        }
        Options("강박 패턴") {
            AccentPattern.entries.forEach { pattern ->
                val label = when (pattern) {
                    AccentPattern.UNIFORM_180 -> "균일 ${settings.targetBpm}"
                    AccentPattern.TWO_BEAT_LR -> "2박 왼·오른발"
                    AccentPattern.FOUR_BEAT_ACCENT -> "4박 강세"
                }
                Option(label, settings.accentPattern == pattern) { viewModel.updateAccentPattern(pattern) }
            }
        }
        Card {
            Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text("오프라인 오디오 캐시", style = MaterialTheme.typography.titleMedium)
                Text(String.format(Locale.KOREA, "%,.1f MB", bytes / 1048576.0),
                    color = MaterialTheme.colorScheme.secondary, style = MaterialTheme.typography.titleLarge)
                OutlinedButton(onClick = { confirm = true }, modifier = Modifier.fillMaxWidth().heightIn(min = 52.dp)) {
                    Text("전체 비우기")
                }
            }
        }
        UpdateCard(viewModel)
        DiagnosticCard(viewModel)
    }
    if (confirm) ConfirmRemoval("오디오 캐시 전체 비우기", "오프라인 오디오 캐시를 모두 삭제할까요?",
        "전체 비우기", { confirm = false }, viewModel::clearCache)
}

@Composable
private fun UpdateCard(viewModel: PaceBeatViewModel) {
    val update by viewModel.updateState.collectAsStateWithLifecycle()
    val colors = MaterialTheme.colorScheme
    Card {
        Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text("앱 업데이트", style = MaterialTheme.typography.titleMedium)
            Text("현재 버전 v${viewModel.currentVersionName}", color = colors.secondary)
            val action = Modifier.fillMaxWidth().heightIn(min = 52.dp)
            when (val state = update) {
                UpdateUiState.Checking -> Text("업데이트 확인 중...")
                is UpdateUiState.Available -> {
                    Text("새 버전 ${state.release.versionTag} 사용 가능")
                    Button({ viewModel.downloadAndInstallUpdate(state.release) }, action) { Text("지금 업데이트") }
                }
                is UpdateUiState.Downloading -> {
                    Text("다운로드 중 ${(state.progress * 100).toInt()}%")
                    LinearProgressIndicator(progress = { state.progress }, modifier = Modifier.fillMaxWidth())
                }
                is UpdateUiState.PermissionRequired -> {
                    Text("알 수 없는 앱 설치 권한 허용 후 설치를 진행해 주세요")
                    Button(viewModel::openUnknownSourcesSettings, action) { Text("권한 설정 열기") }
                    OutlinedButton(viewModel::retryPendingInstall, action) { Text("설치 진행") }
                    TextButton(viewModel::checkForUpdates, action) { Text("다시 확인") }
                }
                is UpdateUiState.ReadyToInstall -> {
                    Text("다운로드 완료 · 설치 화면이 열리지 않으면 다시 눌러 주세요")
                    Button(viewModel::retryPendingInstall, action) { Text("설치 다시 열기") }
                    OutlinedButton(viewModel::checkForUpdates, action) { Text("다시 확인") }
                }
                UpdateUiState.Idle, is UpdateUiState.UpToDate, is UpdateUiState.Error -> {
                    when (state) {
                        is UpdateUiState.Error -> Text(state.message, color = colors.tertiary)
                        is UpdateUiState.UpToDate -> Text("최신 버전을 사용 중입니다")
                        else -> Text("GitHub에서 새 버전을 확인할 수 있습니다")
                    }
                    OutlinedButton(viewModel::checkForUpdates, action) { Text("업데이트 확인") }
                }
            }
        }
    }
}

@Composable
private fun DiagnosticCard(viewModel: PaceBeatViewModel) {
    val context = LocalContext.current
    Card {
        Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text("문제 진단 로그", style = MaterialTheme.typography.titleMedium)
            Text(
                "박자 분석 결과와 최근 재생 기록을 복사해 원인 분석에 활용할 수 있습니다.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            OutlinedButton(
                onClick = {
                    val clipboard = context.getSystemService(ClipboardManager::class.java)
                    clipboard?.setPrimaryClip(
                        ClipData.newPlainText("PaceBeat 진단 로그", viewModel.buildDiagnosticReport())
                    )
                    viewModel.notifyMessage("진단 로그를 클립보드에 복사했습니다")
                },
                modifier = Modifier.fillMaxWidth().heightIn(min = 52.dp)
            ) {
                Text("진단 로그 복사")
            }
        }
    }
}

@Composable
private fun Options(title: String, content: @Composable () -> Unit) {
    Card {
        Column(Modifier.selectableGroup().padding(vertical = 8.dp)) {
            Text(title, Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.primary)
            content()
        }
    }
}

@Composable
private fun Option(label: String, selected: Boolean, detail: String? = null, select: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().selectable(selected, role = Role.RadioButton, onClick = select)
            .heightIn(min = 56.dp).padding(horizontal = 16.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        RadioButton(selected, onClick = null)
        Column {
            Text(label)
            if (detail != null) Text(detail, style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}
