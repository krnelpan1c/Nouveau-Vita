package com.vitalauncher.app.ui.components

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.VectorConverter
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateValueAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.awaitHorizontalTouchSlopOrCancellation
import androidx.compose.foundation.gestures.drag
import androidx.compose.foundation.gestures.horizontalDrag
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.absoluteOffset
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.ui.input.pointer.util.VelocityTracker
import androidx.compose.ui.input.pointer.util.addPointerInputChange
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import com.vitalauncher.app.model.AppInfo
import com.vitalauncher.app.model.LiveAreaContent
import com.vitalauncher.app.ui.theme.CardColors
import com.vitalauncher.app.ui.theme.VitaColors
import com.vitalauncher.app.ui.theme.cardColorsFor
import kotlinx.coroutines.flow.first
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin

/** Blank margin left and right of a card, as a fraction of the screen width. */
private const val CARD_SIDE_MARGIN = 0.066f
private const val CARD_TOP_MARGIN = 0.022f

// Turning of a card that's off to the right, fitted to the capture.
private const val TURN_DEGREES = 40f
private const val CAMERA_SCREEN_WIDTHS = 0.8f

private const val SHORTCUTS_MS = 590f

private val CURSOR_RECT_SPRING = spring(
    dampingRatio = Spring.DampingRatioNoBouncy,
    stiffness = 420f,
    visibilityThreshold = Rect(0.5f, 0.5f, 0.5f, 0.5f),
)

/** Left/right swipes between the home screen and the cards, from anywhere on the screen. */
internal fun Modifier.liveAreaSwipe(state: LiveAreaState, enabled: () -> Boolean): Modifier =
    pointerInput(state) {
        awaitEachGesture {
            // Bubbles and buttons consume the press itself; only the sideways movement matters here.
            val down = awaitFirstDown(requireUnconsumed = false)
            if (!enabled() || !state.canSwipe) return@awaitEachGesture
            var overSlop = 0f
            val start = awaitHorizontalTouchSlopOrCancellation(down.id) { change, over ->
                change.consume()
                overSlop = over
            } ?: return@awaitEachGesture
            val width = size.width.toFloat()
            val tracker = VelocityTracker()
            tracker.addPointerInputChange(down)
            tracker.addPointerInputChange(start)
            state.beginSwipe()
            state.swipeBy(-overSlop / width)
            val lifted = horizontalDrag(start.id) { change ->
                state.swipeBy(-change.positionChange().x / width)
                change.consume()
                tracker.addPointerInputChange(change)
            }
            state.endSwipe(if (lifted) -tracker.calculateVelocity().x / width else 0f)
        }
    }

/** Every card, the opening animation, and the page arrows. Sits just under the status bar. */
@Composable
internal fun LiveAreaLayer(
    state: LiveAreaState,
    cards: List<AppInfo>,
    showHomeArrow: Boolean,
    showCursor: Boolean,
    loadContent: suspend (AppInfo) -> LiveAreaContent,
) {
    // Positions here are physical (the corner peels from the right, home is on the left).
    CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
        val cardMissing by remember(state) {
            derivedStateOf { state.currentKey != null && !state.isOnCard }
        }
        LaunchedEffect(cardMissing) { if (cardMissing) state.forgetMissingCard() }

        cards.forEachIndexed { index, app ->
            key(app.key) {
                LiveAreaCard(state, app, page = index + 1, showCursor, loadContent)
            }
        }
        state.opening?.let { SpinningBubble(it) }
        PageArrows(state, cards.size, showHomeArrow)
    }
}

/** 0 → 1.12 → 1, matching how the card bursts out of the bubble and settles. */
private fun spawnScale(ms: Float): Float {
    val t = ms - CARD_SPAWN_MS
    if (t <= 0f) return 0f
    val rise = 1f - (t / 345f).coerceAtMost(1f)
    return 1.12f * (1f - rise * rise) - 0.12f * t.ramp(345f, 600f)
}

@Composable
private fun LiveAreaCard(
    state: LiveAreaState,
    app: AppInfo,
    page: Int,
    showCursor: Boolean,
    loadContent: suspend (AppInfo) -> LiveAreaContent,
) {
    val key = app.key
    LaunchedEffect(app, state.refreshEpoch) { state.contents[key] = loadContent(app) }
    val content = state.contents[key]
    val customIcon = LocalCustomIcons.current[key]
    val colors = remember(app.icon, customIcon) { cardColorsFor(customIcon ?: app.icon) }
    val shortcuts = content?.shortcuts.orEmpty()
    val isCurrent by remember(state, key) { derivedStateOf { state.currentKey == key } }

    BoxWithConstraints(
        Modifier
            .fillMaxSize()
            .padding(top = STATUS_BAR_HEIGHT)
            .graphicsLayer {
                val offset = page - state.position
                val width = size.width
                val hidden = abs(offset) >= 1f || (state.hideRightCards && offset > 0f && !isCurrent)
                alpha = if (hidden) 0f else 1f
                translationX = offset * width
                if (hidden) {
                    // Also keep a hidden card from catching touches.
                    translationX = width * 2f
                } else if (offset > 0f) {
                    // A card to the right swings in like a door, its near edge set back.
                    val halfCard = 0.5f - CARD_SIDE_MARGIN
                    val radians = offset * TURN_DEGREES * PI.toFloat() / 180f
                    val shrink = 1f - 0.2f * offset
                    val edge = shrink / (1f + halfCard * sin(radians) / CAMERA_SCREEN_WIDTHS)
                    translationX -= width * halfCard * (1f - cos(radians) * edge) * 0.7f
                    rotationY = -offset * TURN_DEGREES
                    scaleX = shrink
                    scaleY = shrink
                    // The camera's unit is 72 px at 160 dpi.
                    cameraDistance = CAMERA_SCREEN_WIDTHS * width / (72f * density)
                }
                val opening = state.opening
                if (opening?.app?.key == key) {
                    val spawn = spawnScale(opening.elapsedMs)
                    scaleX = spawn
                    scaleY = spawn
                }
            },
    ) {
        val density = LocalDensity.current
        val w = constraints.maxWidth.toFloat()
        val h = constraints.maxHeight.toFloat()
        val cardRect = Rect(w * CARD_SIDE_MARGIN, h * CARD_TOP_MARGIN, w * (1f - CARD_SIDE_MARGIN), h)

        // The page itself.
        Canvas(Modifier.place(cardRect)) {
            val gradient = Brush.radialGradient(
                0f to colors.light,
                0.45f to colors.base,
                1f to colors.dark,
                center = Offset(size.width * 0.34f, size.height * 0.45f),
                radius = size.width * 0.72f,
            )
            drawPeeledPage(gradient, colors.base, state.peelOf(key) * size.height)
        }

        // Buttons and text don't fold with the paper. They fade in place as it lifts.
        Box(
            Modifier.fillMaxSize().graphicsLayer {
                alpha = 1f - state.peelOf(key).getDistance().ramp(0.3f, 1.35f)
            },
        ) {
            val startAlpha = {
                val opening = state.opening
                if (opening?.app?.key == key) opening.elapsedMs.ramp(280f, 600f) else 1f
            }
            Text(
                text = app.label,
                color = Color.White.copy(alpha = 0.7f),
                fontSize = with(density) { (h * 0.05f).toSp() },
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier
                    .absoluteOffset(
                        x = with(density) { (cardRect.left + h * 0.022f).toDp() },
                        y = with(density) { (cardRect.top + h * 0.008f).toDp() },
                    )
                    .width(with(density) { (cardRect.width * 0.78f).toDp() })
                    .graphicsLayer { alpha = startAlpha() },
            )

            val count = 1 + shortcuts.size
            StartButton(
                icon = customIcon ?: content?.icon ?: app.icon,
                colors = colors,
                modifier = Modifier
                    .place(itemRect(0, count, w, h))
                    .graphicsLayer { alpha = startAlpha() },
                onClick = { state.activate(app, 0) },
            )
            shortcuts.forEachIndexed { index, shortcut ->
                key(shortcut.key) {
                    ShortcutBubble(
                        state = state,
                        cardKey = key,
                        shortcut = shortcut,
                        rect = itemRect(index + 1, count, w, h),
                        order = index,
                        onClick = { state.activate(app, index + 1) },
                    )
                }
            }
            if (showCursor && isCurrent) {
                CardCursor(state, key, itemRect(state.focusedItem.coerceAtMost(count - 1), count, w, h), h)
            }
        }

        // Grab handle over the folded corner.
        val handle = h * 0.2f
        Box(
            Modifier
                .place(Rect(cardRect.right - handle, cardRect.top, cardRect.right + h * 0.04f, cardRect.top + handle))
                .pointerInput(state, cardRect.height) {
                    val unit = cardRect.height
                    awaitEachGesture {
                        val down = awaitFirstDown()
                        if (!state.beginPeelDrag()) return@awaitEachGesture
                        down.consume()
                        val tracker = VelocityTracker()
                        tracker.addPointerInputChange(down)
                        var velocity = Offset.Zero
                        try {
                            val lifted = drag(down.id) { change ->
                                state.dragPeel(change.positionChange() / unit)
                                change.consume()
                                tracker.addPointerInputChange(change)
                            }
                            if (lifted) {
                                val v = tracker.calculateVelocity()
                                velocity = Offset(v.x, v.y) / unit
                            }
                        } finally {
                            state.endPeelDrag(velocity)
                        }
                    }
                },
        )
    }
}

@Composable
private fun Modifier.place(rect: Rect): Modifier = with(LocalDensity.current) {
    absoluteOffset(rect.left.toDp(), rect.top.toDp()).size(rect.width.toDp(), rect.height.toDp())
}

/** Bounds of Start (item 0) or a shortcut's circle, in the area below the status bar. */
private fun itemRect(item: Int, count: Int, w: Float, h: Float): Rect {
    if (item == 0) {
        val size = Size(h * 0.566f, h * 0.329f)
        return Rect(Offset(w / 2f - size.width / 2f, h * 0.449f - size.height / 2f), size)
    }
    val (row, col) = LiveAreaGrid.cell(item, count)
    // Keep side bubbles clear of Start on narrow screens and of the card's edge on all of them.
    val center = Offset(w * (0.5f + 0.3f * (col - 1)), h * if (row == 0) 0.421f else 0.775f)
    return Rect(center, h * 0.105f)
}

@Composable
private fun StartButton(icon: ImageBitmap, colors: CardColors, modifier: Modifier, onClick: () -> Unit) {
    BoxWithConstraints(
        modifier
            .clickable(remember { MutableInteractionSource() }, indication = null, onClick = onClick)
            .drawWithCache {
                val radius = CornerRadius(size.height * 0.09f)
                val inset = size.height * FRAME
                val inner = Size(size.width - inset * 2f, size.height - inset * 2f)
                val metal = Brush.verticalGradient(
                    0f to Color.White,
                    0.12f to Color(0xFFD4D7DA),
                    0.8f to Color(0xFFA2A6AA),
                    1f to Color(0xFF7C8084),
                )
                val fill = Brush.linearGradient(listOf(colors.dark, colors.base))
                onDrawBehind {
                    drawRoundRect(
                        Color.Black.copy(alpha = 0.25f), Offset(0f, size.height * 0.02f), size, radius,
                    )
                    drawRoundRect(metal, cornerRadius = radius)
                    drawRoundRect(fill, Offset(inset, inset), inner, radius * 0.6f)
                }
            },
        contentAlignment = Alignment.Center,
    ) {
        val frameWidth = maxWidth
        val frameHeight = maxHeight
        Box(
            Modifier
                .fillMaxSize()
                .padding(frameHeight * FRAME)
                .clip(RoundedCornerShape(frameHeight * 0.054f)),
        ) {
            // The app's bubble art, enlarged and off to one side so the frame crops it.
            val art = frameHeight * 1.12f
            Canvas(Modifier.fillMaxSize()) {
                val side = art.roundToPx()
                drawImage(
                    icon,
                    dstOffset = IntOffset(
                        (size.width * 0.62f - side / 2f).toInt(), (size.height * 0.45f - side / 2f).toInt(),
                    ),
                    dstSize = IntSize(side, side),
                    filterQuality = FilterQuality.Medium,
                )
            }
            Box(
                Modifier
                    .align(Alignment.BottomCenter)
                    .padding(bottom = frameHeight * 0.03f)
                    .size(frameWidth * 0.45f, frameHeight * 0.18f)
                    .clip(RoundedCornerShape(frameHeight * 0.05f))
                    .background(Brush.verticalGradient(listOf(Color(0xFF3CC8FF), Color(0xFF0088F0)))),
                contentAlignment = Alignment.Center,
            ) {
                val textSize = with(LocalDensity.current) { (frameHeight * 0.13f).toSp() }
                Text("Start", color = Color.White, fontSize = textSize, lineHeight = textSize, maxLines = 1)
            }
        }
    }
}

private const val FRAME = 0.06f

@Composable
private fun ShortcutBubble(
    state: LiveAreaState,
    cardKey: String,
    shortcut: AppInfo,
    rect: Rect,
    order: Int,
    onClick: () -> Unit,
) {
    // Pops in once the card has landed, or straight away if its shortcuts only arrived later.
    val appear = remember { Animatable(0f) }
    LaunchedEffect(Unit) {
        snapshotFlow {
            val opening = state.opening
            opening?.app?.key != cardKey || opening.elapsedMs >= SHORTCUTS_MS + order * 40f
        }.first { it }
        appear.animateTo(1f, spring(dampingRatio = 0.7f, stiffness = 300f))
    }
    // Fading layers are clipped to their bounds, so this one is oversized to fit the bubble's shadow.
    val shadowRoom = rect.width * 0.3f
    Box(
        Modifier.place(rect.inflate(shadowRoom)).graphicsLayer {
            val t = appear.value
            alpha = t.coerceIn(0f, 1f)
            scaleX = 0.55f + 0.45f * t
            scaleY = scaleX
        },
    ) {
        BubbleShell(Modifier.place(Rect(Offset(shadowRoom, shadowRoom), rect.size)), onClick = onClick) { AppIcon(shortcut) }
    }
    val density = LocalDensity.current
    val labelRect = Rect(
        Offset(rect.center.x - rect.width * 0.9f, rect.bottom + rect.height * 0.04f),
        Size(rect.width * 1.8f, rect.height * 0.32f),
    )
    Text(
        text = shortcut.label,
        color = Color.White.copy(alpha = 0.85f),
        fontSize = with(density) { (rect.height * 0.19f).toSp() },
        fontWeight = FontWeight.Medium,
        textAlign = TextAlign.Center,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
        modifier = Modifier.place(labelRect).graphicsLayer { alpha = appear.value.coerceIn(0f, 1f) },
    )
}

/** The glowing selection: glides between items, and closes in on Start when a card arrives. */
@Composable
private fun CardCursor(state: LiveAreaState, cardKey: String, target: Rect, h: Float) {
    val isStart = state.focusedItem == 0
    // Sit inside Start's metal frame, but around the outside of a bubble.
    val bounds = if (isStart) target.deflate(target.height * FRAME * 0.8f) else target.inflate(h * 0.006f)
    val rect by animateValueAsState(bounds, Rect.VectorConverter, CURSOR_RECT_SPRING, label = "cardCursor")
    val corner by animateValueAsState(
        if (isStart) h * 0.02f else bounds.height / 2f,
        Float.VectorConverter, spring(stiffness = 420f), label = "cardCursorCorner",
    )
    val appear = remember { Animatable(0f) }
    LaunchedEffect(Unit) {
        snapshotFlow {
            val opening = state.opening
            opening?.app?.key != cardKey || opening.elapsedMs >= SHORTCUTS_MS
        }.first { it }
        appear.animateTo(1f, tween(220))
    }
    val pulse by rememberInfiniteTransition(label = "cursorPulse").animateFloat(
        initialValue = 0.08f,
        targetValue = 0.34f,
        animationSpec = infiniteRepeatable(tween(650), RepeatMode.Reverse),
        label = "cursorPulse",
    )
    Box(
        Modifier.fillMaxSize().drawBehind {
            val shown = appear.value
            if (shown <= 0f) return@drawBehind
            val r = rect.inflate(h * 0.05f * (1f - shown))
            val line = h * 0.006f
            val radius = CornerRadius(corner)
            val glow = VitaColors.GrabbedRing
            drawRoundRect(glow, r.topLeft, r.size, radius, alpha = pulse * shown)
            drawRoundRect(glow, r.topLeft, r.size, radius, Stroke(line * 3f), alpha = 0.3f * shown)
            drawRoundRect(glow, r.topLeft, r.size, radius, Stroke(line), alpha = shown)
        },
    )
}

/** Faint triangles at the screen edges showing which way there are more pages. */
@Composable
private fun PageArrows(state: LiveAreaState, cardCount: Int, showOnHome: Boolean) {
    Canvas(Modifier.fillMaxSize()) {
        val position = state.position
        val page = kotlin.math.round(position).toInt()
        val opened = state.opening?.elapsedMs?.ramp(340f, 440f) ?: 1f
        val shown = opened * (1f - abs(position - page) * 8f).coerceIn(0f, 1f)
        if (shown <= 0f || (page == 0 && !showOnHome)) return@Canvas
        val length = minOf(size.width * 0.034f, size.height * 0.06f)
        fun arrow(tip: Float, base: Float) {
            val y = size.height * 0.54f
            val path = Path().apply {
                moveTo(tip, y)
                lineTo(base, y - length * 0.7f)
                lineTo(base, y + length * 0.7f)
                close()
            }
            drawPath(
                path,
                Brush.horizontalGradient(
                    listOf(Color.White.copy(alpha = 0.95f), Color.White.copy(alpha = 0.1f)), tip, base,
                ),
                alpha = shown,
            )
        }
        val edge = size.width * 0.017f
        if (page > 0) arrow(edge, edge + length)
        if (page < cardCount) arrow(size.width - edge, size.width - edge - length)
    }
}
