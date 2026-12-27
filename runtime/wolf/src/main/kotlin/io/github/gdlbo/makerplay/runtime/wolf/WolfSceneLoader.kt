package io.github.gdlbo.makerplay.runtime.wolf

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.graphics.Rect
import io.github.gdlbo.makerplay.wolfformat.DataBaseDat
import io.github.gdlbo.makerplay.wolfformat.GameDataSource
import io.github.gdlbo.makerplay.wolfformat.GameDat
import io.github.gdlbo.makerplay.wolfformat.InitialMap
import io.github.gdlbo.makerplay.wolfformat.MapFile
import io.github.gdlbo.makerplay.wolfformat.TileSetData
import io.github.gdlbo.makerplay.wolfformat.WolfFormatException

/**
 * High-fidelity frame compositor for WOLF RPG:
 * - Decodes tilesets and character sheets without downsampling.
 * - Resolves 4-quadrant autotile mini-tile patterns (modes 0..9) with frame animation.
 * - Renders character sprites (CharaChip patterns x direction blocks, 4 rows)
 *   with direction & walk cycle animation.
 * - Renders active map events (NPCs, chests, doors, tile chips, charachips).
 * - Multi-layer rendering pipeline with Y-depth sorting and Star (*) overhead tiles.
 * - Picture overlays (slots 1..1000) with zoom, opacity, anchor points, blend modes.
 * - Dialogue window & choice options presentation.
 */
object WolfSceneLoader {

    data class StaticFrame(val rgba: ByteArray, val width: Int, val height: Int)

    /**
     * Window geometry scripts set through Sys1-4/8/14/26/27, snapshot
     * when a message or choice window opens. Sys1/2 is the message text
     * top-left, Sys3/4 the choice window top-centre; -1 is the engine
     * default and 0 means the game set nothing.
     */
    data class WindowLayout(
        val messageX: Int = 0,
        val messageY: Int = 0,
        val choiceX: Int = 0,
        val choiceY: Int = 0,
        val fontSize: Int = 0,
        // Sys14 defaults on in the engine.
        val choiceWindow: Int = 1,
        val choiceCursorMode: Int = 0,
        val choiceMarginX: Int = 0,
        val choiceMarginY: Int = 0,
        /** Sys9 typewriter speed (chars/second, 0 = instant). */
        val messageSpeed: Int = 0,
        /** Sys10 frames before the first character appears. */
        val messageWait: Int = 0,
    )

    /**
     * Map zoom from effect opcode 290 (`[2, frames, 0, 0, centerX, centerY,
     * zoomPercent]`): the map and entity layers scale around
     * ([centerX], [centerY]) in screen pixels, so a world point `p` lands
     * at `center + (p - center) * zoomPercent / 100` per axis. Pictures and
     * the message overlay are not zoomed.
     */
    data class MapZoom(val centerX: Int, val centerY: Int, val zoomPercent: Int) {
        val isIdentity: Boolean get() = zoomPercent == 100

        companion object {
            val IDENTITY = MapZoom(0, 0, 100)
        }
    }

    /**
     * Interpolating map-zoom state, mirroring the Rust `MapTransform`:
     * configuring from neutral zoom starts at 100% around the new centre,
     * retargeting mid-zoom starts from the current values, and each [tick]
     * steps linearly toward the target over the configured frame count.
     */
    class MapZoomState {
        private var from = intArrayOf(0, 0, 100)
        private var target = intArrayOf(0, 0, 100)
        private var current = intArrayOf(0, 0, 100)
        private var remaining = 0
        private var total = 0

        val isAnimating: Boolean get() = remaining > 0

        /** The zoom to compose with right now. */
        val currentZoom: MapZoom get() = MapZoom(current[0], current[1], current[2])

        fun configure(centerX: Int, centerY: Int, zoomPercent: Int, frames: Int) {
            from = if (current[2] == 100) {
                intArrayOf(centerX, centerY, 100)
            } else {
                current.copyOf()
            }
            target = intArrayOf(centerX, centerY, zoomPercent.coerceAtLeast(1))
            total = frames
            remaining = frames
            if (frames <= 0) current = target.copyOf()
        }

        /** Advances one logical frame; true when the visible zoom changed. */
        fun tick(): Boolean {
            val before = current.copyOf()
            if (remaining > 0) remaining--
            if (remaining <= 0) {
                current = target.copyOf()
            } else {
                for (i in 0..2) {
                    current[i] = (target[i] -
                        remaining.toLong() * (target[i] - from[i]) / total.coerceAtLeast(1)
                        ).toInt()
                }
            }
            return !before.contentEquals(current)
        }

        fun reset() {
            from = intArrayOf(0, 0, 100)
            target = intArrayOf(0, 0, 100)
            current = intArrayOf(0, 0, 100)
            remaining = 0
            total = 0
        }
    }

    /**
     * Columns in a chara sheet for the project's layout settings: patterns
     * (3 or 5) times direction blocks (4 directions = 1 block, 8 directions
     * = 2, the diagonal block right of the cardinal one), rows always 4.
     * The official sample is 8-direction/3-pattern, so its sheets are 6
     * columns wide; slicing them as 3 puts two characters in every cell.
     *
     * A file name ending in `T` (before the extension) adds one stop-frame
     * column per direction block, `TX` adds three, after the walk patterns
     * in each block.
     */
    internal fun charaColumns(directions: Int, patterns: Int, fileName: String = ""): Int {
        val blocks = if (directions == 8) 2 else 1
        return (charaPatterns(patterns) + charaStopColumns(fileName)) * blocks
    }

    private fun charaStopColumns(fileName: String): Int {
        val stem = fileName.substringAfterLast('/').substringBeforeLast('.')
        return when {
            stem.endsWith("TX", ignoreCase = true) -> 3
            stem.endsWith("T", ignoreCase = true) -> 1
            else -> 0
        }
    }

    /**
     * Sheet column for [facing] and a pattern column inside its block.
     * Diagonal facings sit in the second block of an 8-direction sheet,
     * whose rows run down-left, down-right, up-left, up-right.
     */
    internal fun charaColumn(
        facing: WolfGameEngine.Direction,
        patternColumn: Int,
        directions: Int,
        patterns: Int,
        fileName: String = "",
    ): Int {
        val block = if (directions == 8 && facing.isDiagonal) {
            charaPatterns(patterns) + charaStopColumns(fileName)
        } else {
            0
        }
        return block + patternColumn
    }

    /** Normalized animation-pattern count: 5 stays 5, anything else is 3. */
    internal fun charaPatterns(patterns: Int): Int = if (patterns == 5) 5 else 3

    /** Standing pattern column: the middle walk pattern (1 of 3, 2 of 5). */
    internal fun charaStandColumn(patterns: Int): Int = charaPatterns(patterns) / 2

    /**
     * Walk-cycle pattern column for [walkFrames]. Both layouts swing
     * pendulum-style through the standing pattern: 3 patterns cycle
     * stand/left/stand/right, 5 patterns swing out to both extremes.
     */
    internal fun charaWalkColumn(patterns: Int, walkFrames: Long): Int {
        val sequence = if (charaPatterns(patterns) == 5) {
            intArrayOf(2, 1, 0, 1, 2, 3, 4, 3)
        } else {
            intArrayOf(1, 0, 1, 2)
        }
        return sequence[((walkFrames / 6) % sequence.size).toInt()]
    }

    /** One party follower to draw, nearest the leader first. */
    data class FollowerSprite(
        val graphic: String,
        val pixelX: Double,
        val pixelY: Double,
        val facing: WolfGameEngine.Direction,
        val moving: Boolean,
        val walkFrames: Long,
        val opacity: Int = 255,
        val colourOffset: Triple<Int, Int, Int> = Triple(0, 0, 0),
        val patternColumn: Int? = null,
        val idleAnimation: Boolean = false,
        val moveAnimation: Boolean = true,
        val aboveHero: Boolean = false,
        /** Pixels above the ground (jump arc). */
        val heightPx: Int = 0,
        /** System DB type 9 shadow entry; empty file means no shadow. */
        val shadowId: Int = 0,
        /** Resolved shadow sheet file for the Rust scene spec. */
        val shadowFile: String? = null,
    )

    /**
     * Largest frame the composer will allocate.
     *
     * This is a memory ceiling, not a layout rule. It used to be applied as
     * `coerceIn(1, 2048)` on the width and height, which silently cropped any map
     * larger than 51 tiles at 40 px -- every dungeon in this deployment (Map146 is
     * 60x62) rendered as a mostly-black frame with a diagonal band, and the
     * crop looked like a rendering bug rather than a clamp. Dimensions are now
     * validated instead of clamped so an oversized request fails loudly.
     */
    // Measured across this deployment's 305 maps: the largest is Map034 at
    // 104x72 tiles = 4160x2880 px (13516800 px, ~54 MB as ARGB_8888), and 75 maps
    // exceed 2048 px in at least one axis. The ceiling must clear the real maximum
    // or whole-map composition is impossible for a quarter of the game.
    private const val MAX_FRAME_PIXELS = 4608L * 4608
    private const val MAX_FRAME_EDGE = 4608

    /**
     * Display type for お手軽ウィンドウ (easy window), the 9-slice picture form.
     * Read from the low byte of the picture option word.
     */
    private const val DISPLAY_TYPE_EASY_WINDOW = 4

    fun loadStaticFrame(source: GameDataSource, project: GameDat): StaticFrame {
        val map = loadInitialMap(source)
        val tilesets = TileSetData.parse(source.read("Data/BasicData/TileSetData.dat"))
        return composeFrame(source, project, map, tilesets)
    }

    /**
     * Composes the current frame from parsed project data and live engine state.
     */
    fun composeFrame(
        source: GameDataSource,
        project: GameDat,
        map: MapFile,
        tilesets: TileSetData,
        cameraTile: WolfGameEngine.Position? = null,
        heroTile: WolfGameEngine.Position? = null,
        heroFacing: WolfGameEngine.Direction = WolfGameEngine.Direction.DOWN,
        activeEvents: List<Pair<MapFile.MapEvent, MapFile.Page>> = emptyList(),
        /** Live NPC positions/facing/opacity; falls back to [activeEvents] when empty. */
        eventStates: List<WolfGameEngine.EventState> = emptyList(),
        heroMoving: Boolean = false,
        heroWalkFrames: Long = 0L,
        heroOpacity: Int = 255,
        heroColourOffset: Triple<Int, Int, Int> = Triple(0, 0, 0),
        tickCount: Long = 0L,
        pictures: List<WolfPictureState.Picture> = emptyList(),
        messageText: String? = null,
        choiceOptions: List<String> = emptyList(),
        selectedChoice: Int = 0,
        cameraExtraX: Int = 0,
        cameraExtraY: Int = 0,
        lockedCamX: Int? = null,
        lockedCamY: Int? = null,
        /**
         * Receives each picture's drawn bounds (slot, left, top, right, bottom)
         * in virtual screen pixels. The runtime records these so the engine's
         * "picture under the cursor" query can be answered, which is how WOLF's
         * mouse-driven picture menus decide what was clicked.
         */
        onPictureBounds: ((Int, Int, Int, Int, Int) -> Unit)? = null,
        /** Party leader graphic override (270); null keeps the project hero. */
        heroGraphic: String? = null,
        heroPatternColumn: Int? = null,
        heroIdleAnimation: Boolean = false,
        heroMoveAnimation: Boolean = true,
        heroAboveHero: Boolean = false,
        /** Party followers trailing the hero; drawn in the entity Y-sort. */
        followers: List<FollowerSprite> = emptyList(),
        /** Hero pixels above the ground (jump arc). */
        heroHeightPx: Int = 0,
        /** System DB type 9 shadow entry for the hero. */
        heroShadowId: Int = 0,
        /** Typewriter reveal cap for the message; null shows it whole. */
        messageReveal: Int? = null,
        /** Draw the blinking continue caret under a finished message. */
        showContinue: Boolean = false,
        /** Chip Management overrides (240/241/242) for this map. */
        chipState: WolfChipState? = null,
        /** Map zoom (effect 290); applies to map/entity layers only. */
        mapZoom: MapZoom = MapZoom.IDENTITY,
        frozenBase: StaticFrame? = null,
    ): StaticFrame {
        if (frozenBase != null) {
            val bitmap = Bitmap.createBitmap(
                frozenBase.width, frozenBase.height, Bitmap.Config.ARGB_8888,
            )
            try {
                bitmap.setPixels(
                    argbFromRgba(frozenBase.rgba), 0, frozenBase.width,
                    0, 0, frozenBase.width, frozenBase.height,
                )
                val canvas = Canvas(bitmap)
                drawPictures(
                    canvas, bitmap, source, frozenBase.width, frozenBase.height,
                    pictures.filter { it.slot >= 0 }
                        .sortedWith(compareBy({ it.zOrder }, { it.slot })), onPictureBounds,
                    WolfFonts.typefaces(source, project),
                )
                drawMessageOverlay(
                    canvas, frozenBase.width, frozenBase.height,
                    messageText, choiceOptions, selectedChoice, pictures = pictures,
                    graphics = choiceGraphics(source),
                    palette = textPalette(source),
                    revealCount = messageReveal,
                    showContinue = showContinue,
                    typefaces = WolfFonts.typefaces(source, project),
                )
                val pixels = IntArray(frozenBase.width * frozenBase.height)
                bitmap.getPixels(
                    pixels, 0, frozenBase.width, 0, 0,
                    frozenBase.width, frozenBase.height,
                )
                return StaticFrame(
                    rgbaFromArgb(pixels), frozenBase.width, frozenBase.height,
                )
            } finally {
                bitmap.recycle()
            }
        }
        val tileset = tilesets.tilesets.getOrNull(chipState?.chipsetOverride ?: map.tilesetId)
            ?: throw WolfFormatException("Map references unknown tileset ${map.tilesetId}")

        val tileSize = project.tileSize
        val width = (project.screenWidth.takeIf { it > 0 } ?: (map.width * tileSize))
        val height = (project.screenHeight.takeIf { it > 0 } ?: (map.height * tileSize))
        if (width <= 0 || height <= 0) {
            throw WolfFormatException("Map frame has a non-positive size ${width}x$height")
        }
        // Refuse rather than clamp: a silent crop renders a plausible-looking but
        // wrong frame, which is far harder to notice than an error.
        if (width > MAX_FRAME_EDGE || height > MAX_FRAME_EDGE ||
            width.toLong() * height > MAX_FRAME_PIXELS
        ) {
            throw WolfFormatException(
                "Map frame $width x $height exceeds the ${MAX_FRAME_EDGE}px/" +
                    "${MAX_FRAME_PIXELS}px limit",
            )
        }

        val baseTileset = cachedDecode(source, "Data/" + tileset.baseTilesetFile.removePrefix("/"))
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        val paint = Paint(Paint.FILTER_BITMAP_FLAG)
        canvas.drawColor(0xFF000000.toInt())

        // Camera follow logic
        val mapPixelW = map.width * tileSize
        val mapPixelH = map.height * tileSize
        val targetPos = cameraTile ?: heroTile
        val heroPx = targetPos?.let {
            (it.tileX * tileSize) + (it.offsetX * tileSize).toInt()
        } ?: 0
        val heroPy = targetPos?.let {
            (it.tileY * tileSize) + (it.offsetY * tileSize).toInt()
        } ?: 0
        val followX = (heroPx + tileSize / 2 - width / 2)
            .coerceIn(0, (mapPixelW - width).coerceAtLeast(0))
        val followY = (heroPy + tileSize / 2 - height / 2)
            .coerceIn(0, (mapPixelH - height).coerceAtLeast(0))
        val camX = (lockedCamX ?: followX) + cameraExtraX
        val camY = (lockedCamY ?: followY) + cameraExtraY

        // Visible rectangle in unzoomed screen space. Zooming in shrinks
        // it, zooming out grows it past the frame; culling against the
        // plain frame would clip the expanded viewport the zoom reveals.
        val zoomPercent = mapZoom.zoomPercent.coerceAtLeast(1)
        fun viewEdge(center: Int, edge: Int): Int =
            (center + (edge - center).toLong() * 100 / zoomPercent).toInt()
        val viewLeft = if (mapZoom.isIdentity) 0 else viewEdge(mapZoom.centerX, 0) - 2
        val viewTop = if (mapZoom.isIdentity) 0 else viewEdge(mapZoom.centerY, 0) - 2
        val viewRight = if (mapZoom.isIdentity) width else viewEdge(mapZoom.centerX, width) + 2
        val viewBottom = if (mapZoom.isIdentity) height else viewEdge(mapZoom.centerY, height) + 2

        // Autotile cadence: up to WOLF 3.5 the official rate is
        // 3 fps, one frame every 20 ticks at 60 fps; 3.5 maps
        // (revision 0x65+, the LZ4-packed framing) keep the previous
        // 16-tick cadence until their rate is measured.
        val autotilePeriod = if (map.revision >= 0x65) 16L else 20L
        val passabilityList = tileset.tilePassability
        // Palette order: blank cell and autotile slots first (v2: 15 files,
        // v3: 31 files), then the base chips.
        val autotileCells = tileset.autoTileFiles.size + 1
        // 240 chip settings can move a chip above/below the hero (bit 16).
        fun starOf(raw: Int): Boolean? {
            val chipNumber = if (raw >= 100000) raw / 100000 - 1 else raw
            return chipState?.chipSettings?.get(chipNumber)?.let { it and 0x10 != 0 }
        }
        val columns = 8
        val srcTileSize = (baseTileset.width / columns).coerceAtLeast(1)

        // Map zoom (effect 290) scales the ground, entity and overhead
        // passes around its centre; pictures and the message overlay draw
        // after the restore, unzoomed. The area the zoom exposes outside
        // the unzoomed frame is black, as in the Rust compositor.
        if (!mapZoom.isIdentity) {
            canvas.drawColor(0xFF000000.toInt())
            // Nearest sampling under zoom, matching the Rust compositor's
            // inverse-mapped pixels instead of a bilinear blur.
            paint.isFilterBitmap = false
            canvas.save()
            val scale = zoomPercent / 100f
            canvas.scale(
                scale, scale,
                mapZoom.centerX.toFloat(), mapZoom.centerY.toFloat(),
            )
        }

        // Background pictures (negative slots) sit under the map chips
        // and show through transparent tile pixels.
        drawPictures(
            canvas, bitmap, source, width, height,
            pictures.filter { it.slot < 0 }
                .sortedWith(compareBy({ it.zOrder }, { it.slot })), onPictureBounds,
        )

        // ----------------------------------------------------
        // Pass 1: ground layers 0 and 1 (star/triangle chips deferred).
        // Layers >= 2 draw in the overhead pass so roofs cover sprites.
        // ----------------------------------------------------
        for (layerIndex in 0 until minOf(2, map.layers.size)) {
            val layer = map.layers[layerIndex]
            for (i in layer.indices) {
                val raw = chipState?.chipAt(layerIndex, i % map.width, i / map.width, layer[i])
                    ?: layer[i]
                // Chip 0 is a real ground tile; only upper layers use it as empty.
                if (raw < 0 || (raw == 0 && layerIndex > 0)) continue
                val tileMapX = (i % map.width) * tileSize - camX
                val tileMapY = (i / map.width) * tileSize - camY
                if (tileMapX + tileSize < viewLeft || tileMapY + tileSize < viewTop ||
                    tileMapX >= viewRight || tileMapY >= viewBottom
                ) {
                    continue
                }

                if (layerIndex > 0) {
                    val pass = if (raw < 100000) {
                        passabilityList.getOrNull(autotileCells + raw)
                    } else {
                        passabilityList.getOrNull(raw / 100000 - 1)
                    }
                    if ((starOf(raw) ?: pass?.star) == true || pass?.triangle == true) continue
                }

                if (raw >= 100000) {
                    drawAutotileCell(
                        canvas = canvas,
                        source = source,
                        tileset = tileset,
                        baseTileset = baseTileset,
                        raw = raw,
                        dstX = tileMapX,
                        dstY = tileMapY,
                        tileSize = tileSize,
                        tickCount = tickCount,
                        autotilePeriod = autotilePeriod,
                        paint = paint,
                    )
                } else {
                    val chipX = (raw % columns) * srcTileSize
                    val chipY = (raw / columns) * srcTileSize
                    if (chipX + srcTileSize <= baseTileset.width && chipY + srcTileSize <= baseTileset.height) {
                        canvas.drawBitmap(
                            baseTileset,
                            Rect(chipX, chipY, chipX + srcTileSize, chipY + srcTileSize),
                            Rect(tileMapX, tileMapY, tileMapX + tileSize, tileMapY + tileSize),
                            paint,
                        )
                    }
                }
            }
        }

        // ----------------------------------------------------
        // Pass 2: Y-Sorted Entities (Map Events & Hero Sprite)
        // ----------------------------------------------------
        data class EntityDraw(
            val ySort: Double,
            val shadow: (() -> Unit)? = null,
            val draw: () -> Unit,
        )
        val entities = mutableListOf<EntityDraw>()

        // 2a. Map Events (live runtime positions when provided)
        val states = if (eventStates.isNotEmpty()) eventStates else activeEvents.map { (event, page) ->
            WolfGameEngine.EventState(
                event = event, page = page,
                pixelX = event.x.toDouble() * tileSize,
                pixelY = event.y.toDouble() * tileSize,
                // The page byte is the initial facing in numpad notation.
                facing = (WolfGameEngine.Direction.fromNumpad(page.graphicRow)
                    ?: WolfGameEngine.Direction.DOWN)
                    .resolveStepFacing(
                        WolfGameEngine.Direction.DOWN,
                        project.charaDirections == 8,
                    ),
                opacity = page.graphicOpacity,
                moving = false, walkFrames = 0L,
            )
        }
        for (state in states) {
            val page = state.page
            val evX = state.pixelX.toInt() - camX
            val evY = state.pixelY.toInt() - camY
            if (evX + tileSize * 2 < viewLeft || evY + tileSize * 2 < viewTop ||
                evX - tileSize >= viewRight || evY - tileSize >= viewBottom
            ) {
                continue
            }
            val ySort = state.pixelY + tileSize +
                if (state.aboveHero) 1_000_000.0 else 0.0
            val graphicFile = state.graphicFile ?: page.graphicFile
            if (graphicFile.isNotBlank()) {
                val rel = graphicFile.removePrefix("/")
                val direct = "Data/$rel"
                val chipPath = if (source.has(direct)) direct else "Data/CharaChip/$rel"
                val row = state.facing.sheetRow
                val col = when {
                    state.moving && state.moveAnimation ->
                        charaWalkColumn(project.charaPatterns, state.walkFrames)
                    !state.moving && state.idleAnimation ->
                        charaWalkColumn(project.charaPatterns, state.walkFrames)
                    else -> state.patternColumn ?: page.graphicCol
                }
                val fullCol = charaColumn(
                    state.facing, col, project.charaDirections,
                    project.charaPatterns, chipPath,
                )
                entities.add(EntityDraw(ySort, shadow = {
                    drawShadowChip(
                        source, canvas, page.shadowGraphicId, chipPath,
                        evX, evY + tileSize, tileSize, row, fullCol,
                        state.opacity, project, mapZoom.isIdentity,
                    )
                }) {
                    drawCharaChip(
                        source = source,
                        path = chipPath,
                        canvas = canvas,
                        anchorX = evX,
                        anchorY = evY + tileSize - state.heightPx,
                        tileSize = tileSize,
                        row = row,
                        col = fullCol,
                        opacity = state.opacity,
                        colourOffset = state.colourOffset,
                        displayType = 0,
                        charaDirections = project.charaDirections,
                        charaPatterns = project.charaPatterns,
                        filterBitmap = mapZoom.isIdentity,
                    )
                })
            } else if (state.graphicFile == null && page.graphicChipId >= 100000) {
                entities.add(EntityDraw(ySort) {
                    val prevAlpha = paint.alpha
                    paint.alpha = state.opacity.coerceIn(0, 255)
                    drawAutotileCell(
                        canvas = canvas, source = source, tileset = tileset,
                        baseTileset = baseTileset, raw = page.graphicChipId,
                        dstX = evX, dstY = evY, tileSize = tileSize,
                        tickCount = tickCount, autotilePeriod = autotilePeriod, paint = paint,
                    )
                    paint.alpha = prevAlpha
                })
            } else if (state.graphicFile == null && page.graphicChipId > 0) {
                val raw = page.graphicChipId
                val chipX = (raw % columns) * srcTileSize
                val chipY = (raw / columns) * srcTileSize
                entities.add(EntityDraw(ySort) {
                    if (chipX + srcTileSize <= baseTileset.width &&
                        chipY + srcTileSize <= baseTileset.height
                    ) {
                        val prevAlpha = paint.alpha
                        paint.alpha = state.opacity.coerceIn(0, 255)
                        canvas.drawBitmap(
                            baseTileset,
                            Rect(chipX, chipY, chipX + srcTileSize, chipY + srcTileSize),
                            Rect(evX, evY, evX + tileSize, evY + tileSize),
                            paint,
                        )
                        paint.alpha = prevAlpha
                    }
                })
            }
        }

        // 2b. Party followers. Added farthest-first so the stable Y-sort
        // keeps nearer followers (and the hero, added after) in front when
        // the party stacks on one tile.
        if (heroTile != null) {
            for (follower in followers.asReversed()) {
                if (follower.graphic.isBlank()) continue
                val fx = follower.pixelX.toInt() - camX
                val fy = follower.pixelY.toInt() - camY
                if (fx + tileSize * 2 < viewLeft || fy + tileSize * 2 < viewTop ||
                    fx - tileSize >= viewRight || fy - tileSize >= viewBottom
                ) {
                    continue
                }
                val rel = follower.graphic.removePrefix("/")
                val direct = "Data/$rel"
                val chipPath = if (source.has(direct)) direct else "Data/CharaChip/$rel"
                val row = follower.facing.sheetRow
                val col = when {
                    follower.moving && follower.moveAnimation ->
                        charaWalkColumn(project.charaPatterns, follower.walkFrames)
                    !follower.moving && follower.idleAnimation ->
                        charaWalkColumn(project.charaPatterns, follower.walkFrames)
                    else -> follower.patternColumn ?: charaStandColumn(project.charaPatterns)
                }
                val fullCol = charaColumn(
                    follower.facing, col, project.charaDirections,
                    project.charaPatterns, chipPath,
                )
                entities.add(EntityDraw(
                    follower.pixelY + tileSize +
                        if (follower.aboveHero) 1_000_000.0 else 0.0,
                    shadow = {
                        drawShadowChip(
                            source, canvas, follower.shadowId, chipPath,
                            fx, fy + tileSize, tileSize, row, fullCol,
                            follower.opacity, project, mapZoom.isIdentity,
                        )
                    },
                ) {
                    drawCharaChip(
                        source = source,
                        path = chipPath,
                        canvas = canvas,
                        anchorX = fx,
                        anchorY = fy + tileSize - follower.heightPx,
                        tileSize = tileSize,
                        row = row,
                        col = fullCol,
                        opacity = follower.opacity,
                        colourOffset = follower.colourOffset,
                        displayType = 0,
                        charaDirections = project.charaDirections,
                        charaPatterns = project.charaPatterns,
                        filterBitmap = mapZoom.isIdentity,
                    )
                })
            }
        }

        // 2c. Hero Character Sprite
        if (heroTile != null && heroGraphic?.isBlank() != true) {
            val heroFile = heroGraphic?.takeIf { it.isNotBlank() } ?: startingHeroGraphic(project)
            val px = heroPx - camX
            val py = heroPy - camY
            val dirRow = heroFacing.sheetRow
            val walkCycle = when {
                heroMoving && heroMoveAnimation ->
                    charaWalkColumn(project.charaPatterns, heroWalkFrames)
                !heroMoving && heroIdleAnimation ->
                    charaWalkColumn(project.charaPatterns, heroWalkFrames)
                else -> heroPatternColumn ?: charaStandColumn(project.charaPatterns)
            }

            val heroFullCol = charaColumn(
                heroFacing, walkCycle, project.charaDirections,
                project.charaPatterns, heroFile ?: "",
            )
            entities.add(EntityDraw(
                heroPy.toDouble() + tileSize +
                    if (heroAboveHero) 1_000_000.0 else 0.0,
                shadow = if (heroFile != null) {
                    {
                        drawShadowChip(
                            source, canvas, heroShadowId,
                            "Data/" + heroFile.removePrefix("/"),
                            px, py + tileSize, tileSize, dirRow, heroFullCol,
                            heroOpacity, project, mapZoom.isIdentity,
                        )
                    }
                } else {
                    null
                },
            ) {
                val drewChip = heroFile != null && runCatching {
                    drawCharaChip(
                        source = source,
                        // `startingHeroGraphic` is already Data-relative and carries
                        // its own folder ("CharaChipA/a_02.png"). Prefixing
                        // "CharaChip/" produced Data/CharaChip/CharaChipA/a_02.png,
                        // which does not exist -- so the hero never drew and the
                        // renderer fell back to its missing-sprite marker.
                        path = "Data/" + heroFile.removePrefix("/"),
                        canvas = canvas,
                        anchorX = px,
                        anchorY = py + tileSize - heroHeightPx,
                        tileSize = tileSize,
                        row = dirRow,
                        col = heroFullCol,
                        opacity = heroOpacity,
                        colourOffset = heroColourOffset,
                        displayType = 0,
                        charaDirections = project.charaDirections,
                        charaPatterns = project.charaPatterns,
                        filterBitmap = mapZoom.isIdentity,
                    )
                    true
                }.getOrDefault(false)

                if (!drewChip) {
                    val marker = Paint().apply {
                        style = Paint.Style.STROKE
                        strokeWidth = 3f
                        color = 0xFFFFFF00.toInt()
                    }
                    canvas.drawRect(
                        px.toFloat() + 2f,
                        py.toFloat() + 2f,
                        (px + tileSize).toFloat() - 2f,
                        (py + tileSize).toFloat() - 2f,
                        marker,
                    )
                }
            })
        }

        // Sort entities by Y so lower sprites draw in front of higher sprites.
        // Shadows stay on the ground under every character, even one
        // raised by a jump.
        entities.sortBy { it.ySort }
        for (entity in entities) {
            entity.shadow?.invoke()
        }
        for (entity in entities) {
            entity.draw()
        }

        // ----------------------------------------------------
        // Pass 3: overhead tiles. Layer 1 contributes star/triangle chips;
        // layers >= 2 draw whole, above sprites. Every layer is drawn once.
        // ----------------------------------------------------
        for (layerIndex in 1 until map.layers.size) {
            val layer = map.layers[layerIndex]
            val wholeLayer = layerIndex >= 2
            for (i in layer.indices) {
                val raw = chipState?.chipAt(layerIndex, i % map.width, i / map.width, layer[i])
                    ?: layer[i]
                if (raw == 0) continue
                if (!wholeLayer) {
                    val pass = if (raw < 100000) {
                        passabilityList.getOrNull(autotileCells + raw)
                    } else {
                        passabilityList.getOrNull(raw / 100000 - 1)
                    }
                    if ((starOf(raw) ?: pass?.star) != true && pass?.triangle != true) continue
                }

                val tileMapX = (i % map.width) * tileSize - camX
                val tileMapY = (i / map.width) * tileSize - camY
                if (tileMapX + tileSize < viewLeft || tileMapY + tileSize < viewTop ||
                    tileMapX >= viewRight || tileMapY >= viewBottom
                ) {
                    continue
                }

                if (raw >= 100000) {
                    drawAutotileCell(
                        canvas = canvas,
                        source = source,
                        tileset = tileset,
                        baseTileset = baseTileset,
                        raw = raw,
                        dstX = tileMapX,
                        dstY = tileMapY,
                        tileSize = tileSize,
                        tickCount = tickCount,
                        autotilePeriod = autotilePeriod,
                        paint = paint,
                    )
                } else {
                    val chipX = (raw % columns) * srcTileSize
                    val chipY = (raw / columns) * srcTileSize
                    if (chipX + srcTileSize <= baseTileset.width && chipY + srcTileSize <= baseTileset.height) {
                        canvas.drawBitmap(
                            baseTileset,
                            Rect(chipX, chipY, chipX + srcTileSize, chipY + srcTileSize),
                            Rect(tileMapX, tileMapY, tileMapX + tileSize, tileMapY + tileSize),
                            paint,
                        )
                    }
                }
            }
        }

        // End of the zoomed map/entity layers: pictures and the message
        // overlay below draw in plain screen space.
        if (!mapZoom.isIdentity) {
            canvas.restore()
            paint.isFilterBitmap = true
        }

        drawPictures(
            canvas, bitmap, source, width, height,
            pictures.filter { it.slot >= 0 }
                .sortedWith(compareBy({ it.zOrder }, { it.slot })), onPictureBounds,
            WolfFonts.typefaces(source, project),
        )

        drawMessageOverlay(
            canvas, width, height, messageText, choiceOptions, selectedChoice,
            pictures = pictures,
            graphics = choiceGraphics(source),
            palette = textPalette(source),
            revealCount = messageReveal,
            showContinue = showContinue,
            typefaces = WolfFonts.typefaces(source, project),
        )

        val pixels = IntArray(width * height)
        bitmap.getPixels(pixels, 0, width, 0, 0, width, height)
        bitmap.recycle()
        return StaticFrame(rgbaFromArgb(pixels), width, height)
    }

    private fun drawPictures(
        canvas: Canvas,
        bitmap: Bitmap,
        source: GameDataSource,
        width: Int,
        height: Int,
        pictures: List<WolfPictureState.Picture>,
        onPictureBounds: ((Int, Int, Int, Int, Int) -> Unit)?,
        typefaces: List<android.graphics.Typeface?> = emptyList(),
    ) {
        val paint = Paint(Paint.FILTER_BITMAP_FLAG)
        // ----------------------------------------------------
        // Pass 4: Picture Overlays (Slots 1..1000)
        // ----------------------------------------------------
        val pictureState = WolfPictureState()
        // Map capture is the scene before foreground pictures; full
        // capture reuses the last presented frame when the caller has
        // one, else the same pre-picture scene.
        val mapCapture = if (pictures.any { WolfPictureState.isScreenshot(it.fileName) }) {
            runCatching { bitmap.copy(Bitmap.Config.ARGB_8888, false) }.getOrNull()
        } else {
            null
        }
        var picturesDrawn = 0
        var picturesSkipped = 0
        // Ascending (zOrder, slot) inside the band: type 28 reorders
        // pictures without crossing the negative/nonnegative split.
        for (picture in pictures.sortedWith(compareBy({ it.zOrder }, { it.slot }))) {
            if (picture.isText) {
                drawTextPicture(canvas, source, picture, width, height, mapCapture, typefaces)
                picturesDrawn++
                continue
            }
            val path = synchronized(picturePathCache) {
                if (picturePathCache.containsKey(picture.fileName)) {
                    picturePathCache[picture.fileName]
                } else {
                    pictureState.resolvePath(source, picture.fileName).also {
                        picturePathCache[picture.fileName] = it
                    }
                }
            }
            val decoded = path?.let { runCatching { cachedDecode(source, it) }.getOrNull() }
            if (decoded == null) {
                picturesSkipped++
                continue
            }
            val cutLeft = if (picture.cutLeft >= 0) {
                picture.cutLeft.coerceIn(0, decoded.width)
            } else {
                0
            }
            val cutTop = if (picture.cutTop >= 0) {
                picture.cutTop.coerceIn(0, decoded.height)
            } else {
                0
            }
            val cutRight = if (picture.cutRight > cutLeft) {
                picture.cutRight.coerceIn(cutLeft, decoded.width)
            } else {
                decoded.width
            }
            val cutBottom = if (picture.cutBottom > cutTop) {
                picture.cutBottom.coerceIn(cutTop, decoded.height)
            } else {
                decoded.height
            }
            // Conversion filters (290 types 21-24 and 26) apply to the cut
            // sheet before cell division, as in the Rust compositor.
            val sheet = if (picture.filters.isEmpty()) {
                decoded
            } else {
                filteredSheet(
                    path, decoded, cutLeft, cutTop, cutRight, cutBottom,
                    picture.filters,
                )
            }
            val sheetOriginX = if (sheet === decoded) cutLeft else 0
            val sheetOriginY = if (sheet === decoded) cutTop else 0
            val cols = picture.divisionWidth.coerceAtLeast(1)
            val rows = picture.divisionHeight.coerceAtLeast(1)
            val cellW = ((cutRight - cutLeft) / cols).coerceAtLeast(1)
            val cellH = ((cutBottom - cutTop) / rows).coerceAtLeast(1)
            val cells = cols * rows
            val pattern = picture.pattern.coerceIn(0, cells - 1)
            val srcX = sheetOriginX + (pattern % cols) * cellW
            val srcY = sheetOriginY + (pattern / cols) * cellH
            // Zoom and rotation. The manual's rule that separate X/Y zoom is
            // ignored once the picture is rotated is applied by effectiveZoom().
            val transform = PictureTransform.fromCommand(
                zoomPercent = picture.drawZoomX,
                angleTenths = picture.effectiveAngleTenths,
                zoomYPercent = picture.drawZoomY,
            )
            val (zoomX, zoomY) = transform.effectiveZoom()
            val dstW = (cellW * zoomX) / 100
            val dstH = (cellH * zoomY) / 100
            // Anchor decides which part of the picture sits on (x, y). The old
            // when-block here only handled five cases and mapped two of them
            // wrongly; PictureAnchor covers all seven documented modes and is
            // tested against the deployment's own recorded rectangles.
            val (originX, originY) = PicturePlacement.topLeft(
                x = picture.drawX,
                y = picture.drawY,
                width = dstW,
                height = dstH,
                anchor = PictureAnchor.fromCode(picture.anchor),
            )
            val prevAlpha = paint.alpha
            paint.alpha = picture.effectiveOpacity.coerceIn(0, 255)

            // お手軽ウィンドウ (easy window): a 9-slice, where the corners keep
            // their scale and the edges/centre stretch to the target box. The
            // manual describes it as a three-part split; rendering it as a plain
            // stretch would distort the frame's corners.
            if (picture.displayType == DISPLAY_TYPE_EASY_WINDOW &&
                picture.fillWidth != null && picture.fillHeight != null
            ) {
                // The anchor applies to the window box (scaled by zoom),
                // not to the sheet cell it is sliced from.
                val boxW = (picture.fillWidth * zoomX / 100).coerceAtLeast(1)
                val boxH = (picture.fillHeight * zoomY / 100).coerceAtLeast(1)
                val (boxX, boxY) = PicturePlacement.topLeft(
                    x = picture.drawX,
                    y = picture.drawY,
                    width = boxW,
                    height = boxH,
                    anchor = PictureAnchor.fromCode(picture.anchor),
                )
                val slices = PictureGeometry.nineSlice(
                    srcW = cellW,
                    srcH = cellH,
                    dstX = boxX,
                    dstY = boxY,
                    dstW = boxW,
                    dstH = boxH,
                )
                for (slice in slices) {
                    if (slice.dstRight <= slice.dstLeft || slice.dstBottom <= slice.dstTop) continue
                    canvas.drawBitmap(
                        sheet,
                        Rect(
                            srcX + slice.srcLeft, srcY + slice.srcTop,
                            srcX + slice.srcRight, srcY + slice.srcBottom,
                        ),
                        Rect(slice.dstLeft, slice.dstTop, slice.dstRight, slice.dstBottom),
                        paint,
                    )
                }
                paint.alpha = prevAlpha
                pictureState.recordDrawnBounds(
                    picture.slot, boxX, boxY, boxX + boxW, boxY + boxH,
                )
                onPictureBounds?.invoke(picture.slot, boxX, boxY, boxX + boxW, boxY + boxH)
                picturesDrawn++
                continue
            }
            // Blend mode from the option word. The old code had no picture blend
            // at all, so additive/subtractive/multiply overlays all drew as plain
            // replacements.
            val prevXfermode = paint.xfermode
            val prevColorFilter = paint.colorFilter
            // Per-picture colour correction. The parameters are percent with 100
            // neutral, and the engine converts each with `(v - 100) * 2.55` before
            // adding it to the channel (sub_990570), so the offset must be the
            // converted delta, not the raw parameter.
            val tintR = PictureBlend.engineColourChannel(
                picture.effectiveColourR + picture.effectColourR,
            )
            val tintG = PictureBlend.engineColourChannel(
                picture.effectiveColourG + picture.effectColourG,
            )
            val tintB = PictureBlend.engineColourChannel(
                picture.effectiveColourB + picture.effectColourB,
            )
            if (tintR != 0 || tintG != 0 || tintB != 0) {
                val matrix = android.graphics.ColorMatrix().apply {
                    set(floatArrayOf(
                        1f, 0f, 0f, 0f, tintR.toFloat(),
                        0f, 1f, 0f, 0f, tintG.toFloat(),
                        0f, 0f, 1f, 0f, tintB.toFloat(),
                        0f, 0f, 0f, 1f, 0f,
                    ))
                }
                paint.colorFilter = android.graphics.ColorMatrixColorFilter(matrix)
            }
            when (PictureBlend.resolveMode(picture.blendMode, PictureBlend.NORMAL)) {
                PictureBlend.ADD -> paint.xfermode = PorterDuffXfermode(PorterDuff.Mode.ADD)
                PictureBlend.MULTIPLY -> paint.xfermode = PorterDuffXfermode(PorterDuff.Mode.MULTIPLY)
                PictureBlend.SUBTRACT -> paint.xfermode = PorterDuffXfermode(PorterDuff.Mode.SRC_OUT)
                else -> paint.xfermode = null
            }
            if (transform.isRotated) {
                // Rotate about the anchor: save, move the origin to the anchor
                // point, rotate, then draw the source rect centred on that point.
                val anchor = PictureAnchor.fromCode(picture.anchor)
                val ax = (dstW * anchor.xFactor).toFloat()
                val ay = (dstH * anchor.yFactor).toFloat()
                canvas.save()
                canvas.rotate(transform.angleDegrees.toFloat(), originX + ax, originY + ay)
                canvas.drawBitmap(
                    sheet,
                    Rect(srcX, srcY, srcX + cellW, srcY + cellH),
                    Rect(originX, originY, originX + dstW, originY + dstH),
                    paint,
                )
                canvas.restore()
            } else {
                canvas.drawBitmap(
                    sheet,
                    Rect(srcX, srcY, srcX + cellW, srcY + cellH),
                    Rect(originX, originY, originX + dstW, originY + dstH),
                    paint,
                )
            }
            paint.alpha = prevAlpha
            paint.xfermode = prevXfermode
            paint.colorFilter = prevColorFilter
            // Remember where this slot landed so the interpreter can answer the
            // engine's "picture under the cursor" query.
            pictureState.recordDrawnBounds(
                picture.slot,
                originX,
                originY,
                originX + dstW,
                originY + dstH,
            )
            onPictureBounds?.invoke(
                picture.slot,
                originX,
                originY,
                originX + dstW,
                originY + dstH,
            )
            picturesDrawn++
        }
        if (picturesSkipped > 0 && picturesDrawn == 0) {
            android.util.Log.w(
                "WolfScene",
                "pics drawn=0 skipped=$picturesSkipped of ${pictures.size}",
            )
        }

    }

    /** Choice window/cursor images from system database type 10. */
    data class ChoiceGraphics(val window: Bitmap?, val cursor: Bitmap?)

    /** System-database presentation data, parsed once per data source. */
    private class SysDbPresentation(
        val choiceGraphics: ChoiceGraphics,
        /** `\c[n]` colours from type 12, RGB triples per entry. */
        val textPalette: List<IntArray>,
        /** Shadow sheet file per type 9 entry; empty means no shadow. */
        val shadowFiles: List<String>,
    )

    @Volatile
    private var sysDbCache: Pair<GameDataSource, SysDbPresentation>? = null

    private fun sysDbPresentation(source: GameDataSource): SysDbPresentation {
        sysDbCache?.let { (cachedSource, presentation) ->
            if (cachedSource === source) return presentation
        }
        val presentation = runCatching {
            val db = DataBaseDat.parse(source.read("Data/BasicData/SysDatabase.dat"))
            fun poolIndex(type: Int, field: Int): Int {
                val pos = db.types.getOrNull(type)?.propertyPositions
                    ?.getOrNull(field) ?: return -1
                return when {
                    pos >= DataBaseDat.STRING_START -> pos - DataBaseDat.STRING_START
                    pos >= DataBaseDat.INT_START -> pos - DataBaseDat.INT_START
                    else -> -1
                }
            }
            fun readString(type: Int, entry: Int, field: Int): String =
                db.types.getOrNull(type)?.entries?.getOrNull(entry)
                    ?.strings?.getOrNull(poolIndex(type, field)).orEmpty()
            fun readNumber(type: Int, entry: Int, field: Int): Int =
                db.types.getOrNull(type)?.entries?.getOrNull(entry)
                    ?.numbers?.getOrNull(poolIndex(type, field)) ?: 0
            fun entryImage(entry: Int): Bitmap? {
                val name = readString(10, entry, 0).trim().replace('\\', '/')
                    .removePrefix("/")
                    .removePrefix("Data/")
                if (name.isEmpty()) return null
                return runCatching { cachedDecode(source, "Data/$name") }.getOrNull()
            }
            val paletteType = db.types.getOrNull(12)
            val palette: List<IntArray> = if (paletteType == null) {
                emptyList()
            } else {
                paletteType.entries.indices.map { entry ->
                    intArrayOf(
                        readNumber(12, entry, 0).coerceIn(0, 255),
                        readNumber(12, entry, 1).coerceIn(0, 255),
                        readNumber(12, entry, 2).coerceIn(0, 255),
                    )
                }
            }
            val shadowType = db.types.getOrNull(9)
            val shadowFiles: List<String> = if (shadowType == null) {
                emptyList()
            } else {
                shadowType.entries.indices.map { entry ->
                    readString(9, entry, 0).trim().replace('\\', '/')
                }
            }
            SysDbPresentation(
                ChoiceGraphics(entryImage(1), entryImage(2)),
                palette,
                shadowFiles,
            )
        }.getOrElse {
            SysDbPresentation(ChoiceGraphics(null, null), emptyList(), emptyList())
        }
        sysDbCache = source to presentation
        return presentation
    }

    /**
     * Loads the choice window (entry 1) and cursor (entry 2) images.
     * An empty name means no window frame; the cursor still draws.
     */
    fun choiceGraphics(source: GameDataSource): ChoiceGraphics =
        sysDbPresentation(source).choiceGraphics

    /** `\c[n]` colours from System DB type 12; empty when unknown. */
    fun textPalette(source: GameDataSource): List<IntArray> =
        sysDbPresentation(source).textPalette

    /** Shadow sheet file for a System DB type 9 entry, or null. */
    fun shadowFile(source: GameDataSource, id: Int): String? {
        if (id < 0) return null
        val file = sysDbPresentation(source).shadowFiles.getOrNull(id)
            ?.trim().orEmpty()
        return file.takeIf { it.isNotEmpty() }
    }

    /**
     * Draws a character shadow chip on the ground at ([anchorX],
     * [anchorY]): the shadow sheet slices like the chara sheet, scaled
     * so its cell width matches the chara cell's on-screen width.
     */
    private fun drawShadowChip(
        source: GameDataSource,
        canvas: Canvas,
        shadowId: Int,
        charaPath: String,
        anchorX: Int,
        anchorY: Int,
        tileSize: Int,
        row: Int,
        col: Int,
        opacity: Int,
        project: GameDat,
        filterBitmap: Boolean,
    ) {
        if (opacity <= 0) return
        val file = shadowFile(source, shadowId) ?: return
        val rel = file.removePrefix("/").removePrefix("Data/")
        val shadowPath = if (source.has("Data/$rel")) {
            "Data/$rel"
        } else {
            "Data/CharaChip/$rel"
        }
        val shadow = runCatching { cachedDecode(source, shadowPath) }.getOrNull()
            ?: return
        val chara = runCatching { cachedDecode(source, charaPath) }.getOrNull()
            ?: return
        val cols = charaColumns(project.charaDirections, project.charaPatterns)
            .coerceAtLeast(1)
        val cellW = (shadow.width / cols).coerceAtLeast(1)
        val cellH = (shadow.height / 4).coerceAtLeast(1)
        val charaCellW = (chara.width / cols).coerceAtLeast(1)
        val dstW = ((cellW * tileSize.coerceAtLeast(1)) / charaCellW).coerceAtLeast(1)
        val dstH = ((cellH * dstW) / cellW).coerceAtLeast(1)
        val dstX = anchorX + (tileSize - dstW) / 2
        val dstY = anchorY - dstH
        val srcX = col.coerceIn(0, cols - 1) * cellW
        val srcY = row.coerceIn(0, 3) * cellH
        val paint = Paint(if (filterBitmap) Paint.FILTER_BITMAP_FLAG else 0).apply {
            alpha = opacity.coerceIn(0, 255)
        }
        canvas.drawBitmap(
            shadow,
            Rect(srcX, srcY, srcX + cellW, srcY + cellH),
            Rect(dstX, dstY, dstX + dstW, dstY + dstH),
            paint,
        )
    }

    /** Draws a 9-slice window/cursor image into the given rect. */
    private fun drawWindowImage(
        canvas: Canvas,
        sheet: Bitmap,
        left: Float,
        top: Float,
        boxW: Float,
        boxH: Float,
        additive: Boolean = false,
    ) {
        val slices = PictureGeometry.nineSlice(
            srcW = sheet.width,
            srcH = sheet.height,
            dstX = left.toInt(),
            dstY = top.toInt(),
            dstW = boxW.toInt().coerceAtLeast(1),
            dstH = boxH.toInt().coerceAtLeast(1),
        )
        val paint = Paint().apply {
            if (additive) xfermode = PorterDuffXfermode(PorterDuff.Mode.ADD)
        }
        for (slice in slices) {
            if (slice.dstRight <= slice.dstLeft || slice.dstBottom <= slice.dstTop) continue
            canvas.drawBitmap(
                sheet,
                Rect(slice.srcLeft, slice.srcTop, slice.srcRight, slice.srcBottom),
                Rect(slice.dstLeft, slice.dstTop, slice.dstRight, slice.dstBottom),
                paint,
            )
        }
    }

    /**
     * Draws the dialogue/choice overlay over an already composed frame.
     * The runtime calls this after screen tone and transitions so the
     * message box is not dimmed or wiped with the scene.
     *
     * [revealCount] caps typewriter progress in visible characters;
     * null draws the message whole. [showContinue] draws the blinking
     * continue caret under a finished message.
     */
    fun drawMessageOverlay(
        frame: StaticFrame,
        messageText: String?,
        choiceOptions: List<String>,
        selectedChoice: Int,
        faceInset: Int = 0,
        pictures: List<WolfPictureState.Picture> = emptyList(),
        layout: WindowLayout = WindowLayout(),
        source: GameDataSource? = null,
        revealCount: Int? = null,
        showContinue: Boolean = false,
        project: GameDat? = null,
    ) {
        if (messageText.isNullOrEmpty() && choiceOptions.isEmpty()) return
        val bitmap = Bitmap.createBitmap(frame.width, frame.height, Bitmap.Config.ARGB_8888)
        try {
            bitmap.setPixels(
                argbFromRgba(frame.rgba), 0, frame.width, 0, 0, frame.width, frame.height,
            )
            drawMessageOverlay(
                Canvas(bitmap), frame.width, frame.height,
                messageText, choiceOptions, selectedChoice, faceInset, pictures, layout,
                source?.let { choiceGraphics(it) },
                source?.let { textPalette(it) } ?: emptyList(),
                revealCount,
                showContinue,
                if (source != null && project != null) {
                    WolfFonts.typefaces(source, project)
                } else {
                    emptyList()
                },
            )
            val pixels = IntArray(frame.width * frame.height)
            bitmap.getPixels(pixels, 0, frame.width, 0, 0, frame.width, frame.height)
            rgbaFromArgb(pixels).copyInto(frame.rgba)
        } finally {
            bitmap.recycle()
        }
    }

    /**
     * Glyph advances for rich layout, measured at each glyph's size
     * in its `\font[n]` slot face (slot 0, or a slot with no matching
     * face, measures with the paint's own typeface).
     */
    private fun richMeasure(
        paint: Paint,
        typefaces: List<android.graphics.Typeface?> = emptyList(),
    ): (Char, Float, Int) -> Float {
        val baseSize = paint.textSize
        val baseTypeface = paint.typeface
        return { ch, size, slot ->
            paint.textSize = size
            paint.typeface = typefaces.getOrNull(slot) ?: baseTypeface
            val advance = paint.measureText(ch.toString())
            paint.textSize = baseSize
            paint.typeface = baseTypeface
            advance
        }
    }

    /** Draws laid-out glyphs with the top-left at ([originX], [originY]). */
    private fun drawRichGlyphs(
        canvas: Canvas,
        layout: WolfRichText.RichLayout,
        originX: Float,
        originY: Float,
        basePaint: Paint,
        palette: List<IntArray>,
        revealCount: Int? = null,
        typefaces: List<android.graphics.Typeface?> = emptyList(),
    ) {
        val baseSize = basePaint.textSize
        val ascentRatio = -basePaint.fontMetrics.ascent / baseSize.coerceAtLeast(1f)
        val paint = Paint(basePaint)
        for (glyph in layout.glyphs) {
            if (revealCount != null && glyph.revealIndex >= revealCount) continue
            val ch = glyph.ch ?: continue
            paint.textSize = glyph.size
            paint.typeface = typefaces.getOrNull(glyph.fontSlot) ?: basePaint.typeface
            val fallback = WolfRichText.colourArgb(
                glyph.colourFallbackIndex, palette, basePaint.color,
            )
            paint.color = WolfRichText.colourArgb(glyph.colourIndex, palette, fallback)
            paint.alpha = basePaint.alpha
            val x = originX + glyph.x
            val baseline = originY + glyph.y + glyph.size * ascentRatio
            if (glyph.edge) {
                val edgePaint = Paint(paint).apply {
                    color = (basePaint.alpha shl 24)
                }
                canvas.drawText(ch.toString(), x - 1f, baseline, edgePaint)
                canvas.drawText(ch.toString(), x + 1f, baseline, edgePaint)
                canvas.drawText(ch.toString(), x, baseline - 1f, edgePaint)
                canvas.drawText(ch.toString(), x, baseline + 1f, edgePaint)
            }
            canvas.drawText(ch.toString(), x, baseline, paint)
        }
    }

    /** Blinking ▼ shown when a message waits for a confirm press. */
    private fun drawContinueIndicator(
        canvas: Canvas,
        x: Float,
        y: Float,
        scale: Float,
    ) {
        val w = maxOf(14f * scale, 8f)
        val h = maxOf(9f * scale, 5f)
        val path = android.graphics.Path().apply {
            moveTo(x, y)
            lineTo(x + w, y)
            lineTo(x + w / 2f, y + h)
            close()
        }
        canvas.drawPath(path, Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0xFFFFF0C8.toInt()
        })
    }

    private fun drawMessageOverlay(
        canvas: Canvas,
        width: Int,
        height: Int,
        messageText: String?,
        choiceOptions: List<String>,
        selectedChoice: Int,
        faceInset: Int = 0,
        pictures: List<WolfPictureState.Picture> = emptyList(),
        layout: WindowLayout = WindowLayout(),
        graphics: ChoiceGraphics? = null,
        palette: List<IntArray> = emptyList(),
        revealCount: Int? = null,
        showContinue: Boolean = false,
        typefaces: List<android.graphics.Typeface?> = emptyList(),
    ) {
        // ----------------------------------------------------
        // Pass 5: In-Frame Dialogue & Choice Windows
        // ----------------------------------------------------
        val shouldDrawChoices = choiceOptions.isNotEmpty() && !choiceOptions.all {
            val t = it.trim()
            t.isEmpty() || t.matches(Regex("""^\d+$"""))
        }
        if (messageText.isNullOrEmpty() && !shouldDrawChoices) return
        // Geometry scales with the frame: fixed layout constants would
        // cover half of a small screen.
        val scale = (height / 960f).coerceIn(0.25f, 1f)
        val margin = maxOf(6f, kotlin.math.round(24f * scale))
        val pad = maxOf(6f, kotlin.math.round(16f * scale))
        val inset = faceInset.coerceIn(0, width / 3).toFloat()
        val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0xFFFFFFFF.toInt()
            // Sys8 is the basic font size scripts set before showing a window.
            textSize = if (layout.fontSize in 6..96) {
                layout.fontSize.toFloat()
            } else {
                (height * 28f / 960f).coerceIn(12f, 28f)
            }
        }
        val lineH = textPaint.textSize * 1.2f
        textPaint.typeface = typefaces.getOrNull(0) ?: textPaint.typeface
        val measure = richMeasure(textPaint, typefaces)
        // The game's own message-window picture replaces the generic box.
        val native = pictures.lastOrNull {
            it.slot >= 10000 && it.opacity > 0 &&
                (it.fillWidth ?: 0) > width / 2 && it.y > height / 2
        }
        val nativeLeft = native?.let {
            it.x - (it.fillWidth!! * PictureAnchor.fromCode(it.anchor).xFactor).toFloat()
        }
        val nativeTop = native?.let {
            it.y - ((it.fillHeight ?: 0) * PictureAnchor.fromCode(it.anchor).yFactor).toFloat()
        }
        val boxX = nativeLeft ?: margin
        val boxW = native?.fillWidth?.toFloat() ?: (width - margin * 2)
        // Sys1/2 and Sys3/4 are where scripts place the message and
        // choice windows; ignoring them put every window in the same
        // generic bottom box, over whatever the game drew there.
        val messagePos = if (layout.messageX > 0 || layout.messageY > 0) {
            layout.messageX.toFloat() to layout.messageY.toFloat()
        } else {
            null
        }
        val choicePos = if (layout.choiceX != 0 || layout.choiceY != 0) {
            layout.choiceX.toFloat() to layout.choiceY.toFloat()
        } else {
            null
        }
        val messageWrapW = if (messagePos != null) {
            val right = nativeLeft?.plus(boxW) ?: (width - margin)
            (right - messagePos.first - pad - inset).coerceAtLeast(40f)
        } else {
            boxW - pad * 2 - inset
        }
        // Rich layout: inline \f/\c/<R> markup counts at its real size,
        // so wrapped line counts match what is drawn.
        val messageLayout = if (messageText.isNullOrEmpty()) {
            null
        } else {
            WolfRichText.layout(
                messageText, textPaint.textSize, messageWrapW, measure,
            )
        }
        val choiceWrapW = if (choicePos != null) {
            width - margin * 2
        } else {
            boxW - pad * 4
        }
        val choiceLayouts = if (!shouldDrawChoices) {
            emptyList()
        } else {
            choiceOptions.map { option ->
                WolfRichText.layout(option, textPaint.textSize, choiceWrapW, measure)
            }
        }
        val rowGap = if (layout.choiceMarginY > 0) {
            layout.choiceMarginY.toFloat()
        } else {
            maxOf(2f, kotlin.math.round(6f * scale))
        }
        val gap = if (messageLayout != null && choiceLayouts.isNotEmpty()) {
            lineH / 2
        } else {
            0f
        }
        val contentH = (messageLayout?.height ?: 0f) +
            choiceLayouts.sumOf { maxOf(it.height, lineH).toDouble() }.toFloat() +
            gap
        // A quarter of the frame, growing upward when wrapped text or a
        // long choice list needs more room than that.
        val boxH = maxOf(height / 4f, contentH + pad * 2)
            .coerceAtMost((height - margin * 2).coerceAtLeast(0f))
        val boxY = nativeTop ?: (height - boxH - margin)
        val boxPaint = Paint().apply { color = 0xD0101824.toInt() }
        val borderPaint = Paint().apply {
            color = 0xFFE8D080.toInt()
            style = Paint.Style.STROKE
            strokeWidth = maxOf(1f, 3f * scale)
        }
        // The generic box only stands in when the game gave no window
        // position of its own.
        val scripted = messagePos != null || choicePos != null
        if (native == null && !scripted) {
            canvas.drawRect(margin, boxY, margin + boxW, boxY + boxH, boxPaint)
            canvas.drawRect(margin, boxY, margin + boxW, boxY + boxH, borderPaint)
        }
        val messageX = messagePos?.first?.plus(inset) ?: (boxX + pad + inset)
        var textY = messagePos?.second
            ?: (boxY + maxOf(4f, kotlin.math.round(14f * scale)))
        if (messageLayout != null) {
            drawRichGlyphs(
                canvas, messageLayout, messageX, textY, textPaint, palette,
                revealCount, typefaces,
            )
            textY += messageLayout.height
            // Continue indicator at the window's bottom-right once the
            // text is fully shown (the caller gates blink/auto-close).
            if (showContinue && choiceLayouts.isEmpty()) {
                val (ix, iy) = if (native != null && nativeLeft != null &&
                    nativeTop != null
                ) {
                    (nativeLeft + boxW - pad - 12f) to
                        (nativeTop + (native.fillHeight ?: 0) - pad - 8f)
                } else {
                    (messageX + messageWrapW - 12f) to (textY + 2f)
                }
                drawContinueIndicator(canvas, ix, iy, scale)
            }
        }
        if (messageLayout != null && choiceLayouts.isNotEmpty()) textY += gap
        if (choiceLayouts.isNotEmpty()) {
            val insetX = if (layout.choiceMarginX > 0) layout.choiceMarginX.toFloat() else pad * 2
            val insetY = if (layout.choiceMarginY > 0) layout.choiceMarginY.toFloat() else pad
            val widest = choiceLayouts.maxOfOrNull { it.width } ?: 0f
            val rowsH = choiceLayouts.sumOf {
                maxOf(it.height, lineH).toDouble()
            }.toFloat() + rowGap * (choiceLayouts.size - 1).coerceAtLeast(0)
            val windowW = widest + insetX * 2
            val windowH = rowsH + insetY * 2
            // Sys3/4 is the choice window's top-centre; -1 is the
            // engine default (centred, 4px left of true centre
            // horizontally, centred vertically).
            val windowX = when {
                choicePos == null -> boxX + pad
                layout.choiceX > 0 -> choicePos.first - windowW / 2
                else -> width / 2f - 4f - windowW / 2
            }.coerceIn(0f, (width - windowW - margin).coerceAtLeast(0f))
            val windowY = when {
                choicePos == null -> textY
                layout.choiceY > 0 -> choicePos.second
                else -> maxOf(margin, (height - windowH) / 2)
            }.coerceIn(0f, (height - windowH - margin).coerceAtLeast(0f))
            // Native graphics from system database type 10: the
            // window frame (Sys14) and the cursor bar behind the
            // selected row (Sys22 additive or not). With no window
            // image and no game-drawn frame under the block, the
            // generic frame stands in instead of floating text.
            if (layout.choiceWindow != 0) {
                val sheet = graphics?.window
                if (sheet != null) {
                    drawWindowImage(canvas, sheet, windowX, windowY, windowW, windowH)
                } else if (scripted) {
                    val ownFrame = pictures.any { picture ->
                        val fillW = picture.fillWidth ?: 0
                        val fillH = picture.fillHeight ?: 0
                        if (picture.effectiveOpacity <= 0 || fillW <= 0 || fillH <= 0) {
                            false
                        } else {
                            val left = picture.drawX -
                                fillW * PictureAnchor.fromCode(picture.anchor).xFactor
                            val top = picture.drawY -
                                fillH * PictureAnchor.fromCode(picture.anchor).yFactor
                            left < windowX + windowW && left + fillW > windowX &&
                                top < windowY + windowH && top + fillH > windowY
                        }
                    }
                    if (!ownFrame) {
                        canvas.drawRect(
                            windowX, windowY, windowX + windowW, windowY + windowH,
                            boxPaint,
                        )
                        canvas.drawRect(
                            windowX, windowY, windowX + windowW, windowY + windowH,
                            borderPaint,
                        )
                    }
                }
            }
            var rowY = windowY + insetY
            choiceLayouts.forEachIndexed { idx, choiceLayout ->
                val rowH = maxOf(choiceLayout.height, lineH)
                val selected = idx == selectedChoice
                if (selected) {
                    graphics?.cursor?.let { sheet ->
                        drawWindowImage(
                            canvas, sheet,
                            windowX + insetX / 2,
                            rowY - rowGap / 2,
                            windowW - insetX,
                            rowH + rowGap,
                            additive = layout.choiceCursorMode == 1,
                        )
                    }
                }
                val paint = Paint(textPaint).apply {
                    color = if (selected && graphics?.cursor == null) {
                        0xFFFFE08A.toInt()
                    } else {
                        0xFFFFFFFF.toInt()
                    }
                }
                // The caret is only a fallback for games with no
                // cursor image.
                if (selected && graphics?.cursor == null) {
                    canvas.drawText(
                        ">", windowX + insetX / 2,
                        rowY + paint.textSize, paint,
                    )
                }
                drawRichGlyphs(
                    canvas, choiceLayout, windowX + insetX, rowY, paint, palette,
                    typefaces = typefaces,
                )
                rowY += rowH + rowGap
            }
        }
    }

    private fun drawAutotileCell(
        canvas: Canvas,
        source: GameDataSource,
        tileset: TileSetData.Tileset,
        baseTileset: Bitmap,
        raw: Int,
        dstX: Int,
        dstY: Int,
        tileSize: Int,
        tickCount: Long,
        autotilePeriod: Long,
        paint: Paint,
    ) {
        // Autotile ID 1 is the reserved blank (sub_9D34E0); image 0 is ID 2.
        if (raw / 100000 == 1) return
        val autoIndex = raw / 100000 - 2
        val fileName = tileset.autoTileFiles.getOrNull(autoIndex)?.takeIf { it.isNotBlank() }
        if (fileName == null) {
            canvas.drawBitmap(
                baseTileset,
                Rect(0, 0, tileSize.coerceAtMost(baseTileset.width), tileSize.coerceAtMost(baseTileset.height)),
                Rect(dstX, dstY, dstX + tileSize, dstY + tileSize),
                paint,
            )
            return
        }
        val decoded = cachedDecode(source, "Data/$fileName")
        drawAutotile(
            canvas = canvas,
            bitmap = decoded,
            packedModes = raw % 10_000,
            dstX = dstX,
            dstY = dstY,
            tileSize = tileSize,
            tickCount = tickCount,
            autotilePeriod = autotilePeriod,
            paint = paint,
        )
    }

    /**
     * Renders an autotile cell.
     *
     * The four digits of `raw % 10000` are the quadrant modes (TL, TR, BL, BR)
     * and each mode selects one **whole** autotile frame from the sheet. Sheets
     * are `tileSize` wide by `10 * tileSize` tall (the shipped ones are 40x200:
     * ten 40x40 frames); `200`, `202`, `214` and `4444` in Map114 are the same
     * autotile with different quadrant combinations.
     *
     * Each quadrant then samples the corresponding quarter of that frame. The
     * previous implementation used a half-tile row stride (`height / 10`), which
     * sampled at y = mode * 20 and produced the repeating speckled pattern seen
     * against the original's coherent grass and foliage.
     */
    private fun drawAutotile(
        canvas: Canvas,
        bitmap: Bitmap,
        packedModes: Int,
        dstX: Int,
        dstY: Int,
        tileSize: Int,
        tickCount: Long,
        autotilePeriod: Long,
        paint: Paint,
    ) {
        val frame = tileSize
        if (frame <= 0 || bitmap.width < frame || bitmap.height < frame) return
        val dstHalf = frame / 2
        val srcHalf = frame / 2

        // Horizontally animated sheets hold several frames side by side.
        val frameCount = (bitmap.width / frame).coerceAtLeast(1)
        val frameIndex = if (frameCount > 1) {
            ((tickCount / autotilePeriod) % frameCount).toInt()
        } else {
            0
        }
        val srcBaseX = frameIndex * frame

        val modes = intArrayOf(
            packedModes / 1_000,
            (packedModes / 100) % 10,
            (packedModes / 10) % 10,
            packedModes % 10,
        )

        for (index in modes.indices) {
            val mode = modes[index]
            // Whole-frame row: mode 0..9 selects one of ten frames.
            val srcY = mode * frame
            if (srcY + frame > bitmap.height) continue
            val isRight = index == 1 || index == 3
            val isBottom = index >= 2
            val srcX = srcBaseX + if (isRight) srcHalf else 0
            if (srcX + srcHalf > bitmap.width) continue
            val srcYOffset = srcY + if (isBottom) srcHalf else 0
            val x = dstX + if (isRight) dstHalf else 0
            val y = dstY + if (isBottom) dstHalf else 0
            canvas.drawBitmap(
                bitmap,
                Rect(srcX, srcYOffset, srcX + srcHalf, srcYOffset + srcHalf),
                Rect(x, y, x + dstHalf, y + dstHalf),
                paint,
            )
        }
    }

    /**
     * Draws a character sprite from a CharaChip sheet. The sheet layout is
     * patterns x direction blocks (see [charaColumns]): 3/5/6/10 columns
     * plus any T/TX stop columns, always 4 rows. [col] is an absolute
     * column, so an event graphic pointing into the diagonal block or a
     * stop column keeps working.
     */
    private fun drawCharaChip(
        source: GameDataSource,
        path: String,
        canvas: Canvas,
        anchorX: Int,
        anchorY: Int,
        tileSize: Int,
        row: Int = 0,
        col: Int = 0,
        opacity: Int = 255,
        colourOffset: Triple<Int, Int, Int> = Triple(0, 0, 0),
        displayType: Int = 0,
        charaDirections: Int = 4,
        charaPatterns: Int = 3,
        filterBitmap: Boolean = true,
    ) {
        val sheet = runCatching { cachedDecode(source, path) }.getOrNull() ?: return
        val numCols = charaColumns(charaDirections, charaPatterns, path)
        val numRows = 4
        val cellW = (sheet.width / numCols).coerceAtLeast(1)
        val cellH = (sheet.height / numRows).coerceAtLeast(1)

        val srcX = (col.coerceIn(0, numCols - 1)) * cellW
        val srcY = (row.coerceIn(0, numRows - 1)) * cellH

        val paint = Paint(if (filterBitmap) Paint.FILTER_BITMAP_FLAG else 0).apply {
            alpha = opacity.coerceIn(0, 255)
            when (displayType) {
                1 -> xfermode = PorterDuffXfermode(PorterDuff.Mode.MULTIPLY)
                2 -> xfermode = PorterDuffXfermode(PorterDuff.Mode.ADD)
                else -> Unit
            }
            if (colourOffset != Triple(0, 0, 0)) {
                colorFilter = android.graphics.ColorMatrixColorFilter(
                    android.graphics.ColorMatrix(
                        floatArrayOf(
                            1f, 0f, 0f, 0f, colourOffset.first.toFloat(),
                            0f, 1f, 0f, 0f, colourOffset.second.toFloat(),
                            0f, 0f, 1f, 0f, colourOffset.third.toFloat(),
                            0f, 0f, 0f, 1f, 0f,
                        ),
                    ),
                )
            }
        }

        val dstW = tileSize
        val dstH = (cellH * tileSize) / cellW
        val dstLeft = anchorX
        val dstTop = anchorY - dstH
        val dstRight = anchorX + dstW
        val dstBottom = anchorY

        canvas.drawBitmap(
            sheet,
            Rect(srcX, srcY, srcX + cellW, srcY + cellH),
            Rect(dstLeft, dstTop, dstRight, dstBottom),
            paint,
        )
    }

    private fun drawShapePicture(
        canvas: Canvas,
        picture: WolfPictureState.Picture,
        shape: String,
        width: Int,
        height: Int,
    ) {
        val rawW = picture.fillWidth ?: width
        val rawH = picture.fillHeight ?: height
        val boxW = (kotlin.math.abs(rawW).coerceIn(1, 4096) * picture.drawZoomX / 100)
            .coerceAtLeast(1)
        val boxH = (kotlin.math.abs(rawH).coerceIn(1, 4096) * picture.drawZoomY / 100)
            .coerceAtLeast(1)
        val (originX, originY) = PicturePlacement.topLeft(
            x = picture.drawX, y = picture.drawY,
            width = boxW, height = boxH,
            anchor = PictureAnchor.fromCode(picture.anchor),
        )
        val left = originX.toFloat()
        val top = originY.toFloat()
        val right = left + boxW
        val bottom = top + boxH
        val frame = shape.endsWith("-frame")
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = picture.fillColor ?: 0xFF000000.toInt()
            alpha = picture.effectiveOpacity.coerceIn(0, 255)
            style = if (frame || shape.startsWith("line:")) {
                Paint.Style.STROKE
            } else {
                Paint.Style.FILL
            }
            strokeWidth = when {
                shape.startsWith("line:") ->
                    (shape.substringAfter(':').toIntOrNull() ?: 1).toFloat()
                frame -> 1f
                else -> 0f
            }
        }
        if (shape.startsWith("grad")) {
            val values = shape.split(':').drop(1).mapNotNull { it.toIntOrNull() }
            if (values.size == 6) {
                val corrected = { base: Int, percent: Int, effect: Int ->
                    (base + PictureBlend.engineColourChannel(percent + effect))
                        .coerceIn(0, 255)
                }
                val from = (0xFF shl 24) or
                    (corrected(values[0], picture.effectiveColourR, picture.effectColourR) shl 16) or
                    (corrected(values[1], picture.effectiveColourG, picture.effectColourG) shl 8) or
                    corrected(values[2], picture.effectiveColourB, picture.effectColourB)
                val to = (0xFF shl 24) or
                    (corrected(values[3], picture.effectiveColourR, picture.effectColourR) shl 16) or
                    (corrected(values[4], picture.effectiveColourG, picture.effectColourG) shl 8) or
                    corrected(values[5], picture.effectiveColourB, picture.effectColourB)
                paint.shader = if (shape.startsWith("grady")) {
                    android.graphics.LinearGradient(
                        left, top, left, bottom, from, to,
                        android.graphics.Shader.TileMode.CLAMP,
                    )
                } else {
                    android.graphics.LinearGradient(
                        left, top, right, top, from, to,
                        android.graphics.Shader.TileMode.CLAMP,
                    )
                }
                paint.style = Paint.Style.FILL
            }
        }
        canvas.save()
        if (picture.effectiveAngleTenths % 3600 != 0) {
            canvas.rotate(
                picture.effectiveAngleTenths / 10f,
                picture.drawX.toFloat(), picture.drawY.toFloat(),
            )
        }
        when {
            shape.startsWith("square") || shape.startsWith("grad") ->
                canvas.drawRect(left, top, right, bottom, paint)
            shape.startsWith("circle") ->
                canvas.drawOval(left, top, right, bottom, paint)
            shape.startsWith("line:") -> {
                val flip = (rawW < 0) != (rawH < 0)
                if (flip) {
                    canvas.drawLine(left, bottom - 1, right - 1, top, paint)
                } else {
                    canvas.drawLine(left, top, right - 1, bottom - 1, paint)
                }
            }
            shape.startsWith("tri-") -> {
                val path = android.graphics.Path()
                when {
                    shape.startsWith("tri-down") -> {
                        path.moveTo(left, top)
                        path.lineTo(right, top)
                        path.lineTo((left + right) / 2, bottom)
                    }
                    shape.startsWith("tri-left") -> {
                        path.moveTo(right, top)
                        path.lineTo(right, bottom)
                        path.lineTo(left, (top + bottom) / 2)
                    }
                    shape.startsWith("tri-right") -> {
                        path.moveTo(left, top)
                        path.lineTo(left, bottom)
                        path.lineTo(right, (top + bottom) / 2)
                    }
                    else -> {
                        path.moveTo((left + right) / 2, top)
                        path.lineTo(left, bottom)
                        path.lineTo(right, bottom)
                    }
                }
                path.close()
                canvas.drawPath(path, paint)
            }
        }
        canvas.restore()
    }

    /** Filtered cut sheets, keyed by path, cut rect and filter stack. */
    private val filteredCache = object : LinkedHashMap<String, Bitmap>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Bitmap>): Boolean =
            size > 32
    }

    private fun filteredSheet(
        path: String,
        decoded: Bitmap,
        cutLeft: Int,
        cutTop: Int,
        cutRight: Int,
        cutBottom: Int,
        filters: List<PictureFilter>,
    ): Bitmap {
        val key = "$path|$cutLeft,$cutTop,$cutRight,$cutBottom|" +
            PictureFilter.encodeAll(filters)
        synchronized(filteredCache) {
            filteredCache[key]?.takeUnless { it.isRecycled }?.let { return it }
        }
        val width = (cutRight - cutLeft).coerceAtLeast(1)
        val height = (cutBottom - cutTop).coerceAtLeast(1)
        val pixels = IntArray(width * height)
        decoded.getPixels(pixels, 0, width, cutLeft, cutTop, width, height)
        applyPictureFilters(pixels, width, height, filters)
        val sheet = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        sheet.setPixels(pixels, 0, width, 0, 0, width, height)
        synchronized(filteredCache) { filteredCache[key] = sheet }
        return sheet
    }

    private fun drawTextPicture(
        canvas: Canvas,
        source: GameDataSource,
        picture: WolfPictureState.Picture,
        width: Int,
        height: Int,
        capture: Bitmap? = null,
        typefaces: List<android.graphics.Typeface?> = emptyList(),
    ) {
        if (WolfPictureState.isScreenshot(picture.fileName)) {
            val bitmap = capture ?: return
            val cols = picture.divisionWidth.coerceAtLeast(1)
            val rows = picture.divisionHeight.coerceAtLeast(1)
            val cellW = (bitmap.width / cols).coerceAtLeast(1)
            val cellH = (bitmap.height / rows).coerceAtLeast(1)
            val pattern = picture.pattern.coerceIn(0, cols * rows - 1)
            val srcX = (pattern % cols) * cellW
            val srcY = (pattern / cols) * cellH
            val dstW = cellW * picture.drawZoomX / 100
            val dstH = cellH * picture.drawZoomY / 100
            val (originX, originY) = PicturePlacement.topLeft(
                x = picture.drawX, y = picture.drawY,
                width = dstW, height = dstH,
                anchor = PictureAnchor.fromCode(picture.anchor),
            )
            val paint = Paint(Paint.FILTER_BITMAP_FLAG).apply {
                alpha = picture.effectiveOpacity.coerceIn(0, 255)
            }
            canvas.save()
            if (picture.effectiveAngleTenths % 3600 != 0) {
                canvas.rotate(
                    picture.effectiveAngleTenths / 10f,
                    picture.drawX.toFloat(), picture.drawY.toFloat(),
                )
            }
            canvas.drawBitmap(
                bitmap,
                Rect(srcX, srcY, srcX + cellW, srcY + cellH),
                Rect(originX, originY, originX + dstW, originY + dstH),
                paint,
            )
            canvas.restore()
            return
        }
        val shape = WolfPictureState.parseShape(picture.fileName)
        if (shape != null) {
            drawShapePicture(canvas, picture, shape, width, height)
            return
        }
        if (WolfText.stripPresentationMarkup(picture.fileName).isEmpty()) return
        // Inline markup carries the layout: \f[n] sizes, \ax/\ay
        // anchors, <R> right-aligned values and \c[n] colours.
        // Measuring the stripped text at one size made menu/profile
        // pictures wider than their panel.
        val fontSize = if (picture.divisionHeight in 6..128) {
            picture.divisionHeight.toFloat()
        } else {
            24f
        }
        val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = picture.fillColor ?: 0xFFFFFFFF.toInt()
            textSize = fontSize
            alpha = picture.effectiveOpacity.coerceIn(0, 255)
            typeface = typefaces.getOrNull(0) ?: typeface
        }
        val layout = WolfRichText.layout(
            picture.fileName, fontSize, null, richMeasure(textPaint, typefaces),
        )
        if (layout.glyphs.isEmpty()) return
        val originX = when (picture.anchor) {
            1 -> picture.drawX - layout.width / 2f
            3, 4 -> picture.drawX - layout.width
            else -> picture.drawX.toFloat()
        }
        val originY = when (picture.anchor) {
            1 -> picture.drawY - layout.height / 2f
            2, 4 -> picture.drawY - layout.height
            else -> picture.drawY.toFloat()
        }
        canvas.save()
        if (picture.effectiveAngleTenths % 3600 != 0) {
            canvas.rotate(
                picture.effectiveAngleTenths / 10f,
                picture.drawX.toFloat(), picture.drawY.toFloat(),
            )
        }
        drawRichGlyphs(
            canvas, layout, originX, originY, textPaint, textPalette(source),
            typefaces = typefaces,
        )
        canvas.restore()
    }

    /** LRU-bounded decode cache: title UIs + tilesets easily exceed 64 images. */
    private const val MAX_CACHED_BITMAPS = 256
    private val bitmapCache = object : LinkedHashMap<String, Bitmap>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Bitmap>): Boolean {
            // Eviction must not recycle either: a bitmap evicted here may still
            // be referenced by an in-flight compose pass. See clearCache().
            return size > MAX_CACHED_BITMAPS
        }
    }
    /** Positive + negative picture path lookups; misses are expensive on Direct mode. */
    private val picturePathCache = object : LinkedHashMap<String, String?>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, String?>): Boolean =
            size > MAX_CACHED_BITMAPS
    }

    fun clearCache() {
        // Do NOT recycle here. composeFrame runs on a worker coroutine and can be
        // mid-draw holding a previously fetched bitmap when a map change calls
        // this; recycling it out from under Canvas.drawBitmap aborts the process
        // with SIGABRT from android::CanvasJNI::drawBitmapRect (observed on
        // device: WolfSceneLoader.kt drawBitmap after a teleport). Dropping the
        // references is enough: the GC reclaims unreferenced bitmaps, and the
        // cache is rebuilt lazily on the next compose.
        synchronized(bitmapCache) { bitmapCache.clear() }
        synchronized(picturePathCache) { picturePathCache.clear() }
        synchronized(filteredCache) { filteredCache.clear() }
    }

    private fun cachedDecode(source: GameDataSource, path: String): Bitmap =
        synchronized(bitmapCache) { bitmapCache[path]?.takeUnless { it.isRecycled } } ?: run {
            val bmp = decodeBitmap(source, path)
            synchronized(bitmapCache) { bitmapCache[path] = bmp }
            bmp
        }

    internal fun startingHeroGraphic(project: GameDat): String? =
        project.startingHeroGraphic.takeIf { it.isNotBlank() }

    private fun loadInitialMap(source: GameDataSource): MapFile =
        InitialMap.load(source).map

    private fun decodeBitmap(source: GameDataSource, path: String): Bitmap {
        val bytes = source.read(path)
        val isTilesetOrSprite = path.contains("MapChip", ignoreCase = true) ||
            path.contains("CharaChip", ignoreCase = true) ||
            path.contains("Tile", ignoreCase = true) ||
            path.contains("BaseChip", ignoreCase = true)

        val bounds = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
        android.graphics.BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)

        // Tilesets and character sheets must NOT be downsampled so tile UVs match exact pixels.
        val maxDim = if (isTilesetOrSprite) 16384 else 2048
        var sample = 1
        val bw = bounds.outWidth.coerceAtLeast(1)
        val bh = bounds.outHeight.coerceAtLeast(1)
        while (bw / sample > maxDim || bh / sample > maxDim) sample *= 2

        val opts = android.graphics.BitmapFactory.Options().apply {
            inSampleSize = sample
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        val decoded = requireNotNull(
            android.graphics.BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts),
        ) {
            "Undecodable image: $path"
        }
        if (decoded.config == Bitmap.Config.ARGB_8888) return decoded
        val copy = decoded.copy(Bitmap.Config.ARGB_8888, false) ?: return decoded
        if (copy !== decoded) decoded.recycle()
        return copy
    }

    /** Decodes one deployment image to RGBA, or null when it cannot. */
    fun decodeImageRgba(source: GameDataSource, path: String): StaticFrame? {
        val bitmap = runCatching { cachedDecode(source, path) }.getOrNull() ?: return null
        if (bitmap.width <= 0 || bitmap.height <= 0) return null
        val pixels = IntArray(bitmap.width * bitmap.height)
        bitmap.getPixels(pixels, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height)
        return StaticFrame(rgbaFromArgb(pixels), bitmap.width, bitmap.height)
    }

    /** RGBA bytes to ARGB ints for Bitmap.setPixels. */
    internal fun argbFromRgba(rgba: ByteArray): IntArray {
        val out = IntArray(rgba.size / 4)
        for (i in out.indices) {
            val j = i * 4
            out[i] = ((rgba[j + 3].toInt() and 0xFF) shl 24) or
                ((rgba[j].toInt() and 0xFF) shl 16) or
                ((rgba[j + 1].toInt() and 0xFF) shl 8) or
                (rgba[j + 2].toInt() and 0xFF)
        }
        return out
    }

    /** ARGB ints from getPixels() to RGBA byte order for GLES. */
    internal fun rgbaFromArgb(pixels: IntArray): ByteArray {
        val out = ByteArray(pixels.size * 4)
        var o = 0
        for (p in pixels) {
            out[o] = ((p ushr 16) and 0xFF).toByte() // R
            out[o + 1] = ((p ushr 8) and 0xFF).toByte() // G
            out[o + 2] = (p and 0xFF).toByte() // B
            out[o + 3] = ((p ushr 24) and 0xFF).toByte() // A
            o += 4
        }
        return out
    }
}
