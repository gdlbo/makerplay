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
 * Client for OpenAI-compatible endpoints, Responses API first.
 *
 * One request carries a JSON array of source strings and asks for a JSON
 * object `{"translations":[...]}` of the same length and order. Requests go
 * to `/responses` (structured output under `text.format`, `store=false`:
 * batches are independent, no conversation is kept) and fall back to
 * `/chat/completions` on endpoints that do not implement Responses; the
 * fallback is remembered per endpoint and model so a bulk run probes only
 * once. Structured output and temperature are likewise dropped when a
 * server rejects them. The reply content is parsed tolerantly: code
 * fences, a bare array, or an object keyed by index are all accepted,
 * since smaller local models rarely follow the format exactly.
 */
class OpenAiCompatibleClient(
    private val transport: HttpTransport = UrlConnectionTransport(),
    private val maxAttempts: Int = 3,
) : TranslationProvider {

    override suspend fun translateBatch(
        texts: List<String>,
        config: TranslatorConfig,
    ): List<String> = translateBatch(texts, List(texts.size) { "" }, config)

    /** What an endpoint turned out to support; learned once, then reused. */
    private class Capabilities {
        @Volatile var responses: Boolean = true
        @Volatile var structuredOutput: Boolean = true
        @Volatile var temperature: Boolean = true
        @Volatile var store: Boolean = true
        /** Chat-completions output-limit field the server accepts. */
        @Volatile var chatOutputField: String? = "max_completion_tokens"
        /** Provider-side output cap below the configured one, when learned. */
        @Volatile var outputCap: Int = Int.MAX_VALUE
        /** Highest reasoning effort index the endpoint accepted. */
        @Volatile var reasoningCap: Int = Int.MAX_VALUE
        @Volatile var reasoning: Boolean = true
    }

    private val capabilities = java.util.concurrent.ConcurrentHashMap<String, Capabilities>()

    private fun capabilitiesFor(config: TranslatorConfig): Capabilities =
        capabilities.getOrPut(config.normalizedBaseUrl() + "|" + config.model.trim()) {
            Capabilities()
        }

    override suspend fun translateBatch(
        texts: List<String>,
        contexts: List<String>,
        config: TranslatorConfig,
    ): List<String> {
        if (texts.isEmpty()) return emptyList()
        config.validationProblems().firstOrNull()?.let { problem ->
            throw TranslatorException(TranslatorErrorKind.INVALID_CONFIG, problem)
        }
        val caps = capabilitiesFor(config)
        var attempt = 0
        while (true) {
            coroutineContext.ensureActive()
            attempt++
            val useResponses = caps.responses
            val outputLimit = minOf(config.maxOutputTokens, caps.outputCap)
            val response = try {
                withContext(Dispatchers.IO) {
                    transport.execute(
                        request(texts, contexts, config, useResponses, caps, outputLimit),
                    )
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
            val body = response.body.lowercase()
            when {
                response.statusCode in 200..299 -> {
                    if (isTruncated(response.body)) {
                        throw TranslatorException(
                            TranslatorErrorKind.BAD_RESPONSE,
                            "output token limit reached; the batch needs splitting",
                        )
                    }
                    return parseTranslations(response.body, texts.size)
                        ?: throw TranslatorException(
                            TranslatorErrorKind.BAD_RESPONSE,
                            "The model did not return ${texts.size} translations in the expected format",
                        )
                }

                // Endpoint without the Responses API: switch for good.
                useResponses && response.statusCode in listOf(404, 405, 501) -> {
                    caps.responses = false
                    attempt--
                }

                response.statusCode == 400 || response.statusCode == 422 -> {
                    when {
                        caps.reasoning && config.reasoningEffort != "default" &&
                            (body.contains("reasoning") || body.contains("thinking")) -> {
                            // Unsupported level (or parameter): step down the
                            // ladder, finally omit it entirely.
                            val current = minOf(
                                TranslatorConfig.REASONING_EFFORTS.indexOf(config.reasoningEffort),
                                caps.reasoningCap,
                            )
                            if (current <= 1) {
                                caps.reasoning = false
                            } else {
                                caps.reasoningCap = current - 1
                            }
                            attempt--
                        }
                        caps.structuredOutput &&
                            (body.contains("response_format") || body.contains("text.format") ||
                                body.contains("json_schema") || body.contains("structured")) -> {
                            caps.structuredOutput = false
                            attempt--
                        }
                        caps.temperature && body.contains("temperature") -> {
                            // Reasoning models only accept the default temperature.
                            caps.temperature = false
                            attempt--
                        }
                        useResponses && caps.store && body.contains("store") -> {
                            caps.store = false
                            attempt--
                        }
                        body.contains("max_output_tokens") || body.contains("max_tokens") ||
                            body.contains("max_completion_tokens") -> {
                            when {
                                !useResponses && caps.chatOutputField == "max_completion_tokens" -> {
                                    caps.chatOutputField = "max_tokens"
                                    attempt--
                                }
                                outputLimit > MIN_OUTPUT_LIMIT -> {
                                    // Configured cap is above what the model
                                    // allows; halve and remember.
                                    caps.outputCap = maxOf(MIN_OUTPUT_LIMIT, outputLimit / 2)
                                    attempt--
                                }
                                else -> throw badResponse(response)
                            }
                        }
                        useResponses -> {
                            // Responses-shaped request rejected for another
                            // reason (unknown field, unsupported API, ...):
                            // chat completions is the wider dialect.
                            caps.responses = false
                            attempt--
                        }
                        else -> throw badResponse(response)
                    }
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

                else -> throw badResponse(response)
            }
        }
    }

    private fun badResponse(response: HttpResponse): TranslatorException =
        TranslatorException(
            TranslatorErrorKind.BAD_RESPONSE,
            providerError(response)
                ?: "Translation endpoint returned HTTP ${response.statusCode}",
        )

    /** True when generation stopped at the output cap instead of finishing. */
    private fun isTruncated(body: String): Boolean = runCatching {
        val root = Json.parseToJsonElement(body).jsonObject
        val incompleteReason = root["incomplete_details"]?.jsonObject
            ?.get("reason")?.jsonPrimitive?.contentOrNull
        val finishReason = root["choices"]?.jsonArray?.firstOrNull()?.jsonObject
            ?.get("finish_reason")?.jsonPrimitive?.contentOrNull
        incompleteReason == "max_output_tokens" || finishReason == "length"
    }.getOrDefault(false)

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

    private fun translationsSchema(): JsonObject = buildJsonObject {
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

    private fun batchPayload(texts: List<String>, contexts: List<String>): String =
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
        }.toString()

    /**
     * The effort value this endpoint/model actually takes: the configured
     * level capped by what was learned, clamped to the provider's ladder
     * (Groq gpt-oss cannot turn reasoning off and tops out at high;
     * DeepSeek chat takes low/high/max). Null sends nothing.
     */
    private fun mappedEffort(
        config: TranslatorConfig,
        caps: Capabilities,
        useResponses: Boolean,
    ): String? {
        if (config.reasoningEffort == "default") return null
        val ladder = TranslatorConfig.REASONING_EFFORTS
        var index = minOf(ladder.indexOf(config.reasoningEffort), caps.reasoningCap)
        if (index <= 0) return null
        val host = runCatching {
            java.net.URI(config.normalizedBaseUrl()).host.orEmpty()
        }.getOrDefault("")
        val model = config.model.lowercase()
        when {
            host.contains("groq") || model.contains("gpt-oss") -> {
                // low/medium/high only, no off.
                index = index.coerceIn(ladder.indexOf("low"), ladder.indexOf("high"))
            }
            host.contains("deepseek") && !useResponses -> {
                index = when (ladder[index]) {
                    "none" -> ladder.indexOf("none")
                    "minimal", "low" -> ladder.indexOf("low")
                    "medium", "high", "xhigh" -> ladder.indexOf("high")
                    else -> ladder.indexOf("max")
                }
            }
        }
        return ladder[index]
    }

    private fun request(
        texts: List<String>,
        contexts: List<String>,
        config: TranslatorConfig,
        useResponses: Boolean,
        caps: Capabilities,
        outputLimit: Int,
    ): HttpRequest {
        val payload = batchPayload(texts, contexts)
        val effort = if (caps.reasoning) {
            mappedEffort(config, caps, useResponses)
        } else {
            null
        }
        val body = if (useResponses) {
            buildJsonObject {
                put("model", config.model.trim())
                put("instructions", systemPrompt(config))
                put("input", payload)
                // Batches are independent; keep no server-side conversation.
                if (caps.store) put("store", false)
                if (caps.temperature) put("temperature", config.temperature)
                put("max_output_tokens", outputLimit)
                effort?.let { putJsonObject("reasoning") { put("effort", it) } }
                if (caps.structuredOutput) {
                    putJsonObject("text") {
                        putJsonObject("format") {
                            put("type", "json_schema")
                            put("name", "translations")
                            put("strict", true)
                            put("schema", translationsSchema())
                        }
                    }
                }
            }
        } else {
            buildJsonObject {
                put("model", config.model.trim())
                if (caps.temperature) put("temperature", config.temperature)
                caps.chatOutputField?.let { put(it, outputLimit) }
                if (effort != null) {
                    val host = runCatching {
                        java.net.URI(config.normalizedBaseUrl()).host.orEmpty()
                    }.getOrDefault("")
                    when {
                        host.contains("openrouter") -> putJsonObject("reasoning") {
                            put("effort", effort)
                            put("enabled", effort != "none")
                        }
                        host.contains("deepseek") -> {
                            putJsonObject("thinking") {
                                put("type", if (effort == "none") "disabled" else "enabled")
                            }
                            if (effort != "none") put("reasoning_effort", effort)
                        }
                        else -> put("reasoning_effort", effort)
                    }
                }
                if (caps.structuredOutput) {
                    putJsonObject("response_format") {
                        put("type", "json_schema")
                        putJsonObject("json_schema") {
                            put("name", "translations")
                            put("strict", true)
                            put("schema", translationsSchema())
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
                        put("content", payload)
                    })
                }
            }
        }
        return HttpRequest(
            method = "POST",
            url = if (useResponses) config.responsesUrl() else config.chatCompletionsUrl(),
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
        private const val MIN_OUTPUT_LIMIT = 1_024

        internal fun parseModelIds(body: String): List<String> = runCatching {
            Json.parseToJsonElement(body).jsonObject["data"]?.jsonArray
                ?.mapNotNull { it.jsonObject["id"]?.jsonPrimitive?.contentOrNull }
                .orEmpty()
        }.getOrDefault(emptyList())

        /**
         * Extracts the translation array from a Responses or chat-completions
         * response. Returns null unless exactly [expected] strings are found.
         */
        internal fun parseTranslations(body: String, expected: Int): List<String>? {
            val content = runCatching {
                val root = Json.parseToJsonElement(body).jsonObject
                // Responses: output[] message items with output_text parts;
                // reasoning/compaction items may precede the message.
                val fromOutput = root["output"]?.jsonArray
                    ?.mapNotNull { it as? JsonObject }
                    ?.filter { it["type"]?.jsonPrimitive?.contentOrNull == "message" }
                    ?.flatMap { message ->
                        message["content"]?.jsonArray.orEmpty()
                            .mapNotNull { it as? JsonObject }
                            .filter {
                                it["type"]?.jsonPrimitive?.contentOrNull == "output_text"
                            }
                            .mapNotNull { it["text"]?.jsonPrimitive?.contentOrNull }
                    }
                    ?.joinToString("")
                    ?.takeIf { it.isNotBlank() }
                fromOutput
                    ?: root["output_text"]?.jsonPrimitive?.contentOrNull
                    ?: root["choices"]?.jsonArray?.firstOrNull()?.jsonObject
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
