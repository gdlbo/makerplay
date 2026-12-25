package io.github.gdlbo.makerplay.compatpatch

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.nio.file.Files

/**
 * One synthetic fragment per shipped patch. Fragments are written for these
 * tests in the shape of the problem class, not copied from any game or
 * plugin. Every transformed fragment is also syntax-checked with Node when
 * available, because a patch that breaks parsing is worse than no patch.
 */
class DefaultCompatPatchesTest {

    private data class Case(
        val path: String,
        val source: String,
        val expected: String,
    )

    private val cases: Map<String, Case> = mapOf(
        "logger-import-meta" to Case(
            path = "js/libs/logger.js",
            source = "function resolve(p) { return new URL(p, import.meta.url).pathname; }",
            expected = "return new URL(p, document.baseURI).pathname",
        ),
        "decrypter-header-wrong" to Case(
            path = "js/rpg_core.js",
            source = """
                Decrypter.decryptArrayBuffer = function (arrayBuffer) {
                    var header = new Uint8Array(arrayBuffer, 0, 16);
                    if (header[0] !== 82) { throw new Error("Header is wrong"); }
                    return arrayBuffer;
                };
            """.trimIndent(),
            expected = "if (header[0] !== 82) { return arrayBuffer; }",
        ),
        "bitmap-canvas-texture-cap" to Case(
            path = "js/rmmz_core.js",
            source = """
                class Bitmap {
                    initialize(width, height) {
                        this._canvas = document.createElement("canvas");
                        this._canvas.width = Math.max(width || 0, 1);
                        this._canvas.height = Math.max(height || 0, 1);
                    }
                }
            """.trimIndent(),
            expected = "this._canvas.width = Math.min(Math.max(width || 0, 1), 4096);",
        ),
        "bitmap-resize-texture-cap" to Case(
            path = "js/rpg_core.js",
            source = """
                Bitmap.prototype.resize = function (width, height) {
                    width = Math.max(width || 0, 1);
                    height = Math.max(height || 0, 1);
                    this._width = width;
                    this._height = height;
                };
            """.trimIndent(),
            expected = "width = Math.min(Math.max(width || 0, 1), 4096);",
        ),
        "fpsmeter-missing" to Case(
            path = "js/rpg_core.js",
            source = """
                Graphics._createFPSMeter = function () {
                    this._fpsMeter = new FPSMeter({ decimals: 0, graph: true });
                    this._fpsMeter.hide();
                };
            """.trimIndent(),
            expected = """new (typeof FPSMeter !== "undefined" ? FPSMeter :""",
        ),
        "fontfaceobserver-missing" to Case(
            path = "js/rpg_core.js",
            source = """
                Graphics.loadFont = function (name, url) {
                    var font = new FontFaceObserver(name);
                    font.load().then(function () { Graphics._fontLoaded(name); });
                };
            """.trimIndent(),
            expected = """new (typeof FontFaceObserver !== "undefined" ? FontFaceObserver :""",
        ),
        "fossil-first-plugin-block" to Case(
            path = "js/plugins/FOSSIL.js",
            source = """
                if (!isFirstPlugin("FOSSIL")) {
                    throw new Error("FOSSIL needs to be the first plugin. " +
                        "If FOSSIL is not the first plugin, everything will break!");
                }
            """.trimIndent(),
            expected = "console.warn(\"FOSSIL needs to be the first plugin. \"",
        ),
        "plugin-alert-dialog" to Case(
            path = "js/plugins/YEP_CoreEngine.js",
            source = """
                if (!Imported.YEP_CoreEngine) {
                    alert("YEP_CoreEngine plugin is required and must be above this plugin!");
                }
            """.trimIndent(),
            expected = "console.warn(\"YEP_CoreEngine plugin is required",
        ),
        "plugin-print-error-dialog" to Case(
            path = "js/plugins/YEP_DamageCore.js",
            source = """
                try { eval(formula); } catch (e) {
                    Graphics.printError("DAMAGE FORMULA ERROR", String(e));
                }
            """.trimIndent(),
            expected = "console.error(\"DAMAGE FORMULA ERROR\", String(e));",
        ),
        "imported-global-guard" to Case(
            path = "js/plugins/SomePlugin.js",
            source = """
                if (Imported.YEP_CoreEngine) { enableCoreFeatures(); }
                Imported.SomePlugin = true;
            """.trimIndent(),
            expected = """if ((typeof Imported !== "undefined" ? Imported : {}).YEP_CoreEngine)""",
        ),
        "loadidset-global-guard" to Case(
            path = "js/plugins/SaveMenu.js",
            source = "var slot = loadidset + 1;",
            expected = """var slot = (typeof loadidset !== "undefined" ? loadidset : 0) + 1;""",
        ),
        "saveload-menu-flag-guard" to Case(
            path = "js/plugins/SaveMenu.js",
            source = "if (SaveLoadMenuFlg) { openSaveMenu(); }",
            expected = """if ((typeof SaveLoadMenuFlg !== "undefined" ? SaveLoadMenuFlg : false))""",
        ),
        "game-switches-variables-null" to Case(
            path = "js/plugins/EarlyPlugin.js",
            source = """
                if (${'$'}gameSwitches.value(12)) { run(); }
                var gold = ${'$'}gameVariables.value(3);
                ${'$'}gameSwitches.setValue(12, false);
            """.trimIndent(),
            expected = "if (${'$'}gameSwitches?.value(12)) { run(); }",
        ),
        "bitmap-field-null" to Case(
            path = "js/plugins/WindowPlugin.js",
            source = """
                Window_Custom.prototype.refresh = function () {
                    var width = this._bitmap.measureTextWidth(this._text);
                    this._bitmap.clear();
                };
            """.trimIndent(),
            expected = "var width = this._bitmap?.measureTextWidth(this._text);",
        ),
        "plugin-parameters-json-parse" to Case(
            path = "js/plugins/StructPlugin.js",
            source = """
                var settings = JSON.parse(PluginManager.parameters("StructPlugin")["Settings"]);
            """.trimIndent(),
            expected = """JSON.parse(PluginManager.parameters("StructPlugin")["Settings"] || "null")""",
        ),
        "plugin-parameters-number-parse" to Case(
            path = "js/plugins/FontPlugin.js",
            source = """
                var fontSize = parseInt(PluginManager.parameters("FontPlugin")["Font Size"]);
                var scale = parseFloat(PluginManager.parameters("FontPlugin")["Scale"]);
            """.trimIndent(),
            expected = """var fontSize = (parseInt(PluginManager.parameters("FontPlugin")["Font Size"]) || 0);""",
        ),
        "brython-isnode" to Case(
            path = "js/plugins/BrythonPlugin.js",
            source = """
                var Brython = {};
                var isNode = typeof module !== "undefined" && !!module.exports;
            """.trimIndent(),
            expected = "var isNode = false;",
        ),
        "spriteset-map-balloon-sprites" to Case(
            path = "js/plugins/AnimatedSprites.js",
            source = """
                Spriteset_Map.prototype.initialize = function () {
                    Spriteset_Base.prototype.initialize.call(this);
                    this.createCharacters();
                };
            """.trimIndent(),
            expected = "this._balloonSprites = this._balloonSprites || [];",
        ),
        "current-script-src" to Case(
            path = "js/plugins/PathPlugin.js",
            source = "var folder = document.currentScript.src.replace(/[^/]*$/, \"\");",
            expected = "var folder = (document.currentScript ? document.currentScript.src : document.baseURI)",
        ),
        "core-video-play-promise" to Case(
            path = "js/rmmz_core.js",
            source = """
                Graphics._playVideo = function () {
                    this._video.play();
                };
            """.trimIndent(),
            expected = "this._video?.play()?.catch?.(function () {});",
        ),
        "movie-picture-video-play-promise" to Case(
            path = "js/plugins/MoviePicture.js",
            source = """
                MoviePicture.prototype.start = function () {
                    this._movieVideo.play();
                };
            """.trimIndent(),
            expected = "this._movieVideo.play()?.catch?.(function () {});",
        ),
    )

    @Test
    fun everyDefaultPatchHasASyntheticCase() {
        assertEquals(
            PatchTable.default.patches.map { it.id }.toSet(),
            cases.keys,
        )
    }

    @Test
    fun defaultPatchesTransformTheirFragments() {
        for ((id, case) in cases) {
            val result = PatchTable.default.apply(case.path, case.source)
            assertTrue(
                "patch $id did not apply to its fragment: ${result.applied}",
                result.applied.any { it.id == id },
            )
            assertTrue(
                "patch $id output missing expected fragment.\nExpected: ${case.expected}\nActual:\n${result.text}",
                result.text.contains(case.expected),
            )
        }
    }

    @Test
    fun transformedFragmentsParseAsJavaScript() {
        val node = runCatching {
            ProcessBuilder("node", "--version").redirectErrorStream(true).start()
        }.getOrNull()
        assumeTrue("node is not available for syntax checks", node != null)
        node!!.inputStream.readBytes()
        assumeTrue("node is not available for syntax checks", node.waitFor() == 0)

        for ((id, case) in cases) {
            val result = PatchTable.default.apply(case.path, case.source)
            val file = Files.createTempFile("compat-patch-$id", ".js").toFile()
            try {
                file.writeText(result.text)
                val process = ProcessBuilder("node", "--check", file.absolutePath)
                    .redirectErrorStream(true)
                    .start()
                val output = process.inputStream.bufferedReader().readText()
                assertEquals("patch $id broke JS syntax:\n$output\n${result.text}", 0, process.waitFor())
            } finally {
                file.delete()
            }
        }
    }

    @Test
    fun patchesDoNotFireOutsideTheirScope() {
        // The same fragments in the wrong place must stay untouched.
        val pluginFragmentInCore = PatchTable.default.apply(
            "js/rpg_core.js",
            "if (${'$'}gameSwitches.value(1)) { run(); } alert(\"plugin error\");",
        )
        assertFalse(pluginFragmentInCore.changed)

        val coreFragmentInPlugin = PatchTable.default.apply(
            "js/plugins/FakeCore.js",
            "Decrypter.x = function (arrayBuffer) { throw new Error(\"Header is wrong\"); };",
        )
        assertFalse(coreFragmentInPlugin.changed)

        val loggerElsewhere = PatchTable.default.apply(
            "js/plugins/logger.js",
            "function resolve(p) { return new URL(p, import.meta.url).pathname; }",
        )
        assertFalse(loggerElsewhere.changed)
    }

    @Test
    fun declaredGlobalsAreNotGuarded() {
        val declared = PatchTable.default.apply(
            "js/plugins/SaveMenu.js",
            "var loadidset = 4; var slot = loadidset + 1;",
        )
        assertFalse(declared.changed)

        val assigned = PatchTable.default.apply(
            "js/plugins/SaveMenu.js",
            "loadidset = 4;",
        )
        assertFalse(assigned.changed)
    }

    @Test
    fun bitmapFieldAssignmentsStayValid() {
        val result = PatchTable.default.apply(
            "js/plugins/WindowPlugin.js",
            "this._bitmap.width = 100; this._bitmap.clear();",
        )
        assertEquals("this._bitmap.width = 100; this._bitmap?.clear();", result.text)
    }

    @Test
    fun ordinaryGameCodeIsUntouched() {
        val source = """
            Scene_Title.prototype.create = function () {
                Scene_Base.prototype.create.call(this);
                this._backgroundSprite = new Sprite(ImageManager.loadTitle1("Castle"));
                var size = parseInt("28", 10);
                alert("Welcome to the game!");
            };
        """.trimIndent()
        val result = PatchTable.default.apply("js/plugins/TitlePlugin.js", source)
        assertFalse(result.changed)
        assertEquals(source, result.text)
    }

    @Test
    fun textureCapHonoursContext() {
        val source = """
            class Bitmap {
                initialize(width, height) {
                    this._canvas.width = Math.max(width || 0, 1);
                }
            }
        """.trimIndent()
        val result = PatchTable.default.apply(
            "js/rmmz_core.js",
            source,
            PatchContext(maxTextureSize = 8192),
        )
        assertTrue(result.text.contains("Math.min(Math.max(width || 0, 1), 8192)"))
    }

    @Test
    fun defaultTableIsValidAndCategorized() {
        val table = PatchTable.default
        assertTrue(table.patches.size >= 15)
        table.patches.forEach { patch ->
            assertTrue("patch ${patch.id} needs a comment", patch.comment.length > 40)
            assertTrue("patch ${patch.id} needs a category", patch.category.isNotBlank())
        }
        // Constructing a second table from the same entries revalidates ids,
        // regexes and replacement templates.
        assertEquals(table.patches, PatchTable(DefaultCompatPatches.all).patches)
    }
}
