package io.github.gdlbo.makerplay.feature.importer

import io.github.gdlbo.makerplay.model.GameEngine
import io.github.gdlbo.makerplay.vfs.RpgMakerProtectedData
import io.github.gdlbo.makerplay.vfs.SystemJsonMetadata
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.nio.charset.StandardCharsets

class GameDetector(
    private val json: Json = Json { ignoreUnknownKeys = true },
) {
    fun detect(entries: List<ImportEntry>, fallbackTitle: String? = null): DetectedGame {
        val byLowerPath = entries.associateBy { it.relativePath.lowercase() }
        detectWolf(byLowerPath, fallbackTitle)?.let { return it }
        return detectAtPrefix(byLowerPath, "", fallbackTitle)
            ?: detectAtPrefix(byLowerPath, "www/", fallbackTitle)
            ?: throw describeFailure(byLowerPath)
    }

    /**
     * WOLF games ship a closed native Game.exe and binary data files. Detect the
     * deployment without requiring an index.html (which is the MV/MZ contract).
     */
    /**
     * Gives an actionable reason instead of a generic failure. The common
     * near-miss is a packaged NW.js game whose engine files (www/js, www/data)
     * are embedded inside a protected Game.exe — MakerPlay cannot unpack
     * protected executables, so only deployments with loose engine files can
     * be imported.
     */
    private fun describeFailure(entries: Map<String, ImportEntry>): ImportFailure {
        val hasIndex = entries.containsKey("index.html") || entries.containsKey("www/index.html")
        val hasEngineFiles = entries.keys.any { it.startsWith("js/") || it.startsWith("data/") } &&
            entries.keys.any { it.startsWith("www/js/") || it.startsWith("www/data/") || !it.contains('/') }
        if (hasIndex && !hasEngineFiles) {
            return ImportFailure(
                "This game's engine files are packed inside its Game.exe. " +
                    "MakerPlay cannot unpack protected executables; import the " +
                    "unpacked version of this game instead.",
            )
        }
        return ImportFailure("The selected folder is not a supported RPG Maker or WOLF RPG deployment.")
    }

    private fun detectWolf(
        entries: Map<String, ImportEntry>,
        fallbackTitle: String?,
    ): DetectedGame? {
        // Game.exe is optional: some distributions ship without it (or with it
        // renamed); the data files are the authoritative WOLF signature.

        // Archive-only layout: all data lives in .wolf containers
        // (e.g. Data/BasicData.wolf) with no loose .dat files. Archives are
        // read directly; imports fail when a custom encryption key is needed.
        val wolfArchives = entries.keys.filter { it.endsWith(".wolf") }
        // 1.x deployments pack the whole game into one root archive
        // named after it (`Sample.data` beside `Sample.ini`).
        val dataArchive = entries.keys.any { path ->
            '/' !in path && path.endsWith(".data") && path != "game.data" &&
                entries.containsKey(path.removeSuffix(".data") + ".ini") &&
                entries.containsKey("game.exe")
        }
        val hasPlainWolfData = entries.keys.any {
            it == "commonevent.dat" || it == "data/basicdata/commonevent.dat" ||
                it.endsWith("/mapdata/maptree.dat") || it.endsWith("/maptree.dat")
        }
        if ((wolfArchives.isNotEmpty() || dataArchive) && !hasPlainWolfData) {
            val title2 = fallbackTitle?.trim().orEmpty().ifBlank { "Imported WOLF RPG game" }
            return DetectedGame(
                sourcePrefix = "",
                engine = GameEngine.WOLF,
                title = title2.take(MAX_TITLE_LENGTH),
                engineVersion = "WOLF RPG (encrypted archives)",
                plugins = emptyList(),
                artworkRelativePath = entries["icon.png"]?.relativePath,
            )
        }

        val gameDat = entries["game.dat"] ?: entries["data/basicdata/game.dat"] ?: return null
        val hasWolfData = entries.keys.any {
            it == "commonevent.dat" || it == "data/basicdata/commonevent.dat" ||
                it.endsWith("/mapdata/maptree.dat") || it.endsWith("/maptree.dat")
        }
        if (!hasWolfData) return null
        val title = fallbackTitle?.trim().orEmpty().ifBlank { "Imported WOLF RPG game" }
        return DetectedGame(
            sourcePrefix = "",
            engine = GameEngine.WOLF,
            title = title.take(MAX_TITLE_LENGTH),
            engineVersion = wolfVersion(gameDat),
            plugins = emptyList(),
            artworkRelativePath = entries["icon.png"]?.relativePath,
        )
    }

    private fun wolfVersion(gameDat: ImportEntry): String? {
        // WOLF v3 files use a 0x55 version marker in their binary headers. Do not
        // guess a precise editor revision from it; preserve an explicit format label.
        val marker = gameDat.open().use { input ->
            input.skip(8)
            input.read()
        }
        return when (marker) {
            0x55 -> "WOLF RPG v3"
            0 -> "WOLF RPG v2"
            else -> "WOLF RPG"
        }
    }

    private fun detectAtPrefix(
        entries: Map<String, ImportEntry>,
        prefix: String,
        fallbackTitle: String?,
    ): DetectedGame? {
        if (entries["${prefix}index.html"] == null) return null
        val mzCore = entries["${prefix}js/rmmz_core.js"]
        val mvCore = entries["${prefix}js/rpg_core.js"]
        val gameScript = entries["${prefix}js/game.js"]
        val engine = when {
            mzCore != null -> GameEngine.MZ
            mvCore != null -> GameEngine.MV
            gameScript != null -> detectBundledEngine(gameScript)
            else -> null
        } ?: return null
        val core = mzCore ?: mvCore ?: gameScript!!
        val system = entries["${prefix}data/system.json"]
            ?: throw ImportFailure("The game is missing data/System.json.")
        val title = parseTitle(system).ifBlank {
            fallbackTitle?.trim()?.takeIf(String::isNotEmpty)
                ?: "Imported RPG Maker ${engine.name} game"
        }
        val plugins = entries["${prefix}js/plugins.js"]?.let(::parsePlugins).orEmpty()
        return DetectedGame(
            sourcePrefix = prefix,
            engine = engine,
            title = title.take(MAX_TITLE_LENGTH),
            engineVersion = readEngineVersion(core),
            plugins = plugins.distinct().take(MAX_PLUGINS),
            artworkRelativePath = entries["${prefix}icon/icon.png"]
                ?.relativePath
                ?.drop(prefix.length),
        )
    }

    /**
     * Title metadata is cosmetic: a malformed System.json must not block the
     * import, so every failure falls back to the folder name. Hand-edited
     * files with single quotes, trailing commas or comments still yield a
     * title through the repair and extraction passes.
     */
    private fun parseTitle(entry: ImportEntry): String = runCatching {
        val bytes = entry.readHeadBytes(MAX_METADATA_BYTES)
        if (RpgMakerProtectedData.isCryptoJsOpenSslBase64(bytes)) return ""
        val text = String(bytes, StandardCharsets.UTF_8).removePrefix(UTF8_BOM)
        parseJsonObjectTitle(text)
            ?: parseJsonObjectTitle(repairJsonLike(text))
            ?: extractGameTitle(text)
            ?: ""
    }.getOrDefault("")

    private fun parseJsonObjectTitle(text: String): String? =
        SystemJsonMetadata.parse(text)?.gameTitle

    private fun extractGameTitle(text: String): String? =
        GAME_TITLE_PATTERN.find(text)?.let { match ->
            unescapeScriptString(match.groupValues[1].ifEmpty { match.groupValues[2] })
        }?.takeIf { it.isNotBlank() }

    /**
     * Plugin metadata is advisory (the game loads js/plugins.js itself), so a
     * malformed file must not block the import. Strict JSON is tried first,
     * then a repaired form (comments, single quotes, unquoted keys, trailing
     * commas), then direct name extraction from whatever text is readable.
     */
    private fun parsePlugins(entry: ImportEntry): List<String> = runCatching {
        if (OBFUSCATED_SCRIPT_PATTERN.containsMatchIn(entry.readPrefix(OBFUSCATION_PROBE_BYTES))) {
            return emptyList()
        }
        val script = String(
            entry.readHeadBytes(MAX_METADATA_BYTES),
            StandardCharsets.UTF_8,
        ).removePrefix(UTF8_BOM)
        val assignment = PLUGINS_ASSIGNMENT_PATTERN.find(script)
        val arrayStart = when {
            assignment != null -> script.indexOf('[', assignment.range.last + 1)
            else -> script.indexOf('[')
        }
        if (arrayStart < 0) return extractPluginNames(script)
        val arrayEnd = script.findArrayEnd(arrayStart)
        val arrayText = if (arrayEnd >= 0) {
            script.substring(arrayStart, arrayEnd + 1)
        } else {
            script.substring(arrayStart)
        }
        parsePluginArray(arrayText)
            ?: parsePluginArray(repairJsonLike(arrayText))
            ?: extractPluginNames(arrayText)
    }.getOrDefault(emptyList())

    private fun parsePluginArray(text: String): List<String>? = runCatching {
        json.parseToJsonElement(text).jsonArray.mapNotNull { element ->
            val plugin = runCatching { element.jsonObject }.getOrNull() ?: return@mapNotNull null
            val enabled =
                plugin["status"]?.jsonPrimitive?.content?.toBooleanStrictOrNull() ?: true
            plugin["name"]?.jsonPrimitive?.content
                ?.takeIf { enabled && it.isNotBlank() }
                ?.take(MAX_PLUGIN_NAME_LENGTH)
        }
    }.getOrNull()

    private fun extractPluginNames(text: String): List<String> =
        PLUGIN_NAME_PATTERN.findAll(text).mapNotNull { match ->
            val name = unescapeScriptString(
                match.groupValues[1].ifEmpty { match.groupValues[2] },
            ).takeIf { it.isNotBlank() } ?: return@mapNotNull null
            val objectStart = text.lastIndexOf('{', match.range.first)
            val chunk = if (objectStart >= 0) {
                text.substring(objectStart, text.findObjectEnd(objectStart))
            } else {
                text.substring(match.range.first)
            }
            if (DISABLED_STATUS_PATTERN.containsMatchIn(chunk)) {
                null
            } else {
                name.take(MAX_PLUGIN_NAME_LENGTH)
            }
        }.toList()

    private fun unescapeScriptString(value: String): String {
        if ('\\' !in value) return value
        val result = StringBuilder(value.length)
        var index = 0
        while (index < value.length) {
            val char = value[index]
            if (char != '\\' || index == value.lastIndex) {
                result.append(char)
                index++
                continue
            }
            when (val escaped = value[index + 1]) {
                'n' -> result.append('\n')
                't' -> result.append('\t')
                'r' -> result.append('\r')
                'u' -> {
                    val hex = value.substring(index + 2, minOf(index + 6, value.length))
                    val code = hex.takeIf { it.length == 4 }?.toIntOrNull(16)
                    if (code != null) {
                        result.append(code.toChar())
                        index += 4
                    } else {
                        result.append('u')
                    }
                }
                else -> result.append(escaped)
            }
            index += 2
        }
        return result.toString()
    }

    /**
     * Repairs the JSON-like syntax hand-edited game files commonly contain:
     * line/block comments, single-quoted strings, unquoted keys, trailing
     * commas and Python-style booleans. Only used after strict parsing fails.
     */
    private fun repairJsonLike(text: String): String {
        val result = StringBuilder(text.length)
        var index = 0
        while (index < text.length) {
            val char = text[index]
            val next = text.getOrNull(index + 1)
            when {
                char == '"' -> {
                    val end = text.scanQuoted(index, '"')
                    result.append(text, index, end)
                    index = end
                }
                char == '\'' -> {
                    val end = text.scanQuoted(index, '\'')
                    val bodyEnd = if (end > index + 1 && text[end - 1] == '\'') end - 1 else end
                    val body = text.substring(index + 1, maxOf(index + 1, bodyEnd))
                    result.append('"')
                    result.append(
                        unescapeScriptString(body)
                            .replace("\\", "\\\\")
                            .replace("\"", "\\\"")
                            .replace("\n", "\\n")
                            .replace("\r", "\\r")
                            .replace("\t", "\\t"),
                    )
                    result.append('"')
                    index = end
                }
                char == '/' && next == '/' -> {
                    val end = text.indexOf('\n', index)
                    index = if (end < 0) text.length else end
                }
                char == '/' && next == '*' -> {
                    val end = text.indexOf("*/", index + 2)
                    index = if (end < 0) text.length else end + 2
                }
                else -> {
                    result.append(char)
                    index++
                }
            }
        }
        return result.toString()
            .replace(UNQUOTED_KEY_PATTERN) { match ->
                "${match.groupValues[1]}\"${match.groupValues[2]}\"${match.groupValues[3]}"
            }
            .replace(TRAILING_COMMA_PATTERN, "$1")
            .replace(PYTHON_BOOLEAN_PATTERN) { match ->
                val value = match.groupValues[2]
                match.groupValues[1] + if (value == "None") "null" else value.lowercase()
            }
    }

    /** Index just past the closing quote, or the end of the text. */
    private fun String.scanQuoted(start: Int, quote: Char): Int {
        var index = start + 1
        while (index < length) {
            when (this[index]) {
                '\\' -> index += 2
                quote -> return index + 1
                '\n' -> if (quote == '\'') return index
                else -> index++
            }
        }
        return length
    }

    private fun ImportEntry.readBytes(): ByteArray {
        if (size > MAX_METADATA_BYTES) throw ImportFailure("Game metadata exceeds the supported size.")
        return open().use { input ->
            val capacity = if (size in 1..MAX_METADATA_BYTES.toLong()) {
                size.toInt() + 1
            } else {
                MAX_METADATA_BYTES + 1
            }
            val bytes = ByteArray(capacity)
            var bytesRead = 0
            while (bytesRead < bytes.size) {
                val read = input.read(bytes, bytesRead, bytes.size - bytesRead)
                if (read < 0) break
                bytesRead += read
            }
            if (bytesRead > MAX_METADATA_BYTES || bytesRead == bytes.size && input.read() >= 0) {
                throw ImportFailure("Game metadata exceeds the supported size.")
            }
            bytes.copyOf(bytesRead)
        }
    }

    private fun ImportEntry.readText(): String = String(readBytes(), StandardCharsets.UTF_8)

    private fun ImportEntry.readPrefix(limit: Int): String =
        open().use { input ->
            String(input.readUpTo(limit), StandardCharsets.UTF_8)
        }

    private fun ImportEntry.readHeadBytes(limit: Int): ByteArray =
        open().use { input -> input.readUpTo(limit) }

    private fun ImportEntry.readHead(limit: Int): String =
        open().use { input -> String(input.readUpTo(limit), StandardCharsets.UTF_8) }

    private fun java.io.InputStream.readUpTo(limit: Int): ByteArray {
        val buffer = ByteArray(limit)
        var total = 0
        while (total < buffer.size) {
            val read = read(buffer, total, buffer.size - total)
            if (read < 0) break
            total += read
        }
        return buffer.copyOf(total)
    }

    private fun detectBundledEngine(entry: ImportEntry): GameEngine? {
        val name = ENGINE_NAME_PATTERN.find(entry.readHead(ENGINE_SCRIPT_PROBE_BYTES))
            ?.groupValues?.get(1) ?: return null
        return when {
            name.equals("MZ", ignoreCase = true) -> GameEngine.MZ
            name.equals("MV", ignoreCase = true) -> GameEngine.MV
            else -> null
        }
    }

    private fun readEngineVersion(entry: ImportEntry): String? {
        val text = if (entry.size > MAX_METADATA_BYTES) {
            entry.readHead(VERSION_PROBE_BYTES)
        } else {
            entry.readText()
        }
        return VERSION_PATTERN.find(text)?.groupValues?.get(1)
    }

    /** Index just past the matching closing brace, or the end of the text. */
    private fun String.findObjectEnd(start: Int): Int {
        var depth = 0
        var quote: Char? = null
        var escaped = false
        for (index in start until length) {
            val char = this[index]
            val activeQuote = quote
            if (activeQuote != null) {
                when {
                    escaped -> escaped = false
                    char == '\\' -> escaped = true
                    char == activeQuote -> quote = null
                    char == '\n' && activeQuote == '\'' -> quote = null
                }
            } else {
                when (char) {
                    '"', '\'' -> quote = char
                    '{' -> depth++
                    '}' -> if (--depth == 0) return index + 1
                }
            }
        }
        return length
    }

    private fun String.findArrayEnd(start: Int): Int {
        if (start !in indices || this[start] != '[') return -1
        var depth = 0
        var quote: Char? = null
        var escaped = false
        var index = start
        while (index < length) {
            val char = this[index]
            val activeQuote = quote
            if (activeQuote != null) {
                when {
                    escaped -> escaped = false
                    char == '\\' -> escaped = true
                    char == activeQuote -> quote = null
                    char == '\n' && activeQuote == '\'' -> quote = null
                }
                index++
                continue
            }
            when {
                char == '"' || char == '\'' -> quote = char
                char == '/' && getOrNull(index + 1) == '/' -> {
                    val end = indexOf('\n', index)
                    index = if (end < 0) length else end
                    continue
                }
                char == '/' && getOrNull(index + 1) == '*' -> {
                    val end = indexOf("*/", index + 2)
                    index = if (end < 0) length else end + 2
                    continue
                }
                char == '[' -> depth++
                char == ']' -> if (--depth == 0) return index
            }
            index++
        }
        return -1
    }

    private companion object {
        const val UTF8_BOM = "\uFEFF"
        const val MAX_METADATA_BYTES = 2 * 1024 * 1024
        const val MAX_TITLE_LENGTH = 160
        const val MAX_PLUGIN_NAME_LENGTH = 128
        const val MAX_PLUGINS = 512
        const val OBFUSCATION_PROBE_BYTES = 4 * 1024
        const val ENGINE_SCRIPT_PROBE_BYTES = 256 * 1024
        const val VERSION_PROBE_BYTES = 256 * 1024
        val VERSION_PATTERN = Regex("RPGMAKER_VERSION\\s*=\\s*[\"']([^\"']+)[\"']")
        val ENGINE_NAME_PATTERN = Regex("""RPGMAKER_NAME\s*=\s*["']([^"']+)["']""")
        val PLUGINS_ASSIGNMENT_PATTERN = Regex(
            """(?:var|let|const)?\s*(?:window\.|globalThis\.)?\${'$'}plugins\s*=\s*""",
        )
        val PLUGIN_NAME_PATTERN = Regex(
            """["']?name["']?\s*:\s*(?:"((?:\\.|[^"\\])*)"|'((?:\\.|[^'\\])*)')""",
        )
        val GAME_TITLE_PATTERN = Regex(
            """["']?gameTitle["']?\s*:\s*(?:"((?:\\.|[^"\\])*)"|'((?:\\.|[^'\\])*)')""",
        )
        val DISABLED_STATUS_PATTERN = Regex(
            """["']?status["']?\s*:\s*(?:false|["']false["'])""",
            RegexOption.IGNORE_CASE,
        )
        val UNQUOTED_KEY_PATTERN = Regex("""([{,]\s*)([A-Za-z_$][A-Za-z0-9_$]*)(\s*:)""")
        val TRAILING_COMMA_PATTERN = Regex(""",(\s*[}\]])""")
        val PYTHON_BOOLEAN_PATTERN = Regex("""([:\[,]\s*)(True|False|None)\b""")
        val OBFUSCATED_SCRIPT_PATTERN = Regex(
            """^\s*(?:var|let|const|function)\s+_0x[0-9a-f]+""",
            RegexOption.IGNORE_CASE,
        )
    }
}