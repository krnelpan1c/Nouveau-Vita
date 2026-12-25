package com.vitalauncher.app.ui.components

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.VectorConverter
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.animateValueAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.unit.dp
import com.vitalauncher.app.ui.theme.VitaColors
import kotlinx.coroutines.flow.first

/** Thickness of the cursor's outline. Its halo reaches one more line to either side. */
internal val CURSOR_LINE = 2.2.dp

/** How far outside its target the cursor starts when it appears. */
private val CURSOR_SPAWN_SPREAD = 18.dp

private const val CURSOR_STIFFNESS = 420f

/** How the cursor glides. A bubble being carried uses it too, so that the two move as one. */
internal val CURSOR_SPRING = spring<Float>(Spring.DampingRatioNoBouncy, CURSOR_STIFFNESS)

private val CURSOR_RECT_SPRING = spring(
    Spring.DampingRatioNoBouncy,
    CURSOR_STIFFNESS,
    visibilityThreshold = Rect(0.5f, 0.5f, 0.5f, 0.5f),
)

/**
 * The launcher's one selection cursor, used by the bubble grids, menus and LiveArea cards. It closes
 * in on [target] (in this element's own pixels) when it first appears, glides whenever [target]
 * moves, and pulses. Set [ready] to hold back its appearance until something else has finished.
 */
@Composable
internal fun Modifier.selectionCursor(
    target: Rect,
    corner: Float = target.height / 2f,
    ready: () -> Boolean = { true },
): Modifier {
    // All of these are read only while drawing, so an animating cursor never recomposes anything.
    val rect = animateValueAsState(target, Rect.VectorConverter, CURSOR_RECT_SPRING, label = "cursorRect")
    val radius = animateFloatAsState(corner, CURSOR_SPRING, label = "cursorCorner")
    val pulse = rememberInfiniteTransition(label = "cursorPulse").animateFloat(
        initialValue = 0.08f,
        targetValue = 0.34f,
        animationSpec = infiniteRepeatable(tween(650), RepeatMode.Reverse),
        label = "cursorPulse",
    )
    val appear = remember { Animatable(0f) }
    LaunchedEffect(Unit) {
        snapshotFlow(ready).first { it }
        appear.animateTo(1f, tween(220))
    }
    return drawBehind {
        val shown = appear.value
        if (shown <= 0f) return@drawBehind
        val bounds = rect.value.inflate(CURSOR_SPAWN_SPREAD.toPx() * (1f - shown))
        val corners = CornerRadius(radius.value + (bounds.height - rect.value.height) / 2f)
        val line = CURSOR_LINE.toPx()
        val color = VitaColors.GrabbedRing
        drawRoundRect(color, bounds.topLeft, bounds.size, corners, alpha = pulse.value * shown)
        drawRoundRect(color, bounds.topLeft, bounds.size, corners, Stroke(line * 3f), alpha = 0.3f * shown)
        drawRoundRect(color, bounds.topLeft, bounds.size, corners, Stroke(line), alpha = shown)
    }
}
