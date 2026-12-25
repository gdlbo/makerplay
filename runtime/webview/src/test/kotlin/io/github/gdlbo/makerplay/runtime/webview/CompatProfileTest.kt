package io.github.gdlbo.makerplay.runtime.webview

import io.github.gdlbo.makerplay.runtime.api.RuntimeSettings
import io.github.gdlbo.makerplay.vfs.GameFileIndex
import io.github.gdlbo.makerplay.vfs.GameFileSystem
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class CompatProfileTest {
    @Test
    fun scriptOverridesReplaceGameScriptsCaseInsensitively() {
        val root = Files.createTempDirectory("makerplay-compat-profile").toFile()
        try {
            File(root, "js/libs").mkdirs()
            File(root, "js/libs/pixi.js").writeText("game-pixi")
            File(root, "js/rpg_core.js").writeText("game-core")
            val responder = GameOriginResponder(
                HOST,
                SESSION,
                GameFileSystem(GameFileIndex.build(root)),
                scriptOverrides = mapOf(
                    "js/libs/pixi.js" to "bundled-pixi5".toByteArray(),
                    "js/rpg_core.js" to "bundled-core".toByteArray(),
                ),
            )

            val pixi = responder.respond(
                "GET",
                "https://$HOST/session/$SESSION/asset/js/libs/PIXI.JS",
                emptyMap(),
            )
            assertEquals(200, pixi.statusCode)
            assertEquals("bundled-pixi5", pixi.body.bufferedReader().use { it.readText() })

            val core = responder.respond(
                "GET",
                "https://$HOST/session/$SESSION/asset/js/rpg_core.js",
                mapOf("Range" to "bytes=0-6"),
            )
            assertEquals(206, core.statusCode)
            assertEquals("bundled", core.body.bufferedReader().use { it.readText() })
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun configScriptCarriesCompatFlagsAndDownscaleGate() {
        val script = RuntimeSettings(
            webGlEnabled = false,
            forceWebGl2 = true,
            forceWillReadFrequently = true,
            nwJsApiEnabled = false,
            externalModulesEnabled = false,
            desktopMode = true,
            bitmapDownscaleEnabled = false,
        ).configScript("")

        assertTrue(script.contains("webGlEnabled:false"))
        assertTrue(script.contains("forceWebGl2:true"))
        assertTrue(script.contains("forceWillReadFrequently:true"))
        assertTrue(script.contains("nwJsApiEnabled:false"))
        assertTrue(script.contains("externalModulesEnabled:false"))
        assertTrue(script.contains("desktopMode:true"))
        assertTrue(script.contains("bitmapDownscaleCap:0"))

        val defaults = RuntimeSettings().configScript("")
        assertTrue(defaults.contains("webGlEnabled:true"))
        assertTrue(defaults.contains("forceWebGl2:false"))
        assertTrue(defaults.contains("forceWillReadFrequently:false"))
        assertTrue(defaults.contains("nwJsApiEnabled:true"))
        assertTrue(defaults.contains("externalModulesEnabled:true"))
        assertTrue(defaults.contains("desktopMode:false"))
        assertTrue(
            defaults.contains(
                "bitmapDownscaleCap:${BitmapDownscalePolicy.MAX_DIMENSION}",
            ),
        )
    }

    @Test
    fun layoutScriptGatesWebGlContexts() {
        val layout = runtimeAsset("runtime-layout.js")
        assertTrue(layout.contains("config.webGlEnabled === false"))
        assertTrue(layout.contains("config.forceWebGl2"))
        assertTrue(layout.contains("\"webgl2\""))
        // Behaviour is exercised by src/test/js/runtime-layout.test.cjs;
        // this gate keeps the shipped asset wired to the same flag/threshold.
        assertTrue(layout.contains("config.forceWillReadFrequently"))
        assertTrue(layout.contains("512 * 512"))
    }

    private companion object {
        const val HOST = "compat.game.local"
        const val SESSION = "compat-session"
    }
}
