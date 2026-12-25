package io.github.gdlbo.makerplay.runtime.wolf

import io.github.gdlbo.makerplay.wolfformat.EventCommand
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Resource form of opcode 140, mirroring the Rust `sound_command` tests:
 * options word = channel in bits 4..7, resource in bits 8..23 (`0xFFFF`
 * stops the channel), params[1] is the fade length in frames, and the
 * system database type `channel + 1` holds file/volume/frequency fields.
 */
class WolfSoundCommandTest {

    private fun command(params: IntArray) = EventCommand(
        paramCount = params.size + 1,
        commandType = 140,
        params = params,
        branchDepth = 0,
        strings = emptyList(),
        route = null,
    )

    private fun soundType(entries: List<WolfDatabase.EntryState>) = WolfDatabase.TypeState(
        name = "sound",
        fieldNames = listOf("file", "volume", "frequency"),
        entryNames = MutableList(entries.size) { "" },
        positions = intArrayOf(2000, 1000, 1001),
        entries = entries.toMutableList(),
    )

    private fun database(): WolfDatabase {
        val blank = WolfDatabase.TypeState("", emptyList(), mutableListOf(), intArrayOf(), mutableListOf())
        val bgm = soundType(
            listOf(
                WolfDatabase.EntryState(intArrayOf(0, 0), mutableListOf("BGM/title.ogg")),
            ),
        )
        val se = soundType(
            listOf(
                WolfDatabase.EntryState(intArrayOf(0, 0), mutableListOf("SystemFile/test.mp3")),
                WolfDatabase.EntryState(intArrayOf(50, 200), mutableListOf("Data\\SE\\hit.ogg")),
            ),
        )
        // Type index is channel + 1: BGM channels 0/1, SE channel 2.
        return WolfDatabase.forTestSystem(listOf(blank, bgm, blank, se))
    }

    @Test
    fun `se resource resolves path and percent defaults`() {
        val request = WolfSoundCommand.resolveResource(
            command(intArrayOf(0x20, 0)),
            database(),
        ).getOrThrow()
        assertEquals(2, request.channel)
        assertEquals(0, request.resourceId)
        assertEquals("Data/SystemFile/test.mp3", request.dataPath)
        assertEquals(100, request.volumePercent)
        assertEquals(100, request.frequencyPercent)
        assertEquals(0, request.fadeFrames)
        assertFalse(request.looping)
        assertFalse(request.isStop)
    }

    @Test
    fun `volume frequency and fade-in come from the entry and params`() {
        val request = WolfSoundCommand.resolveResource(
            command(intArrayOf(0x120, 45)),
            database(),
        ).getOrThrow()
        assertEquals("Data/SE/hit.ogg", request.dataPath)
        assertEquals(50, request.volumePercent)
        assertEquals(200, request.frequencyPercent)
        assertEquals(45, request.fadeFrames)
    }

    @Test
    fun `looping channels resolve against their own type`() {
        val request = WolfSoundCommand.resolveResource(
            command(intArrayOf(0x00, 0)),
            database(),
        ).getOrThrow()
        assertEquals(0, request.channel)
        assertEquals("Data/BGM/title.ogg", request.dataPath)
        assertTrue(request.looping)
    }

    @Test
    fun `stop needs no database and keeps the fade length`() {
        // 0xFFFFFF20: stop all SE voices; 0xFFFFFF00: stop channel 0.
        val se = command(intArrayOf(-224, 30))
        assertTrue(WolfSoundCommand.isStop(se))
        val request = WolfSoundCommand.resolveResource(se, null).getOrThrow()
        assertTrue(request.isStop)
        assertEquals(2, request.channel)
        assertEquals(30, request.fadeFrames)

        val bgm = WolfSoundCommand.resolveResource(
            command(intArrayOf(-256, 0)),
            null,
        ).getOrThrow()
        assertTrue(bgm.isStop)
        assertEquals(0, bgm.channel)
        assertEquals(0, bgm.fadeFrames)
    }

    @Test
    fun `unsupported forms fail explicitly`() {
        val db = database()
        // Resource past the end of the list.
        assertTrue(
            WolfSoundCommand.resolveResource(command(intArrayOf(0x220, 0)), db).isFailure,
        )
        // Top byte set on a play request.
        assertTrue(
            WolfSoundCommand.resolveResource(command(intArrayOf(0x0200_0020, 0)), db).isFailure,
        )
        // Nonzero source/control nibble (file form) and extended controls.
        assertTrue(
            WolfSoundCommand.resolveResource(command(intArrayOf(0x21, 0)), db).isFailure,
        )
        assertTrue(
            WolfSoundCommand.resolveResource(command(intArrayOf(0x20, 0, 1)), db).isFailure,
        )
        // Channel past SE, missing options, missing database.
        assertTrue(
            WolfSoundCommand.resolveResource(command(intArrayOf(0x30, 0)), db).isFailure,
        )
        assertTrue(
            WolfSoundCommand.resolveResource(command(intArrayOf()), db).isFailure,
        )
        assertTrue(
            WolfSoundCommand.resolveResource(command(intArrayOf(0x20, 0)), null).isFailure,
        )
    }

    @Test
    fun `fade gain interpolates both directions`() {
        assertEquals(0f, wolfSoundFadeGain(0f, 1f, 31, 31), 1e-6f)
        assertEquals(1f, wolfSoundFadeGain(0f, 1f, 31, 0), 1e-6f)
        assertEquals(0f, wolfSoundFadeGain(1f, 0f, 31, 0), 1e-6f)
        assertEquals(0.5f * 5f / 11f, wolfSoundFadeGain(0f, 0.5f, 11, 6), 1e-6f)
        assertEquals(1f, wolfSoundFadeGain(0.25f, 1f, 0, 0), 1e-6f)
    }
}
