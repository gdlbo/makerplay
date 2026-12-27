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
        // The real erase form is three params: process, slot, duration.
        assertTrue(state.apply(rawCmd(intArrayOf(2, 3, 0))))
        assertTrue(state.all().isEmpty())
        assertFalse(state.apply(rawCmd(intArrayOf(2, 3, 0)))) // erasing empty slot is a no-op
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
        // Menu scripts re-send the cursor flicker on every redraw;
        // re-issuing the same effect must not restart its phase at
        // the peak and wash the cursor solid white.
        state.applyEffect(effect)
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
    fun easyWindowKeepsBoxDivisionAndDisplayTypeAcrossMove() {
        val state = WolfPictureState()
        // The basic system's 19500 message frame: pixel box in the
        // division operands, centre anchor.
        val show = EventCommand(
            paramCount = 12,
            commandType = 150,
            params = intArrayOf(4160, 19500, 5, 1010, 210, 1, 255, 640, 600, 100, 0),
            branchDepth = 0,
            strings = listOf("Picture/window.png"),
            route = null,
        )
        assertTrue(state.apply(show))
        var picture = state.all().single()
        assertEquals(4, picture.displayType)
        assertEquals(1010, picture.fillWidth)
        assertEquals(210, picture.fillHeight)
        // The box is not a sheet division.
        assertEquals(1, picture.divisionWidth)
        assertEquals(1, picture.divisionHeight)
        // A move's low byte is the process, not a display type.
        val move = EventCommand(
            paramCount = 12,
            commandType = 150,
            params = intArrayOf(1, 19500, 5, 0, 0, 1, 255, 640, 500, 100, 0),
            branchDepth = 0,
            strings = emptyList(),
            route = null,
        )
        assertTrue(state.apply(move))
        // The move carries a 5-frame duration, so it tweens there.
        repeat(5) { state.advanceEffects() }
        picture = state.all().single()
        assertEquals(500, picture.y)
        assertEquals(4, picture.displayType)
        assertEquals(1010, picture.fillWidth)
        assertEquals(210, picture.fillHeight)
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
    fun conversionFiltersStackAndReset() {
        val state = WolfPictureState()
        assertTrue(state.apply(cmd(0x0F, 3, "window.png")))
        fun effect(
            type: Int, a: Int, b: Int = 0, c: Int = 0, duration: Int = 0,
        ) = EventCommand(
            paramCount = 8,
            commandType = 290,
            params = intArrayOf(type shl 4, duration, 3, 3, a, b, c),
            branchDepth = 0,
            strings = emptyList(),
            route = null,
        )
        assertTrue(state.applyEffect(effect(21, 120, 0, 0)))
        assertTrue(state.applyEffect(effect(24, 0)))
        // Level correction (26) carries its fourth value, afterMax,
        // in the duration slot.
        assertTrue(state.applyEffect(effect(26, 100, 155, 0, duration = 255)))
        assertEquals(
            listOf(
                PictureFilter.Hsv(120, 0, 0),
                PictureFilter.Invert,
                PictureFilter.Level(100, 155, 0, 255),
            ),
            state.all().single().filters,
        )
        // Resetting effects (25) does not clear conversion filters.
        state.applyEffect(effect(25, 0))
        assertEquals(3, state.all().single().filters.size)
        // The conversion reset (27) does.
        assertTrue(state.applyEffect(effect(27, 0)))
        assertTrue(state.all().single().filters.isEmpty())
        // Re-showing the slot starts unfiltered.
        assertTrue(state.applyEffect(effect(22, 65)))
        assertTrue(state.apply(cmd(0x0F, 3, "other.png")))
        assertTrue(state.all().single().filters.isEmpty())
    }

    @Test
    fun zOrderReordersWithinTheSlotBandOnly() {
        val state = WolfPictureState()
        state.apply(cmd(0x0F, -5, "back.png"))
        state.apply(cmd(0x0F, 10, "a.png"))
        state.apply(cmd(0x0F, 21, "b.png"))
        fun effect(type: Int, slot: Int, a: Int) = EventCommand(
            paramCount = 8,
            commandType = 290,
            params = intArrayOf(type shl 4, 0, slot, slot, a, 0, 0),
            branchDepth = 0,
            strings = emptyList(),
            route = null,
        )
        assertEquals(listOf(-5, 10, 21), state.all().map { it.slot })
        // Raising slot 10 above slot 21 flips their draw order; the
        // negative band stays under the map whatever its z-order.
        assertTrue(state.applyEffect(effect(28, 10, 1)))
        assertTrue(state.applyEffect(effect(28, -5, 99)))
        assertEquals(listOf(-5, 21, 10), state.all().map { it.slot })
        assertEquals(1, state.all().last().zOrder)
        // Resetting effects (25) keeps the z-order; re-showing resets it.
        state.applyEffect(effect(25, 10, 0))
        assertEquals(listOf(-5, 21, 10), state.all().map { it.slot })
        state.apply(cmd(0x0F, 10, "a.png"))
        assertEquals(listOf(-5, 10, 21), state.all().map { it.slot })
    }

    @Test
    fun conversionFiltersSkipTextWindowAndVideoPictures() {
        val state = WolfPictureState()
        state.restoreAll(
            listOf(
                WolfPictureState.Picture(1, "sample.png", 0, 0),
                WolfPictureState.Picture(2, "words", 0, 0, isText = true),
                WolfPictureState.Picture(3, "frame.png", 0, 0, displayType = 4),
                WolfPictureState.Picture(4, "clip.mp4", 0, 0),
            ),
        )
        val invert = EventCommand(
            paramCount = 8,
            commandType = 290,
            params = intArrayOf(24 shl 4, 0, 1, 4, 0, 0, 0),
            branchDepth = 0,
            strings = emptyList(),
            route = null,
        )
        assertTrue(state.applyEffect(invert))
        val bySlot = state.all().associateBy { it.slot }
        assertEquals(listOf(PictureFilter.Invert), bySlot.getValue(1).filters)
        assertTrue(bySlot.getValue(2).filters.isEmpty())
        assertTrue(bySlot.getValue(3).filters.isEmpty())
        assertTrue(bySlot.getValue(4).filters.isEmpty())
    }

    @Test
    fun additiveCorrectionsAdjustZoomAndAngle() {
        val state = WolfPictureState()
        assertTrue(state.apply(cmd(0x0F, 3, "window.png")))
        fun effect(type: Int, a: Int) = EventCommand(
            paramCount = 8,
            commandType = 290,
            params = intArrayOf(type shl 4, 0, 3, 3, a, 0, 0),
            branchDepth = 0,
            strings = emptyList(),
            route = null,
        )
        assertTrue(state.applyEffect(effect(13, 150)))
        assertEquals(100, state.all().single().zoom)
        assertEquals(150, state.all().single().effectiveZoomX)
        assertTrue(state.applyEffect(effect(14, 45)))
        assertEquals(450, state.all().single().effectiveAngleTenths)
    }

    @Test
    fun resetEffectsDropsCorrectionsButKeepsFiltersAndZOrder() {
        val state = WolfPictureState()
        assertTrue(state.apply(cmd(0x0F, 3, "window.png", x = 100, y = 50)))
        fun effect(type: Int, a: Int, b: Int = 0, c: Int = 0) = EventCommand(
            paramCount = 8,
            commandType = 290,
            params = intArrayOf(type shl 4, 0, 3, 3, a, b, c),
            branchDepth = 0,
            strings = emptyList(),
            route = null,
        )
        // Colour (1), zoom about a centre (4), zoom/angle
        // corrections (13/14), a filter (24) and a z-order (28).
        state.applyEffect(effect(1, 150, -150, 0))
        state.applyEffect(effect(4, 0, 0, 200))
        state.applyEffect(effect(13, 150))
        state.applyEffect(effect(14, 45))
        state.applyEffect(effect(24, 0))
        state.applyEffect(effect(28, 3))
        val corrected = state.all().single()
        assertEquals(200, corrected.effectiveX)
        assertEquals(300, corrected.effectiveZoomX)
        assertEquals(200, corrected.effectiveColourR)
        assertEquals(0, corrected.effectiveColourG)
        assertEquals(450, corrected.effectiveAngleTenths)
        // Reset (25) lands back on the show values; filter and
        // z-order stay until the conversion reset (27) / re-show.
        assertTrue(state.applyEffect(effect(25, 0)))
        val reset = state.all().single()
        assertFalse(reset.hasCorrections)
        assertEquals(100, reset.effectiveX)
        assertEquals(50, reset.effectiveY)
        assertEquals(100, reset.effectiveZoomX)
        assertEquals(100, reset.effectiveColourR)
        assertEquals(0, reset.effectiveAngleTenths)
        assertEquals(255, reset.effectiveOpacity)
        assertEquals(listOf(PictureFilter.Invert), reset.filters)
        assertEquals(3, reset.zOrder)
        assertTrue(state.applyEffect(effect(27, 0)))
        assertTrue(state.all().single().filters.isEmpty())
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

    private fun rawCmd(params: IntArray, file: String? = null) = EventCommand(
        paramCount = params.size,
        commandType = 150,
        params = params,
        branchDepth = 0,
        strings = if (file == null) emptyList() else listOf(file),
        route = null,
    )

    @Test
    fun moveSentinelsKeepOpacityZoomAndAngle() {
        val state = WolfPictureState()
        state.apply(rawCmd(
            intArrayOf(0, 5, 0, 1, 1, 1, 128, 100, 100, 50, 900), "a.png",
        ))
        // The common move form: -1000000 "same as before" everywhere.
        state.apply(rawCmd(intArrayOf(
            1, 5, 0, 0, 0, -1_000_000, -1_000_000, 200, 150,
            -1_000_000, -1_000_000,
        )))
        val picture = state.all().single()
        assertEquals(200, picture.x)
        assertEquals(128, picture.opacity)
        assertEquals(50, picture.zoom)
        assertEquals(900, picture.angleTenths)
    }

    @Test
    fun timedMoveAndEraseTweenInsteadOfSnapping() {
        val state = WolfPictureState()
        state.apply(rawCmd(intArrayOf(0, 5, 0, 1, 1, 1, 255, 0, 0, 100, 0), "a.png"))
        state.apply(rawCmd(intArrayOf(
            1, 5, 10, 0, 0, -1_000_000, -1_000_000, 100, 50,
            -1_000_000, -1_000_000, 0, 16_777_216, 0,
        )))
        assertEquals(0, state.all().single().x)
        repeat(5) { state.advanceEffects() }
        assertEquals(50, state.all().single().x)
        repeat(5) { state.advanceEffects() }
        assertEquals(100, state.all().single().x)
        // Erase over 4 frames fades, then removes.
        state.apply(rawCmd(intArrayOf(2, 5, 4)))
        assertEquals(1, state.all().size)
        state.advanceEffects()
        val fading = state.all().single()
        assertTrue(fading.opacity in 1 until 255)
        repeat(3) { state.advanceEffects() }
        assertTrue(state.all().isEmpty())
    }

    @Test
    fun processThreeClearsQueueAndKeepsPicture() {
        val state = WolfPictureState()
        state.apply(rawCmd(intArrayOf(0, 5, 0, 1, 1, 1, 255, 0, 0, 100, 0), "a.png"))
        state.apply(rawCmd(intArrayOf(3, 5)))
        assertEquals(1, state.all().size)
    }

    @Test
    fun smallWindowPictureKeepsItsBox() {
        val state = WolfPictureState()
        // Type 3 (window file), 48x48 box in the division operands.
        state.apply(rawCmd(
            intArrayOf(0x30, 8, 0, 48, 48, 1, 255, 0, 0, 100, 0), "window.png",
        ))
        val picture = state.all().single()
        assertEquals(4, picture.displayType)
        assertEquals(48, picture.fillWidth)
        assertEquals(1, picture.divisionWidth)
    }

    @Test
    fun separateZoomReadsZoomY() {
        val state = WolfPictureState()
        val params = IntArray(19)
        params[0] = 3 shl 20
        params[1] = 5
        params[3] = 1
        params[4] = 1
        params[5] = 1
        params[6] = 255
        params[9] = 200
        params[18] = 50
        state.apply(rawCmd(params, "a.png"))
        val picture = state.all().single()
        assertEquals(200, picture.zoom)
        assertEquals(50, picture.zoomY)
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

    @Test
    fun copyMoveAndBlinkPictureEffects() {
        val state = WolfPictureState()
        assertTrue(state.apply(cmd(0x0F, 9, "a.png", x = 10, y = 20)))
        fun effect(type: Int, duration: Int, from: Int, to: Int, a: Int, b: Int = 0, c: Int = 0) =
            EventCommand(
                paramCount = 8,
                commandType = 290,
                params = intArrayOf(type shl 4, duration, from, to, a, b, c),
                branchDepth = 0,
                strings = emptyList(),
                route = null,
            )
        // Draw shift on the source does not travel with the copy.
        state.applyEffect(effect(2, 0, 9, 9, 7, 3))
        assertTrue(state.applyEffect(effect(15, 0, 10, 10, 9)))
        assertEquals(listOf(9, 10), state.all().map { it.slot })
        assertEquals(0, state.all().first { it.slot == 10 }.shiftX)
        // Move deletes the source outside the destination range.
        assertTrue(state.applyEffect(effect(16, 0, 11, 11, 9)))
        assertEquals(listOf(10, 11), state.all().map { it.slot })
        // Missing source and self-copy are no-ops.
        assertFalse(state.applyEffect(effect(15, 0, 1, 2, 99)))
        assertFalse(state.applyEffect(effect(16, 0, 11, 11, 11)))
        // One-shot blink peaks mid-way and returns to neutral.
        assertTrue(state.applyEffect(effect(17, 10, 10, 10, 100, 0, -100)))
        repeat(5) { state.advanceEffects() }
        val peak = state.all().first { it.slot == 10 }
        assertTrue("blink peak ${peak.effectColourR}", peak.effectColourR > 100)
        assertTrue(peak.effectColourB < -100)
        repeat(5) { state.advanceEffects() }
        val done = state.all().first { it.slot == 10 }
        assertEquals(0, done.effectColourR)
        assertEquals(0, done.blinkFrames)
    }
}
