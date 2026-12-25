package io.github.gdlbo.makerplay.runtime.wolf

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
            assertFalse(WolfNamedSaveFields.write(root, "Save/System.sav", 1_600_000, 1))
        } finally {
            root.deleteRecursively()
        }
    }
}
