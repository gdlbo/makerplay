package io.github.gdlbo.makerplay.translator

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import java.io.File

/** Where one extracted string is substituted back into the game. */
data class TextLocation(val file: String, val path: String, val kind: String)

private typealias Sink = (text: String, path: String, kind: String) -> Unit

/**
 * Extracts translatable strings from RPG Maker MV/MZ `data JSON files` and
 * writes translated copies back, without ever touching the game folder.
 *
 * Only fields the player actually reads are taken:
 * - event commands 401/405 (dialogue), 102 (choices), 101 speaker name (MZ),
 *   320/324/325 (actor name/nickname/profile);
 * - database `name`/`description`/`nickname`/`profile`/`message1-4`;
 * - `System.json` terms, type lists and currency;
 * - map `displayName`.
 *
 * Deliberately left alone, because translating them breaks games: `note`
 * (plugin notetags), comments (108/408, read by plugins), scripts
 * (355/655/122), plugin commands (356/357), labels (118/119), switch and
 * variable names (plugins look them up by name), asset file names, damage
 * formulas, and `gameTitle` (save storage keys derive from it). Command 402
 * (choice branch) and 111 name comparisons are not extracted on their own
 * but are rewritten with the same translation as their source string, so
 * branching stays consistent.
 */
object RpgmDataTranslator {

    /** Data files whose strings are extracted, by file-name pattern. */
    private val MAP_FILE = Regex("""Map\d{3}\.json""")
    private val DATABASE_FIELDS: Map<String, Set<String>> = mapOf(
        "Actors.json" to setOf("name", "nickname", "profile"),
        "Classes.json" to setOf("name"),
        "Skills.json" to setOf("name", "description", "message1", "message2"),
        "Items.json" to setOf("name", "description"),
        "Weapons.json" to setOf("name", "description"),
        "Armors.json" to setOf("name", "description"),
        "Enemies.json" to setOf("name"),
        "States.json" to setOf(
            "name", "description", "message1", "message2", "message3", "message4",
        ),
    )
    private val EVENT_FILES = setOf("CommonEvents.json", "Troops.json")

    /** Keys treated as display text in unknown (plugin) data files. */
    private val GENERIC_TEXT_KEYS = setOf(
        "name", "title", "description", "help", "text", "message", "label", "objective",
    )

    /** Locates the `data` directory of an MV (`www/data`) or MZ (`data`) game. */
    fun dataDirectory(gameRoot: File): File? {
        val candidates = listOf(File(gameRoot, "data"), File(gameRoot, "www/data"))
        return candidates.firstOrNull { File(it, "System.json").isFile }
            ?: candidates.firstOrNull { it.isDirectory }
    }

    /** Relative prefix (`data/` or `www/data/`) the runtime serves files under. */
    fun dataPrefix(gameRoot: File): String =
        if (File(gameRoot, "www/data/System.json").isFile &&
            !File(gameRoot, "data/System.json").isFile
        ) {
            "www/data/"
        } else {
            "data/"
        }

    fun isTranslatableDataFile(fileName: String): Boolean =
        MAP_FILE.matches(fileName) ||
            fileName in DATABASE_FIELDS ||
            fileName in EVENT_FILES ||
            fileName == "System.json" ||
            fileName.endsWith(".json")

    /**
     * All unique strings worth translating in one data file. Unparseable
     * JSON yields an empty set: a broken file must not block the rest.
     */
    fun extract(fileName: String, jsonText: String): Set<String> =
        extractLocations(fileName, jsonText).keys

    /**
     * Every extracted string with all places it is substituted into:
     * file, JSON path inside the file, and what the player sees there
     * (dialogue, choice, item name, ...). This is the inventory saved
     * next to the game and the context fed to the model per batch.
     */
    fun extractLocations(
        fileName: String,
        jsonText: String,
    ): Map<String, List<TextLocation>> {
        val root = parse(jsonText) ?: return emptyMap()
        val found = LinkedHashMap<String, MutableList<TextLocation>>()
        collect(fileName, root) { text, path, kind ->
            if (text.isNotBlank()) {
                found.getOrPut(text) { mutableListOf() } +=
                    TextLocation(fileName, path, kind)
            }
        }
        return found
    }

    /**
     * Returns [jsonText] with every extracted string replaced by its
     * translation. Strings missing from [translations] keep the original.
     */
    fun apply(fileName: String, jsonText: String, translations: Map<String, String>): String {
        val root = parse(jsonText) ?: return jsonText
        val transformed = transform(fileName, root, translations)
        return Json.encodeToString(JsonElement.serializer(), transformed)
    }

    private fun parse(jsonText: String): JsonElement? =
        runCatching { Json.parseToJsonElement(jsonText) }.getOrNull()

    private fun collect(fileName: String, root: JsonElement, out: Sink) {
        when {
            MAP_FILE.matches(fileName) -> {
                val map = root as? JsonObject ?: return
                (map["displayName"] as? JsonPrimitive)?.contentOrNull?.let {
                    out(it, "$.displayName", "map display name")
                }
                collectEventCommands(map, "$", out)
            }
            fileName in EVENT_FILES -> collectEventCommands(root, "$", out)
            fileName in DATABASE_FIELDS -> {
                val fields = DATABASE_FIELDS.getValue(fileName)
                val kind = fileName.removeSuffix(".json").lowercase().removeSuffix("s")
                (root as? JsonArray)?.forEachIndexed { index, entry ->
                    val obj = entry as? JsonObject ?: return@forEachIndexed
                    fields.forEach { field ->
                        (obj[field] as? JsonPrimitive)?.contentOrNull?.let {
                            out(it, "$[$index].$field", "$kind $field")
                        }
                    }
                }
            }
            fileName == "System.json" -> collectSystem(root as? JsonObject ?: return, out)
            fileName == "MapInfos.json" || fileName == "Animations.json" ||
                fileName == "Tilesets.json" -> Unit // editor-only names
            else -> collectGeneric(root, "$", out)
        }
    }

    private fun collectSystem(system: JsonObject, out: Sink) {
        (system["currencyUnit"] as? JsonPrimitive)?.contentOrNull?.let {
            out(it, "$.currencyUnit", "currency unit")
        }
        for (key in listOf("elements", "skillTypes", "weaponTypes", "armorTypes", "equipTypes")) {
            (system[key] as? JsonArray)?.forEachIndexed { index, element ->
                (element as? JsonPrimitive)?.contentOrNull?.let {
                    out(it, "$.$key[$index]", "system $key")
                }
            }
        }
        val terms = system["terms"] as? JsonObject ?: return
        for (key in listOf("basic", "commands", "params")) {
            (terms[key] as? JsonArray)?.forEachIndexed { index, element ->
                (element as? JsonPrimitive)?.contentOrNull?.let {
                    out(it, "$.terms.$key[$index]", "menu term")
                }
            }
        }
        (terms["messages"] as? JsonObject)?.forEach { (key, element) ->
            (element as? JsonPrimitive)?.contentOrNull?.let {
                out(it, "$.terms.messages.$key", "system message")
            }
        }
    }

    /** Walks every nested `list` of event commands (maps, common events, troops). */
    private fun collectEventCommands(element: JsonElement, path: String, out: Sink) {
        when (element) {
            is JsonObject -> {
                val list = element["list"] as? JsonArray
                if (list != null && list.all { it is JsonObject && "code" in it }) {
                    list.forEachIndexed { index, command ->
                        collectCommand(command as JsonObject, "$path.list[$index]", out)
                    }
                }
                element.forEach { (key, value) ->
                    collectEventCommands(value, "$path.$key", out)
                }
            }
            is JsonArray -> element.forEachIndexed { index, value ->
                collectEventCommands(value, "$path[$index]", out)
            }
            else -> Unit
        }
    }

    private fun collectCommand(command: JsonObject, path: String, out: Sink) {
        val code = (command["code"] as? JsonPrimitive)?.contentOrNull?.toIntOrNull() ?: return
        val parameters = command["parameters"] as? JsonArray ?: return
        fun param(index: Int): String? =
            (parameters.getOrNull(index) as? JsonPrimitive)?.contentOrNull
        when (code) {
            101 -> param(4)?.let { out(it, "$path.parameters[4]", "speaker name") }
            401 -> param(0)?.let { out(it, "$path.parameters[0]", "dialogue") }
            405 -> param(0)?.let { out(it, "$path.parameters[0]", "scrolling text") }
            102 -> (parameters.getOrNull(0) as? JsonArray)
                ?.forEachIndexed { index, choice ->
                    (choice as? JsonPrimitive)?.contentOrNull?.let {
                        out(it, "$path.parameters[0][$index]", "choice")
                    }
                }
            320 -> param(1)?.let { out(it, "$path.parameters[1]", "actor name") }
            324 -> param(1)?.let { out(it, "$path.parameters[1]", "actor nickname") }
            325 -> param(1)?.let { out(it, "$path.parameters[1]", "actor profile") }
        }
    }

    private fun collectGeneric(element: JsonElement, path: String, out: Sink) {
        when (element) {
            is JsonObject -> element.forEach { (key, value) ->
                if (key in GENERIC_TEXT_KEYS && value is JsonPrimitive && value.isString) {
                    value.contentOrNull?.let { out(it, "$path.$key", "plugin data $key") }
                } else {
                    collectGeneric(value, "$path.$key", out)
                }
            }
            is JsonArray -> element.forEachIndexed { index, value ->
                collectGeneric(value, "$path[$index]", out)
            }
            else -> Unit
        }
    }

    private fun transform(
        fileName: String,
        root: JsonElement,
        translations: Map<String, String>,
    ): JsonElement = when {
        MAP_FILE.matches(fileName) -> {
            val map = root as? JsonObject ?: return root
            val replaced = map.mapValues { (key, value) ->
                if (key == "displayName") translatePrimitive(value, translations) else value
            }
            transformEventCommands(JsonObject(replaced), translations)
        }
        fileName in EVENT_FILES -> transformEventCommands(root, translations)
        fileName in DATABASE_FIELDS -> {
            val fields = DATABASE_FIELDS.getValue(fileName)
            val array = root as? JsonArray ?: return root
            JsonArray(array.map { entry ->
                val obj = entry as? JsonObject ?: return@map entry
                JsonObject(obj.mapValues { (key, value) ->
                    if (key in fields) translatePrimitive(value, translations) else value
                })
            })
        }
        fileName == "System.json" -> transformSystem(root as? JsonObject ?: return root, translations)
        fileName == "MapInfos.json" || fileName == "Animations.json" ||
            fileName == "Tilesets.json" -> root
        else -> transformGeneric(root, translations)
    }

    private fun transformSystem(
        system: JsonObject,
        translations: Map<String, String>,
    ): JsonElement {
        fun translateArray(element: JsonElement?): JsonElement? =
            (element as? JsonArray)?.let { array ->
                JsonArray(array.map { translatePrimitive(it, translations) })
            } ?: element

        return JsonObject(system.mapValues { (key, value) ->
            when (key) {
                "currencyUnit" -> translatePrimitive(value, translations)
                "elements", "skillTypes", "weaponTypes", "armorTypes", "equipTypes" ->
                    translateArray(value) ?: value
                "terms" -> {
                    val terms = value as? JsonObject ?: return@mapValues value
                    JsonObject(terms.mapValues { (termKey, termValue) ->
                        when (termKey) {
                            "basic", "commands", "params" ->
                                translateArray(termValue) ?: termValue
                            "messages" -> {
                                val messages = termValue as? JsonObject
                                    ?: return@mapValues termValue
                                JsonObject(messages.mapValues { (_, message) ->
                                    translatePrimitive(message, translations)
                                })
                            }
                            else -> termValue
                        }
                    })
                }
                else -> value
            }
        })
    }

    private fun transformEventCommands(
        element: JsonElement,
        translations: Map<String, String>,
    ): JsonElement = when (element) {
        is JsonObject -> {
            val list = element["list"] as? JsonArray
            if (list != null && list.all { it is JsonObject && "code" in it }) {
                JsonObject(element.mapValues { (key, value) ->
                    if (key == "list") {
                        JsonArray(list.map { transformCommand(it as JsonObject, translations) })
                    } else {
                        transformEventCommands(value, translations)
                    }
                })
            } else {
                JsonObject(element.mapValues { (_, value) ->
                    transformEventCommands(value, translations)
                })
            }
        }
        is JsonArray -> JsonArray(element.map { transformEventCommands(it, translations) })
        else -> element
    }

    private fun transformCommand(
        command: JsonObject,
        translations: Map<String, String>,
    ): JsonElement {
        val code = (command["code"] as? JsonPrimitive)?.contentOrNull?.toIntOrNull()
            ?: return command
        val parameters = command["parameters"] as? JsonArray ?: return command
        fun replaced(index: Int): JsonArray = JsonArray(parameters.mapIndexed { i, param ->
            if (i == index) translatePrimitive(param, translations) else param
        })
        val newParameters = when (code) {
            101 -> if (parameters.size > 4) replaced(4) else parameters
            401, 405 -> replaced(0)
            102 -> JsonArray(parameters.mapIndexed { i, param ->
                if (i == 0 && param is JsonArray) {
                    JsonArray(param.map { translatePrimitive(it, translations) })
                } else {
                    param
                }
            })
            // 402 mirrors the choice text from 102 and 111 compares actor
            // names: rewrite both with the same translation so branching
            // and name checks keep matching.
            402 -> replaced(1)
            111 -> {
                val type = (parameters.getOrNull(0) as? JsonPrimitive)
                    ?.contentOrNull?.toIntOrNull()
                val subtype = (parameters.getOrNull(2) as? JsonPrimitive)
                    ?.contentOrNull?.toIntOrNull()
                if (type == 4 && subtype == 1) replaced(3) else parameters
            }
            320, 324, 325 -> replaced(1)
            else -> parameters
        }
        if (newParameters === parameters) return command
        return JsonObject(command.mapValues { (key, value) ->
            if (key == "parameters") newParameters else value
        })
    }

    private fun transformGeneric(
        element: JsonElement,
        translations: Map<String, String>,
    ): JsonElement = when (element) {
        is JsonObject -> JsonObject(element.mapValues { (key, value) ->
            if (key in GENERIC_TEXT_KEYS && value is JsonPrimitive && value.isString) {
                translatePrimitive(value, translations)
            } else {
                transformGeneric(value, translations)
            }
        })
        is JsonArray -> JsonArray(element.map { transformGeneric(it, translations) })
        else -> element
    }

    private fun translatePrimitive(
        element: JsonElement,
        translations: Map<String, String>,
    ): JsonElement {
        val primitive = element as? JsonPrimitive ?: return element
        if (!primitive.isString) return element
        val original = primitive.contentOrNull ?: return element
        val translated = translations[original] ?: return element
        return if (translated == original) element else JsonPrimitive(translated)
    }
}

/** One data file prepared for translation. */
data class RpgmDataFile(
    val fileName: String,
    val jsonText: String,
    val strings: Set<String>,
    val locations: Map<String, List<TextLocation>> = emptyMap(),
)

/** Reads every translatable data file of a game. Missing/broken files are skipped. */
fun readRpgmDataFiles(gameRoot: File): List<RpgmDataFile> {
    val dataDir = RpgmDataTranslator.dataDirectory(gameRoot) ?: return emptyList()
    val files = dataDir.listFiles { file ->
        file.isFile && file.name.endsWith(".json", ignoreCase = true)
    }.orEmpty().sortedBy { it.name }
    return files.mapNotNull { file ->
        val text = runCatching { file.readText(Charsets.UTF_8) }.getOrNull()
            ?: return@mapNotNull null
        val locations = RpgmDataTranslator.extractLocations(file.name, text)
        if (locations.isEmpty()) {
            null
        } else {
            RpgmDataFile(file.name, text, locations.keys, locations)
        }
    }
}
