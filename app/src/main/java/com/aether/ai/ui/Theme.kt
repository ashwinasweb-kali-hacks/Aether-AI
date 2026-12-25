package com.aether.ai.ui

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp

data class AetherColors(
    val accent: Color,
    val onAccent: Color,
    val background: Color,
    val surface: Color,
    val surfaceHigh: Color,
    val outline: Color,
    val textPrimary: Color,
    val textSecondary: Color,
    val textTertiary: Color,
    val danger: Color,
    val success: Color,
    val warning: Color
)

val LocalAetherColors = staticCompositionLocalOf {
    AetherColors(
        accent = Color(0xFF5278FF),
        onAccent = Color(0xFF100D20),
        background = Color.Black,
        surface = Color(0xFF0C0C0E),
        surfaceHigh = Color(0xFF16161A),
        outline = Color(0xFF232329),
        textPrimary = Color(0xFFF2F2F5),
        textSecondary = Color(0xFF9C9CA8),
        textTertiary = Color(0xFF63636E),
        danger = Color(0xFFFF5A5A),
        success = Color(0xFF4EDC88),
        warning = Color(0xFFFFC24B)
    )
}

val AetherTypography = Typography(
    displaySmall = androidx.compose.ui.text.TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.Light,
        fontSize = 34.sp,
        letterSpacing = (-0.5).sp
    ),
    headlineSmall = androidx.compose.ui.text.TextStyle(
        fontWeight = FontWeight.SemiBold,
        fontSize = 22.sp,
        letterSpacing = (-0.2).sp
    ),
    titleMedium = androidx.compose.ui.text.TextStyle(
        fontWeight = FontWeight.Medium,
        fontSize = 16.sp
    ),
    bodyLarge = androidx.compose.ui.text.TextStyle(
        fontSize = 16.sp,
        lineHeight = 24.sp
    ),
    bodyMedium = androidx.compose.ui.text.TextStyle(
        fontSize = 14.sp,
        lineHeight = 21.sp
    ),
    labelMedium = androidx.compose.ui.text.TextStyle(
        fontSize = 12.sp,
        letterSpacing = 0.3.sp
    ),
    labelSmall = androidx.compose.ui.text.TextStyle(
        fontSize = 11.sp,
        letterSpacing = 0.4.sp
    )
)

@Composable
fun AetherTheme(
    accent: Color = Color(0xFF5278FF),
    dark: Boolean = true,
    content: @Composable () -> Unit
) {
    val colors = if (dark) AetherColors(
        accent = androidx.compose.ui.graphics.lerp(accent, Color.White, 0.23f),
        onAccent = Color(0xFF100D20),
        background = Color.Black,
        surface = Color(0xFF0C0C0C),
        surfaceHigh = Color(0xFF181818),
        outline = Color(0xFF343434),
        textPrimary = Color(0xFFF6F1FC),
        textSecondary = Color(0xFFCBC1D6),
        textTertiary = Color(0xFFA69AB3),
        danger = Color(0xFFFF8C9C),
        success = Color(0xFF7ADDB1),
        warning = Color(0xFFFFCA78)
    ) else AetherColors(
        accent = androidx.compose.ui.graphics.lerp(accent, Color(0xFF190F2A), 0.50f),
        onAccent = Color.White,
        background = Color(0xFFF9F6F2),
        surface = Color(0xFFFFFCF9),
        surfaceHigh = Color(0xFFF0EBF3),
        outline = Color(0xFFD8CEDD),
        textPrimary = Color(0xFF281E33),
        textSecondary = Color(0xFF53465E),
        textTertiary = Color(0xFF6D6077),
        danger = Color(0xFF9F2949),
        success = Color(0xFF256B54),
        warning = Color(0xFF825014)
    )
    val scheme = (if (dark) darkColorScheme() else lightColorScheme()).copy(
        primary = colors.accent,
        onPrimary = colors.onAccent,
        primaryContainer = colors.surfaceHigh,
        onPrimaryContainer = colors.textPrimary,
        background = colors.background,
        onBackground = colors.textPrimary,
        surface = colors.surface,
        onSurface = colors.textPrimary,
        surfaceVariant = colors.surfaceHigh,
        onSurfaceVariant = colors.textSecondary,
        outline = colors.outline,
        error = colors.danger
    )
    CompositionLocalProvider(LocalAetherColors provides colors) {
        MaterialTheme(
            colorScheme = scheme,
            typography = AetherTypography,
            content = content
        )
    }
}
