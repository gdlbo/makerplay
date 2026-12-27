package io.github.gdlbo.makerplay.runtime.wolf

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class WolfNamedSaveFieldsTest {
    @Test
    fun fieldsPersistIndependentlyAndRejectUnsafePaths() {
        val root = Files.createTempDirectory("wolf-named").toFile()
        try {
            assertEquals(0, WolfNamedSaveFields.read(root, "Save/System.sav", 2_000_000))
            assertTrue(WolfNamedSaveFields.write(root, "Save/System.sav", 2_000_000, 42))
            assertTrue(WolfNamedSaveFields.write(root, "Save/System.sav", 2_000_001, -7))
            assertTrue(WolfNamedSaveFields.write(root, "Save/System.sav", 2_000_000, 99))
            assertEquals(99, WolfNamedSaveFields.read(root, "Save/System.sav", 2_000_000))
            assertEquals(-7, WolfNamedSaveFields.read(root, "Save/System.sav", 2_000_001))
            assertFalse(File(root, "Data/Save/System.sav").exists())
            assertFalse(WolfNamedSaveFields.write(root, "Save/../escape.sav", 0, 1))
            // CSelf and database field references round-trip as raw keys.
            assertTrue(WolfNamedSaveFields.write(root, "Save/System.sav", 1_600_000, 1))
            assertEquals(1, WolfNamedSaveFields.read(root, "System.sav", 1_600_000))
            assertEquals(
                99,
                WolfNamedSaveFields.read(root, "Data/Save/System.sav", 2_000_000),
            )
            assertNull( WolfNamedSaveFields.readOrNull(root, "Save/System.sav", 7))
            assertTrue(WolfNamedSaveFields.exists(root, "Save/System.sav"))
            assertFalse(WolfNamedSaveFields.exists(root, "Save/SaveData01.sav"))
            WolfNamedSaveFields.clear(root, "Save/System.sav")
            assertFalse(WolfNamedSaveFields.exists(root, "Save/System.sav"))
            assertNull(WolfNamedSaveFields.readOrNull(root, "Save/System.sav", 2_000_000))
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun stringFieldsPersistAndNormalizeNames() {
        val root = Files.createTempDirectory("wolf-named-string").toFile()
        try {
            assertNull(WolfNamedSaveFields.readStringOrNull(root, "Save/System.sav", 3_000_001))
            assertTrue(
                WolfNamedSaveFields.writeString(root, "System.sav", 3_000_001, "主人公"),
            )
            assertEquals(
                "主人公",
                WolfNamedSaveFields.readString(root, "Data/Save/System.sav", 3_000_001),
            )
            assertEquals(
                "Save/System.sav",
                WolfNamedSaveFields.normalizeName("save\\System.sav"),
            )
            assertNull(WolfNamedSaveFields.normalizeName("Save/../escape.sav"))
        } finally {
            root.deleteRecursively()
        }
    }
}
