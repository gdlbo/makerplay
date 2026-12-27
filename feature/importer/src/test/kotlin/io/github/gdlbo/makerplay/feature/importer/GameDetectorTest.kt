package io.github.gdlbo.makerplay.feature.importer

import io.github.gdlbo.makerplay.fixtures.RpgMakerFixtureGenerator
import io.github.gdlbo.makerplay.model.GameEngine
import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.ByteArrayInputStream
import java.util.Base64

class GameDetectorTest {

    @Test
    fun `detects wolf native deployment`() {
        val entries = listOf(
            entry("Game.exe", byteArrayOf(0x4d, 0x5a)),
            entry("Game.dat", ByteArray(9) { if (it == 8) 0x55 else 0 }),
            entry("CommonEvent.dat", byteArrayOf(1)),
            entry("Data/MapData/MapTree.dat", byteArrayOf(1)),
        )

        val detected = GameDetector().detect(entries, "Wolf sample")

        assertEquals(GameEngine.WOLF, detected.engine)
        assertEquals("Wolf sample", detected.title)
        assertEquals("WOLF RPG v3", detected.engineVersion)
    }

    @Test
    fun detectsWolfWithoutGameExe() {
        // Some distributions ship without Game.exe; data files are the signature.
        val entries = listOf(
            entry("Data/BasicData/Game.dat", ByteArray(9) { if (it == 8) 0x55 else 0 }),
            entry("Data/BasicData/CommonEvent.dat", byteArrayOf(1)),
            entry("Data/BasicData/MapTree.dat", byteArrayOf(1)),
        )

        val detected = GameDetector().detect(entries, "No exe sample")

        assertEquals(GameEngine.WOLF, detected.engine)
        assertEquals("WOLF RPG v3", detected.engineVersion)
    }

    @Test
    fun detects1xSingleDataArchiveDeployment() {
        // 1.x: the whole game in one root archive named after it,
        // beside a same-stem .ini and Game.exe; no loose data files.
        val entries = listOf(
            entry("Game.exe", byteArrayOf(0x4d, 0x5a)),
            entry("Sample.data", ByteArray(64) { 0x5a }),
            entry("Sample.ini", "Start=0".toByteArray()),
        )
        val detected = GameDetector().detect(entries, "sample")
        assertEquals(GameEngine.WOLF, detected.engine)
        assertEquals("sample", detected.title)
    }

    @Test
    fun detectsSplitWolfArchivesDeployment() {
        val entries = listOf(
            entry("Game.exe", byteArrayOf(0x4d, 0x5a)),
            entry("Data/BasicData.wolf", ByteArray(64) { 0x5a }),
            entry("Data/Picture.wolf", ByteArray(64) { 0x5a }),
            entry("Data/Script.wolf", ByteArray(64) { 0x5a }),
            entry("Data/Sound.wolf", ByteArray(64) { 0x5a }),
        )
        val detected = GameDetector().detect(entries, "Split sample")
        assertEquals(GameEngine.WOLF, detected.engine)
    }

    private fun entry(path: String, bytes: ByteArray) = ImportEntry(
        relativePath = path,
        size = bytes.size.toLong(),
        open = { ByteArrayInputStream(bytes) },
    )
    private val detector = GameDetector()

    @Test
    fun detectsMZVersionTitleAndEnabledPlugins() {
        val game = detector.detect(RpgMakerFixtureGenerator.mz().asImportSource().entries())

        assertEquals(GameEngine.MZ, game.engine)
        assertEquals("Legal MZ Fixture", game.title)
        assertEquals("1.8.0", game.engineVersion)
        assertEquals(listOf("FixturePlugin"), game.plugins)
        assertEquals("", game.sourcePrefix)
    }

    @Test
    fun detectsMVDeploymentInsideWww() {
        val files = RpgMakerFixtureGenerator.mvInWww() +
            ("www/Icon/ICON.PNG" to "artwork".toByteArray())
        val game = detector.detect(files.asImportSource().entries())

        assertEquals(GameEngine.MV, game.engine)
        assertEquals("1.6.2", game.engineVersion)
        assertEquals("www/", game.sourcePrefix)
        assertEquals("Icon/ICON.PNG", game.artworkRelativePath)
    }

    @Test
    fun usesGameFolderNameWhenSystemTitleIsBlank() {
        val files = RpgMakerFixtureGenerator.mz() +
            ("data/System.json" to "{\"gameTitle\":\"   \"}".toByteArray())

        val game = detector.detect(files.asImportSource().entries(), fallbackTitle = " My Game ")

        assertEquals("My Game", game.title)
    }

    @Test
    fun acceptsCryptoJsProtectedSystemAndObfuscatedPluginMetadata() {
        val files = RpgMakerFixtureGenerator.mz() + mapOf(
            "data/System.json" to protectedPayload(),
            "js/plugins.js" to "var _0xac8fe2=_0x2230;function _0x2230(){}".toByteArray(),
        )

        val game = detector.detect(files.asImportSource().entries(), fallbackTitle = "TE")

        assertEquals("TE", game.title)
        assertEquals(emptyList<String>(), game.plugins)
    }

    @Test
    fun invalidPluginsScriptDoesNotBlockImport() {
        val files = RpgMakerFixtureGenerator.mz() +
            ("js/plugins.js" to "var \$plugins = [{\"name\": broken,,,}];;;".toByteArray())

        val game = detector.detect(files.asImportSource().entries())

        assertEquals(GameEngine.MZ, game.engine)
        assertEquals(emptyList<String>(), game.plugins)
    }

    @Test
    fun recoversPluginNamesFromHandEditedPluginsScript() {
        val script = """
            // hand-edited plugin list
            var ${'$'}plugins =
            [
              { name: 'AlphaPlugin', status: true, description: 'a', parameters: {}, },
              { "name": "BetaPlugin", "status": false, },
              /* disabled below */
              { name: "GammaPlugin", status: 'false', parameters: { nested: 'x' } },
              { name: 'DeltaPlugin', status: true, parameters: { label: "it's fine", }, },
            ];
        """.trimIndent()
        val files = RpgMakerFixtureGenerator.mz() +
            ("js/plugins.js" to script.toByteArray())

        val game = detector.detect(files.asImportSource().entries())

        assertEquals(listOf("AlphaPlugin", "DeltaPlugin"), game.plugins)
    }

    @Test
    fun recoversPluginNamesFromTruncatedPluginsScript() {
        val script = "var \$plugins = [{\"name\":\"KeptPlugin\",\"status\":true},{\"name\":\"Cut"
        val files = RpgMakerFixtureGenerator.mz() +
            ("js/plugins.js" to script.toByteArray())

        val game = detector.detect(files.asImportSource().entries())

        assertEquals(listOf("KeptPlugin"), game.plugins)
    }

    @Test
    fun invalidSystemMetadataFallsBackToFolderTitle() {
        val files = RpgMakerFixtureGenerator.mz() +
            ("data/System.json" to "{not json at all".toByteArray())

        val game = detector.detect(files.asImportSource().entries(), fallbackTitle = "Folder Name")

        assertEquals("Folder Name", game.title)
        assertEquals(listOf("FixturePlugin"), game.plugins)
    }

    @Test
    fun recoversTitleFromHandEditedSystemMetadata() {
        val system = """
            {
              // hand-edited
              'gameTitle': 'Hand Edited Title',
              'hasEncryptedImages': false,
            }
        """.trimIndent()
        val files = RpgMakerFixtureGenerator.mz() +
            ("data/System.json" to system.toByteArray())

        val game = detector.detect(files.asImportSource().entries(), fallbackTitle = "Folder Name")

        assertEquals("Hand Edited Title", game.title)
    }

    @Test
    fun numericAndBomGameTitlesKeepDomSemantics() {
        val numeric = RpgMakerFixtureGenerator.mz() +
            ("data/System.json" to "{\"gameTitle\":42}".toByteArray())
        assertEquals("42", detector.detect(numeric.asImportSource().entries()).title)

        val bom = RpgMakerFixtureGenerator.mz() +
            ("data/System.json" to "\uFEFF{\"gameTitle\":\"Bom Title\"}".toByteArray())
        assertEquals("Bom Title", detector.detect(bom.asImportSource().entries()).title)
    }

    @Test(expected = ImportFailure::class)
    fun rejectsDeploymentWithoutSystemMetadata() {
        val files = RpgMakerFixtureGenerator.mz().filterKeys { it != "data/System.json" }
        detector.detect(files.asImportSource().entries())
    }

    private fun protectedPayload(): ByteArray {
        val container = ByteArray(32)
        "Salted__".toByteArray().copyInto(container)
        return Base64.getEncoder().encode(container)
    }
}
