package com.vitalauncher.app.ui.components

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.onPlaced
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Dp
import com.vitalauncher.app.model.AppInfo
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

private const val TURN_MS = 330f
private const val ACCEL_MS = 80f
private const val DECEL_MS = 120f
// The speed ramps average half speed, so one full turn ends here.
private const val ARRIVAL_MS = TURN_MS + (ACCEL_MS + DECEL_MS) / 2f
private const val PEAK_SCALE = 2.4f

private fun turnsAt(ms: Float): Float {
    val remaining = ARRIVAL_MS - ms
    return when {
        ms < ACCEL_MS -> ms * ms / (2f * ACCEL_MS * TURN_MS)
        remaining <= 0f -> 1f
        remaining < DECEL_MS -> 1f - remaining * remaining / (2f * DECEL_MS * TURN_MS)
        else -> (ms - ACCEL_MS / 2f) / TURN_MS
    }
}

/** Fraction of the original distance from the center: a small outward swing, then inward. */
private fun distanceAt(ms: Float): Float {
    val lift = 1f + 0.3f * ms.ramp(0f, 150f)
    val remaining = 1f - ms.ramp(150f, ARRIVAL_MS)
    return lift * remaining
}

internal fun Float.ramp(start: Float, end: Float): Float {
    val t = ((this - start) / (end - start)).coerceIn(0f, 1f)
    return t * t * (3f - 2f * t)
}

@Composable
fun LaunchableAppBubble(
    app: AppInfo,
    liveArea: LiveAreaState,
    size: Dp,
    onLongClick: () -> Unit,
) {
    val key = remember(app) { app.key }
    // All pages stay composed. Only the selected icon needs to change visibility.
    val lifted by remember(liveArea, key) {
        derivedStateOf { liveArea.opening?.app?.key == key }
    }
    DisposableEffect(liveArea, key) {
        onDispose { liveArea.bubbles.remove(key) }
    }
    AppBubble(
        app = app,
        size = size,
        // Leave the label in the departing grid. Only the glass bubble lifts out.
        bubbleModifier = Modifier
            .onPlaced { liveArea.bubbles[key] = it }
            .alpha(if (lifted) 0f else 1f),
        onClick = remember(liveArea, app) { { liveArea.open(app) } },
        onLongClick = onLongClick,
    )
}

/** The tapped bubble swinging to the center, turning once, and dissolving over its new card. */
@Composable
internal fun SpinningBubble(opening: CardOpening) {
    val origin = opening.origin ?: return
    val diameter = with(LocalDensity.current) { origin.width.toDp() }
    BoxWithConstraints(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        val fromCenter = origin.center - Offset(constraints.maxWidth / 2f, constraints.maxHeight / 2f)
        // A fading layer is clipped to its bounds, so leave room around the bubble for its shadow.
        Box(
            Modifier
                .size(diameter * 1.6f)
                .graphicsLayer {
                    val ms = opening.elapsedMs
                    val distance = distanceAt(ms)
                    translationX = fromCenter.x * distance
                    translationY = fromCenter.y * distance
                    scaleX = 1f + (PEAK_SCALE - 1f) * ms.ramp(20f, 260f)
                    scaleY = scaleX
                    alpha = 1f - ms.ramp(290f, 540f)
                },
            contentAlignment = Alignment.Center,
        ) {
            Box(
                Modifier.size(diameter).drawWithContent {
                    val radians = turnsAt(opening.elapsedMs) * 2 * PI
                    val facing = cos(radians).toFloat()
                    val side = sin(radians).toFloat()
                    drawGlass(facing, side, behind = true)
                    drawContent()
                    drawGlass(facing, side, behind = false)
                },
            ) {
                AppBubble(
                    app = opening.app,
                    size = diameter,
                    showLabel = false,
                    modifier = Modifier.graphicsLayer {
                        rotationY = turnsAt(opening.elapsedMs) * 360f
                        cameraDistance = size.width * 5f
                    },
                )
            }
        }
    }
}

// Project a rounded glass edge around the rotating face so it retains some thickness
// even at 90 degrees. The frosted back obscures the reversed icon during the turn.
private fun DrawScope.drawGlass(facing: Float, side: Float, behind: Boolean) {
    val depth = 0.32f * side
    val width = sqrt(facing * facing + depth * depth)
    scale(width, 1f) {
        if (behind) {
            drawCircle(
                Brush.horizontalGradient(
                    listOf(Color(0xFF9EC6FC), Color(0xFF254775), Color(0xFFBCDFFF)),
                ),
                alpha = (1f - facing).coerceIn(0f, 1f),
            )
        } else {
            if (facing < 0f) drawCircle(Color(0xFF9198A4), alpha = -0.82f * facing)
            drawCircle(
                Brush.radialGradient(
                    listOf(Color.White, Color(0xFFBDDFFF), Color.Transparent),
                    center = center - Offset(side * size.width * 0.34f, size.height * 0.1f),
                    radius = size.width * 0.6f,
                ),
                alpha = side * side * 0.78f,
            )
        }
    }
}
