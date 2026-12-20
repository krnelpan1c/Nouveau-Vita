package com.vitalauncher.app.ui.components

import android.animation.ValueAnimator
import androidx.activity.compose.BackHandler
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.onPlaced
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.toSize
import com.vitalauncher.app.audio.SoundManager
import com.vitalauncher.app.model.AppInfo
import kotlinx.coroutines.delay
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

private const val LAUNCH_MS = 1540f // Duration of res/raw/icon_spin.ogg
private const val MOTION_RATE = 1.5f
private const val TURN_MS = 440f
private const val TURNS = 2f
private const val ACCEL_MS = 220f
private const val DECEL_MS = 420f
// The speed ramps average half speed. Motion timings below are before applying MOTION_RATE.
private const val ARRIVAL_MS = TURNS * TURN_MS + (ACCEL_MS + DECEL_MS) / 2f
private const val SETTLED_MS = ARRIVAL_MS + 160f
private const val SETTLED_SCALE = 2.5f
private const val RECENT_SLIDE_MS = 240
private const val RECENT_HOLD_MS = 180L

/** Activity-local so a launch never gets replayed after recreation. */
@Stable
class AppLaunchTransition(
    private val animationEnabled: () -> Boolean,
    internal val onLaunch: (AppInfo) -> Boolean,
) {
    internal val bubbles = mutableMapOf<String, LayoutCoordinates>()
    var active by mutableStateOf<LaunchMotion?>(null)
        private set

    val gridExit: Float get() = active?.gridExit ?: 0f

    fun start(app: AppInfo) = start(app, fromRecents = false)
    fun startRecent(app: AppInfo) = start(app, fromRecents = true)

    private fun start(app: AppInfo, fromRecents: Boolean) {
        if (active != null) return
        if (!animationEnabled() || !ValueAnimator.areAnimatorsEnabled()) {
            onLaunch(app)
            return
        }
        // Recents can refer to an app in a closed folder or on another page.
        if (fromRecents) {
            active = RecentLaunch(app)
            return
        }
        // Resolve the position once on activation, even if the pager just moved.
        val bubble = bubbles[app.key]
        if (bubble?.isAttached != true) {
            onLaunch(app)
            return
        }
        active = BubbleLaunch(app, Rect(bubble.positionInRoot(), bubble.size.toSize()))
        SoundManager.playIconSpin()
    }

    fun reset() {
        val launch = active
        if (launch is BubbleLaunch && !launch.handedOff) SoundManager.stopIconSpin()
        active = null
    }
}

sealed class LaunchMotion(val app: AppInfo) {
    var handedOff = false
    abstract val gridExit: Float
    abstract suspend fun animate()
}

class RecentLaunch(app: AppInfo) : LaunchMotion(app) {
    private val slide = Animatable(0f)
    override val gridExit: Float get() = slide.value

    override suspend fun animate() {
        SoundManager.playPageSwipe()
        slide.animateTo(1f, tween(RECENT_SLIDE_MS))
        delay(RECENT_HOLD_MS)
    }
}

class BubbleLaunch(app: AppInfo, val origin: Rect) : LaunchMotion(app) {
    private val startNanos = System.nanoTime()
    var elapsedMs by mutableFloatStateOf(0f)
        private set

    override val gridExit: Float
        get() {
            val t = (elapsedMs / 150f).coerceIn(0f, 1f)
            return t * t * (2f - t)
        }

    val turns: Float
        get() {
            val ms = elapsedMs
            val remaining = ARRIVAL_MS - ms
            return when {
                ms < ACCEL_MS -> ms * ms / (2f * ACCEL_MS * TURN_MS)
                remaining <= 0f -> TURNS
                remaining < DECEL_MS -> TURNS - remaining * remaining / (2f * DECEL_MS * TURN_MS)
                else -> (ms - ACCEL_MS / 2f) / TURN_MS
            }
        }

    val distanceFromCenter: Float
        get() {
            // Keep the initial outward lift, then ease into the center as the spin slows.
            val lift = 1f + 0.25f * elapsedMs.ramp(30f, 175f)
            val remaining = 1f - elapsedMs.ramp(175f, ARRIVAL_MS)
            return lift * remaining * remaining
        }

    val scale: Float
        get() {
            val swell = elapsedMs.ramp(ARRIVAL_MS - DECEL_MS, ARRIVAL_MS)
            val settle = elapsedMs.ramp(ARRIVAL_MS, SETTLED_MS)
            return 1f + (SETTLED_SCALE - 1f) * elapsedMs.ramp(35f, 600f) + 0.12f * (swell - settle)
        }

    override suspend fun animate() {
        // Hold the settled pose until the normal-speed spin sound finishes.
        var realMs = 0f
        while (realMs < LAUNCH_MS) {
            realMs = withFrameNanos { now -> (now - startNanos) / 1_000_000f }
            elapsedMs = (realMs * MOTION_RATE).coerceIn(0f, SETTLED_MS)
        }
    }
}

@Composable
fun LaunchableAppBubble(
    app: AppInfo,
    transition: AppLaunchTransition,
    size: Dp,
    onLongClick: () -> Unit,
) {
    val key = remember(app) { app.key }
    // All pages stay composed. Only the selected icon needs to change visibility.
    val lifted by remember(transition, key) {
        derivedStateOf { (transition.active as? BubbleLaunch)?.app?.key == key }
    }
    DisposableEffect(transition, key) {
        onDispose { transition.bubbles.remove(key) }
    }
    AppBubble(
        app = app,
        size = size,
        // Leave the label in the departing grid. Only the glass bubble lifts out.
        bubbleModifier = Modifier
            .onPlaced { transition.bubbles[key] = it }
            .alpha(if (lifted) 0f else 1f),
        onClick = remember(transition, app) { { transition.start(app) } },
        onLongClick = onLongClick,
    )
}

private fun Float.ramp(start: Float, end: Float): Float {
    val t = ((this - start) / (end - start)).coerceIn(0f, 1f)
    return t * t * (3f - 2f * t)
}

@Composable
fun LaunchBubbleOverlay(transition: AppLaunchTransition) {
    val launch = transition.active ?: return
    BackHandler { transition.reset() }
    LaunchedEffect(launch) {
        launch.animate()
        if (transition.active !== launch) return@LaunchedEffect
        launch.handedOff = transition.onLaunch(launch.app)
        // Some shortcuts finish without ever taking the launcher out of the foreground.
        // Keep the final frame for the window animation, then release input in that case too.
        if (launch.handedOff) delay(1000)
        if (transition.active === launch) transition.reset()
    }

    when (launch) {
        is RecentLaunch -> RecentLaunchPage(launch)
        is BubbleLaunch -> SpinningLaunchBubble(launch)
    }
}

@Composable
private fun RecentLaunchPage(launch: RecentLaunch) {
    // The incoming page stays exactly one screen width to the right of the departing grid.
    Box(
        modifier = Modifier.fillMaxSize().graphicsLayer {
            translationX = size.width * (1f - launch.gridExit)
        },
        contentAlignment = Alignment.Center,
    ) {
        AppBubble(
            app = launch.app,
            size = GRID_BUBBLE_SIZE,
            showLabel = false,
            modifier = Modifier.graphicsLayer {
                scaleX = SETTLED_SCALE
                scaleY = SETTLED_SCALE
            },
        )
    }
}

@Composable
private fun SpinningLaunchBubble(launch: BubbleLaunch) {
    val origin = launch.origin
    val diameter = with(LocalDensity.current) { origin.width.toDp() }
    BoxWithConstraints(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        val fromCenter = origin.center - Offset(constraints.maxWidth / 2f, constraints.maxHeight / 2f)
        Box(
            Modifier
                .size(diameter)
                .graphicsLayer {
                    val distance = launch.distanceFromCenter
                    translationX = fromCenter.x * distance
                    translationY = fromCenter.y * distance
                    scaleX = launch.scale
                    scaleY = scaleX
                }
                .drawWithContent {
                    val radians = launch.turns * 2 * PI
                    val facing = cos(radians).toFloat()
                    val side = sin(radians).toFloat()
                    drawGlass(facing, side, behind = true)
                    drawContent()
                    drawGlass(facing, side, behind = false)
                },
        ) {
            AppBubble(
                app = launch.app,
                size = diameter,
                showLabel = false,
                modifier = Modifier.graphicsLayer {
                    rotationY = launch.turns * 360f
                    cameraDistance = size.width * 5f
                },
            )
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
