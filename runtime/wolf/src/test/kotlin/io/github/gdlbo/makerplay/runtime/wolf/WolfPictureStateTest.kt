package io.github.gdlbo.makerplay.runtime.wolf

import io.github.gdlbo.makerplay.wolfformat.EventCommand
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Picture slot semantics for opcode 150 overlays. */
class WolfPictureStateTest {

    private fun cmd(type0: Int, slot: Int, file: String? = null, x: Int = 0, y: Int = 0) = EventCommand(
        paramCount = 9,
        commandType = 150,
        params = intArrayOf(type0, slot, 0, 1, 1, 0, 255, x, y),
        branchDepth = 0,
        strings = if (file == null) emptyList() else listOf(file),
        route = null,
    )

    @Test
    fun showStoresSlotAndCountsRevision() {
        val state = WolfPictureState()
        val before = state.version()
        // type nibble 0 = file picture; slot lives in args[1].
        assertTrue(state.apply(cmd(0x0F, 3, "window.png", x = 10, y = 20)))
        assertEquals(listOf(WolfPictureState.Picture(3, "window.png", 10, 20)), state.all())
        assertTrue(state.version() > before)
    }

    @Test
    fun showReplacesSameSlot() {
        val state = WolfPictureState()
        state.apply(cmd(0x0F, 3, "a.png"))
        state.apply(cmd(0x0F, 3, "b.png", x = 5, y = 6))
        assertEquals(listOf(WolfPictureState.Picture(3, "b.png", 5, 6)), state.all())
    }

    @Test
    fun eraseWithoutFileNameRemovesSlot() {
        val state = WolfPictureState()
        state.apply(cmd(0x0F, 3, "a.png"))
        assertTrue(state.apply(cmd(0x02, 3)))
        assertTrue(state.all().isEmpty())
        assertFalse(state.apply(cmd(0x02, 3))) // erasing empty slot is a no-op
    }

    @Test
    fun clearResetsEverything() {
        val state = WolfPictureState()
        state.apply(cmd(0x0F, 1, "a.png"))
        state.apply(cmd(0x0F, 2, "b.png"))
        state.clear()
        assertTrue(state.all().isEmpty())
    }

    @Test
    fun clearDropsPathCache() {
        val source = CountingSource("Data/Picture/window.png")
        val state = WolfPictureState()
        assertEquals("Data/Picture/window.png", state.resolvePath(source, "window.png"))
        val readsAfterFirst = source.reads
        assertEquals("Data/Picture/window.png", state.resolvePath(source, "window.png"))
        assertEquals(readsAfterFirst, source.reads)
        state.clear()
        assertEquals("Data/Picture/window.png", state.resolvePath(source, "window.png"))
        assertTrue(source.reads > readsAfterFirst)
    }

    @Test
    fun effectTypeFiveFlickersColour() {
        val state = WolfPictureState()
        assertTrue(state.apply(cmd(0x0F, 3, "window.png")))
        val effect = EventCommand(
            paramCount = 8,
            commandType = 290,
            params = intArrayOf(80, 20, 3, 3, 100, 0, 0),
            branchDepth = 0,
            strings = emptyList(),
            route = null,
        )
        assertTrue(state.applyEffect(effect))
        assertEquals(100, state.all().single().effectColourR)
        assertEquals(255, state.all().single().opacity)
        repeat(20) { state.advanceEffects() }
        assertEquals(0, state.all().single().effectColourR)
    }

    @Test
    fun effectTypeSevenAutoZoomsAndReturns() {
        val state = WolfPictureState()
        assertTrue(state.apply(cmd(0x0F, 3, "window.png")))
        val effect = EventCommand(
            paramCount = 8,
            commandType = 290,
            params = intArrayOf(112, 2, 3, 3, 30, 10, 0),
            branchDepth = 0,
            strings = emptyList(),
            route = null,
        )
        assertTrue(state.applyEffect(effect))
        assertEquals(100, state.all().single().drawZoomX)
        state.advanceEffects()
        state.advanceEffects()
        assertEquals(130, state.all().single().drawZoomX)
        assertEquals(110, state.all().single().drawZoomY)
        state.advanceEffects()
        state.advanceEffects()
        assertEquals(100, state.all().single().drawZoomX)
        assertEquals(100, state.all().single().zoom)
    }

    @Test
    fun shapeAndScreenshotPicturesParse() {
        assertEquals("square-frame", WolfPictureState.parseShape("<SQUARE>FRAME"))
        assertEquals("tri-up-frame", WolfPictureState.parseShape("<TRI-UP><FRAME>"))
        assertEquals("line:3", WolfPictureState.parseShape("<LINE-3>"))
        assertEquals(
            "gradx:255:0:0:0:0:255",
            WolfPictureState.parseShape("<GRADX-900-009>"),
        )
        assertEquals(null, WolfPictureState.parseShape("window.png"))
        val state = WolfPictureState()
        val show = EventCommand(
            paramCount = 18,
            commandType = 150,
            params = intArrayOf(
                0x40, 5, 0, 64, 32, 1, 255, 10, 20, 100, 0,
                0, 0, 0, 0, 100, 0, 0,
            ),
            branchDepth = 0,
            strings = listOf("<CIRCLE>"),
            route = null,
        )
        assertTrue(state.apply(show))
        val picture = state.all().single()
        assertEquals(64, picture.fillWidth)
        assertEquals(32, picture.fillHeight)
        // Colour correction 100,0,0 on a white shape is red.
        assertEquals(0xFFFF0101.toInt(), picture.fillColor)
        val shot = show.copy(strings = listOf("<MAP_SCREENSHOT>"))
        assertTrue(state.apply(shot))
        assertTrue(state.all().single().captureRevision > 0)
    }

    @Test
    fun cutPrefixCropsFilePicture() {
        val state = WolfPictureState()
        assertTrue(state.apply(cmd(0x0F, 3, "<CUT=X10-150-Y40-300>Picture/a.jpg")))
        val picture = state.all().single()
        assertEquals("Picture/a.jpg", picture.fileName)
        assertEquals(10, picture.cutLeft)
        assertEquals(300, picture.cutBottom)
    }

    @Test
    fun effectShiftShakeAndClear() {
        val state = WolfPictureState()
        assertTrue(state.apply(cmd(0x0F, 3, "window.png", x = 10, y = 20)))
        fun effect(type: Int, duration: Int, a: Int, b: Int, c: Int = 0) = EventCommand(
            paramCount = 8,
            commandType = 290,
            params = intArrayOf(type shl 4, duration, 3, 3, a, b, c),
            branchDepth = 0,
            strings = emptyList(),
            route = null,
        )
        assertTrue(state.applyEffect(effect(2, 0, 5, -3)))
        assertEquals(15, state.all().single().drawX)
        assertEquals(10, state.all().single().x)
        assertTrue(state.applyEffect(effect(25, 0, 0, 0)))
        assertEquals(10, state.all().single().drawX)
    }

    @Test
    fun effectTypeNineStepsPatternAcrossFrames() {
        val state = WolfPictureState()
        val show = EventCommand(
            paramCount = 9,
            commandType = 150,
            params = intArrayOf(0x0F, 3, 0, 4, 1, 0, 255, 0, 0),
            branchDepth = 0,
            strings = listOf("window.png"),
            route = null,
        )
        assertTrue(state.apply(show))
        val effect = EventCommand(
            paramCount = 8,
            commandType = 290,
            params = intArrayOf(144, 1, 3, 3, 0, 0, 0),
            branchDepth = 0,
            strings = emptyList(),
            route = null,
        )
        assertTrue(state.applyEffect(effect))
        assertEquals(0, state.all().single().pattern)
        state.advanceEffects()
        assertEquals(1, state.all().single().pattern)
        state.advanceEffects()
        assertEquals(2, state.all().single().pattern)
    }

    @Test
    fun textPicturesEnterThePictureLayer() {
        val state = WolfPictureState()
        // type nibble 2 = text picture.
        assertTrue(state.apply(cmd(0x2F, 5, "Hello")))
        assertEquals(
            listOf(WolfPictureState.Picture(slot = 5, fileName = "Hello", x = 0, y = 0, isText = true)),
            state.all(),
        )
    }

    @Test
    fun resolvePathSkipsUnresolvedEscapes() {
        val state = WolfPictureState()
        assertNull(state.resolvePath(DummySource, "\\f[\\cself[18]]\\space[0]"))
    }

    private object DummySource : io.github.gdlbo.makerplay.wolfformat.GameDataSource {
        override fun read(path: String): ByteArray = throw java.io.FileNotFoundException(path)
        override fun list(path: String) = emptyList<String>()
        override fun close() = Unit
    }

    private class CountingSource(private val hit: String) : io.github.gdlbo.makerplay.wolfformat.GameDataSource {
        var reads: Int = 0
        override fun read(path: String): ByteArray {
            reads++
            if (path == hit) return byteArrayOf(1)
            throw java.io.FileNotFoundException(path)
        }
        override fun list(path: String) = emptyList<String>()
        override fun close() = Unit
    }

    @Test
    fun effectTypeIsAFullByteAboveTheTarget() {
        val state = WolfPictureState()
        assertTrue(state.apply(cmd(0x0F, 3, "window.png")))
        fun effect(type: Int, a: Int, b: Int) = EventCommand(
            paramCount = 7,
            commandType = 290,
            params = intArrayOf(type shl 4, 0, 3, 3, a, b, 0),
            branchDepth = 0,
            strings = emptyList(),
            route = null,
        )
        // Type 18 (video speed) must not decode as type 2 (draw shift).
        state.applyEffect(effect(18, 150, 40))
        var picture = state.all().single()
        assertEquals(0, picture.shiftX)
        assertEquals(0, picture.shiftY)
        // Type 11 shifts relative to the current shift.
        state.applyEffect(effect(2, 10, 5))
        state.applyEffect(effect(11, 3, -2))
        picture = state.all().single()
        assertEquals(13, picture.shiftX)
        assertEquals(3, picture.shiftY)
        // Type 25 resets effects.
        state.applyEffect(effect(25, 0, 0))
        picture = state.all().single()
        assertEquals(0, picture.shiftX)
        assertEquals(0, picture.shiftY)
    }
}
