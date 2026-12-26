package com.vitalauncher.app.ui.components

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.AnimationVector2D
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.VectorConverter
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.gestures.detectDragGesturesAfterLongPress
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.Placeable
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.vitalauncher.app.model.ROW_SLOT_COUNTS
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.math.hypot
import kotlin.math.roundToInt

/** Horizontal pitch scale for [PageGrid] instances showing a folder's contents — tighter than the
 * home screen's so icons don't spread across the whole width of the giant zoomed-in bubble. */
const val FOLDER_PITCH_SCALE = 0.85f

private const val LIFTED_BUBBLE_SCALE = 1.18f

private val LIFT_SCALE_SPRING = spring<Float>(
    dampingRatio = Spring.DampingRatioMediumBouncy,
    stiffness = Spring.StiffnessMedium,
)

private val DROP_MOVE_SPEC = tween<Float>(
    durationMillis = 210,
    easing = FastOutSlowInEasing,
)

private val DROP_SCALE_SPEC = tween<Float>(
    durationMillis = 150,
    easing = FastOutSlowInEasing,
)

/**
 * Snapshot describing a bubble currently lifted above or dropping onto a slot on this [PageGrid].
 * Sharing [sessionKey] across the lifted and dropping phases preserves the floating bubble's exact
 * in-flight coordinates and scale seamlessly with zero visual jump.
 */
data class LiftedBubbleState(
    val sessionKey: Long,
    val targetSlotIndex: Int,
    val isDropping: Boolean,
    val dropId: Long?,
    val content: @Composable () -> Unit,
)

private class SlotBounds(
    var left: Float = 0f,
    var top: Float = 0f,
    var width: Float = 0f,
    var height: Float = 0f,
    var valid: Boolean = false,
)

/** Where one item is on its way to. It follows the item from slot to slot, so that an item that has
 * already slid over doesn't jump when it's then actually moved there. */
@Stable
private class ItemGlide(var slot: Int) {
    /** Only set while moving. */
    var position by mutableStateOf<Animatable<Offset, AnimationVector2D>?>(null)
}

private val GLIDE_SPRING = spring(
    dampingRatio = Spring.DampingRatioNoBouncy,
    stiffness = 700f,
    visibilityThreshold = Offset(0.5f, 0.5f),
)

/**
 * Lays out a page's slots in the Vita's signature non-uniform 3/4/3 row grid: three rows,
 * rows evenly spaced vertically, and every row sharing the *same* horizontal pitch between icon
 * centers (derived from the densest row) rather than each row independently stretching its own
 * icons to fill the full width — so the 3-icon rows sit at the same spacing as the 4-icon row,
 * just centered with fewer of them.
 *
 * Focus and lifted-bubble state are read lazily inside sibling overlays via providers so moving
 * the D-pad cursor (including across page boundaries) never recomposes or re-lays out the grid's
 * slots or app bubbles.
 */
@Composable
fun PageGrid(
    modifier: Modifier = Modifier,
    focusedSlotIndexProvider: () -> Int? = { null },
    /** Diameter of the bubble at the top of each slot. */
    bubbleSize: Dp,
    liftedBubbleStateProvider: () -> LiftedBubbleState? = { null },
    onDropAnimationFinished: ((dropId: Long) -> Unit)? = null,
    dragEnabled: Boolean = false,
    /** Scales the horizontal pitch between icon centers — folders use a tighter value than the
     * home screen so their contents don't spread across the whole giant zoomed-in bubble. */
    horizontalPitchScale: Float = 1f,
    /** Identifies the item in each slot, for those that should slide when they move or make room. */
    itemKeyAt: ((slotIndex: Int) -> Any?)? = null,
    /** The slot where the item in a given slot should be shown right now. */
    shownSlotProvider: (slotIndex: Int) -> Int = { it },
    onSlotDragStart: ((slotIndex: Int) -> Unit)? = null,
    onSlotDragHover: ((slotIndex: Int?) -> Unit)? = null,
    onSlotDragEnd: ((verticalEscape: Int) -> Unit)? = null,
    slotContent: @Composable (slotIndex: Int) -> Unit,
) {
    val density = LocalDensity.current
    val totalSlots = ROW_SLOT_COUNTS.sum()
    val maxRowCount = ROW_SLOT_COUNTS.max()
    val escapeThresholdPx = remember(density) { with(density) { 130.dp.toPx() } }

    // Stored in grid-local coordinates and updated only during actual layout passes — never via
    // onGloballyPositioned — so 120 Hz pager scrolling triggers zero position callbacks or
    // SnapshotStateMap mutations.
    val slotBounds = remember(totalSlots) { Array(totalSlots) { SlotBounds() } }
    var gridHeightPx by remember { mutableFloatStateOf(0f) }
    var geometryVersion by remember { mutableIntStateOf(0) }

    // The gesture detector below outlives recomposition, and a page's index can change under it.
    val currentOnDragStart by rememberUpdatedState(onSlotDragStart)
    val currentOnDragHover by rememberUpdatedState(onSlotDragHover)
    val currentOnDragEnd by rememberUpdatedState(onSlotDragEnd)

    fun nearestSlot(localPosition: Offset): Int? {
        var bestIdx: Int? = null
        var bestDist = Float.MAX_VALUE
        for (idx in slotBounds.indices) {
            val b = slotBounds[idx]
            if (!b.valid) continue
            val center = Offset(b.left + b.width / 2f, b.top + b.height / 2f)
            val d = (localPosition - center).getDistance()
            if (d < bestDist) {
                bestDist = d
                bestIdx = idx
            }
        }
        return if (bestDist <= escapeThresholdPx) bestIdx else null
    }

    val scope = rememberCoroutineScope()
    val glides = remember { HashMap<Any, ItemGlide>() }
    val itemKeys = itemKeyAt?.let { keyAt -> List(totalSlots) { keyAt(it) } }
    // An item that left the page or was picked up shouldn't slide in from its old slot later.
    SideEffect { glides.keys.retainAll(itemKeys.orEmpty().toSet()) }

    fun slotTopLeft(slot: Int) = slotBounds[slot].let { Offset(it.left, it.top) }

    fun glideTo(glide: ItemGlide, slot: Int) {
        if (glide.slot == slot) return
        val previous = glide.position
        val position = Animatable(previous?.value ?: slotTopLeft(glide.slot), Offset.VectorConverter)
        glide.slot = slot
        glide.position = position
        // Not tied to the slot's own composition, which stops showing this item once it's moved.
        scope.launch {
            position.animateTo(slotTopLeft(slot), GLIDE_SPRING, previous?.velocity ?: Offset.Zero)
            if (glide.position === position) glide.position = null
        }
    }

    Box(modifier = modifier.fillMaxSize()) {
        Layout(
            modifier = Modifier.fillMaxSize(),
            content = {
                repeat(totalSlots) { thisSlot ->
                    Box(
                        modifier = if (dragEnabled) {
                            Modifier.pointerInput(thisSlot) {
                                var dragLocalPos = Offset.Zero
                                var verticalEscape = 0
                                detectDragGesturesAfterLongPress(
                                    onDragStart = { offset ->
                                        val b = slotBounds[thisSlot]
                                        dragLocalPos = Offset(b.left, b.top) + offset
                                        verticalEscape = 0
                                        currentOnDragStart?.invoke(thisSlot)
                                    },
                                    onDrag = { change, dragAmount ->
                                        change.consume()
                                        dragLocalPos += dragAmount
                                        val nearest = nearestSlot(dragLocalPos)
                                        verticalEscape = when {
                                            nearest != null -> 0
                                            dragLocalPos.y < 0f -> -1
                                            dragLocalPos.y > gridHeightPx -> 1
                                            else -> 0
                                        }
                                        currentOnDragHover?.invoke(nearest)
                                    },
                                    onDragEnd = { currentOnDragEnd?.invoke(verticalEscape) },
                                    onDragCancel = { currentOnDragEnd?.invoke(0) },
                                )
                            }
                        } else {
                            Modifier
                        },
                    ) {
                        val itemKey = itemKeys?.get(thisSlot)
                        val glide = if (itemKey != null) {
                            val shownSlot by remember(shownSlotProvider, thisSlot) {
                                derivedStateOf { shownSlotProvider(thisSlot) }
                            }
                            val glide = glides.getOrPut(itemKey) { ItemGlide(shownSlot) }
                            val target = shownSlot
                            SideEffect { glideTo(glide, target) }
                            glide
                        } else {
                            null
                        }
                        Box(
                            Modifier.graphicsLayer {
                                if (glide == null) return@graphicsLayer
                                val shift = (glide.position?.value ?: slotTopLeft(glide.slot)) - slotTopLeft(thisSlot)
                                translationX = shift.x
                                translationY = shift.y
                            },
                        ) {
                            slotContent(thisSlot)
                        }
                    }
                }
            },
        ) { measurables, constraints ->
            val gridWidth = constraints.maxWidth
            val gridHeight = constraints.maxHeight
            val rowTotal = ROW_SLOT_COUNTS.size
            val pitch = (gridWidth.toFloat() / maxRowCount) * horizontalPitchScale

            val placeables = arrayOfNulls<Placeable>(totalSlots)
            val rowHeights = IntArray(rowTotal)
            var slotCursor = 0
            for (rowIdx in 0 until rowTotal) {
                val bandTop = (rowIdx * gridHeight) / rowTotal
                val bandBottom = ((rowIdx + 1) * gridHeight) / rowTotal
                val bandHeight = (bandBottom - bandTop).coerceAtLeast(0)
                val childConstraints = Constraints(
                    minWidth = 0,
                    maxWidth = gridWidth,
                    minHeight = 0,
                    maxHeight = bandHeight,
                )
                val rowCount = ROW_SLOT_COUNTS[rowIdx]
                var maxH = 0
                for (i in 0 until rowCount) {
                    val p = measurables[slotCursor + i].measure(childConstraints)
                    placeables[slotCursor + i] = p
                    if (p.height > maxH) maxH = p.height
                }
                rowHeights[rowIdx] = maxH
                slotCursor += rowCount
            }

            layout(gridWidth, gridHeight) {
                var anyChanged = false
                if (gridHeightPx != gridHeight.toFloat()) {
                    gridHeightPx = gridHeight.toFloat()
                    anyChanged = true
                }
                var placeCursor = 0
                for (rowIdx in 0 until rowTotal) {
                    val bandTop = (rowIdx * gridHeight) / rowTotal
                    val bandBottom = ((rowIdx + 1) * gridHeight) / rowTotal
                    val bandHeight = (bandBottom - bandTop).coerceAtLeast(0)
                    val rowHeight = rowHeights[rowIdx]
                    val rowTop = bandTop + (bandHeight - rowHeight) / 2
                    val rowCount = ROW_SLOT_COUNTS[rowIdx]

                    for (i in 0 until rowCount) {
                        val slotIdx = placeCursor + i
                        val placeable = placeables[slotIdx] ?: continue
                        val centerX = gridWidth / 2f + (i - (rowCount - 1) / 2f) * pitch
                        val x = (centerX - placeable.width / 2f).roundToInt()
                        val y = rowTop + (rowHeight - placeable.height) / 2
                        placeable.placeRelative(x, y)

                        val xf = x.toFloat()
                        val yf = y.toFloat()
                        val wf = placeable.width.toFloat()
                        val hf = placeable.height.toFloat()
                        val b = slotBounds[slotIdx]
                        if (!b.valid || b.left != xf || b.top != yf || b.width != wf || b.height != hf) {
                            b.left = xf
                            b.top = yf
                            b.width = wf
                            b.height = hf
                            b.valid = true
                            anyChanged = true
                        }
                    }
                    placeCursor += rowCount
                }
                if (anyChanged) geometryVersion++
            }
        }

        PageFocusOverlay(
            focusedSlotIndexProvider = focusedSlotIndexProvider,
            slotBounds = slotBounds,
            geometryVersionProvider = { geometryVersion },
            bubbleSize = bubbleSize,
        )

        PageLiftedBubbleOverlay(
            liftedBubbleStateProvider = liftedBubbleStateProvider,
            slotBounds = slotBounds,
            geometryVersionProvider = { geometryVersion },
            bubbleSize = bubbleSize,
            onDropAnimationFinished = onDropAnimationFinished,
        )
    }
}

@Composable
private fun PageFocusOverlay(
    focusedSlotIndexProvider: () -> Int?,
    slotBounds: Array<SlotBounds>,
    geometryVersionProvider: () -> Int,
    bubbleSize: Dp,
) {
    val focusedSlotIndex by remember(focusedSlotIndexProvider) {
        derivedStateOf { focusedSlotIndexProvider() }
    }
    val idx = focusedSlotIndex ?: return
    if (idx !in slotBounds.indices) return

    // Read geometryVersion only while this page actually hosts the cursor.
    val version = geometryVersionProvider()
    val b = slotBounds[idx]
    if (!b.valid || version < 0) return

    val target = with(LocalDensity.current) {
        val diameter = bubbleSize.toPx()
        Rect(Offset(b.left + (b.width - diameter) / 2f, b.top), Size(diameter, diameter)).inflate(CURSOR_LINE.toPx())
    }
    // Its own layer, so pulsing doesn't redraw the bubbles every frame.
    Box(Modifier.fillMaxSize().graphicsLayer {}.selectionCursor(target))
}

@Composable
private fun PageLiftedBubbleOverlay(
    liftedBubbleStateProvider: () -> LiftedBubbleState?,
    slotBounds: Array<SlotBounds>,
    geometryVersionProvider: () -> Int,
    bubbleSize: Dp,
    onDropAnimationFinished: ((dropId: Long) -> Unit)?,
) {
    val state by remember(liftedBubbleStateProvider) {
        derivedStateOf { liftedBubbleStateProvider() }
    }
    val active = state ?: return
    if (active.targetSlotIndex !in slotBounds.indices) return

    val version = geometryVersionProvider()
    val b = slotBounds[active.targetSlotIndex]
    if (!b.valid || version < 0) return

    val targetCenterX = b.left + b.width / 2f
    val targetCenterY = b.top + b.height / 2f

    key(active.sessionKey) {
        LiftedBubbleRenderer(
            targetCenterX = targetCenterX,
            targetCenterY = targetCenterY,
            isDropping = active.isDropping,
            dropId = active.dropId,
            bubbleSize = bubbleSize,
            onDropAnimationFinished = onDropAnimationFinished,
            content = active.content,
        )
    }
}

@Composable
private fun LiftedBubbleRenderer(
    targetCenterX: Float,
    targetCenterY: Float,
    isDropping: Boolean,
    dropId: Long?,
    bubbleSize: Dp,
    onDropAnimationFinished: ((dropId: Long) -> Unit)?,
    content: @Composable () -> Unit,
) {
    val density = LocalDensity.current
    val bubbleSizePx = with(density) { bubbleSize.toPx() }

    val animX = remember { Animatable(targetCenterX) }
    val animY = remember { Animatable(targetCenterY) }
    // If mounted straight into a drop (e.g., cross-page touch tap), start at lifted scale so it
    // visually settles down onto the destination slot; otherwise lift smoothly from resting 1.0f.
    val animScale = remember { Animatable(if (isDropping) LIFTED_BUBBLE_SCALE else 1f) }

    LaunchedEffect(isDropping) {
        if (!isDropping) {
            animScale.animateTo(LIFTED_BUBBLE_SCALE, LIFT_SCALE_SPRING)
        }
    }

    LaunchedEffect(targetCenterX, targetCenterY, isDropping) {
        if (!isDropping) {
            coroutineScope {
                launch { animX.animateTo(targetCenterX, CURSOR_SPRING) }
                launch { animY.animateTo(targetCenterY, CURSOR_SPRING) }
            }
        }
    }

    LaunchedEffect(dropId, isDropping) {
        if (!isDropping || dropId == null) return@LaunchedEffect
        val dist = hypot(targetCenterX - animX.value, targetCenterY - animY.value)
        coroutineScope {
            if (dist > 4f) {
                launch { animX.animateTo(targetCenterX, DROP_MOVE_SPEC) }
                launch { animY.animateTo(targetCenterY, DROP_MOVE_SPEC) }
                launch {
                    delay(60)
                    animScale.animateTo(1f, DROP_SCALE_SPEC)
                }
            } else {
                launch { animX.snapTo(targetCenterX) }
                launch { animY.snapTo(targetCenterY) }
                launch { animScale.animateTo(1f, DROP_SCALE_SPEC) }
            }
        }
        onDropAnimationFinished?.invoke(dropId)
    }

    Box(
        modifier = Modifier
            .graphicsLayer {
                translationX = animX.value - bubbleSizePx / 2f
                translationY = animY.value - bubbleSizePx / 2f
                scaleX = animScale.value
                scaleY = animScale.value
            }
            .size(bubbleSize),
        contentAlignment = Alignment.Center,
    ) {
        content()
    }
}
