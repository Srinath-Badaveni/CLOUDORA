package com.pocketcloud.agent.ui.theme

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.ReadOnlyComposable
import androidx.compose.ui.graphics.Color

enum class ThemePreference { SYSTEM, DARK, LIGHT }

private val DarkMaterialColors = darkColorScheme(
    primary = CloudoraColors.AccentDark,
    onPrimary = Color.White,
    primaryContainer = CloudoraColors.Surface3Dark,
    onPrimaryContainer = CloudoraColors.TextDark,
    secondary = CloudoraColors.Accent2Dark,
    onSecondary = CloudoraColors.BgDark,
    secondaryContainer = CloudoraColors.Surface2Dark,
    onSecondaryContainer = CloudoraColors.TextDark,
    tertiary = CloudoraColors.WarnDark,
    onTertiary = CloudoraColors.BgDark,
    tertiaryContainer = CloudoraColors.WarnSoftDark,
    onTertiaryContainer = CloudoraColors.WarnDark,
    background = CloudoraColors.BgDark,
    onBackground = CloudoraColors.TextDark,
    surface = CloudoraColors.SurfaceDark,
    onSurface = CloudoraColors.TextDark,
    surfaceVariant = CloudoraColors.Surface2Dark,
    onSurfaceVariant = CloudoraColors.MutedDark,
    outline = CloudoraColors.BorderDark,
    outlineVariant = CloudoraColors.BorderDark.copy(alpha = 0.5f),
    error = CloudoraColors.DangerDark,
    onError = Color.White,
    errorContainer = CloudoraColors.DangerSoftDark,
    onErrorContainer = CloudoraColors.DangerDark,
)

private val LightMaterialColors = lightColorScheme(
    primary = CloudoraColors.AccentLight,
    onPrimary = Color.White,
    primaryContainer = CloudoraColors.Surface2Light,
    onPrimaryContainer = CloudoraColors.TextLight,
    secondary = CloudoraColors.Accent2Light,
    onSecondary = Color.White,
    secondaryContainer = CloudoraColors.Surface3Light,
    onSecondaryContainer = CloudoraColors.TextLight,
    tertiary = CloudoraColors.WarnLight,
    onTertiary = Color.White,
    tertiaryContainer = CloudoraColors.WarnSoftLight,
    onTertiaryContainer = CloudoraColors.WarnLight,
    background = CloudoraColors.BgLight,
    onBackground = CloudoraColors.TextLight,
    surface = CloudoraColors.SurfaceLight,
    onSurface = CloudoraColors.TextLight,
    surfaceVariant = CloudoraColors.Surface2Light,
    onSurfaceVariant = CloudoraColors.MutedLight,
    outline = CloudoraColors.BorderLight,
    outlineVariant = CloudoraColors.BorderLight.copy(alpha = 0.7f),
    error = CloudoraColors.DangerLight,
    onError = Color.White,
    errorContainer = CloudoraColors.DangerSoftLight,
    onErrorContainer = CloudoraColors.DangerLight,
)

object CloudoraTheme {
    val palette: CloudoraPalette
        @Composable
        @ReadOnlyComposable
        get() = LocalCloudoraPalette.current
}

/**
 * Dynamic color is OFF by default so Agent uses the exact Ink Violet + Aurora brand palette.
 */
@Composable
fun CloudoraTheme(
    preference: ThemePreference = ThemePreference.SYSTEM,
    content: @Composable () -> Unit,
) {
    val darkTheme = when (preference) {
        ThemePreference.SYSTEM -> isSystemInDarkTheme()
        ThemePreference.DARK -> true
        ThemePreference.LIGHT -> false
    }
    val palette = if (darkTheme) DarkCloudoraPalette else LightCloudoraPalette
    val colorScheme = if (darkTheme) DarkMaterialColors else LightMaterialColors

    CompositionLocalProvider(LocalCloudoraPalette provides palette) {
        MaterialTheme(
            colorScheme = colorScheme,
            typography = CloudoraTypography,
            shapes = CloudoraShapes,
            content = content,
        )
    }
}
