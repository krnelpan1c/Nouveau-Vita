package com.vitalauncher.app.ui.components

import android.view.KeyEvent
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.layout.onPlaced
import androidx.compose.ui.layout.positionInParent
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.unit.dp
import com.vitalauncher.app.ui.theme.VitaColors

// Menus keep real keyboard focus for the next key press, including in touch mode.
internal val LocalShowMenuFocus = compositionLocalOf { false }

internal fun KeyEvent.isNavigationPress(): Boolean = action == KeyEvent.ACTION_DOWN && when (keyCode) {
    KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN,
    KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT, KeyEvent.KEYCODE_DPAD_CENTER,
    KeyEvent.KEYCODE_BUTTON_A, KeyEvent.KEYCODE_BUTTON_B, KeyEvent.KEYCODE_BUTTON_X, KeyEvent.KEYCODE_BUTTON_Y,
    KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER, KeyEvent.KEYCODE_SPACE,
    KeyEvent.KEYCODE_TAB, KeyEvent.KEYCODE_ESCAPE -> true
    else -> false
}

/** Keep directional navigation inside the current menu, including during page transitions. */
internal class MenuFocus(count: Int, initialIndex: Int = 0) {
    private data class RowBounds(val top: Float, val height: Float)

    private val rows = List(count) { FocusRequester() }
    private val bounds = List(count) { mutableStateOf<RowBounds?>(null) }
    private var selected by mutableIntStateOf(initialIndex.coerceIn(rows.indices))

    fun select(index: Int = selected) = rows[index].requestFocus()

    /** Measure direct children in the column's coordinates so scrolling moves the cursor with them. */
    fun measureRow(index: Int) = Modifier.onPlaced {
        bounds[index].value = RowBounds(it.positionInParent().y, it.size.height.toFloat())
    }

    /** One moving highlight per menu. Read the spring values only when drawing. */
    @Composable
    fun cursor(): Modifier {
        if (!LocalShowMenuFocus.current || !LocalWindowInfo.current.isWindowFocused) return Modifier
        val target = bounds[selected].value ?: return Modifier
        val top = animateFloatAsState(target.top, CURSOR_SPRING, label = "menuCursorY")
        val height = animateFloatAsState(target.height, CURSOR_SPRING, label = "menuCursorHeight")
        return Modifier.drawBehind {
            val stroke = 2.dp.toPx()
            val origin = Offset(stroke / 2f, top.value + stroke / 2f)
            val extent = Size(size.width - stroke, height.value - stroke)
            val radius = CornerRadius(8.dp.toPx() - stroke / 2f)
            val color = VitaColors.GrabbedRing
            drawRoundRect(color.copy(alpha = 0.17f), origin, extent, radius)
            drawRoundRect(color, origin, extent, radius, style = Stroke(stroke))
        }
    }

    /** Place before the row's clickable or focusable modifier. */
    fun item(
        index: Int,
        onAdjust: ((Int) -> Unit)? = null,
        onClick: () -> Unit = {},
    ): Modifier {
        return Modifier
            .focusRequester(rows[index])
            .focusProperties { canFocus = true }
            .onFocusChanged { if (it.hasFocus) selected = index }
            .onPreviewKeyEvent {
                val event = it.nativeKeyEvent
                val down = event.action == KeyEvent.ACTION_DOWN
                when (event.keyCode) {
                    KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.KEYCODE_TAB -> {
                        val previous = event.keyCode == KeyEvent.KEYCODE_DPAD_UP ||
                            (event.keyCode == KeyEvent.KEYCODE_TAB && event.isShiftPressed)
                        if (down) rows.getOrNull(index + if (previous) -1 else 1)?.requestFocus()
                    }
                    KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT -> {
                        if (down) onAdjust?.invoke(if (event.keyCode == KeyEvent.KEYCODE_DPAD_LEFT) -1 else 1)
                    }
                    KeyEvent.KEYCODE_BUTTON_A, KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER,
                    KeyEvent.KEYCODE_NUMPAD_ENTER, KeyEvent.KEYCODE_SPACE -> {
                        if (down && event.repeatCount == 0) onClick()
                    }
                    else -> return@onPreviewKeyEvent false
                }
                true
            }
    }
}

@Composable
internal fun rememberMenuFocus(count: Int, active: Boolean = true, initialIndex: Int = 0): MenuFocus {
    val focus = remember(count) { MenuFocus(count, initialIndex) }
    // Both pages can be composed at once while AnimatedContent slides between them.
    val windowFocused = LocalWindowInfo.current.isWindowFocused
    LaunchedEffect(focus, active, windowFocused) {
        if (active && windowFocused) focus.select()
    }
    return focus
}
