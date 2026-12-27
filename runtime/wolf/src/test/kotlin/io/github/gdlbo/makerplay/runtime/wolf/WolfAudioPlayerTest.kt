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
    fun `exact decodable file wins over siblings`() {
        val ranked = WolfAudioFiles.rank(
            listOf("theme.mp3", "Theme.OGG", "theme.wav", "other.ogg"),
            "theme.ogg",
        )
        assertEquals(listOf("Theme.OGG", "theme.mp3", "theme.wav"), ranked)
    }

    @Test
    fun `wma loses to decodable siblings but stays as last resort`() {
        val ranked = WolfAudioFiles.rank(
            listOf("theme.wma", "theme.mp3", "theme.opus"),
            "theme.wma",
        )
        assertEquals(listOf("theme.opus", "theme.mp3", "theme.wma"), ranked)
        assertEquals(
            listOf("theme.wma"),
            WolfAudioFiles.rank(listOf("theme.wma"), "theme.wma"),
        )
    }

    @Test
    fun `missing named file falls back by format rank`() {
        val ranked = WolfAudioFiles.rank(
            listOf("hit.wav", "hit.flac", "hit.aiff"),
            "hit.ogg",
        )
        assertEquals(listOf("hit.wav", "hit.flac", "hit.aiff"), ranked)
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
