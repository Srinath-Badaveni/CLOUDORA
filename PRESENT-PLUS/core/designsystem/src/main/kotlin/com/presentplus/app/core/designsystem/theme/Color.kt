package com.presentplus.app.core.designsystem.theme

import androidx.compose.runtime.Immutable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color

// Light Theme Palette (Optimistic Minimalism)
val LightPrimary = Color(0xFF63CDA5)
val LightSecondary = Color(0xFFA99AEF)
val LightAccent = Color(0xFFFFB58D)
val LightBackground = Color(0xFFF7F8F3)
val LightSurface = Color(0xFFFFFFFF)
val LightElevatedSurface = Color(0xFFF0F2EB)
val LightPrimaryText = Color(0xFF202923)
val LightSecondaryText = Color(0xFF84918A)
val LightSuccess = Color(0xFF43AE78)
val LightWarning = Color(0xFFE6A747)
val LightError = Color(0xFFE47777)
val LightBorder = Color(0xFFE2E6DF)

// Dark Theme Palette
val DarkBackground = Color(0xFF0D1210)
val DarkSurface = Color(0xFF151D19)
val DarkElevatedSurface = Color(0xFF1C2822)
val DarkPrimary = Color(0xFF78DDB3)
val DarkSecondary = Color(0xFFB9A9FF)
val DarkAccent = Color(0xFFFFBD9A)
val DarkPrimaryText = Color(0xFFF1F6F1)
val DarkSecondaryText = Color(0xFF9BAAA0)
val DarkSuccess = Color(0xFF56C28B)
val DarkWarning = Color(0xFFF0B45A)
val DarkError = Color(0xFFEC8888)
val DarkBorder = Color(0xFF25342D)

// AMOLED Black Theme Palette
val AmoledBackground = Color(0xFF000000)
val AmoledSurface = Color(0xFF0B100E)
val AmoledElevatedSurface = Color(0xFF141D18)
val AmoledBorder = Color(0xFF1F2B25)

@Immutable
data class PresentSemanticColors(
    val primary: Color,
    val secondary: Color,
    val accent: Color,
    val background: Color,
    val surface: Color,
    val elevatedSurface: Color,
    val primaryText: Color,
    val secondaryText: Color,
    val success: Color,
    val warning: Color,
    val error: Color,
    val border: Color,
    val onPrimary: Color,
    val isDark: Boolean,
    val isAmoled: Boolean
)

val LightPresentColors = PresentSemanticColors(
    primary = LightPrimary,
    secondary = LightSecondary,
    accent = LightAccent,
    background = LightBackground,
    surface = LightSurface,
    elevatedSurface = LightElevatedSurface,
    primaryText = LightPrimaryText,
    secondaryText = LightSecondaryText,
    success = LightSuccess,
    warning = LightWarning,
    error = LightError,
    border = LightBorder,
    onPrimary = Color(0xFF0F241B),
    isDark = false,
    isAmoled = false
)

val DarkPresentColors = PresentSemanticColors(
    primary = DarkPrimary,
    secondary = DarkSecondary,
    accent = DarkAccent,
    background = DarkBackground,
    surface = DarkSurface,
    elevatedSurface = DarkElevatedSurface,
    primaryText = DarkPrimaryText,
    secondaryText = DarkSecondaryText,
    success = DarkSuccess,
    warning = DarkWarning,
    error = DarkError,
    border = DarkBorder,
    onPrimary = Color(0xFF082217),
    isDark = true,
    isAmoled = false
)

val AmoledPresentColors = DarkPresentColors.copy(
    background = AmoledBackground,
    surface = AmoledSurface,
    elevatedSurface = AmoledElevatedSurface,
    border = AmoledBorder,
    isAmoled = true
)

val LocalPresentColors = staticCompositionLocalOf { LightPresentColors }
