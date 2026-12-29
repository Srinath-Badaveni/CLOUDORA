package com.cloudora.client.ui.theme

import androidx.compose.runtime.Immutable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color

enum class ThemePreset(val label: String) {
    AURORA_CLOUD("Aurora Cloud"),
    MIDNIGHT_INDIGO("Midnight Indigo"),
    PURE_OBSIDIAN("Pure Obsidian"),
}

enum class CloudoraSemanticRole {
    NEUTRAL,
    CLOUD,
    DROP,
    BACKUP,
    AGENT,
    STORAGE,
    WARNING,
}

/**
 * Cloudora 2.1 Aurora Cloud color system:
 * 80% monochrome foundations + 20% controlled semantic accents (Indigo, Cyan, Mint, Amber).
 */
object CloudoraColors {
    // Signature Aurora accents
    val Indigo = Color(0xFF8585FF)
    val Cyan = Color(0xFF50D5DC)
    val Mint = Color(0xFF55D6A0)
    val Amber = Color(0xFFF2B86B)

    // Dark-mode tinted surfaces
    val IndigoSurfaceDark = Color(0xFF171A2B)
    val CyanSurfaceDark = Color(0xFF14252B)
    val MintSurfaceDark = Color(0xFF142820)
    val AmberSurfaceDark = Color(0xFF2B2118)

    // Light-mode tinted surfaces
    val IndigoSurfaceLight = Color(0xFFEEF0FF)
    val CyanSurfaceLight = Color(0xFFE5F6F7)
    val MintSurfaceLight = Color(0xFFE6F5EB)
    val AmberSurfaceLight = Color(0xFFFFF3E2)

    // Accessible light-mode semantic accents (higher contrast on ivory/tinted surfaces)
    val IndigoLightAccent = Color(0xFF4F46E5)
    val CyanLightAccent = Color(0xFF0E7490)
    val MintLightAccent = Color(0xFF0F766E)
    val AmberLightAccent = Color(0xFFB45309)

    // Dark theme neutrals (True AMOLED Obsidian + Crisp Pure White)
    val BgDark = Color(0xFF000000)
    val SurfaceDark = Color(0xFF151518)
    val Surface2Dark = Color(0xFF1F1F24)
    val Surface3Dark = Color(0xFF2B2B33)
    val BorderDark = Color(0x1EFFFFFF)
    val AccentDark = Color(0xFFFFFFFF)
    val OnAccentDark = Color(0xFF111216)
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

    // Midnight Indigo preset neutrals
    val MidnightBgDark = Color(0xFF070913)
    val MidnightSurfaceDark = Color(0xFF111424)
    val MidnightSurface2Dark = Color(0xFF191D33)
    val MidnightSurface3Dark = Color(0xFF232844)
    val MidnightBgLight = Color(0xFFF2F4FB)

    // Light theme neutrals (One UI Soft Ivory Canvas + Pure White Cards + Obsidian Black)
    val BgLight = Color(0xFFF3F4F8)
    val SurfaceLight = Color(0xFFFFFFFF)
    val Surface2Light = Color(0xFFE9ECF2)
    val Surface3Light = Color(0xFFDCDEE6)
    val BorderLight = Color(0x14000000)
    val AccentLight = Color(0xFF111216)
    val OnAccentLight = Color(0xFFFFFFFF)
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
    val preset: ThemePreset = ThemePreset.AURORA_CLOUD,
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
    val cloudCard: Color,
    val cloudAccent: Color,
    val dropCard: Color,
    val dropAccent: Color,
    val backupCard: Color,
    val backupAccent: Color,
    val agentCard: Color,
    val agentAccent: Color,
    val storageCard: Color,
    val storageAccent: Color,
    val warningCard: Color,
    val warningAccent: Color,
) {
    val accentGradient: Brush
        get() = Brush.linearGradient(listOf(accent, accent))

    val auroraGradient: Brush
        get() = Brush.linearGradient(listOf(cloudAccent, dropAccent))

    val accentSoft: Color
        get() = if (isDark) Color(0x26FFFFFF) else Color(0x16111216)

    val highlightBorder: Color
        get() = if (isDark) Color(0x3DFFFFFF) else Color(0xD9FFFFFF)

    val glassSurface: Color
        get() = if (isDark) surface.copy(alpha = 0.86f) else surface.copy(alpha = 0.88f)

    val glassElevated: Color
        get() = if (isDark) surface2.copy(alpha = 0.92f) else surface.copy(alpha = 0.94f)

    val glassSheenTop: Color
        get() = if (isDark) Color(0x1CFFFFFF) else Color(0x99FFFFFF)

    val glassSheenBottom: Color
        get() = if (isDark) Color(0x03FFFFFF) else Color(0x22FFFFFF)

    fun cardSurface(role: CloudoraSemanticRole): Color = when (role) {
        CloudoraSemanticRole.NEUTRAL -> surface
        CloudoraSemanticRole.CLOUD -> cloudCard
        CloudoraSemanticRole.DROP -> dropCard
        CloudoraSemanticRole.BACKUP -> backupCard
        CloudoraSemanticRole.AGENT -> agentCard
        CloudoraSemanticRole.STORAGE -> storageCard
        CloudoraSemanticRole.WARNING -> warningCard
    }

    fun roleAccent(role: CloudoraSemanticRole): Color = when (role) {
        CloudoraSemanticRole.NEUTRAL -> accent
        CloudoraSemanticRole.CLOUD -> cloudAccent
        CloudoraSemanticRole.DROP -> dropAccent
        CloudoraSemanticRole.BACKUP -> backupAccent
        CloudoraSemanticRole.AGENT -> agentAccent
        CloudoraSemanticRole.STORAGE -> storageAccent
        CloudoraSemanticRole.WARNING -> warningAccent
    }

    fun roleBorder(role: CloudoraSemanticRole): Color = when (role) {
        CloudoraSemanticRole.NEUTRAL -> border
        else -> roleAccent(role).copy(alpha = if (isDark) 0.28f else 0.22f)
    }

    fun roleHeroBrush(role: CloudoraSemanticRole): Brush {
        val base = cardSurface(role)
        val tint = roleAccent(role).copy(alpha = if (isDark) 0.14f else 0.10f)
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
        CloudoraPalette(
            isDark = true,
            preset = preset,
            bg = bg,
            surface = surface,
            surface2 = surface2,
            surface3 = surface3,
            border = CloudoraColors.BorderDark,
            accent = if (isMidnight) CloudoraColors.Indigo else CloudoraColors.AccentDark,
            onAccent = if (isMidnight) Color.White else CloudoraColors.OnAccentDark,
            secondary = CloudoraColors.SecondaryDark,
            accent2 = if (isPure) CloudoraColors.Accent2Dark else CloudoraColors.Indigo,
            text = CloudoraColors.TextDark,
            muted = CloudoraColors.MutedDark,
            ok = CloudoraColors.OkDark,
            okSoft = CloudoraColors.OkSoftDark,
            warn = CloudoraColors.WarnDark,
            warnSoft = CloudoraColors.WarnSoftDark,
            danger = CloudoraColors.DangerDark,
            dangerSoft = CloudoraColors.DangerSoftDark,
            cloudCard = if (isPure) surface else CloudoraColors.IndigoSurfaceDark,
            cloudAccent = if (isPure) CloudoraColors.AccentDark else CloudoraColors.Indigo,
            dropCard = if (isPure) surface else CloudoraColors.CyanSurfaceDark,
            dropAccent = if (isPure) CloudoraColors.AccentDark else CloudoraColors.Cyan,
            backupCard = if (isPure) surface else CloudoraColors.MintSurfaceDark,
            backupAccent = if (isPure) CloudoraColors.OkDark else CloudoraColors.Mint,
            agentCard = if (isPure) surface else CloudoraColors.IndigoSurfaceDark,
            agentAccent = if (isPure) CloudoraColors.AccentDark else CloudoraColors.Indigo,
            storageCard = if (isPure) surface else CloudoraColors.CyanSurfaceDark,
            storageAccent = if (isPure) CloudoraColors.AccentDark else CloudoraColors.Cyan,
            warningCard = if (isPure) surface else CloudoraColors.AmberSurfaceDark,
            warningAccent = if (isPure) CloudoraColors.WarnDark else CloudoraColors.Amber,
        )
    } else {
        val bg = if (isMidnight) CloudoraColors.MidnightBgLight else CloudoraColors.BgLight
        val surface = CloudoraColors.SurfaceLight
        CloudoraPalette(
            isDark = false,
            preset = preset,
            bg = bg,
            surface = surface,
            surface2 = CloudoraColors.Surface2Light,
            surface3 = CloudoraColors.Surface3Light,
            border = CloudoraColors.BorderLight,
            accent = if (isMidnight) CloudoraColors.IndigoLightAccent else CloudoraColors.AccentLight,
            onAccent = CloudoraColors.OnAccentLight,
            secondary = CloudoraColors.SecondaryLight,
            accent2 = if (isPure) CloudoraColors.Accent2Light else CloudoraColors.IndigoLightAccent,
            text = CloudoraColors.TextLight,
            muted = CloudoraColors.MutedLight,
            ok = CloudoraColors.OkLight,
            okSoft = CloudoraColors.OkSoftLight,
            warn = CloudoraColors.WarnLight,
            warnSoft = CloudoraColors.WarnSoftLight,
            danger = CloudoraColors.DangerLight,
            dangerSoft = CloudoraColors.DangerSoftLight,
            cloudCard = if (isPure) surface else CloudoraColors.IndigoSurfaceLight,
            cloudAccent = if (isPure) CloudoraColors.AccentLight else CloudoraColors.IndigoLightAccent,
            dropCard = if (isPure) surface else CloudoraColors.CyanSurfaceLight,
            dropAccent = if (isPure) CloudoraColors.AccentLight else CloudoraColors.CyanLightAccent,
            backupCard = if (isPure) surface else CloudoraColors.MintSurfaceLight,
            backupAccent = if (isPure) CloudoraColors.OkLight else CloudoraColors.MintLightAccent,
            agentCard = if (isPure) surface else CloudoraColors.IndigoSurfaceLight,
            agentAccent = if (isPure) CloudoraColors.AccentLight else CloudoraColors.IndigoLightAccent,
            storageCard = if (isPure) surface else CloudoraColors.CyanSurfaceLight,
            storageAccent = if (isPure) CloudoraColors.AccentLight else CloudoraColors.CyanLightAccent,
            warningCard = if (isPure) surface else CloudoraColors.AmberSurfaceLight,
            warningAccent = if (isPure) CloudoraColors.WarnLight else CloudoraColors.AmberLightAccent,
        )
    }
}

val DarkCloudoraPalette = resolveCloudoraPalette(isDark = true, preset = ThemePreset.AURORA_CLOUD)
val LightCloudoraPalette = resolveCloudoraPalette(isDark = false, preset = ThemePreset.AURORA_CLOUD)

val LocalCloudoraPalette = staticCompositionLocalOf { DarkCloudoraPalette }
