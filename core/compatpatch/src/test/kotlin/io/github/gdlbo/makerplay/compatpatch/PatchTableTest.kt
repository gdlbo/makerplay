package io.github.gdlbo.makerplay.compatpatch

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class PatchTableTest {

    private fun literalPatch(
        id: String = "sample",
        find: String = "oldCall()",
        replace: String = "newCall()",
        scope: PatchScope = PatchScope.PLUGIN_SCRIPT,
        requiredMarkers: List<String> = emptyList(),
        anyMarkers: List<String> = emptyList(),
        absentMarkers: List<String> = emptyList(),
        exactPaths: Set<String> = emptySet(),
        maxReplacements: Int = 0,
    ) = CompatPatch(
        id = id,
        category = "test",
        comment = "test patch",
        scope = scope,
        kind = PatchKind.LITERAL,
        find = find,
        replace = replace,
        exactPaths = exactPaths,
        requiredMarkers = requiredMarkers,
        anyMarkers = anyMarkers,
        absentMarkers = absentMarkers,
        maxReplacements = maxReplacements,
    )

    @Test
    fun appliesLiteralPatchOnlyInPluginScope() {
        val table = PatchTable(listOf(literalPatch()))
        val plugin = table.apply("js/plugins/Foo.js", "oldCall(); oldCall();")
        assertEquals("newCall(); newCall();", plugin.text)
        assertEquals(listOf(AppliedPatch("sample", 2)), plugin.applied)

        val core = table.apply("js/rpg_core.js", "oldCall();")
        assertFalse(core.changed)
        assertEquals("oldCall();", core.text)

        val data = table.apply("data/System.json", "oldCall();")
        assertFalse(data.changed)
    }

    @Test
    fun normalizesWwwPrefixCaseAndSeparators() {
        val table = PatchTable(listOf(literalPatch()))
        assertTrue(table.apply("www/js/plugins/Foo.js", "oldCall();").changed)
        assertTrue(table.apply("WWW\\JS\\PLUGINS\\Foo.JS", "oldCall();").changed)
        assertTrue(table.apply("./js/plugins/Foo.js", "oldCall();").changed)
    }

    @Test
    fun coreScopeMatchesMvAndMzCoreOnly() {
        val table = PatchTable(listOf(literalPatch(scope = PatchScope.CORE_SCRIPT)))
        assertTrue(table.apply("js/rpg_core.js", "oldCall();").changed)
        assertTrue(table.apply("js/rmmz_managers.js", "oldCall();").changed)
        assertFalse(table.apply("js/plugins/rpg_core.js", "oldCall();").changed)
        assertFalse(table.apply("js/libs/pixi.js", "oldCall();").changed)
        assertFalse(table.apply("js/main.js", "oldCall();").changed)
    }

    @Test
    fun exactPathsOverrideScope() {
        val table = PatchTable(
            listOf(literalPatch(exactPaths = setOf("js/libs/logger.js"))),
        )
        assertTrue(table.apply("js/libs/logger.js", "oldCall();").changed)
        assertTrue(table.apply("www/js/libs/logger.js", "oldCall();").changed)
        assertFalse(table.apply("js/plugins/logger.js", "oldCall();").changed)
    }

    @Test
    fun markerGatingUsesOriginalText() {
        val table = PatchTable(
            listOf(
                literalPatch(
                    id = "first",
                    find = "start()",
                    replace = "markerInserted()",
                ),
                literalPatch(
                    id = "second",
                    find = "target()",
                    replace = "patched()",
                    requiredMarkers = listOf("markerInserted"),
                ),
            ),
        )
        // The marker only exists after the first patch runs, so the second
        // patch must not fire: gating describes the shipped file.
        val result = table.apply("js/plugins/Foo.js", "start(); target();")
        assertEquals("markerInserted(); target();", result.text)
        assertEquals(listOf("first"), result.applied.map { it.id })
    }

    @Test
    fun absentMarkersAndAnyMarkersGate() {
        val table = PatchTable(
            listOf(
                literalPatch(
                    anyMarkers = listOf("alpha", "beta"),
                    absentMarkers = listOf("declared"),
                ),
            ),
        )
        assertTrue(table.apply("js/plugins/Foo.js", "beta oldCall();").changed)
        assertFalse(table.apply("js/plugins/Foo.js", "gamma oldCall();").changed)
        assertFalse(table.apply("js/plugins/Foo.js", "alpha declared oldCall();").changed)
    }

    @Test
    fun suffixMarkersAreFoundInOnePass() {
        // "bc" is a suffix of "abc"; both must be reported present.
        val table = PatchTable(
            listOf(
                literalPatch(id = "long", requiredMarkers = listOf("abc")),
                literalPatch(
                    id = "suffix",
                    find = "other()",
                    replace = "done()",
                    requiredMarkers = listOf("bc"),
                ),
            ),
        )
        val result = table.apply("js/plugins/Foo.js", "abc oldCall(); other();")
        assertEquals(listOf("long", "suffix"), result.applied.map { it.id })
    }

    @Test
    fun overlappingMarkersAreFound() {
        val table = PatchTable(
            listOf(
                literalPatch(requiredMarkers = listOf("abab", "baba")),
            ),
        )
        assertTrue(table.apply("js/plugins/Foo.js", "ababa oldCall();").changed)
        assertFalse(table.apply("js/plugins/Foo.js", "abab oldCall();").changed)
    }

    @Test
    fun maxReplacementsCapsLiteralAndRegex() {
        val literal = PatchTable(listOf(literalPatch(maxReplacements = 1)))
        val literalResult = literal.apply("js/plugins/Foo.js", "oldCall(); oldCall();")
        assertEquals("newCall(); oldCall();", literalResult.text)
        assertEquals(1, literalResult.applied.single().replacements)

        val regex = PatchTable(
            listOf(
                CompatPatch(
                    id = "capped",
                    category = "test",
                    comment = "test patch",
                    scope = PatchScope.PLUGIN_SCRIPT,
                    kind = PatchKind.REGEX,
                    find = """call\((\d+)\)""",
                    replace = """call(${'$'}1, true)""",
                    requiredMarkers = listOf("call("),
                    maxReplacements = 2,
                ),
            ),
        )
        val regexResult = regex.apply("js/plugins/Foo.js", "call(1); call(2); call(3);")
        assertEquals("call(1, true); call(2, true); call(3);", regexResult.text)
    }

    @Test
    fun unchangedScriptReturnsSameInstance() {
        val table = PatchTable(listOf(literalPatch()))
        val source = "nothing to patch here"
        assertSame(source, table.apply("js/plugins/Foo.js", source).text)
    }

    @Test
    fun contextPlaceholderIsRenderedAndUnknownRejected() {
        val table = PatchTable(
            listOf(literalPatch(replace = "cap({{maxTextureSize}})")),
        )
        assertEquals(
            "cap(2048)",
            table.apply(
                "js/plugins/Foo.js",
                "oldCall()",
                PatchContext(maxTextureSize = 2048),
            ).text,
        )
        val unknown = PatchTable(
            listOf(literalPatch(replace = "cap({{nope}})")),
        )
        assertThrows(IllegalArgumentException::class.java) {
            unknown.apply("js/plugins/Foo.js", "oldCall()")
        }
        assertThrows(IllegalArgumentException::class.java) {
            PatchContext(maxTextureSize = 128)
        }
    }

    @Test
    fun invalidTablesAreRejected() {
        assertThrows(IllegalArgumentException::class.java) { PatchTable(emptyList()) }
        assertThrows(IllegalArgumentException::class.java) {
            PatchTable(listOf(literalPatch(), literalPatch()))
        }
        assertThrows(IllegalArgumentException::class.java) {
            PatchTable(
                listOf(
                    CompatPatch(
                        id = "bad-regex",
                        category = "test",
                        comment = "test patch",
                        scope = PatchScope.PLUGIN_SCRIPT,
                        kind = PatchKind.REGEX,
                        find = "([",
                        replace = "x",
                        requiredMarkers = listOf("x"),
                    ),
                ),
            )
        }
        assertThrows(IllegalArgumentException::class.java) {
            PatchTable(
                listOf(
                    CompatPatch(
                        id = "bad-group",
                        category = "test",
                        comment = "test patch",
                        scope = PatchScope.PLUGIN_SCRIPT,
                        kind = PatchKind.REGEX,
                        find = """call\((\d+)\)""",
                        replace = """call(${'$'}2)""",
                        requiredMarkers = listOf("call("),
                    ),
                ),
            )
        }
        assertThrows(IllegalArgumentException::class.java) {
            CompatPatch(
                id = "no-markers",
                category = "test",
                comment = "test patch",
                scope = PatchScope.PLUGIN_SCRIPT,
                kind = PatchKind.REGEX,
                find = "call\\(\\)",
                replace = "done()",
            )
        }
        assertThrows(IllegalArgumentException::class.java) {
            literalPatch(id = "Not Kebab")
        }
    }

    @Test
    fun applyAllPreservesOrderAndRunsInParallel() {
        val table = PatchTable.default
        val requests = (0 until 64).map { index ->
            PatchRequest(
                path = "js/plugins/Plugin$index.js",
                text = "var x$index = document.currentScript.src;",
            )
        }
        val sequential = table.applyAll(requests)
        val parallel = table.applyAll(requests, parallelism = 8)
        assertEquals(sequential, parallel)
        parallel.forEachIndexed { index, result ->
            assertTrue(result.text.contains("var x$index = (document.currentScript ?"))
            assertEquals(listOf("current-script-src"), result.applied.map { it.id })
        }
        assertThrows(IllegalArgumentException::class.java) {
            table.applyAll(requests, parallelism = 0)
        }
    }

    @Test
    fun oneTableServesConcurrentCallers() {
        val table = PatchTable.default
        val pool = Executors.newFixedThreadPool(8)
        try {
            val futures = (0 until 200).map { index ->
                pool.submit<PatchResult> {
                    table.apply(
                        "js/plugins/Plugin.js",
                        "if (${'$'}gameSwitches.value($index)) { run(); }",
                    )
                }
            }
            futures.forEachIndexed { index, future ->
                val result = future.get(30, TimeUnit.SECONDS)
                assertTrue(result.text.contains("${'$'}gameSwitches?.value($index)"))
            }
        } finally {
            pool.shutdownNow()
        }
    }

    @Test
    fun markerProbesPreserveTableOrderAcrossGatedOutPatches() {
        // Gated-out patches between gated-in ones must not reorder the
        // rest, and a marker shared by several patches gates each of them.
        val table = PatchTable(
            listOf(
                literalPatch(id = "first", find = "a()", replace = "A()", requiredMarkers = listOf("shared")),
                literalPatch(id = "skipped", find = "b()", replace = "B()", requiredMarkers = listOf("absent")),
                literalPatch(id = "second", find = "c()", replace = "C()", requiredMarkers = listOf("shared")),
                literalPatch(
                    id = "third",
                    find = "d()",
                    replace = "D()",
                    anyMarkers = listOf("nope", "shared"),
                    absentMarkers = listOf("blocked"),
                ),
            ),
        )
        val result = table.apply("js/plugins/Foo.js", "shared a(); b(); c(); d();")
        assertEquals("shared A(); b(); C(); D();", result.text)
        assertEquals(listOf("first", "second", "third"), result.applied.map { it.id })

        val blocked = table.apply("js/plugins/Foo.js", "shared blocked a(); b(); c(); d();")
        assertEquals(listOf("first", "second"), blocked.applied.map { it.id })
    }

    @Test
    fun markerMatchesAsSubstringOfLongerWord() {
        // Markers are plain substrings, not word-boundary matches.
        val table = PatchTable(
            listOf(literalPatch(requiredMarkers = listOf("call"))),
        )
        assertTrue(table.apply("js/plugins/Foo.js", "recall(); oldCall();").changed)
        assertFalse(table.apply("js/plugins/Foo.js", "old();").changed)
    }

    @Test
    fun largeScriptWithoutMarkersStaysUnchanged() {
        val table = PatchTable.default
        val source = buildString {
            repeat(20_000) { append("function f$it() { return $it; }\n") }
        }
        val result = table.apply("js/plugins/Big.js", source)
        assertFalse(result.changed)
        assertSame(source, result.text)
    }
}
