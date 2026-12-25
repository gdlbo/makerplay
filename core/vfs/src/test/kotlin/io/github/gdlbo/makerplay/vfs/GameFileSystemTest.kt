package io.github.gdlbo.makerplay.vfs

import io.github.gdlbo.makerplay.codec.AssetCodecRegistry
import io.github.gdlbo.makerplay.codec.RpgMakerAssetCodec
import io.github.gdlbo.makerplay.fixtures.RpgMakerFixtureGenerator
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeNoException
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.nio.file.Files

class GameFileSystemTest {
    private lateinit var root: File

    @Before
    fun setUp() {
        root = Files.createTempDirectory("makerplay-vfs-test").toFile()
    }

    @After
    fun tearDown() {
        root.deleteRecursively()
    }

    @Test
    fun exactAndCaseFoldedPlainPathsBeatEncryptedAlternatives() {
        write("img/Icon.png", "plain")
        write("img/icon.png_", "mz")
        write("img/icon.rpgmvp", "mv")
        val vfs = mount()

        assertEquals(ResolutionKind.EXACT, vfs.resolve("img/Icon.png")?.kind)
        assertEquals("img/Icon.png", vfs.resolve("img/Icon.png")?.storedPath?.value)
        assertEquals(ResolutionKind.CASE_FOLDED, vfs.resolve("IMG/ICON.PNG")?.kind)
        assertEquals("img/Icon.png", vfs.resolve("IMG/ICON.PNG")?.storedPath?.value)
    }

    @Test
    fun encryptedAndCustomAliasesFollowDocumentedOrder() {
        write("img/Hero.png_", "mz")
        write("img/Hero.rpgmvp", "mv")
        write("custom/hero.bin", "custom")
        write("audio/Theme.rpgmvo", "audio")
        write("effects/Burst.efkefc_", "effect")
        write("data/MvOnly.rpgmvp", "mv-custom-order")
        val aliases = listOf(
            AssetAlias(GamePath.parse("img/Hero.png"), GamePath.parse("custom/hero.bin"), "custom"),
            AssetAlias(
                GamePath.parse("data/Custom.dat"),
                GamePath.parse("custom/hero.bin"),
                "custom"
            ),
            AssetAlias(
                GamePath.parse("data/MvOnly.png"),
                GamePath.parse("custom/hero.bin"),
                "custom"
            ),
        )
        val vfs = GameFileSystem(GameFileIndex.build(root), aliases)

        assertEquals(ResolutionKind.MZ_ENCRYPTED, vfs.resolve("img/Hero.png")?.kind)
        assertEquals("img/Hero.png_", vfs.resolve("img/Hero.png")?.storedPath?.value)
        assertEquals(ResolutionKind.MV_ENCRYPTED, vfs.resolve("audio/theme.ogg")?.kind)
        assertEquals("audio/Theme.rpgmvo", vfs.resolve("audio/theme.ogg")?.storedPath?.value)
        assertEquals(ResolutionKind.CUSTOM_ALIAS, vfs.resolve("data/Custom.dat")?.kind)
        assertEquals(ResolutionKind.CUSTOM_ALIAS, vfs.resolve("DATA/CUSTOM.DAT")?.kind)
        assertEquals(ResolutionKind.MZ_ENCRYPTED, vfs.resolve("effects/Burst.efkefc")?.kind)
        assertEquals(ResolutionKind.MV_ENCRYPTED, vfs.resolve("data/MvOnly.png")?.kind)
        assertNull(vfs.resolve("missing.file"))
        assertNull(vfs.resolve("../index.html"))
    }

    @Test
    fun caseFoldedAliasCollisionsAreRejected() {
        write("custom/hero.bin", "custom")
        val aliases = listOf(
            AssetAlias(GamePath.parse("data/Custom.dat"), GamePath.parse("custom/hero.bin"), "one"),
            AssetAlias(GamePath.parse("DATA/CUSTOM.DAT"), GamePath.parse("custom/hero.bin"), "two"),
        )

        assertThrows(IllegalArgumentException::class.java) {
            GameFileSystem(GameFileIndex.build(root), aliases)
        }
    }

    @Test
    fun plainOpenSupportsMimeValidatorsAndBoundedRanges() {
        write("audio/theme.ogg", "0123456789")
        val vfs = mount()

        val full = vfs.open("audio/theme.ogg") as VfsOpenResult.Found
        full.stream.use { stream ->
            assertEquals(10, stream.available())
            assertEquals(4, stream.skip(4))
            assertEquals(6, stream.available())
            assertArrayEquals("456789".toByteArray(), stream.readBytes())
            assertEquals(0, stream.available())
        }
        assertEquals("audio/ogg", full.asset.mimeType)
        assertTrue(full.asset.entityTag.startsWith("W/\""))
        assertEquals(10L, full.contentLength)
        assertNull(full.contentRange)

        val partial = vfs.open("audio/theme.ogg", ByteRange(2, 5)) as VfsOpenResult.Found
        partial.stream.use { assertArrayEquals("2345".toByteArray(), it.readBytes()) }
        assertEquals(4L, partial.contentLength)
        assertEquals("bytes 2-5/10", partial.contentRange)

        assertEquals(
            VfsOpenResult.RangeNotSatisfiable(10),
            vfs.open("audio/theme.ogg", ByteRange(10)),
        )
    }

    @Test
    fun engineSelectedMediaFormatsFallBackToAvailableVariants() {
        write("audio/bgm/Theme.ogg", "OggS-audio")
        write("audio/se/Confirm.m4a", "m4a-audio")
        write("movies/Intro.mp4", "mp4-video")
        write("movies/Ending.webm", "webm-video")
        val vfs = mount()

        val audio = vfs.open("audio/bgm/Theme.m4a") as VfsOpenResult.Found
        val reverseAudio = vfs.open("audio/se/Confirm.ogg") as VfsOpenResult.Found
        val video = vfs.open("movies/Intro.webm", ByteRange(4, 8)) as VfsOpenResult.Found
        val reverseVideo = vfs.open("movies/Ending.mp4") as VfsOpenResult.Found

        audio.stream.use { assertArrayEquals("OggS-audio".toByteArray(), it.readBytes()) }
        reverseAudio.stream.close()
        video.stream.use { assertArrayEquals("video".toByteArray(), it.readBytes()) }
        reverseVideo.stream.close()
        assertEquals(ResolutionKind.MEDIA_FORMAT_FALLBACK, audio.asset.kind)
        assertEquals("audio/bgm/Theme.ogg", audio.asset.storedPath.value)
        assertEquals("audio/ogg", audio.asset.mimeType)
        assertEquals("audio/mp4", reverseAudio.asset.mimeType)
        assertEquals("video/mp4", video.asset.mimeType)
        assertEquals("bytes 4-8/9", video.contentRange)
        assertEquals("video/webm", reverseVideo.asset.mimeType)
    }

    @Test
    fun mediaFallbackSupportsEncryptedAlternativesButStaysInMediaDirectories() {
        write("audio/bgm/Theme.ogg_", "encrypted")
        write("other/Theme.ogg", "unrelated")
        val vfs = GameFileSystem(
            GameFileIndex.build(root),
            codecs = AssetCodecRegistry.of(RpgMakerAssetCodec.fromHexKey("00".repeat(16))),
        )

        val encrypted = vfs.resolve("audio/bgm/Theme.m4a")

        assertEquals(ResolutionKind.MEDIA_FORMAT_FALLBACK, encrypted?.kind)
        assertEquals("audio/bgm/Theme.ogg_", encrypted?.storedPath?.value)
        assertEquals("audio/ogg", encrypted?.mimeType)
        assertNull(vfs.resolve("other/Theme.m4a"))
    }

    @Test
    fun recoversOnlyUniquePathsWithOneMissingDirectorySeparator() {
        write("img/system/Wave_B.rpgmvp", "wave")
        write("img/pictures/map_move.rpgmvp", "map")
        val vfs = mount()

        val wave = vfs.resolve("img/systemWave_B.rpgmvp")
        val map = vfs.resolve("img/picturesmap_move.rpgmvp")

        assertEquals(ResolutionKind.MISSING_SEPARATOR_FALLBACK, wave?.kind)
        assertEquals("img/system/Wave_B.rpgmvp", wave?.storedPath?.value)
        assertEquals(ResolutionKind.MISSING_SEPARATOR_FALLBACK, map?.kind)
        assertEquals("img/pictures/map_move.rpgmvp", map?.storedPath?.value)
    }

    @Test
    fun nameVariantsResolveSpacingAndWidthDifferences() {
        write("img/pictures/Hero .png", "trailing-space")
        write("img/pictures/Villain.png", "plain")
        write("img/pictures/Double  Space.png", "double")
        write("img/pictures/FullWidth.png", "width")
        val vfs = mount()

        val trailing = vfs.resolve("img/pictures/Hero.png")
        assertEquals(ResolutionKind.NAME_VARIANT_FALLBACK, trailing?.kind)
        assertEquals("img/pictures/Hero .png", trailing?.storedPath?.value)
        assertEquals(
            "img/pictures/Villain.png",
            vfs.resolve("img/pictures/Villain\u3000.png")?.storedPath?.value,
        )
        assertEquals(
            "img/pictures/Double  Space.png",
            vfs.resolve("img/pictures/Double Space.png")?.storedPath?.value,
        )
        assertEquals(
            "img/pictures/FullWidth.png",
            vfs.resolve("img/pictures/ＦｕｌｌＷｉｄｔｈ.png")?.storedPath?.value,
        )
        assertEquals(
            "img/pictures/Hero .png",
            vfs.resolve("img/pictures/Hero\u3000.png")?.storedPath?.value,
        )
    }

    @Test
    fun nameVariantsResolveEncryptedAndAudioForms() {
        write("img/pictures/Trust .png_", "mz-encrypted")
        write("img/pictures/Mv Hero.rpgmvp", "mv-encrypted")
        write("img/pictures/Underscore_.png", "underscore-encrypted")
        write("audio/bgm/Theme .ogg_", "audio-encrypted")
        write("audio/se/Confirm .rpgmvo", "audio-mv-encrypted")
        val vfs = mount()

        val mz = vfs.resolve("img/pictures/Trust\u3000.png")
        assertEquals(ResolutionKind.NAME_VARIANT_FALLBACK, mz?.kind)
        assertEquals("img/pictures/Trust .png_", mz?.storedPath?.value)
        assertEquals("image/png", mz?.mimeType)
        assertTrue(vfs.open("img/pictures/Trust\u3000.png") is VfsOpenResult.RequiresCodec)

        val mv = vfs.resolve("img/pictures/Mv\u3000Hero.png")
        assertEquals("img/pictures/Mv Hero.rpgmvp", mv?.storedPath?.value)
        assertEquals(
            "img/pictures/Underscore_.png",
            vfs.resolve("img/pictures/Underscore.png")?.storedPath?.value,
        )

        val audio = vfs.resolve("audio/bgm/Theme.m4a")
        assertEquals(ResolutionKind.NAME_VARIANT_FALLBACK, audio?.kind)
        assertEquals("audio/bgm/Theme .ogg_", audio?.storedPath?.value)
        assertEquals("audio/ogg", audio?.mimeType)
        assertEquals(
            "audio/se/Confirm .rpgmvo",
            vfs.resolve("audio/se/Confirm.ogg")?.storedPath?.value,
        )
    }

    @Test
    fun exactNameStillBeatsNameVariants() {
        write("img/Hero.png", "exact")
        write("img/Hero .png", "variant")
        val vfs = mount()

        assertEquals(ResolutionKind.EXACT, vfs.resolve("img/Hero.png")?.kind)
        assertEquals("img/Hero.png", vfs.resolve("img/Hero.png")?.storedPath?.value)
    }

    @Test
    fun bracketDigitSpacingResolvesBothWays() {
        write("img/pictures/Hero[8 8 8 8].png", "spaced-digits")
        write("img/pictures/Villain[7777].png", "tight-digits")
        val vfs = mount()

        val spaced = vfs.resolve("img/pictures/Hero[8888].png")
        assertEquals(ResolutionKind.NAME_VARIANT_FALLBACK, spaced?.kind)
        assertEquals("img/pictures/Hero[8 8 8 8].png", spaced?.storedPath?.value)
        val tight = vfs.resolve("img/pictures/Villain[7 7 7 7].png")
        assertEquals(ResolutionKind.NAME_VARIANT_FALLBACK, tight?.kind)
        assertEquals("img/pictures/Villain[7777].png", tight?.storedPath?.value)
    }

    @Test
    fun spaceBeforeBracketResolvesBothWays() {
        write("img/pictures/Hero [8888].png", "space-before")
        write("img/pictures/Villain[7777].png", "no-space-before")
        val vfs = mount()

        assertEquals(
            "img/pictures/Hero [8888].png",
            vfs.resolve("img/pictures/Hero[8888].png")?.storedPath?.value,
        )
        assertEquals(
            "img/pictures/Villain[7777].png",
            vfs.resolve("img/pictures/Villain [7777].png")?.storedPath?.value,
        )
    }

    @Test
    fun bracketDigitSpacingAndSpaceBeforeBracketCombine() {
        write("img/pictures/Mage [6 6 6 6].png", "both-spaced")
        write("img/pictures/Cleric[5555].png", "neither-spaced")
        val vfs = mount()

        assertEquals(
            "img/pictures/Mage [6 6 6 6].png",
            vfs.resolve("img/pictures/Mage[6666].png")?.storedPath?.value,
        )
        assertEquals(
            "img/pictures/Cleric[5555].png",
            vfs.resolve("img/pictures/Cleric [5 5 5 5].png")?.storedPath?.value,
        )
    }

    @Test
    fun exactBracketNameBeatsBracketVariants() {
        write("img/pictures/Hero[8888].png", "exact-tight")
        write("img/pictures/Hero [8 8 8 8].png", "variant-spaced")
        val vfs = mount()

        val tight = vfs.resolve("img/pictures/Hero[8888].png")
        assertEquals(ResolutionKind.EXACT, tight?.kind)
        assertEquals("img/pictures/Hero[8888].png", tight?.storedPath?.value)
        val spaced = vfs.resolve("img/pictures/Hero [8 8 8 8].png")
        assertEquals(ResolutionKind.EXACT, spaced?.kind)
        assertEquals("img/pictures/Hero [8 8 8 8].png", spaced?.storedPath?.value)
    }

    @Test
    fun bracketSpacingOnlyAppliesBetweenDigitsInsideBrackets() {
        write("img/pictures/[a b c d].png", "letters")
        write("img/pictures/8 8 8 8.png", "bare-digits")
        write("img/pictures/[ 8 8 8 8 ].png", "padded")
        val vfs = mount()

        assertNull(vfs.resolve("img/pictures/[abcd].png"))
        assertNull(vfs.resolve("img/pictures/8888.png"))
        assertNull(vfs.resolve("img/pictures/[8888].png"))
    }

    @Test
    fun encryptedAssetRequiresCodecInsteadOfServingStoredBytes() {
        write("img/Hero.png_", "encrypted")
        val result = mount().open("img/Hero.png")

        assertTrue(result is VfsOpenResult.RequiresCodec)
        assertEquals("image/png", (result as VfsOpenResult.RequiresCodec).asset.mimeType)
    }

    @Test
    fun encryptedMvAndMzFixturesSupportFullAndRangedReads() {
        RpgMakerFixtureGenerator.standardEncryptedAssets().forEach { fixture ->
            val stripWww = fixture.files.keys.any { it.startsWith("www/") }
            root.deleteRecursively()
            root.mkdirs()
            fixture.files.forEach { (path, bytes) ->
                write(if (stripWww) path.removePrefix("www/") else path, bytes)
            }
            val codec = RpgMakerAssetCodec.fromHexKey(fixture.encryptionKey)
            val vfs = GameFileSystem(
                GameFileIndex.build(root),
                codecs = AssetCodecRegistry.of(codec),
            )

            val full = vfs.open(fixture.logicalAssetPath) as VfsOpenResult.Found
            full.stream.use { assertArrayEquals(fixture.plaintext, it.readBytes()) }
            assertEquals(fixture.plaintext.size.toLong(), full.contentLength)
            assertEquals(fixture.expectedMimeType, full.asset.mimeType)
            assertTrue(!full.asset.entityTag.contains(fixture.encryptionKey))

            val partial =
                vfs.open(fixture.logicalAssetPath, ByteRange(12, 20)) as VfsOpenResult.Found
            partial.stream.use {
                assertArrayEquals(
                    fixture.plaintext.copyOfRange(12, 21),
                    it.readBytes()
                )
            }
            assertEquals("bytes 12-20/${fixture.plaintext.size}", partial.contentRange)

            assertEquals(
                VfsOpenResult.RangeNotSatisfiable(fixture.plaintext.size.toLong()),
                vfs.open(fixture.logicalAssetPath, ByteRange(fixture.plaintext.size.toLong())),
            )
        }
    }

    @Test
    fun invalidEncryptedHeaderFailsClosed() {
        write("img/Broken.png_", ByteArray(32))
        val vfs = GameFileSystem(
            GameFileIndex.build(root),
            codecs = AssetCodecRegistry.of(RpgMakerAssetCodec.fromHexKey("00".repeat(16))),
        )

        assertTrue(vfs.open("img/Broken.png") is VfsOpenResult.InvalidAsset)
        assertTrue(vfs.open("img/Broken.png", ByteRange(16)) is VfsOpenResult.InvalidAsset)
    }

    @Test
    fun persistedIndexRebuildsWhenRootGainsAFile() {
        val original = write("index.html", "original")
        GameFileIndex.build(root).write()
        write("late.js", "late")

        val reopened = GameFileIndex.loadOrBuild(root)

        assertEquals(original.length(), reopened.exact(GamePath.parse("index.html"))?.size)
        assertEquals("late.js", reopened.exact(GamePath.parse("late.js"))?.path?.value)
    }

    @Test
    fun corruptIndexRebuildsAndReplacesIt() {
        write("index.html", "game")
        File(root, GameFileIndex.INDEX_FILE).writeText("corrupt")

        val rebuilt = GameFileIndex.loadOrBuild(root)

        assertEquals("index.html", rebuilt.entries.single().path.value)
        assertTrue(File(root, GameFileIndex.INDEX_FILE).length() > "corrupt".length)
    }

    @Test
    fun caseFoldCollisionIsRejected() {
        write("img/Icon.png", "one")
        write("img/icon.png", "two")
        assumeTrue(File(root, "img").listFiles().orEmpty().size == 2)

        assertThrows(IllegalArgumentException::class.java) { GameFileIndex.build(root) }
    }

    @Test
    fun indexAndMetadataFilesAreNeverServed() {
        write("index.html", "game")
        write(".makerplay.properties", "private")
        write(".MAKERPLAY.PROPERTIES", "private-case-variant")
        GameFileIndex.build(root).write()

        val reopened = GameFileIndex.loadOrBuild(root)

        assertNull(reopened.exact(GamePath.parse(".makerplay.properties")))
        assertNull(reopened.exact(GamePath.parse(".MAKERPLAY.PROPERTIES")))
        assertNull(reopened.exact(GamePath.parse(GameFileIndex.INDEX_FILE)))
    }

    @Test
    fun exposedEntriesCannotMutateTheIndex() {
        write("index.html", "game")
        val index = GameFileIndex.build(root)

        assertThrows(UnsupportedOperationException::class.java) {
            (index.entries as MutableList).clear()
        }
        assertEquals("index.html", index.entries.single().path.value)
    }

    @Test
    fun directoryListingsReuseIndexedChildrenAndRemainCaseInsensitive() {
        write("img/characters/Hero.rpgmvp", "hero")
        write("img/characters/Villain.rpgmvp", "villain")
        write("img/system/Icon.rpgmvp", "icon")
        val vfs = mount()

        assertEquals(listOf("img"), vfs.list(""))
        assertEquals(listOf("characters", "system"), vfs.list("IMG"))
        assertEquals(
            listOf("Hero.rpgmvp", "Villain.rpgmvp"),
            vfs.list("IMG/CHARACTERS"),
        )
        assertNull(vfs.list("img/missing"))
    }

    @Test
    fun repeatedOpensAndAbsoluteFileUseVerifiedDirectory() {
        val first = write("img/characters/Hero.png", "hero")
        write("img/characters/Villain.png", "villain")
        write("index.html", "game")
        val vfs = mount()

        val hero = vfs.open("img/characters/Hero.png") as VfsOpenResult.Found
        hero.stream.use { assertArrayEquals("hero".toByteArray(), it.readBytes()) }
        val villain = vfs.open("img/characters/Villain.png") as VfsOpenResult.Found
        villain.stream.use { assertArrayEquals("villain".toByteArray(), it.readBytes()) }
        val index = vfs.open("index.html") as VfsOpenResult.Found
        index.stream.use { assertArrayEquals("game".toByteArray(), it.readBytes()) }
        assertEquals(first.canonicalFile, vfs.absoluteFile("img/characters/Hero.png"))
    }

    @Test
    fun symlinkedDirectoryBeforeFirstOpenFailsClosed() {
        write("img/Icon.png", "icon")
        val elsewhere = write("elsewhere/Icon.png", "icon").parentFile
        val vfs = mount()
        File(root, "img").deleteRecursively()
        try {
            Files.createSymbolicLink(File(root, "img").toPath(), elsewhere.toPath())
        } catch (error: Exception) {
            assumeNoException(error)
        }

        assertEquals(VfsOpenResult.Missing, vfs.open("img/Icon.png"))
        assertNull(vfs.absoluteFile("img/Icon.png"))
    }

    @Test
    fun symlinkedFileInVerifiedDirectoryFailsClosed() {
        write("img/Hero.png", "hero")
        val indexed = write("img/Villain.png", "villain")
        val replacement = write("replacement.png", "villain")
        val vfs = mount()
        // First open verifies and caches the img directory.
        (vfs.open("img/Hero.png") as VfsOpenResult.Found).stream.close()
        Files.delete(indexed.toPath())
        try {
            Files.createSymbolicLink(indexed.toPath(), replacement.toPath())
        } catch (error: Exception) {
            assumeNoException(error)
        }

        assertEquals(VfsOpenResult.Missing, vfs.open("img/Villain.png"))
        assertNull(vfs.absoluteFile("img/Villain.png"))
    }

    @Test
    fun changedSizeOrMtimeAfterIndexFailsClosed() {
        val resized = write("data/Resized.json", "12345")
        val retimed = write("data/Retimed.json", "12345")
        write("data/Stable.json", "12345")
        val vfs = mount()
        // First open verifies and caches the data directory.
        (vfs.open("data/Stable.json") as VfsOpenResult.Found).stream.close()

        resized.writeText("123456789")
        val retimedAt = Files.getLastModifiedTime(retimed.toPath()).toMillis() + 60_000
        assertTrue(retimed.setLastModified(retimedAt))

        assertEquals(VfsOpenResult.Missing, vfs.open("data/Resized.json"))
        assertEquals(VfsOpenResult.Missing, vfs.open("data/Retimed.json"))
        val stable = vfs.open("data/Stable.json") as VfsOpenResult.Found
        stable.stream.use { assertArrayEquals("12345".toByteArray(), it.readBytes()) }
    }

    @Test
    fun fileReplacedBySymlinkFailsClosed() {
        val indexed = write("data/Actor.json", "original")
        val replacement = write("replacement.json", "replacement")
        val vfs = mount()
        Files.delete(indexed.toPath())
        try {
            Files.createSymbolicLink(indexed.toPath(), replacement.toPath())
        } catch (error: Exception) {
            assumeNoException(error)
        }

        assertEquals(VfsOpenResult.Missing, vfs.open("data/Actor.json"))
    }

    private fun mount(): GameFileSystem = GameFileSystem(GameFileIndex.build(root))

    private fun write(path: String, content: String): File = File(root, path).apply {
        parentFile?.mkdirs()
        writeText(content)
    }

    private fun write(path: String, content: ByteArray): File = File(root, path).apply {
        parentFile?.mkdirs()
        writeBytes(content)
    }
}
