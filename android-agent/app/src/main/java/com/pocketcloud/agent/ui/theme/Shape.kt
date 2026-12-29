package com.pocketcloud.agent.ui.theme

import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Shapes
import androidx.compose.runtime.Immutable
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/**
 * Samsung One UI 9 squircle shape tokens (matching Cloudora Client): 26dp section cards, 20dp controls, pill chips/buttons.
 */
val CloudoraShapes = Shapes(
    extraSmall = RoundedCornerShape(10.dp),
    small = RoundedCornerShape(14.dp),
    medium = RoundedCornerShape(20.dp),
    large = RoundedCornerShape(26.dp),
    extraLarge = RoundedCornerShape(28.dp),
)

val PillShape = RoundedCornerShape(999.dp)
val ControlShape = RoundedCornerShape(20.dp)
val CardShape = RoundedCornerShape(26.dp)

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
    const val FastMs = 130
    const val NormalMs = 210
    const val SlowMs = 320
    const val SpringDamping = 0.72f
    const val SpringStiffness = 560f
}

@Immutable
data class CloudoraMotionConfig(
    val reduceMotion: Boolean = false,
    val hapticsEnabled: Boolean = true,
) {
    fun duration(ms: Int): Int = if (reduceMotion) 0 else ms
}
