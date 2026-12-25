package io.github.gdlbo.makerplay.vfs

import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeNoException
import org.junit.Before
import org.junit.Test
import java.io.File
import java.nio.file.Files

class GameFileIndexCacheTest {
    private lateinit var root: File

    @Before
    fun setUp() {
        root = Files.createTempDirectory("makerplay-vfs-cache-test").toFile()
    }

    @After
    fun tearDown() {
        root.deleteRecursively()
    }

    @Test
    fun prebuiltCacheSurvivesSaveAndLogNoiseWithoutRewrite() {
        write("index.html", "game")
        write("IMG/Characters/Hero.PNG", "hero")
        GameFileIndex.build(root).write()
        val cache = File(root, GameFileIndex.INDEX_FILE).readBytes()

        write("save/file1.rmmzsave", "save")
        write("logs.txt", "log")
        write(".makerplay.properties", "private")
        val reopened = GameFileIndex.loadOrBuild(root)

        assertArrayEquals(cache, File(root, GameFileIndex.INDEX_FILE).readBytes())
        assertEquals(
            "IMG/Characters/Hero.PNG",
            reopened.folded(GamePath.parse("img/characters/hero.png"))?.path?.value,
        )
        assertEquals(listOf("Characters"), reopened.list("img"))
        assertEquals(listOf("Hero.PNG"), reopened.list("IMG/CHARACTERS"))
        assertNull(reopened.exact(GamePath.parse("save/file1.rmmzsave")))
    }

    @Test
    fun nestedAdditionAndRemovalInvalidatePrebuiltCache() {
        write("img/Icon.png", "icon")
        GameFileIndex.build(root).write()

        val added = write("img/New.png", "new")
        bumpDirectory("img")
        assertNotNull(GameFileIndex.loadOrBuild(root).exact(GamePath.parse("img/New.png")))

        assertTrue(added.delete())
        bumpDirectory("img")
        assertNull(GameFileIndex.loadOrBuild(root).exact(GamePath.parse("img/New.png")))
    }

    @Test
    fun enumerationPutsCommonFormatsFirst() {
        write("data/notes.xyz", "x")
        write("audio/Theme.ogg", "o")
        write("img/Hero.png", "p")
        write("img/Hero.png_", "e")
        write("data/Map001.json", "j")
        val index = GameFileIndex.build(root)

        assertEquals(
            listOf("img/Hero.png", "img/Hero.png_", "audio/Theme.ogg", "data/Map001.json", "data/notes.xyz"),
            index.enumerate().map { it.path.value },
        )
        assertEquals(
            listOf("audio/Theme.ogg"),
            index.entriesWithExtension(".OGG").map { it.path.value },
        )
        assertEquals(
            listOf("img/Hero.png_"),
            index.entriesWithExtension("png_").map { it.path.value },
        )
    }

    @Test
    fun directoryListingOrdersDirectoriesThenCommonFormats() {
        write("img/zzz.xyz", "x")
        write("img/aaa.json", "j")
        write("img/mmm.png", "p")
        write("img/sub/Icon.png", "i")
        val index = GameFileIndex.build(root)

        assertEquals(listOf("sub", "mmm.png", "aaa.json", "zzz.xyz"), index.list("img"))
    }

    @Test
    fun parallelBuildIndexesLargeTree() {
        repeat(40) { dir ->
            repeat(25) { file ->
                write("dir%02d/sub/File%02d.PNG".format(dir, file), "x")
            }
        }

        val index = GameFileIndex.build(root)

        assertEquals(1000, index.entries.size)
        assertEquals(1000, index.entriesWithExtension("png").size)
        assertNotNull(index.folded(GamePath.parse("DIR39/SUB/FILE24.PNG")))
        index.write()
        assertEquals(1000, GameFileIndex.loadOrBuild(root).entries.size)
    }

    @Test
    fun parallelBuildRejectsSymlinks() {
        write("img/Icon.png", "icon")
        try {
            Files.createSymbolicLink(
                File(root, "img/Link.png").toPath(),
                File(root, "img/Icon.png").toPath(),
            )
        } catch (error: Exception) {
            assumeNoException(error)
        }

        assertThrows(IllegalArgumentException::class.java) { GameFileIndex.build(root) }
    }

    private fun bumpDirectory(path: String) {
        val directory = File(root, path)
        assertTrue(directory.setLastModified(directory.lastModified() + 10_000))
    }

    private fun write(path: String, content: String): File = File(root, path).apply {
        parentFile?.mkdirs()
        writeText(content)
    }
}
