package io.github.gdlbo.makerplay.translator

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URI
import kotlin.coroutines.coroutineContext

/** Failure categories the UI can explain without showing raw provider text. */
enum class TranslatorErrorKind {
    /** Bad or missing API key (401/403). */
    AUTH,

    /** Provider throttled the request and retries ran out (429). */
    RATE_LIMITED,

    /** Provider or network failure (5xx, IO, timeout). */
    UNAVAILABLE,

    /** The endpoint answered, but not with a usable translation payload. */
    BAD_RESPONSE,

    /** The config itself is unusable; no request was sent. */
    INVALID_CONFIG,
}

class TranslatorException(
    val kind: TranslatorErrorKind,
    message: String,
    cause: Throwable? = null,
) : Exception(message, cause)

/** Raw HTTP exchange, injectable so the client is unit-testable offline. */
fun interface HttpTransport {
    fun execute(request: HttpRequest): HttpResponse
}

data class HttpRequest(
    val method: String,
    val url: String,
    val headers: Map<String, String>,
    val body: String?,
)

data class HttpResponse(
    val statusCode: Int,
    val body: String,
    val retryAfterSeconds: Long? = null,
)

/** Default transport on [HttpURLConnection]; no extra dependency needed. */
class UrlConnectionTransport(
    private val connectTimeoutMillis: Int = 15_000,
    private val readTimeoutMillis: Int = 180_000,
) : HttpTransport {
    override fun execute(request: HttpRequest): HttpResponse {
        val connection = URI(request.url).toURL().openConnection() as HttpURLConnection
        try {
            connection.requestMethod = request.method
            connection.connectTimeout = connectTimeoutMillis
            connection.readTimeout = readTimeoutMillis
            connection.instanceFollowRedirects = false
            request.headers.forEach { (name, value) -> connection.setRequestProperty(name, value) }
            if (request.body != null) {
                connection.doOutput = true
                connection.outputStream.use { stream ->
                    stream.write(request.body.toByteArray(Charsets.UTF_8))
                }
            }
            val status = connection.responseCode
            val stream = if (status in 200..299) connection.inputStream else connection.errorStream
            val body = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
            return HttpResponse(
                statusCode = status,
                body = body,
                retryAfterSeconds = connection.getHeaderField("Retry-After")?.toLongOrNull(),
            )
        } finally {
            connection.disconnect()
        }
    }
}

/**
 * Anything that can translate a batch of strings. Implementations must
 * return exactly one translation per input, in order, or throw
 * [TranslatorException].
 */
interface TranslationProvider {
    suspend fun translateBatch(texts: List<String>, config: TranslatorConfig): List<String>

    /**
     * Same, with a per-string context hint (where the text appears in the
     * game: dialogue, choice, item name, ...). Providers that do not use
     * context fall back to the plain batch.
     */
    suspend fun translateBatch(
        texts: List<String>,
        contexts: List<String>,
        config: TranslatorConfig,
    ): List<String> = translateBatch(texts, config)

    /** Cheap reachability/auth check; returns model ids when the endpoint lists them. */
    suspend fun testConnection(config: TranslatorConfig): List<String>
}

/**
 * Chat-completions client for OpenAI-compatible endpoints.
 *
 * One request carries a JSON array of source strings and asks for a JSON
 * object `{"translations":[...]}` of the same length and order. Structured
 * output (`response_format`) is requested first and dropped on a 400 that
 * mentions it, because several compatible servers reject the field. The
 * reply content is parsed tolerantly: code fences, a bare array, or an
 * object keyed by index are all accepted, since smaller local models rarely
 * follow the format exactly.
 */
class OpenAiCompatibleClient(
    private val transport: HttpTransport = UrlConnectionTransport(),
    private val maxAttempts: Int = 3,
) : TranslationProvider {

    override suspend fun translateBatch(
        texts: List<String>,
        config: TranslatorConfig,
    ): List<String> = translateBatch(texts, List(texts.size) { "" }, config)

    override suspend fun translateBatch(
        texts: List<String>,
        contexts: List<String>,
        config: TranslatorConfig,
    ): List<String> {
        if (texts.isEmpty()) return emptyList()
        config.validationProblems().firstOrNull()?.let { problem ->
            throw TranslatorException(TranslatorErrorKind.INVALID_CONFIG, problem)
        }
        var structuredOutput = true
        var sendTemperature = true
        var attempt = 0
        while (true) {
            coroutineContext.ensureActive()
            attempt++
            val response = try {
                withContext(Dispatchers.IO) {
                    transport.execute(chatRequest(texts, contexts, config, structuredOutput, sendTemperature))
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (io: IOException) {
                if (attempt >= maxAttempts) {
                    throw TranslatorException(
                        TranslatorErrorKind.UNAVAILABLE,
                        "Could not reach the translation endpoint: ${io.message ?: io.javaClass.simpleName}",
                        io,
                    )
                }
                delay(backoffMillis(attempt, null))
                continue
            }
            when {
                response.statusCode in 200..299 -> {
                    val translations = parseTranslations(response.body, texts.size)
                        ?: throw TranslatorException(
                            TranslatorErrorKind.BAD_RESPONSE,
                            "The model did not return ${texts.size} translations in the expected format",
                        )
                    return translations
                }

                response.statusCode == 400 && structuredOutput &&
                    response.body.contains("response_format", ignoreCase = true) -> {
                    // Compatible server without structured output; retry plain.
                    structuredOutput = false
                    attempt-- // not a real failure, do not burn a retry
                }

                response.statusCode == 400 && sendTemperature &&
                    response.body.contains("temperature", ignoreCase = true) -> {
                    // Reasoning models only accept the default temperature.
                    sendTemperature = false
                    attempt--
                }

                response.statusCode == 401 || response.statusCode == 403 -> throw TranslatorException(
                    TranslatorErrorKind.AUTH,
                    providerError(response) ?: "The endpoint rejected the API key",
                )

                response.statusCode == 429 || response.statusCode >= 500 -> {
                    if (attempt >= maxAttempts) {
                        throw TranslatorException(
                            if (response.statusCode == 429) {
                                TranslatorErrorKind.RATE_LIMITED
                            } else {
                                TranslatorErrorKind.UNAVAILABLE
                            },
                            providerError(response)
                                ?: "Translation endpoint returned HTTP ${response.statusCode}",
                        )
                    }
                    delay(backoffMillis(attempt, response.retryAfterSeconds))
                }

                else -> throw TranslatorException(
                    TranslatorErrorKind.BAD_RESPONSE,
                    providerError(response)
                        ?: "Translation endpoint returned HTTP ${response.statusCode}",
                )
            }
        }
    }

    override suspend fun testConnection(config: TranslatorConfig): List<String> {
        config.validationProblems().firstOrNull()?.let { problem ->
            throw TranslatorException(TranslatorErrorKind.INVALID_CONFIG, problem)
        }
        val response = try {
            withContext(Dispatchers.IO) {
                transport.execute(
                    HttpRequest(
                        method = "GET",
                        url = config.modelsUrl(),
                        headers = headers(config),
                        body = null,
                    ),
                )
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (io: IOException) {
            throw TranslatorException(
                TranslatorErrorKind.UNAVAILABLE,
                "Could not reach the translation endpoint: ${io.message ?: io.javaClass.simpleName}",
                io,
            )
        }
        return when {
            response.statusCode in 200..299 -> parseModelIds(response.body)
            response.statusCode == 401 || response.statusCode == 403 -> throw TranslatorException(
                TranslatorErrorKind.AUTH,
                providerError(response) ?: "The endpoint rejected the API key",
            )
            // Some compatible servers do not implement /models; the chat
            // endpoint may still work, so report success without a list.
            response.statusCode == 404 || response.statusCode == 405 -> emptyList()
            else -> throw TranslatorException(
                TranslatorErrorKind.UNAVAILABLE,
                providerError(response)
                    ?: "Translation endpoint returned HTTP ${response.statusCode}",
            )
        }
    }

    private fun headers(config: TranslatorConfig): Map<String, String> = buildMap {
        put("Content-Type", "application/json")
        put("Accept", "application/json")
        if (config.apiKey.isNotBlank()) {
            put("Authorization", "Bearer ${config.apiKey.trim()}")
        }
        // OpenRouter attribution headers; harmless elsewhere.
        put("HTTP-Referer", "https://github.com/gdlbo/makerplay")
        put("X-Title", "MakerPlay")
    }

    private fun chatRequest(
        texts: List<String>,
        contexts: List<String>,
        config: TranslatorConfig,
        structuredOutput: Boolean,
        sendTemperature: Boolean = true,
    ): HttpRequest {
        val body = buildJsonObject {
            put("model", config.model.trim())
            if (sendTemperature) put("temperature", config.temperature)
            if (structuredOutput) {
                // Strict JSON schema first (OpenAI structured outputs);
                // servers that reject it get a plain retry via the 400
                // fallback in translateBatch.
                putJsonObject("response_format") {
                    put("type", "json_schema")
                    putJsonObject("json_schema") {
                        put("name", "translations")
                        put("strict", true)
                        putJsonObject("schema") {
                            put("type", "object")
                            put("additionalProperties", false)
                            putJsonArray("required") { add(JsonPrimitive("translations")) }
                            putJsonObject("properties") {
                                putJsonObject("translations") {
                                    put("type", "array")
                                    putJsonObject("items") { put("type", "string") }
                                }
                            }
                        }
                    }
                }
            }
            putJsonArray("messages") {
                add(buildJsonObject {
                    put("role", "system")
                    put("content", systemPrompt(config))
                })
                add(buildJsonObject {
                    put("role", "user")
                    put(
                        "content",
                        buildJsonObject {
                            putJsonArray("items") {
                                texts.forEachIndexed { index, text ->
                                    add(buildJsonObject {
                                        put("id", index)
                                        val context = contexts.getOrNull(index).orEmpty()
                                        if (context.isNotBlank()) put("context", context)
                                        put("text", text)
                                    })
                                }
                            }
                        }.toString(),
                    )
                })
            }
        }
        return HttpRequest(
            method = "POST",
            url = config.chatCompletionsUrl(),
            headers = headers(config),
            body = body.toString(),
        )
    }

    /**
     * Static instruction prefix, identical for every batch of a run so
     * provider prompt caching can reuse it; only the user message (the
     * batch itself) changes. Glossary and custom instructions are part
     * of the stable prefix for the same reason.
     */
    internal fun systemPrompt(config: TranslatorConfig): String = buildString {
        val target = translatorLanguageName(config.targetLanguage)
        val source = if (config.sourceLanguage == TranslatorConfig.SOURCE_AUTO) {
            "the source language (detect it from the text)"
        } else {
            translatorLanguageName(config.sourceLanguage)
        }
        append("You are a professional video game translator localizing an RPG Maker ")
        append("MV/MZ game from $source into $target. You translate in batches ahead ")
        append("of time; the result is baked into the game data, so every line must ")
        append("stand on its own in its window.\n\n")
        append("Input: one JSON object {\"items\":[{\"id\":0,\"context\":\"...\",")
        append("\"text\":\"...\"}, ...]}. \"context\" says where the text appears ")
        append("(dialogue, choice, speaker name, item name, menu term, the map or ")
        append("file it came from). Context is a hint for tone and length only: ")
        append("never translate it, never copy it into the output.\n")
        append("Output: ONLY one JSON object {\"translations\":[\"...\", ...]} with ")
        append("exactly one string per item, in the same order as the ids. No ")
        append("explanations, no markdown fences, no extra keys, never merge, split, ")
        append("drop or reorder items.\n\n")
        append("Rules:\n")
        append("- Tokens like \u27e6MP0\u27e7 are engine codes (color, variable, icon, ")
        append("name substitution). Copy every token into the translation exactly ")
        append("once, unchanged, where it belongs grammatically.\n")
        append("- Keep line breaks (\\n) in the same places: message windows do not ")
        append("wrap text, so a line must stay about as long as the original.\n")
        append("- Dialogue: natural spoken $target, keep the speaker's tone, ")
        append("politeness level and verbal tics; do not add or remove meaning.\n")
        append("- Choices, menu terms, item/skill/state names: short noun phrases, ")
        append("no trailing period, fit a narrow window.\n")
        append("- Names of people and places: one consistent rendering across the ")
        append("whole batch; transliterate when natural, translate only when the ")
        append("name is a plain description.\n")
        append("- Numbers, formulas and markup stay byte-identical.\n")
        append("- If a string is already in $target or is not natural language, ")
        append("return it unchanged.")
        if (config.glossary.isNotEmpty()) {
            append("\n\nGlossary (always use exactly these translations):")
            config.glossary.entries.take(MAX_GLOSSARY_ENTRIES).forEach { (source, translation) ->
                append("\n- $source -> $translation")
            }
        }
        if (config.customPrompt.isNotBlank()) {
            append("\n\nAdditional instructions: ")
            append(config.customPrompt.trim())
        }
    }

    private fun backoffMillis(attempt: Int, retryAfterSeconds: Long?): Long {
        val retryAfter = retryAfterSeconds?.times(1000)?.coerceIn(0, 30_000)
        if (retryAfter != null) return retryAfter
        return (1_000L shl (attempt - 1)).coerceAtMost(8_000L)
    }

    private fun providerError(response: HttpResponse): String? = runCatching {
        val root = Json.parseToJsonElement(response.body).jsonObject
        val error = root["error"]
        val message = when (error) {
            is JsonObject -> error["message"]?.jsonPrimitive?.contentOrNull
            is JsonPrimitive -> error.contentOrNull
            else -> root["message"]?.jsonPrimitive?.contentOrNull
        }
        message?.take(300)?.takeIf { it.isNotBlank() }
    }.getOrNull()

    companion object {
        private const val MAX_GLOSSARY_ENTRIES = 200

        internal fun parseModelIds(body: String): List<String> = runCatching {
            Json.parseToJsonElement(body).jsonObject["data"]?.jsonArray
                ?.mapNotNull { it.jsonObject["id"]?.jsonPrimitive?.contentOrNull }
                .orEmpty()
        }.getOrDefault(emptyList())

        /**
         * Extracts the translation array from a chat-completions response.
         * Returns null unless exactly [expected] strings are found.
         */
        internal fun parseTranslations(body: String, expected: Int): List<String>? {
            val content = runCatching {
                Json.parseToJsonElement(body).jsonObject["choices"]?.jsonArray
                    ?.firstOrNull()?.jsonObject
                    ?.get("message")?.jsonObject
                    ?.get("content")?.jsonPrimitive?.contentOrNull
            }.getOrNull() ?: return null
            return parseTranslationContent(content, expected)
        }

        internal fun parseTranslationContent(content: String, expected: Int): List<String>? {
            val cleaned = content.trim()
                .removePrefix("```json").removePrefix("```")
                .removeSuffix("```")
                .trim()
            // Models sometimes wrap the JSON in prose; take the outermost
            // object or array span.
            val candidates = listOf(cleaned) + listOfNotNull(
                spanOf(cleaned, '{', '}'),
                spanOf(cleaned, '[', ']'),
            )
            for (candidate in candidates) {
                val parsed = runCatching { Json.parseToJsonElement(candidate) }.getOrNull()
                    ?: continue
                val strings = when (parsed) {
                    is JsonArray -> parsed.map { (it as? JsonPrimitive)?.contentOrNull }
                    is JsonObject -> {
                        val array = (parsed["translations"] ?: parsed["t"] ?: parsed["results"])
                            as? JsonArray
                        if (array != null) {
                            array.map { (it as? JsonPrimitive)?.contentOrNull }
                        } else {
                            // {"0": "...", "1": "..."} keyed by index.
                            val byIndex = parsed.entries.mapNotNull { (key, value) ->
                                val index = key.toIntOrNull() ?: return@mapNotNull null
                                val text = (value as? JsonPrimitive)?.contentOrNull
                                    ?: return@mapNotNull null
                                index to text
                            }.toMap()
                            if (byIndex.size == expected) {
                                (0 until expected).map { byIndex[it] }
                            } else {
                                null
                            }
                        }
                    }
                    else -> null
                }
                if (strings != null && strings.size == expected && strings.all { it != null }) {
                    @Suppress("UNCHECKED_CAST")
                    return strings as List<String>
                }
            }
            return null
        }

        private fun spanOf(text: String, open: Char, close: Char): String? {
            val start = text.indexOf(open)
            val end = text.lastIndexOf(close)
            return if (start >= 0 && end > start) text.substring(start, end + 1) else null
        }
    }
}
