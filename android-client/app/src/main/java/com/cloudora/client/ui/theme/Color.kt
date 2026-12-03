package com.cloudora.client.ui.theme

import androidx.compose.runtime.Immutable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color

/**
 * Cloudora "Aurora Liquid Glass" palette tokens.
 */
object CloudoraColors {
    // Dark theme
    val BgDark = Color(0xFF080B16)
    val SurfaceDark = Color(0x8C19203A)      // rgba(25, 32, 58, 0.55)
    val Surface2Dark = Color(0xA6222B4C)     // elevated translucent glass
    val Surface3Dark = Color(0xCC2E3964)     // selected / floating glass
    val BorderDark = Color(0x1FFFFFFF)       // rgba(255, 255, 255, 0.12)
    val AccentDark = Color(0xFF818CF8)       // Primary Indigo
    val SecondaryDark = Color(0xFFA78BFA)    // Secondary Violet
    val Accent2Dark = Color(0xFF22D3EE)      // Cyan Accent
    val TextDark = Color(0xFFF8FAFC)
    val MutedDark = Color(0xFF94A3B8)
    val OkDark = Color(0xFF34D399)
    val OkSoftDark = Color(0x2434D399)
    val WarnDark = Color(0xFFFBBF24)
    val WarnSoftDark = Color(0x24FBBF24)
    val DangerDark = Color(0xFFFB7185)
    val DangerSoftDark = Color(0x24FB7185)

    // Light theme
    val BgLight = Color(0xFFF5F8FF)
    val SurfaceLight = Color(0x94FFFFFF)     // rgba(255, 255, 255, 0.58)
    val Surface2Light = Color(0xBAFFFFFF)    // elevated translucent glass
    val Surface3Light = Color(0xE0EEF2FF)    // selected / floating glass
    val BorderLight = Color(0xB3FFFFFF)      // rgba(255, 255, 255, 0.70)
    val AccentLight = Color(0xFF6366F1)      // Primary Indigo
    val SecondaryLight = Color(0xFF8B5CF6)   // Secondary Violet
    val Accent2Light = Color(0xFF0891B2)     // Cyan Accent
    val TextLight = Color(0xFF0F172A)
    val MutedLight = Color(0xFF64748B)
    val OkLight = Color(0xFF059669)
    val OkSoftLight = Color(0x1F059669)
    val WarnLight = Color(0xFFB45309)
    val WarnSoftLight = Color(0x24D97706)
    val DangerLight = Color(0xFFE11D48)
    val DangerSoftLight = Color(0x1FE11D48)
}

@Immutable
data class CloudoraPalette(
    val isDark: Boolean,
    val bg: Color,
    val surface: Color,
    val surface2: Color,
    val surface3: Color,
    val border: Color,
    val accent: Color,
    val secondary: Color,
    val accent2: Color,
    val text: Color,
    val muted: Color,
    val ok: Color,
    val okSoft: Color,
    val warn: Color,
    val warnSoft: Color,
    val danger: Color,
    val dangerSoft: Color,
) {
    val accentGradient: Brush
        get() = Brush.linearGradient(listOf(accent, secondary))

    val auroraGradient: Brush
        get() = Brush.linearGradient(listOf(accent, secondary, accent2))

    val accentSoft: Color
        get() = accent.copy(alpha = if (isDark) 0.20f else 0.14f)

    val highlightBorder: Color
        get() = if (isDark) Color(0x24FFFFFF) else Color(0xCCFFFFFF)
}

val DarkCloudoraPalette = CloudoraPalette(
    isDark = true,
    bg = CloudoraColors.BgDark,
    surface = CloudoraColors.SurfaceDark,
    surface2 = CloudoraColors.Surface2Dark,
    surface3 = CloudoraColors.Surface3Dark,
    border = CloudoraColors.BorderDark,
    accent = CloudoraColors.AccentDark,
    secondary = CloudoraColors.SecondaryDark,
    accent2 = CloudoraColors.Accent2Dark,
    text = CloudoraColors.TextDark,
    muted = CloudoraColors.MutedDark,
    ok = CloudoraColors.OkDark,
    okSoft = CloudoraColors.OkSoftDark,
    warn = CloudoraColors.WarnDark,
    warnSoft = CloudoraColors.WarnSoftDark,
    danger = CloudoraColors.DangerDark,
    dangerSoft = CloudoraColors.DangerSoftDark,
)

val LightCloudoraPalette = CloudoraPalette(
    isDark = false,
    bg = CloudoraColors.BgLight,
    surface = CloudoraColors.SurfaceLight,
    surface2 = CloudoraColors.Surface2Light,
    surface3 = CloudoraColors.Surface3Light,
    border = CloudoraColors.BorderLight,
    accent = CloudoraColors.AccentLight,
    secondary = CloudoraColors.SecondaryLight,
    accent2 = CloudoraColors.Accent2Light,
    text = CloudoraColors.TextLight,
    muted = CloudoraColors.MutedLight,
    ok = CloudoraColors.OkLight,
    okSoft = CloudoraColors.OkSoftLight,
    warn = CloudoraColors.WarnLight,
    warnSoft = CloudoraColors.WarnSoftLight,
    danger = CloudoraColors.DangerLight,
    dangerSoft = CloudoraColors.DangerSoftLight,
)

val LocalCloudoraPalette = staticCompositionLocalOf { DarkCloudoraPalette }
