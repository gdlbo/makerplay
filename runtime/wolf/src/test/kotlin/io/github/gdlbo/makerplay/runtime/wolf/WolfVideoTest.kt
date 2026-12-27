package io.github.gdlbo.makerplay.runtime.wolf

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Video picture detection, loop naming, controls and overlay geometry. */
class WolfVideoTest {

    @Test
    fun officialVideoExtensionsAreRecognised() {
        // The four formats WOLF itself accepts since editor 2.26.
        for (name in listOf("op.mp4", "op.ogv", "op.avi", "op.mpg")) {
            assertTrue(name, WolfVideo.isVideoFile(name))
            assertTrue(name, WolfVideo.isVideoFile("Picture/$name"))
            assertTrue(name, WolfVideo.isVideoFile("Picture\\${name.uppercase()}"))
        }
        // Attempted extras Android can decode.
        assertTrue(WolfVideo.isVideoFile("op.webm"))
        assertTrue(WolfVideo.isVideoFile("op.mpeg"))
    }

    @Test
    fun nonVideoNamesAreNotVideo() {
        for (name in listOf("op.png", "op.jpg", "op.ogg", "op", "mp4", "op.mp4.png", "")) {
            assertFalse(name, WolfVideo.isVideoFile(name))
        }
    }

    @Test
    fun fallbackNamesSwapExtensionKeepingFolderAndLoopSuffix() {
        assertEquals(
            listOf(
                "Picture/op_loop.mp4",
                "Picture/op_loop.webm",
                "Picture/op_loop.mpeg",
                "Picture/op_loop.mpg",
                "Picture/op_loop.avi",
            ),
            WolfVideo.fallbackNames("Picture/op_loop.ogv"),
        )
        // OGV ranks with the decodable formats now that the runtime
        // decodes Theora itself.
        assertEquals(
            listOf("op.webm", "op.ogv", "op.mpeg", "op.mpg", "op.avi"),
            WolfVideo.fallbackNames("op.mp4"),
        )
    }

    @Test
    fun aviAndMpgPreferDecodableFallbackButOgvPlaysAsNamed() {
        assertFalse("Theora decodes in the runtime", WolfVideo.prefersFallback("op.ogv"))
        assertTrue(WolfVideo.prefersFallback("Picture\\OP.AVI"))
        assertTrue(WolfVideo.prefersFallback("op.mpg"))
        assertFalse(WolfVideo.prefersFallback("op.mp4"))
        assertFalse(WolfVideo.prefersFallback("op.webm"))
    }

    @Test
    fun ogvContainerRoutesToTheoraDecoder() {
        val oggHead = byteArrayOf('O'.code.toByte(), 'g'.code.toByte(),
            'g'.code.toByte(), 'S'.code.toByte(), 0)
        val mp4Head = byteArrayOf(0, 0, 0, 24, 'f'.code.toByte())
        assertTrue(WolfVideo.isOgv("Picture/op.ogv"))
        assertTrue(WolfVideo.isOgv("Picture\\OP.OGV"))
        assertFalse(WolfVideo.isOgv("op.mp4"))
        assertTrue(WolfVideo.routesToTheora("op.ogv", oggHead))
        // A renamed MP4 keeps the content-sniffing MediaPlayer path.
        assertFalse(WolfVideo.routesToTheora("op.ogv", mp4Head))
        assertFalse(WolfVideo.routesToTheora("op.ogv", ByteArray(0)))
        assertFalse(WolfVideo.routesToTheora("op.mp4", oggHead))
    }

    @Test
    fun theoraClockAnchorsPositionToSpeed() {
        assertEquals(2000L, WolfVideo.mediaPositionMs(1000L, 5000L, 6000L, 1f))
        assertEquals(3000L, WolfVideo.mediaPositionMs(1000L, 5000L, 6000L, 2f))
        assertEquals(1500L, WolfVideo.mediaPositionMs(1000L, 5000L, 6000L, 0.5f))
        assertEquals("speed 0 holds position",
            1000L, WolfVideo.mediaPositionMs(1000L, 5000L, 9000L, null))
        assertEquals("wall clock never runs backwards",
            1000L, WolfVideo.mediaPositionMs(1000L, 5000L, 4000L, 1f))
    }

    @Test
    fun loopSuffixInFileNameLoops() {
        assertTrue(WolfVideo.isLooping("bg_loop.mp4"))
        assertTrue(WolfVideo.isLooping("Picture/bg_LOOP.ogv"))
        assertTrue(WolfVideo.isLooping("Picture\\bg_Loop.avi"))
        assertFalse(WolfVideo.isLooping("bg.mp4"))
        assertFalse(WolfVideo.isLooping("loop/bg.mp4"))
        assertFalse(WolfVideo.isLooping("bg_loop"))
    }

    @Test
    fun speedPercentMapsToPlayerRate() {
        assertNull("0 percent pauses in place", WolfVideo.speedFactor(0))
        assertNull(WolfVideo.speedFactor(-50))
        assertEquals(1f, WolfVideo.speedFactor(100)!!, 0.001f)
        assertEquals(0.5f, WolfVideo.speedFactor(50)!!, 0.001f)
        assertEquals(2f, WolfVideo.speedFactor(200)!!, 0.001f)
        assertEquals("extreme rates clamp", 4f, WolfVideo.speedFactor(10_000)!!, 0.001f)
        assertEquals(0.1f, WolfVideo.speedFactor(1)!!, 0.001f)
    }

    @Test
    fun volumePercentClamps() {
        assertEquals(0f, WolfVideo.volumeFactor(0), 0.001f)
        assertEquals(0.5f, WolfVideo.volumeFactor(50), 0.001f)
        assertEquals(1f, WolfVideo.volumeFactor(100), 0.001f)
        assertEquals(1f, WolfVideo.volumeFactor(250), 0.001f)
        assertEquals(0f, WolfVideo.volumeFactor(-10), 0.001f)
    }

    @Test
    fun anchorFactorsCoverAllSevenAnchors() {
        assertEquals(0f to 0f, WolfVideo.anchorFactors(0))
        assertEquals(0.5f to 0.5f, WolfVideo.anchorFactors(1))
        assertEquals(0f to 1f, WolfVideo.anchorFactors(2))
        assertEquals(1f to 0f, WolfVideo.anchorFactors(3))
        assertEquals(1f to 1f, WolfVideo.anchorFactors(4))
        assertEquals(0.5f to 0f, WolfVideo.anchorFactors(5))
        assertEquals(0.5f to 1f, WolfVideo.anchorFactors(6))
        assertEquals("unknown anchor falls back", 0f to 0f, WolfVideo.anchorFactors(9))
    }

    @Test
    fun fullscreenVideoFillsLetterboxedScreen() {
        // 1280x720 container, 640x480 game: scale 1.5, side bars of 160.
        val placement = WolfVideoGeometry.place(
            containerWidth = 1280,
            containerHeight = 720,
            virtualWidth = 640,
            virtualHeight = 480,
            nativeWidth = 640,
            nativeHeight = 480,
            x = 0,
            y = 0,
            zoom = 100,
            anchor = 0,
        )
        assertEquals(160f, placement.left, 0.01f)
        assertEquals(0f, placement.top, 0.01f)
        assertEquals(960f, placement.width, 0.01f)
        assertEquals(720f, placement.height, 0.01f)
    }

    @Test
    fun unknownNativeSizeFallsBackToVirtualScreen() {
        val placement = WolfVideoGeometry.place(
            containerWidth = 640,
            containerHeight = 480,
            virtualWidth = 640,
            virtualHeight = 480,
            nativeWidth = 0,
            nativeHeight = 0,
            x = 0,
            y = 0,
            zoom = 100,
            anchor = 0,
        )
        assertEquals(640f, placement.width, 0.01f)
        assertEquals(480f, placement.height, 0.01f)
    }

    @Test
    fun centredZoomedVideoPinsCentreToXY() {
        val placement = WolfVideoGeometry.place(
            containerWidth = 640,
            containerHeight = 480,
            virtualWidth = 640,
            virtualHeight = 480,
            nativeWidth = 320,
            nativeHeight = 240,
            x = 320,
            y = 240,
            zoom = 200,
            anchor = 1,
        )
        assertEquals(640f, placement.width, 0.01f)
        assertEquals(480f, placement.height, 0.01f)
        assertEquals(0f, placement.left, 0.01f)
        assertEquals(0f, placement.top, 0.01f)
    }

    @Test
    fun bottomAnchorsPinBottomEdgeToY() {
        for (anchor in listOf(2, 4, 6)) {
            val placement = WolfVideoGeometry.place(
                containerWidth = 640,
                containerHeight = 480,
                virtualWidth = 640,
                virtualHeight = 480,
                nativeWidth = 320,
                nativeHeight = 240,
                x = 0,
                y = 480,
                zoom = 100,
                anchor = anchor,
            )
            assertEquals("anchor $anchor", 240f, placement.top, 0.01f)
        }
    }
}
