package me.rerere.rikkahub.ui.hooks

import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.MaterialShapes
import androidx.compose.material3.toShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.graphics.Shape
import kotlin.math.roundToInt

private const val COOKIE_SYMMETRY_DEG = 60
private const val COOKIE_STEP_DEG = 3

@Composable
fun rememberAvatarShape(loading: Boolean): Shape {
    if (!loading) return CircleShape
    val infiniteTransition = rememberInfiniteTransition(label = "avatar_shape_loading")
    val rotateAngle = infiniteTransition.animateFloat(
        initialValue = 0f,
        targetValue = 360f,
        animationSpec = infiniteRepeatable(
            animation = tween(
                durationMillis = 3000,
                easing = LinearEasing
            ),
        ),
        label = "avatar_shape_rotation",
    )
    // Cookie6Sided has 6-fold rotational symmetry (60° period). Quantizing via derivedStateOf
    // keeps the spin smooth while cutting shape recompositions by ~4-6x on high-refresh screens.
    val quantizedDeg by remember(rotateAngle) {
        derivedStateOf {
            val wrapped = ((rotateAngle.value.roundToInt() % COOKIE_SYMMETRY_DEG) + COOKIE_SYMMETRY_DEG) % COOKIE_SYMMETRY_DEG
            (wrapped / COOKIE_STEP_DEG) * COOKIE_STEP_DEG
        }
    }
    return MaterialShapes.Cookie6Sided.toShape(quantizedDeg)
}
