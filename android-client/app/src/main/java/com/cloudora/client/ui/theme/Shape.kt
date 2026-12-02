package com.cloudora.client.ui.theme

import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Shapes
import androidx.compose.runtime.Immutable
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/**
 * Shape tokens: 20dp cards/sheets, 14dp inputs/buttons, full pill for chips.
 */
val CloudoraShapes = Shapes(
    extraSmall = RoundedCornerShape(10.dp),
    small = RoundedCornerShape(14.dp),
    medium = RoundedCornerShape(20.dp),
    large = RoundedCornerShape(20.dp),
    extraLarge = RoundedCornerShape(24.dp),
)

val PillShape = RoundedCornerShape(999.dp)
val ControlShape = RoundedCornerShape(14.dp)
val CardShape = RoundedCornerShape(20.dp)

/**
 * 4pt spacing grid.
 */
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
    const val FastMs = 150
    const val NormalMs = 220
}
