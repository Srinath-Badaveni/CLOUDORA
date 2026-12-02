package com.pocketcloud.agent.ui.theme

import androidx.compose.runtime.Immutable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color

/**
 * Cloudora "Ink Violet + Aurora" palette tokens (shared across Web, Client, and Agent).
 * To tweak the accent color in one place, update [AccentDark], [AccentLight], and [Accent2Dark]/[Accent2Light].
 */
object CloudoraColors {
    val BgDark = Color(0xFF0C0A14)
    val SurfaceDark = Color(0xFF14111F)
    val Surface2Dark = Color(0xFF1C1830)
    val Surface3Dark = Color(0xFF251F3D)
    val BorderDark = Color(0xFF2E2750)
    val AccentDark = Color(0xFF7C6CFF)
    val Accent2Dark = Color(0xFF22D3EE)
    val TextDark = Color(0xFFF4F2FF)
    val MutedDark = Color(0xFF9A94B8)
    val OkDark = Color(0xFF34D399)
    val OkSoftDark = Color(0x2434D399)
    val WarnDark = Color(0xFFFBBF24)
    val WarnSoftDark = Color(0x24FBBF24)
    val DangerDark = Color(0xFFFB7185)
    val DangerSoftDark = Color(0x24FB7185)

    val BgLight = Color(0xFFF7F6FD)
    val SurfaceLight = Color(0xFFFFFFFF)
    val Surface2Light = Color(0xFFEEEBFA)
    val Surface3Light = Color(0xFFE4DFF7)
    val BorderLight = Color(0xFFDDD8F2)
    val AccentLight = Color(0xFF5B4BEA)
    val Accent2Light = Color(0xFF0891B2)
    val TextLight = Color(0xFF17142B)
    val MutedLight = Color(0xFF5E5980)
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
        get() = Brush.linearGradient(listOf(accent, accent2))

    val accentSoft: Color
        get() = accent.copy(alpha = if (isDark) 0.18f else 0.12f)
}

val DarkCloudoraPalette = CloudoraPalette(
    isDark = true,
    bg = CloudoraColors.BgDark,
    surface = CloudoraColors.SurfaceDark,
    surface2 = CloudoraColors.Surface2Dark,
    surface3 = CloudoraColors.Surface3Dark,
    border = CloudoraColors.BorderDark.copy(alpha = 0.78f),
    accent = CloudoraColors.AccentDark,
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
