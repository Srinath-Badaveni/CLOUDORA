package com.pocketcloud.agent.ui.theme

import androidx.compose.runtime.Immutable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color

/**
 * Cloudora Samsung One UI 9 geometry paired with monochrome contrast (matching Cloudora Client):
 * pure crisp White accents in Dark mode, pure Obsidian Black accents in Light mode.
 */
object CloudoraColors {
    // Dark theme (True AMOLED Obsidian + Crisp Pure White)
    val BgDark = Color(0xFF000000)
    val SurfaceDark = Color(0xFF151518)
    val Surface2Dark = Color(0xFF1F1F24)
    val Surface3Dark = Color(0xFF2B2B33)
    val BorderDark = Color(0x1EFFFFFF)       // Subtle hairline border
    val AccentDark = Color(0xFFFFFFFF)       // Pure crisp White primary action
    val OnAccentDark = Color(0xFF111216)     // High-contrast ink on white buttons/pills
    val SecondaryDark = Color(0xFFD8DCE3)
    val Accent2Dark = Color(0xFFE5E7EB)
    val TextDark = Color(0xFFF6F7FA)
    val MutedDark = Color(0xFF8E929B)
    val OkDark = Color(0xFF24C46D)
    val OkSoftDark = Color(0x2624C46D)
    val WarnDark = Color(0xFFF5A623)
    val WarnSoftDark = Color(0x26F5A623)
    val DangerDark = Color(0xFFFF4D4F)
    val DangerSoftDark = Color(0x26FF4D4F)

    // Light theme (One UI Soft Ivory Canvas + Pure White Cards + Obsidian Black)
    val BgLight = Color(0xFFF3F4F8)
    val SurfaceLight = Color(0xFFFFFFFF)
    val Surface2Light = Color(0xFFE9ECF2)
    val Surface3Light = Color(0xFFDCDEE6)
    val BorderLight = Color(0x14000000)      // Ultra-soft One UI hairline
    val AccentLight = Color(0xFF111216)      // Pure Obsidian Black primary action
    val OnAccentLight = Color(0xFFFFFFFF)    // High-contrast white on black buttons/pills
    val SecondaryLight = Color(0xFF343740)
    val Accent2Light = Color(0xFF1E2026)
    val TextLight = Color(0xFF111216)
    val MutedLight = Color(0xFF636873)
    val OkLight = Color(0xFF16A34A)
    val OkSoftLight = Color(0x1F16A34A)
    val WarnLight = Color(0xFFD97706)
    val WarnSoftLight = Color(0x1FD97706)
    val DangerLight = Color(0xFFE02B38)
    val DangerSoftLight = Color(0x1FE02B38)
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
        get() = if (isDark) Color(0x26FFFFFF) else Color(0x16111216)

    val highlightBorder: Color
        get() = if (isDark) Color(0x3DFFFFFF) else Color(0xD9FFFFFF)

    val glassSurface: Color
        get() = if (isDark) Color(0xD616161B) else Color(0xDCFFFFFF)

    val glassElevated: Color
        get() = if (isDark) Color(0xE81E1E24) else Color(0xEDFFFFFF)

    val glassSheenTop: Color
        get() = if (isDark) Color(0x1CFFFFFF) else Color(0x99FFFFFF)

    val glassSheenBottom: Color
        get() = if (isDark) Color(0x03FFFFFF) else Color(0x22FFFFFF)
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
