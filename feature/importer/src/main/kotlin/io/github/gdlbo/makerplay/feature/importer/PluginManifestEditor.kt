package io.github.gdlbo.makerplay.feature.importer

import io.github.gdlbo.makerplay.model.GamePlugin
import io.github.gdlbo.makerplay.model.PluginListError
import io.github.gdlbo.makerplay.model.PluginListResult
import io.github.gdlbo.makerplay.model.PluginListState
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import java.nio.charset.StandardCharsets
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/**
 * Reads and edits the MV/MZ `js/plugins.js` manifest in place.
 *
 * Only the `status` value of the toggled entry is rewritten; parameters,
 * ordering, comments and formatting of the generated file stay untouched.
 * The parser is tolerant of hand-edited manifests: comments, trailing
 * commas, single-quoted strings and unquoted keys are accepted. A manifest
 * that cannot be understood (for example an obfuscated one) is reported
 * instead of being rewritten.
 */
object PluginManifestEditor {
    private const val BACKUP_SUFFIX = ".makerplay.bak"
    private const val MAX_MANIFEST_BYTES = 16 * 1024 * 1024
    private const val MAX_PLUGINS = 4096

    fun load(gameRoot: File, editsOriginalFolder: Boolean): PluginListResult =
        runCatching {
            val manifest = findManifest(gameRoot)
                ?: return PluginListResult.Failed(PluginListError.NOT_FOUND)
            val parsed = parseManifest(readManifest(manifest.file).text)
                ?: return PluginListResult.Failed(PluginListError.UNPARSEABLE)
            PluginListResult.Loaded(state(gameRoot, manifest, parsed, editsOriginalFolder))
        }.getOrElse { PluginListResult.Failed(PluginListError.IO) }

    fun setEnabled(
        gameRoot: File,
        editsOriginalFolder: Boolean,
        index: Int,
        enabled: Boolean,
    ): PluginListResult = runCatching {
        val manifest = findManifest(gameRoot)
            ?: return PluginListResult.Failed(PluginListError.NOT_FOUND)
        val content = readManifest(manifest.file)
        val parsed = parseManifest(content.text)
            ?: return PluginListResult.Failed(PluginListError.UNPARSEABLE)
        val entry = parsed.getOrNull(index)
            ?: return PluginListResult.Failed(PluginListError.UNPARSEABLE)
        if (entry.name == null) return PluginListResult.Failed(PluginListError.UNPARSEABLE)
        if (entry.enabled != enabled) {
            val edited = editStatus(content.text, entry, enabled)
            val reparsed = parseManifest(edited)
            check(reparsed != null && reparsed.size == parsed.size &&
                reparsed[index].enabled == enabled && reparsed[index].name == entry.name) {
                "Edited plugins.js does not parse back"
            }
            ensureBackup(manifest.file, content.bytes)
            writeAtomically(manifest.file, edited.toByteArray(content.charset))
            return PluginListResult.Loaded(
                state(gameRoot, manifest, reparsed, editsOriginalFolder),
            )
        }
        PluginListResult.Loaded(state(gameRoot, manifest, parsed, editsOriginalFolder))
    }.getOrElse { PluginListResult.Failed(PluginListError.IO) }

    fun restoreBackup(gameRoot: File, editsOriginalFolder: Boolean): PluginListResult =
        runCatching {
            val manifest = findManifest(gameRoot)
                ?: return PluginListResult.Failed(PluginListError.NOT_FOUND)
            val backup = backupFile(manifest.file)
            if (!backup.isFile) return PluginListResult.Failed(PluginListError.NOT_FOUND)
            val bytes = readBounded(backup)
            parseManifest(decode(bytes).text)
                ?: return PluginListResult.Failed(PluginListError.UNPARSEABLE)
            writeAtomically(manifest.file, bytes)
            load(gameRoot, editsOriginalFolder)
        }.getOrElse { PluginListResult.Failed(PluginListError.IO) }

    internal fun parsePlugins(text: String): List<GamePlugin>? =
        parseManifest(text)?.mapNotNull { entry ->
            entry.name?.let { name ->
                GamePlugin(
                    index = entry.index,
                    name = name,
                    enabled = entry.enabled,
                    description = entry.description.orEmpty(),
                )
            }
        }

    internal fun withStatus(text: String, index: Int, enabled: Boolean): String? {
        val entry = parseManifest(text)?.getOrNull(index) ?: return null
        return editStatus(text, entry, enabled)
    }

    private fun state(
        gameRoot: File,
        manifest: ManifestFile,
        parsed: List<ParsedEntry>,
        editsOriginalFolder: Boolean,
    ): PluginListState = PluginListState(
        plugins = parsed.mapNotNull { entry ->
            entry.name?.let { name ->
                GamePlugin(entry.index, name, entry.enabled, entry.description.orEmpty())
            }
        },
        manifestPath = manifest.file.relativeTo(gameRoot.canonicalFile)
            .invariantSeparatorsPath,
        hasBackup = backupFile(manifest.file).isFile,
        editsOriginalFolder = editsOriginalFolder,
    )

    private data class ManifestFile(val file: File)

    private fun findManifest(gameRoot: File): ManifestFile? {
        val root = gameRoot.canonicalFile
        if (!root.isDirectory) return null
        // Same layout choice as the runtime: a root index.html wins over www/.
        val prefixes = if (childIgnoreCase(root, "index.html")?.isFile == true) {
            listOf("", "www")
        } else {
            listOf("www", "")
        }
        for (prefix in prefixes) {
            val base = if (prefix.isEmpty()) root else childIgnoreCase(root, prefix)
            val js = base?.let { childIgnoreCase(it, "js") } ?: continue
            val manifest = childIgnoreCase(js, "plugins.js") ?: continue
            if (!manifest.isFile || Files.isSymbolicLink(manifest.toPath())) continue
            val canonical = manifest.canonicalFile
            if (!canonical.toPath().startsWith(root.toPath())) continue
            return ManifestFile(canonical)
        }
        return null
    }

    private fun childIgnoreCase(directory: File, name: String): File? {
        if (!directory.isDirectory) return null
        File(directory, name).takeIf { it.exists() }?.let { return it }
        return directory.listFiles()?.firstOrNull { it.name.equals(name, ignoreCase = true) }
    }

    private fun backupFile(manifest: File): File =
        File(manifest.parentFile, manifest.name + BACKUP_SUFFIX)

    private fun ensureBackup(manifest: File, originalBytes: ByteArray) {
        val backup = backupFile(manifest)
        // The first backup is the pristine manifest; never overwrite it.
        if (backup.exists()) return
        writeAtomically(backup, originalBytes)
    }

    private class ManifestContent(
        val bytes: ByteArray,
        val text: String,
        val charset: java.nio.charset.Charset,
    )

    private fun readManifest(file: File): ManifestContent {
        val bytes = readBounded(file)
        return decode(bytes)
    }

    private fun readBounded(file: File): ByteArray {
        check(file.length() in 0..MAX_MANIFEST_BYTES.toLong()) { "plugins.js is too large" }
        val bytes = file.readBytes()
        check(bytes.size <= MAX_MANIFEST_BYTES) { "plugins.js is too large" }
        return bytes
    }

    private fun decode(bytes: ByteArray): ManifestContent {
        // Strict UTF-8 when possible. Otherwise decode byte-for-byte so a
        // legacy-encoded manifest is rewritten without corrupting its bytes;
        // plugin names are file names and stay readable either way.
        val utf8 = try {
            StandardCharsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(bytes)).toString()
        } catch (_: CharacterCodingException) {
            null
        }
        return if (utf8 != null) {
            ManifestContent(bytes, utf8, StandardCharsets.UTF_8)
        } else {
            ManifestContent(
                bytes,
                String(bytes, StandardCharsets.ISO_8859_1),
                StandardCharsets.ISO_8859_1,
            )
        }
    }

    private fun writeAtomically(file: File, bytes: ByteArray) {
        val directory = file.parentFile ?: error("plugins.js has no parent directory")
        val temporary = File(directory, ".${file.name}.makerplay.tmp")
        try {
            FileOutputStream(temporary).use { output ->
                output.write(bytes)
                output.fd.sync()
            }
            try {
                Files.move(
                    temporary.toPath(),
                    file.toPath(),
                    StandardCopyOption.ATOMIC_MOVE,
                    StandardCopyOption.REPLACE_EXISTING,
                )
            } catch (_: AtomicMoveNotSupportedException) {
                Files.move(
                    temporary.toPath(),
                    file.toPath(),
                    StandardCopyOption.REPLACE_EXISTING,
                )
            }
        } finally {
            temporary.delete()
        }
    }

    private fun editStatus(text: String, entry: ParsedEntry, enabled: Boolean): String {
        val value = if (enabled) "true" else "false"
        return if (entry.statusStart >= 0) {
            text.replaceRange(entry.statusStart, entry.statusEnd, value)
        } else {
            // The engine treats a missing status as disabled, so an explicit
            // value has to be inserted for the toggle to take effect.
            val insertAt = entry.objectStart + 1
            val next = text.indexOfFirstNonWhitespaceOrComment(insertAt)
            val insertion = if (next >= 0 && text[next] == '}') {
                "\"status\":$value"
            } else {
                "\"status\":$value,"
            }
            text.replaceRange(insertAt, insertAt, insertion)
        }
    }

    private data class ParsedEntry(
        val index: Int,
        val name: String?,
        val enabled: Boolean,
        val description: String?,
        val objectStart: Int,
        val statusStart: Int,
        val statusEnd: Int,
    )

    private fun parseManifest(text: String): List<ParsedEntry>? {
        var searchFrom = 0
        while (true) {
            val assignment = ASSIGNMENT.find(text, searchFrom) ?: return null
            val arrayStart = text.indexOfFirstNonWhitespaceOrComment(assignment.range.last + 1)
            if (arrayStart >= 0 && text[arrayStart] == '[') {
                parseArray(text, arrayStart)?.let { return it }
            }
            searchFrom = assignment.range.last + 1
        }
    }

    private fun parseArray(text: String, arrayStart: Int): List<ParsedEntry>? {
        val entries = mutableListOf<ParsedEntry>()
        var index = arrayStart + 1
        while (true) {
            index = text.indexOfFirstNonWhitespaceOrComment(index)
            if (index < 0) return null
            when (text[index]) {
                ']' -> return entries
                ',' -> index++
                '{' -> {
                    val entry = parseObject(text, index, entries.size) ?: return null
                    entries += entry.first
                    if (entries.size > MAX_PLUGINS) return null
                    index = entry.second
                }
                else -> {
                    // A non-object element still occupies a slot; skip it so
                    // entry indexes keep matching the file.
                    val end = text.scanValueEnd(index) ?: return null
                    entries += ParsedEntry(entries.size, null, false, null, index, -1, -1)
                    index = end
                }
            }
        }
    }

    /** Returns the entry and the index just past the closing brace. */
    private fun parseObject(
        text: String,
        objectStart: Int,
        entryIndex: Int,
    ): Pair<ParsedEntry, Int>? {
        var name: String? = null
        var description: String? = null
        var enabled = false
        var statusStart = -1
        var statusEnd = -1
        var index = objectStart + 1
        while (true) {
            index = text.indexOfFirstNonWhitespaceOrComment(index)
            if (index < 0) return null
            when (text[index]) {
                '}' -> return ParsedEntry(
                    entryIndex, name, enabled, description, objectStart, statusStart, statusEnd,
                ) to index + 1
                ',' -> index++
                else -> {
                    val key = text.readKey(index) ?: return null
                    var cursor = text.indexOfFirstNonWhitespaceOrComment(key.second)
                    if (cursor < 0 || text[cursor] != ':') return null
                    cursor = text.indexOfFirstNonWhitespaceOrComment(cursor + 1)
                    if (cursor < 0) return null
                    val valueEnd = text.scanValueEnd(cursor) ?: return null
                    val value = text.substring(cursor, valueEnd).trim()
                    when (key.first) {
                        "name" -> name = decodeStringLiteral(value)
                        "description" -> description = decodeStringLiteral(value)
                        "status" -> {
                            enabled = value == "true"
                            statusStart = cursor
                            statusEnd = cursor + value.length
                        }
                    }
                    index = valueEnd
                }
            }
        }
    }

    /** Reads a quoted or bare object key; returns it and the index after it. */
    private fun String.readKey(start: Int): Pair<String, Int>? {
        val char = this[start]
        if (char == '"' || char == '\'') {
            val end = scanStringEnd(start) ?: return null
            val decoded = decodeStringLiteral(substring(start, end)) ?: return null
            return decoded to end
        }
        if (!char.isLetter() && char != '_' && char != '$') return null
        var end = start + 1
        while (end < length && (this[end].isLetterOrDigit() || this[end] == '_' || this[end] == '$')) {
            end++
        }
        return substring(start, end) to end
    }

    /** Index just past the value starting at [start], commas excluded. */
    private fun String.scanValueEnd(start: Int): Int? {
        var index = start
        var depth = 0
        while (index < length) {
            val char = this[index]
            when {
                char == '"' || char == '\'' || char == '`' ->
                    index = scanStringEnd(index) ?: return null
                char == '/' && index + 1 < length && (this[index + 1] == '/' || this[index + 1] == '*') ->
                    index = skipComment(index) ?: return null
                char == '{' || char == '[' -> {
                    depth++
                    index++
                }
                char == '}' || char == ']' -> {
                    if (depth == 0) return index
                    depth--
                    index++
                    if (depth == 0) return index
                }
                char == ',' && depth == 0 -> return index
                else -> index++
            }
        }
        return if (depth == 0) length else null
    }

    private fun String.scanStringEnd(start: Int): Int? {
        val quote = this[start]
        var index = start + 1
        while (index < length) {
            when (this[index]) {
                '\\' -> index += 2
                quote -> return index + 1
                '\n' -> if (quote != '`') return null else index++
                else -> index++
            }
        }
        return null
    }

    private fun String.skipComment(start: Int): Int? {
        return if (this[start + 1] == '/') {
            val newline = indexOf('\n', start + 2)
            if (newline < 0) length else newline + 1
        } else {
            val close = indexOf("*/", start + 2)
            if (close < 0) null else close + 2
        }
    }

    private fun String.indexOfFirstNonWhitespaceOrComment(start: Int): Int {
        var index = start
        while (index < length) {
            when {
                this[index].isWhitespace() || this[index] == '\uFEFF' -> index++
                this[index] == '/' && index + 1 < length &&
                    (this[index + 1] == '/' || this[index + 1] == '*') ->
                    index = skipComment(index) ?: return -1
                else -> return index
            }
        }
        return -1
    }

    private fun decodeStringLiteral(raw: String): String? {
        if (raw.length < 2) return null
        val quote = raw.first()
        if ((quote != '"' && quote != '\'') || raw.last() != quote) return null
        val result = StringBuilder(raw.length)
        var index = 1
        while (index < raw.length - 1) {
            val char = raw[index]
            if (char != '\\') {
                result.append(char)
                index++
                continue
            }
            if (index + 1 >= raw.length - 1 && raw[index + 1] != quote) return null
            when (val escaped = raw[index + 1]) {
                'n' -> { result.append('\n'); index += 2 }
                'r' -> { result.append('\r'); index += 2 }
                't' -> { result.append('\t'); index += 2 }
                'b' -> { result.append('\b'); index += 2 }
                'f' -> { result.append('\u000C'); index += 2 }
                'v' -> { result.append('\u000B'); index += 2 }
                '0' -> { result.append('\u0000'); index += 2 }
                'x' -> {
                    val hex = raw.substring(index + 2, minOf(index + 4, raw.length - 1))
                    val code = hex.toIntOrNull(16) ?: return null
                    result.append(code.toChar())
                    index += 2 + hex.length
                }
                'u' -> {
                    if (index + 2 < raw.length && raw[index + 2] == '{') {
                        val close = raw.indexOf('}', index + 3)
                        if (close < 0 || close >= raw.length - 1) return null
                        val code = raw.substring(index + 3, close).toIntOrNull(16) ?: return null
                        if (code !in 0..0x10FFFF) return null
                        result.appendCodePoint(code)
                        index = close + 1
                    } else {
                        val hex = raw.substring(index + 2, minOf(index + 6, raw.length - 1))
                        if (hex.length < 4) return null
                        val code = hex.toIntOrNull(16) ?: return null
                        result.append(code.toChar())
                        index += 6
                    }
                }
                '\n' -> index += 2
                '\r' -> index += if (index + 2 < raw.length && raw[index + 2] == '\n') 3 else 2
                else -> { result.append(escaped); index += 2 }
            }
        }
        return result.toString()
    }

    private val ASSIGNMENT = Regex("""\${'$'}plugins\s*=""")
}
