package io.github.gdlbo.makerplay.runtime.wolf

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Conversion filters (effect 290 types 21-24). */
class PictureFilterTest {

    @Test
    fun invertTwiceRestoresAndHueRotatesRedToGreen() {
        val pixels = intArrayOf(0xFFFF0000.toInt())
        applyPictureFilters(pixels, 1, 1, listOf(PictureFilter.Invert))
        assertEquals(0xFF00FFFF.toInt(), pixels[0])
        applyPictureFilters(pixels, 1, 1, listOf(PictureFilter.Invert))
        assertEquals(0xFFFF0000.toInt(), pixels[0])
        applyPictureFilters(pixels, 1, 1, listOf(PictureFilter.Hsv(120, 0, 0)))
        assertEquals(0xFF00FF00.toInt(), pixels[0])
        applyPictureFilters(pixels, 1, 1, listOf(PictureFilter.Hsv(0, -255, 0)))
        val r = (pixels[0] ushr 16) and 0xFF
        val g = (pixels[0] ushr 8) and 0xFF
        val b = pixels[0] and 0xFF
        assertEquals(r, g)
        assertEquals(g, b)
    }

    @Test
    fun monotoneAndBlurKeepAlphaShape() {
        val sepia = intArrayOf(0xFFFFFFFF.toInt(), 0x00000000)
        applyPictureFilters(sepia, 2, 1, listOf(PictureFilter.Monotone(65)))
        val r = (sepia[0] ushr 16) and 0xFF
        val b = sepia[0] and 0xFF
        assertTrue("sepia hue is warm", r > b)
        // Transparent pixels are left alone by monotone.
        assertEquals(0, sepia[1])

        val blurred = intArrayOf(0xFFFF0000.toInt(), 0xFF0000FF.toInt())
        applyPictureFilters(blurred, 2, 1, listOf(PictureFilter.Blur(1)))
        assertTrue(((blurred[0] ushr 16) and 0xFF) > 0)
        assertTrue((blurred[0] and 0xFF) > 0)
        assertEquals(0xFF, blurred[0] ushr 24)
    }

    @Test
    fun filtersStackInOrderAndEncodeForTheSceneSpec() {
        val filters = listOf(
            PictureFilter.Hsv(120, 0, 0),
            PictureFilter.Monotone(65),
            PictureFilter.Blur(2),
            PictureFilter.Invert,
        )
        assertEquals("21:120:0:0,22:65,23:2,24", PictureFilter.encodeAll(filters))
        assertEquals("", PictureFilter.encodeAll(emptyList()))
    }
}
