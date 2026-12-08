package com.cloudora.client.ui.theme

import androidx.compose.runtime.Immutable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color

/**
 * Cloudora Monochrome Minimalist palette tokens (aligned with Web tokens.ts).
 */
object CloudoraColors {
    // Dark theme (Obsidian / Crisp White)
    val BgDark = Color(0xFF09090B)
    val SurfaceDark = Color(0xFF111114)
    val Surface2Dark = Color(0xFF18181C)
    val Surface3Dark = Color(0xFF232329)
    val BorderDark = Color(0x1CFFFFFF)       // rgba(255, 255, 255, 0.11)
    val AccentDark = Color(0xFFFAFAFA)       // High-contrast crisp white action
    val OnAccentDark = Color(0xFF09090B)
    val SecondaryDark = Color(0xFFD4D4D8)
    val Accent2Dark = Color(0xFFE4E4E7)
    val TextDark = Color(0xFFFAFAFA)
    val MutedDark = Color(0xFF9CA3AF)
    val OkDark = Color(0xFF22C55E)
    val OkSoftDark = Color(0x2422C55E)
    val WarnDark = Color(0xFFEAB308)
    val WarnSoftDark = Color(0x24EAB308)
    val DangerDark = Color(0xFFEF4444)
    val DangerSoftDark = Color(0x24EF4444)

    // Light theme (Pure White / Charcoal Ink)
    val BgLight = Color(0xFFFFFFFF)
    val SurfaceLight = Color(0xFFFAFAFA)
    val Surface2Light = Color(0xFFF4F4F5)
    val Surface3Light = Color(0xFFE4E4E7)
    val BorderLight = Color(0x1A09090B)      // rgba(9, 9, 11, 0.10)
    val AccentLight = Color(0xFF09090B)      // High-contrast obsidian action
    val OnAccentLight = Color(0xFFFFFFFF)
    val SecondaryLight = Color(0xFF3F3F46)
    val Accent2Light = Color(0xFF18181B)
    val TextLight = Color(0xFF09090B)
    val MutedLight = Color(0xFF52525B)
    val OkLight = Color(0xFF16A34A)
    val OkSoftLight = Color(0x1F16A34A)
    val WarnLight = Color(0xFFB45309)
    val WarnSoftLight = Color(0x1FB45309)
    val DangerLight = Color(0xFFDC2626)
    val DangerSoftLight = Color(0x1FDC2626)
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
    val onAccent: Color,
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
        get() = Brush.linearGradient(listOf(accent, accent))

    val auroraGradient: Brush
        get() = Brush.linearGradient(listOf(accent, secondary))

    val accentSoft: Color
        get() = if (isDark) Color(0x24FFFFFF) else Color(0x1809090B)

    val highlightBorder: Color
        get() = if (isDark) Color(0x52FFFFFF) else Color(0xD9FFFFFF)

    val glassSurface: Color
        get() = if (isDark) Color(0x9E141418) else Color(0xB5FFFFFF)

    val glassElevated: Color
        get() = if (isDark) Color(0xBA1A1A20) else Color(0xCCFFFFFF)

    val glassSheenTop: Color
        get() = if (isDark) Color(0x26FFFFFF) else Color(0x99FFFFFF)

    val glassSheenBottom: Color
        get() = if (isDark) Color(0x05FFFFFF) else Color(0x26FFFFFF)
}

val DarkCloudoraPalette = CloudoraPalette(
    isDark = true,
    bg = CloudoraColors.BgDark,
    surface = CloudoraColors.SurfaceDark,
    surface2 = CloudoraColors.Surface2Dark,
    surface3 = CloudoraColors.Surface3Dark,
    border = CloudoraColors.BorderDark,
    accent = CloudoraColors.AccentDark,
    onAccent = CloudoraColors.OnAccentDark,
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
    onAccent = CloudoraColors.OnAccentLight,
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
