package com.highlightrecorder.ui.theme

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

private val LightColors = lightColorScheme(
    primary = Color(0xFFD32F2F),
    onPrimary = Color(0xFFFFFFFF),
    primaryContainer = Color(0xFFFFDAD6),
    onPrimaryContainer = Color(0xFF410002),
    secondary = Color(0xFF775651),
    background = Color(0xFFFFFBFF),
    surface = Color(0xFFFFFBFF),
    errorContainer = Color(0xFFFFDAD6),
    onErrorContainer = Color(0xFF410002),
)

private val DarkColors = darkColorScheme(
    primary = Color(0xFFFF6E60),
    onPrimary = Color(0xFF690002),
    primaryContainer = Color(0xFF930006),
    onPrimaryContainer = Color(0xFFFFDAD6),
    secondary = Color(0xFFE7BDB7),
    background = Color(0xFF16121A),
    surface = Color(0xFF16121A),
    errorContainer = Color(0xFF930006),
    onErrorContainer = Color(0xFFFFDAD6),
)

private data class Accent(val light: Color, val lightContainer: Color, val dark: Color, val darkContainer: Color)

private val accents = mapOf(
    "highlight_red" to Accent(Color(0xFFD32F2F), Color(0xFFFFDAD6), Color(0xFFFF6E60), Color(0xFF930006)),
    "ocean_blue" to Accent(Color(0xFF1565C0), Color(0xFFD6E4FF), Color(0xFF90CAF9), Color(0xFF0D47A1)),
    "forest_green" to Accent(Color(0xFF2E7D32), Color(0xFFD9F2DF), Color(0xFF81C784), Color(0xFF1B5E20)),
    "violet" to Accent(Color(0xFF7B1FA2), Color(0xFFF1D6FA), Color(0xFFCE93D8), Color(0xFF6A1B9A)),
    "amber" to Accent(Color(0xFF9A6200), Color(0xFFFFE5B4), Color(0xFFFFCC66), Color(0xFF805300)),
)

/** 应用主题:深浅色由用户选择(跟随系统/深色/浅色),强调色由配色决定。 */
@Composable
fun HighlightRecorderTheme(
    accentName: String = com.highlightrecorder.data.SettingsHolder.current.themeColor,
    themeMode: String = com.highlightrecorder.data.SettingsHolder.current.themeMode,
    content: @Composable () -> Unit,
) {
    val darkTheme = when (com.highlightrecorder.data.ThemeMode.from(themeMode)) {
        com.highlightrecorder.data.ThemeMode.DARK -> true
        com.highlightrecorder.data.ThemeMode.LIGHT -> false
        com.highlightrecorder.data.ThemeMode.SYSTEM -> isSystemInDarkTheme()
    }
    val accent = accents[accentName] ?: accents.getValue("highlight_red")
    val colors = if (darkTheme) {
        DarkColors.copy(
            primary = accent.dark,
            primaryContainer = accent.darkContainer,
            secondary = accent.dark,
            errorContainer = accent.darkContainer,
        )
    } else {
        LightColors.copy(
            primary = accent.light,
            primaryContainer = accent.lightContainer,
            secondary = accent.light,
            errorContainer = accent.lightContainer,
        )
    }
    MaterialTheme(colorScheme = colors, content = content)
}
