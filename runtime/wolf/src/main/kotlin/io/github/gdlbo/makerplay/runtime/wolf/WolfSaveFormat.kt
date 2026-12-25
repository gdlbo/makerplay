package io.github.gdlbo.makerplay.runtime.wolf

import io.github.gdlbo.makerplay.wolfformat.BoundedReader
import io.github.gdlbo.makerplay.wolfformat.WolfFormatException
import java.io.ByteArrayOutputStream

/**
 * MakerPlay's atomic WOLF save format ("MKPS", version 1).
 *
 * Layout: 8-byte magic `MKP\0SAVE\0`, u32 version, then length-prefixed
 * sections. Every section carries its own size so a corrupt or truncated tail
 * cannot corrupt earlier sections; readers validate all bounds before
 * allocating. Writers produce the full byte array first so persistence can be
 * a single atomic file replacement (see [WolfGameSaveManager]).
 *
 * Sections:
 * - header: title string, map id, tile position
 * - vars:   interpreter numeric variable slots
 * - strs:   interpreter string variable slots
 * - core:   optional trailing section (facing, party graphics, chip
 *           overrides, banned inputs, random state). Saves written before
 *           it existed decode with defaults, and older readers stop after
 *           the strings section, so the version stays 1.
 */
object WolfSaveFormat {

    /** `MKP\u0000SAVE\u0000` */
    val MAGIC: ByteArray =
        byteArrayOf(0x4D, 0x4B, 0x50, 0, 0x53, 0x41, 0x56, 0x45, 0) // "MKP?SAVE?"
    const val VERSION = 1

    data class GameState(
        val title: String,
        val mapPath: String,
        val tileX: Int,
        val tileY: Int,
        val variables: Map<Int, Int>,
        val strings: Map<Int, String>,
        /** Hero facing direction name (WolfGameEngine.Direction), "" = down. */
        val facing: String = "",
        /** Party walk graphics, leader first; "" is a blank slot. */
        val partyMembers: List<String> = emptyList(),
        val partyTransparent: Boolean = false,
        val partyFollowing: Boolean = true,
        val partySynchro: Boolean = false,
        /** 240 chip settings: chip number -> option bits. */
        val chipSettings: Map<Int, Int> = emptyMap(),
        /** 241 chipset override, -1 = the map's own tileset. */
        val chipsetOverride: Int = -1,
        /** 242 overwritten cells: [layer, x, y, chip] quads. */
        val overwrittenChips: List<Int> = emptyList(),
        /** Banned basic input key ids (126). */
        val bannedInputs: List<Int> = emptyList(),
        /** Interpreter random LCG state; 0 = reseed. */
        val randomState: Int = 0,
    )

    fun encode(state: GameState): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(MAGIC)
        writeU32(out, VERSION.toLong())

        // Header section.
        val header = ByteArrayOutputStream()
        writeString(header, state.title)
        writeString(header, state.mapPath)
        writeS32(header, state.tileX)
        writeS32(header, state.tileY)
        writeSection(out, header.toByteArray())

        // Variables section.
        val vars = ByteArrayOutputStream()
        writeU32(vars, state.variables.size.toLong())
        state.variables.entries.sortedBy { it.key }.forEach { (key, value) ->
            writeS32(vars, key)
            writeS32(vars, value)
        }
        writeSection(out, vars.toByteArray())

        // Strings section.
        val strs = ByteArrayOutputStream()
        writeU32(strs, state.strings.size.toLong())
        state.strings.entries.sortedBy { it.key }.forEach { (key, value) ->
            writeS32(strs, key)
            writeString(strs, value)
        }
        writeSection(out, strs.toByteArray())

        // Core section (optional for readers; always written now).
        val core = ByteArrayOutputStream()
        writeString(core, state.facing)
        writeU32(core, state.partyMembers.size.toLong())
        state.partyMembers.forEach { writeString(core, it) }
        writeU32(core, (if (state.partyTransparent) 1 else 0).toLong())
        writeU32(core, (if (state.partyFollowing) 1 else 0).toLong())
        writeU32(core, (if (state.partySynchro) 1 else 0).toLong())
        writeU32(core, state.chipSettings.size.toLong())
        state.chipSettings.entries.sortedBy { it.key }.forEach { (chip, bits) ->
            writeS32(core, chip)
            writeS32(core, bits)
        }
        writeS32(core, state.chipsetOverride)
        writeU32(core, (state.overwrittenChips.size / 4).toLong())
        state.overwrittenChips.forEach { writeS32(core, it) }
        writeU32(core, state.bannedInputs.size.toLong())
        state.bannedInputs.forEach { writeS32(core, it) }
        writeS32(core, state.randomState)
        writeSection(out, core.toByteArray())
        return out.toByteArray()
    }

    fun decode(data: ByteArray): GameState {
        if (data.size < MAGIC.size) throw WolfFormatException("Save too small")
        if (!startsWithBytes(data, MAGIC)) {
            val plain = runCatching { WolfOfficialSave.decrypt(data) }.getOrNull()
            val official = plain?.let { runCatching { WolfOfficialSave.header(it) }.getOrNull() }
            if (plain != null && official != null &&
                official.gameName.isNotBlank() &&
                official.version in 1..WolfOfficialSave.HIGHEST_SUPPORTED_VERSION
            ) {
                val point = runCatching { WolfOfficialSave.resumePoint(plain, official) }.getOrNull()
                val where = if (point == null) "" else " at tile ${point.tileX},${point.tileY}"
                throw WolfFormatException(
                    "Official WOLF save '${official.gameName}' version 0x${official.version.toString(16)} " +
                        "is recognized$where, but its play state is not restored yet",
                )
            }
            throw WolfFormatException("Not a MakerPlay WOLF save")
        }

        val reader = BoundedReader(data, offset = MAGIC.size)
        val version = reader.readU4().toInt()
        if (version != VERSION) {
            throw WolfFormatException("Unsupported save version $version")
        }

        val header = section(reader)
        val title = header.readString(true)
        val mapPath = header.readString(true)
        val tileX = header.readS4()
        val tileY = header.readS4()

        val varsReader = section(reader)
        val varCount = varsReader.readCount("save variable")
        val variables = HashMap<Int, Int>(varCount)
        repeat(varCount) { variables[varsReader.readS4()] = varsReader.readS4() }

        val strReader = section(reader)
        val strCount = strReader.readCount("save string")
        val strings = HashMap<Int, String>(strCount)
        repeat(strCount) { strings[strReader.readS4()] = strReader.readString(true) }

        // Optional core section; pre-core saves end after the strings.
        var facing = ""
        var partyMembers: List<String> = emptyList()
        var partyTransparent = false
        var partyFollowing = true
        var partySynchro = false
        var chipSettings: Map<Int, Int> = emptyMap()
        var chipsetOverride = -1
        var overwrittenChips: List<Int> = emptyList()
        var bannedInputs: List<Int> = emptyList()
        var randomState = 0
        if (reader.remaining > 0) {
            val core = section(reader)
            facing = core.readString(true)
            val memberCount = core.readCount("save party member").coerceAtMost(64)
            partyMembers = List(memberCount) { core.readString(true) }
            partyTransparent = core.readU4() != 0L
            partyFollowing = core.readU4() != 0L
            partySynchro = core.readU4() != 0L
            val settingCount = core.readCount("save chip setting")
            val settings = HashMap<Int, Int>(settingCount)
            repeat(settingCount) { settings[core.readS4()] = core.readS4() }
            chipSettings = settings
            chipsetOverride = core.readS4()
            val cellCount = core.readCount("save overwritten chip")
            overwrittenChips = List(cellCount * 4) { core.readS4() }
            val bannedCount = core.readCount("save banned input").coerceAtMost(64)
            bannedInputs = List(bannedCount) { core.readS4() }
            randomState = core.readS4()
        }

        return GameState(
            title = title,
            mapPath = mapPath,
            tileX = tileX,
            tileY = tileY,
            variables = variables,
            strings = strings,
            facing = facing,
            partyMembers = partyMembers,
            partyTransparent = partyTransparent,
            partyFollowing = partyFollowing,
            partySynchro = partySynchro,
            chipSettings = chipSettings,
            chipsetOverride = chipsetOverride,
            overwrittenChips = overwrittenChips,
            bannedInputs = bannedInputs,
            randomState = randomState,
        )
    }

    private fun section(reader: BoundedReader): BoundedReader {
        val size = reader.readU4()
        if (size > reader.remaining) {
            throw WolfFormatException("Save section of $size bytes exceeds remaining ${reader.remaining}")
        }
        return reader.slice(size.toInt(), "save section")
    }

    private fun writeSection(out: ByteArrayOutputStream, payload: ByteArray) {
        writeU32(out, payload.size.toLong())
        out.write(payload)
    }

    private fun writeString(out: ByteArrayOutputStream, value: String) {
        val bytes = value.toByteArray(Charsets.UTF_8)
        writeU32(out, bytes.size.toLong())
        out.write(bytes)
    }

    private fun writeS32(out: ByteArrayOutputStream, value: Int) =
        writeU32(out, value.toLong() and 0xFFFFFFFFL)

    private fun writeU32(out: ByteArrayOutputStream, value: Long) {
        out.write((value and 0xFF).toInt())
        out.write(((value shr 8) and 0xFF).toInt())
        out.write(((value shr 16) and 0xFF).toInt())
        out.write(((value shr 24) and 0xFF).toInt())
    }

    private fun startsWithBytes(data: ByteArray, prefix: ByteArray): Boolean {
        if (data.size < prefix.size) return false
        for (i in prefix.indices) if (data[i] != prefix[i]) return false
        return true
    }
}
