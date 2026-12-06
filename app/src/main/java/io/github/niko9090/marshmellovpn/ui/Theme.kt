package io.github.niko9090.marshmellovpn.ui

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

private val Light = lightColorScheme(
    primary = Color(0xFFB4436C),
    onPrimary = Color.White,
    primaryContainer = Color(0xFFFFD9E3),
    onPrimaryContainer = Color(0xFF3E0021),
    secondary = Color(0xFF74565F),
    secondaryContainer = Color(0xFFFFD9E2),
    tertiary = Color(0xFF2E7D4F),
    background = Color(0xFFFFFBFC),
    surface = Color(0xFFFFFBFC),
    surfaceVariant = Color(0xFFF3DDE2),
    error = Color(0xFFBA1A1A),
)

private val Dark = darkColorScheme(
    primary = Color(0xFFFFB0C8),
    onPrimary = Color(0xFF5E1136),
    primaryContainer = Color(0xFF7B2A4D),
    onPrimaryContainer = Color(0xFFFFD9E3),
    secondary = Color(0xFFE2BDC7),
    tertiary = Color(0xFF8BD7A5),
    background = Color(0xFF1F1A1C),
    surface = Color(0xFF1F1A1C),
)

@Composable
fun MarshmelloTheme(content: @Composable () -> Unit) {
    MaterialTheme(colorScheme = if (isSystemInDarkTheme()) Dark else Light, content = content)
}
