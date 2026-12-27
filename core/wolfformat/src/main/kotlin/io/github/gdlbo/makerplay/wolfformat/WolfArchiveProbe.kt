package io.github.gdlbo.makerplay.wolfformat

import java.io.File
import java.io.RandomAccessFile

/**
 * Import-time recognition of `.wolf` archives the Rust reader can open.
 *
 * This is a header probe, not a full decode: the importer module cannot
 * load the native library, so it validates the container family and crypt
 * version and leaves table/entry decoding to the runtime. A corrupt archive
 * with a plausible header can therefore import and fail at launch with the
 * reader's error instead of being rejected here.
 */
object WolfArchiveProbe {

    private val PRO_KEY_ARCHIVE_NAMES =
        setOf("game", "list", "data2", "gamefile", "basicdata2")

    /** Crypt versions the Rust reader implements (classic/modern/ChaCha/Pro). */
    private val SUPPORTED_CRYPT_VERSIONS =
        setOf(0, 100, 200, 300, 314, 331, 350, 1000, 1010, 1020)

    /** Modern archives XOR their header address fields, so only the crypt version is checkable. */
    private val MODERN_CRYPT_VERSIONS = setOf(331, 350, 1010, 1020)

    private const val MAX_TABLE_BYTES = 256L * 1024 * 1024

    /** Known legacy (DX3-DX6) key sources for WOLF 1.x / 2.01 / 2.10 / 2.20. */
    private val LEGACY_KEY_SOURCES = listOf(
        // The 1.x default key string, repeated to 12 bytes.
        intArrayOf(0x3d, 0x47, 0x52, 0x55, 0x36, 0x2b, 0x34, 0x66, 0x3d, 0x47, 0x52, 0x55),
        intArrayOf(0x0f, 0x53, 0xe1, 0x3e, 0x04, 0x37, 0x12, 0x17, 0x60, 0x0f, 0x53, 0xe1),
        intArrayOf(0x4c, 0xd9, 0x2a, 0xb7, 0x28, 0x9b, 0xac, 0x07, 0x3e, 0x77, 0xec, 0x4c),
        intArrayOf(0x38, 0x50, 0x40, 0x28, 0x72, 0x4f, 0x21, 0x70, 0x3b, 0x73, 0x35, 0x38),
    )

    fun isProKeyArchiveName(fileName: String): Boolean {
        val stem = fileName.substringBeforeLast('.', fileName).lowercase()
        val extension = fileName.substringAfterLast('.', "").lowercase()
        return extension == "wolf" && stem in PRO_KEY_ARCHIVE_NAMES
    }

    /**
     * Returns null when [file] is a recognized archive (or a Pro key archive
     * with sibling data archives), otherwise a short rejection reason.
     */
    fun probe(file: File, hasSiblingDataArchive: Boolean): String? {
        if (!file.isFile) return "not a file"
        if (isProKeyArchiveName(file.name) && hasSiblingDataArchive) return null
        val header = ByteArray(64)
        val read = RandomAccessFile(file, "r").use { it.read(header) }
        if (read < 28) return "archive is too small"
        if (header[0] == 'D'.code.toByte() && header[1] == 'X'.code.toByte() &&
            u16(header, 2) == 8
        ) {
            return probeDx8(file, header)
        }
        return if (probeLegacy(file, header)) {
            null
        } else {
            "unsupported archive format or encryption key"
        }
    }

    private fun probeDx8(file: File, header: ByteArray): String? {
        val flags = u32(header, 44)
        val cryptVersion = (flags ushr 16).toInt()
        val noKey = flags and 0x1L != 0L
        if (!noKey && cryptVersion !in SUPPORTED_CRYPT_VERSIONS) {
            return "unsupported WOLF crypt version $cryptVersion"
        }
        val codePage = u32(header, 40)
        if (codePage !in setOf(0L, 932L, 1252L, 65001L)) {
            return "unsupported archive filename code page $codePage"
        }
        val headSize = u32(header, 4)
        if (headSize !in 1..MAX_TABLE_BYTES) return "DX8 table size is invalid"
        if (cryptVersion in MODERN_CRYPT_VERSIONS) return null
        val dataStart = u64(header, 8)
        val nameTableStart = u64(header, 16)
        val fileTableStart = u64(header, 24)
        val directoryTableStart = u64(header, 32)
        if (dataStart != 64L || nameTableStart < 64 || nameTableStart > file.length() ||
            fileTableStart < 4 || fileTableStart > directoryTableStart ||
            directoryTableStart > headSize
        ) {
            return "DX8 header addresses are invalid"
        }
        return null
    }

    private fun probeLegacy(file: File, header: ByteArray): Boolean {
        for (source in LEGACY_KEY_SOURCES) {
            val key = legacyKey(source)
            val plain = ByteArray(header.size) { index ->
                (header[index].toInt() xor key[index % 12]).toByte()
            }
            if (plain[0] != 'D'.code.toByte() || plain[1] != 'X'.code.toByte()) continue
            val version = u16(plain, 2)
            val valid = when (version) {
                6 -> legacyAddressesValid(
                    file,
                    headSize = u32(plain, 4),
                    dataStart = u64(plain, 8),
                    nameTableStart = u64(plain, 16),
                    fileTableStart = u64(plain, 24),
                    directoryTableStart = u64(plain, 32),
                    headerSize = 48,
                )
                in 3..5 -> legacyAddressesValid(
                    file,
                    headSize = u32(plain, 4),
                    dataStart = u32(plain, 8),
                    nameTableStart = u32(plain, 12),
                    fileTableStart = u32(plain, 16),
                    directoryTableStart = u32(plain, 20),
                    headerSize = if (version == 3) 24 else 28,
                )
                else -> false
            }
            if (valid) return true
        }
        return false
    }

    private fun legacyAddressesValid(
        file: File,
        headSize: Long,
        dataStart: Long,
        nameTableStart: Long,
        fileTableStart: Long,
        directoryTableStart: Long,
        headerSize: Long,
    ): Boolean =
        dataStart == headerSize &&
            headSize in 1..MAX_TABLE_BYTES &&
            nameTableStart >= headerSize &&
            nameTableStart + headSize <= file.length() &&
            fileTableStart >= 4 &&
            fileTableStart <= directoryTableStart &&
            directoryTableStart <= headSize

    private fun legacyKey(source: IntArray): IntArray {
        val key = source.copyOf()
        key[0] = key[0].inv() and 0xff
        key[1] = rotateRight8(key[1], 4)
        key[2] = key[2] xor 0x8a
        key[3] = rotateRight8(key[3], 4).inv() and 0xff
        key[4] = key[4].inv() and 0xff
        key[5] = key[5] xor 0xac
        key[6] = key[6].inv() and 0xff
        key[7] = rotateRight8(key[7], 3).inv() and 0xff
        key[8] = rotateRight8(key[8], 5)
        key[9] = key[9] xor 0x7f
        key[10] = rotateRight8(key[10], 4) xor 0xd6
        key[11] = key[11] xor 0xcc
        return key
    }

    private fun rotateRight8(value: Int, bits: Int): Int =
        ((value ushr bits) or (value shl (8 - bits))) and 0xff

    private fun u16(data: ByteArray, offset: Int): Int =
        (data[offset].toInt() and 0xff) or ((data[offset + 1].toInt() and 0xff) shl 8)

    private fun u32(data: ByteArray, offset: Int): Long =
        (0..3).fold(0L) { acc, index ->
            acc or ((data[offset + index].toLong() and 0xff) shl (8 * index))
        }

    private fun u64(data: ByteArray, offset: Int): Long =
        (0..7).fold(0L) { acc, index ->
            acc or ((data[offset + index].toLong() and 0xff) shl (8 * index))
        }
}
