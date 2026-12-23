package com.snapfetch.app

import android.os.Build
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext

private val AmoledDarkColors = darkColorScheme(
    primary = Color(0xFFFF4D67),
    onPrimary = Color.White,
    primaryContainer = Color(0xFF4A101D),
    onPrimaryContainer = Color(0xFFFFD9DE),
    background = Color(0xFF000000),
    surface = Color(0xFF000000),
    surfaceVariant = Color(0xFF141414),
    surfaceContainerLow = Color(0xFF0C0C0C),
    surfaceContainer = Color(0xFF121212),
    surfaceContainerHigh = Color(0xFF1C1C1C)
)

private val LightColors = lightColorScheme(
    primary = Color(0xFFE52D4B),
    onPrimary = Color.White,
    primaryContainer = Color(0xFFFFD9DF),
    onPrimaryContainer = Color(0xFF3E0012)
)

@Composable
fun SnapFetchTheme(content: @Composable () -> Unit) {
    val mode by SettingsStore.themeMode.collectAsState()
    val darkTheme = when (mode) {
        AppThemeMode.SYSTEM -> isSystemInDarkTheme()
        AppThemeMode.LIGHT -> false
        AppThemeMode.DARK_AMOLED -> true
    }

    val context = LocalContext.current
    val colorScheme = when {
        mode == AppThemeMode.DARK_AMOLED -> AmoledDarkColors
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.S -> {
            if (darkTheme) dynamicDarkColorScheme(context).copy(
                background = Color.Black,
                surface = Color.Black
            ) else dynamicLightColorScheme(context)
        }
        darkTheme -> AmoledDarkColors
        else -> LightColors
    }

    MaterialTheme(colorScheme = colorScheme, content = content)
}
