package com.vitalauncher.app.ui.components

import android.animation.ValueAnimator
import android.os.SystemClock
import androidx.compose.animation.core.FastOutLinearInEasing
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animate
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.lerp
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.platform.AndroidUiDispatcher
import androidx.compose.ui.unit.toSize
import com.vitalauncher.app.audio.SoundManager
import com.vitalauncher.app.model.AppInfo
import com.vitalauncher.app.model.LiveAreaContent
import com.vitalauncher.app.model.NavDirection
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.roundToInt

// Everything below was timed against a frame-by-frame capture of the real LiveArea.
internal const val CARD_SPAWN_MS = 230f
private const val OPEN_END_MS = 900f

/** How long the screen stays empty between a card falling away and its neighbour sliding in. */
private const val AFTER_PEEL_PAUSE_MS = 300L

/** Where the folded corner's tip sits relative to the card's top-right corner, in card heights. */
internal val PEEL_REST = Offset(-0.118f, 0.148f)
private val PEEL_GONE = Offset(-0.4f, 3.2f)

private class PeelKey(val ms: Float, val tip: Offset)

/** Holding Circle/B: the corner sweeps over, hovers for a moment, and then the page drops away.
 * Letting go any time before [PEEL_COMMIT_MS] lays it back down. */
private val HOLD_PEEL = listOf(
    PeelKey(0f, PEEL_REST),
    PeelKey(110f, Offset(-0.41f, 0.41f)),
    PeelKey(240f, Offset(-0.83f, 0.96f)),
    PeelKey(380f, Offset(-0.71f, 1.36f)),
    PeelKey(650f, Offset(-0.68f, 1.46f)),
)
private const val PEEL_COMMIT_MS = 650f

private val PAGE_SPRING = spring(
    dampingRatio = Spring.DampingRatioNoBouncy,
    stiffness = 300f,
    visibilityThreshold = 0.0005f,
)

/** The tabs hanging from the top of a card, left to right. */
enum class CardTab { MENU, APP_INFO, STORE }

internal fun cardTabs(content: LiveAreaContent?): List<CardTab> =
    CardTab.entries.filter { it != CardTab.STORE || content?.hasStore == true }

/** The bubble-spin and card-spawn animation that plays after tapping a home screen bubble. */
@Stable
class CardOpening(val app: AppInfo, val origin: Rect?) {
    /** Real milliseconds since the tap. */
    var elapsedMs by mutableFloatStateOf(0f)
        internal set
    internal var spawned = false
}

/**
 * The horizontal strip of pages: the home screen at position 0, then one card per recent app.
 *
 * The position is stored as "the page we're on" ([currentKey], null for home) plus a [residual]
 * offset that animates to zero. The recents list can therefore be reordered or trimmed underneath
 * the user (launching, Shizuku syncing, uninstalls) without the visible page moving.
 */
@Stable
class LiveAreaState(
    private val cards: List<AppInfo>,
    private val spinEnabled: () -> Boolean,
    private val onOpenCard: (AppInfo) -> Unit,
    private val onCloseCard: (AppInfo) -> Unit,
    private val onLaunch: (card: AppInfo, shortcut: AppInfo?) -> Unit,
    private val onTab: (card: AppInfo, tab: CardTab) -> Unit,
) {
    private val scope = CoroutineScope(AndroidUiDispatcher.Main + SupervisorJob())

    /** On-screen position of every home/folder bubble, for the spin to lift off from. */
    internal val bubbles = mutableMapOf<String, LayoutCoordinates>()
    internal val contents = mutableStateMapOf<String, LiveAreaContent>()

    var currentKey by mutableStateOf<String?>(null)
        private set
    private var residual by mutableFloatStateOf(0f)

    /** Bumped whenever the launcher comes back, so cards re-read their shortcuts. */
    var refreshEpoch by mutableIntStateOf(0)
        private set

    var opening by mutableStateOf<CardOpening?>(null)
        private set

    /** Numbered as in [LiveAreaGrid]. */
    var focusedItem by mutableIntStateOf(0)
        private set

    private var peelingKey by mutableStateOf<String?>(null)
    private var peelTip by mutableStateOf(PEEL_REST)

    /** From the moment a peeled page is let go until its neighbour has slid in. */
    private var removing by mutableStateOf(false)
    private var falling: AppInfo? = null

    /** Hides cards to the right while the left neighbour slides into a removed card's place. */
    private var hideRightCards by mutableStateOf(false)

    private var pageJob: Job? = null
    private var peelJob: Job? = null
    private var openJob: Job? = null
    private var pageVelocity = 0f
    private var lastLaunchMs = 0L

    /** 0 is home; a key that has left the list also counts as home. */
    private fun pageOf(key: String?): Int = if (key == null) 0 else cards.indexOfFirst { it.key == key } + 1
    private val currentPage: Int get() = pageOf(currentKey)
    private val currentCard: AppInfo? get() = cards.getOrNull(currentPage - 1)

    /** Continuous page position. Read only while drawing. */
    val position: Float get() = currentPage + residual
    val isOnCard: Boolean get() = currentPage > 0
    val isMoving: Boolean get() = opening != null || residual != 0f
    val busy: Boolean get() = opening != null || removing

    /** How far the home layer has moved off to the left, in screen widths. */
    val homeShift: Float
        get() {
            val motion = opening ?: return position
            val t = (motion.elapsedMs / 130f).coerceIn(0f, 1f)
            return maxOf(position, t * t * (2f - t))
        }

    /** Whether any of the card on [page] is on screen. */
    internal fun showsCard(page: Int): Boolean {
        val offset = page - position
        return abs(offset) < 1f && !(hideRightCards && page > currentPage)
    }

    fun peelOf(key: String): Offset = if (peelingKey == key) peelTip else PEEL_REST

    // ---------- Opening ----------

    fun open(app: AppInfo) {
        if (busy || position != 0f) return
        if (!spinEnabled() || !ValueAnimator.areAnimatorsEnabled()) {
            onOpenCard(app)
            showCard(app)
            return
        }
        val bubble = bubbles[app.key]?.takeIf { it.isAttached }
        val motion = CardOpening(app, bubble?.let { Rect(it.positionInRoot(), it.size.toSize()) })
        opening = motion
        SoundManager.playIconSpin()
        openJob = scope.launch {
            val start = withFrameNanos { it }
            while (motion.elapsedMs < OPEN_END_MS) {
                motion.elapsedMs = withFrameNanos { (it - start) / 1_000_000f }
                if (motion.elapsedMs >= CARD_SPAWN_MS) spawn(motion)
            }
            opening = null
        }
    }

    private fun spawn(motion: CardOpening) {
        if (motion.spawned) return
        motion.spawned = true
        onOpenCard(motion.app)
        currentKey = motion.app.key
        residual = 0f
        focusedItem = 0
    }

    // ---------- Paging ----------

    fun showCard(app: AppInfo) {
        if (!busy) scrollTo(pageOf(app.key))
    }

    fun goHome() {
        if (!busy) scrollTo(0)
    }

    /** Steps from the home screen onto the first card. */
    fun showFirstCard() {
        if (!busy && cards.isNotEmpty()) scrollTo(1)
    }

    /** L1/R1: one page left or right, whatever the selection cursor is on. */
    fun stepPage(delta: Int) {
        if (busy || peelingKey != null) return
        val target = currentPage + delta
        if (target in 0..cards.size) scrollTo(target)
    }

    private fun scrollTo(page: Int, initialVelocity: Float = pageVelocity) {
        val from = position
        val target = page.coerceIn(0, cards.size)
        if (target != currentPage) {
            layPageDown()
            focusedItem = 0
            SoundManager.playPageSwipe()
        }
        currentKey = cards.getOrNull(target - 1)?.key
        settle(from - target, initialVelocity)
    }

    private fun settle(from: Float, initialVelocity: Float) {
        pageJob?.cancel()
        residual = from
        if (from == 0f || !ValueAnimator.areAnimatorsEnabled()) {
            residual = 0f
            pageVelocity = 0f
            return
        }
        pageJob = scope.launch { animateResidual(initialVelocity) }
    }

    private suspend fun animateResidual(initialVelocity: Float) {
        animate(residual, 0f, initialVelocity, PAGE_SPRING) { value, velocity ->
            residual = value
            pageVelocity = velocity
        }
        residual = 0f
        pageVelocity = 0f
    }

    val canSwipe: Boolean get() = !busy && (isOnCard || cards.isNotEmpty())

    fun beginSwipe() {
        pageJob?.cancel()
        pageVelocity = 0f
    }

    fun swipeBy(deltaPages: Float) {
        if (busy) return
        // Pull more weakly once past either end of the strip.
        val pastEnd = (position <= 0f && deltaPages < 0f) || (position >= cards.size && deltaPages > 0f)
        val moved = position + if (pastEnd) deltaPages * 0.25f else deltaPages
        residual = moved.coerceIn(-0.2f, cards.size + 0.2f) - currentPage
    }

    fun endSwipe(velocityPages: Float) {
        if (busy) return
        val target = when {
            velocityPages > FLING_PAGES -> ceil(position).toInt()
            velocityPages < -FLING_PAGES -> floor(position).toInt()
            else -> position.roundToInt()
        }
        scrollTo(target, velocityPages.coerceIn(-6f, 6f))
    }

    // ---------- Selection cursor ----------

    fun navigate(direction: NavDirection) {
        if (busy || peelingKey != null) return
        val card = currentCard ?: return
        val content = contents[card.key]
        val count = 1 + content?.shortcuts.orEmpty().size
        val tabCount = cardTabs(content).size
        val next = LiveAreaGrid.neighbour(focusedItem.coerceIn(-tabCount, count - 1), count, tabCount, direction)
        when {
            next != null -> focusedItem = next
            direction == NavDirection.LEFT -> scrollTo(currentPage - 1)
            direction == NavDirection.RIGHT && currentPage < cards.size -> scrollTo(currentPage + 1)
        }
    }

    fun confirm() {
        val card = currentCard ?: return
        activate(card, focusedItem)
    }

    /** [item] is numbered as in [LiveAreaGrid]. */
    internal fun activate(card: AppInfo, item: Int) {
        if (busy || peelingKey != null || card.key != currentKey) return
        val now = SystemClock.uptimeMillis()
        if (now - lastLaunchMs < 600) return
        lastLaunchMs = now
        focusedItem = item
        if (item < 0) {
            cardTabs(contents[card.key]).getOrNull(LiveAreaGrid.tabIndex(item))?.let { onTab(card, it) }
            return
        }
        val shortcut = if (item == 0) null else contents[card.key]?.shortcuts?.getOrNull(item - 1) ?: return
        onLaunch(card, shortcut)
    }

    // ---------- Peeling ----------

    private fun beginPeel(): AppInfo? {
        if (busy) return null
        val card = currentCard ?: return null
        peelJob?.cancel()
        if (peelingKey != card.key) peelTip = PEEL_REST
        peelingKey = card.key
        return card
    }

    fun holdPeel() {
        val card = beginPeel() ?: return
        peelJob = scope.launch {
            // Pick up from wherever an earlier, released peel has got to.
            val from = peelTip
            val start = withFrameNanos { it }
            var ms = 0f
            while (ms < PEEL_COMMIT_MS) {
                ms = withFrameNanos { (it - start) / 1_000_000f }
                peelTip = lerp(from, holdTip(ms), (ms / 110f).coerceAtMost(1f))
            }
            remove(card)
        }
    }

    private fun holdTip(ms: Float): Offset {
        val next = HOLD_PEEL.indexOfFirst { it.ms > ms }
        if (next < 0) return HOLD_PEEL.last().tip
        val a = HOLD_PEEL[next - 1]
        val b = HOLD_PEEL[next]
        return lerp(a.tip, b.tip, (ms - a.ms) / (b.ms - a.ms))
    }

    /** Circle/B was let go: put the page back unless it has already come loose. */
    fun releaseHeldPeel() {
        if (!removing && peelingKey != null) returnPeel()
    }

    internal fun beginPeelDrag(): Boolean = beginPeel() != null

    internal fun dragPeel(deltaInCardHeights: Offset) {
        if (removing || peelingKey == null) return
        val tip = peelTip + deltaInCardHeights
        peelTip = Offset(tip.x.coerceAtMost(-0.04f), tip.y.coerceAtLeast(0.04f))
    }

    /** [velocity] is in card heights per second. */
    internal fun endPeelDrag(velocity: Offset) {
        val card = currentCard
        if (removing || card == null || peelingKey != card.key) return
        val pulled = peelTip.getDistance()
        val away = velocity.y - velocity.x
        val flicked = pulled > 0.35f && away > 3f
        if (flicked || (pulled > 1.1f && away > -1.5f)) {
            peelJob?.cancel()
            peelJob = scope.launch { remove(card) }
        } else {
            returnPeel()
        }
    }

    private fun returnPeel() {
        peelJob?.cancel()
        peelJob = scope.launch {
            val from = peelTip
            animate(0f, 1f, animationSpec = tween(300, easing = FastOutSlowInEasing)) { t, _ ->
                peelTip = lerp(from, PEEL_REST, t)
            }
            peelingKey = null
        }
    }

    private fun layPageDown() {
        if (removing) return
        peelJob?.cancel()
        peelingKey = null
        peelTip = PEEL_REST
    }

    private suspend fun remove(card: AppInfo) {
        removing = true
        falling = card
        pageJob?.cancel()
        residual = 0f
        SoundManager.playPageSwipe()
        val from = peelTip
        animate(0f, 1f, animationSpec = tween(240, easing = FastOutLinearInEasing)) { t, _ ->
            peelTip = lerp(from, PEEL_GONE, t)
        }
        delay(AFTER_PEEL_PAUSE_MS)
        detachFallenCard()
        animateResidual(0f)
        hideRightCards = false
        removing = false
    }

    /** Closes the peeled card and lines up the page on its left to slide in. */
    private fun detachFallenCard() {
        val card = falling ?: return
        falling = null
        val left = cards.getOrNull(pageOf(card.key) - 2)?.key
        hideRightCards = true
        currentKey = left
        residual = 1f
        focusedItem = 0
        onCloseCard(card)
        peelingKey = null
        peelTip = PEEL_REST
    }

    // ---------- Lifecycle ----------

    /** Skips to the end of whatever is animating, e.g. when another app takes the screen. */
    fun finishAnimations() {
        opening?.let { motion ->
            openJob?.cancel()
            spawn(motion)
            opening = null
        }
        peelJob?.cancel()
        detachFallenCard()
        hideRightCards = false
        removing = false
        layPageDown()
        pageJob?.cancel()
        residual = 0f
        pageVelocity = 0f
    }

    fun onResume() {
        refreshEpoch++
    }

    /** The current card's app disappeared (uninstalled, or cleared from Android's recents). */
    internal fun forgetMissingCard() {
        if (!busy && currentKey != null && !isOnCard) {
            currentKey = null
            focusedItem = 0
        }
    }

    fun dispose() = scope.cancel()

    private companion object {
        const val FLING_PAGES = 0.5f
    }
}

/**
 * Where things sit inside a card. Start is in the middle; shortcuts fill the space beside it and
 * then a row along the bottom. Tabs hang from the top edge, numbered downwards from -1:
 *
 *       [-1][-2][-3]
 *     [2] [Start] [1]
 *     [3]   [5]   [4]
 */
internal object LiveAreaGrid {
    const val MAX_SHORTCUTS = 5

    fun tabItem(index: Int): Int = -1 - index
    fun tabIndex(item: Int): Int = -1 - item

    /** (row, column) of an item, where item 0 is Start. */
    fun cell(item: Int, count: Int): Pair<Int, Int> = if (item < 0) -1 to tabIndex(item) else when (item) {
        0 -> 0 to 1
        1 -> 0 to 2
        2 -> 0 to 0
        3 -> 1 to if (count == 4) 1 else 0
        4 -> 1 to 2
        else -> 1 to 1
    }

    fun neighbour(item: Int, count: Int, tabCount: Int, direction: NavDirection): Int? {
        val (row, col) = cell(item, count)
        val others = (-tabCount until count).filter { it != item }
        fun rowOf(i: Int) = cell(i, count).first
        fun colOf(i: Int) = cell(i, count).second
        val nearest = compareBy<Int>({ abs(rowOf(it) - row) }, { abs(colOf(it) - col) })
        return when (direction) {
            NavDirection.LEFT -> others.filter { rowOf(it) == row && colOf(it) < col }.maxByOrNull(::colOf)
            NavDirection.RIGHT -> others.filter { rowOf(it) == row && colOf(it) > col }.minByOrNull(::colOf)
            NavDirection.UP -> others.filter { rowOf(it) < row }.minWithOrNull(nearest)
            NavDirection.DOWN -> others.filter { rowOf(it) > row }.minWithOrNull(nearest)
        }
    }
}
