package io.github.gdlbo.makerplay.runtime.wolf

import org.junit.Assert.assertEquals
import org.junit.Test

class WolfAudioPlayerTest {

    @Test
    fun `volume is clamped to the MediaPlayer range`() {
        assertEquals(0f, WolfAudioMath.clampVolume(-0.5f), 0f)
        assertEquals(0.5f, WolfAudioMath.clampVolume(0.5f), 0f)
        assertEquals(1f, WolfAudioMath.clampVolume(2f), 0f)
        assertEquals(0f, WolfAudioMath.clampVolume(Float.NaN), 0f)
    }

    @Test
    fun `pitch is clamped and invalid pitch is native`() {
        assertEquals(1f, WolfAudioMath.clampPitch(0f), 0f)
        assertEquals(1f, WolfAudioMath.clampPitch(Float.NaN), 0f)
        assertEquals(0.25f, WolfAudioMath.clampPitch(0.01f), 0f)
        assertEquals(2f, WolfAudioMath.clampPitch(2f), 0f)
        assertEquals(4f, WolfAudioMath.clampPitch(10f), 0f)
    }

    @Test
    fun `fade interpolates linearly and clamps at both ends`() {
        assertEquals(0f, WolfAudioMath.fadeVolume(0f, 1f, 0L, 1000L), 0f)
        assertEquals(0.5f, WolfAudioMath.fadeVolume(0f, 1f, 500L, 1000L), 0.001f)
        assertEquals(1f, WolfAudioMath.fadeVolume(0f, 1f, 5000L, 1000L), 0f)
        assertEquals(0.25f, WolfAudioMath.fadeVolume(1f, 0f, 750L, 1000L), 0.001f)
        assertEquals(0.8f, WolfAudioMath.fadeVolume(0f, 0.8f, 0L, 0L), 0f)
    }
}
