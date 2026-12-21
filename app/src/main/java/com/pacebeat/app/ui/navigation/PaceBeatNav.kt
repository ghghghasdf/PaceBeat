package com.pacebeat.app.ui.navigation

import android.net.Uri
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.DirectionsRun
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.navigation.compose.*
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
