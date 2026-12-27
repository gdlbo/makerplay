package io.github.gdlbo.makerplay.wolfformat

/**
 * Boot-map selection shared by the runtime backend and the static scene
 * loader. Mirrors the Rust `initial_map` selection so both engines boot
 * the same map for a deployment.
 *
 * The editor's starting position (system database type 7, row 0:
 * `[map id, x, y]`, the map file named by type 0) is the authoritative
 * start, and in shipped games it points at the title map itself, with
 * the title script teleporting onward. It therefore wins whenever the
 * scored pick has no title evidence of its own, and supplies the hero
 * tile when the boot map is the position map. A scored map with real
 * title evidence (title name, autorun choice menu, title-CE stub) is
 * never overridden by a position pointing at a field map: that position
 * is the new-game start the title script teleports to, and booting it
 * directly would skip the title flow.
 *
 * Scoring exists because alphabetical order picks field maps (`Dungeon`
 * before `TitleMap`): every candidate is scored by what a boot map looks
 * like — a title name, a choice menu, a compact autorun script, few
 * events. Placeholder 0x0 maps never win while a real map exists.
 */
object InitialMap {

    /**
     * One parseable candidate: file [name] under Data/[directory] and
     * its map. Script-driven deployments ship their only map in
     * BasicData instead of MapData.
     */
    data class Candidate(
        val name: String,
        val map: MapFile,
        val directory: String = "MapData",
    ) {
        val path: String get() = "Data/$directory/$name"
    }

    /**
     * Editor starting position: system database type 7 ("Position List"),
     * row 0, resolved to a map file stem through type 0.
     */
    data class StartPosition(val mapId: Int, val mapStem: String, val x: Int, val y: Int)

    /**
     * Boot decision: the map to open and, when it is the position map,
     * the hero's starting tile. Null [hero] keeps the engine default;
     * the title script teleports the hero itself in that flow.
     */
    data class Start(val candidate: Candidate, val hero: Pair<Int, Int>?)

    /**
     * Reads the starting position from a parsed system database. Null
     * when the database has no position list, the row is incomplete, or
     * the coordinates are negative; callers fall back to scoring alone.
     */
    fun startingPosition(db: DataBaseDat): StartPosition? {
        val positions = db.types.getOrNull(7) ?: return null
        val row = positions.entries.firstOrNull() ?: return null
        fun number(field: Int): Int? {
            val pos = positions.propertyPositions.getOrNull(field) ?: return null
            if (pos !in DataBaseDat.INT_START until DataBaseDat.STRING_START) return null
            return row.numbers.getOrNull(pos - DataBaseDat.INT_START)
        }
        val mapId = number(0) ?: return null
        val x = number(1) ?: return null
        val y = number(2) ?: return null
        if (mapId < 0 || x < 0 || y < 0) return null
        // Type 0 names the map file in its first string field; numbered
        // `MapNNN.mps` is the fallback when the entry or name is absent.
        val named = db.types.firstOrNull()?.let { maps ->
            val entry = maps.entries.getOrNull(mapId) ?: return@let null
            val pos = maps.propertyPositions.firstOrNull() ?: return@let null
            if (pos < DataBaseDat.STRING_START) return@let null
            entry.strings.getOrNull(pos - DataBaseDat.STRING_START)
        }?.let { mapStem(it) }
        return StartPosition(mapId, named ?: "Map%03d".format(mapId), x, y)
    }

    private fun mapStem(file: String): String? {
        val base = file.replace('\\', '/').substringAfterLast('/').trim()
        val stem = if (base.endsWith(".mps", ignoreCase = true)) {
            base.dropLast(4).trim()
        } else {
            base
        }
        return stem.ifEmpty { null }
    }

    /** Strong evidence that a map is the title/boot map, not a field map. */
    private fun hasTitleEvidence(name: String, map: MapFile): Boolean {
        val stem = name.substringAfterLast('/')
            .let { if (it.endsWith(".mps", ignoreCase = true)) it.dropLast(4) else it }
        if (stem.equals("000title", ignoreCase = true) ||
            stem.contains("title", ignoreCase = true) || stem.contains("タイトル")
        ) {
            return true
        }
        val autoPages = map.events.flatMap { it.pages }
            .filter { it.triggerCondition == 1 }
        if (autoPages.any { page -> page.commands.any { it.commandType == 102 } }) {
            return true
        }
        // "Call title CE + erase" stub, as in [score].
        return autoPages.isNotEmpty() && autoPages.all { page ->
            page.commands.count { it.commandType != 0 && it.commandType != 103 } <= 3 &&
                page.commands.any { it.commandType == 300 }
        }
    }

    /**
     * Scores one candidate; higher boots first. Null excludes the map.
     * [name] may be a file name (`TitleMap.mps`), a stem (`TitleMap`) or a
     * path (`Data/MapData/TitleMap.mps`).
     */
    fun score(name: String, map: MapFile): Long? {
        if (map.width <= 0 || map.height <= 0) return null
        val stem = name.substringAfterLast('/')
            .let { if (it.endsWith(".mps", ignoreCase = true)) it.dropLast(4) else it }
        if (stem.equals("000title", ignoreCase = true)) return Long.MAX_VALUE / 2

        var score = 0L
        if (stem.contains("title", ignoreCase = true) || stem.contains("タイトル")) {
            score += 2000
        }
        val autoPages = map.events.flatMap { it.pages }
            .filter { it.triggerCondition == 1 }
        val autoCommands = autoPages.maxOfOrNull { it.commands.size } ?: 0
        val hasChoice = map.events.flatMap { it.pages }
            .any { page -> page.commands.any { it.commandType == 102 } }
        if (hasChoice) score += 1000
        val callsCe = autoPages.any { page ->
            page.commands.any { it.commandType == 300 || it.commandType == 210 }
        }
        val stub = autoPages.isNotEmpty() && autoPages.all { page ->
            page.commands.count { it.commandType != 0 && it.commandType != 103 } <= 3 &&
                page.commands.any { it.commandType == 300 }
        }
        val mapNum = mapNumber(stem)
        if (stub) {
            // "Call title CE + erase" stubs boot real games, but a real
            // title map in the same deployment beats the redirect.
            score += if (mapNum == 1) 500 else 100
            return score
        }
        if (autoCommands >= 10) {
            score += 400 + minOf(autoCommands, 200)
        }
        if (callsCe && map.events.size <= 3) {
            score += 300
        }
        if (mapNum != null) {
            if (mapNum in 1..15 && autoCommands >= 10) {
                score += 300 - mapNum
            } else if (mapNum == 0) {
                score += 250
            }
        }
        score -= minOf(map.events.size, 100)
        return score
    }

    /**
     * Reconciles the scored pick with the editor [position] per the
     * class-level rule. The position counts only when its map is a real
     * candidate and the hero tile lies inside it; stale editor data must
     * not boot a missing or placeholder map.
     */
    fun choose(candidates: List<Candidate>, position: StartPosition?): Start? {
        val best = choose(candidates) ?: return null
        if (position != null) {
            val positionCandidate = candidates.firstOrNull { candidate ->
                val stem = candidate.name.substringAfterLast('/')
                    .let { if (it.endsWith(".mps", ignoreCase = true)) it.dropLast(4) else it }
                stem.equals(position.mapStem, ignoreCase = true) &&
                    score(candidate.name, candidate.map) != null &&
                    position.x < candidate.map.width && position.y < candidate.map.height
            }
            if (positionCandidate != null &&
                (positionCandidate.name == best.name || !hasTitleEvidence(best.name, best.map))
            ) {
                return Start(positionCandidate, position.x to position.y)
            }
        }
        return Start(best, null)
    }

    /** Best candidate by [score]; alphabetical name breaks ties. */
    fun choose(candidates: List<Candidate>): Candidate? {
        var best: Candidate? = null
        var bestScore = Long.MIN_VALUE
        for (candidate in candidates.sortedBy { it.name }) {
            val score = score(candidate.name, candidate.map) ?: continue
            if (best == null || score > bestScore) {
                best = candidate
                bestScore = score
            }
        }
        return best
    }

    /**
     * Lists Data/MapData, parses every `.mps` candidate and returns the
     * boot map. Unparseable files are skipped, not fatal, as long as one
     * real map boots.
     */
    fun load(source: GameDataSource): Candidate = loadStart(source).candidate

    /**
     * [load] plus the hero starting tile from the system database
     * position list, when the boot map is the position map.
     */
    fun loadStart(source: GameDataSource): Start {
        var directory = "MapData"
        var names = source.list("Data/MapData")
            .filter { it.endsWith(".mps", ignoreCase = true) }
            .sorted()
            .ifEmpty {
                (0..20).map { "Map%03d.mps".format(it) }
                    .filter { source.has("Data/MapData/$it") }
            }
        if (names.isEmpty()) {
            // Script-driven deployments ship their only map in BasicData.
            directory = "BasicData"
            names = source.list("Data/BasicData")
                .filter { it.endsWith(".mps", ignoreCase = true) }
                .sorted()
        }
        val errors = mutableListOf<String>()
        val candidates = mutableListOf<Candidate>()
        for (name in names) {
            try {
                candidates += Candidate(
                    name,
                    MapFile.parse(source.read("Data/$directory/$name")),
                    directory,
                )
            } catch (e: Exception) {
                errors += "$name: ${e.message?.take(60)}"
            }
        }
        // Deployments are authored on Windows, where SysDataBase.dat and
        // SysDatabase.dat are the same file; try both spellings.
        val position = listOf(
            "Data/BasicData/SysDatabase.dat",
            "Data/BasicData/SysDataBase.dat",
            "Data/BasicData/BasicData/SysDatabase.dat",
            "Data/BasicData/BasicData/SysDataBase.dat",
        ).firstNotNullOfOrNull { path ->
            runCatching { startingPosition(DataBaseDat.parse(source.read(path))) }
                .getOrNull()
        }
        return choose(candidates, position) ?: throw WolfFormatException(
            "No parseable map under Data/MapData (${errors.size} tried)" +
                if (errors.isNotEmpty()) ": ${errors.first()}" else "",
        )
    }

    private fun mapNumber(stem: String): Int? {
        if (!stem.startsWith("Map", ignoreCase = true)) return null
        val digits = stem.substring(3)
        if (digits.isEmpty() || !digits.all { it.isDigit() }) return null
        return digits.toIntOrNull()
    }
}
