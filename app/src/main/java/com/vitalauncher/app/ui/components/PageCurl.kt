package com.vitalauncher.app.ui.components

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Matrix
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.graphics.drawscope.withTransform

/**
 * Draws a page covered by [front] (at the given opacity) whose top-right corner has been pulled to [tip] (relative to
 * that corner, in pixels). Folding paper puts the crease on the perpendicular bisector between the
 * corner's old and new positions, so the flap is simply the cut-off part mirrored in that line.
 */
internal fun DrawScope.drawPeeledPage(back: Color, tip: Offset, front: DrawScope.(alpha: Float) -> Unit) {
    val pulled = tip.getDistance()
    if (pulled < 1f) {
        front(1f)
        return
    }
    val corner = Offset(size.width, 0f)
    val normal = tip / pulled
    val crease = corner + tip / 2f
    val reach = (size.width + size.height) * 4f

    clipPath(halfPlane(crease, normal, reach)) { front(1f) }

    val along = 2f * (crease.x * normal.x + crease.y * normal.y)
    val mirror = Matrix().apply {
        this[0, 0] = 1f - 2f * normal.x * normal.x
        this[0, 1] = -2f * normal.x * normal.y
        this[1, 0] = -2f * normal.x * normal.y
        this[1, 1] = 1f - 2f * normal.y * normal.y
        this[3, 0] = along * normal.x
        this[3, 1] = along * normal.y
    }
    withTransform({
        transform(mirror)
        clipRect(0f, 0f, size.width, size.height)
        clipPath(halfPlane(crease, normal * -1f, reach))
    }) {
        drawRect(back)
        front(0.75f)
        // Shading across the flap makes it read as a rolled sheet: dark where it turns over,
        // a sheen just past the crease, and shadow towards the loose corner.
        drawRect(
            Brush.linearGradient(
                0f to Color.Black.copy(alpha = 0.22f),
                0.08f to Color.White.copy(alpha = 0.10f),
                0.28f to Color.White.copy(alpha = 0.30f),
                0.60f to Color.White.copy(alpha = 0.06f),
                1f to Color.Black.copy(alpha = 0.30f),
                start = crease,
                end = corner,
            ),
        )
    }
}

/** A quad big enough to cover everything on the [normal] side of the line through [point]. */
private fun halfPlane(point: Offset, normal: Offset, reach: Float): Path {
    val side = Offset(-normal.y, normal.x) * reach
    val out = normal * reach
    return Path().apply {
        (point - side).let { moveTo(it.x, it.y) }
        (point + side).let { lineTo(it.x, it.y) }
        (point + side + out).let { lineTo(it.x, it.y) }
        (point - side + out).let { lineTo(it.x, it.y) }
        close()
    }
}
