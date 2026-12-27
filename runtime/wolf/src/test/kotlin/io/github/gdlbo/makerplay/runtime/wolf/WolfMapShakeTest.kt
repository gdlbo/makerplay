package io.github.gdlbo.makerplay.runtime.wolf

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WolfMapShakeTest {

    @Test
    fun packedFormAdvancesOnlySelectedAxisThenSettles() {
        val shake = WolfMapShake()
        // Mode 0 selects the second axis; power 1<<2, speed 1<<3.
        assertTrue(shake.configure(0x32, 5))
        shake.tick(60)
        // Tile 2048 makes pixels equal the raw offset: (4*8*64)/60/10.
        assertEquals(0 to 3, shake.pixels(2048))
        repeat(1000) { shake.tick(60) }
        assertEquals(0 to 0, shake.pixels(40))
    }

    @Test
    fun modeOneShakesFirstAxisAndStopSettlesBoth() {
        val shake = WolfMapShake()
        assertTrue(shake.configure(0x144, 100000))
        repeat(20) { shake.tick(60) }
        assertTrue(shake.pixels(40).first != 0)
        assertEquals(0, shake.pixels(40).second)
        assertTrue(shake.configure(0x200, 0))
        repeat(1000) { shake.tick(60) }
        assertEquals(0 to 0, shake.pixels(40))
        assertFalse(shake.configure(0x300, 10))
    }

    @Test
    fun amplitudeFormPeaksNearThePixelAmplitudeOnBothAxes() {
        val shake = WolfMapShake()
        shake.configureAmplitude(8, 0, 100000, 32)
        var peak = 0
        repeat(200) {
            shake.tick(60)
            peak = maxOf(peak, kotlin.math.abs(shake.pixels(32).first))
            assertEquals(0, shake.pixels(32).second)
        }
        assertTrue("peak $peak", peak in 7..9)
        shake.configureAmplitude(0, 0, 10, 32)
        assertEquals(0 to 0, shake.pixels(32))
    }
}
