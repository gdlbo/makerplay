package io.github.gdlbo.makerplay.runtime.webview

import io.github.gdlbo.makerplay.runtime.webview.internal.bridge.RuntimeTranslatorBridge
import io.github.gdlbo.makerplay.vfs.GameFileIndex
import io.github.gdlbo.makerplay.vfs.GameFileSystem
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class RuntimeTranslatorBridgeTest {

    @Test
    fun parseRequestValidatesTokenAndBounds() {
        val message = """{"v":1,"token":"secret","texts":["こんにちは","こんにちは","  ","${"x".repeat(501)}"]}"""
        assertEquals(
            listOf("こんにちは"),
            RuntimeTranslatorBridge.parseRequest(message, "secret"),
        )
        assertNull(RuntimeTranslatorBridge.parseRequest(message, "wrong"))
        assertNull(RuntimeTranslatorBridge.parseRequest("""{"v":2,"token":"secret","texts":[]}""", "secret"))
        assertNull(RuntimeTranslatorBridge.parseRequest("not json", "secret"))
    }

    @Test
    fun sourceInjectsTokenAndDictionary() {
        val template = "const t = __MAKERPLAY_SESSION_TOKEN__; const d = __MAKERPLAY_TRANSLATOR_DICT__;"
        val session = RuntimeTranslatorBridge.Session("tok")
        val source = RuntimeTranslatorBridge.source(
            template,
            session,
            mapOf("こんにちは" to "Привет"),
        )
        assertTrue(source.contains("\"tok\""))
        assertTrue(source.contains("Привет"))
    }

    @Test
    fun translationOverlayWinsOverGameData() {
        val root = Files.createTempDirectory("makerplay-translator-overlay").toFile()
        try {
            File(root, "data").mkdirs()
            File(root, "data/Map001.json").writeText("""{"displayName":"村"}""")
            val responder = GameOriginResponder(
                host = "g-test.game.local",
                sessionId = "session-1",
                fileSystem = GameFileSystem(GameFileIndex.build(root)),
                translationOverlay = mapOf(
                    "data/map001.json" to """{"displayName":"Деревня"}"""
                        .toByteArray(Charsets.UTF_8),
                ),
            )
            val response = responder.respond(
                "GET",
                "https://g-test.game.local/session/session-1/asset/data/Map001.json",
                emptyMap(),
            )
            assertEquals(200, response.statusCode)
            assertTrue(
                response.body.bufferedReader(Charsets.UTF_8).use { it.readText() }
                    .contains("Деревня"),
            )
        } finally {
            root.deleteRecursively()
        }
    }
}
