package io.github.gdlbo.makerplay.translator

import java.net.URI

/**
 * Connection and behaviour settings for the built-in translator.
 *
 * The provider is any OpenAI-compatible endpoint: OpenAI, OpenRouter,
 * DeepSeek, a local LM Studio / Ollama / llama.cpp server, and so on.
 * Requests go to the Responses API first and fall back to chat completions
 * on endpoints that do not implement it. [baseUrl] is the API root
 * (`https://api.openai.com/v1`); a trailing `/responses` or
 * `/chat/completions` pasted by the user is stripped during normalization.
 */
data class TranslatorConfig(
    val baseUrl: String = DEFAULT_BASE_URL,
    val apiKey: String = "",
    val model: String = DEFAULT_MODEL,
    /** ISO code of the game language, or [SOURCE_AUTO] to let the model detect it. */
    val sourceLanguage: String = SOURCE_AUTO,
    /** ISO code of the language to translate into. */
    val targetLanguage: String = "ru",
    val temperature: Double = 0.2,
    /** Maximum strings per request. */
    val batchSize: Int = 40,
    /** Maximum source characters per request; batches split earlier when hit. */
    val maxCharsPerBatch: Int = 12_000,
    /** Requests in flight at once during a bulk (mod generation) run. */
    val parallelBatches: Int = 2,
    /**
     * Model context window in tokens. Batches are sized so the estimated
     * prompt + batch + reserved output stays inside it.
     */
    val contextLimitTokens: Int = DEFAULT_CONTEXT_LIMIT_TOKENS,
    /** Hard cap on generated tokens per request, sent to the provider. */
    val maxOutputTokens: Int = DEFAULT_MAX_OUTPUT_TOKENS,
    /**
     * Reasoning effort: one of [REASONING_EFFORTS]. Translation rarely needs
     * thinking, so the default is off; providers that cannot disable it get
     * their lowest level, and unsupported levels step down automatically.
     */
    val reasoningEffort: String = DEFAULT_REASONING_EFFORT,
    /** Exact source -> translation overrides, also sent to the model as a glossary. */
    val glossary: Map<String, String> = emptyMap(),
    /** Extra user instructions appended to the system prompt. */
    val customPrompt: String = "",
) {
    init {
        require(batchSize in 1..200) { "batchSize must be between 1 and 200" }
        require(maxCharsPerBatch in 500..200_000) { "maxCharsPerBatch is out of range" }
        require(parallelBatches in 1..8) { "parallelBatches must be between 1 and 8" }
        require(temperature in 0.0..2.0) { "temperature must be between 0 and 2" }
        require(contextLimitTokens in 2_048..4_000_000) {
            "contextLimitTokens is out of range"
        }
        require(maxOutputTokens in 256..1_000_000) { "maxOutputTokens is out of range" }
        require(reasoningEffort in REASONING_EFFORTS) {
            "reasoningEffort must be one of $REASONING_EFFORTS"
        }
    }

    /** API root without a trailing slash or endpoint suffix. */
    fun normalizedBaseUrl(): String {
        var url = baseUrl.trim().trimEnd('/')
        for (suffix in listOf("/chat/completions", "/responses")) {
            if (url.endsWith(suffix, ignoreCase = true)) {
                url = url.dropLast(suffix.length).trimEnd('/')
                break
            }
        }
        return url
    }

    fun responsesUrl(): String = normalizedBaseUrl() + "/responses"

    fun chatCompletionsUrl(): String = normalizedBaseUrl() + "/chat/completions"

    fun modelsUrl(): String = normalizedBaseUrl() + "/models"

    /**
     * Problems that make the config unusable, in user-facing terms. Empty when
     * the config can be used. A missing API key is only a problem for remote
     * endpoints: local servers usually accept any or no key.
     */
    fun validationProblems(): List<String> {
        val problems = mutableListOf<String>()
        val url = normalizedBaseUrl()
        val uri = runCatching { URI(url) }.getOrNull()
        when {
            url.isBlank() -> problems += "API base URL is empty"
            uri == null || uri.host.isNullOrBlank() ->
                problems += "API base URL is not a valid URL"
            uri.scheme != "https" && uri.scheme != "http" ->
                problems += "API base URL must start with http:// or https://"
            uri.scheme == "http" && !isLocalHost(uri.host) ->
                problems += "Plain http:// is only allowed for local servers " +
                    "(localhost or a private network address)"
        }
        if (maxOutputTokens >= contextLimitTokens) {
            problems += "Output token limit must be smaller than the context limit"
        }
        if (model.isBlank()) problems += "Model name is empty"
        if (targetLanguage.isBlank()) problems += "Target language is not selected"
        if (apiKey.isBlank() && uri != null && !isLocalHost(uri.host.orEmpty())) {
            problems += "API key is empty"
        }
        return problems
    }

    fun isUsable(): Boolean = validationProblems().isEmpty()

    /**
     * Estimated input-token budget for one batch: the context window minus
     * the reserved output and the static prompt (instructions, glossary,
     * custom prompt), with headroom for estimate error.
     */
    fun batchInputTokenBudget(): Int {
        val promptTokens = estimateTokens(customPrompt) +
            glossary.entries.sumOf { estimateTokens(it.key) + estimateTokens(it.value) + 4 } +
            PROMPT_RESERVE_TOKENS
        return (contextLimitTokens - maxOutputTokens - promptTokens)
            .coerceAtLeast(MIN_BATCH_INPUT_TOKENS)
    }

    companion object {
        const val DEFAULT_BASE_URL = "https://api.openai.com/v1"
        const val DEFAULT_MODEL = "gpt-6-luna"
        const val SOURCE_AUTO = "auto"
        const val DEFAULT_CONTEXT_LIMIT_TOKENS = 128_000
        const val DEFAULT_MAX_OUTPUT_TOKENS = 8_192
        const val DEFAULT_REASONING_EFFORT = "none"

        /** Effort ladder, lowest first; "default" sends nothing. */
        val REASONING_EFFORTS = listOf(
            "default", "none", "minimal", "low", "medium", "high", "xhigh", "max",
        )
        private const val PROMPT_RESERVE_TOKENS = 2_048
        private const val MIN_BATCH_INPUT_TOKENS = 512

        /**
         * Conservative token estimate without a tokenizer: CJK characters
         * are about one token each, everything else about three to four
         * characters per token. Overestimating is the safe direction here.
         */
        fun estimateTokens(text: String): Int {
            var tokens = 0.0
            for (char in text) {
                tokens += if (char.code in 0x2E80..0x9FFF ||
                    char.code in 0xF900..0xFAFF ||
                    char.code in 0xAC00..0xD7AF
                ) {
                    1.0
                } else {
                    0.34
                }
            }
            return kotlin.math.ceil(tokens).toInt()
        }

        /** True for loopback and RFC1918 / link-local hosts (local LLM servers). */
        fun isLocalHost(host: String): Boolean {
            val normalized = host.trim().trim('[', ']').lowercase()
            if (normalized == "localhost" || normalized.endsWith(".local")) return true
            if (normalized == "::1") return true
            val parts = normalized.split('.')
            if (parts.size != 4) return false
            val octets = parts.map { it.toIntOrNull() ?: return false }
            if (octets.any { it !in 0..255 }) return false
            return when (octets[0]) {
                127, 10 -> true
                172 -> octets[1] in 16..31
                192 -> octets[1] == 168
                169 -> octets[1] == 254
                else -> false
            }
        }
    }
}

/** A well-known OpenAI-compatible endpoint offered as a settings preset. */
data class TranslatorPreset(
    val id: String,
    val displayName: String,
    val baseUrl: String,
    val defaultModel: String,
    val requiresApiKey: Boolean = true,
    /** Context window of the preset's default model, in tokens. */
    val contextLimitTokens: Int = TranslatorConfig.DEFAULT_CONTEXT_LIMIT_TOKENS,
    /** Per-request output cap applied with the preset. */
    val maxOutputTokens: Int = TranslatorConfig.DEFAULT_MAX_OUTPUT_TOKENS,
)

val TRANSLATOR_PRESETS: List<TranslatorPreset> = listOf(
    TranslatorPreset("openai", "OpenAI", "https://api.openai.com/v1", "gpt-6-luna", contextLimitTokens = 1_050_000),
    TranslatorPreset(
        "openrouter",
        "OpenRouter",
        "https://openrouter.ai/api/v1",
        "openai/gpt-6-luna",
        contextLimitTokens = 1_050_000,
    ),
    TranslatorPreset("deepseek", "DeepSeek", "https://api.deepseek.com/v1", "deepseek-flash", contextLimitTokens = 1_000_000),
    TranslatorPreset(
        "groq",
        "Groq",
        "https://api.groq.com/openai/v1",
        "openai/gpt-oss-20b",
        contextLimitTokens = 131_072,
    ),
    TranslatorPreset(
        "lmstudio",
        "LM Studio (local)",
        "http://127.0.0.1:1234/v1",
        "",
        requiresApiKey = false,
        contextLimitTokens = 32_768,
        maxOutputTokens = 4_096,
    ),
    TranslatorPreset(
        "ollama",
        "Ollama (local)",
        "http://127.0.0.1:11434/v1",
        "",
        requiresApiKey = false,
        contextLimitTokens = 32_768,
        maxOutputTokens = 4_096,
    ),
    TranslatorPreset("custom", "Custom", "", ""),
)

/** A language the translator can target (or read, when not auto-detected). */
data class TranslatorLanguage(val code: String, val displayName: String, val englishName: String)

val TRANSLATOR_LANGUAGES: List<TranslatorLanguage> = listOf(
    TranslatorLanguage("ru", "Русский", "Russian"),
    TranslatorLanguage("en", "English", "English"),
    TranslatorLanguage("ja", "日本語", "Japanese"),
    TranslatorLanguage("zh", "中文", "Chinese (Simplified)"),
    TranslatorLanguage("ko", "한국어", "Korean"),
    TranslatorLanguage("uk", "Українська", "Ukrainian"),
    TranslatorLanguage("es", "Español", "Spanish"),
    TranslatorLanguage("de", "Deutsch", "German"),
    TranslatorLanguage("fr", "Français", "French"),
    TranslatorLanguage("pt", "Português", "Portuguese"),
    TranslatorLanguage("it", "Italiano", "Italian"),
    TranslatorLanguage("pl", "Polski", "Polish"),
    TranslatorLanguage("tr", "Türkçe", "Turkish"),
    TranslatorLanguage("id", "Bahasa Indonesia", "Indonesian"),
    TranslatorLanguage("vi", "Tiếng Việt", "Vietnamese"),
    TranslatorLanguage("th", "ไทย", "Thai"),
    TranslatorLanguage("ar", "العربية", "Arabic"),
    TranslatorLanguage("hi", "हिन्दी", "Hindi"),
)

fun translatorLanguageName(code: String): String =
    TRANSLATOR_LANGUAGES.firstOrNull { it.code == code }?.englishName ?: code

/**
 * Parses the glossary editor format: one `source = translation` (or
 * `source -> translation`) pair per line, `#` lines are comments.
 */
fun parseGlossary(text: String): Map<String, String> {
    val result = LinkedHashMap<String, String>()
    for (rawLine in text.lineSequence()) {
        val line = rawLine.trim()
        if (line.isEmpty() || line.startsWith("#")) continue
        val separator = when {
            "->" in line -> "->"
            "=" in line -> "="
            "\t" in line -> "\t"
            else -> continue
        }
        val source = line.substringBefore(separator).trim()
        val translation = line.substringAfter(separator).trim()
        if (source.isNotEmpty() && translation.isNotEmpty()) {
            result[source] = translation
        }
    }
    return result
}

fun formatGlossary(glossary: Map<String, String>): String =
    glossary.entries.joinToString("\n") { (source, translation) -> "$source = $translation" }
