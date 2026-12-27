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
 * - extra:  optional section after core (pictures, screen tone, party
 *           stash, hero/scroll/event placement, database diff and XY
 *           arrays, looping BGM/BGS with position). Older readers ignore
 *           trailing sections, so the version stays 1.
 * - selves: optional section after extra (common-event and map-event
 *           self-variable banks).
 * - picfx:  optional section after selves (per-slot conversion filter
 *           stacks and z-orders; the official save format carries no
 *           filters, so they live only here).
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
        /** Shown pictures in draw order (band, then z-order, then slot). */
        val pictures: List<WolfPictureState.Picture> = emptyList(),
        /** Screen tone channels (100 = neutral). */
        val toneRed: Int = 100,
        val toneGreen: Int = 100,
        val toneBlue: Int = 100,
        /** 160 transition selection, -1 = none. */
        val transitionMaskId: Int = -1,
        val transitionFrames: Int = 0,
        val transitionFlag: Boolean = false,
        val transitionMode: Int = 0,
        /** Party members stashed by the save-members special; null = none. */
        val partySavedMembers: List<String>? = null,
        val partySavedTransparent: Boolean = false,
        val partySavedFollowing: Boolean = true,
        /** Hero/scroll/event placement beyond the header tile. */
        val placement: WolfGameEngine.PlacementSnapshot =
            WolfGameEngine.PlacementSnapshot(),
        /** Database mutations against the pristine load, plus XY arrays. */
        val database: WolfDatabase.Snapshot = WolfDatabase.Snapshot(),
        /** Looping BGM/BGS voices with playback position. */
        val loopingAudio: List<LoopingAudio> = emptyList(),
        /** Common-event self banks by common-event id. */
        val commonSelves: Map<Int, Pair<Map<Int, Int>, Map<Int, String>>> = emptyMap(),
        /** Map-event self banks by (map path, event id). */
        val mapEventSelves: Map<Pair<String, Int>, Pair<Map<Int, Int>, Map<Int, String>>> =
            emptyMap(),
    )

    data class LoopingAudio(
        val channel: Int,
        /** Game-relative data path of the track. */
        val path: String,
        val volumePercent: Int,
        val frequencyPercent: Int,
        val positionMs: Int,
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

        val extra = ByteArrayOutputStream()
        writeU32(extra, state.pictures.size.toLong())
        for (picture in state.pictures) writePicture(extra, picture)
        writeS32(extra, state.toneRed)
        writeS32(extra, state.toneGreen)
        writeS32(extra, state.toneBlue)
        writeS32(extra, state.transitionMaskId)
        writeS32(extra, state.transitionFrames)
        writeU32(extra, if (state.transitionFlag) 1 else 0)
        writeU32(extra, if (state.partySavedMembers == null) 0 else 1)
        state.partySavedMembers?.let { members ->
            writeU32(extra, members.size.toLong())
            members.forEach { writeString(extra, it) }
        }
        writeU32(extra, if (state.partySavedTransparent) 1 else 0)
        writeU32(extra, if (state.partySavedFollowing) 1 else 0)
        writePlacement(extra, state.placement)
        writeDatabase(extra, state.database)
        writeU32(extra, state.loopingAudio.size.toLong())
        for (audio in state.loopingAudio) {
            writeS32(extra, audio.channel)
            writeString(extra, audio.path)
            writeS32(extra, audio.volumePercent)
            writeS32(extra, audio.frequencyPercent)
            writeS32(extra, audio.positionMs)
        }
        // Appended after the audio list; older saves end before it.
        writeS32(extra, state.transitionMode)
        writeSection(out, extra.toByteArray())

        // Selves section after extra; older readers ignore trailing
        // sections and older saves decode with empty banks.
        val selves = ByteArrayOutputStream()
        fun writeBank(numbers: Map<Int, Int>, strings: Map<Int, String>) {
            writeU32(selves, numbers.size.toLong())
            numbers.entries.sortedBy { it.key }.forEach { (key, value) ->
                writeS32(selves, key)
                writeS32(selves, value)
            }
            writeU32(selves, strings.size.toLong())
            strings.entries.sortedBy { it.key }.forEach { (key, value) ->
                writeS32(selves, key)
                writeString(selves, value)
            }
        }
        writeU32(selves, state.commonSelves.size.toLong())
        state.commonSelves.entries.sortedBy { it.key }.forEach { (id, bank) ->
            writeS32(selves, id)
            writeBank(bank.first, bank.second)
        }
        writeU32(selves, state.mapEventSelves.size.toLong())
        state.mapEventSelves.entries
            .sortedWith(compareBy({ it.key.first }, { it.key.second }))
            .forEach { (key, bank) ->
                writeString(selves, key.first)
                writeS32(selves, key.second)
                writeBank(bank.first, bank.second)
            }
        writeSection(out, selves.toByteArray())

        // Picture filter stacks and z-orders by slot; only pictures
        // carrying either are listed. Older readers ignore the section
        // and older saves decode unfiltered at z-order 0.
        val picfx = ByteArrayOutputStream()
        val styled = state.pictures
            .filter { it.filters.isNotEmpty() || it.zOrder != 0 }
            .sortedBy { it.slot }
        writeU32(picfx, styled.size.toLong())
        for (picture in styled) {
            writeS32(picfx, picture.slot)
            writeString(picfx, PictureFilter.encodeAll(picture.filters))
            writeS32(picfx, picture.zOrder)
        }
        writeSection(out, picfx.toByteArray())

        // Picture correction deltas (290 types 1/4/13/14/15) by slot;
        // only pictures carrying any are listed. The picture records
        // above hold the show/move base values. Older readers ignore
        // the section and older saves decode with neutral corrections.
        val piccorr = ByteArrayOutputStream()
        val corrected = state.pictures
            .filter { it.hasCorrections }
            .sortedBy { it.slot }
        writeU32(piccorr, corrected.size.toLong())
        for (picture in corrected) {
            writeS32(piccorr, picture.slot)
            listOf(
                picture.correctionColourR, picture.correctionColourG,
                picture.correctionColourB, picture.correctionDx,
                picture.correctionDy, picture.correctionZoomX,
                picture.correctionZoomY, picture.correctionAngleTenths,
                picture.correctionOpacity,
            ).forEach { writeS32(piccorr, it) }
        }
        writeSection(out, piccorr.toByteArray())
        return out.toByteArray()
    }

    fun decode(data: ByteArray): GameState {
        if (data.size < MAGIC.size) throw WolfFormatException("Save too small")
        if (!startsWithBytes(data, MAGIC)) {
            val plain = runCatching { WolfOfficialSave.decrypt(data) }.getOrNull()
            val official = plain?.let { runCatching { WolfOfficialSave.header(it) }.getOrNull() }
            if (plain != null && official != null &&
                official.gameName.isNotBlank() &&
                official.version in 1..WolfOfficialSave.HIGHEST_KNOWN_VERSION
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

        var pictures: List<WolfPictureState.Picture> = emptyList()
        var toneRed = 100
        var toneGreen = 100
        var toneBlue = 100
        var transitionMaskId = -1
        var transitionFrames = 0
        var transitionFlag = false
        var transitionMode = 0
        var partySavedMembers: List<String>? = null
        var partySavedTransparent = false
        var partySavedFollowing = true
        var placement = WolfGameEngine.PlacementSnapshot()
        var database = WolfDatabase.Snapshot()
        var loopingAudio: List<LoopingAudio> = emptyList()
        if (reader.remaining > 0) {
            val extra = section(reader)
            val pictureCount = extra.readCount("save picture").coerceAtMost(4096)
            pictures = List(pictureCount) { readPicture(extra) }
            toneRed = extra.readS4()
            toneGreen = extra.readS4()
            toneBlue = extra.readS4()
            transitionMaskId = extra.readS4()
            transitionFrames = extra.readS4()
            transitionFlag = extra.readU4() != 0L
            if (extra.readU4() != 0L) {
                val count = extra.readCount("save party stash").coerceAtMost(64)
                partySavedMembers = List(count) { extra.readString(true) }
            }
            partySavedTransparent = extra.readU4() != 0L
            partySavedFollowing = extra.readU4() != 0L
            placement = readPlacement(extra)
            database = readDatabase(extra)
            val audioCount = extra.readCount("save audio").coerceAtMost(8)
            loopingAudio = List(audioCount) {
                LoopingAudio(
                    channel = extra.readS4(),
                    path = extra.readString(true),
                    volumePercent = extra.readS4(),
                    frequencyPercent = extra.readS4(),
                    positionMs = extra.readS4(),
                )
            }
            if (extra.remaining >= 4) transitionMode = extra.readS4()
        }

        var commonSelves: Map<Int, Pair<Map<Int, Int>, Map<Int, String>>> = emptyMap()
        var mapEventSelves: Map<Pair<String, Int>, Pair<Map<Int, Int>, Map<Int, String>>> =
            emptyMap()
        if (reader.remaining > 0) {
            val selves = section(reader)
            fun readBank(): Pair<Map<Int, Int>, Map<Int, String>> {
                val numbers = HashMap<Int, Int>()
                repeat(selves.readCount("save self number")) {
                    numbers[selves.readS4()] = selves.readS4()
                }
                val strings = HashMap<Int, String>()
                repeat(selves.readCount("save self string")) {
                    strings[selves.readS4()] = selves.readString(true)
                }
                return numbers to strings
            }
            val common = HashMap<Int, Pair<Map<Int, Int>, Map<Int, String>>>()
            repeat(selves.readCount("save common self bank")) {
                common[selves.readS4()] = readBank()
            }
            commonSelves = common
            val mapEvents =
                HashMap<Pair<String, Int>, Pair<Map<Int, Int>, Map<Int, String>>>()
            repeat(selves.readCount("save map self bank")) {
                val path = selves.readString(true)
                val eventId = selves.readS4()
                mapEvents[path to eventId] = readBank()
            }
            mapEventSelves = mapEvents
        }

        if (reader.remaining > 0) {
            val picfx = section(reader)
            val styled = HashMap<Int, Pair<List<PictureFilter>, Int>>()
            repeat(picfx.readCount("save picture filter").coerceAtMost(4096)) {
                val slot = picfx.readS4()
                val filters = PictureFilter.decodeAll(picfx.readString(true))
                styled[slot] = filters to picfx.readS4()
            }
            if (styled.isNotEmpty()) {
                pictures = pictures.map { picture ->
                    styled[picture.slot]?.let { (filters, zOrder) ->
                        picture.copy(filters = filters, zOrder = zOrder)
                    } ?: picture
                }
            }
        }

        if (reader.remaining > 0) {
            val piccorr = section(reader)
            val corrections = HashMap<Int, IntArray>()
            repeat(piccorr.readCount("save picture correction").coerceAtMost(4096)) {
                val slot = piccorr.readS4()
                corrections[slot] = IntArray(9) { piccorr.readS4() }
            }
            if (corrections.isNotEmpty()) {
                pictures = pictures.map { picture ->
                    corrections[picture.slot]?.let { v ->
                        picture.copy(
                            correctionColourR = v[0], correctionColourG = v[1],
                            correctionColourB = v[2], correctionDx = v[3],
                            correctionDy = v[4], correctionZoomX = v[5],
                            correctionZoomY = v[6],
                            correctionAngleTenths = v[7],
                            correctionOpacity = v[8],
                        )
                    } ?: picture
                }
            }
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
            pictures = pictures,
            toneRed = toneRed,
            toneGreen = toneGreen,
            toneBlue = toneBlue,
            transitionMaskId = transitionMaskId,
            transitionFrames = transitionFrames,
            transitionFlag = transitionFlag,
            transitionMode = transitionMode,
            partySavedMembers = partySavedMembers,
            partySavedTransparent = partySavedTransparent,
            partySavedFollowing = partySavedFollowing,
            placement = placement,
            database = database,
            loopingAudio = loopingAudio,
            commonSelves = commonSelves,
            mapEventSelves = mapEventSelves,
        )
    }

    private fun writePicture(out: ByteArrayOutputStream, p: WolfPictureState.Picture) {
        writeS32(out, p.slot)
        writeString(out, p.fileName)
        listOf(
            p.x, p.y, p.anchor, p.opacity, p.divisionWidth, p.divisionHeight,
            p.pattern, p.zoom, p.zoomY, p.angleTenths, p.blendMode, p.displayType,
            p.colourR, p.colourG, p.colourB, p.delayFrames,
            if (p.isText) 1 else 0,
            p.fillWidth ?: Int.MIN_VALUE, p.fillHeight ?: Int.MIN_VALUE,
            p.fillColor ?: Int.MIN_VALUE, p.effectFrames,
            p.tweenOpacityFrom, p.tweenOpacityTo, p.tweenZoomFrom, p.tweenZoomTo,
            p.tweenPatternStep, p.tweenFramesLeft, p.tweenFramesTotal,
        ).forEach { writeS32(out, it) }
    }

    private fun readPicture(reader: BoundedReader): WolfPictureState.Picture {
        val slot = reader.readS4()
        val fileName = reader.readString(true)
        val v = IntArray(28) { reader.readS4() }
        fun nullable(value: Int): Int? = value.takeIf { it != Int.MIN_VALUE }
        return WolfPictureState.Picture(
            slot = slot, fileName = fileName, x = v[0], y = v[1], anchor = v[2],
            opacity = v[3], divisionWidth = v[4], divisionHeight = v[5],
            pattern = v[6], zoom = v[7], zoomY = v[8], angleTenths = v[9],
            blendMode = v[10], displayType = v[11], colourR = v[12],
            colourG = v[13], colourB = v[14], delayFrames = v[15],
            isText = v[16] != 0, fillWidth = nullable(v[17]),
            fillHeight = nullable(v[18]), fillColor = nullable(v[19]),
            effectFrames = v[20], tweenOpacityFrom = v[21], tweenOpacityTo = v[22],
            tweenZoomFrom = v[23], tweenZoomTo = v[24], tweenPatternStep = v[25],
            tweenFramesLeft = v[26], tweenFramesTotal = v[27],
        )
    }

    private fun writePlacement(
        out: ByteArrayOutputStream,
        p: WolfGameEngine.PlacementSnapshot,
    ) {
        writeS32(out, p.heroPixelX.toInt())
        writeS32(out, p.heroPixelY.toInt())
        // Sub-pixel remainder in thousandths so half-tile stops survive.
        writeS32(out, ((p.heroPixelX - p.heroPixelX.toInt()) * 1000).toInt())
        writeS32(out, ((p.heroPixelY - p.heroPixelY.toInt()) * 1000).toInt())
        writeS32(out, p.heroOpacity)
        // Bit 3 stays the any-axis lock older readers understand; bits
        // 4/5 carry the per-axis locks.
        writeU32(out, listOf(p.heroSlipThrough, p.heroAboveHero, p.heroFixedDirection,
            p.scrollLocked, p.scrollLockedX, p.scrollLockedY)
            .foldIndexed(0) { i, acc, flag -> if (flag) acc or (1 shl i) else acc }.toLong())
        writeS32(out, p.scrollPixelX)
        writeS32(out, p.scrollPixelY)
        writeU32(out, p.events.size.toLong())
        for (event in p.events) {
            writeS32(out, event.eventId)
            writeS32(out, event.pixelX.toInt())
            writeS32(out, event.pixelY.toInt())
            writeS32(out, ((event.pixelX - event.pixelX.toInt()) * 1000).toInt())
            writeS32(out, ((event.pixelY - event.pixelY.toInt()) * 1000).toInt())
            writeString(out, event.facing)
            writeS32(out, event.opacity)
            writeU32(out, listOf(event.slipThrough, event.aboveHero, event.fixedDirection,
                event.customRouteDone, event.departed, event.idleAnimation,
                !event.moveAnimation, event.squareHitbox, event.halfTileMovement)
                .foldIndexed(0) { i, acc, flag ->
                if (flag) acc or (1 shl i) else acc }.toLong())
            writeS32(out, event.cooldown)
        }
        writeU32(out, p.completedAutoruns.size.toLong())
        p.completedAutoruns.entries.sortedBy { it.key }.forEach { (id, page) ->
            writeS32(out, id)
            writeS32(out, page)
        }
    }

    private fun readPlacement(reader: BoundedReader): WolfGameEngine.PlacementSnapshot {
        val heroX = reader.readS4()
        val heroY = reader.readS4()
        val heroXSub = reader.readS4()
        val heroYSub = reader.readS4()
        val heroOpacity = reader.readS4()
        val flags = reader.readU4().toInt()
        val scrollX = reader.readS4()
        val scrollY = reader.readS4()
        val eventCount = reader.readCount("save event placement").coerceAtMost(100_000)
        val events = List(eventCount) {
            val id = reader.readS4()
            val x = reader.readS4()
            val y = reader.readS4()
            val xSub = reader.readS4()
            val ySub = reader.readS4()
            val facing = reader.readString(true)
            val opacity = reader.readS4()
            val eventFlags = reader.readU4().toInt()
            val cooldown = reader.readS4()
            WolfGameEngine.EventPlacement(
                eventId = id,
                pixelX = x + xSub / 1000.0,
                pixelY = y + ySub / 1000.0,
                facing = facing,
                opacity = opacity,
                slipThrough = eventFlags and 1 != 0,
                aboveHero = eventFlags and 2 != 0,
                fixedDirection = eventFlags and 4 != 0,
                cooldown = cooldown,
                customRouteDone = eventFlags and 8 != 0,
                departed = eventFlags and 16 != 0,
                idleAnimation = eventFlags and 32 != 0,
                moveAnimation = eventFlags and 64 == 0,
                squareHitbox = eventFlags and 128 != 0,
                halfTileMovement = eventFlags and 256 != 0,
            )
        }
        val autorunCount = reader.readCount("save autorun").coerceAtMost(100_000)
        val autoruns = HashMap<Int, Int>()
        repeat(autorunCount) { autoruns[reader.readS4()] = reader.readS4() }
        return WolfGameEngine.PlacementSnapshot(
            heroPixelX = if (heroX < 0 && heroXSub == 0) -1.0 else heroX + heroXSub / 1000.0,
            heroPixelY = if (heroY < 0 && heroYSub == 0) -1.0 else heroY + heroYSub / 1000.0,
            heroOpacity = heroOpacity,
            heroSlipThrough = flags and 1 != 0,
            heroAboveHero = flags and 2 != 0,
            heroFixedDirection = flags and 4 != 0,
            scrollLocked = flags and 8 != 0,
            // Saves written before per-axis locks carry only bit 3.
            scrollLockedX = if (flags and 0x30 != 0) flags and 16 != 0 else flags and 8 != 0,
            scrollLockedY = if (flags and 0x30 != 0) flags and 32 != 0 else flags and 8 != 0,
            scrollPixelX = scrollX,
            scrollPixelY = scrollY,
            events = events,
            completedAutoruns = autoruns,
        )
    }

    private fun writeDatabase(out: ByteArrayOutputStream, db: WolfDatabase.Snapshot) {
        writeU32(out, db.cells.size.toLong())
        for (cell in db.cells) {
            writeS32(out, cell.bank)
            writeS32(out, cell.type)
            writeS32(out, cell.entry)
            writeS32(out, cell.slot)
            writeU32(out, if (cell.text == null) 0 else 1)
            if (cell.text == null) writeS32(out, cell.number) else writeString(out, cell.text)
        }
        writeU32(out, db.shapes.size.toLong())
        for (shape in db.shapes) {
            writeS32(out, shape.bank)
            writeS32(out, shape.type)
            writeS32(out, shape.entryCount)
            writeU32(out, shape.entryNames.size.toLong())
            shape.entryNames.forEach { writeString(out, it) }
        }
        writeU32(out, db.xyArrays.size.toLong())
        for ((index, cells) in db.xyArrays.entries.sortedBy { it.key }) {
            writeS32(out, index)
            writeU32(out, cells.size.toLong())
            for ((x, y, value) in cells) {
                writeS32(out, x)
                writeS32(out, y)
                writeS32(out, value)
            }
        }
    }

    private fun readDatabase(reader: BoundedReader): WolfDatabase.Snapshot {
        val cellCount = reader.readCount("save database cell")
        val cells = List(cellCount) {
            val bank = reader.readS4()
            val type = reader.readS4()
            val entry = reader.readS4()
            val slot = reader.readS4()
            if (reader.readU4() == 0L) {
                WolfDatabase.CellChange(bank, type, entry, slot, reader.readS4(), null)
            } else {
                WolfDatabase.CellChange(bank, type, entry, slot, 0, reader.readString(true))
            }
        }
        val shapeCount = reader.readCount("save database shape").coerceAtMost(100_000)
        val shapes = List(shapeCount) {
            val bank = reader.readS4()
            val type = reader.readS4()
            val entryCount = reader.readS4()
            val nameCount = reader.readCount("save database entry name").coerceAtMost(1_000_000)
            WolfDatabase.TypeShape(
                bank, type, entryCount,
                List(nameCount) { reader.readString(true) },
            )
        }
        val xyCount = reader.readCount("save xy array").coerceAtMost(100_000)
        val xy = HashMap<Int, List<Triple<Int, Int, Int>>>()
        repeat(xyCount) {
            val index = reader.readS4()
            val count = reader.readCount("save xy cell")
            xy[index] = List(count) {
                Triple(reader.readS4(), reader.readS4(), reader.readS4())
            }
        }
        return WolfDatabase.Snapshot(cells, shapes, xy)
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
