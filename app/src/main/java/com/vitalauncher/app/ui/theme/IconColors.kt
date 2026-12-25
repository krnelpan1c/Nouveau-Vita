package com.vitalauncher.app.ui.theme

import android.graphics.Bitmap
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asAndroidBitmap

/** Shades of the single colour a LiveArea card is painted in. */
data class CardColors(val light: Color, val base: Color, val dark: Color)

private const val SAMPLE_PX = 32
private const val HUE_BUCKETS = 18

/** Picks the most prominent hue in [icon], falling back to its overall brightness when it's
 * essentially black, white, or grey. */
fun cardColorsFor(icon: ImageBitmap): CardColors {
    val small = Bitmap.createScaledBitmap(icon.asAndroidBitmap(), SAMPLE_PX, SAMPLE_PX, true)
    val pixels = IntArray(SAMPLE_PX * SAMPLE_PX)
    small.getPixels(pixels, 0, SAMPLE_PX, 0, 0, SAMPLE_PX, SAMPLE_PX)

    // Per hue bucket: total weight, then weighted red, green and blue.
    val buckets = Array(HUE_BUCKETS) { FloatArray(4) }
    val hsv = FloatArray(3)
    var opaque = 0
    var brightness = 0f
    for (pixel in pixels) {
        if (pixel ushr 24 < 128) continue
        android.graphics.Color.colorToHSV(pixel, hsv)
        opaque++
        brightness += hsv[2]
        val weight = hsv[1] * hsv[2]
        if (weight < 0.12f) continue
        val bucket = buckets[(hsv[0] / 360f * HUE_BUCKETS).toInt().coerceIn(0, HUE_BUCKETS - 1)]
        bucket[0] += weight
        bucket[1] += weight * (pixel shr 16 and 0xFF)
        bucket[2] += weight * (pixel shr 8 and 0xFF)
        bucket[3] += weight * (pixel and 0xFF)
    }

    val best = buckets.maxBy { it[0] }
    if (opaque > 0 && best[0] / opaque > 0.04f) {
        android.graphics.Color.RGBToHSV(
            (best[1] / best[0]).toInt(), (best[2] / best[0]).toInt(), (best[3] / best[0]).toInt(), hsv,
        )
    } else {
        hsv[0] = 0f
        hsv[1] = 0f
        hsv[2] = if (opaque > 0) brightness / opaque else 0.4f
    }
    // Keep white text readable on the brightest icons, and some gradient visible on the darkest.
    val saturation = hsv[1]
    val value = hsv[2].coerceIn(0.24f, 0.72f)
    fun shade(s: Float, v: Float) = Color(
        android.graphics.Color.HSVToColor(floatArrayOf(hsv[0], s.coerceIn(0f, 1f), v.coerceIn(0f, 1f))),
    )
    return CardColors(
        light = shade(saturation * 0.85f, value * 1.2f),
        base = shade(saturation, value),
        dark = shade(saturation * 1.1f, value * 0.32f),
    )
}
