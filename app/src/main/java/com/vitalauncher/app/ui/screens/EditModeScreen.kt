package com.vitalauncher.app.ui.screens

import androidx.activity.compose.BackHandler
import androidx.annotation.DrawableRes
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.MoreHoriz
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shadow
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.layout
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.vitalauncher.app.LauncherViewModel
import com.vitalauncher.app.PerformanceBooster
import com.vitalauncher.app.R
import com.vitalauncher.app.audio.SoundManager
import com.vitalauncher.app.model.ButtonGlyphs
import com.vitalauncher.app.model.GridItem
import com.vitalauncher.app.model.SLOTS_PER_PAGE
import com.vitalauncher.app.model.SlotLocation
import com.vitalauncher.app.ui.components.AppBubble
import com.vitalauncher.app.ui.components.BubbleContextMenu
import com.vitalauncher.app.ui.components.CORNER_BACK_BUTTON_SIZE
import com.vitalauncher.app.ui.components.CornerBackButton
import com.vitalauncher.app.ui.components.CursorAfterOpening
import com.vitalauncher.app.ui.components.EDIT_PAGE_H_MARGIN
import com.vitalauncher.app.ui.components.EDIT_PAGE_PADDING
import com.vitalauncher.app.ui.components.EDIT_PAGE_V_MARGIN
import com.vitalauncher.app.ui.components.FOLDER_PITCH_SCALE
import com.vitalauncher.app.ui.components.FolderBubble
import com.vitalauncher.app.ui.components.LiftedBubbleState
import com.vitalauncher.app.ui.components.PageGrid
import com.vitalauncher.app.ui.components.PageIndicatorDots
import com.vitalauncher.app.ui.components.VitaPagerState
import com.vitalauncher.app.ui.components.VitaVerticalPager
import com.vitalauncher.app.ui.components.left
import com.vitalauncher.app.ui.components.rememberVitaPagerState
import com.vitalauncher.app.ui.components.right
import com.vitalauncher.app.ui.components.top
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

private val EDIT_BUBBLE_SIZE = 64.dp
private val EDIT_PAGE_GAP = 8.dp
private val ADD_PAGE_SIZE = DpSize(53.dp, 36.dp)

/**
 * The "move things around" overview: bubbles with a "..." context button, a bottom hint bar, and
 * (for the home screen only) a white frame around each page, which scrolls along with everything
 * in it and shows a little of the pages above and below. Inside a folder there's no frame — the
 * edit affordances sit directly on top of the folder's own giant zoomed-in bubble (see
 * [allowAddPage], which doubles as "is this the home screen" here).
 */
@Composable
fun EditModeScreen(
    viewModel: LauncherViewModel,
    pageCount: Int,
    slotAt: (pageIndex: Int, slotIndex: Int) -> GridItem?,
    locationAt: (pageIndex: Int, slotIndex: Int) -> SlotLocation,
    allowAddPage: Boolean,
    onCustomizeIcon: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val isHomeContext = allowAddPage
    val pagerState = rememberVitaPagerState(
        initialPage = if (isHomeContext) viewModel.currentPageIndex.coerceIn(0, (pageCount - 1).coerceAtLeast(0)) else 0,
        pageCount = pageCount,
    )

    BackHandler(enabled = true) { viewModel.cancelGrabOrExit() }
    val goBack = {
        SoundManager.playItemTap()
        viewModel.cancelGrabOrExit()
    }

    LaunchedEffect(pagerState, viewModel, isHomeContext) {
        launch {
            snapshotFlow { viewModel.pendingPageScrollTo }
                .collect { target ->
                    if (target != null) {
                        if (isHomeContext && target in viewModel.pages.indices) {
                            // A page that was only just added reaches the pager a moment later.
                            snapshotFlow { pagerState.pageCount }.first { it > target }
                        }
                        if (target in 0 until pagerState.pageCount) {
                            pagerState.animateScrollToPage(target)
                        }
                        viewModel.clearPendingPageScroll(target)
                    }
                }
        }

        launch {
            // Keeps the D-pad cursor's page glued to whatever page is actually being viewed here,
            // including plain manual swipes the cursor itself had no part in.
            snapshotFlow { pagerState.currentPage }
                .distinctUntilChanged()
                .collect { page ->
                    if (isHomeContext) {
                        viewModel.onCurrentPageChanged(page, isProgrammatic = pagerState.isProgrammaticScroll)
                    }
                }
        }

        launch {
            // Skips the page shown on entry, and the jump when the last page is removed.
            snapshotFlow { pagerState.currentPage }
                .drop(1)
                .collect { if (pagerState.isScrollInProgress) SoundManager.playPageSwipe() }
        }

        launch { PerformanceBooster.boostWhile { pagerState.isScrollInProgress } }
    }

    // Plain HashMap (not SnapshotStateMap) storing each badge's LayoutCoordinates so scrolling
    // never triggers snapshot writes or recompositions; positionInRoot() is queried on demand only
    // when a context menu actually opens.
    val badgeCoords = remember { HashMap<SlotLocation, LayoutCoordinates>() }

    Box(modifier = modifier.fillMaxSize()) {
        VitaVerticalPager(
            state = pagerState,
            pageCount = pageCount,
            key = { pageIndex ->
                if (isHomeContext) viewModel.pages.getOrNull(pageIndex)?.id ?: pageIndex else pageIndex
            },
            modifier = Modifier.fillMaxSize(),
            contentPadding = if (isHomeContext) {
                PaddingValues(horizontal = EDIT_PAGE_H_MARGIN, vertical = EDIT_PAGE_V_MARGIN)
            } else {
                PaddingValues()
            },
            pageSpacing = if (isHomeContext) EDIT_PAGE_GAP else 0.dp,
        ) { pageIndex ->
            if (isHomeContext) {
                // Deliberately no background fill here: the real home background (gradient theme or
                // system wallpaper) already sits behind this and should show straight through.
                Box(Modifier.fillMaxSize().border(1.5.dp, Color.White.copy(alpha = 0.45f), RoundedCornerShape(10.dp)))
            }
            var dragEscaped by remember { mutableStateOf(false) }
            val focusedSlotIndexProvider = remember(viewModel, pageIndex, locationAt) {
                {
                    val focused = viewModel.focusedSlot
                    if (viewModel.showFocusRing && focused != null &&
                        viewModel.contextMenuFor == null && !viewModel.wallpaperPickerOpen
                    ) {
                        (0 until SLOTS_PER_PAGE).firstOrNull { s -> locationAt(pageIndex, s) == focused }
                    } else {
                        null
                    }
                }
            }
            val liftedBubbleStateProvider = remember(viewModel, pageIndex, locationAt) {
                {
                    val drop = viewModel.pendingDrop
                    if (drop != null) {
                        val targetIdx = (0 until SLOTS_PER_PAGE).firstOrNull { s ->
                            locationAt(pageIndex, s) == drop.target
                        }
                        targetIdx?.let { idx ->
                            LiftedBubbleState(
                                sessionKey = drop.sessionId,
                                targetSlotIndex = idx,
                                isDropping = true,
                                dropId = drop.id,
                                content = { LiftedBubbleVisual(drop.item) },
                            )
                        }
                    } else {
                        val grabbedLoc = viewModel.grabbed
                        val item = grabbedLoc?.let { viewModel.itemAt(it) }
                        if (grabbedLoc != null && item != null) {
                            val visualLoc = viewModel.focusedSlot ?: grabbedLoc
                            val visualIdx = (0 until SLOTS_PER_PAGE).firstOrNull { s ->
                                locationAt(pageIndex, s) == visualLoc
                            }
                            visualIdx?.let { idx ->
                                LiftedBubbleState(
                                    sessionKey = viewModel.grabSessionId,
                                    targetSlotIndex = idx,
                                    isDropping = false,
                                    dropId = null,
                                    content = { LiftedBubbleVisual(item) },
                                )
                            }
                        } else {
                            null
                        }
                    }
                }
            }
            PageGrid(
                modifier = if (isHomeContext) {
                    Modifier.padding(EDIT_PAGE_PADDING)
                } else {
                    Modifier.padding(horizontal = 20.dp, vertical = 16.dp)
                },
                focusedSlotIndexProvider = focusedSlotIndexProvider,
                bubbleSize = EDIT_BUBBLE_SIZE,
                liftedBubbleStateProvider = liftedBubbleStateProvider,
                onDropAnimationFinished = { dropId -> viewModel.finalizePendingDrop(dropId) },
                dragEnabled = viewModel.dragArmed,
                horizontalPitchScale = if (isHomeContext) 1f else FOLDER_PITCH_SCALE,
                itemKeyAt = { slotIndex ->
                    val location = locationAt(pageIndex, slotIndex)
                    // The held item is drawn separately.
                    if (viewModel.grabbed == location || viewModel.pendingDrop?.source == location) {
                        null
                    } else {
                        when (val item = slotAt(pageIndex, slotIndex)) {
                            is GridItem.Entry -> item.app.key
                            is GridItem.FolderEntry -> item.folder.id
                            null -> null
                        }
                    }
                },
                shownSlotProvider = remember(viewModel, pageIndex, locationAt) {
                    { slotIndex -> viewModel.shownSlotIndex(locationAt(pageIndex, slotIndex)) }
                },
                onSlotDragStart = { slotIndex -> viewModel.grabForDrag(locationAt(pageIndex, slotIndex)) },
                onSlotDragHover = { slotIndex ->
                    if (slotIndex != null) {
                        dragEscaped = false
                        viewModel.updateDragHover(locationAt(pageIndex, slotIndex))
                    } else {
                        dragEscaped = true
                    }
                },
                onSlotDragEnd = { verticalEscape ->
                    when {
                        verticalEscape != 0 && isHomeContext -> viewModel.movePageAcrossViaDrag(verticalEscape)
                        dragEscaped && !isHomeContext -> viewModel.endDragWithEscape()
                        else -> viewModel.endDrag()
                    }
                    dragEscaped = false
                },
            ) { slotIndex ->
                val location = locationAt(pageIndex, slotIndex)
                val item = slotAt(pageIndex, slotIndex)
                val isGrabbed = viewModel.grabbed == location || viewModel.pendingDrop?.source == location
                EditableSlot(
                    item = item,
                    isGrabbed = isGrabbed,
                    isCovered = { viewModel.isShiftedInto(location) },
                    // Guarded the same way as dragging: a tap landing here can be the tail
                    // end of the very touch that long-pressed this slot into edit mode in
                    // the first place, and it must not be mistaken for a fresh tap.
                    onBodyClick = {
                        if (!viewModel.dragArmed) return@EditableSlot
                        viewModel.finalizePendingDrop()
                        // Nothing being carried and this is a folder: open it (same as a
                        // plain-home tap) instead of grabbing it — grabbing a folder to
                        // reposition it is still available via drag or the D-pad's Move
                        // button. With something already grabbed, tapping a folder should
                        // still drop into it as usual.
                        val currentItem = slotAt(pageIndex, slotIndex)
                        if (viewModel.grabbed == null && currentItem is GridItem.FolderEntry) {
                            viewModel.showFolder(currentItem.folder, slotIndex)
                        } else {
                            // Go by where the tapped item is shown, as it may be making room.
                            viewModel.onSlotTapped(locationAt(pageIndex, viewModel.shownSlotIndex(location)))
                        }
                    },
                    onMenuClick = {
                        if (viewModel.dragArmed) {
                            SoundManager.playItemTap()
                            viewModel.openContextMenu(location)
                        }
                    },
                    onBadgeCoordinates = { coords -> badgeCoords[location] = coords },
                )
            }
            if (isHomeContext) {
                PageButtons(
                    onWallpaper = {
                        SoundManager.playItemTap()
                        viewModel.openWallpaperPicker()
                    },
                    onRemove = {
                        SoundManager.playItemTap()
                        viewModel.removePage(pageIndex)
                    },
                    onAddBelow = {
                        SoundManager.playItemTap()
                        viewModel.addPageBelow(pageIndex)
                    },
                )
                NeighborPageTouch(pagerState, pageIndex, onClick = { viewModel.showPage(pageIndex) })
            }
        }

        if (pageCount > 1) {
            EditPageIndicator(
                pagerState = pagerState,
                pageCount = pageCount,
                modifier = Modifier
                    .align(Alignment.CenterStart)
                    .padding(start = 16.dp),
            )
        }

        BottomHintBar(
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .fillMaxWidth()
                .height(EDIT_PAGE_V_MARGIN),
            glyphs = viewModel.buttonGlyphs,
            onBack = goBack,
            onMove = { viewModel.toggleLiftAtFocus() },
            onMenu = { viewModel.onYButtonPressed() },
        )
        CornerBackButton(onClick = goBack, modifier = Modifier.align(Alignment.BottomStart))

        // Retains the menu's location and computed anchor through its exit animation: contextMenuFor
        // goes null the instant a dismiss/action fires, and the content below needs a moment longer.
        var lastMenuLocation by remember { mutableStateOf<SlotLocation?>(null) }
        var lastMenuAnchor by remember { mutableStateOf<Offset?>(null) }
        val activeMenuLocation = viewModel.contextMenuFor
        LaunchedEffect(activeMenuLocation) {
            if (activeMenuLocation != null) {
                lastMenuLocation = activeMenuLocation
                val coords = badgeCoords[activeMenuLocation]
                lastMenuAnchor = if (coords != null && coords.isAttached) {
                    val topLeft = coords.positionInRoot()
                    topLeft + Offset(coords.size.width / 2f, coords.size.height / 2f)
                } else {
                    null
                }
            }
        }

        if (activeMenuLocation != null) {
            val dismissInteractionSource = remember { MutableInteractionSource() }
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .clickable(indication = null, interactionSource = dismissInteractionSource) {
                        viewModel.dismissContextMenu()
                    },
            )
        }

        val menuAnchor = if (activeMenuLocation != null) {
            val coords = badgeCoords[activeMenuLocation]
            if (coords != null && coords.isAttached) {
                val topLeft = coords.positionInRoot()
                topLeft + Offset(coords.size.width / 2f, coords.size.height / 2f)
            } else {
                lastMenuAnchor
            }
        } else {
            lastMenuAnchor
        }
        AnimatedVisibility(
            visible = activeMenuLocation != null,
            enter = fadeIn(tween(120)) + scaleIn(
                initialScale = 0.15f,
                transformOrigin = TransformOrigin(1f, 0f),
                animationSpec = tween(180),
            ),
            exit = fadeOut(tween(100)) + scaleOut(
                targetScale = 0.15f,
                transformOrigin = TransformOrigin(1f, 0f),
                animationSpec = tween(140),
            ),
            modifier = if (menuAnchor != null) {
                // Keep all rows reachable even when the badge is on the bottom row.
                Modifier.layout { measurable, constraints ->
                    val menu = measurable.measure(constraints)
                    layout(menu.width, menu.height) {
                        menu.place(
                            (menuAnchor.x.roundToInt() - menu.width).coerceIn(0, constraints.maxWidth - menu.width),
                            menuAnchor.y.roundToInt().coerceIn(0, constraints.maxHeight - menu.height),
                        )
                    }
                }
            } else {
                Modifier.align(Alignment.Center)
            },
        ) {
            val location = activeMenuLocation ?: lastMenuLocation
            if (location != null) {
                val (menuPage, menuSlot) = when (location) {
                    is SlotLocation.Home -> location.pageIndex to location.slotIndex
                    is SlotLocation.InFolder -> 0 to location.slotIndex
                }
                val app = (slotAt(menuPage, menuSlot) as? GridItem.Entry)?.app
                CursorAfterOpening {
                    BubbleContextMenu(
                        active = activeMenuLocation != null && !viewModel.wallpaperPickerOpen,
                        showCreateFolder = location is SlotLocation.Home,
                        // Only apps can be inside a folder. Keep the rows while the menu fades out
                        // after removing one, since a menu can't be empty.
                        showAppActions = app != null || location is SlotLocation.InFolder,
                        informationLabel = if (app?.isShortcut == true) "Remove" else "Information",
                        onCreateFolder = {
                            SoundManager.playItemTap()
                            viewModel.onCreateFolderRequested(location)
                        },
                        onCustomizeIcon = {
                            SoundManager.playItemTap()
                            if (app != null) onCustomizeIcon(app.key)
                        },
                        onInformation = {
                            SoundManager.playItemTap()
                            viewModel.onInformationRequested(location)
                        },
                    )
                }
            }
        }
    }
}

@Composable
private fun LiftedBubbleVisual(item: GridItem) {
    when (item) {
        is GridItem.Entry -> AppBubble(app = item.app, size = EDIT_BUBBLE_SIZE, showLabel = false)
        is GridItem.FolderEntry -> FolderBubble(folder = item.folder, size = EDIT_BUBBLE_SIZE, showLabel = false)
    }
}

@Composable
private fun EditPageIndicator(pagerState: VitaPagerState, pageCount: Int, modifier: Modifier = Modifier) {
    PageIndicatorDots(
        count = pageCount,
        current = pagerState.currentPage,
        modifier = modifier,
    )
}

/**
 * A single edit-mode bubble. Deliberately has NO fixed outer size: it's sized by its dominant
 * child (the bubble itself, exactly [EDIT_BUBBLE_SIZE]) so the tracked bounds [PageGrid] uses for
 * the D-pad focus ring line up exactly with the bubble — the "..." badge overflows the top-right
 * corner via [Modifier.offset] without enlarging those bounds. While [isGrabbed], the real bubble
 * rides the floating cursor overlay instead, so this slot shows only a faint empty placeholder, and
 * not even that if [isCovered] by another item making room.
 */
@Composable
private fun EditableSlot(
    item: GridItem?,
    isGrabbed: Boolean,
    isCovered: () -> Boolean,
    onBodyClick: () -> Unit,
    onMenuClick: () -> Unit,
    onBadgeCoordinates: (LayoutCoordinates) -> Unit,
) {
    Box {
        if (isGrabbed) {
            Box(
                modifier = Modifier
                    .size(EDIT_BUBBLE_SIZE)
                    .clip(CircleShape)
                    .drawBehind { if (!isCovered()) drawCircle(Color.White.copy(alpha = 0.08f)) }
                    .clickable(onClick = onBodyClick),
            )
        } else {
            when (item) {
                is GridItem.Entry -> AppBubble(
                    app = item.app,
                    size = EDIT_BUBBLE_SIZE,
                    showLabel = false,
                    onClick = onBodyClick,
                )
                is GridItem.FolderEntry -> FolderBubble(
                    folder = item.folder,
                    size = EDIT_BUBBLE_SIZE,
                    showLabel = false,
                    onClick = onBodyClick,
                )
                null -> Box(
                    modifier = Modifier
                        .size(EDIT_BUBBLE_SIZE)
                        .clip(CircleShape)
                        .clickable(onClick = onBodyClick),
                )
            }
        }
        if (item != null && !isGrabbed) {
            Box(
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .offset(x = 8.dp, y = (-8).dp)
                    .size(22.dp)
                    .onGloballyPositioned(onBadgeCoordinates)
                    .clip(CircleShape)
                    .background(Color.White.copy(alpha = 0.9f))
                    .clickable(onClick = onMenuClick),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = Icons.Filled.MoreHoriz,
                    contentDescription = "Options",
                    tint = Color.Black,
                    modifier = Modifier.size(16.dp),
                )
            }
        }
    }
}

/** The buttons that belong to one page: Customize and remove in its corners, and add in the gap below. */
@Composable
private fun PageButtons(onWallpaper: () -> Unit, onRemove: () -> Unit, onAddBelow: () -> Unit) {
    Box(Modifier.fillMaxSize()) {
        Box(
            modifier = Modifier
                .align(Alignment.TopEnd)
                .padding(8.dp)
                .size(44.dp)
                .clip(CircleShape)
                .clickable(onClick = onRemove),
            contentAlignment = Alignment.Center,
        ) {
            Icon(Icons.Filled.Delete, "Remove page", Modifier.size(28.dp), tint = Color.White.copy(alpha = 0.95f))
        }
        Box(
            modifier = Modifier
                .align(Alignment.BottomEnd)
                .padding(8.dp)
                .size(56.dp, 44.dp)
                .clip(RoundedCornerShape(10.dp))
                .clickable(onClick = onWallpaper),
            contentAlignment = Alignment.Center,
        ) {
            Image(painterResource(R.drawable.ic_wallpaper), contentDescription = "Customize")
        }
        // Outside the frame, pointing at where the new page goes.
        Image(
            painterResource(R.drawable.ic_add_page),
            contentDescription = "Add page",
            modifier = Modifier
                .align(Alignment.BottomEnd)
                .offset(x = ADD_PAGE_SIZE.width - 4.dp, y = (ADD_PAGE_SIZE.height + EDIT_PAGE_GAP) / 2)
                .size(ADD_PAGE_SIZE)
                .clickable(remember { MutableInteractionSource() }, indication = null, onClick = onAddBelow),
        )
    }
}

/** Covers a page that is only peeking in, so that touching it goes there instead of moving its icons.
 * Separate so that crossing between pages mid-swipe recomposes nothing else. */
@Composable
private fun NeighborPageTouch(pagerState: VitaPagerState, pageIndex: Int, onClick: () -> Unit) {
    if (pagerState.currentPage == pageIndex) return
    Box(
        Modifier
            .fillMaxSize()
            .clickable(remember { MutableInteractionSource() }, indication = null, onClick = onClick),
    )
}

@Composable
private fun BottomHintBar(
    modifier: Modifier = Modifier,
    glyphs: ButtonGlyphs,
    onBack: () -> Unit,
    onMove: () -> Unit,
    onMenu: () -> Unit,
) {
    Row(
        modifier = modifier
            // Sets the hints apart from the next page, which can show behind them.
            .background(
                Brush.verticalGradient(
                    0f to Color.Transparent,
                    0.45f to Color.Black.copy(alpha = 0.45f),
                    1f to Color.Black.copy(alpha = 0.8f),
                ),
            )
            .padding(start = CORNER_BACK_BUTTON_SIZE.width + 12.dp),
        horizontalArrangement = Arrangement.spacedBy(20.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        HintItem(glyphs.right, label = "Back", onClick = onBack)
        HintItem(glyphs.top, label = "Menu", onClick = onMenu)
        HintItem(glyphs.left, label = "Move Mode", onClick = onMove)
    }
}

@Composable
private fun HintItem(@DrawableRes glyph: Int, label: String, onClick: () -> Unit) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        modifier = Modifier.clickable(remember { MutableInteractionSource() }, indication = null, onClick = onClick),
    ) {
        Image(painterResource(glyph), contentDescription = null, modifier = Modifier.size(28.dp))
        Text(
            text = label,
            color = Color.White,
            fontSize = 16.sp,
            style = TextStyle(shadow = Shadow(Color.Black.copy(alpha = 0.6f), Offset(2f, 2f), blurRadius = 4f)),
        )
    }
}
