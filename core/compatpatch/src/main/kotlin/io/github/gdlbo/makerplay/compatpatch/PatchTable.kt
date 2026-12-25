package io.github.gdlbo.makerplay.compatpatch

import java.util.ArrayDeque
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.regex.Pattern

/**
 * An immutable, thread-safe table of [CompatPatch]es.
 *
 * Applying a table is stateless: compiled patterns and the marker automaton
 * are read-only after construction, so one table can serve every WebView
 * resource thread at once. Parallelism is across scripts (each request is
 * independent, and the responder already runs on parallel threads); patches
 * within one script stay sequential because table order is part of their
 * meaning.
 *
 * Cost shape: one Aho-Corasick pass over the script finds which gating
 * markers are present, so scripts that match nothing (the common case) cost
 * a single linear scan and no regex work. Only gated-in patches run, in
 * table order. This is deliberately plain Kotlin on the already-decoded
 * script text: a Rust/JNI hop would copy every script across the boundary
 * and duplicate the table in native code to save a scan that is small next
 * to WebView parsing the same script. Revisit only with profiling data.
 */
class PatchTable(patches: List<CompatPatch>) {

    val patches: List<CompatPatch> = patches.toList()

    private val compiled: List<CompiledPatch>
    private val markerAutomaton: MarkerAutomaton

    init {
        require(this.patches.isNotEmpty()) { "Patch table must not be empty" }
        val duplicateIds = this.patches.groupBy { it.id }.filterValues { it.size > 1 }.keys
        require(duplicateIds.isEmpty()) { "Duplicate patch ids: $duplicateIds" }
        compiled = this.patches.map { patch ->
            val pattern = if (patch.kind == PatchKind.REGEX) {
                runCatching { Pattern.compile(patch.find) }.getOrElse { cause ->
                    throw IllegalArgumentException(
                        "Patch ${patch.id} has an invalid regex: ${patch.find}",
                        cause,
                    )
                }
            } else {
                null
            }
            if (pattern != null) validateReplacementTemplate(patch, pattern)
            CompiledPatch(
                patch = patch,
                pattern = pattern,
                exactPaths = patch.exactPaths.mapTo(mutableSetOf()) { normalizePath(it) },
            )
        }
        val markers = LinkedHashSet<String>()
        compiled.forEach { entry ->
            markers += entry.patch.effectiveRequiredMarkers
            markers += entry.patch.anyMarkers
            markers += entry.patch.absentMarkers
        }
        markerAutomaton = MarkerAutomaton(markers.toList())
    }

    fun apply(
        path: String,
        source: String,
        context: PatchContext = PatchContext(),
    ): PatchResult {
        val normalizedPath = normalizePath(path)
        if (!isScriptPath(normalizedPath)) return PatchResult(source, emptyList())
        val candidates = compiled.filter { it.matchesPath(normalizedPath) }
        if (candidates.isEmpty()) return PatchResult(source, emptyList())

        val presentMarkers = markerAutomaton.presentMarkers(source)
        var text = source
        val applied = ArrayList<AppliedPatch>()
        for (entry in candidates) {
            if (!entry.matchesMarkers(presentMarkers)) continue
            val replacement = context.render(entry.patch.replace, entry.patch.id)
            val (updated, count) = entry.applyTo(text, replacement)
            if (count > 0) {
                text = updated
                applied += AppliedPatch(entry.patch.id, count)
            }
        }
        return PatchResult(text, applied)
    }

    /**
     * Applies the table to many scripts, preserving request order in the
     * result. With [parallelism] above 1 the work runs on a short-lived
     * fixed pool of daemon threads; the pool is always shut down before
     * returning, including when a request fails.
     */
    fun applyAll(
        requests: List<PatchRequest>,
        context: PatchContext = PatchContext(),
        parallelism: Int = 1,
    ): List<PatchResult> {
        require(parallelism in 1..MAX_PARALLELISM) {
            "parallelism out of range: $parallelism"
        }
        if (parallelism == 1 || requests.size < 2) {
            return requests.map { apply(it.path, it.text, context) }
        }
        val pool = Executors.newFixedThreadPool(minOf(parallelism, requests.size)) { task ->
            Thread(task, "makerplay-compat-patch").apply { isDaemon = true }
        }
        try {
            val futures = requests.map { request ->
                pool.submit(Callable { apply(request.path, request.text, context) })
            }
            return futures.map { it.get() }
        } finally {
            pool.shutdownNow()
        }
    }

    private class CompiledPatch(
        val patch: CompatPatch,
        val pattern: Pattern?,
        val exactPaths: Set<String>,
    ) {
        fun matchesPath(normalizedPath: String): Boolean {
            if (exactPaths.isNotEmpty()) {
                return exactPaths.any { exact ->
                    normalizedPath == exact || normalizedPath.endsWith("/$exact")
                }
            }
            return when (patch.scope) {
                PatchScope.ANY_SCRIPT -> true
                PatchScope.PLUGIN_SCRIPT ->
                    normalizedPath.startsWith("js/plugins/") ||
                        normalizedPath.contains("/js/plugins/")

                PatchScope.CORE_SCRIPT -> {
                    // Directly under js/, not js/plugins/ or js/libs/.
                    val directory = normalizedPath.substringBeforeLast('/', "")
                    val fileName = normalizedPath.substringAfterLast('/')
                    PatchTable.CORE_SCRIPT_NAME.matches(fileName) &&
                        (directory == "js" || directory.endsWith("/js"))
                }
            }
        }

        fun matchesMarkers(presentMarkers: Set<String>): Boolean {
            if (!presentMarkers.containsAll(patch.effectiveRequiredMarkers)) return false
            if (patch.anyMarkers.isNotEmpty() &&
                patch.anyMarkers.none { it in presentMarkers }
            ) {
                return false
            }
            return patch.absentMarkers.none { it in presentMarkers }
        }

        fun applyTo(text: String, replacement: String): Pair<String, Int> {
            return if (pattern != null) {
                applyRegex(text, replacement)
            } else {
                applyLiteral(text, replacement)
            }
        }

        private fun applyRegex(text: String, replacement: String): Pair<String, Int> {
            val matcher = requireNotNull(pattern).matcher(text)
            val output = StringBuffer(text.length)
            var count = 0
            while (matcher.find()) {
                if (patch.maxReplacements > 0 && count >= patch.maxReplacements) break
                matcher.appendReplacement(output, replacement)
                count++
            }
            if (count == 0) return text to 0
            matcher.appendTail(output)
            return output.toString() to count
        }

        private fun applyLiteral(text: String, replacement: String): Pair<String, Int> {
            var count = 0
            var searchFrom = 0
            var output: StringBuilder? = null
            while (true) {
                if (patch.maxReplacements > 0 && count >= patch.maxReplacements) break
                val index = text.indexOf(patch.find, searchFrom)
                if (index < 0) break
                val builder = output ?: StringBuilder(text.length).also { output = it }
                builder.append(text, searchFrom, index)
                builder.append(replacement)
                searchFrom = index + patch.find.length
                count++
            }
            val builder = output ?: return text to 0
            builder.append(text, searchFrom, text.length)
            return builder.toString() to count
        }
    }

    companion object {
        private const val MAX_PARALLELISM = 32
        private val CORE_SCRIPT_NAME = Regex("(rpg|rmmz)_[a-z]+\\.js")

        /** The shipped starter table; see [DefaultCompatPatches]. */
        val default: PatchTable by lazy { PatchTable(DefaultCompatPatches.all) }

        internal fun normalizePath(path: String): String {
            var normalized = path.replace('\\', '/').trim().lowercase()
            while (normalized.startsWith("./")) normalized = normalized.removePrefix("./")
            normalized = normalized.removePrefix("/")
            val wwwIndex = normalized.indexOf("/www/")
            normalized = when {
                normalized.startsWith("www/") -> normalized.removePrefix("www/")
                wwwIndex >= 0 -> normalized.substring(wwwIndex + "/www/".length)
                else -> normalized
            }
            return normalized
        }

        internal fun isScriptPath(normalizedPath: String): Boolean =
            normalizedPath.endsWith(".js") || normalizedPath.endsWith(".mjs")

        private fun validateReplacementTemplate(patch: CompatPatch, pattern: Pattern) {
            val template = patch.replace
            var index = 0
            while (index < template.length) {
                when (template[index]) {
                    '\\' -> {
                        require(index + 1 < template.length) {
                            "Patch ${patch.id} replacement ends with a dangling escape"
                        }
                        index += 2
                    }

                    '$' -> {
                        val next = template.getOrNull(index + 1)
                        require(next != null && next.isDigit()) {
                            "Patch ${patch.id} replacement has a bare '$'; " +
                                "write \\\$ for a literal dollar sign"
                        }
                        val group = next.digitToInt()
                        require(group <= pattern.matcher("").groupCount()) {
                            "Patch ${patch.id} replacement references group $group " +
                                "but the pattern has ${pattern.matcher("").groupCount()}"
                        }
                        index += 2
                    }

                    else -> index++
                }
            }
        }
    }
}

/**
 * Aho-Corasick automaton over the table's gating markers. One pass over a
 * script reports every marker it contains, including markers that are
 * suffixes of other markers.
 */
private class MarkerAutomaton(private val markers: List<String>) {

    private val transitions = ArrayList<HashMap<Char, Int>>()
    private val failure = ArrayList<Int>()
    private val output = ArrayList<MutableList<Int>>()

    // Most script text is ASCII and most characters start no marker; the
    // root row is an array so the common case is one bounds-checked load.
    private val rootTransitions = IntArray(ASCII_SIZE) { -1 }

    init {
        transitions.add(HashMap())
        failure.add(0)
        output.add(mutableListOf())
        markers.forEachIndexed { markerIndex, marker ->
            var node = 0
            for (char in marker) {
                val next = transitions[node][char]
                node = if (next != null) {
                    next
                } else {
                    val created = transitions.size
                    transitions[node][char] = created
                    transitions.add(HashMap())
                    failure.add(0)
                    output.add(mutableListOf())
                    created
                }
            }
            output[node] += markerIndex
        }
        buildFailureLinks()
        for ((char, node) in transitions[0]) {
            if (char.code < ASCII_SIZE) rootTransitions[char.code] = node
        }
    }

    private fun buildFailureLinks() {
        val queue = ArrayDeque<Int>()
        for ((_, child) in transitions[0]) {
            failure[child] = 0
            queue.add(child)
        }
        while (!queue.isEmpty()) {
            val node = queue.removeFirst()
            // Inherit the failure node's outputs so suffix markers report too.
            val failNode = failure[node]
            if (failNode != node && output[failNode].isNotEmpty()) {
                output[node] += output[failNode]
            }
            for ((char, child) in transitions[node]) {
                var candidate = failure[node]
                while (candidate != 0 && char !in transitions[candidate]) {
                    candidate = failure[candidate]
                }
                failure[child] = transitions[candidate][char] ?: 0
                queue.add(child)
            }
        }
    }

    fun presentMarkers(text: String): Set<String> {
        if (markers.isEmpty() || text.isEmpty()) return emptySet()
        val found = HashSet<String>()
        var node = 0
        for (char in text) {
            node = advance(node, char)
            if (output[node].isNotEmpty()) {
                for (markerIndex in output[node]) found += markers[markerIndex]
                if (found.size == markers.size) break
            }
        }
        return found
    }

    private fun advance(node: Int, char: Char): Int {
        if (node == 0) {
            if (char.code < ASCII_SIZE) {
                val next = rootTransitions[char.code]
                return if (next >= 0) next else 0
            }
            return transitions[0][char] ?: 0
        }
        var current = node
        while (true) {
            val next = transitions[current][char]
            if (next != null) return next
            if (current == 0) return advance(0, char)
            current = failure[current]
        }
    }

    private companion object {
        const val ASCII_SIZE = 128
    }
}
