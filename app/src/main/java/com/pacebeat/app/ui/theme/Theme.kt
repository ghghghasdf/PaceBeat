package com.pacebeat.app.ui.theme

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight

private val Night = Color(0xFF0D1117)
private val Panel = Color(0xFF161B22)
private val Raised = Color(0xFF1F2733)
private val Mint = Color(0xFF00E5A0)
private val Cyan = Color(0xFF38BDF8)
private val Coral = Color(0xFFFF6B4A)

private val RunningColors = darkColorScheme(
    background = Night, onBackground = Color.White,
    surface = Panel, onSurface = Color.White,
    surfaceContainerLowest = Night, surfaceContainerLow = Panel,
    surfaceContainer = Panel, surfaceContainerHigh = Raised, surfaceContainerHighest = Raised,
    surfaceVariant = Raised, onSurfaceVariant = Color(0xFFC1CEDB),
    primary = Mint, onPrimary = Night,
    primaryContainer = Color(0xFF063F36), onPrimaryContainer = Mint,
    secondary = Cyan, onSecondary = Night,
    secondaryContainer = Color(0xFF103948), onSecondaryContainer = Cyan,
    tertiary = Coral, onTertiary = Night,
    outline = Color(0xFF8A9BAD), outlineVariant = Color(0xFF455467),
    inversePrimary = Color(0xFF00674A)
)

private val RunningType = Typography().run {
    copy(
        displayLarge = displayLarge.copy(fontWeight = FontWeight.Black, fontFeatureSettings = "tnum"),
        titleLarge = titleLarge.copy(fontWeight = FontWeight.Bold, fontFeatureSettings = "tnum"),
        titleMedium = titleMedium.copy(fontWeight = FontWeight.Bold, fontFeatureSettings = "tnum"),
        labelLarge = labelLarge.copy(fontWeight = FontWeight.Bold, fontFeatureSettings = "tnum")
    )
}

@Composable
fun PaceBeatTheme(content: @Composable () -> Unit) {
    MaterialTheme(colorScheme = RunningColors, typography = RunningType, content = content)
}
