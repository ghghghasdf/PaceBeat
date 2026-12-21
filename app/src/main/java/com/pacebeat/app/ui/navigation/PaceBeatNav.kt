package com.pacebeat.app.ui.navigation

import android.net.Uri
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.DirectionsRun
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.navigation.compose.*
import com.pacebeat.app.domain.model.UpdateUiState
import com.pacebeat.app.ui.components.MiniPlayerBar
import com.pacebeat.app.ui.library.LibraryScreen
import com.pacebeat.app.ui.library.PlaylistDetailScreen
import com.pacebeat.app.ui.player.PlayerScreen
import com.pacebeat.app.ui.settings.SettingsScreen
import com.pacebeat.app.ui.theme.PaceBeatTheme
import com.pacebeat.app.ui.viewmodel.PaceBeatViewModel

private enum class Tab(val route: String, val label: String, val icon: ImageVector) {
    Library("library", "보관함", Icons.Rounded.LibraryMusic),
    Player("player", "러닝 플레이어", Icons.AutoMirrored.Rounded.DirectionsRun),
    Settings("settings", "설정", Icons.Rounded.Settings)
}

private const val Detail = "playlist/{playlistId}"

@Composable
fun PaceBeatApp(viewModel: PaceBeatViewModel) {
    val nav = rememberNavController()
    val entry by nav.currentBackStackEntryAsState()
    val route = entry?.destination?.route
    val current = Tab.entries.firstOrNull { it.route == route } ?: Tab.Library
    val state by viewModel.playbackState.collectAsStateWithLifecycle()
    val message by viewModel.uiMessage.collectAsStateWithLifecycle()
    val updateState by viewModel.updateState.collectAsStateWithLifecycle()
    val snackbars = remember { SnackbarHostState() }
    LaunchedEffect(message) {
        message?.let {
            snackbars.showSnackbar(it)
            viewModel.consumeMessage()
        }
    }
    LaunchedEffect(state.errorMessage) {
        state.errorMessage?.let {
            snackbars.showSnackbar(it)
            viewModel.clearError()
        }
    }
    fun select(tab: Tab) {
        if (route == tab.route) return
        if (tab == Tab.Library) {
            nav.popBackStack(Tab.Library.route, inclusive = false)
        } else {
            nav.navigate(tab.route) {
                popUpTo(Tab.Library.route) { saveState = route != Detail }
                launchSingleTop = true
                restoreState = true
            }
        }
    }
    PaceBeatTheme {
        UpdateDialog(updateState, viewModel)
        Scaffold(
            snackbarHost = { SnackbarHost(snackbars) },
            bottomBar = {
                Column {
                    if (current != Tab.Player && state.currentTrack != null) {
                        MiniPlayerBar(state, { select(Tab.Player) }, viewModel::togglePlayPause, viewModel::skipNext)
                    }
                    NavigationBar {
                        Tab.entries.forEach { tab ->
                            NavigationBarItem(
                                selected = tab == current, onClick = { select(tab) },
                                icon = { Icon(tab.icon, null) }, label = { Text(tab.label) }
                            )
                        }
                    }
                }
            }
        ) { padding ->
            NavHost(nav, Tab.Library.route, Modifier.padding(padding).consumeWindowInsets(padding)) {
                composable(Tab.Library.route) {
                    LibraryScreen(viewModel) { id -> nav.navigate("playlist/${Uri.encode(id)}") }
                }
                composable(Detail) { item ->
                    PlaylistDetailScreen(
                        viewModel, requireNotNull(item.arguments?.getString("playlistId")),
                        onBack = { nav.popBackStack() }, onPlayer = { select(Tab.Player) }
                    )
                }
                composable(Tab.Player.route) { PlayerScreen(viewModel) { select(Tab.Library) } }
                composable(Tab.Settings.route) { SettingsScreen(viewModel) }
            }
        }
    }
}

@Composable
private fun UpdateDialog(state: UpdateUiState, viewModel: PaceBeatViewModel) {
    when (state) {
        is UpdateUiState.Available -> if (!state.dismissed) {
            val release = state.release
            AlertDialog(
                onDismissRequest = viewModel::dismissUpdateDialog,
                title = { Text("새 버전 업데이트 (${release.versionTag})") },
                text = {
                    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        Text(
                            release.releaseNotes.ifBlank { "버그 수정 및 성능 개선이 포함되었습니다." },
                            Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState())
                        )
                        Text("APK 크기 · " + String.format("%.1f MB", release.apkSizeBytes / (1024.0 * 1024.0)))
                    }
                },
                confirmButton = {
                    TextButton({ viewModel.downloadAndInstallUpdate(release) }) { Text("지금 업데이트") }
                },
                dismissButton = { TextButton(viewModel::dismissUpdateDialog) { Text("나중에") } }
            )
        }
        is UpdateUiState.Downloading -> AlertDialog(
            onDismissRequest = {},
            title = { Text("${state.release.versionTag} 다운로드 중...") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    LinearProgressIndicator(progress = { state.progress }, modifier = Modifier.fillMaxWidth())
                    Text("${(state.progress * 100).toInt()}%")
                }
            },
            confirmButton = {}
        )
        is UpdateUiState.PermissionRequired -> AlertDialog(
            onDismissRequest = viewModel::dismissUpdateDialog,
            title = { Text("설치 권한이 필요합니다") },
            text = {
                Text(
                    "앱 안에서 바로 업데이트하려면 최초 1회 '이 출처 허용' 권한을 켜 주셔야 합니다. " +
                        "권한 설정을 켠 뒤 돌아와 '설치 진행'을 눌러 주세요.",
                    Modifier.verticalScroll(rememberScrollState())
                )
            },
            confirmButton = { TextButton(viewModel::openUnknownSourcesSettings) { Text("권한 설정 열기") } },
            dismissButton = {
                Row {
                    TextButton(viewModel::dismissUpdateDialog) { Text("취소") }
                    TextButton(viewModel::retryPendingInstall) { Text("설치 진행") }
                }
            }
        )
        else -> Unit
    }
}
