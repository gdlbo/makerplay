package io.github.gdlbo.makerplay.runtime.wolf

import java.io.File

/**
 * Fields written by the field form of Save/Load Control (221/222): one
 * variable or string variable of a named save file, e.g. settings and
 * unlock flags in `Save/System.sav`. Stored apart from the game's own
 * save files so a shipped official save is never overwritten. Record
 * layout matches the Rust named-field store.
 */
internal object WolfNamedSaveFields {
    /** Stored value, or null when no record exists for this field. */
    fun readOrNull(root: File, name: String, field: Int): Int? {
        val file = fieldFile(root, name, field, "num") ?: return null
        val bytes = runCatching { file.readBytes() }.getOrNull() ?: return null
        if (bytes.size != 8 || !bytes.copyOfRange(0, 4).contentEquals(MAGIC)) return null
        return (bytes[4].toInt() and 0xFF) or ((bytes[5].toInt() and 0xFF) shl 8) or
            ((bytes[6].toInt() and 0xFF) shl 16) or ((bytes[7].toInt() and 0xFF) shl 24)
    }

    fun read(root: File, name: String, field: Int): Int = readOrNull(root, name, field) ?: 0

    fun write(root: File, name: String, field: Int, value: Int): Boolean {
        val file = fieldFile(root, name, field, "num") ?: return false
        return writeAtomic(
            file,
            MAGIC + byteArrayOf(
                value.toByte(), (value ushr 8).toByte(),
                (value ushr 16).toByte(), (value ushr 24).toByte(),
            ),
        )
    }

    /** Stored string, or null when no record exists for this field. */
    fun readStringOrNull(root: File, name: String, field: Int): String? {
        val file = fieldFile(root, name, field, "str") ?: return null
        val bytes = runCatching { file.readBytes() }.getOrNull() ?: return null
        if (bytes.size < 8 || bytes.size > MAX_STRING_BYTES + 8) return null
        if (!bytes.copyOfRange(0, 4).contentEquals(STRING_MAGIC)) return null
        val length = (bytes[4].toInt() and 0xFF) or ((bytes[5].toInt() and 0xFF) shl 8) or
            ((bytes[6].toInt() and 0xFF) shl 16) or ((bytes[7].toInt() and 0xFF) shl 24)
        if (length < 0 || length != bytes.size - 8) return null
        return bytes.copyOfRange(8, bytes.size).toString(Charsets.UTF_8)
    }

    fun readString(root: File, name: String, field: Int): String =
        readStringOrNull(root, name, field).orEmpty()

    fun writeString(root: File, name: String, field: Int, value: String): Boolean {
        val file = fieldFile(root, name, field, "str") ?: return false
        val bytes = value.toByteArray(Charsets.UTF_8)
        if (bytes.size > MAX_STRING_BYTES) return false
        val header = STRING_MAGIC + byteArrayOf(
            bytes.size.toByte(), (bytes.size ushr 8).toByte(),
            (bytes.size ushr 16).toByte(), (bytes.size ushr 24).toByte(),
        )
        return writeAtomic(file, header + bytes)
    }

    /**
     * Canonical save-file name both stores key on: `System.sav`,
     * `Data/Save/System.sav` and `Save/System.sav` are the same file.
     * Null for names that escape the save folder.
     */
    fun normalizeName(name: String): String? {
        var cleaned = name.replace('\\', '/').trim().trimStart('/')
        if (cleaned.startsWith("Data/", ignoreCase = true)) {
            cleaned = cleaned.substring(5)
        }
        cleaned = if (cleaned.startsWith("Save/", ignoreCase = true)) {
            "Save/" + cleaned.substring(5)
        } else {
            "Save/$cleaned"
        }
        if (cleaned.length > 100) return null
        val segments = cleaned.split('/')
        if (segments.size < 2 ||
            segments.any { it.isEmpty() || it == "." || it == ".." || ':' in it }
        ) {
            return null
        }
        return cleaned
    }

    /** True when any field record exists for this save file. */
    fun exists(root: File, name: String): Boolean {
        val dir = fieldDir(root, name) ?: return false
        return dir.listFiles()?.isNotEmpty() == true
    }

    /**
     * Drops every field record for this save file. A whole-slot save
     * rewrites the file, so field writes made against the previous
     * contents must not shadow the new snapshot.
     */
    fun clear(root: File, name: String) {
        fieldDir(root, name)?.deleteRecursively()
    }

    private fun fieldDir(root: File, name: String): File? {
        val cleaned = normalizeName(name) ?: return null
        val encoded = cleaned.toByteArray(Charsets.UTF_8)
            .joinToString("") { "%02x".format(it.toInt() and 0xFF) }
        return File(File(root, "MakerPlaySaves"), "named/$encoded")
    }

    private fun writeAtomic(file: File, bytes: ByteArray): Boolean = runCatching {
        file.parentFile?.mkdirs()
        val tmp = File(file.parentFile, file.name + ".pending")
        tmp.writeBytes(bytes)
        if (!tmp.renameTo(file)) {
            tmp.copyTo(file, overwrite = true)
            tmp.delete()
        }
        true
    }.getOrDefault(false)

    private fun fieldFile(root: File, name: String, field: Int, extension: String): File? {
        if (field < 0) return null
        val dir = fieldDir(root, name) ?: return null
        return File(dir, "$field.$extension")
    }

    private const val MAX_STRING_BYTES = 64 * 1024
    private val MAGIC = byteArrayOf('W'.code.toByte(), 'N'.code.toByte(), 'F'.code.toByte(), '1'.code.toByte())
    private val STRING_MAGIC = byteArrayOf('W'.code.toByte(), 'N'.code.toByte(), 'S'.code.toByte(), '1'.code.toByte())
}
