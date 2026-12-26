package com.vitalauncher.app.ui.components

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.spring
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
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.Menu
import androidx.compose.material.icons.filled.Storefront
import androidx.compose.material3.Icon
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.geometry.toRect
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.Shadow
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.ui.input.pointer.util.VelocityTracker
import androidx.compose.ui.input.pointer.util.addPointerInputChange
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import com.vitalauncher.app.PerformanceBooster
import com.vitalauncher.app.model.AppInfo
import com.vitalauncher.app.model.LiveAreaContent
import com.vitalauncher.app.ui.theme.CardColors
import com.vitalauncher.app.ui.theme.cardColorsFor
import kotlinx.coroutines.flow.first
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin

/** Blank margin left and right of a card, as a fraction of the screen width. */
private const val CARD_SIDE_MARGIN = 0.066f
private const val CARD_TOP_MARGIN = 0.022f

// Turning of a card that's off to the right, fitted to the capture.
private const val TURN_DEGREES = 40f
private const val CAMERA_SCREEN_WIDTHS = 0.8f

private const val SHORTCUTS_MS = 590f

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
    canContinue: (AppInfo) -> Boolean,
    cardImages: Map<String, ImageBitmap>,
    loadContent: suspend (AppInfo, previous: LiveAreaContent?) -> LiveAreaContent,
) {
    // Positions here are physical (the corner peels from the right, home is on the left).
    CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
        val cardMissing by remember(state) {
            derivedStateOf { state.currentKey != null && !state.isOnCard }
        }
        LaunchedEffect(cardMissing) { if (cardMissing) state.forgetMissingCard() }
        LaunchedEffect(state) { PerformanceBooster.boostWhile { state.isMoving } }

        cards.forEachIndexed { index, app ->
            key(app.key) {
                LiveAreaCard(state, app, page = index + 1, showCursor, canContinue(app), cardImages[app.key], loadContent)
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
    canContinue: Boolean,
    image: ImageBitmap?,
    loadContent: suspend (AppInfo, previous: LiveAreaContent?) -> LiveAreaContent,
) {
    val key = app.key
    LaunchedEffect(app, state.refreshEpoch) { state.contents[key] = loadContent(app, state.contents[key]) }
    DisposableEffect(state, key) {
        onDispose { state.contents.remove(key) }
    }
    val content = state.contents[key]
    val customIcon = LocalCustomIcons.current[key]
    val colors = remember(app.icon, customIcon) { cardColorsFor(customIcon ?: app.icon) }
    val shortcuts = content?.shortcuts.orEmpty()
    val tabs = cardTabs(content)
    // An image can be any color, so text needs help standing out from it.
    val textStyle = LocalTextStyle.current.let {
        if (image == null) it else it.copy(shadow = Shadow(Color.Black.copy(alpha = 0.8f), blurRadius = 8f))
    }
    val isCurrent by remember(state, key) { derivedStateOf { state.currentKey == key } }

    val onScreen by remember(state, page) { derivedStateOf { state.showsCard(page) } }

    BoxWithConstraints(
        Modifier
            .fillMaxSize()
            // Cards stay composed so paging never hitches, but one that's off screen isn't placed:
            // that takes it out of drawing and touch entirely, so open cards don't slow down Home.
            .layout { measurable, constraints ->
                val placeable = measurable.measure(constraints)
                layout(placeable.width, placeable.height) { if (onScreen) placeable.place(0, 0) }
            }
            .padding(top = STATUS_BAR_HEIGHT)
            .graphicsLayer {
                val offset = page - state.position
                val width = size.width
                translationX = offset * width
                if (offset > 0f) {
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
            drawPeeledPage(colors.base, state.peelOf(key) * size.height) { alpha ->
                if (image == null || image.hasAlpha) drawRect(gradient, alpha = alpha)
                if (image != null) drawToFill(image, alpha)
            }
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
            val count = 1 + shortcuts.size
            val titleLeft = cardRect.left + h * 0.022f
            val besideTabs = itemRect(LiveAreaGrid.tabItem(0), count, tabs.size, w, h).left - h * 0.03f - titleLeft
            // Squarish screens have no room next to the tabs.
            val titleFits = besideTabs > h * 0.25f
            Text(
                text = app.label,
                style = textStyle,
                color = Color.White.copy(alpha = 0.7f),
                fontSize = with(density) { (h * 0.05f).toSp() },
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier
                    .absoluteOffset(
                        x = with(density) { titleLeft.toDp() },
                        y = with(density) { (if (titleFits) cardRect.top + h * 0.008f else h * 0.17f).toDp() },
                    )
                    .width(with(density) { (if (titleFits) besideTabs else cardRect.width * 0.9f).toDp() })
                    .graphicsLayer { alpha = startAlpha() },
            )

            tabs.forEachIndexed { index, tab ->
                val item = LiveAreaGrid.tabItem(index)
                TabButton(
                    tab = tab,
                    modifier = Modifier
                        .place(itemRect(item, count, tabs.size, w, h))
                        .graphicsLayer { alpha = startAlpha() },
                    onClick = { state.activate(app, item) },
                )
            }
            StartButton(
                label = if (canContinue) "Continue" else "Start",
                icon = customIcon ?: content?.icon ?: app.icon,
                colors = colors,
                modifier = Modifier
                    .place(itemRect(0, count, tabs.size, w, h))
                    .graphicsLayer { alpha = startAlpha() },
                onClick = { state.activate(app, 0) },
            )
            shortcuts.forEachIndexed { index, shortcut ->
                key(shortcut.key) {
                    ShortcutBubble(
                        state = state,
                        cardKey = key,
                        shortcut = shortcut,
                        rect = itemRect(index + 1, count, tabs.size, w, h),
                        textStyle = textStyle,
                        order = index,
                        onClick = { state.activate(app, index + 1) },
                    )
                }
            }
            if (showCursor && isCurrent) {
                val item = state.focusedItem.coerceIn(-tabs.size, count - 1)
                CardCursor(state, key, item, itemRect(item, count, tabs.size, w, h), h)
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

/** Covers the page with [image], cropping whatever doesn't fit its shape. */
private fun DrawScope.drawToFill(image: ImageBitmap, alpha: Float) {
    val scale = maxOf(size.width / image.width, size.height / image.height)
    val shown = IntSize(
        (size.width / scale).roundToInt().coerceIn(1, image.width),
        (size.height / scale).roundToInt().coerceIn(1, image.height),
    )
    drawImage(
        image,
        srcOffset = IntOffset((image.width - shown.width) / 2, (image.height - shown.height) / 2),
        srcSize = shown,
        dstSize = IntSize(ceil(size.width).toInt(), ceil(size.height).toInt()),
        alpha = alpha,
    )
}

/** Bounds of a tab, Start (item 0) or a shortcut's circle, in the area below the status bar. */
private fun itemRect(item: Int, count: Int, tabCount: Int, w: Float, h: Float): Rect {
    if (item < 0) {
        val center = w / 2f + (LiveAreaGrid.tabIndex(item) - (tabCount - 1) / 2f) * h * 0.222f
        // They hang from just above the card's top edge.
        return Rect(Offset(center - h * 0.07f, h * (CARD_TOP_MARGIN - 0.007f)), Size(h * 0.14f, h * 0.132f))
    }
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
private fun TabButton(tab: CardTab, modifier: Modifier, onClick: () -> Unit) {
    val (icon, description) = when (tab) {
        CardTab.MENU -> Icons.Filled.Menu to "Card menu"
        CardTab.APP_INFO -> Icons.Filled.Info to "App info"
        CardTab.STORE -> Icons.Filled.Storefront to "Open in store"
    }
    Box(
        modifier
            .clickable(remember { MutableInteractionSource() }, indication = null, onClick = onClick)
            .drawWithCache {
                val radius = CornerRadius(size.height * 0.15f)
                val shape = Path().apply {
                    addRoundRect(RoundRect(size.toRect(), bottomLeft = radius, bottomRight = radius))
                }
                val paper = Brush.verticalGradient(listOf(Color(0xFFF7F5FA), Color(0xFFD3D0DB)))
                onDrawBehind {
                    translate(top = size.height * 0.04f) { drawPath(shape, Color.Black.copy(alpha = 0.25f)) }
                    drawPath(shape, paper)
                }
            },
        contentAlignment = Alignment.Center,
    ) {
        Icon(icon, description, Modifier.fillMaxSize(0.66f), tint = Color(0xFF0088F0))
    }
}

@Composable
private fun StartButton(
    label: String,
    icon: ImageBitmap,
    colors: CardColors,
    modifier: Modifier,
    onClick: () -> Unit,
) {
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
                Text(label, color = Color.White, fontSize = textSize, lineHeight = textSize, maxLines = 1)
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
    textStyle: TextStyle,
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
        style = textStyle,
        color = Color.White.copy(alpha = 0.85f),
        fontSize = with(density) { (rect.height * 0.19f).toSp() },
        fontWeight = FontWeight.Medium,
        textAlign = TextAlign.Center,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
        modifier = Modifier.place(labelRect).graphicsLayer { alpha = appear.value.coerceIn(0f, 1f) },
    )
}

@Composable
private fun CardCursor(state: LiveAreaState, cardKey: String, item: Int, target: Rect, h: Float) {
    // Sit inside Start's metal frame and the tabs, but around the outside of a bubble.
    val line = with(LocalDensity.current) { CURSOR_LINE.toPx() }
    val bounds = when {
        item == 0 -> target.deflate(target.height * FRAME * 0.8f)
        item < 0 -> target.deflate(line)
        else -> target.inflate(line)
    }
    Box(
        // Its own layer, so pulsing doesn't redraw the rest of the card every frame.
        Modifier.fillMaxSize().graphicsLayer {}.selectionCursor(
            target = bounds,
            corner = if (item <= 0) h * 0.02f else bounds.height / 2f,
            ready = {
                val opening = state.opening
                opening?.app?.key != cardKey || opening.elapsedMs >= SHORTCUTS_MS
            },
        ),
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
