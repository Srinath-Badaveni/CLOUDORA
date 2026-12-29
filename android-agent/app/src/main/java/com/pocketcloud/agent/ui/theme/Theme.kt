package com.pocketcloud.agent.ui.theme

import android.provider.Settings
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.ReadOnlyComposable
import androidx.compose.runtime.remember
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext

enum class ThemePreference { SYSTEM, DARK, LIGHT }

private val DarkMaterialColors = darkColorScheme(
    primary = CloudoraColors.AccentDark,
    onPrimary = CloudoraColors.OnAccentDark,
    primaryContainer = CloudoraColors.Surface3Dark,
    onPrimaryContainer = CloudoraColors.TextDark,
    secondary = CloudoraColors.SecondaryDark,
    onSecondary = CloudoraColors.OnAccentDark,
    secondaryContainer = CloudoraColors.Surface2Dark,
    onSecondaryContainer = CloudoraColors.TextDark,
    tertiary = CloudoraColors.Accent2Dark,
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
    outlineVariant = CloudoraColors.BorderDark.copy(alpha = 0.6f),
    error = CloudoraColors.DangerDark,
    onError = Color.White,
    errorContainer = CloudoraColors.DangerSoftDark,
    onErrorContainer = CloudoraColors.DangerDark,
)

private val LightMaterialColors = lightColorScheme(
    primary = CloudoraColors.AccentLight,
    onPrimary = CloudoraColors.OnAccentLight,
    primaryContainer = CloudoraColors.Surface2Light,
    onPrimaryContainer = CloudoraColors.TextLight,
    secondary = CloudoraColors.SecondaryLight,
    onSecondary = CloudoraColors.OnAccentLight,
    secondaryContainer = CloudoraColors.Surface3Light,
    onSecondaryContainer = CloudoraColors.TextLight,
    tertiary = CloudoraColors.Accent2Light,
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

val LocalCloudoraMotion = androidx.compose.runtime.staticCompositionLocalOf { CloudoraMotionConfig() }
val LocalCloudoraThemePreset = androidx.compose.runtime.staticCompositionLocalOf { ThemePreset.AURORA_CLOUD }

object CloudoraTheme {
    val palette: CloudoraPalette
        @Composable
        @ReadOnlyComposable
        get() = LocalCloudoraPalette.current

    val motion: CloudoraMotionConfig
        @Composable
        @ReadOnlyComposable
        get() = LocalCloudoraMotion.current

    val preset: ThemePreset
        @Composable
        @ReadOnlyComposable
        get() = LocalCloudoraThemePreset.current
}

/**
 * Dynamic color is OFF to guarantee One UI / Aurora consistency across Cloudora Client and Agent.
 */
@Composable
fun CloudoraTheme(
    preference: ThemePreference = ThemePreference.SYSTEM,
    preset: ThemePreset = ThemePreset.AURORA_CLOUD,
    reduceMotion: Boolean = false,
    hapticsEnabled: Boolean = true,
    content: @Composable () -> Unit,
) {
    val darkTheme = when (preference) {
        ThemePreference.SYSTEM -> isSystemInDarkTheme()
        ThemePreference.DARK -> true
        ThemePreference.LIGHT -> false
    }
    val palette = resolveCloudoraPalette(isDark = darkTheme, preset = preset)
    val baseScheme = if (darkTheme) DarkMaterialColors else LightMaterialColors
    val colorScheme = baseScheme.copy(
        primary = palette.accent,
        onPrimary = palette.onAccent,
        background = palette.bg,
        onBackground = palette.text,
        surface = palette.surface,
        onSurface = palette.text,
        surfaceVariant = palette.surface2,
        onSurfaceVariant = palette.muted,
        outline = palette.border,
    )
    val context = LocalContext.current
    val systemReduceMotion = remember(context) {
        runCatching {
            Settings.Global.getFloat(context.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f) == 0f
        }.getOrDefault(false)
    }
    val motionConfig = CloudoraMotionConfig(
        reduceMotion = reduceMotion || systemReduceMotion,
        hapticsEnabled = hapticsEnabled,
    )

    CompositionLocalProvider(
        LocalCloudoraPalette provides palette,
        LocalCloudoraMotion provides motionConfig,
        LocalCloudoraThemePreset provides preset,
    ) {
        MaterialTheme(
            colorScheme = colorScheme,
            typography = CloudoraTypography,
            shapes = CloudoraShapes,
            content = content,
        )
    }
}
