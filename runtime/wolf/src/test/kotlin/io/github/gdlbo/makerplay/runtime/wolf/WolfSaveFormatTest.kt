package io.github.gdlbo.makerplay.runtime.wolf

import io.github.gdlbo.makerplay.wolfformat.BoundedReader
import io.github.gdlbo.makerplay.wolfformat.WolfFormatException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** Milestone-7 contract: atomic save format round-trips and rejects corruption. */
class WolfSaveFormatTest {

    private val state = WolfSaveFormat.GameState(
        title = "Sample Game",
        mapPath = "Data/MapData/Map001.mps",
        tileX = 12,
        tileY = 34,
        variables = sortedMapOf(1 to -5, 1000 to 42, 500000 to 7),
        strings = sortedMapOf(3 to "モノクロ", 9 to ""),
    )

    @Test
    fun roundTripsFullState() {
        val decoded = WolfSaveFormat.decode(WolfSaveFormat.encode(state))
        assertEquals(state.title, decoded.title)
        assertEquals(state.mapPath, decoded.mapPath)
        assertEquals(state.tileX, decoded.tileX)
        assertEquals(state.tileY, decoded.tileY)
        assertEquals(state.variables, decoded.variables)
        assertEquals(state.strings, decoded.strings)
    }

    @Test
    fun emptyVariableAndStringMapsRoundTrip() {
        val empty = state.copy(variables = emptyMap(), strings = emptyMap())
        val decoded = WolfSaveFormat.decode(WolfSaveFormat.encode(empty))
        assertTrue(decoded.variables.isEmpty())
        assertTrue(decoded.strings.isEmpty())
    }

    @Test
    fun coreStateRoundTrips() {
        val core = state.copy(
            facing = "LEFT",
            partyMembers = listOf("hero.png", "", "a.png"),
            partyTransparent = true,
            partyFollowing = false,
            partySynchro = true,
            chipSettings = mapOf(20 to 0x0F, 3 to 16),
            chipsetOverride = 7,
            overwrittenChips = listOf(0, 4, 5, 33, 1, 0, 0, 400000),
            bannedInputs = listOf(8, 10),
            randomState = -1020537317,
        )
        assertEquals(core, WolfSaveFormat.decode(WolfSaveFormat.encode(core)))
    }

    @Test
    fun selfVariablesRoundTrip() {
        val withSelves = state.copy(
            commonSelves = mapOf(
                12 to (mapOf(-1_000_000 to 5, -1_000_003 to -2) to mapOf(-1_000_001 to "note")),
                40 to (emptyMap<Int, Int>() to emptyMap()),
            ),
            mapEventSelves = mapOf(
                ("Data/MapData/Map001.mps" to 7) to
                    (mapOf(-1_000_000 to 1) to mapOf(-1_000_002 to "seen")),
            ),
        )
        assertEquals(withSelves, WolfSaveFormat.decode(WolfSaveFormat.encode(withSelves)))
    }

    @Test
    fun extraStateRoundTrips() {
        val extra = state.copy(
            pictures = listOf(
                WolfPictureState.Picture(
                    slot = 12, fileName = "Data/Picture/a.png", x = 10, y = -4,
                    anchor = 1, opacity = 128, divisionWidth = 4, divisionHeight = 2,
                    pattern = 3, zoom = 150, zoomY = 80, angleTenths = 450,
                    blendMode = 1, displayType = 2, colourR = 200, colourG = 0,
                    colourB = 100, delayFrames = 5, isText = false,
                    fillWidth = 64, fillHeight = 32, fillColor = 0x112233,
                    effectFrames = 30, tweenOpacityFrom = 0, tweenOpacityTo = 128,
                    tweenZoomFrom = 100, tweenZoomTo = 150, tweenPatternStep = 1,
                    tweenFramesLeft = 7, tweenFramesTotal = 30,
                    filters = listOf(
                        PictureFilter.Hsv(120, 0, 0),
                        PictureFilter.Level(100, 155, 0, 255),
                        PictureFilter.Invert,
                    ),
                    zOrder = -2,
                    correctionColourR = 10, correctionColourG = -20,
                    correctionDx = 3, correctionZoomX = 50,
                    correctionAngleTenths = 450, correctionOpacity = -55,
                ),
                WolfPictureState.Picture(slot = 3, fileName = "text", x = 0, y = 0, isText = true),
            ),
            toneRed = 50, toneGreen = 100, toneBlue = 200,
            transitionMaskId = 4, transitionFrames = 60, transitionFlag = true,
            partySavedMembers = listOf("a.png", ""),
            partySavedTransparent = true, partySavedFollowing = false,
            placement = WolfGameEngine.PlacementSnapshot(
                heroPixelX = 123.5, heroPixelY = 64.25, heroOpacity = 90,
                heroSlipThrough = true, scrollLocked = true,
                scrollLockedX = true, scrollLockedY = false,
                scrollPixelX = 32, scrollPixelY = 16,
                events = listOf(
                    WolfGameEngine.EventPlacement(
                        7, 96.5, 32.0, "LEFT", 200, true, false, true, 12, true,
                    ),
                ),
                completedAutoruns = mapOf(7 to 2, 9 to 0),
            ),
            database = WolfDatabase.Snapshot(
                cells = listOf(
                    WolfDatabase.CellChange(0, 1, 2, 0, -42, null),
                    WolfDatabase.CellChange(2, 0, 0, 1, 0, "name"),
                ),
                shapes = listOf(WolfDatabase.TypeShape(2, 0, 3, listOf("a", "b", "c"))),
                xyArrays = mapOf(5 to listOf(Triple(1, 2, 99), Triple(-1, 0, 7))),
            ),
            loopingAudio = listOf(
                WolfSaveFormat.LoopingAudio(0, "Data/BGM/theme.ogg", 80, 110, 12345),
                WolfSaveFormat.LoopingAudio(1, "Data/BGS/rain.ogg", 100, 100, 0),
            ),
        )
        assertEquals(extra, WolfSaveFormat.decode(WolfSaveFormat.encode(extra)))
    }

    @Test
    fun preCorrectionSaveDecodesWithNeutralCorrections() {
        // A save written before the correction section ends after the
        // filter section: seven length-prefixed sections in all.
        val withPicture = state.copy(
            pictures = listOf(
                WolfPictureState.Picture(
                    slot = 12, fileName = "a.png", x = 10, y = -4,
                    filters = listOf(PictureFilter.Invert), zOrder = -2,
                    correctionZoomX = 50, correctionOpacity = -55,
                ),
            ),
        )
        val encoded = WolfSaveFormat.encode(withPicture)
        var offset = WolfSaveFormat.MAGIC.size + 4
        repeat(7) {
            val size = (encoded[offset].toInt() and 0xFF) or
                ((encoded[offset + 1].toInt() and 0xFF) shl 8) or
                ((encoded[offset + 2].toInt() and 0xFF) shl 16) or
                ((encoded[offset + 3].toInt() and 0xFF) shl 24)
            offset += 4 + size
        }
        val decoded = WolfSaveFormat.decode(encoded.copyOfRange(0, offset))
        val picture = decoded.pictures.single()
        assertEquals(listOf(PictureFilter.Invert), picture.filters)
        assertEquals(-2, picture.zOrder)
        assertFalse(picture.hasCorrections)
        // The full encoding round-trips the deltas.
        assertEquals(
            withPicture,
            WolfSaveFormat.decode(WolfSaveFormat.encode(withPicture)),
        )
    }

    @Test
    fun preExtraSaveDecodesWithDefaults() {
        val encoded = WolfSaveFormat.encode(state.copy(facing = "LEFT"))
        var offset = WolfSaveFormat.MAGIC.size + 4
        repeat(4) {
            val size = (encoded[offset].toInt() and 0xFF) or
                ((encoded[offset + 1].toInt() and 0xFF) shl 8) or
                ((encoded[offset + 2].toInt() and 0xFF) shl 16) or
                ((encoded[offset + 3].toInt() and 0xFF) shl 24)
            offset += 4 + size
        }
        val decoded = WolfSaveFormat.decode(encoded.copyOfRange(0, offset))
        assertEquals("LEFT", decoded.facing)
        assertTrue(decoded.pictures.isEmpty())
        assertEquals(100, decoded.toneRed)
        assertTrue(decoded.loopingAudio.isEmpty())
        assertTrue(decoded.database.cells.isEmpty())
    }

    @Test
    fun preCoreSaveDecodesWithDefaults() {
        // A save written before the core section ends after the strings
        // section: magic + version + three length-prefixed sections.
        val encoded = WolfSaveFormat.encode(state.copy(facing = "LEFT"))
        var offset = WolfSaveFormat.MAGIC.size + 4
        repeat(3) {
            val size = (encoded[offset].toInt() and 0xFF) or
                ((encoded[offset + 1].toInt() and 0xFF) shl 8) or
                ((encoded[offset + 2].toInt() and 0xFF) shl 16) or
                ((encoded[offset + 3].toInt() and 0xFF) shl 24)
            offset += 4 + size
        }
        val decoded = WolfSaveFormat.decode(encoded.copyOfRange(0, offset))
        assertEquals(state.title, decoded.title)
        assertEquals("", decoded.facing)
        assertTrue(decoded.partyMembers.isEmpty())
        assertEquals(-1, decoded.chipsetOverride)
        assertTrue(decoded.partyFollowing)
    }

    @Test(expected = WolfFormatException::class)
    fun rejectsBadMagic() {
        val encoded = WolfSaveFormat.encode(state)
        val broken = encoded.copyOf().also { it[0] = 'X'.code.toByte() }
        WolfSaveFormat.decode(broken)
    }

    @Test(expected = WolfFormatException::class)
    fun rejectsTruncatedTail() {
        val encoded = WolfSaveFormat.encode(state)
        WolfSaveFormat.decode(encoded.copyOfRange(0, encoded.size / 2))
    }

    @Test
    fun rejectsFutureVersion() {
        val encoded = WolfSaveFormat.encode(state)
        // Version u32 sits right after the 8-byte magic.
        val patched = encoded.copyOf().also {
            it[8] = 0x7F
            it[9] = 0
            it[10] = 0
            it[11] = 0
        }
        assertThrows(WolfFormatException::class.java) { WolfSaveFormat.decode(patched) }
    }

    /** Persistence must be a single atomic rename; verify the manager does so. */
    @Test
    fun saveManagerWritesAtomicallyAndReadsBack() {
        val dir = File(System.getProperty("java.io.tmpdir"), "wolfsave-${System.nanoTime()}")
        dir.mkdirs()
        try {
            val manager = WolfGameSaveManager(dir)
            manager.save("slot-1", state)
            assertEquals(state, manager.load("slot-1"))
            // No partial temp files remain after a successful save.
            assertTrue(dir.listFiles()!!.all { !it.name.endsWith(".tmp") })
        } finally {
            dir.deleteRecursively()
        }
    }
}
