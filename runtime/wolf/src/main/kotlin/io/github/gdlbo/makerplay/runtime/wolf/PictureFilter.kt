package io.github.gdlbo.makerplay.runtime.wolf

import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Irreversible picture conversion (effect 290 types 21-24): applied to
 * the sheet itself, stacks in application order, and lasts until the
 * picture is erased or the conversion reset (type 27) runs. Mirrors the
 * Rust `picture_effect::PictureFilter`.
 */
sealed interface PictureFilter {
    /** Hue shift degrees, saturation delta -255.., brightness delta. */
    data class Hsv(val hue: Int, val saturation: Int, val brightness: Int) : PictureFilter

    /** Monotone at the given hue (about 65 reads as sepia). */
    data class Monotone(val hue: Int) : PictureFilter

    /** Box blur radius 1..=16. */
    data class Blur(val radius: Int) : PictureFilter

    data object Invert : PictureFilter

    /** Scene-spec encoding, e.g. `21:120:0:0,24`. */
    fun encode(): String = when (this) {
        is Hsv -> "21:$hue:$saturation:$brightness"
        is Monotone -> "22:$hue"
        is Blur -> "23:$radius"
        Invert -> "24"
    }

    companion object {
        fun encodeAll(filters: List<PictureFilter>): String =
            filters.joinToString(",") { it.encode() }
    }
}

/** Applies [filters] in order to ARGB [pixels] of a [width]x[height] sheet. */
fun applyPictureFilters(
    pixels: IntArray,
    width: Int,
    height: Int,
    filters: List<PictureFilter>,
) {
    for (filter in filters) applyPictureFilter(pixels, width, height, filter)
}

private fun applyPictureFilter(
    pixels: IntArray,
    width: Int,
    height: Int,
    filter: PictureFilter,
) {
    when (filter) {
        PictureFilter.Invert -> {
            for (i in pixels.indices) {
                val px = pixels[i]
                pixels[i] = (px and 0xFF000000.toInt()) or
                    ((255 - ((px ushr 16) and 0xFF)) shl 16) or
                    ((255 - ((px ushr 8) and 0xFF)) shl 8) or
                    (255 - (px and 0xFF))
            }
        }
        is PictureFilter.Hsv -> {
            for (i in pixels.indices) {
                val px = pixels[i]
                if ((px ushr 24) == 0) continue
                val (h, s, v) = rgbToHsv(
                    ((px ushr 16) and 0xFF) / 255f,
                    ((px ushr 8) and 0xFF) / 255f,
                    (px and 0xFF) / 255f,
                )
                val (r, g, b) = hsvToRgb(
                    (h + filter.hue).mod(360f),
                    (s + filter.saturation / 255f).coerceIn(0f, 1f),
                    (v + filter.brightness / 255f).coerceIn(0f, 1f),
                )
                pixels[i] = (px and 0xFF000000.toInt()) or
                    ((r * 255f).roundToInt().coerceIn(0, 255) shl 16) or
                    ((g * 255f).roundToInt().coerceIn(0, 255) shl 8) or
                    (b * 255f).roundToInt().coerceIn(0, 255)
            }
        }
        is PictureFilter.Monotone -> {
            for (i in pixels.indices) {
                val px = pixels[i]
                if ((px ushr 24) == 0) continue
                val lum = (0.299f * ((px ushr 16) and 0xFF) +
                    0.587f * ((px ushr 8) and 0xFF) +
                    0.114f * (px and 0xFF)) / 255f
                val (r, g, b) = hsvToRgb(filter.hue.toFloat().mod(360f), 0.65f, lum)
                pixels[i] = (px and 0xFF000000.toInt()) or
                    ((r * 255f).roundToInt().coerceIn(0, 255) shl 16) or
                    ((g * 255f).roundToInt().coerceIn(0, 255) shl 8) or
                    (b * 255f).roundToInt().coerceIn(0, 255)
            }
        }
        is PictureFilter.Blur -> {
            val radius = filter.radius.coerceIn(1, 16)
            if (width <= 0 || height <= 0) return
            val src = pixels.copyOf()
            // Premultiplied box blur so transparent edges do not bleed
            // black into the picture.
            for (y in 0 until height) {
                for (x in 0 until width) {
                    var sumR = 0L
                    var sumG = 0L
                    var sumB = 0L
                    var sumA = 0L
                    var count = 0L
                    for (dy in -radius..radius) {
                        val sy = (y + dy).coerceIn(0, height - 1)
                        for (dx in -radius..radius) {
                            val sx = (x + dx).coerceIn(0, width - 1)
                            val px = src[sy * width + sx]
                            val a = (px ushr 24).toLong()
                            sumR += ((px ushr 16) and 0xFF) * a
                            sumG += ((px ushr 8) and 0xFF) * a
                            sumB += (px and 0xFF) * a
                            sumA += a
                            count++
                        }
                    }
                    val di = y * width + x
                    val alpha = (sumA / count).toInt()
                    pixels[di] = if (sumA > 0) {
                        (alpha shl 24) or
                            ((sumR / sumA).toInt() shl 16) or
                            ((sumG / sumA).toInt() shl 8) or
                            (sumB / sumA).toInt()
                    } else {
                        alpha shl 24
                    }
                }
            }
        }
    }
}

private fun rgbToHsv(r: Float, g: Float, b: Float): Triple<Float, Float, Float> {
    val max = maxOf(r, g, b)
    val min = minOf(r, g, b)
    val d = max - min
    val h = when {
        d == 0f -> 0f
        max == r -> 60f * (((g - b) / d) % 6f)
        max == g -> 60f * ((b - r) / d + 2f)
        else -> 60f * ((r - g) / d + 4f)
    }
    val s = if (max == 0f) 0f else d / max
    return Triple(h.mod(360f), s, max)
}

private fun hsvToRgb(h: Float, s: Float, v: Float): Triple<Float, Float, Float> {
    val c = v * s
    val x = c * (1f - abs((h / 60f) % 2f - 1f))
    val m = v - c
    val (r, g, b) = when ((h / 60f).toInt()) {
        0 -> Triple(c, x, 0f)
        1 -> Triple(x, c, 0f)
        2 -> Triple(0f, c, x)
        3 -> Triple(0f, x, c)
        4 -> Triple(x, 0f, c)
        else -> Triple(c, 0f, x)
    }
    return Triple(r + m, g + m, b + m)
}
