package com.presentplus.app.core.designsystem.theme

import android.app.Activity
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.ReadOnlyComposable
import androidx.compose.runtime.SideEffect
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalView
import androidx.core.view.WindowCompat

enum class PresentThemeMode {
    SYSTEM,
    LIGHT,
    DARK,
    AMOLED
}

private fun PresentSemanticColors.toMaterialColorScheme() = if (isDark) {
    darkColorScheme(
        primary = primary,
        onPrimary = onPrimary,
        secondary = secondary,
        onSecondary = onPrimary,
        tertiary = accent,
        onTertiary = onPrimary,
        background = background,
        onBackground = primaryText,
        surface = surface,
        onSurface = primaryText,
        surfaceVariant = elevatedSurface,
        onSurfaceVariant = secondaryText,
        outline = border,
        error = error,
        onError = onPrimary
    )
} else {
    lightColorScheme(
        primary = primary,
        onPrimary = onPrimary,
        secondary = secondary,
        onSecondary = onPrimary,
        tertiary = accent,
        onTertiary = onPrimary,
        background = background,
        onBackground = primaryText,
        surface = surface,
        onSurface = primaryText,
        surfaceVariant = elevatedSurface,
        onSurfaceVariant = secondaryText,
        outline = border,
        error = error,
        onError = surface
    )
}

object PresentTheme {
    val colors: PresentSemanticColors
        @Composable
        @ReadOnlyComposable
        get() = LocalPresentColors.current
}

@Composable
fun PresentPlusTheme(
    themeMode: PresentThemeMode = PresentThemeMode.SYSTEM,
    content: @Composable () -> Unit
) {
    val systemDark = isSystemInDarkTheme()
    val semanticColors = when (themeMode) {
        PresentThemeMode.SYSTEM -> if (systemDark) DarkPresentColors else LightPresentColors
        PresentThemeMode.LIGHT -> LightPresentColors
        PresentThemeMode.DARK -> DarkPresentColors
        PresentThemeMode.AMOLED -> AmoledPresentColors
    }

    val view = LocalView.current
    if (!view.isInEditMode) {
        SideEffect {
            val window = (view.context as? Activity)?.window ?: return@SideEffect
            @Suppress("DEPRECATION")
            window.statusBarColor = semanticColors.background.toArgb()
            @Suppress("DEPRECATION")
            window.navigationBarColor = semanticColors.surface.toArgb()
            WindowCompat.getInsetsController(window, view).apply {
                isAppearanceLightStatusBars = !semanticColors.isDark
                isAppearanceLightNavigationBars = !semanticColors.isDark
            }
        }
    }

    CompositionLocalProvider(LocalPresentColors provides semanticColors) {
        MaterialTheme(
            colorScheme = semanticColors.toMaterialColorScheme(),
            typography = PresentTypography,
            shapes = PresentShapes,
            content = content
        )
    }
}
