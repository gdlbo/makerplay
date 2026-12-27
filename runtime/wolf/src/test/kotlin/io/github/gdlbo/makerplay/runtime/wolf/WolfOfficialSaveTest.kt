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

    @Test
    fun decryptsV3AndProContainers() {
        val payload = byteArrayOf(0x19, 7, 0) + "Sample\u0000".toByteArray(Charsets.UTF_8) +
            byteArrayOf(0xA0.toByte(), 0) +
            ByteArray(200) { ((it * 37) % 251).toByte() }
        val mode3 = intArrayOf(33, 92, 0, 12, 0, 142, 85, 160, 3, 4, 0, 7, 0, 0, 13, 0, 0, 0, 0, 0, 162, 125, 129, 22, 44, 202, 140, 95, 33, 196, 222, 244, 178, 194, 151, 163, 86, 58, 171, 148, 188, 242, 81, 96, 65, 52, 62, 168, 131, 102, 15, 255, 19, 107, 53, 244, 119, 153, 222, 77, 72, 9, 16, 111, 52, 133, 119, 23, 157, 78, 38, 11, 245, 210, 37, 144, 174, 45, 236, 87, 249, 153, 4, 113, 14, 133, 191, 141, 99, 60, 164, 82, 244, 154, 147, 46, 20, 9, 134, 188, 212, 210, 208, 31, 18, 79, 126, 207, 220, 66, 221, 60, 74, 243, 120, 147, 185, 71, 196, 44, 152, 49, 247, 95, 109, 209, 238, 192, 172, 43, 1, 239, 218, 195, 95, 11, 152, 99, 84, 144, 29, 176, 68, 221, 161, 102, 149, 91, 235, 191, 102, 7, 204, 145, 12, 63, 169, 4, 20, 48, 229, 103, 24, 109, 87, 82, 49, 36, 78, 122, 6, 99, 190, 29, 173, 137, 224, 140, 46, 156, 50, 140, 84, 215, 141, 184, 189, 108, 111, 104, 51, 133, 21, 166, 150, 48, 252, 109, 252, 106, 214, 51, 2, 241, 112, 2, 141, 116, 24, 190, 37, 159, 49, 228, 156, 108, 4, 29, 90, 125, 149, 188, 0, 163, 255, 26, 237, 227, 116, 130, 49, 27, 138, 251, 157, 17, 112, 7, 167, 21, 65, 210).map { it.toByte() }.toByteArray()
        val pro = intArrayOf(18, 0, 0, 0, 0, 52, 85, 255, 255, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 161, 214, 107, 46, 162, 199, 59, 185, 96, 102, 91, 189, 233, 245, 79, 184, 103, 86, 165, 237, 77, 200, 33, 213, 224, 180, 223, 37, 55, 117, 33, 188, 191, 16, 227, 41, 52, 121, 117, 111, 154, 65, 172, 222, 190, 64, 149, 20, 203, 109, 122, 62, 19, 96, 128, 41, 57, 3, 201, 20, 53, 204, 136, 141, 103, 37, 170, 3, 235, 49, 120, 117, 133, 187, 119, 27, 254, 94, 122, 63, 58, 204, 10, 51, 246, 36, 233, 132, 41, 115, 206, 36, 89, 42, 57, 124, 29, 196, 202, 128, 106, 197, 115, 1, 76, 82, 241, 65, 54, 4, 213, 237, 118, 5, 87, 54, 250, 179, 106, 169, 22, 210, 66, 75, 38, 93, 253, 89, 94, 193, 10, 255, 183, 14, 117, 233, 238, 24, 159, 85, 137, 39, 65, 36, 148, 243, 64, 12, 195, 161, 235, 25, 231, 13, 120, 64, 95, 85, 160, 136, 196, 139, 59, 245, 91, 119, 249, 123, 122, 99, 152, 238, 242, 175, 18, 251, 106, 76, 98, 227, 138, 73, 19, 192, 232, 89, 228, 202, 101, 32, 248, 102, 92, 242, 53, 17, 241, 86, 229, 252, 122, 197, 112, 37, 250, 146, 103, 128, 11, 65, 10, 110, 169, 67, 139, 206, 25, 163, 107, 215, 2, 220).map { it.toByte() }.toByteArray()
        for (cipher in listOf(mode3, pro)) {
            val plain = WolfOfficialSave.decrypt(cipher)
            assertTrue(plain.copyOfRange(20, plain.size).contentEquals(payload))
            assertEquals("Sample", WolfOfficialSave.header(plain).gameName)
            assertEquals(0xA0, WolfOfficialSave.header(plain).version)
        }
    }
}
