package com.cloudora.client.ui.theme

import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Shapes
import androidx.compose.runtime.Immutable
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/**
 * Restrained gallery shape tokens: 12dp cards/sheets, 8dp controls, full pill for chips.
 */
val CloudoraShapes = Shapes(
    extraSmall = RoundedCornerShape(6.dp),
    small = RoundedCornerShape(8.dp),
    medium = RoundedCornerShape(12.dp),
    large = RoundedCornerShape(14.dp),
    extraLarge = RoundedCornerShape(16.dp),
)

val PillShape = RoundedCornerShape(999.dp)
val ControlShape = RoundedCornerShape(8.dp)
val CardShape = RoundedCornerShape(12.dp)

@Immutable
object CloudoraSpacing {
    val xxs: Dp = 4.dp
    val xs: Dp = 8.dp
    val sm: Dp = 12.dp
    val md: Dp = 16.dp
    val lg: Dp = 20.dp
    val xl: Dp = 24.dp
    val xxl: Dp = 32.dp
}

object CloudoraMotion {
    const val FastMs = 140
    const val NormalMs = 200
}
