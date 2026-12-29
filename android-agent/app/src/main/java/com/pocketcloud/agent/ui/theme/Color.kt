package com.pocketcloud.agent.ui.theme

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
    PHOTOS,
    DROP,
    BACKUP,
    AGENT,
    STORAGE,
    AI,
    WARNING,
}

/**
 * Cloudora Premium Multicolor Dark AMOLED Design System (shared with Cloudora Client):
 * True #000000 AMOLED canvas + #151619/#1D2024 neutral dark surfaces +
 * selective category accents (Indigo, Rose, Emerald, Cyan, Electric Blue, Lavender, Champagne).
 */
object CloudoraColors {
    // Core Dark AMOLED tokens
    val BgDark = Color(0xFF000000)
    val SurfaceDark = Color(0xFF151619)
    val Surface2Dark = Color(0xFF1D2024)
    val Surface3Dark = Color(0xFF262930)
    val BorderDark = Color(0xFF262930)
    val TextDark = Color(0xFFF5F6F8)
    val SecondaryTextDark = Color(0xFFA2A7B0)
    val MutedDark = Color(0xFF6E737D)
    val CtaInkDark = Color(0xFF0B0D0F)

    // Category Accents
    val Indigo = Color(0xFF9B8CFF)
    val Violet = Color(0xFFB19CFF)
    val Rose = Color(0xFFF2A6C5)
    val Emerald = Color(0xFF55D6A0)
    val Mint = Color(0xFFA3E6B7)
    val Cyan = Color(0xFF50D5DC)
    val ElectricBlue = Color(0xFF63B8FF)
    val Lavender = Color(0xFFC3A6FF)
    val Champagne = Color(0xFFF2BD78)
    val WarmAmber = Color(0xFFE5A65A)

    // Accessible Light-Mode Category Accents
    val IndigoLight = Color(0xFF5B4CE6)
    val RoseLight = Color(0xFFC83E78)
    val EmeraldLight = Color(0xFF0F8A5A)
    val CyanLight = Color(0xFF088395)
    val ElectricBlueLight = Color(0xFF1D74D6)
    val LavenderLight = Color(0xFF7B4CE2)
    val ChampagneLight = Color(0xFFB4690E)

    // Dark-mode tinted surfaces
    val IndigoSurfaceDark = Color(0xFF171626)
    val RoseSurfaceDark = Color(0xFF23161E)
    val EmeraldSurfaceDark = Color(0xFF13221C)
    val CyanSurfaceDark = Color(0xFF132126)
    val BlueSurfaceDark = Color(0xFF131D29)
    val LavenderSurfaceDark = Color(0xFF1C1728)
    val AmberSurfaceDark = Color(0xFF241D14)

    // Light-mode tinted surfaces
    val IndigoSurfaceLight = Color(0xFFEEECFF)
    val RoseSurfaceLight = Color(0xFFFDECF3)
    val EmeraldSurfaceLight = Color(0xFFE6F7EF)
    val CyanSurfaceLight = Color(0xFFE5F6F8)
    val BlueSurfaceLight = Color(0xFFE8F2FF)
    val LavenderSurfaceLight = Color(0xFFF2ECFF)
    val AmberSurfaceLight = Color(0xFFFFF3E2)

    val AccentDark = Indigo
    val OnAccentDark = CtaInkDark
    val SecondaryDark = SecondaryTextDark
    val Accent2Dark = Cyan
    val OkDark = Emerald
    val OkSoftDark = Color(0x2655D6A0)
    val WarnDark = Champagne
    val WarnSoftDark = Color(0x26F2BD78)
    val DangerDark = Color(0xFFFF5C6C)
    val DangerSoftDark = Color(0x26FF5C6C)

    // Midnight Indigo preset neutrals
    val MidnightBgDark = Color(0xFF050711)
    val MidnightSurfaceDark = Color(0xFF121422)
    val MidnightSurface2Dark = Color(0xFF1A1D30)
    val MidnightSurface3Dark = Color(0xFF242840)
    val MidnightBgLight = Color(0xFFF2F4FB)

    // Light theme neutrals (One UI Soft Ivory Canvas + Pure White Cards)
    val BgLight = Color(0xFFF3F4F8)
    val SurfaceLight = Color(0xFFFFFFFF)
    val Surface2Light = Color(0xFFE9ECF2)
    val Surface3Light = Color(0xFFDCDEE6)
    val BorderLight = Color(0x16000000)
    val AccentLight = Color(0xFF111216)
    val OnAccentLight = Color(0xFFFFFFFF)
    val SecondaryLight = Color(0xFF474C57)
    val Accent2Light = IndigoLight
    val TextLight = Color(0xFF111216)
    val MutedLight = Color(0xFF636873)
    val OkLight = EmeraldLight
    val OkSoftLight = Color(0x1F0F8A5A)
    val WarnLight = ChampagneLight
    val WarnSoftLight = Color(0x1FB4690E)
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
        get() = Brush.linearGradient(listOf(cloudAccent, CloudoraColors.Violet))

    val auroraGradient: Brush
        get() = Brush.linearGradient(listOf(cloudAccent, dropAccent))

    val backupGradient: Brush
        get() = Brush.linearGradient(listOf(CloudoraColors.Emerald, CloudoraColors.Mint))

    val dropGradient: Brush
        get() = Brush.linearGradient(listOf(CloudoraColors.Cyan, CloudoraColors.ElectricBlue))

    val cloudGradient: Brush
        get() = Brush.linearGradient(listOf(CloudoraColors.Indigo, CloudoraColors.Violet))

    val memoriesGradient: Brush
        get() = Brush.linearGradient(listOf(CloudoraColors.Lavender, CloudoraColors.Rose))

    val warningGradient: Brush
        get() = Brush.linearGradient(listOf(CloudoraColors.Champagne, CloudoraColors.WarmAmber))

    val storageGradient: Brush
        get() = Brush.linearGradient(listOf(CloudoraColors.ElectricBlue, CloudoraColors.Cyan))

    val accentSoft: Color
        get() = accent.copy(alpha = if (isDark) 0.15f else 0.12f)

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
        CloudoraSemanticRole.CLOUD -> cloudCard
        CloudoraSemanticRole.PHOTOS -> photosCard
        CloudoraSemanticRole.DROP -> dropCard
        CloudoraSemanticRole.BACKUP -> backupCard
        CloudoraSemanticRole.AGENT -> agentCard
        CloudoraSemanticRole.STORAGE -> storageCard
        CloudoraSemanticRole.AI -> aiCard
        CloudoraSemanticRole.WARNING -> warningCard
    }

    fun roleAccent(role: CloudoraSemanticRole): Color = when (role) {
        CloudoraSemanticRole.NEUTRAL -> accent
        CloudoraSemanticRole.CLOUD -> cloudAccent
        CloudoraSemanticRole.PHOTOS -> photosAccent
        CloudoraSemanticRole.DROP -> dropAccent
        CloudoraSemanticRole.BACKUP -> backupAccent
        CloudoraSemanticRole.AGENT -> agentAccent
        CloudoraSemanticRole.STORAGE -> storageAccent
        CloudoraSemanticRole.AI -> aiAccent
        CloudoraSemanticRole.WARNING -> warningAccent
    }

    fun roleBorder(role: CloudoraSemanticRole): Color = when (role) {
        CloudoraSemanticRole.NEUTRAL -> border
        else -> roleAccent(role).copy(alpha = if (isDark) 0.14f else 0.22f)
    }

    fun roleGradient(role: CloudoraSemanticRole): Brush = when (role) {
        CloudoraSemanticRole.BACKUP -> backupGradient
        CloudoraSemanticRole.DROP -> dropGradient
        CloudoraSemanticRole.CLOUD, CloudoraSemanticRole.AGENT -> cloudGradient
        CloudoraSemanticRole.PHOTOS, CloudoraSemanticRole.AI -> memoriesGradient
        CloudoraSemanticRole.STORAGE -> storageGradient
        CloudoraSemanticRole.WARNING -> warningGradient
        CloudoraSemanticRole.NEUTRAL -> accentGradient
    }

    fun roleHeroBrush(role: CloudoraSemanticRole): Brush {
        val base = cardSurface(role)
        val tint = roleAccent(role).copy(alpha = if (isDark) 0.13f else 0.09f)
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
            accent = if (isPure) Color(0xFFFFFFFF) else CloudoraColors.Indigo,
            onAccent = CloudoraColors.CtaInkDark,
            ctaInk = CloudoraColors.CtaInkDark,
            secondary = CloudoraColors.SecondaryTextDark,
            accent2 = if (isPure) Color(0xFFE5E7EB) else CloudoraColors.Cyan,
            text = CloudoraColors.TextDark,
            secondaryText = CloudoraColors.SecondaryTextDark,
            muted = CloudoraColors.MutedDark,
            ok = CloudoraColors.Emerald,
            okSoft = CloudoraColors.OkSoftDark,
            warn = CloudoraColors.Champagne,
            warnSoft = CloudoraColors.WarnSoftDark,
            danger = CloudoraColors.DangerDark,
            dangerSoft = CloudoraColors.DangerSoftDark,
            cloudCard = if (isPure) surface else CloudoraColors.IndigoSurfaceDark,
            cloudAccent = if (isPure) Color(0xFFFFFFFF) else CloudoraColors.Indigo,
            photosCard = if (isPure) surface else CloudoraColors.RoseSurfaceDark,
            photosAccent = if (isPure) Color(0xFFE5E7EB) else CloudoraColors.Rose,
            dropCard = if (isPure) surface else CloudoraColors.CyanSurfaceDark,
            dropAccent = if (isPure) Color(0xFFFFFFFF) else CloudoraColors.Cyan,
            backupCard = if (isPure) surface else CloudoraColors.EmeraldSurfaceDark,
            backupAccent = CloudoraColors.Emerald,
            agentCard = if (isPure) surface else CloudoraColors.IndigoSurfaceDark,
            agentAccent = if (isPure) Color(0xFFFFFFFF) else CloudoraColors.Indigo,
            storageCard = if (isPure) surface else CloudoraColors.BlueSurfaceDark,
            storageAccent = if (isPure) Color(0xFFE5E7EB) else CloudoraColors.ElectricBlue,
            aiCard = if (isPure) surface else CloudoraColors.LavenderSurfaceDark,
            aiAccent = if (isPure) Color(0xFFE5E7EB) else CloudoraColors.Lavender,
            warningCard = if (isPure) surface else CloudoraColors.AmberSurfaceDark,
            warningAccent = CloudoraColors.Champagne,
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
            accent = if (isPure) CloudoraColors.AccentLight else CloudoraColors.IndigoLight,
            onAccent = CloudoraColors.OnAccentLight,
            ctaInk = CloudoraColors.CtaInkDark,
            secondary = CloudoraColors.SecondaryLight,
            accent2 = if (isPure) CloudoraColors.Accent2Light else CloudoraColors.CyanLight,
            text = CloudoraColors.TextLight,
            secondaryText = CloudoraColors.SecondaryLight,
            muted = CloudoraColors.MutedLight,
            ok = CloudoraColors.OkLight,
            okSoft = CloudoraColors.OkSoftLight,
            warn = CloudoraColors.WarnLight,
            warnSoft = CloudoraColors.WarnSoftLight,
            danger = CloudoraColors.DangerLight,
            dangerSoft = CloudoraColors.DangerSoftLight,
            cloudCard = if (isPure) surface else CloudoraColors.IndigoSurfaceLight,
            cloudAccent = if (isPure) CloudoraColors.AccentLight else CloudoraColors.IndigoLight,
            photosCard = if (isPure) surface else CloudoraColors.RoseSurfaceLight,
            photosAccent = if (isPure) CloudoraColors.AccentLight else CloudoraColors.RoseLight,
            dropCard = if (isPure) surface else CloudoraColors.CyanSurfaceLight,
            dropAccent = if (isPure) CloudoraColors.AccentLight else CloudoraColors.CyanLight,
            backupCard = if (isPure) surface else CloudoraColors.EmeraldSurfaceLight,
            backupAccent = CloudoraColors.EmeraldLight,
            agentCard = if (isPure) surface else CloudoraColors.IndigoSurfaceLight,
            agentAccent = if (isPure) CloudoraColors.AccentLight else CloudoraColors.IndigoLight,
            storageCard = if (isPure) surface else CloudoraColors.BlueSurfaceLight,
            storageAccent = if (isPure) CloudoraColors.AccentLight else CloudoraColors.ElectricBlueLight,
            aiCard = if (isPure) surface else CloudoraColors.LavenderSurfaceLight,
            aiAccent = if (isPure) CloudoraColors.AccentLight else CloudoraColors.LavenderLight,
            warningCard = if (isPure) surface else CloudoraColors.AmberSurfaceLight,
            warningAccent = CloudoraColors.ChampagneLight,
        )
    }
}

val DarkCloudoraPalette = resolveCloudoraPalette(isDark = true, preset = ThemePreset.AURORA_CLOUD)
val LightCloudoraPalette = resolveCloudoraPalette(isDark = false, preset = ThemePreset.AURORA_CLOUD)

val LocalCloudoraPalette = staticCompositionLocalOf { DarkCloudoraPalette }
