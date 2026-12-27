package io.github.gdlbo.makerplay.runtime.wolf

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Face-name reading for the fonts `Game.dat` names. */
class WolfFontsTest {

    /** Minimal sfnt with one `name` table holding a family record. */
    private fun font(family: String): ByteArray {
        val text = family.toByteArray(Charsets.UTF_16BE)
        // name table: format, count, storage offset, one record, storage.
        val name = ByteArray(6 + 12 + text.size)
        fun put16(bytes: ByteArray, offset: Int, value: Int) {
            bytes[offset] = (value ushr 8).toByte()
            bytes[offset + 1] = value.toByte()
        }
        put16(name, 2, 1)
        put16(name, 4, 18)
        put16(name, 6, 3) // platform: Windows
        put16(name, 8, 1) // encoding: Unicode BMP
        put16(name, 10, 0x0409)
        put16(name, 12, 1) // name id: family
        put16(name, 14, text.size)
        put16(name, 16, 0)
        text.copyInto(name, 18)
        // sfnt header plus one table record pointing at the name table.
        val font = ByteArray(12 + 16 + name.size)
        put16(font, 4, 1)
        "name".toByteArray(Charsets.US_ASCII).copyInto(font, 12)
        val tableOffset = 28
        font[20] = (tableOffset ushr 24).toByte()
        font[21] = (tableOffset ushr 16).toByte()
        font[22] = (tableOffset ushr 8).toByte()
        font[23] = tableOffset.toByte()
        font[24] = (name.size ushr 24).toByte()
        font[25] = (name.size ushr 16).toByte()
        font[26] = (name.size ushr 8).toByte()
        font[27] = name.size.toByte()
        name.copyInto(font, tableOffset)
        return font
    }

    @Test
    fun readsTheFamilyName() {
        assertEquals(
            listOf(listOf("Sample Gothic")),
            WolfFonts.faceNames(font("Sample Gothic")),
        )
    }

    @Test
    fun readsEveryFaceOfACollection() {
        val first = font("Sample Gothic")
        val second = font("Sample Mincho")
        val header = 12 + 8
        val ttc = ByteArray(header + first.size + second.size)
        "ttcf".toByteArray(Charsets.US_ASCII).copyInto(ttc, 0)
        ttc[11] = 2 // face count
        fun put32(offset: Int, value: Int) {
            ttc[offset] = (value ushr 24).toByte()
            ttc[offset + 1] = (value ushr 16).toByte()
            ttc[offset + 2] = (value ushr 8).toByte()
            ttc[offset + 3] = value.toByte()
        }
        put32(12, header)
        put32(16, header + first.size)
        // Face table offsets are absolute; shift the name table pointer.
        first.copyInto(ttc, header)
        second.copyInto(ttc, header + first.size)
        put32(header + 20, header + 28)
        put32(header + first.size + 20, header + first.size + 28)
        val names = WolfFonts.faceNames(ttc)
        assertEquals(2, names.size)
        assertTrue("Sample Gothic" in names[0])
        assertTrue("Sample Mincho" in names[1])
    }

    @Test
    fun garbageHasNoNames() {
        assertEquals(emptyList<List<String>>(), WolfFonts.faceNames(byteArrayOf(1, 2, 3)))
    }
}
