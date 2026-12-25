package io.github.gdlbo.makerplay.compatpatch

/**
 * Which game scripts a patch may touch. Matching is done on the normalized
 * logical path (lowercase, `/` separators, a leading `www/` stripped), so
 * `www/js/plugins/Foo.js` and `js/plugins/Foo.js` are the same script.
 */
enum class PatchScope {
    /** Any `.js` / `.mjs` file served for the game. */
    ANY_SCRIPT,

    /** Engine core scripts: `js/rpg_*.js` (MV) and `js/rmmz_*.js` (MZ). */
    CORE_SCRIPT,

    /** Plugin scripts under `js/plugins/`. */
    PLUGIN_SCRIPT,
}

enum class PatchKind {
    /** [CompatPatch.find] is a literal substring, replaced verbatim. */
    LITERAL,

    /**
     * [CompatPatch.find] is a `java.util.regex` pattern. The replacement is a
     * `Matcher.appendReplacement` template: `$1`..`$9` reference groups and
     * `\$` is a literal dollar sign.
     */
    REGEX,
}

/**
 * One string patch: a fragment of shipped game JavaScript and the fragment
 * that replaces it when the game is served. Game files on disk are never
 * modified; patches run in memory on the way to the WebView.
 *
 * Gating ([scope], [exactPaths], [requiredMarkers], [anyMarkers],
 * [absentMarkers]) is evaluated against the original script text, before any
 * patch in the table runs. A patch therefore cannot be triggered by text an
 * earlier patch inserted, and [absentMarkers] describes the shipped file.
 * Transformations themselves run in table order, each on the output of the
 * previous one.
 *
 * @property id stable kebab-case identifier, used in logs and tests.
 * @property category problem class, e.g. `desktop-api` or `null-access`.
 * @property comment why the shipped code breaks here and why the replacement
 *   is safe; this is the review record for the patch, keep it concrete.
 * @property exactPaths normalized logical paths; when non-empty they replace
 *   [scope] matching (a path also matches when it ends with `/` + entry).
 * @property requiredMarkers literal substrings that must all be present.
 *   For [PatchKind.LITERAL] this defaults to the searched fragment; regex
 *   patches must declare markers so the table can prefilter in one pass
 *   instead of running every regex over every script.
 * @property anyMarkers literal substrings of which at least one must be
 *   present, when non-empty.
 * @property absentMarkers literal substrings that must all be absent, e.g. a
 *   declaration that makes a missing-global guard unnecessary and unsafe.
 * @property maxReplacements cap on replaced occurrences; 0 means all.
 */
data class CompatPatch(
    val id: String,
    val category: String,
    val comment: String,
    val scope: PatchScope,
    val kind: PatchKind,
    val find: String,
    val replace: String,
    val exactPaths: Set<String> = emptySet(),
    val requiredMarkers: List<String> = emptyList(),
    val anyMarkers: List<String> = emptyList(),
    val absentMarkers: List<String> = emptyList(),
    val maxReplacements: Int = 0,
) {
    init {
        require(ID.matches(id)) { "Patch id must be kebab-case: $id" }
        require(category.isNotBlank()) { "Patch $id needs a category" }
        require(comment.isNotBlank()) { "Patch $id needs a comment" }
        require(find.isNotEmpty()) { "Patch $id has an empty find fragment" }
        require(maxReplacements >= 0) { "Patch $id has a negative maxReplacements" }
        require(requiredMarkers.none { it.isEmpty() }) { "Patch $id has an empty required marker" }
        require(anyMarkers.none { it.isEmpty() }) { "Patch $id has an empty any marker" }
        require(absentMarkers.none { it.isEmpty() }) { "Patch $id has an empty absent marker" }
        require(exactPaths.none { it.isBlank() }) { "Patch $id has a blank exact path" }
        if (kind == PatchKind.REGEX) {
            require(requiredMarkers.isNotEmpty() || anyMarkers.isNotEmpty()) {
                "Regex patch $id must declare requiredMarkers or anyMarkers for prefiltering"
            }
        }
    }

    /** Markers that must all be present, with the literal default applied. */
    internal val effectiveRequiredMarkers: List<String>
        get() = if (requiredMarkers.isNotEmpty()) {
            requiredMarkers
        } else if (kind == PatchKind.LITERAL) {
            listOf(find)
        } else {
            emptyList()
        }

    private companion object {
        val ID = Regex("[a-z0-9]+(-[a-z0-9]+)*")
    }
}

/**
 * Values a replacement may reference as `{{name}}` placeholders. The only
 * placeholder today is `{{maxTextureSize}}`: the largest canvas dimension a
 * patch may create. The responder does not know the GPU limit, so the
 * default is the widely supported 4096; a caller that probes WebGL can pass
 * the real value.
 */
data class PatchContext(
    val maxTextureSize: Int = DEFAULT_MAX_TEXTURE_SIZE,
) {
    init {
        require(maxTextureSize in 512..16384) {
            "maxTextureSize out of range: $maxTextureSize"
        }
    }

    internal fun render(template: String, patchId: String): String {
        if (!template.contains("{{")) return template
        val rendered = template.replace(MAX_TEXTURE_SIZE_PLACEHOLDER, maxTextureSize.toString())
        require(!rendered.contains("{{")) {
            "Patch $patchId uses an unknown placeholder: $template"
        }
        return rendered
    }

    companion object {
        const val DEFAULT_MAX_TEXTURE_SIZE = 4096
        const val MAX_TEXTURE_SIZE_PLACEHOLDER = "{{maxTextureSize}}"
    }
}

data class AppliedPatch(
    val id: String,
    val replacements: Int,
)

data class PatchResult(
    val text: String,
    val applied: List<AppliedPatch>,
) {
    val changed: Boolean get() = applied.isNotEmpty()
}

data class PatchRequest(
    val path: String,
    val text: String,
)
