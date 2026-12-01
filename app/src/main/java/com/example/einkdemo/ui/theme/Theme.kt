package com.example.einkdemo.ui.theme

import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.LocalRippleConfiguration
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.graphics.Color

/**
 * Pure black/white scheme for the E-Ink panel: no colours, tints, gradients or ripples, because
 * every animated or tinted pixel costs a panel refresh and causes ghosting.
 */
private val EinkColors = lightColorScheme(
    primary = Color.Black,
    onPrimary = Color.White,
    primaryContainer = Color.White,
    onPrimaryContainer = Color.Black,
    secondary = Color.Black,
    onSecondary = Color.White,
    secondaryContainer = Color.White,
    onSecondaryContainer = Color.Black,
    tertiary = Color.Black,
    onTertiary = Color.White,
    background = Color.White,
    onBackground = Color.Black,
    surface = Color.White,
    onSurface = Color.Black,
    surfaceVariant = Color.White,
    onSurfaceVariant = Color.Black,
    surfaceTint = Color.White,
    surfaceContainerLowest = Color.White,
    surfaceContainerLow = Color.White,
    surfaceContainer = Color.White,
    surfaceContainerHigh = Color.White,
    surfaceContainerHighest = Color.White,
    outline = Color.Black,
    outlineVariant = Color(0xFF808080),
    error = Color.Black,
    onError = Color.White,
)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun EInkDemoTheme(content: @Composable () -> Unit) {
    MaterialTheme(colorScheme = EinkColors, typography = Typography) {
        CompositionLocalProvider(LocalRippleConfiguration provides null, content = content)
    }
}
