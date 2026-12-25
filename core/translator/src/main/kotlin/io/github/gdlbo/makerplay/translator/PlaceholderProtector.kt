package io.github.gdlbo.makerplay.translator

/**
 * Shields RPG Maker escape codes and template placeholders from the model.
 *
 * Game text is full of codes the engine expands at draw time: `\C[1]`
 * (colour), `\V[2]` (variable), `\N[1]` (actor name), `\{`, `\.`, plugin
 * forms like `\n<Name>` or `<WordWrap>`, and `%1`-style template slots in
 * system messages. A language model left alone with them drops, translates
 * or "fixes" them, which breaks rendering. Each code is swapped for an
 * opaque token (`⟦MP0⟧`) before the request and swapped back afterwards;
 * a translation that lost or duplicated a token is rejected by the caller.
 */
object PlaceholderProtector {

    data class Protected(val text: String, val tokens: List<String>)

    // Order matters: bracketed/angled escape forms first, then single-char
    // escapes, then template slots and markup.
    private val PATTERN = Regex(
        """\\[A-Za-z]+(?:\[[^\]]*\]|<[^>]*>)?""" + // \C[1] \V[2] \n<Name> \px
            """|\\[{}.$|!><^\\]""" + // \{ \} \$ \. \| \! \> \< \^ \\
            """|\x1B[A-Za-z]+(?:\[[^\]]*\])?""" + // ESC-prefixed codes after conversion
            """|%\d+""" + // %1 %2 template slots
            """|\{\{[^{}]+}}|\{[A-Za-z0-9_]+\}""" + // {{name}} {name}
            """|</?[A-Za-z][^<>]*>""", // <WordWrap> <br> and similar markup
    )

    fun protect(text: String): Protected {
        val tokens = mutableListOf<String>()
        val masked = PATTERN.replace(text) { match ->
            val token = "⟦MP${tokens.size}⟧"
            tokens += match.value
            token
        }
        return Protected(masked, tokens)
    }

    /**
     * Puts the original codes back. Returns null when the model dropped,
     * duplicated or invented a token, so the caller can fall back to the
     * original string instead of showing broken markup.
     */
    fun restore(translated: String, tokens: List<String>): String? {
        var result = translated
        tokens.forEachIndexed { index, original ->
            val token = "⟦MP$index⟧"
            val first = result.indexOf(token)
            if (first < 0) return null
            if (result.indexOf(token, first + token.length) >= 0) return null
            result = result.replace(token, original)
        }
        // A token the model invented (or a renumbered one) is just as broken.
        if (TOKEN_PATTERN.containsMatchIn(result)) return null
        return result
    }

    private val TOKEN_PATTERN = Regex("""⟦MP\d+⟧""")

    /** True when the string carries nothing worth sending to a translator. */
    fun isTranslatable(text: String): Boolean {
        val stripped = PATTERN.replace(text, "")
        // Needs at least one letter; numbers, punctuation and bare codes are
        // shown as-is. URLs and asset paths are not prose either.
        if (stripped.none { it.isLetter() }) return false
        val trimmed = stripped.trim()
        if (trimmed.startsWith("http://") || trimmed.startsWith("https://")) return false
        if (ASSET_PATH.matches(trimmed)) return false
        return true
    }

    private val ASSET_PATH = Regex(
        """[\w\-./ ]+\.(png|jpe?g|webp|ogg|m4a|mp3|wav|json|js|txt|ttf|otf|woff2?)""",
        RegexOption.IGNORE_CASE,
    )

    /**
     * Script-based shortcut: when the source language is auto-detected and
     * every letter already belongs to the target script (a Russian line in a
     * Japanese game translated to Russian), the string is left alone instead
     * of burning an API call on it.
     */
    fun looksAlreadyInTargetScript(text: String, targetLanguage: String): Boolean {
        val range = TARGET_SCRIPT_RANGES[targetLanguage] ?: return false
        val letters = PATTERN.replace(text, "").filter { it.isLetter() }
        if (letters.isEmpty()) return false
        return letters.all { char -> range.any { char in it } }
    }

    private val TARGET_SCRIPT_RANGES: Map<String, List<CharRange>> = mapOf(
        "ru" to listOf('Ѐ'..'ӿ'),
        "uk" to listOf('Ѐ'..'ӿ'),
        "ja" to listOf('぀'..'ヿ', '㐀'..'鿿'),
        "zh" to listOf('㐀'..'鿿'),
        "ko" to listOf('가'..'힯', 'ᄀ'..'ᇿ'),
        "ar" to listOf('؀'..'ۿ'),
        "th" to listOf('฀'..'๿'),
        "hi" to listOf('ऀ'..'ॿ'),
    )
}
