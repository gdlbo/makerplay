package io.github.gdlbo.makerplay.translator

import java.net.URI

/**
 * Connection and behaviour settings for the built-in translator.
 *
 * The provider is any OpenAI-compatible chat-completions endpoint: OpenAI,
 * OpenRouter, DeepSeek, a local LM Studio / Ollama / llama.cpp server, and so
 * on. [baseUrl] is the API root (`https://api.openai.com/v1`); a trailing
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
    /** Maximum strings per chat-completions request. */
    val batchSize: Int = 40,
    /** Maximum source characters per request; batches split earlier when hit. */
    val maxCharsPerBatch: Int = 12_000,
    /** Requests in flight at once during a bulk (mod generation) run. */
    val parallelBatches: Int = 2,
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
    }

    /** API root without a trailing slash or `/chat/completions` suffix. */
    fun normalizedBaseUrl(): String {
        var url = baseUrl.trim().trimEnd('/')
        if (url.endsWith("/chat/completions", ignoreCase = true)) {
            url = url.dropLast("/chat/completions".length).trimEnd('/')
        }
        return url
    }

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
        if (model.isBlank()) problems += "Model name is empty"
        if (targetLanguage.isBlank()) problems += "Target language is not selected"
        if (apiKey.isBlank() && uri != null && !isLocalHost(uri.host.orEmpty())) {
            problems += "API key is empty"
        }
        return problems
    }

    fun isUsable(): Boolean = validationProblems().isEmpty()

    companion object {
        const val DEFAULT_BASE_URL = "https://api.openai.com/v1"
        const val DEFAULT_MODEL = "gpt-4o-mini"
        const val SOURCE_AUTO = "auto"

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
)

val TRANSLATOR_PRESETS: List<TranslatorPreset> = listOf(
    TranslatorPreset("openai", "OpenAI", "https://api.openai.com/v1", "gpt-4o-mini"),
    TranslatorPreset(
        "openrouter",
        "OpenRouter",
        "https://openrouter.ai/api/v1",
        "openai/gpt-4o-mini",
    ),
    TranslatorPreset("deepseek", "DeepSeek", "https://api.deepseek.com/v1", "deepseek-chat"),
    TranslatorPreset(
        "groq",
        "Groq",
        "https://api.groq.com/openai/v1",
        "llama-3.3-70b-versatile",
    ),
    TranslatorPreset(
        "lmstudio",
        "LM Studio (local)",
        "http://127.0.0.1:1234/v1",
        "",
        requiresApiKey = false,
    ),
    TranslatorPreset(
        "ollama",
        "Ollama (local)",
        "http://127.0.0.1:11434/v1",
        "",
        requiresApiKey = false,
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
