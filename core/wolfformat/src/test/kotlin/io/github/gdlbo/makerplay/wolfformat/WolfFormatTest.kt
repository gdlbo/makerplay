package io.github.gdlbo.makerplay.wolfformat

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream

/**
 * Builds synthetic WOLF binary fixtures byte-by-byte so parser behavior and
 * malformed-input rejection are verified without shipping game assets.
 */
object WolfFixture {

    fun coreMagic(): ByteArray = byteArrayOf(0, 'W'.code.toByte(), 0, 0, 'O'.code.toByte(), 'L'.code.toByte())

    fun standardHeader(v3: Boolean, tag: Char = 'M'): ByteArray =
        ByteArrayOutputStream().let { out ->
            out.write(coreMagic())
            out.write(if (v3) 0x55 else 0x00)
            out.write(byteArrayOf('F'.code.toByte(), tag.code.toByte(), 0))
            out.write(0xC2) // per-file revision byte
            out.toByteArray()
        }

    /** Length-prefixed WOLF string with trailing NUL, as written by the editor. */
    fun wolfString(text: String): ByteArray {
        val bytes = text.toByteArray(Charsets.UTF_8) + 0
        val out = ByteArrayOutputStream()
        writeU4(out, bytes.size.toLong())
        out.write(bytes)
        return out.toByteArray()
    }

    fun sjisString(text: String): ByteArray {
        val charset = runCatching { java.nio.charset.Charset.forName("windows-31j") }
            .getOrElse { Charsets.ISO_8859_1 }
        val bytes = text.toByteArray(charset) + 0
        val out = ByteArrayOutputStream()
        writeU4(out, bytes.size.toLong())
        out.write(bytes)
        return out.toByteArray()
    }

    fun u4(value: Long): ByteArray = ByteArrayOutputStream().also { writeU4(it, value) }.toByteArray()

    fun s4(value: Int): ByteArray = u4(value.toLong() and 0xFFFFFFFFL)

    fun writeU4(out: ByteArrayOutputStream, value: Long) {
        out.write((value and 0xFF).toInt())
        out.write(((value shr 8) and 0xFF).toInt())
        out.write(((value shr 16) and 0xFF).toInt())
        out.write(((value shr 24) and 0xFF).toInt())
    }

    /** Minimal v3 Game.dat with the given title/encryption key. */
    fun gameDat(
        title: String = "Test Game",
        encryptionKey: String = "KEY",
        width: Int = 800,
        height: Int = 600,
        tileSize: Int = 40,
        fps: Int = 60,
        v3: Boolean = true,
        u16Count: Int = 19,
        charaDirections: Int = 4,
        charaPatterns: Int = 3,
        u8Count: Int = 23,
    ): ByteArray {
        val u8SettingsAll = byteArrayOf(
            tileSize.toByte(),
            4, 4, // directions image/move
            0, // guruguru
            fps.toByte(),
            1, 1, // shadow, midi source
            3, // animation patterns
            0, 0, // movement width, hitbox
            0, 6, 9, 0, // text paddings, unknown
            0, // anti aliasing
            6, 6, // event/hero move speed adjustments
            1, // language japanese
            0, 0, 0, 0, 0, // image scale, inactive, system language...
        )
        u8SettingsAll[1] = charaDirections.toByte()
        u8SettingsAll[7] = charaPatterns.toByte()
        val u8Settings = u8SettingsAll.copyOf(u8Count)
        val strings = if (v3) {
            listOf(title, "SERIAL", encryptionKey, "font.fnt", "", "", "", "hero.png", "", "", "", "", "")
        } else {
            listOf(title, "SERIAL", encryptionKey, "font.fnt", "", "", "", "hero.png", "")
        }
        val stringBlock = ByteArrayOutputStream().apply { strings.forEach { write(wolfString(it)) } }.toByteArray()

        val u16 = ShortArray(u16Count)
        // Interleaved hero/event speed stage values at indices 1..14.
        for (stage in 0..6) {
            if (u16Count > 1 + stage * 2) u16[1 + stage * 2] = (10 + stage).toShort()
            if (u16Count > 2 + stage * 2) u16[2 + stage * 2] = (20 + stage).toShort()
        }
        if (u16Count > 16) u16[16] = width.toShort()
        if (u16Count > 17) u16[17] = height.toShort()
        if (u16Count > 18) u16[18] = 0x0300

        val out = ByteArrayOutputStream()
        out.write(coreMagic())
        out.write(0)
        out.write('F'.code.toByte().toInt())
        out.write('M'.code.toByte().toInt())
        out.write(if (v3) 0x55 else 0x00)
        writeU4(out, u8Settings.size.toLong())
        out.write(u8Settings)
        // The field here is the STRING COUNT (u4), matching real files.
        writeU4(out, strings.size.toLong())
        out.write(stringBlock)
        // ksy guarantees filesize == total size - 1; keep the fixture honest.
        val randomsSize = 3000L
        writeU4(out, randomsSize)
        writeU4(out, 0) // unknown3
        writeU4(out, u16.size.toLong())
        u16.forEach {
            out.write(it.toInt() and 0xFF)
            out.write((it.toInt() shr 8) and 0xFF)
        }
        repeat(randomsSize.toInt()) { out.write(7) } // static randoms filler
        out.write(0xC3) // footer
        return out.toByteArray()
    }
}

class BoundedReaderTest {

    @Test
    fun readsLittleEndianValues() {
        val reader = BoundedReader(byteArrayOf(1, 2, 3, 4, 5, 6, 7, 8, 9, 10))
        assertEquals(1, reader.readU1())
        assertEquals(0x0302, reader.readU2())
        assertEquals(0x07060504L, reader.readU4())
        assertEquals(0x0908, reader.readU2())
        assertEquals(1, reader.remaining)
    }

    @Test(expected = WolfFormatException::class)
    fun truncatedReadThrows() {
        BoundedReader(byteArrayOf(1, 2)).readU4()
    }

    @Test
    fun oversizedStringThrows() {
        val data = WolfFixture.u4(10L * 1024 * 1024) + ByteArray(16)
        val exception = assertThrows(WolfFormatException::class.java) {
            BoundedReader(data).readString(v3 = true)
        }
        assertTrue(exception.message!!.contains("exceeds limit"))
    }

    @Test
    fun decodesUtf8AndStripsTrailingNull() {
        val text = "テスト"
        val data = WolfFixture.wolfString(text)
        assertEquals(text, BoundedReader(data).readString(v3 = true))
    }

    @Test
    fun sliceBoundsSubsequentReads() {
        val reader = BoundedReader(byteArrayOf(4, 0, 0, 0, 2, 2))
        val slice = reader.slice(4, "window")
        assertEquals(4L, slice.readU4())
        assertEquals(2, reader.readU1())
        assertFalse(slice.hasRemainingBytes())
    }

    private fun BoundedReader.hasRemainingBytes(): Boolean = remaining > 0
}

class WolfContainerTest {

    @Test
    fun detectsV2AndV3Headers() {
        assertEquals(
            WolfContainer.VERSION_V2,
            WolfContainer.detectVersionHeader(WolfFixture.standardHeader(v3 = false)),
        )
        assertNull(WolfContainer.detectVersionHeader(byteArrayOf(1, 2, 3)))
    }

    @Test
    fun acceptsEditor210DatabaseFooter() {
        // Editor 2.10 closes databases with 0xC1.
        assertTrue(WolfContainer.FOOTER_V210 in WolfContainer.DATABASE_FOOTERS)
        WolfContainer.readFooter(
            BoundedReader(byteArrayOf(WolfContainer.FOOTER_V210.toByte())),
            WolfContainer.DATABASE_FOOTERS,
        )
    }

    @Test
    fun rejectsUnknownVersionByte() {
        val bad = WolfFixture.coreMagic() + byteArrayOf(0x33.toByte()) +
            byteArrayOf('F'.code.toByte(), 'M'.code.toByte(), 0)
        assertThrows(WolfFormatException::class.java) {
            BoundedReader(bad).let { WolfContainer.readStandardDatHeader(it) }
        }
    }
}

class GameDatTest {

    @Test
    fun parsesSyntheticV3GameDat() {
        val dat = GameDat.parse(
            WolfFixture.gameDat(title = "Sample Game", encryptionKey = "SECRET", width = 1280, height = 720),
        )
        assertTrue(dat.v3)
        assertEquals("Sample Game", dat.title)
        assertEquals("SECRET", dat.encryptionKey)
        assertTrue(dat.encryptionKeyBytes.contentEquals("SECRET".toByteArray(Charsets.UTF_8)))
        assertEquals(1280, dat.screenWidth)
        assertEquals(720, dat.screenHeight)
        assertEquals(60, dat.fps)
        assertEquals(4, dat.charaDirections)
        assertEquals(3, dat.charaPatterns)
    }

    @Test
    fun parsesV2GameDatWithoutStoredScreenSize() {
        // Editor 2.10: 16 u16 settings, no width/height entries.
        val dat = GameDat.parse(
            WolfFixture.gameDat(v3 = false, u16Count = 16, charaDirections = 8, charaPatterns = 5),
        )
        assertFalse(dat.v3)
        // The v2 view is 20x15 tiles: tile 40 -> 800x600.
        assertEquals(800, dat.screenWidth)
        assertEquals(600, dat.screenHeight)
        assertEquals(8, dat.charaDirections)
        assertEquals(5, dat.charaPatterns)
    }

    @Test
    fun rejectsShortU16SettingsBlock() {
        // v3 stores the screen size in the block, so it needs 19 entries;
        // a v2 block with no entries at all is not a settings block.
        assertThrows(WolfFormatException::class.java) {
            GameDat.parse(WolfFixture.gameDat(u16Count = 16))
        }
        assertThrows(WolfFormatException::class.java) {
            GameDat.parse(WolfFixture.gameDat(v3 = false, u16Count = 0))
        }
    }

    @Test
    fun parses1xGameDatWith15U16Settings() {
        // 1.x: the speed stages are all there, the trailing word is not.
        val dat = GameDat.parse(
            WolfFixture.gameDat(v3 = false, u16Count = 15, tileSize = 32),
        )
        assertEquals(640, dat.screenWidth)
        assertEquals(480, dat.screenHeight)
        assertEquals(listOf(10, 11, 12, 13, 14, 15, 16), dat.heroSpeedStages)
        assertEquals(listOf(20, 21, 22, 23, 24, 25, 26), dat.eventSpeedStages)
    }

    @Test
    fun parsesAlphaGameDatWith15U8AndOneU16Setting() {
        // Alpha-era: 15 u8 settings (no speed adjustment bytes) and a
        // single u16 entry, so speeds and stages take the defaults.
        val dat = GameDat.parse(
            WolfFixture.gameDat(v3 = false, u16Count = 1, u8Count = 15, tileSize = 32),
        )
        assertEquals(640, dat.screenWidth)
        assertEquals(480, dat.screenHeight)
        assertEquals(4, dat.heroMoveSpeed)
        assertEquals(4, dat.eventMoveSpeed)
        assertEquals(GameDat.DEFAULT_SPEED_STAGES, dat.heroSpeedStages)
        assertEquals(GameDat.DEFAULT_SPEED_STAGES, dat.eventSpeedStages)
    }

    @Test
    fun parses1xRpgDatSettingsHead() {
        // RPG.dat: zero header, 13 u8 settings, string table, then
        // project data. Tile 16 fixes the screen at 320x240.
        val out = ByteArrayOutputStream()
        out.write(ByteArray(10))
        WolfFixture.writeU4(out, 13)
        out.write(byteArrayOf(16, 8, 8, 0, 60, 1, 0, 3, 0, 0, 0, 17, 6))
        WolfFixture.writeU4(out, 4)
        for (text in listOf("sample", "0000-0000", "", "")) {
            out.write(WolfFixture.sjisString(text))
        }
        repeat(64) { out.write(0xAB) } // project data tail
        val dat = GameDat.parse(out.toByteArray())
        assertEquals("sample", dat.title)
        assertEquals(16, dat.tileSize)
        assertEquals(320, dat.screenWidth)
        assertEquals(240, dat.screenHeight)
        assertEquals(60, dat.fps)
        assertEquals(4, dat.heroMoveSpeed)
        assertEquals(GameDat.DEFAULT_SPEED_STAGES, dat.heroSpeedStages)
    }

    @Test
    fun clampsCharaLayoutSettings() {
        val dat = GameDat.parse(WolfFixture.gameDat(charaDirections = 7, charaPatterns = 4))
        assertEquals(4, dat.charaDirections)
        assertEquals(3, dat.charaPatterns)
    }

    @Test
    fun parsesSpeedStagesAndScalesPresetByTile() {
        val dat = GameDat.parse(WolfFixture.gameDat(tileSize = 48))
        assertEquals(listOf(10, 11, 12, 13, 14, 15, 16), dat.heroSpeedStages)
        assertEquals(listOf(20, 21, 22, 23, 24, 25, 26), dat.eventSpeedStages)
        assertEquals(6, dat.eventMoveSpeed)
        assertEquals(6, dat.heroMoveSpeed)
        // Preset 1.5x at tile 48: standard stage 8 * 3 * 1.5 / 2.
        assertEquals(18.0, dat.heroStagePx(3), 0.001)
        // Custom adjustment uses the stored table as written.
        val custom = dat.copy(heroMoveSpeed = 9)
        assertEquals(6.5, custom.heroStagePx(3), 0.001)
        // Tile 16 preset 1x crosses a tile in 4 frames at stage 3.
        val small = dat.copy(tileSize = 16, heroMoveSpeed = 4)
        assertEquals(4.0, small.heroStagePx(3), 0.001)
    }

    @Test
    fun rejectsTruncatedGameDat() {
        val full = WolfFixture.gameDat()
        assertThrows(WolfFormatException::class.java) { GameDat.parse(full.copyOfRange(0, 20)) }
    }

    @Test
    fun rejectsBadTileSize() {
        val broken = WolfFixture.gameDat(tileSize = 24)
        assertThrows(WolfFormatException::class.java) { GameDat.parse(broken) }
    }
}

class WolfDatArchiveTest {

    @Test
    fun parsesRecordStringsAndData() {
        val recordA = WolfFixture.u4(2) + WolfFixture.wolfString("Map001") + WolfFixture.wolfString("森") +
            WolfFixture.s4(42)
        val recordB = WolfFixture.u4(1) + WolfFixture.wolfString("Root") + WolfFixture.s4(-1)
        val blob = WolfFixture.standardHeader(v3 = true) +
            WolfFixture.u4(2) + WolfFixture.u4(recordA.size.toLong()) + recordA +
            WolfFixture.u4(recordB.size.toLong()) + recordB + byteArrayOf(0xC3.toByte())

        val archive = WolfDatArchive.parse(blob)
        assertTrue(archive.v3)
        assertEquals(listOf("Map001", "森"), archive.records[0].strings)
        assertEquals(42, archive.records[0].data.readS4At(0))
        assertEquals(listOf("Root"), archive.records[1].strings)
    }

    @Test
    fun rejectsOversizedRecordCount() {
        val blob = WolfFixture.standardHeader(v3 = true) + WolfFixture.u4(0x7FFFFFFFL)
        assertThrows(WolfFormatException::class.java) { WolfDatArchive.parse(blob) }
    }

    private fun ByteArray.readS4At(offset: Int): Int {
        var v = 0
        for (i in 3 downTo 0) {
            v = (v shl 8) or (this[offset + i].toInt() and 0xFF)
        }
        return v
    }
}

class MapFileTest {

    /** Builds a minimal valid v3 map: 2x2 tiles, no events. */
    private fun minimalMap(): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        repeat(10) { out.write(0) }
        out.write("WOLFM".map { it.code.toByte() }.toByteArray())
        out.write(0)
        out.write(0x55) // v3
        out.write(byteArrayOf(0, 0, 0))
        out.write(WolfFixture.u4(0x64))
        out.write(0x66) // revision v3
        out.write(WolfFixture.wolfString("Test Map"))
        out.write(WolfFixture.s4(1)) // tileset id
        out.write(WolfFixture.u4(2)) // width
        out.write(WolfFixture.u4(2)) // height
        out.write(WolfFixture.u4(0)) // events
        repeat(2 * 2 * 3) { out.write(WolfFixture.u4(1)) } // 12 layer pixels
        out.write(0x66) // footer
        return out.toByteArray()
    }

    @Test
    fun parsesMinimalMap() {
        val map = MapFile.parse(minimalMap())
        assertEquals("Test Map", map.title)
        assertEquals(2, map.width)
        assertEquals(2, map.height)
        assertEquals(3, map.layers.size)
        assertEquals(0, map.events.size)
    }

    @Test
    fun parsesPlaceholderZeroSizedMap() {
        // Editor 2.10 Map000: 0x0, no events, no layer words, footer last.
        val out = java.io.ByteArrayOutputStream()
        repeat(10) { out.write(0) }
        out.write("WOLFM".map { it.code.toByte() }.toByteArray())
        out.write(0)
        out.write(0x00) // v2
        out.write(byteArrayOf(0, 0, 0))
        out.write(0x64) // revision at offset 20
        out.write(byteArrayOf(0, 0, 0, 0x65))
        out.write(WolfFixture.wolfString("none"))
        out.write(WolfFixture.s4(0)) // tileset id
        out.write(WolfFixture.u4(0)) // width
        out.write(WolfFixture.u4(0)) // height
        out.write(WolfFixture.u4(0)) // events
        out.write(0x66) // footer
        val map = MapFile.parse(out.toByteArray())
        assertEquals(0, map.width)
        assertEquals(0, map.height)
        assertEquals(3, map.layers.size)
        assertTrue(map.layers.all { it.isEmpty() })
        assertEquals(0, map.events.size)
    }

    @Test
    fun exposesColumnMajorFileCellsInRowMajorOrder() {
        val data = minimalMap()
        val start = data.size - 1 - 12 * 4
        listOf(10, 11, 20, 21).forEachIndexed { index, value ->
            WolfFixture.u4(value.toLong()).copyInto(data, start + index * 4)
        }
        val map = MapFile.parse(data)
        assertEquals(listOf(10, 20, 11, 21), map.layers[0].toList())
        assertEquals(listOf(1, 1, 1, 1), map.layers[1].toList())
    }


    @Test
    fun parsesAlphaScrambledMap() {
        // Alpha form: 20-byte seed header, body stride-scrambled from
        // the revision byte at offset 20.
        val plain = minimalMap()
        val body = plain.copyOfRange(20, plain.size)
        val seeds = intArrayOf(0x35, 0xAE, 0xED)
        val steps = intArrayOf(1, 2, 5)
        for (pass in 0..2) {
            val rand = MsvcRandom(seeds[pass])
            var i = 0
            while (i < body.size) {
                body[i] = (body[i].toInt() xor (rand.next() ushr 12)).toByte()
                i += steps[pass]
            }
        }
        val alpha = ByteArray(20) { 0x5A }
        alpha[0] = seeds[0].toByte()
        alpha[3] = seeds[1].toByte()
        alpha[9] = seeds[2].toByte()
        val map = MapFile.parse(alpha + body)
        assertEquals("Test Map", map.title)
        assertEquals(2, map.width)
        assertEquals(2, map.height)
        assertEquals(3, map.layers.size)
    }

    @Test(expected = WolfFormatException::class)
    fun rejectsTruncatedMapLayers() {
        val full = minimalMap()
        MapFile.parse(full.copyOfRange(0, full.size - 10))
    }

    @Test(expected = WolfFormatException::class)
    fun rejectsBadMagic() {
        val broken = minimalMap().also { it[12] = 'X'.code.toByte() }
        MapFile.parse(broken)
    }
}

class BasicDataFileTest {

    private fun systemBasics(footer: Int = 0xC0): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        out.write(ByteArray(10))
        out.write(0xC0)
        out.write(WolfFixture.u4(3))
        // String+number type with two entries.
        out.write(WolfFixture.u4(2))
        out.write(WolfFixture.u4(2000))
        out.write(WolfFixture.u4(1000))
        out.write(WolfFixture.u4(2))
        out.write(WolfFixture.s4(7))
        out.write(WolfFixture.wolfString("sample"))
        out.write(WolfFixture.s4(-1))
        out.write(WolfFixture.wolfString(""))
        // Fieldless name table.
        out.write(WolfFixture.u4(0))
        out.write(WolfFixture.u4(2))
        // Numbers-only type.
        out.write(WolfFixture.u4(3))
        out.write(WolfFixture.u4(1000))
        out.write(WolfFixture.u4(1001))
        out.write(WolfFixture.u4(1002))
        out.write(WolfFixture.u4(1))
        out.write(WolfFixture.s4(1))
        out.write(WolfFixture.s4(2))
        out.write(WolfFixture.s4(3))
        out.write(footer)
        return out.toByteArray()
    }

    @Test
    fun decodesSystemBasicsTypes() {
        val parsed = BasicDataFile.parseSystemBasics(systemBasics(), v3 = true)
        assertEquals(3, parsed.declaredCount)
        assertEquals(listOf(2000, 1000), parsed.types[0].propertyPositions.toList())
        assertEquals(listOf(7), parsed.types[0].entries[0].numbers.toList())
        assertEquals(listOf("sample"), parsed.types[0].entries[0].strings)
        assertEquals(listOf(-1), parsed.types[0].entries[1].numbers.toList())
        assertEquals(2, parsed.types[1].entries.size)
        assertEquals(listOf(1, 2, 3), parsed.types[2].entries[0].numbers.toList())
    }

    @Test
    fun acceptsEditor210Footer() {
        val parsed = BasicDataFile.parseSystemBasics(
            systemBasics(footer = WolfContainer.FOOTER_V210),
            v3 = true,
        )
        assertEquals(3, parsed.declaredCount)
    }

    @Test(expected = WolfFormatException::class)
    fun rejectsSystemBasicsWithTrailingBytes() {
        BasicDataFile.parseSystemBasics(systemBasics() + byteArrayOf(0xFF.toByte()), v3 = true)
    }

    @Test
    fun parsesBasicProjectWithoutMetadataTail() {
        val out = java.io.ByteArrayOutputStream()
        out.write(WolfFixture.u4(2))
        for ((name, fields, entries) in listOf(
            Triple("map", listOf("bgm"), listOf("town", "field")),
            Triple("names", emptyList(), listOf("a", "b", "c")),
        )) {
            out.write(WolfFixture.wolfString(name))
            out.write(WolfFixture.u4(fields.size.toLong()))
            fields.forEach { out.write(WolfFixture.wolfString(it)) }
            out.write(WolfFixture.u4(entries.size.toLong()))
            entries.forEach { out.write(WolfFixture.wolfString(it)) }
            out.write(WolfFixture.wolfString(""))
        }
        val parsed = DataBaseProject.parse(out.toByteArray(), v3 = true)
        assertEquals(2, parsed.types.size)
        assertEquals("map", parsed.types[0].name)
        assertEquals(listOf("bgm"), parsed.types[0].fieldNames)
        assertEquals(listOf("town", "field"), parsed.types[0].entryNames)
        assertEquals(0, parsed.types[0].fieldTypes.size)
        assertEquals(3, parsed.types[1].entryNames.size)
    }
}

class WolfArchiveKeyTest {

    @Test
    fun derivesSevenByteKey() {
        val key = WolfArchiveReader.deriveKey("BasicData")
        assertEquals(7, key.size)
        // Deterministic derivation.
        assertEquals(key.toList(), WolfArchiveReader.deriveKey("BasicData").toList())
    }

    @Test
    fun shortKeyFallsBackToDefault() {
        val key = WolfArchiveReader.deriveKey("")
        assertEquals(7, key.size)
    }

    @Test
    fun decodeRoundTripsAgainstPosition() {
        val key = WolfArchiveReader.deriveKey("TESTKEY")
        val original = "Hello WOLF archive".toByteArray()
        val encoded = original.copyOf()
        WolfArchiveReader.decode(encoded, 123L, key)
        assertFalse(original.contentEquals(encoded))
        WolfArchiveReader.decode(encoded, 123L, key)
        assertTrue(original.contentEquals(encoded))
    }
}

class LooseGamePathsTest {

    @Test
    fun resolvesWrongCaseLoosePaths() {
        val root = java.nio.file.Files.createTempDirectory("wolf-loose-case").toFile()
        try {
            val basic = java.io.File(root, "data/basicdata")
            basic.mkdirs()
            java.io.File(basic, "game.dat").writeBytes(byteArrayOf(1, 2, 3))
            val maps = java.io.File(root, "data/MAPDATA")
            maps.mkdirs()
            java.io.File(maps, "map000.MPS").writeBytes(byteArrayOf(4))

            val source = DirectoryGameDataSource(root)
            assertTrue(source.has("Data/BasicData/Game.dat"))
            assertEquals(listOf<Byte>(1, 2, 3), source.read("Data/BasicData/Game.dat").toList())
            assertEquals(listOf("map000.MPS"), source.list("Data/MapData"))
            assertTrue(source.has("Data\\MapData\\Map000.mps"))
            assertFalse(source.has("../outside"))
            assertFalse(source.has("Data/BasicData/Missing.dat"))
        } finally {
            root.deleteRecursively()
        }
    }
}

class ProProtectionTest {

    private fun content(): ByteArray =
        byteArrayOf(0xC3.toByte()) + ByteArray(600) { ((it * 7 + 3) and 0xFF).toByte() }

    private fun xorV20(data: ByteArray, seeds: IntArray) {
        val steps = intArrayOf(1, 2, 5)
        for (pass in 0..2) {
            val rand = MsvcRandom(seeds[pass])
            var i = 0
            while (i < data.size) {
                data[i] = (data[i].toInt() xor (rand.next() ushr 12)).toByte()
                i += steps[pass]
            }
        }
    }

    @Test
    fun plainFilesPassThrough() {
        val plain = ProFileKind.DataBase.magic(true) + content()
        val candidates = ProProtection.candidates(plain, ProFileKind.DataBase)
        assertEquals(1, candidates.size)
        assertTrue(candidates[0].data.contentEquals(plain))
        assertNull(candidates[0].projectSeed)
    }

    @Test
    fun v20BodyRoundTrips() {
        val body = content()
        xorV20(body, intArrayOf(0x11, 0x33, 0x99))
        val file = byteArrayOf(0x11, 1, 2, 0x33, 4, 5, 6, 7, 8, 0x99.toByte()) + body
        val candidates = ProProtection.candidates(file, ProFileKind.CommonEvent)
        val expected = ProFileKind.CommonEvent.magic(false) + content()
        assertTrue(candidates[0].data.contentEquals(expected))
    }

    @Test
    fun v1GameFormRoundTripsWithProjectSeed() {
        val key = "sample-key".toByteArray(Charsets.US_ASCII)
        val body = ByteArray(5) + WolfFixture.u4(key.size.toLong()) + key + content()
        xorV20(body, intArrayOf(0x11, 0x33, 0x99))
        val file = byteArrayOf(
            0x11, 0x50, 2, 0x33, 4, 0x54, 6, 7, 8, 0x99.toByte(),
        ) + body
        val candidates = ProProtection.candidates(file, ProFileKind.DataBase)
        val expected = ProFileKind.DataBase.magic(true) + content()
        assertTrue(candidates[0].data.contentEquals(expected))
        assertEquals('s'.code, candidates[0].projectSeed)
    }

    @Test
    fun v33RoundTrips() {
        val kind = ProFileKind.CommonEvent
        val file = ByteArray(143)
        file[1] = 0x50
        file[5] = 0x55
        for (i in 6 until file.size) file[i] = (i * 13).toByte()
        val full = file + content()
        val k = intArrayOf(
            full[11].toInt() and 0xFF, full[12].toInt() and 0xFF,
            full[13].toInt() and 0xFF, full[14].toInt() and 0xFF,
        )
        val d7 = full[7].toInt() and 0xFF
        val seedBytes = intArrayOf(
            (d7 + k[0] * 3) and 0xFF, k[1] xor k[2], k[3] xor d7,
            (k[2] + d7 - k[0]) and 0xFF,
        )
        val (key, iv) = aesKeyGen(seedBytes)
        val end = 20 + minOf(full.size - 20, 326)
        WolfAes(key, iv).apply(full, 20, end)
        val seeds = intArrayOf(
            full[0].toInt() and 0xFF, full[3].toInt() and 0xFF, full[9].toInt() and 0xFF,
        )
        val x = (seeds[0] shl 16) or (seeds[1] shl 8) or seeds[2]
        val y = (x shl 13) xor x
        val z = (y ushr 17) xor y
        val mt = Mt19937(z xor (z shl 5))
        val rounds = IntArray(128) { mt.next() }
        for (i in 10 until full.size) {
            full[i] = (full[i].toInt() xor (rounds[i % 128] and 0xFF)).toByte()
        }
        val candidates = ProProtection.candidates(full, kind)
        val expected = kind.magic(true) + content()
        assertTrue(candidates[0].data.contentEquals(expected))
    }


    @Test
    fun v35RoundTripsForEachKind() {
        for (kind in ProFileKind.entries) {
            val header = ByteArray(143)
            header[1] = 0x50
            header[5] = 0x57
            for (i in 6 until header.size) header[i] = (i * 13).toByte()
            val file = header + content()
            // Encrypt: keys from the clear header, AES, then xorshift.
            val rand = MsvcRandom(file[12].toInt() and 0xFF)
            var aesSize = file.size - 20
            if (aesSize >= rand.next() % 126 + 200) {
                aesSize = minOf(aesSize, rand.next() % 126 + 200)
            }
            val d0 = file[7].toInt() and 0xFF
            val d1 = file[11].toInt() and 0xFF
            val d2 = file[13].toInt() and 0xFF
            val dynamic = intArrayOf(
                (d0 + 2 * d1) % 0xF6,
                d2 xor (file[14].toInt() and 0xFF),
                d0 xor (file[12].toInt() and 0xFF),
                (d0 + d2 - d1) and 0xFF,
            ).map { if (it == 0) 1 else it }
            val password = ByteArray(dynamic.size) { dynamic[it].toByte() } + kind.staticSalt()
            val digest = wolfSha512Hex(password).toByteArray(Charsets.US_ASCII)
            WolfAes(digest.copyOfRange(12, 28), digest.copyOfRange(73, 89))
                .apply(file, 20, 20 + aesSize)
            val indices = kind.seedIndices()
            val seed = (0x0B shl 24) or
                ((file[indices[0]].toInt() and 0xFF) shl 16) or
                ((file[indices[1]].toInt() and 0xFF) shl 8) or
                (file[indices[2]].toInt() and 0xFF)
            var rn = seed
            rn = rn xor (rn shl 11)
            rn = rn xor (rn ushr 19)
            rn = rn xor (rn shl 7)
            for (i in 10 until file.size) {
                val v1 = (((rn shl 15) xor rn) shr 21) xor (rn shl 15) xor rn
                rn = (v1 shl 9) xor v1
                file[i] = (file[i].toInt() xor (rn % 0xF9)).toByte()
            }

            val candidates = ProProtection.candidates(file, kind)
            val expected = kind.magic(true) + content()
            assertTrue(kind.name, candidates[0].data.contentEquals(expected))
            assertEquals(0, candidates[0].projectSeed)
        }
    }

    @Test
    fun mt19937MatchesReferenceSequence() {
        val mt = Mt19937(5489)
        assertEquals(3499211612L, mt.next().toUInt().toLong())
        assertEquals(581869302L, mt.next().toUInt().toLong())
        assertEquals(3890346734L, mt.next().toUInt().toLong())
    }

    @Test
    fun projectXorIsAnInvolution() {
        val data = "project sidecar".toByteArray(Charsets.US_ASCII)
        val original = data.copyOf()
        ProProtection.xorProject(data, 0)
        assertFalse(data.contentEquals(original))
        ProProtection.xorProject(data, 0)
        assertTrue(data.contentEquals(original))
    }
}

class WolfxTest {
    private fun staticBlob(key: ByteArray): ByteArray {
        val blob = ByteArray(64) { 0xAA.toByte() }
        var dynamic = 0xBE
        for ((i, k) in key.withIndex()) {
            val slot = i % 64
            val mixed = ((blob[slot].toInt() and 0xFF) xor (k.toInt() and 0xFF)) + dynamic
            blob[slot] = ((mixed shl 3) or (mixed ushr 5)).toByte()
            dynamic = (k.toInt() and 0xFF) xor ((0xB3 * dynamic) and 0xFF)
        }
        repeat(5) {
            for (j in 0 until 64) {
                val value = (blob[(j + 13) % 64].toInt() and 0xFF) +
                    ((blob[j].toInt() and 0xFF) xor (blob[(j + 7) % 64].toInt() and 0xFF))
                blob[j] = ((value ushr 7) or (value shl 1)).toByte()
            }
        }
        for (j in blob.indices) if (blob[j].toInt() == 0) blob[j] = 1
        return blob
    }

    private fun fnv1(data: ByteArray): Int {
        var hash = 0x811C9DC5.toInt()
        for (byte in data) hash = 0x01000193 * (hash xor (byte.toInt() and 0xFF))
        return hash
    }

    private fun encrypt(
        plain: ByteArray,
        key: String,
        stringIndex: Int,
        string: String,
        intIndex: Int,
        intValue: Int,
    ): ByteArray {
        val blobStatic = staticBlob(key.toByteArray(Charsets.UTF_8))
        val dataOffset = 512 + (blobStatic[0].toInt() and 0xFF) + (blobStatic[1].toInt() and 0xFF)
        val data = ByteArray(dataOffset + plain.size)
        "WOLFX".toByteArray().copyInto(data)
        byteArrayOf(1, 2, 3, 4).copyInto(data, 5)
        var seed = fnv1(blobStatic) xor 0x01020304
        for (byte in blobStatic) seed = seed xor (byte.toInt() and 0xFF)
        val blob = ByteArray(256)
        for (i in blob.indices) {
            seed = seed * 1664525 + 1013904223
            blob[i] = seed.toByte()
        }
        val stringHash = fnv1(string.toByteArray(Charsets.UTF_8))
        val intPart = intIndex xor ((stringHash and 0xFFFF0000.toInt()) ushr 8) xor
            (stringHash and 0xFFFF)
        val header = byteArrayOf(
            (stringIndex ushr 8).toByte(), stringIndex.toByte(),
            (intPart ushr 16).toByte(), (intPart ushr 8).toByte(), intPart.toByte(),
        )
        for (i in 0 until 5) data[10 + i] = (header[i].toInt() xor blob[i].toInt()).toByte()
        val modVal = byteArrayOf(
            (intIndex ushr 16).toByte(), (intIndex ushr 8).toByte(), intIndex.toByte(),
        )
        val intMod = if (intValue == 0) {
            ByteArray(4)
        } else {
            val mixed = (intValue shl 13) xor (73244475 * intValue)
            byteArrayOf(
                (mixed ushr 24).toByte(), (mixed ushr 16).toByte(),
                (mixed ushr 8).toByte(), mixed.toByte(),
            )
        }
        val stringBytes = string.toByteArray(Charsets.UTF_8)
        for (i in blob.indices) {
            val stringByte = if (stringBytes.isEmpty()) 0 else stringBytes[i % stringBytes.size].toInt()
            blob[i] = (blob[i].toInt() xor header[i % 2].toInt() xor stringByte xor
                intMod[i and 3].toInt() xor modVal[i % 3].toInt()).toByte()
        }
        val last = plain.size - 1
        for (i in 0 until 5) {
            data[15 + i] = (plain[last * i / 4].toInt() xor blob[5 + i].toInt()).toByte()
        }
        for ((i, byte) in plain.withIndex()) {
            val index = dataOffset + i
            data[index] = (byte.toInt() xor blob[(index - 10) % 256].toInt()).toByte()
        }
        return data
    }

    @Test
    fun decryptsAWolfxPayloadWithKeyAndVariables() {
        val plain = ByteArray(5000) { (it * 31 % 251).toByte() }
        val data = encrypt(plain, "sample-key", 12, "sample-string", 345, 6789)
        val decrypted = Wolfx.decrypt(
            data, "sample-key",
            { if (it == 12) "sample-string" else "" },
            { if (it == 345) 6789 else 0 },
        )
        assertTrue(plain.contentEquals(decrypted))
        assertNull(Wolfx.decrypt(data, "other", { "sample-string" }, { 6789 }))
        assertNull(Wolfx.decrypt(data, "sample-key", { "" }, { 6789 }))
    }

    @Test
    fun decryptsWithTheEmptyKey() {
        val plain = "sample payload bytes for the empty key".repeat(40).toByteArray()
        val data = encrypt(plain, "", 10_000, "", 1_000_000, 0)
        assertTrue(plain.contentEquals(Wolfx.decrypt(data, "", { "" }, { 0 })))
        assertFalse(Wolfx.isWolfx("PNG....".toByteArray()))
        assertNull(Wolfx.decrypt("short".toByteArray(), "", { "" }, { 0 }))
    }

    @Test
    fun fileKeysWinOverFolderKeys() {
        val keys = WolfxKeys()
        assertEquals("", keys.keyFor("Picture/sample.png.wolfx"))
        keys.set("Data/Picture/", "folder")
        keys.set("Data/Picture/sample.png", "file")
        assertEquals("file", keys.keyFor("Picture/sample.png.wolfx"))
        assertEquals("folder", keys.keyFor("picture/other.png.wolfx"))
        assertEquals("", keys.keyFor("Sound/sample.ogg.wolfx"))
        keys.clear()
        assertTrue(keys.isEmpty())
    }
}

class TileSetDataTest {

    @Test
    fun parses1xTilesetWith7AutotileSlots() {
        // Revision 0xD0: 1 base sheet + 7 autotiles (8 palette cells).
        val out = ByteArrayOutputStream()
        out.write(WolfFixture.coreMagic())
        out.write(0x00) // v2
        out.write(byteArrayOf('F'.code.toByte(), 'M'.code.toByte(), 0))
        out.write(0xD0)
        WolfFixture.writeU4(out, 1)
        out.write(WolfFixture.sjisString("dungeon"))
        out.write(WolfFixture.sjisString("BasicData/TileSet.png"))
        repeat(7) { out.write(WolfFixture.sjisString("")) }
        out.write(0xFF)
        WolfFixture.writeU4(out, 16)
        repeat(16) { out.write(0) }
        out.write(0xFF)
        WolfFixture.writeU4(out, 16)
        repeat(16) { out.write(byteArrayOf(0, 0, 0, 0)) }
        out.write(WolfContainer.FOOTER_TILESET)
        val parsed = TileSetData.parse(out.toByteArray())
        assertEquals(1, parsed.tilesets.size)
        assertEquals(7, parsed.tilesets[0].autoTileFiles.size)
        assertEquals(16, parsed.tilesets[0].tilePassability.size)
    }
}

class TileSetDataCfTest {

    @Test
    fun parsesCfTilesetWithSingleBytePassability() {
        val out = ByteArrayOutputStream()
        out.write(WolfFixture.coreMagic())
        out.write(0x00) // v2
        out.write(byteArrayOf('F'.code.toByte(), 'M'.code.toByte(), 0))
        out.write(0xCF)
        WolfFixture.writeU4(out, 1)
        out.write(WolfFixture.sjisString("dungeon"))
        out.write(WolfFixture.sjisString("MapChipSet/base.png"))
        repeat(7) { out.write(WolfFixture.sjisString("")) }
        out.write(0xFF)
        WolfFixture.writeU4(out, 16)
        repeat(16) { out.write(0) }
        out.write(0xFF)
        WolfFixture.writeU4(out, 16)
        repeat(16) { out.write(0x0F) }
        out.write(WolfContainer.FOOTER_TILESET)
        val parsed = TileSetData.parse(out.toByteArray())
        assertEquals(7, parsed.tilesets[0].autoTileFiles.size)
        assertEquals(16, parsed.tilesets[0].tilePassability.size)
        assertTrue(parsed.tilesets[0].tilePassability[0].downwardsNotPassable)
    }
}

class DataBaseDatAlphaTest {

    @Test
    fun parses1xDatabaseWithBareTypes() {
        // Revision 0xC0 types are bare bodies; the first may carry a
        // 0xFFFFFFFF word instead of the later sub-header and method.
        val out = ByteArrayOutputStream()
        out.write(WolfFixture.coreMagic())
        out.write(0x00) // v2
        out.write(byteArrayOf('F'.code.toByte(), 'M'.code.toByte(), 0))
        out.write(WolfContainer.FOOTER_V1)
        WolfFixture.writeU4(out, 2)
        WolfFixture.writeU4(out, 0xFFFFFFFFL)
        WolfFixture.writeU4(out, 2)
        WolfFixture.writeU4(out, 1000)
        WolfFixture.writeU4(out, 2000)
        WolfFixture.writeU4(out, 1)
        out.write(WolfFixture.s4(7))
        out.write(WolfFixture.sjisString("x"))
        WolfFixture.writeU4(out, 1)
        WolfFixture.writeU4(out, 2000)
        WolfFixture.writeU4(out, 1)
        out.write(WolfFixture.sjisString("y"))
        out.write(WolfContainer.FOOTER_V1)
        val parsed = DataBaseDat.parse(out.toByteArray())
        assertEquals(2, parsed.types.size)
        assertEquals(7, parsed.types[0].entries[0].numbers[0])
        assertEquals("x", parsed.types[0].entries[0].strings[0])
        assertEquals("y", parsed.types[1].entries[0].strings[0])
    }
}

class CommonEventDatTest {

    @Test
    fun retainsArgumentCountsDefaultsAndReturnIndex() {
        val out = ByteArrayOutputStream()
        out.write(WolfFixture.coreMagic())
        out.write(0x55)
        out.write(byteArrayOf('F'.code.toByte(), 'C'.code.toByte(), 0))
        out.write(0xCE)
        WolfFixture.writeU4(out, 1)
        out.write(0x8E)
        WolfFixture.writeU4(out, 7)
        out.write(0x21)
        WolfFixture.writeU4(out, 2_000_010)
        out.write(WolfFixture.s4(-3))
        out.write(2)
        out.write(1)
        out.write(WolfFixture.wolfString("conditional"))
        WolfFixture.writeU4(out, 0)
        out.write(byteArrayOf(1, 0, 0, 0, 0))
        out.write(WolfFixture.wolfString(""))
        out.write(0x8F)
        WolfFixture.writeU4(out, 0)
        WolfFixture.writeU4(out, 0)
        WolfFixture.writeU4(out, 0)
        WolfFixture.writeU4(out, 0)
        WolfFixture.writeU4(out, 2)
        out.write(WolfFixture.s4(10))
        out.write(WolfFixture.s4(20))
        out.write(0x90)
        WolfFixture.writeU4(out, 0)
        repeat(100) { out.write(WolfFixture.wolfString("")) }
        out.write(0x91)
        out.write(ByteArray(5))
        out.write(0x92)
        out.write(WolfFixture.wolfString(""))
        out.write(WolfFixture.s4(10))
        out.write(0x92)
        out.write(0x8F)

        val event = CommonEventDat.parse(out.toByteArray()).events.single()
        assertEquals(1, event.runCondition)
        assertEquals(2, event.conditionOperator)
        assertEquals(2_000_010, event.conditionVariableRaw)
        assertEquals(-3, event.conditionValue)
        assertEquals(2, event.numberArgCount)
        assertEquals(1, event.stringArgCount)
        assertEquals(listOf(10, 20), event.numericArgDefaults)
        assertEquals(10, event.returnSelfIndex)
    }

    @Test
    fun parsesAlphaEventWithoutColourTail() {
        // Alpha records end after the numeric defaults with 0x8F: no
        // colour, cself names or return block.
        val out = ByteArrayOutputStream()
        out.write(WolfFixture.coreMagic())
        out.write(0x00) // v2
        out.write(byteArrayOf('F'.code.toByte(), 'C'.code.toByte(), 0))
        out.write(0x8F)
        WolfFixture.writeU4(out, 2)
        for ((id, title) in listOf(0 to "first", 1 to "second")) {
            out.write(0x8E)
            WolfFixture.writeU4(out, id.toLong())
            out.write(0x20)
            WolfFixture.writeU4(out, 9_000_007)
            WolfFixture.writeU4(out, 0)
            out.write(1)
            out.write(0)
            out.write(WolfFixture.sjisString(title))
            WolfFixture.writeU4(out, 0) // no commands
            out.write(byteArrayOf(1, 0, 0, 0, 0))
            out.write(WolfFixture.sjisString(""))
            out.write(0x8F)
            repeat(4) { WolfFixture.writeU4(out, 0) }
            WolfFixture.writeU4(out, 5)
            repeat(5) { out.write(WolfFixture.s4(0)) }
            out.write(0x8F)
        }
        out.write(0x8F)
        val parsed = CommonEventDat.parse(out.toByteArray())
        assertEquals(2, parsed.events.size)
        assertEquals("second", parsed.events[1].title)
        assertEquals(-1, parsed.events[0].returnSelfIndex)
        assertEquals(listOf(0, 0, 0, 0, 0), parsed.events[0].numericArgDefaults)
    }

    @Test
    fun parsesOldestAlphaEventEndingAtTheMemo() {
        // The oldest alpha records end at the memo with a 0x8E
        // terminator and carry no argument metadata.
        val out = ByteArrayOutputStream()
        out.write(WolfFixture.coreMagic())
        out.write(0x00) // v2
        out.write(byteArrayOf('F'.code.toByte(), 'C'.code.toByte(), 0))
        out.write(0x8F)
        WolfFixture.writeU4(out, 2)
        for ((id, title) in listOf(0 to "first", 1 to "second")) {
            out.write(0x8E)
            WolfFixture.writeU4(out, id.toLong())
            out.write(0x20)
            WolfFixture.writeU4(out, 2_000_000)
            WolfFixture.writeU4(out, 0)
            out.write(1)
            out.write(0)
            out.write(WolfFixture.sjisString(title))
            WolfFixture.writeU4(out, 0) // no commands
            out.write(byteArrayOf(1, 0, 0, 0, 0))
            out.write(WolfFixture.sjisString(""))
            out.write(0x8E) // terminator
        }
        out.write(0x8F)
        val parsed = CommonEventDat.parse(out.toByteArray())
        assertEquals(2, parsed.events.size)
        assertEquals("second", parsed.events[1].title)
        assertEquals(-1, parsed.events[0].returnSelfIndex)
        assertTrue(parsed.events[0].numericArgDefaults.isEmpty())
    }
}
