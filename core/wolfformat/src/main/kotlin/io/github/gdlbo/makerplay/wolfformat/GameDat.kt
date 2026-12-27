package io.github.gdlbo.makerplay.wolfformat

/**
 * Parser for WOLF RPG `Game.dat` (project settings).
 *
 * Layout per docs/wolf-rpg-runtime.md references (djytw/wolf-rpg-formats,
 * MIT): magic + version byte, a u8 settings block, a string settings block,
 * sizes, a u16 settings block holding the screen dimensions, static randoms,
 * and the version footer.
 */
data class GameDat(
    val v3: Boolean,
    /** Editor revision word from the u16 settings (e.g. 0x0202 / 0x030x). */
    val wolfVersionWord: Int,
    val title: String,
    val serial: String,
    /** Key string used to derive `.wolf` archive encryption keys. */
    val encryptionKey: String,
    /** Main font name (string slot 3); empty keeps the engine default. */
    val mainFont: String = "",
    /** Sub-font names for `\font[1]`..`\font[3]` (string slots 4-6). */
    val subFonts: List<String> = listOf("", "", ""),
    /** File name of the starting hero character chip (string slot 7). */
    val startingHeroGraphic: String,
    val screenWidth: Int,
    val screenHeight: Int,
    /** Tile edge in pixels: 16, 32, 40 or 48. */
    val tileSize: Int,
    /** Target frame rate: 30 or 60. */
    val fps: Int,
    /** Raw hero/allies move speed byte (4 = 1x, up to 8 = 2x, 9 = custom). */
    val heroMoveSpeed: Int,
    /** Event move-speed adjustment byte (u8 settings index 15), same scale. */
    val eventMoveSpeed: Int = 4,
    /** Seven hero/allies stage values (u16 indices 1, 3, .. 13). */
    val heroSpeedStages: List<Int> = DEFAULT_SPEED_STAGES,
    /** Seven event stage values (u16 indices 2, 4, .. 14). */
    val eventSpeedStages: List<Int> = DEFAULT_SPEED_STAGES,
    /** Character directions in the chip image: 4 or 8 (u8 settings index 1). */
    val charaDirections: Int = 4,
    /** Character animation patterns: 3 or 5 (u8 settings index 7). */
    val charaPatterns: Int = 3,
    /** Movement directions: 4 or 8 (u8 settings index 2). */
    val moveDirections: Int = 4,
    /** Hero 1x1 hitbox (u8 settings index 9 == 1). */
    val heroSquareHitbox: Boolean = false,
) {
    /** Exact stored bytes of [encryptionKey], for archive key derivation. */
    var encryptionKeyBytes: ByteArray = ByteArray(0)

    /** Pixels per frame for a hero move-speed stage (0..6, 3 standard). */
    fun heroStagePx(stage: Int): Double = stagePx(heroSpeedStages, heroMoveSpeed, stage)

    /** Pixels per frame for an event move-speed stage (0..6, 3 standard). */
    fun eventStagePx(stage: Int): Double = stagePx(eventSpeedStages, eventMoveSpeed, stage)

    // A stage value is twice the pixels per frame (manual: at tile 16,
    // values 11..15 cross a tile in 3 frames, 16..31 in 2, 32 in 1).
    // The editor stores custom values already scaled by tile size, so a
    // custom table (adjustment 9) is used as written; preset adjustments
    // (4 = 1x .. 8 = 2x) scale the default table by tile and adjustment.
    private fun stagePx(stages: List<Int>, adjustment: Int, stage: Int): Double {
        val index = stage.coerceIn(0, 6)
        val value = if (adjustment == 9) {
            stages.getOrElse(index) { 0 }.takeIf { it > 0 }
                ?: DEFAULT_SPEED_STAGES[index]
        } else {
            DEFAULT_SPEED_STAGES[index] * tileSize / 16.0 * adjustment.coerceIn(4, 8) / 4.0
        }
        return (value.toDouble() / 2.0).coerceAtLeast(0.05)
    }

    companion object {
        /** Editor default stage values for both hero and event tables. */
        val DEFAULT_SPEED_STAGES: List<Int> = listOf(1, 2, 4, 8, 16, 32, 64)

        fun parse(data: ByteArray): GameDat {
            var lastError: WolfFormatException? = null
            for (candidate in ProProtection.candidates(data, ProFileKind.GameDat)) {
                try {
                    return parsePlain(candidate.data)
                } catch (error: WolfFormatException) {
                    lastError = error
                }
            }
            // 1.x deployments without Game.dat keep the same settings
            // head in RPG.dat (see parseRpgDat).
            try {
                return parseRpgDat(data)
            } catch (_: WolfFormatException) {
                // Not an RPG.dat either; report the Game.dat failure.
            }
            throw lastError ?: WolfFormatException("No unprotected candidate")
        }

        /**
         * `RPG.dat` of a 1.x deployment: a zero header instead of the
         * WOLF magic, 13 u8 settings, the string table, then project
         * data the runtime does not need. No u16 block, so the screen
         * is the fixed 20x15 tiles and default speed stages stand.
         */
        private fun parseRpgDat(data: ByteArray): GameDat {
            if (data.size < 14 || (0 until 10).any { data[it] != 0.toByte() }) {
                throw WolfFormatException("Not an RPG.dat file")
            }
            val reader = BoundedReader(data, offset = 10)
            val u8len = reader.readU4().toInt()
            if (u8len !in 13..64) {
                throw WolfFormatException("Unexpected RPG.dat u8 settings length $u8len")
            }
            val settings = reader.readBytes(u8len, "RPG.dat u8 settings")
            fun setting(index: Int): Int =
                if (index < settings.size) settings[index].toInt() and 0xFF else 0
            val tileSize = when (val raw = setting(0)) {
                16, 32, 40, 48 -> raw
                else -> throw WolfFormatException("Unknown tile size $raw")
            }
            val stringCount = reader.readCount("RPG.dat strings")
            if (stringCount > 16) {
                throw WolfFormatException("Unreasonable RPG.dat string count $stringCount")
            }
            val strings = List(stringCount) { reader.readString(false) }
            fun string(index: Int): String = strings.getOrElse(index) { "" }
            return GameDat(
                v3 = false,
                wolfVersionWord = 0,
                title = string(0),
                serial = string(1),
                encryptionKey = string(2),
                mainFont = string(3),
                subFonts = listOf(string(4), string(5), string(6)),
                startingHeroGraphic = string(7),
                screenWidth = tileSize * 20,
                screenHeight = tileSize * 15,
                tileSize = tileSize,
                fps = if (setting(4) == 30) 30 else 60,
                heroMoveSpeed = setting(16).coerceIn(4, 9),
                eventMoveSpeed = setting(15).coerceIn(4, 9),
                charaDirections = if (setting(1) == 8) 8 else 4,
                charaPatterns = if (setting(7) == 5) 5 else 3,
                moveDirections = if (setting(2) == 8) 8 else 4,
                heroSquareHitbox = setting(9) == 1,
            )
        }

        private fun parsePlain(data: ByteArray): GameDat {
            val data = WolfContainer.stripNoticePrefix(data)
            if (data.size > BoundedReader.Limits.DEFAULT.maxFileBytes) {
                throw WolfFormatException("Game.dat exceeds size limit")
            }
            val reader = BoundedReader(data)
            // Game.dat layout: core magic + 0x00,'F','M' then the version byte.
            val core = reader.readBytes(WolfContainer.CORE_MAGIC.size, "WOLF magic")
            if (!core.contentEquals(WolfContainer.CORE_MAGIC)) {
                throw WolfFormatException("Not a WOLF data file")
            }
            val preTag = reader.readBytes(4, "Game.dat tag")
            if (preTag[0] != 0x00.toByte() || preTag[1] != 'F'.code.toByte() ||
                preTag[2] != 'M'.code.toByte()
            ) {
                throw WolfFormatException("Not a Game.dat file")
            }
            val v3 = when (val version = preTag[3].toInt() and 0xFF) {
                WolfContainer.VERSION_V2 -> false
                WolfContainer.VERSION_V3 -> true
                else -> throw WolfFormatException(
                    "Unknown WOLF version header 0x${version.toString(16)}",
                )
            }

            val u8len = reader.readU4().toInt()
            // 1.x editors write 15 settings (no move-speed adjustment
            // bytes at indices 15/16); 2.10 writes 20-21, v3 more.
            if (u8len !in 15..64) {
                throw WolfFormatException("Unexpected Game.dat u8 settings length $u8len")
            }
            val u8Settings = reader.slice(u8len, "Game.dat u8 settings")
            val tileSize = when (val raw = u8Settings.readU1()) {
                16, 32, 40, 48 -> raw
                else -> throw WolfFormatException("Unknown tile size $raw")
            }
            // u8 settings indices (per game_dat.ksy): 4 = fps,
            // 15 = event move speed, 16 = hero/allies move speed.
            val fpsByte = u8SettingsByte(data, u8len, 4)
            val heroMoveSpeedByte = u8SettingsByte(data, u8len, 16).coerceIn(4, 9)
            val eventMoveSpeedByte = u8SettingsByte(data, u8len, 15).coerceIn(4, 9)
            // game_dat.ksy: index 1 = character directions image (4 or 8),
            // index 7 = character animation patterns (3 or 5).
            val charaDirections = if (u8SettingsByte(data, u8len, 1) == 8) 8 else 4
            val charaPatterns = if (u8SettingsByte(data, u8len, 7) == 5) 5 else 3
            val moveDirections = if (u8SettingsByte(data, u8len, 2) == 8) 8 else 4
            val heroSquareHitbox = u8SettingsByte(data, u8len, 9) == 1

            // Editor revisions differ by a few bytes between the u8 settings
            // block and the string table (Pro fields, extra counters), so scan
            // a small window for an offset whose header validates cleanly.
            val (stringsOffset, stringCount) = locateStringTable(reader.position(), data, v3)
            val stringReader = BoundedReader(data, offset = stringsOffset + 4)
            var title = ""
            var serial = ""
            var encryptionKey = ""
            var encryptionKeyBytes = ByteArray(0)
            var mainFont = ""
            val subFonts = mutableListOf("", "", "")
            var startingHeroGraphic = ""
            repeat(stringCount) { index ->
                val (value, rawBytes) = stringReader.readStringWithBytes(v3)
                when (index) {
                    0 -> title = value
                    1 -> serial = value
                    2 -> {
                        encryptionKey = value
                        encryptionKeyBytes = rawBytes
                    }
                    3 -> mainFont = value
                    in 4..6 -> subFonts[index - 4] = value
                    7 -> startingHeroGraphic = value
                }
            }

            val afterStrings = BoundedReader(
                data,
                offset = stringsOffset + 4 + stringReader.position(),
            )
            afterStrings.readU4() // static randoms section size marker ("filesize")
            afterStrings.readU4() // unknown

            // Editor 2.10 writes only 16 u16 settings and stores no screen
            // size at all; the v2 editor fixes the view at 20x15 tiles, so
            // the screen follows the tile size (16 -> 320x240, 32 -> 640x480).
            // 1.x editors write fewer still: 15 entries (the speed stages
            // with no trailing word) down to a single entry, in which case
            // the default speed stages stand.
            val u16Count = afterStrings.readCount("Game.dat u16 settings").also {
                val minCount = if (v3) 19 else 1
                if (it < minCount) {
                    throw WolfFormatException("Game.dat u16 settings too short: $it")
                }
            }
            var width = 0
            var height = 0
            var versionWord = 0
            val heroSpeedStages = DEFAULT_SPEED_STAGES.toMutableList()
            val eventSpeedStages = DEFAULT_SPEED_STAGES.toMutableList()
            for (i in 0 until u16Count) {
                val value = afterStrings.readU2()
                when (i) {
                    1, 3, 5, 7, 9, 11, 13 -> heroSpeedStages[(i - 1) / 2] = value
                    2, 4, 6, 8, 10, 12, 14 -> eventSpeedStages[(i - 2) / 2] = value
                    16 -> width = value
                    17 -> height = value
                    18 -> versionWord = value
                }
            }
            if (u16Count < 19) {
                width = tileSize * 20
                height = tileSize * 15
            } else if (width <= 0 || height <= 0 || width > 16384 || height > 16384) {
                throw WolfFormatException("Unreasonable Game.dat resolution ${width}x$height")
            }

            return GameDat(
                v3 = v3,
                wolfVersionWord = versionWord,
                title = title,
                serial = serial,
                encryptionKey = encryptionKey,
                mainFont = mainFont,
                subFonts = subFonts.toList(),
                startingHeroGraphic = startingHeroGraphic,
                screenWidth = width,
                screenHeight = height,
                tileSize = tileSize,
                fps = if (fpsByte == 60) 60 else 30,
                heroMoveSpeed = heroMoveSpeedByte,
                eventMoveSpeed = eventMoveSpeedByte,
                heroSpeedStages = heroSpeedStages,
                eventSpeedStages = eventSpeedStages,
                charaDirections = charaDirections,
                charaPatterns = charaPatterns,
                moveDirections = moveDirections,
                heroSquareHitbox = heroSquareHitbox,
            ).apply { this.encryptionKeyBytes = encryptionKeyBytes }
        }

        /**
         * Editor revisions place a few differing bytes between the u8 settings
         * block and the string table (Pro fields, extra counters). Scans a
         * small window for an offset whose [count][strings] header validates:
         * count in 9..32 and every contained string decoding cleanly, with a
         * plausible filesize marker following. Returns the absolute offset of
         * the count field and the count.
         */
        private fun locateStringTable(
            searchBase: Int,
            data: ByteArray,
            v3: Boolean,
        ): Pair<Int, Int> {
            val expected = if (v3) 9..32 else 5..20
            for (extra in 0..16) {
                val headerOffset = searchBase + extra
                if (headerOffset + 4 > data.size) break
                val count = BoundedReader(data, offset = headerOffset).readU4().toInt()
                if (count !in expected) continue
                val probe = BoundedReader(data, offset = headerOffset + 4)
                var valid = true
                repeat(count) {
                    if (valid) {
                        valid = runCatching { probe.readString(v3) }.isSuccess
                    }
                }
                if (!valid) continue
                val marker = runCatching {
                    BoundedReader(data, offset = headerOffset + 4 + probe.position()).readU4()
                }.getOrNull()
                if (marker == null || marker.toInt() > data.size) continue
                return headerOffset to count
            }
            throw WolfFormatException("Could not locate Game.dat string table")
        }

        private fun u8SettingsByte(data: ByteArray, u8len: Int, index: Int): Int {
            // Settings past the stored block (1.x writes 15, so the
            // speed adjustment bytes are absent) read as zero; callers
            // clamp or default from there.
            if (index >= u8len) return 0
            // Layout: 9 magic + 1 version + 4 len(u8 block). The block itself follows.
            val base = 9 + 1 + 4
            if (base + index >= data.size) throw WolfFormatException("Game.dat truncated in u8 settings")
            return data[base + index].toInt() and 0xFF
        }
    }
}
