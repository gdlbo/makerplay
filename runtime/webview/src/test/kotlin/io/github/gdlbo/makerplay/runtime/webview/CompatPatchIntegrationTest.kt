package io.github.gdlbo.makerplay.runtime.webview

import io.github.gdlbo.makerplay.vfs.GameFileIndex
import io.github.gdlbo.makerplay.vfs.GameFileSystem
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.nio.file.Files

class CompatPatchIntegrationTest {
    private lateinit var root: File
    private lateinit var responder: GameOriginResponder

    @Before
    fun setUp() {
        root = Files.createTempDirectory("makerplay-compat-patch-test").toFile()
    }

    @After
    fun tearDown() {
        root.deleteRecursively()
    }

    private fun rebuildResponder() {
        responder = GameOriginResponder(HOST, SESSION, GameFileSystem(GameFileIndex.build(root)))
    }

    private fun request(path: String): OriginResponse = responder.respond(
        "GET",
        "https://$HOST/session/$SESSION/asset/$path",
        emptyMap(),
    )

    private fun write(path: String, value: String) {
        File(root, path).apply {
            parentFile?.mkdirs()
            writeText(value)
        }
    }

    @Test
    fun pluginScriptIsPatchedWhenServedAndFileOnDiskIsUntouched() {
        val original = "if (${'$'}gameSwitches.value(1)) { run(); }"
        write("js/plugins/EarlyPlugin.js", original)
        rebuildResponder()

        val response = request("js/plugins/EarlyPlugin.js")
        assertEquals(200, response.statusCode)
        val served = response.body.bufferedReader().use { it.readText() }
        assertEquals("if (${'$'}gameSwitches?.value(1)) { run(); }", served)
        assertEquals(served.toByteArray().size.toString(), response.headers["Content-Length"])
        assertEquals(original, File(root, "js/plugins/EarlyPlugin.js").readText())
    }

    @Test
    fun coreScriptIsPatchedWhenServed() {
        write(
            "js/rpg_core.js",
            "Decrypter.decryptArrayBuffer = function (arrayBuffer) {" +
                " throw new Error(\"Header is wrong\"); };",
        )
        rebuildResponder()

        val served = request("js/rpg_core.js").body.bufferedReader().use { it.readText() }
        assertTrue(served.contains("return arrayBuffer;"))
        assertTrue(!served.contains("Header is wrong"))
    }

    @Test
    fun nonUtf8ScriptIsServedByteForByte() {
        // Shift_JIS bytes for a Japanese comment: not valid UTF-8, and the
        // patchable fragment must not tempt a lossy decode round trip.
        val bytes = byteArrayOf(0x2F, 0x2F, 0x20, 0x82.toByte(), 0xA0.toByte(), 0x0A) +
            "if (${'$'}gameSwitches.value(1)) { run(); }".toByteArray()
        File(root, "js/plugins/JapanesePlugin.js").apply {
            parentFile?.mkdirs()
            writeBytes(bytes)
        }
        rebuildResponder()

        val response = request("js/plugins/JapanesePlugin.js")
        assertEquals(bytes.size.toString(), response.headers["Content-Length"])
        assertArrayEquals(bytes, response.body.use { it.readBytes() })
    }

    @Test
    fun ordinaryScriptAndNonScriptAreUnchanged() {
        write("js/plugins/Plain.js", "var answer = 42;")
        write("data/System.json", "{\"gameTitle\":\"Plain\"}")
        rebuildResponder()

        assertEquals(
            "var answer = 42;",
            request("js/plugins/Plain.js").body.bufferedReader().use { it.readText() },
        )
        assertEquals(
            "{\"gameTitle\":\"Plain\"}",
            request("data/System.json").body.bufferedReader().use { it.readText() },
        )
    }

    private companion object {
        const val SESSION = "session-1"
        const val HOST = "g-test.game.local"
    }
}
