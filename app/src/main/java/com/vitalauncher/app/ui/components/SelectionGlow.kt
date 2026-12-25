package com.vitalauncher.app.ui.components

import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import com.vitalauncher.app.ui.theme.VitaColors

/** The breathing fill strength shared by every selection cursor. Read it only while drawing. */
@Composable
internal fun rememberSelectionPulse(): State<Float> =
    rememberInfiniteTransition(label = "selectionPulse").animateFloat(
        initialValue = 0.08f,
        targetValue = 0.34f,
        animationSpec = infiniteRepeatable(tween(650), RepeatMode.Reverse),
        label = "selectionPulse",
    )

/** The launcher's selection cursor: a pulsing fill, a crisp outline [line] thick centered on
 * [bounds], and a soft halo reaching one more [line] to either side of it. */
internal fun DrawScope.drawSelectionGlow(
    bounds: Rect,
    corner: Float,
    line: Float,
    pulse: Float,
    alpha: Float = 1f,
) {
    val radius = CornerRadius(corner)
    val color = VitaColors.GrabbedRing
    drawRoundRect(color, bounds.topLeft, bounds.size, radius, alpha = pulse * alpha)
    drawRoundRect(color, bounds.topLeft, bounds.size, radius, Stroke(line * 3f), alpha = 0.3f * alpha)
    drawRoundRect(color, bounds.topLeft, bounds.size, radius, Stroke(line), alpha = alpha)
}
