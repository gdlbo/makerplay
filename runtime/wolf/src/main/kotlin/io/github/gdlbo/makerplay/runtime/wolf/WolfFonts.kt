package io.github.gdlbo.makerplay.runtime.wolf

import android.graphics.Typeface
import android.graphics.fonts.Font
import android.graphics.fonts.FontFamily
import io.github.gdlbo.makerplay.wolfformat.GameDataSource
import io.github.gdlbo.makerplay.wolfformat.GameDat
import java.io.File
import java.nio.ByteBuffer

/**
 * Main and sub-font (`\font[1]`..`\font[3]`) typefaces for a deployment.
 *
 * `Game.dat` declares font *face* names, not file names. The editor
 * loads font files shipped in `Data/` or beside `Game.exe` and
 * otherwise uses the named system font, falling back to a default
 * face when the name is unknown; here an unmatched slot keeps the
 * main typeface, and an unmatched main font keeps the platform
 * default the overlay already drew with.
 */
object WolfFonts {

    @Volatile
    private var cache: Triple<GameDataSource, String, List<Typeface?>>? = null

    /**
     * Typefaces for slots 0..3 (main, sub 1-3); null keeps the
     * caller's paint typeface for that slot.
     */
    fun typefaces(source: GameDataSource, project: GameDat): List<Typeface?> {
        val names = listOf(project.mainFont) + project.subFonts
        val key = names.joinToString("\u0000")
        cache?.let { (cachedSource, cachedKey, faces) ->
            if (cachedSource === source && cachedKey == key) return faces
        }
        val candidates = ArrayList<Candidate>()
        for (dir in listOf("Data", "")) {
            for (name in runCatching { source.list(dir) }.getOrDefault(emptyList())) {
                if (!isFontFile(name)) continue
                val path = if (dir.isEmpty()) name else "$dir/$name"
                val bytes = runCatching { source.read(path) }.getOrNull() ?: continue
                candidates += Candidate(name.substringBeforeLast('.'), bytes, null)
            }
        }
        val systemDir = File("/system/fonts")
        systemDir.listFiles()
            ?.filter { it.isFile && isFontFile(it.name) }
            ?.sortedBy { it.name }
            ?.forEach { file ->
                candidates += Candidate(file.nameWithoutExtension, null, file)
            }
        val faces = names.map { wanted -> findFace(candidates, wanted) }
        cache = Triple(source, key, faces)
        return faces
    }

    private class Candidate(
        val stem: String,
        val bytes: ByteArray?,
        val file: File?,
    ) {
        val faceNames: List<List<String>> by lazy {
            val data = bytes ?: runCatching { file!!.readBytes() }.getOrNull()
            if (data == null) emptyList() else faceNames(data)
        }

        fun typeface(index: Int): Typeface? = runCatching {
            val font = if (bytes != null) {
                Font.Builder(ByteBuffer.wrap(bytes)).setTtcIndex(index).build()
            } else {
                Font.Builder(file!!).setTtcIndex(index).build()
            }
            Typeface.CustomFallbackBuilder(FontFamily.Builder(font).build()).build()
        }.getOrNull()
    }

    private fun findFace(candidates: List<Candidate>, wanted: String): Typeface? {
        val name = wanted.trim()
        if (name.isEmpty()) return null
        for (candidate in candidates) {
            candidate.faceNames.forEachIndexed { index, names ->
                if (names.any { it.equals(name, ignoreCase = true) }) {
                    return candidate.typeface(index)
                }
            }
        }
        // A file whose stem spells the declared name also counts.
        for (candidate in candidates) {
            if (candidate.stem.equals(name, ignoreCase = true)) {
                return candidate.typeface(0)
            }
        }
        return null
    }

    private fun isFontFile(name: String): Boolean {
        val lower = name.lowercase()
        return lower.endsWith(".ttf") || lower.endsWith(".ttc") ||
            lower.endsWith(".otf")
    }

    /**
     * Family/full/PostScript names per face in a font file (one entry
     * per `.ttc` face), read from the `name` table. Empty when the
     * bytes are not a font.
     */
    internal fun faceNames(data: ByteArray): List<List<String>> {
        fun u16(offset: Int): Int =
            if (offset + 2 <= data.size) {
                ((data[offset].toInt() and 0xFF) shl 8) or
                    (data[offset + 1].toInt() and 0xFF)
            } else {
                -1
            }

        fun u32(offset: Int): Long =
            if (offset + 4 <= data.size) {
                ((data[offset].toLong() and 0xFF) shl 24) or
                    ((data[offset + 1].toLong() and 0xFF) shl 16) or
                    ((data[offset + 2].toLong() and 0xFF) shl 8) or
                    (data[offset + 3].toLong() and 0xFF)
            } else {
                -1L
            }

        fun tag(offset: Int): String =
            if (offset + 4 <= data.size) {
                String(data, offset, 4, Charsets.US_ASCII)
            } else {
                ""
            }

        fun namesAt(faceOffset: Int): List<String> {
            val tableCount = u16(faceOffset + 4)
            if (tableCount !in 1..256) return emptyList()
            var nameOffset = -1
            for (i in 0 until tableCount) {
                val record = faceOffset + 12 + i * 16
                if (tag(record) == "name") {
                    nameOffset = u32(record + 8).toInt()
                    break
                }
            }
            if (nameOffset < 0) return emptyList()
            val count = u16(nameOffset + 2)
            val storage = nameOffset + u16(nameOffset + 4)
            if (count !in 0..1024 || storage < nameOffset) return emptyList()
            val names = LinkedHashSet<String>()
            for (i in 0 until count) {
                val record = nameOffset + 6 + i * 12
                val platform = u16(record)
                val nameId = u16(record + 6)
                if (nameId !in intArrayOf(1, 4, 6, 16)) continue
                val length = u16(record + 8)
                val offset = storage + u16(record + 10)
                if (length <= 0 || offset < 0 || offset + length > data.size) continue
                val text = when (platform) {
                    // Unicode and Windows records store UTF-16BE.
                    0, 3 -> runCatching {
                        String(data, offset, length, Charsets.UTF_16BE)
                    }.getOrNull()
                    // Macintosh records are close enough to ASCII for
                    // the family names games declare.
                    1 -> String(data, offset, length, Charsets.US_ASCII)
                    else -> null
                }?.trim().orEmpty()
                if (text.isNotEmpty()) names += text
            }
            return names.toList()
        }

        if (data.size < 12) return emptyList()
        return if (tag(0) == "ttcf") {
            val count = u32(8).toInt()
            if (count !in 1..64) {
                emptyList()
            } else {
                (0 until count).map { namesAt(u32(12 + it * 4).toInt()) }
            }
        } else {
            listOf(namesAt(0))
        }
    }
}
