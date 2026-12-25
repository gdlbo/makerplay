package io.github.gdlbo.makerplay.translator

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import java.io.File
import java.security.MessageDigest

/**
 * Persistent per-game translation memory.
 *
 * One JSON file per game and target language:
 * `{"version":1,"target":"ru","entries":{"<sha256>":{"source":...,"translation":...}}}`.
 * The hash key keeps lookups O(1) for long dialogue lines while the stored
 * source keeps the file human-inspectable and exportable as a dictionary.
 * Writes are atomic (temp file + rename) and a corrupt file degrades to an
 * empty cache instead of failing the launch.
 */
class TranslationCache(
    private val file: File,
    val targetLanguage: String,
) {
    private val lock = Any()
    private val entries = HashMap<String, Entry>()
    private var dirty = false
    private var loaded = false

    data class Entry(val source: String, val translation: String)

    val size: Int
        get() = synchronized(lock) {
            ensureLoadedLocked()
            entries.size
        }

    fun get(source: String): String? = synchronized(lock) {
        ensureLoadedLocked()
        entries[keyOf(source)]?.translation
    }

    fun put(source: String, translation: String) {
        if (source == translation) return
        synchronized(lock) {
            ensureLoadedLocked()
            val key = keyOf(source)
            if (entries[key]?.translation != translation) {
                entries[key] = Entry(source, translation)
                dirty = true
            }
        }
    }

    fun putAll(translations: Map<String, String>) {
        translations.forEach { (source, translation) -> put(source, translation) }
    }

    /** Snapshot of source -> translation, for dictionary export and JS injection. */
    fun dictionary(): Map<String, String> = synchronized(lock) {
        ensureLoadedLocked()
        entries.values.associate { it.source to it.translation }
    }

    fun clear() {
        synchronized(lock) {
            entries.clear()
            loaded = true
            dirty = false
            try { file.delete() } catch (_: Exception) { }
        }
    }

    /** Persists pending entries; safe to call when nothing changed. */
    fun flush() {
        val snapshot: Map<String, Entry>
        synchronized(lock) {
            ensureLoadedLocked()
            if (!dirty) return
            snapshot = HashMap(entries)
            dirty = false
        }
        val json = buildJsonObject {
            put("version", FORMAT_VERSION)
            put("target", targetLanguage)
            putJsonObject("entries") {
                snapshot.forEach { (key, entry) ->
                    putJsonObject(key) {
                        put("source", entry.source)
                        put("translation", entry.translation)
                    }
                }
            }
        }
        runCatching {
            file.parentFile?.mkdirs()
            val temp = File(file.parentFile, file.name + ".tmp")
            temp.writeText(json.toString(), Charsets.UTF_8)
            if (!temp.renameTo(file)) {
                temp.copyTo(file, overwrite = true)
                temp.delete()
            }
        }.onFailure {
            synchronized(lock) { dirty = true }
        }
    }

    private fun ensureLoadedLocked() {
        if (loaded) return
        loaded = true
        if (!file.isFile) return
        try {
            val root = Json.parseToJsonElement(file.readText(Charsets.UTF_8)).jsonObject
            val stored = root["entries"] as? JsonObject ?: return
            stored.forEach { (_, value) ->
                val entry = value as? JsonObject ?: return@forEach
                val source = entry["source"]?.jsonPrimitive?.contentOrNull ?: return@forEach
                val translation = entry["translation"]?.jsonPrimitive?.contentOrNull
                    ?: return@forEach
                // Trust the source text over the stored key: a hand-edited
                // cache file still resolves correctly.
                entries[keyOf(source)] = Entry(source, translation)
            }
        } catch (_: Exception) {
            // Corrupt cache file: start empty, next flush rewrites it.
            entries.clear()
        }
    }

    companion object {
        private const val FORMAT_VERSION = 1

        fun keyOf(source: String): String =
            MessageDigest.getInstance("SHA-256")
                .digest(source.toByteArray(Charsets.UTF_8))
                .joinToString("") { byte -> "%02x".format(byte.toInt() and 0xff) }
    }
}
