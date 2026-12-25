package io.github.gdlbo.makerplay.vfs

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/**
 * The few `data/System.json` fields MakerPlay itself reads. Everything else
 * (switches, variables, terms, plugin blobs) is skipped by the typed parser
 * without allocation; modelling it would be slower than the DOM parse this
 * replaces.
 *
 * All fields are nullable: a missing or explicit-null field is `null`, and
 * each caller applies its own default, exactly as the previous per-field DOM
 * reads did.
 */
@Serializable
data class SystemJsonMetadata(
    val gameTitle: String? = null,
    val hasEncryptedImages: Boolean? = null,
    val hasEncryptedAudio: Boolean? = null,
    val encryptionKey: String? = null,
    val startMapId: Int? = null,
    val title1Name: String? = null,
    val title2Name: String? = null,
    val titleBgm: TitleBgm? = null,
) {
    @Serializable
    data class TitleBgm(
        val name: String? = null,
    )

    companion object {
        private val json = Json { ignoreUnknownKeys = true }

        /**
         * Parses [text] (a leading UTF-8 BOM is tolerated), or returns null
         * when it is not a JSON object at all — including CryptoJS-protected
         * payloads, whose recovery is the caller's job.
         *
         * The typed parse is stricter than the DOM reads it replaces: a
         * hand-edited file with e.g. `"encryptionKey":123`,
         * `"startMapId":7.0` or `"titleBgm":{"name":42}` fails it wholesale,
         * where DOM tolerated each field on its own. Any typed failure
         * therefore falls back to the old DOM extraction, so such games keep
         * mounting and prefetching exactly as before; only well-typed files
         * take the fast path.
         */
        fun parse(text: String): SystemJsonMetadata? {
            val cleaned = text.removePrefix(UTF8_BOM)
            return try {
                json.decodeFromString(serializer(), cleaned)
            } catch (_: Exception) {
                parseDom(cleaned)
            }
        }

        private fun parseDom(text: String): SystemJsonMetadata? = try {
            val system = Json.parseToJsonElement(text).jsonObject
            SystemJsonMetadata(
                gameTitle = system["gameTitle"]?.jsonPrimitive?.contentOrNull,
                hasEncryptedImages = system["hasEncryptedImages"]?.jsonPrimitive?.booleanOrNull,
                hasEncryptedAudio = system["hasEncryptedAudio"]?.jsonPrimitive?.booleanOrNull,
                encryptionKey = system["encryptionKey"]?.jsonPrimitive?.contentOrNull,
                startMapId = system["startMapId"]?.jsonPrimitive?.intOrNull,
                title1Name = system["title1Name"]?.jsonPrimitive?.contentOrNull,
                title2Name = system["title2Name"]?.jsonPrimitive?.contentOrNull,
                titleBgm = (system["titleBgm"] as? JsonObject)?.let { titleBgm ->
                    TitleBgm(name = titleBgm["name"]?.jsonPrimitive?.contentOrNull)
                },
            )
        } catch (_: Exception) {
            null
        }

        private const val UTF8_BOM = "\uFEFF"
    }
}
