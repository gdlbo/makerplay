package io.github.gdlbo.makerplay.wolfformat

/**
 * `.wolfx` encrypted media files (Pro 3.50+).
 *
 * A wolfx file starts with the `WOLFX` magic. The payload sits at a
 * key-dependent offset and is XORed with a 256-byte blob derived from
 * the decryption key plus, optionally, the current value of one string
 * variable and one numeric variable named by indices in the header.
 * Games set keys with the ProFeature event command (opcode 1000,
 * subcommand 7); an empty key is always tried as a fallback.
 */
object Wolfx {
    fun isWolfx(data: ByteArray): Boolean =
        data.size >= 20 && data.copyOfRange(0, 5).contentEquals("WOLFX".toByteArray())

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
        for (j in blob.indices) {
            if (blob[j].toInt() == 0) blob[j] = 1
        }
        return blob
    }

    private fun fnv1(data: ByteArray): Int {
        var hash = 0x811C9DC5.toInt()
        for (byte in data) {
            hash = 0x01000193 * (hash xor (byte.toInt() and 0xFF))
        }
        return hash
    }

    /**
     * Decrypts a wolfx payload. [stringValue]/[intValue] resolve the
     * variable indices stored in the header to their current values.
     * Returns null when the file is not wolfx, the key is wrong (the
     * embedded checksum does not match), or the file is truncated.
     */
    fun decrypt(
        data: ByteArray,
        key: String,
        stringValue: (Int) -> String,
        intValue: (Int) -> Int,
    ): ByteArray? {
        if (!isWolfx(data)) return null
        val blobStatic = staticBlob(key.toByteArray(Charsets.UTF_8))
        val dataOffset = 512 + (blobStatic[0].toInt() and 0xFF) + (blobStatic[1].toInt() and 0xFF)
        if (data.size <= dataOffset) return null
        var seed = fnv1(blobStatic) xor
            ((data[5].toInt() and 0xFF) shl 24) xor
            ((data[6].toInt() and 0xFF) shl 16) xor
            ((data[7].toInt() and 0xFF) shl 8) xor
            (data[8].toInt() and 0xFF)
        for (byte in blobStatic) seed = seed xor (byte.toInt() and 0xFF)
        val blob = ByteArray(256)
        for (i in blob.indices) {
            seed = seed * 1664525 + 1013904223
            blob[i] = seed.toByte()
        }
        val header = ByteArray(5) { (data[10 + it].toInt() xor blob[it].toInt()).toByte() }
        val stringIndex =
            ((header[0].toInt() and 0xFF) shl 8) or (header[1].toInt() and 0xFF)
        val string = if (stringIndex < 10_000) stringValue(stringIndex) else ""
        val stringHash = fnv1(string.toByteArray(Charsets.UTF_8))
        val intPart = ((header[2].toInt() and 0xFF) shl 16) or
            ((header[3].toInt() and 0xFF) shl 8) or (header[4].toInt() and 0xFF)
        val intIndex = ((stringHash and 0xFFFF0000.toInt()) ushr 8) xor
            (stringHash and 0xFFFF) xor intPart
        val intVal = if (intIndex in 0 until 1_000_000) intValue(intIndex) else 0
        val modVal = byteArrayOf(
            (intIndex ushr 16).toByte(),
            (intIndex ushr 8).toByte(),
            intIndex.toByte(),
        )
        val intMod = if (intVal == 0) {
            ByteArray(4)
        } else {
            val mixed = (intVal shl 13) xor (73244475 * intVal)
            byteArrayOf(
                (mixed ushr 24).toByte(),
                (mixed ushr 16).toByte(),
                (mixed ushr 8).toByte(),
                mixed.toByte(),
            )
        }
        val stringBytes = string.toByteArray(Charsets.UTF_8)
        for (i in blob.indices) {
            val stringByte = if (stringBytes.isEmpty()) 0 else stringBytes[i % stringBytes.size].toInt()
            blob[i] = (blob[i].toInt() xor header[i % 2].toInt() xor stringByte xor
                intMod[i and 3].toInt() xor modVal[i % 3].toInt()).toByte()
        }
        fun plainAt(index: Int): Int = data[index].toInt() xor blob[(index - 10) % 256].toInt()
        val last = data.size - dataOffset - 1
        for (i in 0 until 5) {
            if (plainAt(dataOffset + last * i / 4) != plainAt(15 + i)) return null
        }
        return ByteArray(data.size - dataOffset) { plainAt(dataOffset + it).toByte() }
    }
}

/**
 * Keys registered by ProFeature subcommand 7. A path ending in `/`
 * covers every file under that folder; a file-specific key wins over
 * a folder key, and the empty key is the fallback.
 */
class WolfxKeys {
    private val files = HashMap<String, String>()
    private val folders = HashMap<String, String>()

    fun set(path: String, key: String) {
        val normalized = normalize(path)
        if (normalized.endsWith("/")) {
            folders[normalized.dropLast(1)] = key
        } else {
            files[normalized] = key
        }
    }

    fun clear() {
        files.clear()
        folders.clear()
    }

    fun isEmpty(): Boolean = files.isEmpty() && folders.isEmpty()

    /** The key registered for [path], or the empty fallback key. */
    fun keyFor(path: String): String {
        val normalized = normalize(path)
        files[normalized]?.let { return it }
        // The editor lets authors omit the `.wolfx` extension.
        files[normalized.removeSuffix(".wolfx")]?.let { return it }
        var best: Map.Entry<String, String>? = null
        for (entry in folders) {
            val current = best
            if (normalized.startsWith(entry.key) &&
                normalized.getOrNull(entry.key.length) == '/' &&
                (current == null || entry.key.length > current.key.length)
            ) {
                best = entry
            }
        }
        return best?.value ?: ""
    }

    private fun normalize(path: String): String {
        var result = path.trim().replace('\\', '/').trimStart('/')
        if (result.length >= 5 && result.substring(0, 5).equals("Data/", ignoreCase = true)) {
            result = result.substring(5)
        }
        return result.lowercase()
    }
}
