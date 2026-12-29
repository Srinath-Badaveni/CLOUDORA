package com.pocketcloud.agent.ui.theme

import androidx.compose.runtime.Immutable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color

enum class ThemePreset(val label: String) {
    AURORA_CLOUD("Minimal Monochrome"),
    MIDNIGHT_INDIGO("Soft Slate"),
    PURE_OBSIDIAN("Pure Obsidian"),
}

enum class CloudoraSemanticRole {
    NEUTRAL,
    CLOUD,
    PHOTOS,
    DROP,
    BACKUP,
    AGENT,
    STORAGE,
    AI,
    WARNING,
}

/**
 * Cloudora Minimal Monochrome Design System (shared with Cloudora Client):
 * Pure Black (#000000) & Crisp White (#FFFFFF / #F5F6F8) with one minimal accent (#7C8CFF / #4B5CE6).
 */
object CloudoraColors {
    // Core Dark AMOLED tokens (Black & White)
    val BgDark = Color(0xFF000000)
    val SurfaceDark = Color(0xFF151619)
    val Surface2Dark = Color(0xFF1D2024)
    val Surface3Dark = Color(0xFF262930)
    val BorderDark = Color(0x1EFFFFFF)
    val TextDark = Color(0xFFF5F6F8)
    val SecondaryTextDark = Color(0xFFA2A7B0)
    val MutedDark = Color(0xFF6E737D)
    val CtaInkDark = Color(0xFF0B0D0F)

    // Single minimal accent (Cool Slate Indigo)
    val MinimalAccentDark = Color(0xFF7C8CFF)
    val MinimalAccentSurfaceDark = Color(0xFF151722)
    val MinimalAccentLight = Color(0xFF4B5CE6)
    val MinimalAccentSurfaceLight = Color(0xFFEEF0FF)

    val AccentDark = Color(0xFFFFFFFF)
    val OnAccentDark = CtaInkDark
    val SecondaryDark = SecondaryTextDark
    val Accent2Dark = MinimalAccentDark
    val OkDark = MinimalAccentDark
    val OkSoftDark = Color(0x247C8CFF)
    val WarnDark = SecondaryTextDark
    val WarnSoftDark = Color(0x24A2A7B0)
    val DangerDark = Color(0xFFE5E7EB)
    val DangerSoftDark = Color(0x24FFFFFF)

    // Soft Slate preset neutrals
    val MidnightBgDark = Color(0xFF06070B)
    val MidnightSurfaceDark = Color(0xFF12141B)
    val MidnightSurface2Dark = Color(0xFF1A1D26)
    val MidnightSurface3Dark = Color(0xFF242834)
    val MidnightBgLight = Color(0xFFF2F4F8)

    // Light theme neutrals (Crisp White & Obsidian Black)
    val BgLight = Color(0xFFF3F4F8)
    val SurfaceLight = Color(0xFFFFFFFF)
    val Surface2Light = Color(0xFFE9ECF2)
    val Surface3Light = Color(0xFFDCDEE6)
    val BorderLight = Color(0x16000000)
    val AccentLight = Color(0xFF111216)
    val OnAccentLight = Color(0xFFFFFFFF)
    val SecondaryLight = Color(0xFF474C57)
    val Accent2Light = MinimalAccentLight
    val TextLight = Color(0xFF111216)
    val MutedLight = Color(0xFF636873)
    val OkLight = MinimalAccentLight
    val OkSoftLight = Color(0x1E4B5CE6)
    val WarnLight = SecondaryLight
    val WarnSoftLight = Color(0x1E474C57)
    val DangerLight = Color(0xFF111216)
    val DangerSoftLight = Color(0x16111216)
}

@Immutable
data class CloudoraPalette(
    val isDark: Boolean,
    val preset: ThemePreset = ThemePreset.AURORA_CLOUD,
    val bg: Color,
    val surface: Color,
    val surface2: Color,
    val surface3: Color,
    val border: Color,
    val accent: Color,
    val onAccent: Color,
    val ctaInk: Color,
    val secondary: Color,
    val accent2: Color,
    val text: Color,
    val secondaryText: Color,
    val muted: Color,
    val ok: Color,
    val okSoft: Color,
    val warn: Color,
    val warnSoft: Color,
    val danger: Color,
    val dangerSoft: Color,
    val cloudCard: Color,
    val cloudAccent: Color,
    val photosCard: Color,
    val photosAccent: Color,
    val dropCard: Color,
    val dropAccent: Color,
    val backupCard: Color,
    val backupAccent: Color,
    val agentCard: Color,
    val agentAccent: Color,
    val storageCard: Color,
    val storageAccent: Color,
    val aiCard: Color,
    val aiAccent: Color,
    val warningCard: Color,
    val warningAccent: Color,
) {
    val accentGradient: Brush
        get() = Brush.linearGradient(listOf(accent, accent))

    val auroraGradient: Brush
        get() = Brush.linearGradient(listOf(accent, accent2))

    val backupGradient: Brush
        get() = Brush.linearGradient(listOf(accent, accent))

    val dropGradient: Brush
        get() = Brush.linearGradient(listOf(accent, accent))

    val cloudGradient: Brush
        get() = Brush.linearGradient(listOf(accent, accent))

    val memoriesGradient: Brush
        get() = Brush.linearGradient(listOf(accent, accent))

    val warningGradient: Brush
        get() = Brush.linearGradient(listOf(accent, accent))

    val storageGradient: Brush
        get() = Brush.linearGradient(listOf(accent, accent))

    val accentSoft: Color
        get() = accent.copy(alpha = if (isDark) 0.14f else 0.10f)

    val highlightBorder: Color
        get() = if (isDark) Color(0x3DFFFFFF) else Color(0xD9FFFFFF)

    val glassSurface: Color
        get() = if (isDark) surface.copy(alpha = 0.90f) else surface.copy(alpha = 0.92f)

    val glassElevated: Color
        get() = if (isDark) surface2.copy(alpha = 0.95f) else surface.copy(alpha = 0.96f)

    val glassSheenTop: Color
        get() = if (isDark) Color(0x18FFFFFF) else Color(0x99FFFFFF)

    val glassSheenBottom: Color
        get() = if (isDark) Color(0x03FFFFFF) else Color(0x22FFFFFF)

    fun cardSurface(role: CloudoraSemanticRole): Color = when (role) {
        CloudoraSemanticRole.NEUTRAL -> surface
        else -> cloudCard
    }

    fun roleAccent(role: CloudoraSemanticRole): Color = when (role) {
        CloudoraSemanticRole.NEUTRAL -> accent
        else -> accent2
    }

    fun roleBorder(role: CloudoraSemanticRole): Color = when (role) {
        CloudoraSemanticRole.NEUTRAL -> border
        else -> roleAccent(role).copy(alpha = if (isDark) 0.18f else 0.18f)
    }

    fun roleGradient(role: CloudoraSemanticRole): Brush = accentGradient

    fun roleHeroBrush(role: CloudoraSemanticRole): Brush {
        val base = cardSurface(role)
        val tint = roleAccent(role).copy(alpha = if (isDark) 0.08f else 0.06f)
        return Brush.linearGradient(listOf(base, tint, base))
    }
}

fun resolveCloudoraPalette(
    isDark: Boolean,
    preset: ThemePreset = ThemePreset.AURORA_CLOUD,
): CloudoraPalette {
    val isPure = preset == ThemePreset.PURE_OBSIDIAN
    val isMidnight = preset == ThemePreset.MIDNIGHT_INDIGO

    return if (isDark) {
        val bg = if (isMidnight) CloudoraColors.MidnightBgDark else CloudoraColors.BgDark
        val surface = if (isMidnight) CloudoraColors.MidnightSurfaceDark else CloudoraColors.SurfaceDark
        val surface2 = if (isMidnight) CloudoraColors.MidnightSurface2Dark else CloudoraColors.Surface2Dark
        val surface3 = if (isMidnight) CloudoraColors.MidnightSurface3Dark else CloudoraColors.Surface3Dark
        val minimal = if (isPure) CloudoraColors.AccentDark else CloudoraColors.MinimalAccentDark
        val tintedCard = if (isPure) surface else CloudoraColors.MinimalAccentSurfaceDark
        CloudoraPalette(
            isDark = true,
            preset = preset,
            bg = bg,
            surface = surface,
            surface2 = surface2,
            surface3 = surface3,
            border = CloudoraColors.BorderDark,
            accent = CloudoraColors.AccentDark,
            onAccent = CloudoraColors.OnAccentDark,
            ctaInk = CloudoraColors.CtaInkDark,
            secondary = CloudoraColors.SecondaryTextDark,
            accent2 = minimal,
            text = CloudoraColors.TextDark,
            secondaryText = CloudoraColors.SecondaryTextDark,
            muted = CloudoraColors.MutedDark,
            ok = minimal,
            okSoft = minimal.copy(alpha = 0.16f),
            warn = CloudoraColors.SecondaryTextDark,
            warnSoft = Color(0x20A2A7B0),
            danger = CloudoraColors.TextDark,
            dangerSoft = Color(0x20FFFFFF),
            cloudCard = tintedCard,
            cloudAccent = minimal,
            photosCard = surface,
            photosAccent = minimal,
            dropCard = tintedCard,
            dropAccent = minimal,
            backupCard = surface,
            backupAccent = minimal,
            agentCard = tintedCard,
            agentAccent = minimal,
            storageCard = surface,
            storageAccent = minimal,
            aiCard = surface,
            aiAccent = minimal,
            warningCard = surface,
            warningAccent = CloudoraColors.SecondaryTextDark,
        )
    } else {
        val bg = if (isMidnight) CloudoraColors.MidnightBgLight else CloudoraColors.BgLight
        val surface = CloudoraColors.SurfaceLight
        val minimal = if (isPure) CloudoraColors.AccentLight else CloudoraColors.MinimalAccentLight
        val tintedCard = if (isPure) surface else CloudoraColors.MinimalAccentSurfaceLight
        CloudoraPalette(
            isDark = false,
            preset = preset,
            bg = bg,
            surface = surface,
            surface2 = CloudoraColors.Surface2Light,
            surface3 = CloudoraColors.Surface3Light,
            border = CloudoraColors.BorderLight,
            accent = CloudoraColors.AccentLight,
            onAccent = CloudoraColors.OnAccentLight,
            ctaInk = CloudoraColors.OnAccentLight,
            secondary = CloudoraColors.SecondaryLight,
            accent2 = minimal,
            text = CloudoraColors.TextLight,
            secondaryText = CloudoraColors.SecondaryLight,
            muted = CloudoraColors.MutedLight,
            ok = minimal,
            okSoft = minimal.copy(alpha = 0.14f),
            warn = CloudoraColors.SecondaryLight,
            warnSoft = Color(0x16474C57),
            danger = CloudoraColors.TextLight,
            dangerSoft = Color(0x16111216),
            cloudCard = tintedCard,
            cloudAccent = minimal,
            photosCard = surface,
            photosAccent = minimal,
            dropCard = tintedCard,
            dropAccent = minimal,
            backupCard = surface,
            backupAccent = minimal,
            agentCard = tintedCard,
            agentAccent = minimal,
            storageCard = surface,
            storageAccent = minimal,
            aiCard = surface,
            aiAccent = minimal,
            warningCard = surface,
            warningAccent = CloudoraColors.SecondaryLight,
        )
    }
}

val DarkCloudoraPalette = resolveCloudoraPalette(isDark = true, preset = ThemePreset.AURORA_CLOUD)
val LightCloudoraPalette = resolveCloudoraPalette(isDark = false, preset = ThemePreset.AURORA_CLOUD)

val LocalCloudoraPalette = staticCompositionLocalOf { DarkCloudoraPalette }
