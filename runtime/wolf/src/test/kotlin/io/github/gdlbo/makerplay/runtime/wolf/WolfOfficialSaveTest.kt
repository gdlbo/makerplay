package io.github.gdlbo.makerplay.runtime.wolf

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream

class WolfOfficialSaveTest {

    /** Builds a version 0x8C official save with one of everything. */
    private class Builder {
        val out = ByteArrayOutputStream()
        fun u8(v: Int) = out.write(v and 0xFF)
        fun u16(v: Int) { u8(v); u8(v ushr 8) }
        fun u32(v: Int) { u16(v); u16(v ushr 16) }
        fun mem2(text: String) {
            val bytes = text.toByteArray(Charsets.UTF_8) + 0
            u16(bytes.size); out.write(bytes)
        }
        fun mem4(text: String) {
            val bytes = text.toByteArray(Charsets.UTF_8) + 0
            u32(bytes.size); out.write(bytes)
        }
        fun record(id: Int, rawX: Int, rawY: Int, graphic: String) {
            u32(id); u32(rawX); u32(rawY); u32(0)
            u8(0); u32(0); mem2(graphic)
            u16(200); u16(0); u16(6); u16(0)
            u8(0); u8(0)
            repeat(2) { repeat(6) { u8(0) }; u32(0) }
            repeat(6) { u16(0) }
            repeat(3) { u8(0) }
            u32(2); u32(7); u32(-3)
            u8(0); u8(0)
            repeat(4) { u32(0) }
            u32(0)
            repeat(3) { u32(0) }
            u16(1); mem2("self text")
            u32(0); u8(0); u32(0); u32(0)
            u32(0); u32(0)
        }
        fun part2() {
            u8(0); u8(0)
            // Play time, system variable 0, tone offsets (-255, 0, 128).
            repeat(19) { index ->
                u32(
                    when (index) {
                        0 -> 3661
                        6 -> 11
                        15 -> -255
                        16 -> 128
                        else -> 0
                    },
                )
            }
            repeat(3) { u16(0) }
            u32(0)
            repeat(3) { u16(0) }
            u32(18); repeat(8) { u32(0) }
            u8(0); u16(0); u32(0); u32(0)
            repeat(4) { u16(0) }
            repeat(3) { u32(0) }
            u8(0); u32(0)
            u32(0); u32(0)
            u32(0); u32(0); u8(0)
            u32(2); mem4("Data/BGM/theme.ogg"); mem4("Data/Picture/back.png")
            u32(0)
            repeat(5) { u32(0) }
            repeat(6) { u32(0) }
            u16(3)
            mem2(""); mem2("")
            u32(0)
            u32(80); u32(70); u32(60)
            mem2("Data/BGS/rain.ogg"); repeat(3) { u32(0) }
            mem2(""); repeat(3) { u32(0) }
            mem2(""); mem2(""); u8(0); u8(0)
            mem2(""); mem2(""); mem2("")
            repeat(5) { u32(0) }
            u32(0); u32(0); u32(0); u32(0)
            repeat(4) { u32(0) }
            u8(0); u8(0)
            repeat(28) { u32(0) }
            repeat(4) { u32(0) }
            mem4("")
            u32(0)
        }
        fun build(): ByteArray {
            // 0x15 name-length field: seed bytes, then name, then version.
            repeat(0x15) { u8(it + 1) }
            mem2("Sample Game")
            u16(0x8C)
            // Part 1: map 3, 2x2 grid over three layers.
            u32(3); u32(0); u32(0)
            u32(2); u32(2)
            repeat(12) { u32(it) }
            mem4("")
            repeat(31) { mem4("") }
            u32(0)
            u32(1); record(5, 6, 8, "Data/CharaChip/npc.png")
            repeat(11) { u32(0) }
            u32(0)
            part2()
            // Part 3: random state, one map-self group, banks, strings,
            // common-event selves.
            u32(424242)
            u32(1); u32(1); u8(2); u32(5); u32(6)
            u32(2)
            u32(800); repeat(800) { u32(if (it == 4) 42 else 0) }
            u32(3); u32(1); u32(2); u32(3)
            u32(3); mem4("Heroine"); mem4(""); mem4("town")
            u32(2); u8(2); u32(7); u32(8); u8(0)
            u32(2); u8(1); mem4("self string"); u8(0)
            // Part 4: hero, one party member, values.
            record(-2, 10, 12, "Data/CharaChip/hero.png")
            u32(1); record(-3, 10, 14, "Data/CharaChip/ally.png")
            u8(0); u8(0)
            u32(3); u32(9); u32(8); u32(7)
            u32(0)
            // Part 5: one picture.
            u16(1)
            u32(90); u8(0); u8(0); u16(1); u8(0); u8(0)
            mem2("Data/Picture/stand.png")
            u32(100); u32(50); u32(2); u32(1); u32(1); u32(200)
            // Blend, frames, duration, zoom, angle, colour start/target.
            listOf(1, -1, 0, 150, 80, 450, 0, 0, 0, 255, -255, 128)
                .forEach { u32(it) }
            repeat(18) { index ->
                u32(when (index) { 4 -> 12; 5 -> -4; else -> 0 })
            }
            u8(0)
            u8(0); u8(0); repeat(8) { u32(0) }
            repeat(4) { u32(0) }; repeat(5) { u32(0) }; repeat(6) { u32(0) }
            repeat(6) { u32(0) }
            repeat(3) { u32(0) }
            repeat(21) { u32(0) }
            repeat(5) { u32(0) }
            u32(0); repeat(7) { u32(0) }
            // Variable database: one type, one row, number + string field.
            u8(0); u32(1)
            u32(2); u32(1000); u32(2000)
            u32(1); u32(99); mem4("cell")
            // Part 7 + trailing byte.
            u8(0); u8(0)
            return out.toByteArray()
        }
    }

    @Test
    fun parsesEverySectionOfACompleteSave() {
        val plain = Builder().build()
        val parsed = WolfOfficialSave.parsePartial(plain)
        assertTrue(parsed.errors.toString(), parsed.complete)
        assertEquals("Sample Game", parsed.header.gameName)
        assertEquals(3, parsed.mapId)
        assertEquals(2, parsed.grid?.columns)
        assertEquals((0..11).toList(), parsed.grid?.cells)
        assertEquals(1, parsed.mapCharacters.size)
        assertEquals(5, parsed.mapCharacters[0].id)
        assertEquals(3, parsed.mapCharacters[0].tileX)
        assertEquals(listOf(7, -3), parsed.mapCharacters[0].values)
        assertEquals(
            mapOf(4 to 42, 100_000 to 1, 100_001 to 2, 100_002 to 3),
            parsed.normalVariables,
        )
        assertEquals(11, parsed.systemVariables[0])
        assertEquals(18, parsed.systemVariables[8])
        assertEquals(3661, parsed.systemVariables[29])
        assertEquals(3, parsed.systemVariables[37])
        assertEquals(80, parsed.systemVariables[100])
        assertEquals(60, parsed.systemVariables[102])
        assertEquals(Triple(0, 100, 150), parsed.screenTone)
        assertEquals(424242, parsed.randomState)
        assertEquals(listOf(listOf(listOf(5, 6))), parsed.mapSelves)
        assertEquals(listOf(listOf(7, 8), emptyList()), parsed.commonSelfInts)
        assertEquals(
            listOf(listOf("self string"), emptyList()),
            parsed.commonSelfStrings,
        )
        assertEquals(6, parsed.mapCharacters[0].direction)
        assertEquals(200, parsed.mapCharacters[0].opacity)
        assertEquals(mapOf(0 to "Heroine", 2 to "town"), parsed.stringVariables)
        assertEquals(listOf(listOf(1, 2, 3)), parsed.extraIntRows)
        assertEquals(5, parsed.hero?.tileX)
        assertEquals(6, parsed.hero?.tileY)
        assertEquals("Data/CharaChip/ally.png", parsed.partyCharacters.single().graphic)
        assertEquals(listOf(9, 8, 7), parsed.part4Values)
        val picture = parsed.pictures.single()
        assertEquals(90, picture.slot)
        assertEquals(200, picture.opacity)
        assertEquals(150, picture.zoomX)
        assertEquals(80, picture.zoomY)
        assertEquals(450, picture.angleTenths)
        assertEquals(200, picture.colourR)
        assertEquals(0, picture.colourG)
        assertEquals(150, picture.colourB)
        assertEquals(1, picture.blendMode)
        assertEquals(1, picture.anchor)
        assertEquals(12, picture.shiftX)
        assertEquals(-4, picture.shiftY)
        assertEquals(99, parsed.userRows.single().single().numbers.single())
        assertEquals(listOf("cell"), parsed.userRows.single().single().strings)
        assertEquals(
            listOf("Data/BGM/theme.ogg", "Data/BGS/rain.ogg"),
            parsed.audioPaths,
        )
    }

    @Test
    fun truncatedTailKeepsEarlierSections() {
        val plain = Builder().build()
        // Cut inside part 5: map, variables, hero and party must survive.
        val parsed = WolfOfficialSave.parsePartial(plain.copyOf(plain.size - 120))
        assertFalse(parsed.complete)
        assertTrue(parsed.errors.isNotEmpty())
        assertEquals(3, parsed.mapId)
        assertEquals(
            mapOf(4 to 42, 100_000 to 1, 100_001 to 2, 100_002 to 3),
            parsed.normalVariables,
        )
        assertEquals(5, parsed.hero?.tileX)
        assertEquals(1, parsed.partyCharacters.size)
        assertTrue(parsed.pictures.isEmpty())
        assertTrue(parsed.userRows.isEmpty())
    }

    @Test
    fun encryptDecryptRoundTrips() {
        val plain = Builder().build()
        val cipher = WolfOfficialSave.encrypt(plain)
        assertFalse(cipher.contentEquals(plain))
        assertTrue(WolfOfficialSave.decrypt(cipher).contentEquals(plain))
        assertEquals(3, WolfOfficialSave.parsePartial(WolfOfficialSave.decrypt(cipher)).mapId)
    }

    @Test
    fun chipOverwritesOnlyWhenGridMatchesMapEncoding() {
        val grid = WolfOfficialSave.Grid(2, 2, (0..11).toList())
        val layers = listOf(
            intArrayOf(0, 1, 2, 99),
            intArrayOf(4, 5, 6, 7),
            intArrayOf(8, 9, 10, 11),
        )
        assertEquals(
            mapOf(Triple(0, 1, 1) to 3),
            WolfOfficialSave.chipOverwrites(grid, layers, 2, 2),
        )
        val alien = listOf(
            intArrayOf(100, 101, 102, 103),
            intArrayOf(104, 105, 106, 107),
            intArrayOf(108, 109, 110, 111),
        )
        assertNull(WolfOfficialSave.chipOverwrites(grid, alien, 2, 2))
        assertNull(WolfOfficialSave.chipOverwrites(grid, layers, 3, 2))
    }

    @Test
    fun slotCandidatesCoverShippedLayouts() {
        val candidates = WolfOfficialSave.slotCandidates(1)
        assertEquals("Save/SaveData01.sav", candidates.first())
        assertTrue("Data/Save/SaveData01.sav" in candidates)
        assertTrue(WolfOfficialSave.slotCandidates(0).isEmpty())
    }

    @Test
    fun shiftJisTextDecodes() {
        val bytes = "主人公".toByteArray(charset("Shift_JIS"))
        assertEquals("主人公", WolfOfficialSave.decodeText(bytes))
        assertEquals("主人公", WolfOfficialSave.decodeText("主人公".toByteArray(Charsets.UTF_8)))
    }
}
