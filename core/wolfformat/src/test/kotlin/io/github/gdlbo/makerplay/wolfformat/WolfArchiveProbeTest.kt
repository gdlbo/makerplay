package io.github.gdlbo.makerplay.wolfformat

import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class WolfArchiveProbeTest {

    private fun dx8Header(cryptVersion: Int, modern: Boolean = false): ByteArray {
        val header = ByteArray(256)
        header[0] = 'D'.code.toByte()
        header[1] = 'X'.code.toByte()
        put16(header, 2, 8)
        put32(header, 4, 128) // head size
        if (!modern) {
            put64(header, 8, 64) // data start
            put64(header, 16, 128) // name table start
            put64(header, 24, 16) // file table start (relative)
            put64(header, 32, 64) // directory table start (relative)
        }
        put32(header, 40, 65001) // code page
        put32(header, 44, cryptVersion shl 16)
        return header
    }

    private fun writeArchive(name: String, bytes: ByteArray): File {
        val dir = Files.createTempDirectory("wolf-probe-test").toFile()
        return File(dir, name).also { it.writeBytes(bytes) }
    }

    @Test
    fun acceptsSupportedDx8CryptVersions() {
        for (crypt in listOf(0, 100, 200, 300, 314, 1000)) {
            val file = writeArchive("Data.wolf", dx8Header(crypt))
            assertNull("crypt $crypt", WolfArchiveProbe.probe(file, hasSiblingDataArchive = true))
        }
        for (crypt in listOf(331, 350, 1010, 1020)) {
            val file = writeArchive("Data.wolf", dx8Header(crypt, modern = true))
            assertNull("crypt $crypt", WolfArchiveProbe.probe(file, hasSiblingDataArchive = true))
        }
    }

    @Test
    fun rejectsUnknownCryptVersionAndGarbage() {
        val unknown = writeArchive("Data.wolf", dx8Header(777))
        assertNotNull(WolfArchiveProbe.probe(unknown, hasSiblingDataArchive = false))
        val garbage = writeArchive("Data.wolf", ByteArray(256) { 0x5a })
        assertNotNull(WolfArchiveProbe.probe(garbage, hasSiblingDataArchive = false))
    }

    @Test
    fun accepts1xLegacyDx3Archive() {
        // DX3 header encrypted with the 1.x default key source.
        val source = intArrayOf(
            0x3d, 0x47, 0x52, 0x55, 0x36, 0x2b, 0x34, 0x66,
            0x3d, 0x47, 0x52, 0x55,
        )
        val key = legacyKeyForTest(source)
        val plain = ByteArray(256)
        plain[0] = 'D'.code.toByte()
        plain[1] = 'X'.code.toByte()
        put16(plain, 2, 3)
        put32(plain, 4, 128) // head size
        put32(plain, 8, 24) // data start
        put32(plain, 12, 128) // name table start
        put32(plain, 16, 16) // file table start (relative)
        put32(plain, 20, 64) // directory table start (relative)
        val encrypted = ByteArray(plain.size) { index ->
            (plain[index].toInt() xor key[index % 12]).toByte()
        }
        val file = writeArchive("Sample.data", encrypted)
        assertNull(WolfArchiveProbe.probe(file, hasSiblingDataArchive = false))
    }

    private fun legacyKeyForTest(source: IntArray): IntArray {
        fun ror(value: Int, bits: Int) =
            ((value ushr bits) or (value shl (8 - bits))) and 0xff
        val key = source.copyOf()
        key[0] = key[0].inv() and 0xff
        key[1] = ror(key[1], 4)
        key[2] = key[2] xor 0x8a
        key[3] = ror(key[3], 4).inv() and 0xff
        key[4] = key[4].inv() and 0xff
        key[5] = key[5] xor 0xac
        key[6] = key[6].inv() and 0xff
        key[7] = ror(key[7], 3).inv() and 0xff
        key[8] = ror(key[8], 5)
        key[9] = key[9] xor 0x7f
        key[10] = ror(key[10], 4) xor 0xd6
        key[11] = key[11] xor 0xcc
        return key
    }

    @Test
    fun proKeyArchiveNeedsSiblingDataArchive() {
        val key = writeArchive("Game.wolf", ByteArray(256) { 0xa0.toByte() })
        assertNull(WolfArchiveProbe.probe(key, hasSiblingDataArchive = true))
        assertNotNull(WolfArchiveProbe.probe(key, hasSiblingDataArchive = false))
        assertTrue(WolfArchiveProbe.isProKeyArchiveName("BasicData2.wolf"))
    }

    private fun put16(data: ByteArray, offset: Int, value: Int) {
        data[offset] = (value and 0xff).toByte()
        data[offset + 1] = ((value shr 8) and 0xff).toByte()
    }

    private fun put32(data: ByteArray, offset: Int, value: Int) {
        for (index in 0..3) data[offset + index] = ((value shr (8 * index)) and 0xff).toByte()
    }

    private fun put64(data: ByteArray, offset: Int, value: Long) {
        for (index in 0..7) data[offset + index] = ((value shr (8 * index)) and 0xff).toByte()
    }
}
