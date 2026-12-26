package com.vitalauncher.app

import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.os.Process
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.viewModels
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import com.vitalauncher.app.audio.SoundManager
import com.vitalauncher.app.model.BackgroundMode
import com.vitalauncher.app.model.FolderInfo
import com.vitalauncher.app.model.GridItem
import com.vitalauncher.app.model.NavDirection
import com.vitalauncher.app.model.SlotLocation
import com.vitalauncher.app.ui.components.FolderZoomLayer
import com.vitalauncher.app.ui.components.LiveAreaLayer
import com.vitalauncher.app.ui.components.LiveAreaState
import com.vitalauncher.app.ui.components.LocalCustomIcons
import com.vitalauncher.app.ui.components.CursorAfterOpening
import com.vitalauncher.app.ui.components.LocalShowMenuFocus
import com.vitalauncher.app.ui.components.VitaStatusBar
import com.vitalauncher.app.ui.components.isNavigationPress
import com.vitalauncher.app.ui.components.liveAreaSwipe
import com.vitalauncher.app.ui.components.rememberImageMenus
import com.vitalauncher.app.ui.screens.EditModeScreen
import com.vitalauncher.app.ui.screens.FolderScreen
import com.vitalauncher.app.ui.screens.HomeScreen
import com.vitalauncher.app.ui.screens.WallpaperPickerScreen
import com.vitalauncher.app.ui.theme.vitaSkyBrush
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlin.math.abs

private const val WINDOW_PREFS = "window_prefs"
private const val KEY_SYSTEM_WALLPAPER = "system_wallpaper"

class MainActivity : ComponentActivity() {

    private val viewModel: LauncherViewModel by viewModels()
    private val liveArea by lazy {
        LiveAreaState(
            cards = viewModel.recentApps,
            spinEnabled = { viewModel.launchAnimationEnabled },
            onOpenCard = viewModel::openCard,
            onCloseCard = viewModel::closeCard,
            onLaunch = { card, shortcut ->
                if (shortcut == null) viewModel.launchApp(card) else viewModel.launchCardShortcut(card, shortcut)
            },
            onTab = viewModel::onCardTab,
        )
    }

    /** True from another app covering us until we're back in front. */
    private var wasCovered = false
    private var earlySystemWallpaper = false

    private fun applyWallpaperFlag(enabled: Boolean) {
        // Always kept on (as originally): the flag also drives the system's app open/close window
        // animations for a launcher, which change when it's removed.
        window.addFlags(WindowManager.LayoutParams.FLAG_SHOW_WALLPAPER)
        getSharedPreferences(WINDOW_PREFS, MODE_PRIVATE).edit().putBoolean(KEY_SYSTEM_WALLPAPER, enabled).apply()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Must happen here, not in the ViewModel: the ViewModel outlives an activity recreation, so
        // its init block wouldn't run again to restore audio. It also has to precede onResume(),
        // which starts the menu music.
        SoundManager.init(this, owner = this)
        // Created eagerly so the saved layout starts loading before the first composition.
        viewModel
        WindowCompat.setDecorFitsSystemWindows(window, false)
        window.statusBarColor = android.graphics.Color.TRANSPARENT
        window.navigationBarColor = android.graphics.Color.TRANSPARENT
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            window.isNavigationBarContrastEnforced = false
        }
        // Lets the system-drawn wallpaper (static image or live) show through behind our window
        // whenever the gradient background layer goes transparent for it.
        // The last-used background mode is cached so the right background shows from the first frame.
        earlySystemWallpaper = getSharedPreferences(WINDOW_PREFS, MODE_PRIVATE).getBoolean(KEY_SYSTEM_WALLPAPER, false)
        applyWallpaperFlag(earlySystemWallpaper)
        hideSystemBars(force = true)

        setContent {
            Surface(modifier = Modifier.fillMaxSize(), color = Color.Transparent) {
                CompositionLocalProvider(
                    LocalCustomIcons provides viewModel.customIcons,
                    LocalShowMenuFocus provides viewModel.showFocusRing,
                ) {
                    VitaLauncherRoot(viewModel, liveArea, earlySystemWallpaper) { applyWallpaperFlag(it) }
                }
            }
        }
        val uiTid = Process.myTid()
        window.decorView.post {
            PerformanceBooster.ensureInitialized(this, uiTid)
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        // Like the Vita's PS button: leaving an app lands on its card, and pressing Home again (or
        // from any other screen of ours) collapses back to the home screen.
        if (wasCovered && liveArea.isOnCard) return
        viewModel.resetToHome()
        liveArea.goHome()
    }

    override fun onStop() {
        super.onStop()
        wasCovered = true
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) {
            hideSystemBars(force = false)
            viewModel.refreshRecentApps(followUp = true)
        } else {
            // The stick's return to center would go to the other window.
            setStickDirection(null)
        }
    }

    override fun onResume() {
        super.onResume()
        wasCovered = false
        viewModel.onReturnedToLauncher()
        liveArea.onResume()
        PerformanceBooster.boostForResume()
        // Fires on cold start too, but the "returned home" chime only actually plays if an app
        // launch armed it — see SoundManager.notifyAppLaunched.
        SoundManager.onActivityResume()
        // Also the reliable point to notice apps installed/uninstalled while we were backgrounded
        // — including returning from the "Information" button's system uninstall screen — since
        // there's no manifest broadcast receiver for package changes; see
        // LauncherViewModel.syncInstalledApps.
        viewModel.syncInstalledApps()
        viewModel.refreshRecentApps(followUp = true)
    }

    override fun onPause() {
        super.onPause()
        setStickDirection(null)
        liveArea.finishAnimations()
        PerformanceBooster.onPause()
        viewModel.cancelPendingRecentsRefresh()
        // A launcher is "backgrounded" every time any other app opens, so this is the reliable
        // point to flush layout/wallpaper changes to disk before the process might be killed —
        // the debounced auto-save in the ViewModel may not have run yet at this point.
        viewModel.persistImmediately()
        SoundManager.onActivityPause()
    }

    override fun onDestroy() {
        super.onDestroy()
        liveArea.dispose()
        // A wallpaper change recreates the activity (Android 12+ regenerates the system colors), as
        // do dark mode, font size, etc. Keep these going for the replacement instance, which may
        // already have been created by now.
        if (!isChangingConfigurations) {
            PerformanceBooster.close()
            SoundManager.release(this)
        }
    }

    /** Hides the real status and navigation bars so only our own Vita-style bar shows; a swipe
     * from an edge can still reveal them temporarily (BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE),
     * transparent and without the forced black scrim behind the transient nav bar. */
    private fun hideSystemBars(force: Boolean = false) {
        val types = WindowInsetsCompat.Type.statusBars() or WindowInsetsCompat.Type.navigationBars()
        if (!force) {
            val insets = ViewCompat.getRootWindowInsets(window.decorView)
            if (insets != null && !insets.isVisible(types)) return
        }
        val controller = WindowInsetsControllerCompat(window, window.decorView)
        controller.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        controller.hide(types)
    }

    // ---------- Gamepad / D-pad navigation ----------

    private var navDirectionHeld: NavDirection? = null
    private var navHeldSinceMs = 0L
    private var navLastFiredMs = 0L
    private var stickDirection: NavDirection? = null
    private var stickDeviceId = 0
    private var peelKeyHeld = false

    /** A stick or hat held still sends no further events, so its repeats have to be timed here.
     * [tryNavigate] decides which of these ticks actually move the cursor. */
    private val stickRepeat = object : Runnable {
        override fun run() {
            val direction = stickDirection ?: return
            if (InputDevice.getDevice(stickDeviceId) == null) {
                setStickDirection(null)
                return
            }
            tryNavigate(direction)
            window.decorView.postDelayed(this, STICK_POLL_MS)
        }
    }

    private fun setStickDirection(direction: NavDirection?) {
        if (direction == stickDirection) return
        stickDirection = direction
        window.decorView.removeCallbacks(stickRepeat)
        if (direction == null) navDirectionHeld = null else stickRepeat.run()
    }

    private val menuOpen: Boolean
        get() = viewModel.wallpaperPickerOpen || viewModel.contextMenuFor != null

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.isNavigationPress()) viewModel.onButtonInteraction()
        // Always hear Circle/B come back up, whatever has happened since it went down.
        if (event.keyCode == KeyEvent.KEYCODE_BUTTON_B && event.action == KeyEvent.ACTION_UP && peelKeyHeld) {
            peelKeyHeld = false
            liveArea.releaseHeldPeel()
            return true
        }
        if (viewModel.isRenamingFolder && !liveArea.isOnCard) {
            when (event.keyCode) {
                KeyEvent.KEYCODE_BUTTON_A -> {
                    if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
                        super.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_ENTER))
                        super.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_ENTER))
                    }
                    return true
                }
                KeyEvent.KEYCODE_BUTTON_X, KeyEvent.KEYCODE_BUTTON_Y,
                KeyEvent.KEYCODE_BUTTON_L1, KeyEvent.KEYCODE_BUTTON_R1 -> return true
                KeyEvent.KEYCODE_BUTTON_B -> {} // Closes the folder below, which saves the name.
                else -> return super.dispatchKeyEvent(event)
            }
        }
        directionForKeyCode(event.keyCode)?.let { direction ->
            when (event.action) {
                KeyEvent.ACTION_DOWN -> tryNavigate(direction)
                KeyEvent.ACTION_UP -> if (navDirectionHeld == direction) navDirectionHeld = null
            }
            return true
        }
        if (event.keyCode == KeyEvent.KEYCODE_BUTTON_L1 || event.keyCode == KeyEvent.KEYCODE_BUTTON_R1) {
            // Like swiping, this works from the home screen too, but not in edit mode or menus.
            val pressed = event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0
            if (pressed && !menuOpen && !viewModel.isEditMode) {
                liveArea.stepPage(if (event.keyCode == KeyEvent.KEYCODE_BUTTON_L1) -1 else 1)
            }
            return true
        }
        if (liveArea.busy || liveArea.isOnCard) {
            val pressed = event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0
            when {
                isConfirmKeyCode(event.keyCode) -> if (pressed) liveArea.confirm()
                event.keyCode == KeyEvent.KEYCODE_BUTTON_B -> if (pressed) {
                    peelKeyHeld = true
                    liveArea.holdPeel()
                }
                event.keyCode == KeyEvent.KEYCODE_BUTTON_X || event.keyCode == KeyEvent.KEYCODE_BUTTON_Y -> {}
                else -> return super.dispatchKeyEvent(event)
            }
            return true
        }
        if (menuOpen) {
            when (event.keyCode) {
                KeyEvent.KEYCODE_BUTTON_B, KeyEvent.KEYCODE_ESCAPE -> {
                    if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
                        onBackPressedDispatcher.onBackPressed()
                    }
                    return true
                }
                KeyEvent.KEYCODE_BUTTON_X, KeyEvent.KEYCODE_BUTTON_Y -> return true
            }
            return super.dispatchKeyEvent(event)
        }
        if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0 && isConfirmKeyCode(event.keyCode)) {
            viewModel.confirmFocused(liveArea::open)
            return true
        }
        if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0 && event.keyCode == KeyEvent.KEYCODE_BUTTON_Y) {
            viewModel.onYButtonPressed()
            return true
        }
        if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0 && event.keyCode == KeyEvent.KEYCODE_BUTTON_X) {
            viewModel.toggleLiftAtFocus()
            return true
        }
        if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0 && event.keyCode == KeyEvent.KEYCODE_BUTTON_B) {
            viewModel.cancelGrabOrExit()
            return true
        }
        return super.dispatchKeyEvent(event)
    }

    override fun onGenericMotionEvent(event: MotionEvent): Boolean {
        if (event.source and InputDevice.SOURCE_JOYSTICK == InputDevice.SOURCE_JOYSTICK) {
            val hatX = event.getAxisValue(MotionEvent.AXIS_HAT_X)
            val hatY = event.getAxisValue(MotionEvent.AXIS_HAT_Y)
            val stickX = event.getAxisValue(MotionEvent.AXIS_X)
            val stickY = event.getAxisValue(MotionEvent.AXIS_Y)
            val x = if (abs(hatX) > 0.5f) hatX else stickX
            val y = if (abs(hatY) > 0.5f) hatY else stickY
            val direction = directionForStick(x, y)
            if (direction != null) {
                viewModel.onButtonInteraction()
                stickDeviceId = event.deviceId
            }
            setStickDirection(direction)
            return true
        }
        return super.onGenericMotionEvent(event)
    }

    private fun directionForKeyCode(keyCode: Int): NavDirection? = when (keyCode) {
        KeyEvent.KEYCODE_DPAD_UP -> NavDirection.UP
        KeyEvent.KEYCODE_DPAD_DOWN -> NavDirection.DOWN
        KeyEvent.KEYCODE_DPAD_LEFT -> NavDirection.LEFT
        KeyEvent.KEYCODE_DPAD_RIGHT -> NavDirection.RIGHT
        else -> null
    }

    private fun isConfirmKeyCode(keyCode: Int): Boolean = keyCode == KeyEvent.KEYCODE_BUTTON_A ||
        keyCode == KeyEvent.KEYCODE_DPAD_CENTER ||
        keyCode == KeyEvent.KEYCODE_ENTER ||
        keyCode == KeyEvent.KEYCODE_NUMPAD_ENTER

    private fun directionForStick(x: Float, y: Float): NavDirection? {
        val deadzone = 0.5f
        return if (abs(x) >= abs(y)) {
            when {
                x >= deadzone -> NavDirection.RIGHT
                x <= -deadzone -> NavDirection.LEFT
                else -> null
            }
        } else {
            when {
                y >= deadzone -> NavDirection.DOWN
                y <= -deadzone -> NavDirection.UP
                else -> null
            }
        }
    }

    private fun navigate(direction: NavDirection) {
        if (liveArea.busy || liveArea.isOnCard) {
            liveArea.navigate(direction)
            return
        }
        if (viewModel.isRenamingFolder) return
        if (!menuOpen) {
            val moved = viewModel.moveFocus(direction)
            if (!moved && direction == NavDirection.RIGHT && !viewModel.isEditMode) liveArea.showFirstCard()
            return
        }
        // Send both stick and D-pad steps to the focused Compose row, bypassing grid dispatch.
        val code = when (direction) {
            NavDirection.UP -> KeyEvent.KEYCODE_DPAD_UP
            NavDirection.DOWN -> KeyEvent.KEYCODE_DPAD_DOWN
            NavDirection.LEFT -> KeyEvent.KEYCODE_DPAD_LEFT
            NavDirection.RIGHT -> KeyEvent.KEYCODE_DPAD_RIGHT
        }
        super.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, code))
        super.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_UP, code))
    }

    /** Fires [direction] immediately on a fresh press, then throttles repeats while held so the
     * cursor doesn't fly across the grid faster than it can visibly glide. */
    private fun tryNavigate(direction: NavDirection) {
        val now = System.currentTimeMillis()
        if (direction != navDirectionHeld) {
            navDirectionHeld = direction
            navHeldSinceMs = now
            navLastFiredMs = now
            navigate(direction)
            return
        }
        val requiredGap = if (now - navHeldSinceMs < NAV_INITIAL_DELAY_MS) Long.MAX_VALUE else NAV_REPEAT_MS
        if (now - navLastFiredMs >= requiredGap) {
            navLastFiredMs = now
            navigate(direction)
        }
    }

    private companion object {
        const val NAV_INITIAL_DELAY_MS = 380L
        const val NAV_REPEAT_MS = 220L
        const val STICK_POLL_MS = 20L
    }
}

private fun homeContainer(viewModel: LauncherViewModel) = EditContainer(
    pageCount = viewModel.pages.size,
    slotAt = { pageIndex, slotIndex -> viewModel.pages.getOrNull(pageIndex)?.slots?.getOrNull(slotIndex) },
    locationAt = { pageIndex, slotIndex -> SlotLocation.Home(pageIndex, slotIndex) },
    allowAddPage = true,
)

private fun folderContainer(folder: FolderInfo) = EditContainer(
    pageCount = 1,
    slotAt = { _, slotIndex ->
        folder.items.getOrNull(slotIndex)?.let { GridItem.Entry(it) }
    },
    locationAt = { _, slotIndex -> SlotLocation.InFolder(folder.id, slotIndex) },
    allowAddPage = false,
)

private data class EditContainer(
    val pageCount: Int,
    val slotAt: (Int, Int) -> GridItem?,
    val locationAt: (Int, Int) -> SlotLocation,
    val allowAddPage: Boolean,
)

/**
 * The whole app is five stacked layers, back to front:
 *  1. A static sky background that never itself moves, scales, or animates.
 *  2. The home icon grid (and, above it, the edit-mode overview), the only layer that scales
 *     when entering/exiting edit mode.
 *  3. Folder content, its own independent layer (no shared instance with the background/status
 *     bar) fronted by a single giant bubble that grows from the tapped icon.
 *  4. LiveArea cards, one screen each to the right of everything above. Moving between them and
 *     home slides layers 2 and 3 aside.
 *  5. The status bar, always on top and never affected by anything happening beneath it.
 */
@Composable
private fun VitaLauncherRoot(
    viewModel: LauncherViewModel,
    liveArea: LiveAreaState,
    earlySystemWallpaper: Boolean,
    onWallpaperModeChanged: (Boolean) -> Unit,
) {
    // There's nothing behind the home screen, and by default Back would close the launcher. Comes
    // first because the most recently added handler wins.
    BackHandler {}

    // Until the saved layout finishes loading, trust the cached mode so the window doesn't flash
    // the default gradient (or black) before the real background appears.
    val useSystemWallpaper = if (viewModel.isLoading) earlySystemWallpaper
        else viewModel.backgroundMode == BackgroundMode.SYSTEM_WALLPAPER
    LaunchedEffect(useSystemWallpaper, viewModel.isLoading) {
        if (!viewModel.isLoading) onWallpaperModeChanged(useSystemWallpaper)
    }
    var lastFolder by remember { mutableStateOf<FolderInfo?>(null) }
    LaunchedEffect(viewModel.openFolder) {
        viewModel.openFolder?.let { lastFolder = it }
    }

    val customizeIcon = rememberImageMenus(viewModel)
    // Starting from the tap on its bubble, so the image is ready by the time a card appears.
    LaunchedEffect(viewModel, liveArea) {
        snapshotFlow { (viewModel.recentApps + listOfNotNull(liveArea.opening?.app)).mapTo(mutableSetOf()) { it.key } }
            .collectLatest { viewModel.showCardImages(it) }
    }
    val homeInEditMode = viewModel.isEditMode && viewModel.openFolder == null
    val homeScale by animateFloatAsState(
        targetValue = if (homeInEditMode) 0.92f else 1f,
        animationSpec = tween(260),
        label = "homeZoom",
    )
    // The edit-mode overview and the open-folder layer both redraw their own icons on top of a
    // transparent backdrop, so the plain home grid underneath must fade out in either case —
    // otherwise it shows through as a second, misaligned copy of whatever's on top of it.
    val homeAlpha by animateFloatAsState(
        targetValue = if (homeInEditMode || viewModel.openFolder != null) 0f else 1f,
        animationSpec = tween(200),
        label = "homeFade",
    )

    Box(
        modifier = Modifier
            .fillMaxSize()
            .pointerInput(Unit) {
                awaitPointerEventScope {
                    var anyPressedLast = false
                    while (true) {
                        val event = awaitPointerEvent(PointerEventPass.Initial)
                        if (liveArea.busy) {
                            event.changes.forEach { it.consume() }
                            continue
                        }
                        val anyPressed = event.changes.any { it.pressed }
                        if (anyPressed) {
                            if (!anyPressedLast || viewModel.showFocusRing) {
                                viewModel.onTouchInteraction()
                            }
                        } else if (anyPressedLast || !viewModel.dragArmed) {
                            // Every pointer is up: any touch that was already down when edit mode
                            // was entered has now fully released, so a fresh drag can be trusted.
                            viewModel.armDrag()
                        }
                        anyPressedLast = anyPressed
                    }
                }
            }
            .liveAreaSwipe(liveArea) { !viewModel.isEditMode && !viewModel.wallpaperPickerOpen },
    ) {
        // Layer 1: static background — a solid gradient theme, or transparent so the system
        // wallpaper (drawn behind our window via FLAG_SHOW_WALLPAPER) shows through instead.
        val backgroundBrush = if (useSystemWallpaper) {
            null
        } else {
            vitaSkyBrush(viewModel.colorThemeIndex)
        }
        Box(
            Modifier.fillMaxSize().let { m ->
                if (backgroundBrush != null) m.background(backgroundBrush) else m
            },
        )

        // A card can also be opened from inside a folder, which then slides away with the rest.
        val slideOut = Modifier.graphicsLayer { translationX = -size.width * liveArea.homeShift }

        // Layer 2: home icon grid + edit-mode overview.
        HomeScreen(viewModel, liveArea, modifier = Modifier.graphicsLayer {
            // Read in the draw phase so the zoom/fade animation doesn't recompose the whole home
            // grid on every frame.
            scaleX = homeScale
            scaleY = homeScale
            alpha = homeAlpha
            translationX = -size.width * liveArea.homeShift
        })
        // Fading the home grid out doesn't stop it from being touched through gaps in what's on top.
        if (homeInEditMode || viewModel.openFolder != null) {
            Box(Modifier.fillMaxSize().pointerInput(Unit) {})
        }

        AnimatedVisibility(
            visible = homeInEditMode,
            modifier = slideOut,
            enter = scaleIn(initialScale = 0.85f, animationSpec = tween(260)) + fadeIn(tween(200)),
            exit = scaleOut(targetScale = 0.85f, animationSpec = tween(220)) + fadeOut(tween(180)),
        ) {
            val container = homeContainer(viewModel)
            EditModeScreen(
                viewModel = viewModel,
                pageCount = container.pageCount,
                slotAt = container.slotAt,
                locationAt = container.locationAt,
                allowAddPage = container.allowAddPage,
                onCustomizeIcon = customizeIcon,
            )
        }

        // Layer 3: folder content, independent of the background/status bar. Its backdrop is a
        // single giant glossy bubble growing from the tapped icon, so only its curved rim shows.
        FolderZoomLayer(
            visible = viewModel.openFolder != null,
            originSlotIndex = viewModel.folderOriginSlotIndex,
            isEditMode = viewModel.isEditMode,
            modifier = slideOut,
        ) {
            lastFolder?.let { folder ->
                // Same fade used for the home grid underneath its own edit-mode overview: without
                // it, the plain folder view stays fully visible and shows through the overview's
                // transparent backdrop as a second, misaligned copy of the same icons.
                val folderAlpha by animateFloatAsState(
                    targetValue = if (viewModel.isEditMode) 0f else 1f,
                    animationSpec = tween(200),
                    label = "folderFade",
                )
                FolderScreen(viewModel, folder, liveArea, modifier = Modifier.graphicsLayer { alpha = folderAlpha })

                AnimatedVisibility(
                    visible = viewModel.isEditMode,
                    enter = scaleIn(initialScale = 0.85f, animationSpec = tween(260)) + fadeIn(tween(200)),
                    exit = scaleOut(targetScale = 0.85f, animationSpec = tween(220)) + fadeOut(tween(180)),
                ) {
                    val container = folderContainer(folder)
                    EditModeScreen(
                        viewModel = viewModel,
                        pageCount = container.pageCount,
                        slotAt = container.slotAt,
                        locationAt = container.locationAt,
                        allowAddPage = container.allowAddPage,
                        onCustomizeIcon = customizeIcon,
                    )
                }
            }
        }

        // Layer 3.5: the fullscreen wallpaper/color picker, opened from edit mode.
        AnimatedVisibility(
            visible = viewModel.wallpaperPickerOpen,
            modifier = slideOut,
            enter = fadeIn(tween(200)),
            exit = fadeOut(tween(180)),
        ) {
            CursorAfterOpening { WallpaperPickerScreen(viewModel = viewModel) }
        }

        // Layer 4: LiveArea cards.
        LiveAreaLayer(
            state = liveArea,
            cards = viewModel.recentApps,
            showHomeArrow = !viewModel.isEditMode && !viewModel.wallpaperPickerOpen,
            showCursor = viewModel.showFocusRing,
            canContinue = viewModel::canContinue,
            cardImages = viewModel.cardImages,
            loadContent = viewModel::loadLiveArea,
        )
        // FolderScreen steps aside for this while a card opened from it is showing.
        BackHandler(enabled = liveArea.isOnCard || liveArea.busy) { liveArea.goHome() }

        // Layer 4.5: brief toast messages (e.g. "That page is full") — was previously tracked in
        // the ViewModel but never actually rendered anywhere, so warnings like a full page or a
        // full folder failed silently with no feedback at all.
        val toastMessage = viewModel.toast
        LaunchedEffect(toastMessage) {
            if (toastMessage == null) return@LaunchedEffect
            delay(1800)
            viewModel.consumeToast()
        }
        AnimatedVisibility(
            visible = toastMessage != null,
            enter = fadeIn(tween(150)),
            exit = fadeOut(tween(200)),
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .navigationBarsPadding()
                .padding(bottom = 96.dp),
        ) {
            Box(
                modifier = Modifier
                    .clip(RoundedCornerShape(20.dp))
                    .background(Color.Black.copy(alpha = 0.85f))
                    .padding(horizontal = 20.dp, vertical = 12.dp),
            ) {
                Text(text = toastMessage.orEmpty(), color = Color.White, fontSize = 14.sp)
            }
        }

        // Layer 5: status bar, fixed on top. Edit mode uses the whole screen for its pages, but
        // Customize, which opens over it, is laid out below the bar.
        AnimatedVisibility(
            visible = !viewModel.isEditMode || viewModel.wallpaperPickerOpen,
            enter = slideInVertically(tween(200)) { -it },
            exit = slideOutVertically(tween(200)) { -it },
        ) {
            VitaStatusBar(
                recentApps = viewModel.recentApps,
                currentKey = if (liveArea.isOnCard) liveArea.currentKey else null,
                onHomeClick = {
                    SoundManager.playItemTap()
                    viewModel.resetToHome()
                    liveArea.goHome()
                },
                onRecentAppClick = { app ->
                    // Edit mode and Customize would otherwise still be waiting back on the home page.
                    if (viewModel.isEditMode) viewModel.exitEditMode()
                    viewModel.closeWallpaperPicker()
                    liveArea.showCard(app)
                },
            )
        }
    }
}
