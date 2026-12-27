package io.github.gdlbo.makerplay.runtime.wolf

import io.github.gdlbo.makerplay.wolfformat.EventCommand
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Opcode 140 forms, mirroring the Rust `sound_command` tests: options
 * word = process in bits 0..3, channel in bits 4..7, signed entry in
 * bits 8..23 (`-1` stops the channel), source in bits 24..31 (0 entry,
 * 1 variable, 2 filename). The system database type `channel + 1`
 * holds file/volume/frequency fields.
 */
class WolfSoundCommandTest {

    private fun command(params: IntArray, strings: List<String> = emptyList()) =
        EventCommand(
            paramCount = params.size + 1,
            commandType = 140,
            params = params,
            branchDepth = 0,
            strings = strings,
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
    fun `volume frequency and SE delay come from the entry and params`() {
        val request = WolfSoundCommand.resolveResource(
            command(intArrayOf(0x120, 45)),
            database(),
        ).getOrThrow()
        assertEquals("Data/SE/hit.ogg", request.dataPath)
        assertEquals(50, request.volumePercent)
        assertEquals(200, request.frequencyPercent)
        assertEquals(45, request.delayFrames)
        assertEquals(0, request.fadeFrames)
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
    fun `filename form resolves channel volume and stop`() {
        // Nasu title BGM, Misao footstep, Nasu empty-name BGS stop.
        val bgm = WolfSoundCommand.resolveResource(
            command(
                intArrayOf(33554432, 0, 0, 0, 30, 100, 0, 0),
                listOf("BGM/Nasu_Title_screen.WAV"),
            ),
            null,
        ).getOrThrow()
        assertEquals(0, bgm.channel)
        assertEquals(-1, bgm.resourceId)
        assertEquals("Data/BGM/Nasu_Title_screen.WAV", bgm.dataPath)
        assertEquals(30, bgm.volumePercent)
        assertTrue(bgm.looping)

        val step = WolfSoundCommand.resolveResource(
            command(intArrayOf(33554464, 0, 0, 0, 0, 0), listOf("SE/☆足音(草).ogg")),
            null,
        ).getOrThrow()
        // Volume/frequency 0 is the manual's standard, not silence.
        assertEquals(100, step.volumePercent)
        assertEquals(100, step.frequencyPercent)
        assertFalse(step.looping)

        val stopCommand = command(
            intArrayOf(33554448, 0, 0, 0, 100, 100, 0),
            listOf(""),
        )
        assertTrue(WolfSoundCommand.isStop(stopCommand))
        val stop = WolfSoundCommand.resolveResource(stopCommand, null).getOrThrow()
        assertTrue(stop.isStop)
        assertEquals(1, stop.channel)

        // Volume may be a variable reference.
        val voiced = WolfSoundCommand.resolve(
            command(intArrayOf(33554464, 0, 0, 0, 2000017, 100), listOf("SE/☆bechyo.ogg")),
            null,
            readNumber = { raw -> if (raw == 2000017) 65 else 0 },
            expandFilename = { it },
        ).getOrThrow()
        assertEquals(65, voiced.volumePercent)
    }

    @Test
    fun `variable form names the entry`() {
        // Misao common-event SE: the CSelf variable holds the entry.
        val request = WolfSoundCommand.resolve(
            command(intArrayOf(16777248, 0, 1600033, 0, 0, 0, 1, 0)),
            database(),
            readNumber = { raw -> if (raw == 1600033) 1 else 0 },
            expandFilename = { it },
        ).getOrThrow()
        assertEquals(2, request.channel)
        assertEquals(1, request.resourceId)
        assertEquals("Data/SE/hit.ogg", request.dataPath)

        val stop = WolfSoundCommand.resolve(
            command(intArrayOf(16777248, 0, 9000018, 0)),
            database(),
            readNumber = { -1 },
            expandFilename = { it },
        ).getOrThrow()
        assertTrue(stop.isStop)
    }

    @Test
    fun `unsupported forms fail explicitly`() {
        val db = database()
        // Resource past the end of the list.
        assertTrue(
            WolfSoundCommand.resolveResource(command(intArrayOf(0x220, 0)), db).isFailure,
        )
        // Unknown process type and unknown source type.
        assertTrue(
            WolfSoundCommand.resolveResource(command(intArrayOf(0x24, 0)), db).isFailure,
        )
        assertTrue(
            WolfSoundCommand.resolveResource(
                command(intArrayOf(0x0300_0020, 0)),
                db,
            ).isFailure,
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
        // Words past the eighth are ignored, not a rejection.
        val extra = WolfSoundCommand.resolveResource(
            command(intArrayOf(0x20, 0, 0, 0, 0, 0, 0, 7, 8, 9)),
            db,
        ).getOrThrow()
        assertEquals("Data/SystemFile/test.mp3", extra.dataPath)
    }

    @Test
    fun `preload and free resolve like playback`() {
        val db = database()
        val preload = WolfSoundCommand.resolveResource(
            command(intArrayOf(0x121, 0)), db,
        ).getOrThrow()
        assertTrue(preload.isPreload)
        assertEquals("Data/SE/hit.ogg", preload.dataPath)
        val release = WolfSoundCommand.resolveResource(
            command(intArrayOf(0x122, 0)), db,
        ).getOrThrow()
        assertTrue(release.isRelease)
        assertEquals("Data/SE/hit.ogg", release.dataPath)
        val free = WolfSoundCommand.resolveResource(
            command(intArrayOf(0x123, 0)), db,
        ).getOrThrow()
        assertTrue(free.isFreeMemory)
        assertEquals("Data/SE/hit.ogg", free.dataPath)
        // Filename form keeps its process; an empty name under preload
        // names no resource instead of stopping the channel.
        val named = WolfSoundCommand.resolveResource(
            command(intArrayOf(33554432 + 3, 0, 0, 0, 30, 100, 0, 0), listOf("BGM/theme.ogg")),
            null,
        ).getOrThrow()
        assertTrue(named.isFreeMemory)
        assertEquals("Data/BGM/theme.ogg", named.dataPath)
        val empty = WolfSoundCommand.resolveResource(
            command(intArrayOf(33554432 + 1, 0), listOf("")),
            null,
        ).getOrThrow()
        assertTrue(empty.isPreload)
        assertTrue(empty.isStop)
    }

    @Test
    fun `preload cache evicts least recently used and frees by path`() {
        val cache = WolfSoundPreloadCache(maxBytes = 10)
        cache.put("a", ByteArray(6))
        cache.put("b", ByteArray(6))
        assertEquals(null, cache.get("a"))
        assertEquals(6, cache.get("b")?.size)
        cache.put("c", ByteArray(4))
        cache.get("b")
        cache.put("d", ByteArray(4))
        // b was touched after c, so c is the eviction victim.
        assertEquals(null, cache.get("c"))
        assertEquals(6, cache.get("b")?.size)
        cache.remove("b")
        assertEquals(null, cache.get("b"))
        // An entry larger than the whole cache is not stored.
        cache.put("big", ByteArray(11))
        assertEquals(null, cache.get("big"))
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
