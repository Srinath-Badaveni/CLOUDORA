package com.presentplus.app.core.designsystem.theme

import android.animation.ValueAnimator
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.FiniteAnimationSpec
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.runtime.Composable
import androidx.compose.runtime.ReadOnlyComposable
import androidx.compose.ui.platform.LocalInspectionMode

object PresentMotion {
    const val BUTTON_MS = 120
    const val CARD_MS = 160
    const val SCREEN_MS = 220
    const val BOTTOM_SHEET_MS = 250
    const val PROGRESS_MS = 400
    const val ACHIEVEMENT_MS = 600

    val StandardEasing = CubicBezierEasing(0.2f, 0.0f, 0.0f, 1.0f)

    @Composable
    @ReadOnlyComposable
    fun animationsEnabled(): Boolean {
        if (LocalInspectionMode.current) return false
        return runCatching { ValueAnimator.areAnimatorsEnabled() }.getOrDefault(true)
    }

    @Composable
    fun <T> durationSpec(durationMillis: Int): FiniteAnimationSpec<T> {
        val actual = if (animationsEnabled()) durationMillis else 0
        return tween(durationMillis = actual, easing = StandardEasing)
    }

    @Composable
    fun <T> gentleSpring(): FiniteAnimationSpec<T> {
        return if (animationsEnabled()) {
            spring(dampingRatio = Spring.DampingRatioNoBouncy, stiffness = Spring.StiffnessMediumLow)
        } else {
            tween(durationMillis = 0)
        }
    }
}
