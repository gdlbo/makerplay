package io.github.gdlbo.makerplay.runtime.wolf

import java.io.File

/**
 * Numeric fields written by the field form of Save/Load Control (221/222),
 * e.g. settings and unlock flags in `Save/System.sav`. Stored apart from the
 * game's own save files so a shipped official save is never overwritten.
 * Record layout matches the Rust named-number store.
 */
internal object WolfNamedSaveFields {
    fun read(root: File, name: String, field: Int): Int {
        val file = fieldFile(root, name, field) ?: return 0
        val bytes = runCatching { file.readBytes() }.getOrNull() ?: return 0
        if (bytes.size != 8 || !bytes.copyOfRange(0, 4).contentEquals(MAGIC)) return 0
        return (bytes[4].toInt() and 0xFF) or ((bytes[5].toInt() and 0xFF) shl 8) or
            ((bytes[6].toInt() and 0xFF) shl 16) or ((bytes[7].toInt() and 0xFF) shl 24)
    }

    fun write(root: File, name: String, field: Int, value: Int): Boolean {
        val file = fieldFile(root, name, field) ?: return false
        return runCatching {
            file.parentFile?.mkdirs()
            val tmp = File(file.parentFile, file.name + ".pending")
            tmp.writeBytes(MAGIC + byteArrayOf(
                value.toByte(), (value ushr 8).toByte(),
                (value ushr 16).toByte(), (value ushr 24).toByte(),
            ))
            if (!tmp.renameTo(file)) {
                tmp.copyTo(file, overwrite = true)
                tmp.delete()
            }
            true
        }.getOrDefault(false)
    }

    private fun fieldFile(root: File, name: String, field: Int): File? {
        val cleaned = name.replace('\\', '/').trim().removePrefix("/")
        if (cleaned.length > 100 || field < 0) return null
        if (field in 1_100_000 until 1_200_000 || field in 1_600_000 until 1_700_000) return null
        val segments = cleaned.split('/')
        if (segments.any { it.isEmpty() || it == "." || it == ".." || ':' in it }) return null
        val encoded = cleaned.toByteArray(Charsets.UTF_8)
            .joinToString("") { "%02x".format(it.toInt() and 0xFF) }
        return File(File(File(root, "MakerPlaySaves"), "named/$encoded"), "$field.num")
    }

    private val MAGIC = byteArrayOf('W'.code.toByte(), 'N'.code.toByte(), 'F'.code.toByte(), '1'.code.toByte())
}
