package io.github.gdlbo.makerplay.translator

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import java.io.File

/** What a generated translation mod contains, stored as `manifest.json`. */
data class TranslationModManifest(
    val targetLanguage: String,
    val sourceLanguage: String,
    val model: String,
    val stringCount: Int,
    val translatedCount: Int,
    val failedCount: Int,
    val files: List<String>,
    val createdAtEpochMillis: Long,
) {
    fun toJson(): String = buildJsonObject {
        put("format", FORMAT)
        put("version", FORMAT_VERSION)
        put("targetLanguage", targetLanguage)
        put("sourceLanguage", sourceLanguage)
        put("model", model)
        put("stringCount", stringCount)
        put("translatedCount", translatedCount)
        put("failedCount", failedCount)
        put("createdAtEpochMillis", createdAtEpochMillis)
        putJsonObject("files") { files.forEach { put(it, true) } }
    }.toString()

    companion object {
        const val FORMAT = "makerplay-translation-mod"
        const val FORMAT_VERSION = 1
        const val FILE_NAME = "manifest.json"
        const val DICTIONARY_FILE_NAME = "dictionary.json"
        const val PLUGIN_FILE_NAME = "MakerPlayTranslator.js"

        fun parse(jsonText: String): TranslationModManifest? = runCatching {
            val root = Json.parseToJsonElement(jsonText).jsonObject
            if (root["format"]?.jsonPrimitive?.contentOrNull != FORMAT) return null
            TranslationModManifest(
                targetLanguage = root["targetLanguage"]?.jsonPrimitive?.contentOrNull ?: "",
                sourceLanguage = root["sourceLanguage"]?.jsonPrimitive?.contentOrNull ?: "auto",
                model = root["model"]?.jsonPrimitive?.contentOrNull ?: "",
                stringCount = root["stringCount"]?.jsonPrimitive?.contentOrNull?.toIntOrNull() ?: 0,
                translatedCount =
                    root["translatedCount"]?.jsonPrimitive?.contentOrNull?.toIntOrNull() ?: 0,
                failedCount = root["failedCount"]?.jsonPrimitive?.contentOrNull?.toIntOrNull() ?: 0,
                files = (root["files"] as? JsonObject)?.keys?.toList().orEmpty(),
                createdAtEpochMillis =
                    root["createdAtEpochMillis"]?.jsonPrimitive?.contentOrNull?.toLongOrNull() ?: 0L,
            )
        }.getOrNull()
    }
}

/**
 * Generates a translation mod for a game: translated copies of its
 * `data JSON files` under `<modRoot>/data/`, the full dictionary, a manifest,
 * and a standalone RPG Maker plugin carrying the dictionary for use outside
 * MakerPlay.
 *
 * Inside MakerPlay the mod is an overlay: the runtime serves these files
 * instead of the game's own, so the game folder is never modified and the
 * mod works for direct (no-copy) installs on read-only storage. Generation
 * is resumable through [TranslationCache]: strings already translated are
 * not sent to the provider again.
 */
class TranslationModGenerator(
    private val engine: TranslationEngine,
) {
    suspend fun generate(
        gameRoot: File,
        modRoot: File,
        config: TranslatorConfig,
        onProgress: (TranslationProgress) -> Unit = {},
    ): TranslationModManifest {
        val dataFiles = readRpgmDataFiles(gameRoot)
        require(dataFiles.isNotEmpty()) {
            "No RPG Maker data files found in this game folder"
        }
        val allStrings = dataFiles.flatMapTo(LinkedHashSet()) { it.strings }
        val locations = LinkedHashMap<String, MutableList<TextLocation>>()
        dataFiles.forEach { dataFile ->
            dataFile.locations.forEach { (text, places) ->
                locations.getOrPut(text) { mutableListOf() } += places
            }
        }
        // Inventory first: every text and where it is substituted, saved
        // in a separate folder inside the game folder (falling back to the
        // mod folder on read-only direct installs), so the run is
        // inspectable and resumable even if translation fails midway.
        writeTextInventory(gameRoot, modRoot, locations, emptyMap(), config)
        val contexts = locations.mapValues { (_, places) ->
            places.take(3).joinToString("; ") { "${it.kind} in ${it.file}" } +
                if (places.size > 3) " (+${places.size - 3} more)" else ""
        }
        val result = engine.translateAll(allStrings, config, contexts, onProgress)
        writeTextInventory(gameRoot, modRoot, locations, result.translations, config)

        val dataOut = File(modRoot, "data").apply { mkdirs() }
        // Drop stale files from a previous generation so a shrunk game does
        // not keep serving translations for maps that no longer exist.
        dataOut.listFiles()?.forEach { file ->
            if (file.isFile && dataFiles.none { it.fileName == file.name }) file.delete()
        }
        for (dataFile in dataFiles) {
            val translated = RpgmDataTranslator.apply(
                dataFile.fileName,
                dataFile.jsonText,
                result.translations,
            )
            File(dataOut, dataFile.fileName).writeText(translated, Charsets.UTF_8)
        }

        val dictionary = result.translations.filter { (source, translation) ->
            source != translation
        }
        File(modRoot, TranslationModManifest.DICTIONARY_FILE_NAME).writeText(
            buildJsonObject {
                put("targetLanguage", config.targetLanguage)
                putJsonObject("entries") {
                    dictionary.forEach { (source, translation) -> put(source, translation) }
                }
            }.toString(),
            Charsets.UTF_8,
        )
        File(modRoot, TranslationModManifest.PLUGIN_FILE_NAME).writeText(
            renderTranslatorPlugin(dictionary, config.targetLanguage),
            Charsets.UTF_8,
        )
        val manifest = TranslationModManifest(
            targetLanguage = config.targetLanguage,
            sourceLanguage = config.sourceLanguage,
            model = config.model,
            stringCount = allStrings.size,
            translatedCount = dictionary.size,
            failedCount = result.failed,
            files = dataFiles.map { it.fileName },
            createdAtEpochMillis = System.currentTimeMillis(),
        )
        File(modRoot, TranslationModManifest.FILE_NAME)
            .writeText(manifest.toJson(), Charsets.UTF_8)
        return manifest
    }
}

/** Folder inside the game folder holding the extracted text inventory. */
const val TEXT_INVENTORY_DIR = "makerplay-translation"

/**
 * Writes `texts.json` (id, source, translation, every place the string is
 * substituted: file + JSON path + kind) and `prompt.txt` (the exact
 * instructions the model works under) into `<game>/makerplay-translation/`,
 * or into the mod folder when the game folder is not writable. Returns the
 * directory used, or null when neither is writable.
 */
fun writeTextInventory(
    gameRoot: File,
    modRoot: File,
    locations: Map<String, List<TextLocation>>,
    translations: Map<String, String>,
    config: TranslatorConfig,
): File? {
    val candidates = listOf(File(gameRoot, TEXT_INVENTORY_DIR), File(modRoot, "texts"))
    val dir = candidates.firstOrNull { candidate ->
        runCatching { candidate.mkdirs() || candidate.isDirectory }.getOrDefault(false) &&
            candidate.canWrite()
    } ?: return null
    val inventory = buildJsonObject {
        put("format", "makerplay-text-inventory")
        put("version", 1)
        put("sourceLanguage", config.sourceLanguage)
        put("targetLanguage", config.targetLanguage)
        put("model", config.model)
        put("stringCount", locations.size)
        putJsonArray("strings") {
            locations.entries.forEachIndexed { id, (source, places) ->
                add(buildJsonObject {
                    put("id", id)
                    put("source", source)
                    translations[source]?.takeIf { it != source }?.let {
                        put("translation", it)
                    }
                    putJsonArray("locations") {
                        places.forEach { place ->
                            add(buildJsonObject {
                                put("file", place.file)
                                put("path", place.path)
                                put("kind", place.kind)
                            })
                        }
                    }
                })
            }
        }
    }
    runCatching {
        File(dir, "texts.json").writeText(inventory.toString(), Charsets.UTF_8)
        File(dir, "prompt.txt").writeText(
            OpenAiCompatibleClient().systemPrompt(config) + "\n",
            Charsets.UTF_8,
        )
    }
    return dir
}

/**
 * Standalone MV/MZ plugin with the dictionary baked in. It translates at
 * draw time, which also covers plugin-generated text the data overlay
 * cannot reach. Generated by MakerPlay; the dictionary is data, the hook
 * code is ours.
 */
fun renderTranslatorPlugin(dictionary: Map<String, String>, targetLanguage: String): String {
    val entriesJson = buildJsonObject {
        dictionary.forEach { (source, translation) -> put(source, translation) }
    }.toString()
    return """
        /*:
         * @target MV MZ
         * @plugindesc MakerPlay translation dictionary ($targetLanguage). Generated file.
         * @help
         * Translates known strings at draw time. Place after other plugins
         * that draw text. Generated by MakerPlay; regenerate instead of editing.
         */
        (() => {
          "use strict";
          const DICT = JSON.parse(${JsonPrimitive(entriesJson)});
          const translate = text =>
            typeof text === "string" && Object.prototype.hasOwnProperty.call(DICT, text)
              ? DICT[text]
              : text;
          const hook = (proto, name, argIndex) => {
            if (!proto || typeof proto[name] !== "function" || proto[name].__makerplayTranslator) return;
            const original = proto[name];
            const wrapper = function (...args) {
              if (args.length > argIndex) args[argIndex] = translate(args[argIndex]);
              return original.apply(this, args);
            };
            wrapper.__makerplayTranslator = true;
            proto[name] = wrapper;
          };
          const install = () => {
            if (typeof Game_Message !== "undefined") {
              hook(Game_Message.prototype, "add", 0);
              hook(Game_Message.prototype, "setSpeakerName", 0);
              const setChoices = Game_Message.prototype.setChoices;
              if (typeof setChoices === "function" && !setChoices.__makerplayTranslator) {
                const wrapper = function (choices, ...rest) {
                  return setChoices.call(this, (choices || []).map(translate), ...rest);
                };
                wrapper.__makerplayTranslator = true;
                Game_Message.prototype.setChoices = wrapper;
              }
            }
            if (typeof Window_Base !== "undefined") {
              hook(Window_Base.prototype, "drawText", 0);
              hook(Window_Base.prototype, "drawTextEx", 0);
            }
          };
          install();
          // Core scripts may load after plugins in some deployments.
          const timer = setInterval(() => {
            install();
            if (typeof Window_Base !== "undefined" && typeof Game_Message !== "undefined") {
              clearInterval(timer);
            }
          }, 250);
          setTimeout(() => clearInterval(timer), 30000);
        })();
    """.trimIndent() + "\n"
}

/** Loads the overlay data files of a generated mod, keyed by runtime path. */
fun loadTranslationOverlay(modRoot: File, dataPrefix: String): Map<String, ByteArray> {
    val dataDir = File(modRoot, "data")
    if (!dataDir.isDirectory) return emptyMap()
    val overlay = HashMap<String, ByteArray>()
    dataDir.listFiles { file -> file.isFile && file.name.endsWith(".json") }
        .orEmpty()
        .forEach { file ->
            runCatching { file.readBytes() }.getOrNull()?.let { bytes ->
                overlay[(dataPrefix + file.name).lowercase()] = bytes
                // Serve under both layouts: MV games ask for www/data/...,
                // MZ for data/..., and plugins guess either.
                overlay[("data/" + file.name).lowercase()] = bytes
                overlay[("www/data/" + file.name).lowercase()] = bytes
            }
        }
    return overlay
}

fun readTranslationManifest(modRoot: File): TranslationModManifest? {
    val file = File(modRoot, TranslationModManifest.FILE_NAME)
    if (!file.isFile) return null
    return runCatching { TranslationModManifest.parse(file.readText(Charsets.UTF_8)) }
        .getOrNull()
}
