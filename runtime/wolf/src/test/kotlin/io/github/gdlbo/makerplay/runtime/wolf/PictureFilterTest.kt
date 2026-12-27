package io.github.gdlbo.makerplay.runtime.wolf

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Conversion filters (effect 290 types 21-24 and 26). */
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
    fun levelMapsTheInputRangeOntoTheOutputRange() {
        // 100..155 in, 0..255 out: the ends land on the output ends,
        // the middle stretches, alpha is kept.
        val pixels = intArrayOf(
            (255 shl 24) or (100 shl 16) or (155 shl 8) or 128,
            (128 shl 24) or (0 shl 16) or (255 shl 8) or 127,
        )
        applyPictureFilters(
            pixels, 2, 1,
            listOf(PictureFilter.level(100, 155, 0, 255)),
        )
        assertEquals((255 shl 24) or (0 shl 16) or (255 shl 8) or 130, pixels[0])
        assertEquals((128 shl 24) or (0 shl 16) or (255 shl 8) or 125, pixels[1])
        // A degenerate input range steps at beforeMin, and parameters
        // clamp to channel levels.
        val stepped = intArrayOf((255 shl 24) or (99 shl 16) or (100 shl 8) or 101)
        applyPictureFilters(
            stepped, 1, 1,
            listOf(PictureFilter.level(100, 100, -5, 300)),
        )
        assertEquals((255 shl 24) or (0 shl 16) or (255 shl 8) or 255, stepped[0])
        // Identity range leaves the picture alone.
        val identity = intArrayOf((200 shl 24) or (12 shl 16) or (34 shl 8) or 56)
        applyPictureFilters(
            identity, 1, 1,
            listOf(PictureFilter.level(0, 255, 0, 255)),
        )
        assertEquals((200 shl 24) or (12 shl 16) or (34 shl 8) or 56, identity[0])
    }

    @Test
    fun filtersStackInOrderAndEncodeForTheSceneSpec() {
        val filters = listOf(
            PictureFilter.Hsv(120, 0, 0),
            PictureFilter.Monotone(65),
            PictureFilter.Blur(2),
            PictureFilter.Invert,
            PictureFilter.Level(100, 155, 0, 255),
        )
        assertEquals(
            "21:120:0:0,22:65,23:2,24,26:100:155:0:255",
            PictureFilter.encodeAll(filters),
        )
        assertEquals("", PictureFilter.encodeAll(emptyList()))
        assertEquals(filters, PictureFilter.decodeAll(PictureFilter.encodeAll(filters)))
        assertEquals(emptyList<PictureFilter>(), PictureFilter.decodeAll(""))
    }
}
