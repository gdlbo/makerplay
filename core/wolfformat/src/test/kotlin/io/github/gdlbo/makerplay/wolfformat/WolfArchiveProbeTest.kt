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
