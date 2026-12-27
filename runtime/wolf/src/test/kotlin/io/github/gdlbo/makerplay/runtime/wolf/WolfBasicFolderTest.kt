package io.github.gdlbo.makerplay.runtime.wolf

import io.github.gdlbo.makerplay.wolfformat.GameDataSource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Pro restart `-basic`/`-basic2` folder choice and path remapping. */
class WolfBasicFolderTest {

    private class FixtureSource(
        private val files: Map<String, ByteArray>,
    ) : GameDataSource {
        override fun read(relativePath: String): ByteArray =
            files[relativePath] ?: throw IllegalStateException("missing $relativePath")

        override fun list(relativeDir: String): List<String> {
            val prefix = if (relativeDir.isEmpty()) "" else "$relativeDir/"
            return files.keys
                .filter { it.startsWith(prefix) }
                .map { it.removePrefix(prefix).substringBefore('/') }
                .distinct()
        }

        override fun close() = Unit
    }

    private fun source() = FixtureSource(
        mapOf(
            "Data/BasicData/Game.dat" to byteArrayOf(1),
            "Data/Alt/Game.dat" to byteArrayOf(2),
            "Data/Alt/icon001.png" to byteArrayOf(3),
            "Data/MapData/Map001.mps" to byteArrayOf(4),
        ),
    )

    @Test
    fun argumentsNameTheFoldersInTryOrder() {
        assertEquals(
            listOf("A", "B Data"),
            WolfBasicFolder.arguments("""-basic2 "B Data" -x -basic A"""),
        )
        assertTrue(WolfBasicFolder.arguments("""-basic "" -basic2""").isEmpty())
        assertEquals(listOf("Alt"), WolfBasicFolder.arguments("-BASIC Alt"))
    }

    @Test
    fun chooseFallsBackWhenNoCandidateExists() {
        val source = source()
        assertEquals(
            "Alt",
            WolfBasicFolder.choose(source, listOf("Missing", "Alt")),
        )
        assertNull(WolfBasicFolder.choose(source, listOf("Missing")))
        assertNull(WolfBasicFolder.choose(source, listOf("../Alt")))
        assertNull(WolfBasicFolder.choose(source, listOf("BasicData")))
    }

    @Test
    fun wrapperReadsBasicDataFromTheChosenFolderOnly() {
        val wrapper = BasicFolderGameDataSource(source())
        assertEquals(1, wrapper.read("Data/BasicData/Game.dat")[0].toInt())
        wrapper.folder = "Alt"
        assertEquals(2, wrapper.read("Data/BasicData/Game.dat")[0].toInt())
        assertEquals(3, wrapper.read("BasicData/icon001.png")[0].toInt())
        // No per-file fallback into the original BasicData, maps and
        // the folder spelled directly are untouched.
        assertFalse(wrapper.has("Data/BasicData/Missing.dat"))
        assertTrue(wrapper.has("Data/MapData/Map001.mps"))
        assertTrue(wrapper.has("Data/Alt/Game.dat"))
        assertEquals(
            listOf("Game.dat", "icon001.png"),
            wrapper.list("Data/BasicData").sorted(),
        )
        assertTrue("BasicData" in wrapper.list("Data"))
        assertFalse("Alt" in wrapper.list("Data"))
    }
}
