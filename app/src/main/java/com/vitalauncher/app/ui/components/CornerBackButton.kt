package com.vitalauncher.app.ui.components

import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import com.vitalauncher.app.R

internal val CORNER_BACK_BUTTON_SIZE = DpSize(72.dp, 64.dp)

/** The Vita's back button: a dark, see-through bubble tucked into the bottom left corner of the
 * screen. Neutral, so any tint comes from the background. */
@Composable
internal fun CornerBackButton(onClick: () -> Unit, modifier: Modifier = Modifier) {
    Box(
        modifier
            .size(CORNER_BACK_BUTTON_SIZE)
            .clipToBounds()
            .drawBehind {
                // The circle's own center is near the corner, so only part of it is on screen.
                val center = Offset(size.width * 0.28f, size.height * 0.83f)
                val radius = size.width - center.x
                drawCircle(Color(0xFF101010).copy(alpha = 0.74f), radius, center)
                val glossRadius = radius * 0.76f
                val gloss = Offset(center.x, center.y - radius * 0.15f)
                drawCircle(
                    Brush.verticalGradient(
                        listOf(Color.White.copy(alpha = 0.46f), Color.Transparent),
                        startY = gloss.y - glossRadius,
                        endY = gloss.y + glossRadius,
                    ),
                    glossRadius,
                    gloss,
                )
            }
            .clickable(remember { MutableInteractionSource() }, indication = null, onClick = onClick),
    ) {
        Image(
            painterResource(R.drawable.ic_back_arrow),
            contentDescription = "Back",
            modifier = Modifier.offset(14.dp, 22.dp).size(33.dp, 31.dp),
        )
    }
}
